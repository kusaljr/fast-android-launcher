package com.f22.iosshell;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;

/**
 * Liquid Glass for things that have something behind them: the shape, or two that flow into each other,
 * bends what lies under its edge, and light runs along the rim. The shapes come from Rust (phone.rs); the
 * bending is one small GPU program, the only part of this that has to run once for every pixel.
 *
 * It works in two ways. Over a picture ({@link #face}) a piece of glass is one quad that reads it. Over
 * live content ({@link #draw}) that content is drawn a second time, only where the glass is, and blurred.
 * Android 12 has no such programs: there the glass is a tint with a rim.
 */
final class Liquid {
    /** Draws what lies behind the glass, in the page's own coordinates; only from..to will be seen. */
    interface Behind {
        void draw(Canvas c, float from, float to);
    }

    static final boolean ON = Build.VERSION.SDK_INT >= 33;

    private static final String SRC =
            "uniform shader back;"
            + "uniform float4 a; uniform float4 b; uniform float3 r;" // two boxes {middle, half size}; radii, how far they flow together
            + "uniform float4 tint; uniform float4 look;"            // look = {width of the bent edge, how far it bends, vividness, 1 dp}
            + "uniform float4 lens; uniform float4 on; uniform float4 ink;" // on = {radius, presence, lift, light}
            + "float box(float2 p, float4 s, float q) {"
            + "  float2 e = abs(p - s.xy) - s.zw + q;"
            + "  return length(max(e, 0.0)) + min(max(e.x, e.y), 0.0) - q; }"
            + "float body(float2 p) {"
            + "  float x = box(p, a, r.x);"
            + "  if (b.z <= 0.0) return x;"
            + "  float y = box(p, b, r.y), k = max(r.z, 0.01), h = max(k - abs(x - y), 0.0) / k;"
            + "  return min(x, y) - h * h * k * 0.25; }"
            + "float gleam(float d, float2 n) {"
            + "  float s = smoothstep(-1.9 * look.w, -0.5 * look.w, d);"
            + "  float g = abs(dot(n, float2(-0.447, -0.894)));"
            + "  return s * (0.09 + 0.62 * g * g * g); }"
            + "half4 main(float2 p) {"
            + "  float d = body(p), l = on.y > 0.0 ? box(p, lens, on.x) : 10000.0;"
            + "  float o = min(d, l);"
            + "  if (o > 0.5) return half4(0.0);"
            + "  float t = clamp(1.0 + d / look.x, 0.0, 1.0);"
            + "  float2 q = p;"
            + "  float light = 0.0;"
            + "  if (t > 0.0) {"
            + "    float2 n = float2(body(p + float2(1.0, 0.0)) - d, body(p + float2(0.0, 1.0)) - d);"
            + "    q = p - n * (1.0 - sqrt(1.0 - t * t)) * look.y;"
            + "    light = gleam(d, n) + 0.05 * t * t * t;"
            + "  }"
            + "  float within = clamp(0.5 - l, 0.0, 1.0) * on.y;"
            + "  if (within > 0.0 && on.z > 0.004) {"
            + "    float u = clamp(1.0 + l / look.x, 0.0, 1.0);"
            + "    float2 z = lens.xy + (p - lens.xy) * 0.9;"
            + "    float llight = 0.0;"
            + "    if (u > 0.0) {"
            + "      float2 m = float2(box(p + float2(1.0, 0.0), lens, on.x) - l, box(p + float2(0.0, 1.0), lens, on.x) - l);"
            + "      z -= m * (1.0 - sqrt(1.0 - u * u)) * look.y;"
            + "      llight = gleam(l, m) * 1.25 + 0.07 * u * u * u;"
            + "    }"
            + "    q = mix(q, z, on.z * within);"
            + "    light = mix(light, llight, on.z * within);"
            + "  }"
            + "  float3 c = float3(back.eval(q).rgb);"
            + "  c = mix(float3(dot(c, float3(0.3, 0.59, 0.11))), c, look.z);"
            + "  c = mix(c, tint.rgb, tint.a * (1.0 - 0.3 * on.z * within));"
            + "  c = mix(c, ink.rgb, ink.a * within);"
            + "  c = clamp(c + light + on.w, 0.0, 1.0);"
            + "  float v = clamp(0.5 - o, 0.0, 1.0);"
            + "  return half4(float4(c * v, v)); }";

    private static final Paint flat = new Paint(Paint.ANTI_ALIAS_FLAG), edge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Matrix m = new Matrix();
    private static Shader rim;

