package com.f22.iosshell;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

/**
 * The song as a light that travels along the wallpaper's own ridge (found by lock.rs, once per wallpaper).
 *
 * It runs from one of the cover's two main colours to the other. The glow is blurred only once, by
 * {@link LockWall}: a frame is four textured quads, and there is none unless it would look different.
 * The view is no taller than the ridge, so nothing else on the Lock Screen is touched when it moves.
 */
final class LockLight extends View {
    private final float d;
    private final Paint line = new Paint(Paint.FILTER_BITMAP_FLAG), rest = new Paint(Paint.FILTER_BITMAP_FLAG),
            head = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF to = new RectF();
    private final float[] now = new float[3];
    private LockWall look;
    private int from, until;
    private float at;
    /** As last drawn: where, how bright, how large. */
    private float wasX, wasGlow, wasSize;

    LockLight(Context c) {
        super(c);
        U.ensure(c);
        d = U.d;
        ink(0xFFECECEC, 0xFFECECEC);
        setAlpha(0);
    }

    /** The cover's colours, at the left edge and at the right one. */
    void ink(int a, int b) {
        from = a;
        until = b;
        line.setShader(new LinearGradient(0, 0, Math.max(1, getWidth()), 0, a, b, Shader.TileMode.CLAMP));
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        if (w != ow) ink(from, until);
    }

    /** null, or a look without a ridge: nothing to travel along. */
    void look(LockWall l) {
        look = l != null && l.line != null ? l : null;
        requestLayout();
        invalidate();
    }

    int top() {
        return look == null ? 0 : look.lineTop;
    }

    int height() {
        return look == null ? 0 : look.line.getHeight();
    }

    void show(float alpha) {
        setAlpha(look == null || alpha <= 0.01f ? 0 : alpha);
    }

    boolean shown() {
        return getAlpha() > 0;
    }

    /** Whether a finger here has hold of the light. */
    boolean near(float x, float y) {
        if (!shown() || Math.abs(x - at * getWidth()) > 34 * d) return false;
        return Math.abs(y - now[0] * look.height) < 30 * d;
    }

    void move(float at, float clock, float energy) {
        this.at = at;
        if (look == null) return;
        Core.nativeLight(look.ridge, at, clock, energy, now);
        if (!shown() || Math.abs(at * getWidth() - wasX) < 0.2f && Math.abs(now[1] - wasGlow) < 0.012f
                && Math.abs(now[2] - wasSize) < 0.01f) return;
        invalidate();
    }

    @Override
    public boolean hasOverlappingRendering() {
        return false;
    }

    @Override
    protected void onDraw(Canvas c) {
        if (look == null) return;
        float w = getWidth(), h = getHeight(), x = at * w;
        wasX = x;
        wasGlow = now[1];
        wasSize = now[2];
        c.save();
        c.clipRect(x, 0, w, h);
        rest.setColor(0x47FFFFFF);
        c.drawBitmap(look.thin, 0, 0, rest);
        c.restore();
        if (x < 1) return;
        line.setAlpha(Math.round(255 * now[1]));
        c.save();
        c.clipRect(0, 0, x, h);
        c.drawBitmap(look.line, 0, 0, line);
        rest.setColor(0x80FFFFFF); // white hot in the middle, the cover's colour around it
        c.drawBitmap(look.thin, 0, 0, rest);
        c.restore();
        float y = now[0] * look.height - look.lineTop, r = LockWall.GLOW * d * 0.88f * now[2];
        to.set(x - r, y - r, x + r, y + r);
        head.setColor(mix(from, until, at));
        c.drawBitmap(look.head, null, to, head);
    }

    static int mix(int a, int b, float p) {
        int out = 0;
        for (int s = 0; s < 32; s += 8) out |= Math.round((a >>> s & 255) + ((b >>> s & 255) - (a >>> s & 255)) * p) << s;
        return out;
    }
}
