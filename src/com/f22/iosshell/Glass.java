package com.f22.iosshell;

import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.text.TextPaint;

/**
 * Liquid Glass painter. Everything here is allocated once (or once per distinct shape size) and
 * reused; nothing in the draw path allocates. Geometry (squircles, glyphs) comes from Rust.
 */
final class Glass {
    static final int BLUE = 0xFF0A84FF, GREEN = 0xFF30D158, ORANGE = 0xFFFF9F0A, INDIGO = 0xFF5E5CE6,
            RED = 0xFFFF453A, WARM = 0xFFFFF1CC, AMBER = 0xFFFF9500, WHITE = 0xFFFFFFFF,
            PEARL = 0xFFF2F2F7, INK = 0xFF2C2C2E;

    static final Typeface REG = Typeface.create("sans-serif", Typeface.NORMAL);
    static final Typeface MED = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    static final Typeface LIGHT = Typeface.create("sans-serif-light", Typeface.NORMAL);

    static final int N_ICONS = 27;
    static final int I_AIR = 0, I_CELL = 1, I_WIFI = 2, I_BT = 3, I_PLAY = 4, I_PAUSE = 5, I_NEXT = 6,
            I_PREV = 7, I_SUN = 8, I_RAYS = 9, I_SPK = 10, I_WAVE = 11, I_FLASH = 14, I_ROT = 15,
            I_MOON = 16, I_BATT = 17, I_CAM = 18, I_CALC = 19, I_TIMER = 20, I_GEAR = 21, I_BOLT = 22,
            I_X = 23, I_BELL = 24, I_NOTE = 25, I_BARS = 26;

    static final class Shape {
        int kw, kh, kr;
        float w, h, rad;
        Path path; // null => capsule / circle, drawn as a round rect
        Shader body, rim, hi;
    }

    final float d;
    final Paint pBody = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint pRim = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint pHi = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint pIcon = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint pSheen = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint pBmp = new Paint(Paint.FILTER_BITMAP_FLAG);
    final TextPaint pText = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    final Matrix m = new Matrix();
    final RadialGradient sheen;

    private final Path[] icons = new Path[N_ICONS];
    private final float[] iconStroke = new float[N_ICONS];
    private final Shape[] shapes = new Shape[24];
    private int nShapes, evict;
    private final float[] tmp = new float[512];
    private final RectF rect = new RectF();
    private final float rimW;

    Glass(float density) {
        d = density;
        rimW = 1.2f * d;
        pFill.setStyle(Paint.Style.FILL);
        pRim.setStyle(Paint.Style.STROKE);
        pRim.setStrokeWidth(rimW);
        pHi.setStyle(Paint.Style.STROKE);
        pHi.setStrokeWidth(1.0f * d);
        pIcon.setStrokeCap(Paint.Cap.ROUND);
        pIcon.setStrokeJoin(Paint.Join.ROUND);
        pSheen.setStrokeWidth(1.7f * d);
        sheen = new RadialGradient(0, 0, 135 * d,
                new int[] {0xFFFFFFFF, 0x66FFFFFF, 0x00FFFFFF}, new float[] {0f, 0.38f, 1f},
                Shader.TileMode.CLAMP);
        pSheen.setShader(sheen);
        for (int i = 0; i < N_ICONS; i++) {
            int n = Core.nativeIconPath(i, tmp);
            iconStroke[i] = tmp[0];
            icons[i] = build(tmp, n);
        }
    }

    /** Interprets the Rust glyph command stream once into a retained Path. */
    private Path build(float[] a, int n) {
        Path p = new Path();
        int i = 1;
        while (i < n) {
            int op = (int) a[i++];
            switch (op) {
                case 0: p.moveTo(a[i], a[i + 1]); i += 2; break;
                case 1: p.lineTo(a[i], a[i + 1]); i += 2; break;
                case 2: p.cubicTo(a[i], a[i + 1], a[i + 2], a[i + 3], a[i + 4], a[i + 5]); i += 6; break;
                case 3: p.close(); break;
                case 4:
                    p.addCircle(a[i], a[i + 1], a[i + 2], a[i + 3] > 0.5f ? Path.Direction.CCW : Path.Direction.CW);
                    i += 4;
                    break;
                case 5:
                case 6:
                    rect.set(a[i], a[i + 1], a[i + 2], a[i + 3]);
                    p.arcTo(rect, a[i + 4], a[i + 5], op == 6);
                    i += 6;
                    break;
                default:
                    rect.set(a[i], a[i + 1], a[i + 2], a[i + 3]);
                    p.addRoundRect(rect, a[i + 4], a[i + 4], a[i + 5] > 0.5f ? Path.Direction.CCW : Path.Direction.CW);
                    i += 6;
                    break;
            }
        }
        return p;
    }

