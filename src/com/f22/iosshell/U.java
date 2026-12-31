package com.f22.iosshell;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LightingColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.text.TextPaint;
import android.view.Choreographer;
import android.view.View;

/** Shared metrics, paints and drawing helpers. UI thread only. */
final class U {
    static float d;
    static int icon, pad, sw, sh;
    static Typeface regular, medium, semi, bold;
    static Path squircle;

    static final Paint bmp = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    static final Paint dim = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    static final Paint fade = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    static final TextPaint label = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    static final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    static final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    static final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    static final Paint glass = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    static final RectF r = new RectF();
    static final Rect ri = new Rect();
    static final Path path = new Path();

    static Bitmap blur;
    private static BitmapShader blurShader;
    private static final Matrix m = new Matrix();
    private static final int[] loc = new int[2];

    static final int BLUE = 0xFF0A84FF, RED = 0xFFFF453A;

    static void init(Context c, int w, int h) {
        d = c.getResources().getDisplayMetrics().density;
        sw = w;
        sh = h;
        icon = Math.round(60 * d);
        pad = Math.round(6 * d);
        regular = Typeface.create(Typeface.DEFAULT, 400, false);
        medium = Typeface.create(Typeface.DEFAULT, 500, false);
        semi = Typeface.create(Typeface.DEFAULT, 600, false);
        bold = Typeface.create(Typeface.DEFAULT, 700, false);
        squircle = squircle(icon);
        dim.setColorFilter(new LightingColorFilter(0xFFA8A8A8, 0));
        label.setColor(0xFFFFFFFF);
        label.setTextSize(12 * d);
        label.setTypeface(medium);
        label.setTextAlign(Paint.Align.CENTER);
        label.setShadowLayer(2.5f * d, 0, 0.8f * d, 0x73000000);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
    }

    /** The id of the panel's fastest mode at its present size (90 Hz on the F22), or 0. */
    static int fastest(android.view.Display disp) {
        if (disp == null) return 0;
        android.view.Display.Mode best = disp.getMode();
        for (android.view.Display.Mode m : disp.getSupportedModes()) {
            if (m.getPhysicalWidth() == best.getPhysicalWidth() && m.getPhysicalHeight() == best.getPhysicalHeight()
                    && m.getRefreshRate() > best.getRefreshRate()) best = m;
        }
        return best.getModeId();
    }

    /** For the bundled apps, which can be started in a process that never showed the Home Screen. */
    static void ensure(Context c) {
        if (d != 0) return;
        Rect b = c.getSystemService(android.view.WindowManager.class).getCurrentWindowMetrics().getBounds();
        init(c, b.width(), b.height());
    }

    static int dp(float v) {
        return Math.round(v * d);
    }

    /** Continuous-curvature icon outline; the geometry comes from the Rust core. */
    static Path squircle(float size) {
        float[] p = Core.nativeSquirclePoints(size, 200);
        Path out = new Path();
        out.moveTo(p[0], p[1]);
        for (int i = 2; i < p.length; i += 2) out.lineTo(p[i], p[i + 1]);
        out.close();
        return out;
    }

    static void setBlur(Bitmap b) {
        blur = b;
        blurShader = b == null ? null : new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
    }

    /** Vertical specular gradient for a glass rim: bright top hairline, faint bottom edge. */
    static Shader rim(float top, float bottom) {
        return new LinearGradient(0, top, 0, bottom,
                new int[] {0xA6FFFFFF, 0x24FFFFFF, 0x14FFFFFF, 0x47FFFFFF},
                new float[] {0f, 0.28f, 0.72f, 1f}, Shader.TileMode.CLAMP);
    }

    /**
     * Frosted glass: the pre-blurred wallpaper sampled in screen space, a tint on top,
     * then an inner border whose gradient reads as a specular highlight.
     */
    static void glass(Canvas c, View v, RectF rc, float rad, int tint, Shader rim) {
        if (blurShader != null) {
            v.getLocationInWindow(loc);
            m.setScale((float) sw / blur.getWidth(), (float) sh / blur.getHeight());
            // Where the view rests: dock and search pill are drawn once and then slid into place.
            m.postTranslate(-loc[0], v.getTranslationY() - loc[1]);
            blurShader.setLocalMatrix(m);
            glass.setShader(blurShader);
            c.drawRoundRect(rc, rad, rad, glass);
        }
        fill.setColor(tint);
        c.drawRoundRect(rc, rad, rad, fill);
        if (rim != null) {
            float w = Math.max(1f, 0.8f * d);
            stroke.setStrokeWidth(w);
            stroke.setColor(0xFFFFFFFF);
            stroke.setShader(rim);
            float i = w / 2;
            c.drawRoundRect(rc.left + i, rc.top + i, rc.right - i, rc.bottom - i, rad - i, rad - i, stroke);
            stroke.setShader(null);
        }
    }