    private final RuntimeShader sh;
    private final Paint paint = new Paint();
    private RenderNode node;
    private RenderEffect blur;
    /** How far the frost reaches, in px, and the box of the node on the page: only what the glass covers. */
    private final float soft;
    private int bl, bt, br, bb;
    private float recX = Float.NaN, recY = Float.NaN;
    /** Every uniform as it stands, and as the effect was last made with. */
    private final float[] u = new float[31], was = new float[31];
    private final float[] v2 = new float[4], v3 = new float[3];

    /** soft: how far live content is blurred, in px; 0 for glass over a picture. */
    Liquid(float soft) {
        this.soft = soft;
        sh = ON ? new RuntimeShader(SRC) : null;
        look(13, 15, 1.35f);
        if (ON && soft > 0) {
            node = new RenderNode("glass");
            blur = RenderEffect.createBlurEffect(soft, soft, Shader.TileMode.CLAMP);
        }
    }

    Liquid look(float edgeDp, float bendDp, float vivid) {
        u[15] = edgeDp * U.d;
        u[16] = bendDp * U.d;
        u[17] = vivid;
        u[18] = U.d;
        return this;
    }

    Liquid a(float cx, float cy, float hw, float hh, float r) {
        u[0] = cx;
        u[1] = cy;
        u[2] = hw;
        u[3] = hh;
        u[8] = r;
        return this;
    }

    /** The second shape; k is how far out the two reach for each other. */
    Liquid b(float cx, float cy, float hw, float hh, float r, float k) {
        u[4] = cx;
        u[5] = cy;
        u[6] = hw;
        u[7] = hh;
        u[9] = r;
        u[10] = k;
        return this;
    }

    private void color(int at, int argb) {
        u[at] = (argb >> 16 & 255) / 255f;
        u[at + 1] = (argb >> 8 & 255) / 255f;
        u[at + 2] = (argb & 255) / 255f;
        u[at + 3] = (argb >>> 24) / 255f;
    }

    Liquid tint(int argb) {
        color(11, argb);
        return this;
    }

    Liquid lens(float cx, float cy, float hw, float hh, float r, float on, float lift, int ink) {
        u[19] = cx;
        u[20] = cy;
        u[21] = hw;
        u[22] = hh;
        u[23] = r;
        u[24] = on;
        u[25] = lift;
        color(27, ink);
        return this;
    }

    private void four(String name, int at) {
        System.arraycopy(u, at, v2, 0, 4);
        sh.setFloatUniform(name, v2);
    }

    /** A shape, in the node's own coordinates. */
    private void box(String name, int at) {
        System.arraycopy(u, at, v2, 0, 4);
        v2[0] -= bl;
        v2[1] -= bt;
        sh.setFloatUniform(name, v2);
    }

    private void reach(int at, float more) {
        float x = u[at], y = u[at + 1], hw = u[at + 2] + more, hh = u[at + 3] + more;
        if (u[at + 2] <= 0 || x + hw < 0 || y + hh < 0) return;
        bl = Math.min(bl, (int) Math.floor(x - hw));
        bt = Math.min(bt, (int) Math.floor(y - hh));
        br = Math.max(br, (int) Math.ceil(x + hw));
        bb = Math.max(bb, (int) Math.ceil(y + hh));
    }

    private void send() {
        box("a", 0);
        box("b", 4);
        System.arraycopy(u, 8, v3, 0, 3);
        sh.setFloatUniform("r", v3);
        four("tint", 11);
        four("look", 15);
        box("lens", 19);
        four("on", 23);
        four("ink", 27);
    }

    // ───────────────────────── over live content ─────────────────────────

    /**
     * The glass in a w x h box at the canvas's origin, which is at (x, y) of the page behind it. Called again
     * whenever that page has moved: it is drawn anew, but the program and its shapes only when they changed.
     */
    void draw(Canvas c, int w, int h, float x, float y, Behind behind) {
        draw(c, w, h, x, y, behind, true, false);
    }

