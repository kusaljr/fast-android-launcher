package com.f22.iosshell;

import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.SystemClock;
import android.util.Log;
import android.view.Choreographer;
import android.view.Display;
import android.view.Gravity;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;

/**
 * Light spilling from the fingerprint key onto the glass beside it: green when the finger opened the
 * phone, red when it was not recognised.
 *
 * A window of its own (the shell's accessibility overlay), because the green one has to outlive the
 * Lock Screen: that is dismissed at once, and the light fades over whatever it uncovers. It takes no
 * touches and no focus. Window, view and shaders exist for the third of a second it lasts, and
 * nothing at all is kept in between. Timing and shape come from glow() in lock.rs.
 */
final class EdgeGlow extends View implements Choreographer.FrameCallback {
    /**
     * Middle and half length of the Galaxy F22's side key as fractions of the display height. Android
     * leaves its position for apps to guess: config_sfps_sensor_props is empty on this phone. These
     * are measured on Samsung's own side view of it.
     */
    private static final float KEY_Y = 0.403f, KEY_HALF = 0.048f;

    private static final int GREEN = 0x30D158, RED = 0xFF453A;
    private static final long PANEL_MS = 700, HOLD_MS = 4000;

    private static EdgeGlow sOn;
    private static long sGreenAt = -9999;

    static boolean on() {
        return sOn != null;
    }

    /** heldMs >= 0 (tests) shows that one moment for a few seconds instead of playing. Main thread. */
    static void play(boolean rejected, int heldMs) {
        ShellService s = ShellService.inst;
        if (s == null) return;
        stop();
        WindowManager wm = s.getSystemService(WindowManager.class);
        // The key is on the right only in portrait, which the Lock Screen and Home always are.
        if (wm.getDefaultDisplay().getRotation() != Surface.ROTATION_0) return;
        int h = wm.getCurrentWindowMetrics().getBounds().height();
        EdgeGlow g = new EdgeGlow(s, wm, rejected, heldMs, h * KEY_HALF);
        WindowManager.LayoutParams lp = s.base(Math.round(g.w), Math.round(2 * g.half),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
        lp.gravity = Gravity.TOP | Gravity.RIGHT;
        lp.y = Math.round(h * KEY_Y - g.half);
        lp.setTitle("EdgeGlow");
        try {
            wm.addView(g, lp);
            sOn = g;
        } catch (RuntimeException e) {
            Log.w("IosShell", "glow: " + e);
        }
    }

    /** Heard twice for most unlocks, from One UI's message and from the unlock itself: lights up once. */
    static void recognised() {
        long now = SystemClock.uptimeMillis();
        if (now - sGreenAt < 1500) return;
        sGreenAt = now;
        play(false, -1);
    }

    static void stop() {
        EdgeGlow g = sOn;
        if (g == null) return;
        sOn = null;
        Choreographer.getInstance().removeFrameCallback(g);
        try {
            g.wm.removeViewImmediate(g);
        } catch (RuntimeException ignored) {
        }
        ShellService.gpuIdle();
    }

    private final WindowManager wm;
    private final int rejected, heldMs;
    private final float d, w, half, key;
    private final float[] f = new float[7];
    private final Paint halo = new Paint(), core = new Paint(), lip = new Paint(Paint.ANTI_ALIAS_FLAG);
    private boolean drawn;
    private long added, last;
    private float t;

    private EdgeGlow(ShellService s, WindowManager wm, boolean rejected, int heldMs, float key) {
        super(s);
        this.wm = wm;
        this.rejected = rejected ? 1 : 0;
        this.heldMs = heldMs;
        this.key = key;
        d = s.getResources().getDisplayMetrics().density;
        w = 118 * d;
        half = key + 128 * d;
        int c = rejected ? RED : GREEN, hot = mix(c, 0.16f);
        // Unit shaders, sized by the canvas: nothing is allocated while it plays.
        halo.setShader(bell(c, 0.66f));
        halo.setDither(true);
        core.setShader(bell(hot, 0.78f));
        core.setDither(true);
        int glint = 0xFF000000 | mix(c, 0.84f), body = 0xFF000000 | mix(c, 0.22f);
        lip.setShader(new LinearGradient(0, -1, 0, 1, new int[] {body & 0xFFFFFF, body, glint, glint, body, body & 0xFFFFFF},
                new float[] {0f, 0.26f, 0.44f, 0.56f, 0.74f, 1f}, Shader.TileMode.CLAMP));
    }

    /** rgb, that much of the way to white. */
    private static int mix(int rgb, float white) {
        int out = 0;
        for (int sh = 0; sh <= 16; sh += 8) {
            int v = rgb >> sh & 255;
            out |= Math.round(v + (255 - v) * white) << sh;
        }
        return out;
    }

    /** A soft round light of radius 1: a Gaussian, let down to exactly nothing at the rim. */
    private static Shader bell(int rgb, float peak) {
        int n = 12;
        int[] c = new int[n];
        for (int i = 0; i < n; i++) {
            float r = i / (n - 1f);
            float a = (float) Math.exp(-4.2f * r * r) * (1f - r * r);
            c[i] = Math.round(255f * peak * a) << 24 | rgb;
        }
        return new RadialGradient(0, 0, 1, c, null, Shader.TileMode.CLAMP);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        added = System.nanoTime();
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    public void doFrame(long now) {
        if (sOn != this) return;
        // Woken by the finger, the phone is unlocked before the panel is lit: wait for eyes to see it.
        boolean dark = getDisplay() != null && getDisplay().getState() != Display.STATE_ON
                && System.nanoTime() - added < PANEL_MS * 1_000_000L;
        if (heldMs >= 0) {
            t = heldMs * 1e-3f;
            if (System.nanoTime() - added > HOLD_MS * 1_000_000L) {
                stop();
                return;
            }
        } else if (drawn && !dark) {
            // A frame lost to the unlock underneath stretches the light instead of cutting it short.
            if (last != 0) t += Math.max(0f, Math.min((now - last) * 1e-9f, 1f / 45f));
            last = now;
        }
        if (Core.nativeGlow(rejected, t, f) == 0) {
            stop();
            return;
        }
        invalidate();
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    protected void onDraw(Canvas c) {
        drawn = true;
        light(c, halo, f[0], w * f[1], half * f[3]);
        light(c, core, f[2], 40 * d * f[1], (key + 34 * d) * f[3]);
        // The bezel itself catching the light: a lens a few pixels deep, brightest beside the finger.
        int a = Math.round(255 * f[4]);
        if (a == 0) return;
        int save = c.save();
        c.translate(getWidth(), getHeight() * 0.5f);
        c.scale(2.6f * d, (key + 22 * d) * f[5]);
        lip.setAlpha(a);
        c.drawCircle(0, 0, 1, lip);
        c.restoreToCount(save);
    }

    private void light(Canvas c, Paint p, float alpha, float rx, float ry) {
        int a = Math.round(255 * alpha);
        if (a == 0) return;
        int save = c.save();
        c.translate(getWidth(), getHeight() * 0.5f);
        c.scale(rx, ry);
        p.setAlpha(a);
        c.drawRect(-1, -1, 0, 1, p);
        c.restoreToCount(save);
    }
}