    static final int G_SEARCH = 0, G_DOCK = 1, G_INFO = 2, G_MINUS = 3, G_TRASH = 4, G_PLUS = 5,
            G_PLUS_SQ = 6, G_EDIT = 7, G_CHECK = 8, G_NEXT = 9, G_BACK = 10, G_CLOSE = 11,
            G_SMALL = 12, G_MEDIUM = 13, G_LARGE = 14, G_PHONE = 15, G_NONE = -1;

    /** Line glyphs in the spirit of SF Symbols, drawn in an s x s box centred on (cx, cy). */
    static void glyph(Canvas c, int g, float cx, float cy, float s, int color) {
        Paint p = stroke;
        p.setColor(color);
        p.setStrokeWidth(s * 0.095f);
        float h = s / 2;
        switch (g) {
            case G_SEARCH:
                c.drawCircle(cx - s * 0.08f, cy - s * 0.08f, s * 0.30f, p);
                c.drawLine(cx + s * 0.15f, cy + s * 0.15f, cx + s * 0.40f, cy + s * 0.40f, p);
                break;
            case G_DOCK:
                c.drawRoundRect(cx - h * 0.9f, cy - h * 0.7f, cx + h * 0.9f, cy + h * 0.7f, s * 0.14f, s * 0.14f, p);
                c.drawLine(cx - h * 0.45f, cy + h * 0.32f, cx + h * 0.45f, cy + h * 0.32f, p);
                break;
            case G_INFO:
                c.drawCircle(cx, cy, h * 0.86f, p);
                c.drawLine(cx, cy - h * 0.08f, cx, cy + h * 0.42f, p);
                c.drawPoint(cx, cy - h * 0.42f, p);
                break;
            case G_MINUS:
                c.drawCircle(cx, cy, h * 0.86f, p);
                c.drawLine(cx - h * 0.4f, cy, cx + h * 0.4f, cy, p);
                break;
            case G_TRASH:
                c.drawLine(cx - h * 0.8f, cy - h * 0.55f, cx + h * 0.8f, cy - h * 0.55f, p);
                c.drawLine(cx - h * 0.25f, cy - h * 0.85f, cx + h * 0.25f, cy - h * 0.85f, p);
                path.rewind();
                path.moveTo(cx - h * 0.6f, cy - h * 0.55f);
                path.lineTo(cx - h * 0.48f, cy + h * 0.85f);
                path.lineTo(cx + h * 0.48f, cy + h * 0.85f);
                path.lineTo(cx + h * 0.6f, cy - h * 0.55f);
                c.drawPath(path, p);
                break;
            case G_PLUS_SQ:
                c.drawRoundRect(cx - h * 0.82f, cy - h * 0.82f, cx + h * 0.82f, cy + h * 0.82f, s * 0.2f, s * 0.2f, p);
                c.drawLine(cx - h * 0.38f, cy, cx + h * 0.38f, cy, p);
                c.drawLine(cx, cy - h * 0.38f, cx, cy + h * 0.38f, p);
                break;
            case G_PLUS:
                c.drawLine(cx - h * 0.7f, cy, cx + h * 0.7f, cy, p);
                c.drawLine(cx, cy - h * 0.7f, cx, cy + h * 0.7f, p);
                break;
            case G_EDIT:
                c.drawRoundRect(cx - h * 0.58f, cy - h * 0.9f, cx + h * 0.58f, cy + h * 0.9f, s * 0.14f, s * 0.14f, p);
                p.setStrokeWidth(s * 0.14f);
                for (int i = 0; i < 4; i++) {
                    c.drawPoint(cx + (i % 2 == 0 ? -1 : 1) * h * 0.22f, cy + (i / 2 == 0 ? -0.36f : 0.08f) * h, p);
                }
                break;
            case G_CHECK:
                path.rewind();
                path.moveTo(cx - h * 0.62f, cy + h * 0.05f);
                path.lineTo(cx - h * 0.18f, cy + h * 0.5f);
                path.lineTo(cx + h * 0.66f, cy - h * 0.5f);
                c.drawPath(path, p);
                break;
            case G_NEXT:
            case G_BACK: {
                float k = g == G_NEXT ? 1 : -1;
                path.rewind();
                path.moveTo(cx - k * h * 0.25f, cy - h * 0.6f);
                path.lineTo(cx + k * h * 0.3f, cy);
                path.lineTo(cx - k * h * 0.25f, cy + h * 0.6f);
                c.drawPath(path, p);
                break;
            }
            case G_CLOSE:
                c.drawLine(cx - h * 0.5f, cy - h * 0.5f, cx + h * 0.5f, cy + h * 0.5f, p);
                c.drawLine(cx + h * 0.5f, cy - h * 0.5f, cx - h * 0.5f, cy + h * 0.5f, p);
                break;
            case G_SMALL:
                c.drawRoundRect(cx - h * 0.5f, cy - h * 0.5f, cx + h * 0.5f, cy + h * 0.5f, s * 0.14f, s * 0.14f, p);
                break;
            case G_MEDIUM:
                c.drawRoundRect(cx - h * 0.9f, cy - h * 0.45f, cx + h * 0.9f, cy + h * 0.45f, s * 0.14f, s * 0.14f, p);
                break;
            case G_LARGE:
                c.drawRoundRect(cx - h * 0.85f, cy - h * 0.85f, cx + h * 0.85f, cy + h * 0.85f, s * 0.18f, s * 0.18f, p);
                break;
            case G_PHONE:
                c.drawRoundRect(cx - h * 0.5f, cy - h * 0.9f, cx + h * 0.5f, cy + h * 0.9f, s * 0.14f, s * 0.14f, p);
                c.drawLine(cx - h * 0.14f, cy - h * 0.62f, cx + h * 0.14f, cy - h * 0.62f, p);
                break;
            default:
                break;
        }
    }