    /** Same as {@link #draw}, skipping re-recording {@code behind} when it has not changed. */
    void draw(Canvas c, int w, int h, float x, float y, Behind behind, boolean behindChanged, boolean fullBox) {
        if (!ON || node == null || !c.isHardwareAccelerated()) {
            plain(c, u[0] - u[2], u[1] - u[3], u[0] + u[2], u[1] + u[3], u[8], tinted());
            if (u[6] > 0) plain(c, u[4] - u[6], u[5] - u[7], u[4] + u[6], u[5] + u[7], u[9], tinted());
            if (u[24] > 0) {
                flat.setColor(argb(27, u[24]));
                c.drawRoundRect(u[19] - u[21], u[20] - u[22], u[19] + u[21], u[20] + u[22], u[23], u[23], flat);
            }
            return;
        }
        if (fullBox) {
            bl = 0;
            bt = 0;
            br = w;
            bb = h;
        } else {
            bl = bt = Integer.MAX_VALUE;
            br = bb = Integer.MIN_VALUE;
            reach(0, soft + 2 + u[10] * 0.25f);
            reach(4, soft + 2 + u[10] * 0.25f);
            if (u[24] > 0) reach(19, soft + 2);
            bl = Math.max(bl, 0);
            bt = Math.max(bt, 0);
            br = Math.min(br, w);
            bb = Math.min(bb, h);
        }
        if (br <= bl || bb <= bt) return;
        boolean moved = node.setPosition(bl, bt, br, bb);
        if (moved) was[0] = Float.NaN; // the shapes are measured from its corner
        boolean had = node.hasDisplayList();
        if (!had || !java.util.Arrays.equals(u, was)) {
            System.arraycopy(u, 0, was, 0, u.length);
            send();
            node.setRenderEffect(RenderEffect.createChainEffect(RenderEffect.createRuntimeShaderEffect(sh, "back"), blur));
        }
        if (!had || moved || behindChanged || x != recX || y != recY) {
            recX = x;
            recY = y;
            Canvas n = node.beginRecording();
            n.translate(-x - bl, -y - bt);
            behind.draw(n, y + bt, y + bb);
            node.endRecording();
        }
        c.drawRenderNode(node);
    }

    // ───────────────────────── over a picture ─────────────────────────

    /** The picture the glass stands in front of: `scale` screen pixels to one of its own. */
    void over(Bitmap b, float scale) {
        if (!ON || b == null) return;
        BitmapShader s = new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        s.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
        m.setScale(scale, scale);
        s.setLocalMatrix(m);
        sh.setInputShader("back", s);
        paint.setShader(sh);
    }

    /** One piece of glass over the picture; light 0..1 is how much it glows. */
    void face(Canvas c, float cx, float cy, float hw, float hh, float r, int tint, float light) {
        if (hw < 1 || hh < 1) return;
        if (!ON || paint.getShader() == null) {
            plain(c, cx - hw, cy - hh, cx + hw, cy + hh, r, Ui.mix(tint, 0xFFFFFFFF, light * 0.3f));
            return;
        }
        a(cx, cy, hw, hh, r).tint(tint);
        u[26] = light * 0.2f;
        send();
        c.drawRect(cx - hw - 1, cy - hh - 1, cx + hw + 1, cy + hh + 1, paint);
    }

    // ───────────────────────── neither ─────────────────────────

    private int argb(int at, float a) {
        return Math.round(u[at + 3] * a * 255) << 24 | Math.round(u[at] * 255) << 16 | Math.round(u[at + 1] * 255) << 8 | Math.round(u[at + 2] * 255);
    }

    /** What stands in for the blur has to hide more. */
    private int tinted() {
        return argb(11, 1) & 0xFFFFFF | 0xEB000000;
    }

    /** A pane without anything to bend: a tint, and the light on its rim. */
    static void plain(Canvas c, float l, float t, float r, float b, float rad, int tint) {
        plain(c, l, t, r, b, rad, tint, 1);
    }

    /** The same with only so much of the light: on black a full rim would look drawn on. */
    static void plain(Canvas c, float l, float t, float r, float b, float rad, int tint, float light) {
        flat.setColor(tint);
        c.drawRoundRect(l, t, r, b, rad, rad, flat);
        if (rim == null) {
            rim = new LinearGradient(0, 0, 1, 1, new int[] {0x8CFFFFFF, 0x1EFFFFFF, 0x14FFFFFF, 0x66FFFFFF},
                    new float[] {0, 0.36f, 0.66f, 1}, Shader.TileMode.CLAMP);
            edge.setStyle(Paint.Style.STROKE);
        }
        m.setScale(r - l, b - t);
        m.postTranslate(l, t);
        rim.setLocalMatrix(m);
        edge.setShader(rim);
        float w = Math.max(1, 0.8f * U.d), i = w / 2;
        edge.setStrokeWidth(w);
        edge.setAlpha(Math.round(255 * light));
        c.drawRoundRect(l + i, t + i, r - i, b - i, rad - i, rad - i, edge);
    }
}