    /** Shape + its three gradients, cached per distinct size. Origin-centred. */
    Shape shape(float w, float h, float rad) {
        int kw = Math.round(w), kh = Math.round(h), kr = Math.round(rad);
        for (int i = 0; i < nShapes; i++) {
            Shape s = shapes[i];
            if (s.kw == kw && s.kh == kh && s.kr == kr) return s;
        }
        Shape s = new Shape();
        s.kw = kw; s.kh = kh; s.kr = kr;
        s.w = w; s.h = h; s.rad = rad;
        float hw = w / 2, hh = h / 2;
        if (rad < Math.min(hw, hh) - 0.75f) {
            int n = Core.nativeSquirclePath(w, h, rad, tmp);
            Path p = new Path();
            p.moveTo(tmp[0], tmp[1]);
            for (int k = 2; k + 1 < n; k += 2) p.lineTo(tmp[k], tmp[k + 1]);
            p.close();
            s.path = p;
        }
        s.body = new LinearGradient(0, -hh, 0, hh,
                new int[] {0x38FFFFFF, 0x1CFFFFFF, 0x28FFFFFF}, new float[] {0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
        // Specular rim: bright at top-left and bottom-right, falling to a faint hairline at the sides.
        s.rim = new LinearGradient(-hw, -hh, hw, hh,
                new int[] {0x85FFFFFF, 0x18FFFFFF, 0x18FFFFFF, 0x85FFFFFF}, new float[] {0f, 0.36f, 0.64f, 1f},
                Shader.TileMode.CLAMP);
        s.hi = new LinearGradient(0, -hh, 0, -hh + Math.min(h * 0.5f, 44 * d), 0x3AFFFFFF, 0x00FFFFFF,
                Shader.TileMode.CLAMP);
        if (nShapes < shapes.length) {
            shapes[nShapes++] = s;
        } else {
            shapes[evict] = s;
            evict = (evict + 1) % shapes.length;
        }
        return s;
    }

    void draw(Canvas c, Shape s, Paint p, float inset) {
        if (s.path != null) {
            if (inset != 0) {
                c.save();
                c.scale(1 - 2 * inset / s.w, 1 - 2 * inset / s.h);
                c.drawPath(s.path, p);
                c.restore();
            } else {
                c.drawPath(s.path, p);
            }
        } else {
            float hw = s.w / 2 - inset, hh = s.h / 2 - inset;
            float r = Math.max(0, s.rad - inset);
            c.drawRoundRect(-hw, -hh, hw, hh, r, r, p);
        }
    }

    void shadow(Canvas c, Shape s, float a) {
        pFill.setColor(0xFF000000);
        pFill.setAlpha((int) (46 * a));
        c.save();
        c.translate(0, 3 * d);
        draw(c, s, pFill, -1.5f * d);
        c.restore();
    }

    void body(Canvas c, Shape s, float a) {
        pBody.setShader(s.body);
        pBody.setAlpha((int) (255 * a));
        draw(c, s, pBody, 0);
    }

    void tint(Canvas c, Shape s, int color, float a) {
        if (a < 0.01f) return;
        pFill.setColor(color);
        pFill.setAlpha((int) ((color >>> 24) * a));
        draw(c, s, pFill, 0);
    }

    void rim(Canvas c, Shape s, float a) {
        pRim.setShader(s.rim);
        pRim.setAlpha((int) (255 * a));
        draw(c, s, pRim, rimW * 0.5f);
        pHi.setShader(s.hi);
        pHi.setAlpha((int) (255 * a));
        draw(c, s, pHi, 2.3f * d);
    }

    /** Full glass element at the current origin: body, optional chromatic glow, specular rim. */
    void glass(Canvas c, Shape s, float glow, int color, float a) {
        body(c, s, a);
        tint(c, s, color, glow * 0.94f * a);
        rim(c, s, a);
    }

    void icon(Canvas c, int id, float cx, float cy, float size, int color, float a) {
        c.save();
        c.translate(cx - size / 2, cy - size / 2);
        c.scale(size, size);
        float sw = iconStroke[id];
        if (sw > 0) {
            pIcon.setStyle(Paint.Style.STROKE);
            pIcon.setStrokeWidth(sw);
        } else {
            pIcon.setStyle(Paint.Style.FILL);
        }
        pIcon.setColor(color);
        pIcon.setAlpha((int) ((color >>> 24) * a));
        c.drawPath(icons[id], pIcon);
        c.restore();
    }

    /** Battery glyph: stroked shell from Rust + a level bar. */
    void battery(Canvas c, float cx, float cy, float size, float level, int fill, float a) {
        icon(c, I_BATT, cx, cy, size, WHITE, 0.75f * a);
        float l = cx - size / 2 + 0.115f * size;
        float w = 0.65f * size * Math.max(0.06f, Math.min(1f, level));
        pFill.setColor(fill);
        pFill.setAlpha((int) ((fill >>> 24) * a));
        float r = 0.055f * size;
        c.drawRoundRect(l, cy - 0.135f * size, l + w, cy + 0.135f * size, r, r, pFill);
    }

    void text(Canvas c, String s, float x, float y, float size, Typeface tf, int color, float a, Paint.Align al) {
        if (s == null || a < 0.01f) return;
        pText.setTypeface(tf);
        pText.setTextSize(size);
        pText.setTextAlign(al);
        pText.setColor(color);
        pText.setAlpha((int) ((color >>> 24) * a));
        c.drawText(s, x, y, pText);
    }

    // Unit gradients for glass whose size changes every frame (the focus card): stretched with a
    // local matrix instead of being rebuilt, so growing the card allocates nothing.
    private Shader uBody, uRim, uHi;

    /** Thick glass slab with its top-left corner at the origin: dark core, body, no rim yet. */
    void slab(Canvas c, float w, float h, float r) {
        if (uBody == null) {
            // dark core and glass body pre-mixed into one gradient: one pass over the card
            uBody = new LinearGradient(0, 0, 0, 1,
                    new int[] {0xF55A5C64, 0xF43D3F48, 0xF4494B54}, new float[] {0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
            uRim = new LinearGradient(0, 0, 1, 1,
                    new int[] {0x95FFFFFF, 0x1CFFFFFF, 0x1CFFFFFF, 0x95FFFFFF}, new float[] {0f, 0.36f, 0.64f, 1f},
                    Shader.TileMode.CLAMP);
            uHi = new LinearGradient(0, 0, 0, 1, 0x3AFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
        }
        m.setScale(1, h);
        uBody.setLocalMatrix(m);
        pBody.setShader(uBody);
        pBody.setAlpha(255);
        c.drawRoundRect(0, 0, w, h, r, r, pBody);
    }

    /** The slab's specular rim and top highlight, drawn after its contents. */
    void slabRim(Canvas c, float w, float h, float r) {
        float i = rimW * 0.5f;
        m.setScale(w, h);
        uRim.setLocalMatrix(m);
        pRim.setShader(uRim);
        pRim.setAlpha(255);
        c.drawRoundRect(i, i, w - i, h - i, Math.max(0, r - i), Math.max(0, r - i), pRim);
        i = 2.3f * d;
        m.setScale(1, Math.min(h * 0.5f, 44 * d));
        uHi.setLocalMatrix(m);
        pHi.setShader(uHi);
        pHi.setAlpha(255);
        c.drawRoundRect(i, i, w - i, h - i, Math.max(0, r - i), Math.max(0, r - i), pHi);
    }

    /** Menu marks: a tick (kind 0) or a disclosure chevron (kind 1), centred on cx,cy. */
    void mark(Canvas c, int kind, float cx, float cy, float s, int color, float a) {
        pIcon.setStyle(Paint.Style.STROKE);
        pIcon.setStrokeWidth(s * 0.15f);
        pIcon.setColor(color);
        pIcon.setAlpha((int) ((color >>> 24) * a));
        if (kind == 0) {
            c.drawLine(cx - s * 0.42f, cy + s * 0.02f, cx - s * 0.12f, cy + s * 0.32f, pIcon);
            c.drawLine(cx - s * 0.12f, cy + s * 0.32f, cx + s * 0.44f, cy - s * 0.34f, pIcon);
        } else {
            c.drawLine(cx - s * 0.16f, cy - s * 0.34f, cx + s * 0.16f, cy, pIcon);
            c.drawLine(cx + s * 0.16f, cy, cx - s * 0.16f, cy + s * 0.34f, pIcon);
        }
    }

    static int mix(int a, int b, float t) {
        if (t <= 0) return a;
        if (t >= 1) return b;
        int aa = a >>> 24, ar = (a >> 16) & 255, ag = (a >> 8) & 255, ab = a & 255;
        int ba = b >>> 24, br = (b >> 16) & 255, bg = (b >> 8) & 255, bb = b & 255;
        return ((int) (aa + (ba - aa) * t) << 24) | ((int) (ar + (br - ar) * t) << 16)
                | ((int) (ag + (bg - ag) * t) << 8) | (int) (ab + (bb - ab) * t);
    }
}