    static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : v > hi ? hi : v;
    }

    static int alpha(int color, float a) {
        return (Math.round((color >>> 24) * clamp(a, 0, 1)) << 24) | (color & 0xFFFFFF);
    }

    /** One float driven by the Rust spring solver, stepped on vsync. */
    abstract static class Spring implements Choreographer.FrameCallback {
        final float[] s = new float[2];
        float target, k = 300, z = 1, eps = 0.002f;
        boolean running;
        private long last;

        void to(float t) {
            target = t;
            if (!running) {
                running = true;
                last = 0;
                Choreographer.getInstance().postFrameCallback(this);
            }
        }

        void stop() {
            if (running) {
                running = false;
                Choreographer.getInstance().removeFrameCallback(this);
            }
        }

        void snap(float v) {
            stop();
            s[0] = v;
            s[1] = 0;
            target = v;
        }

        @Override
        public void doFrame(long t) {
            if (!running) return;
            // After a slow frame, ease on rather than leaping to where the animation
            // "should" be: a brief slow-down reads as smooth, a jump reads as a stutter.
            float dt = last == 0 ? 1 / 90f : Math.min((t - last) * 1e-9f, 1 / 55f);
            last = t;
            boolean done = Core.spring(s, target, k, z, dt, eps);
            running = !done;
            if (!done) Choreographer.getInstance().postFrameCallback(this);
            on(s[0], done);
        }

        abstract void on(float v, boolean done);
    }

    private static Handler bgHandler;
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static CameraManager sharedCm;
    private static volatile String sharedTorchId;
    private static volatile boolean torchSearched;

    /** Shared lightweight background handler for coalesced IPC writes (sliders, one-time probes). */
    static synchronized Handler bg() {
        if (bgHandler == null) {
            HandlerThread t = new HandlerThread("shell-io");
            t.start();
            bgHandler = new Handler(t.getLooper());
        }
        return bgHandler;
    }

    /**
     * Process-wide CameraManager from the application context. Avoids per-Activity CameraManager
     * instances that spawn permanent CameraManager threads on Samsung One UI.
     */
    static CameraManager cameraManager(Context c) {
        if (sharedCm == null && c != null) {
            sharedCm = c.getApplicationContext().getSystemService(CameraManager.class);
        }
        return sharedCm;
    }

    static String torchId() {
        return sharedTorchId;
    }

    /** Resolves the back-facing flash camera id once off the UI thread, then runs onReady on UI. */
    static void torchIdAsync(Context c, Runnable onReady) {
        if (torchSearched) {
            if (onReady != null) onReady.run();
            return;
        }
        final CameraManager cm = cameraManager(c);
        if (cm == null) return;
        bg().post(() -> {
            if (!torchSearched) {
                try {
                    for (String id : cm.getCameraIdList()) {
                        CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                        Boolean fl = cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                        Integer face = cc.get(CameraCharacteristics.LENS_FACING);
                        if (Boolean.TRUE.equals(fl) && face != null && face == CameraCharacteristics.LENS_FACING_BACK) {
                            sharedTorchId = id;
                            break;
                        }
                    }
                } catch (Throwable ignored) {
                }
                torchSearched = true;
            }
            if (onReady != null) mainHandler.post(onReady);
        });
    }

    private U() {}
}
