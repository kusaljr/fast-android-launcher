package com.f22.iosshell;

import android.graphics.Canvas;
import android.graphics.LightingColorFilter;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

/** Floating liquid-glass dock holding up to four pinned apps. */
final class DockView extends View {
    private final HomeActivity a;
    private final RectF rc = new RectF();
    private Shader rim;
    private App pressed, down;
    private float sx, sy;
    private boolean moved, longFired, swiped;
    private final int slop;

    private final U.Spring press = new U.Spring() {
        @Override
        void on(float v, boolean done) {
            if (done && target == 1f) pressed = null;
            invalidate();
        }
    };

    private final Runnable longPress = () -> {
        longFired = true;
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        release();
        HomeActivity act = (HomeActivity) getContext();
        if (down == null) {
            act.setEdit(true);
            return;
        }
        int[] o = new int[2];
        getLocationInWindow(o);
        act.showAppMenu(down, o[0] + left(act.dock.indexOf(down)), o[1] + top(), U.icon, HomeActivity.SRC_DOCK);
    };

    DockView(HomeActivity a) {
        super(a);
        this.a = a;
        slop = ViewConfiguration.get(a).getScaledTouchSlop();
        press.s[0] = 1;
    }

    float left(int i) {
        float cell = getWidth() / 4f;
        return (4 - a.dock.size()) * cell / 2 + i * cell + (cell - U.icon) / 2;
    }

    float top() {
        return (getHeight() - U.icon) / 2f;
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        rim = U.rim(0, h);
    }

    @Override
    protected void onDraw(Canvas c) {
        rc.set(0, 0, getWidth(), getHeight());
        U.glass(c, this, rc, U.dp(34), U.blur != null ? 0x38FFFFFF : 0x4DFFFFFF, rim);
        boolean edit = a.edit;
        long now = edit ? SystemClock.uptimeMillis() : 0;
        for (int i = 0; i < a.dock.size(); i++) {
            App app = a.dock.get(i);
            if (a.flying(app)) continue;
            boolean p = app == pressed;
            a.drawApp(c, app, left(i), top(), U.icon, p ? press.s[0] : 1f,
                    edit ? PageView.jiggle(now, i + 1) : 0f, false, edit, p && press.target < 1f);
        }
    }

    private App hit(float x) {
        for (int i = 0; i < a.dock.size(); i++) {
            float l = left(i);
            if (x >= l - U.dp(12) && x < l + U.icon + U.dp(12)) return a.dock.get(i);
        }
        return null;
    }

    private void release() {
        if (pressed != null) {
            press.k = 520;
            press.z = 0.5f;
            press.to(1f);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                sx = e.getX();
                sy = e.getY();
                down = hit(sx);
                moved = longFired = swiped = false;
                if (!a.edit) {
                    if (down != null) {
                        pressed = down;
                        press.k = 900;
                        press.z = 1;
                        press.to(0.88f);
                    }
                    postDelayed(longPress, 430);
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if (!moved && Math.hypot(e.getX() - sx, e.getY() - sy) > slop) {
                    moved = true;
                    removeCallbacks(longPress);
                    release();
                }
                // A swipe up that starts on the dock, just above the system's gesture
                // strip, opens the App Switcher too.
                float up = sy - e.getY();
                if (moved && !swiped && !longFired && !a.edit && up > U.dp(34)
                        && up > Math.abs(e.getX() - sx) * 1.5f) {
                    swiped = true;
                    a.appSwitcher();
                }
                return true;
            case MotionEvent.ACTION_UP:
                removeCallbacks(longPress);
                if (!moved && !longFired && down != null) {
                    if (a.edit) {
                        float bx = left(a.dock.indexOf(down)) + U.dp(2), by = top() + U.dp(2);
                        if (Math.hypot(sx - bx, sy - by) < U.dp(17)) a.unpin(down);
                    } else {
                        a.launch(down, this, left(a.dock.indexOf(down)), top(), U.icon);
                    }
                }
                release();
                return true;
            default:
                removeCallbacks(longPress);
                release();
                return true;
        }
    }
}

/** The capsule above the dock: "Search" at rest, page dots while the pages move. */
final class PillView extends View {
    private final HomeActivity a;
    private final RectF rc = new RectF();
    private Shader rim;
    private float page, mix, mixTarget;
    private int pages = 1;
    private long last;

    PillView(HomeActivity a) {
        super(a);
        this.a = a;
        setOnClickListener(v -> a.openSpotlight(false));
    }

    void set(float page, int pages) {
        this.page = page;
        this.pages = pages;
        invalidate();
    }

    void dots(boolean on) {
        mixTarget = on ? 1 : 0;
        last = 0;
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        rim = U.rim(0, h);
    }

    @Override
    protected void onDraw(Canvas c) {
        if (mix != mixTarget) {
            long now = SystemClock.uptimeMillis();
            float dt = last == 0 ? 0.011f : (now - last) / 1000f;
            last = now;
            // Dots appear fast, linger, then melt back into the Search label.
            float step = dt * (mixTarget > mix ? 9f : 4.5f);
            mix = mixTarget > mix ? Math.min(mixTarget, mix + step) : Math.max(mixTarget, mix - step);
            postInvalidateOnAnimation();
        }
        float h = getHeight(), cx = getWidth() / 2f, cy = h / 2f;
        float gap = U.dp(15), dot = U.dp(3.6f);
        float wSearch = U.dp(86), wDots = Math.max(U.dp(52), (pages - 1) * gap + U.dp(28));
        float w = wSearch + (wDots - wSearch) * mix;
        rc.set(cx - w / 2, 0, cx + w / 2, h);
        U.glass(c, this, rc, h / 2, U.blur != null ? 0x30FFFFFF : 0x40FFFFFF, rim);

        if (mix < 1f) {
            int col = U.alpha(0xFFFFFFFF, 1 - mix);
            U.text.setTypeface(U.medium);
            U.text.setTextSize(U.dp(13));
            U.text.setColor(col);
            U.text.setTextAlign(Paint.Align.LEFT);
            float tw = U.text.measureText("Search"), g = U.dp(11);
            float x = cx - (g + U.dp(5) + tw) / 2;
            U.glyph(c, U.G_SEARCH, x + g / 2, cy, g, col);
            c.drawText("Search", x + g + U.dp(5), cy + U.dp(4.6f), U.text);
        }
        if (mix > 0f) {
            float x0 = cx - (pages - 1) * gap / 2;
            for (int i = 0; i < pages; i++) {
                float near = U.clamp(1 - Math.abs(page - i), 0, 1);
                U.fill.setColor(U.alpha(0xFFFFFFFF, (0.34f + 0.66f * near) * mix));
                c.drawCircle(x0 + i * gap, cy, dot, U.fill);
            }
        }
    }
}

/**
 * Full-screen frosted layer behind the home content. It fades in the pre-blurred
 * wallpaper as you slide into the App Library or open Spotlight / a sheet.
 */
final class Backdrop extends View {
    private float blurA, dimA, scrimA;
    private int shade = -1;
    private final RectF rc = new RectF();

    Backdrop(HomeActivity a) {
        super(a);
    }

    void set(float blur, float dim) {
        if (blur == blurA && dim == dimA) return;
        blurA = blur;
        dimA = dim;
        invalidate();
    }

    /** Flat dark veil over the bare wallpaper, matched to the one behind system Recents. */
    void scrim(float a) {
        if (a == scrimA) return;
        scrimA = a;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        if (scrimA > 0.004f) c.drawColor(U.alpha(0xFF151515, scrimA));
        if (blurA <= 0.004f && dimA <= 0.004f) return;
        if (U.blur == null) {
            c.drawColor(U.alpha(0xFF000000, Math.min(0.82f, dimA * 1.7f)));
            return;
        }
        // One blended full-screen quad: the darkening rides along as a colour multiply
        // instead of a second full-screen pass.
        int level = Math.round(255 * (1 - U.clamp(dimA / Math.max(blurA, 0.001f), 0, 1)));
        if (level != shade) {
            shade = level;
            U.fade.setColorFilter(level >= 255 ? null : new LightingColorFilter(0xFF000000 | level * 0x010101, 0));
        }
        rc.set(0, 0, getWidth(), getHeight());
        U.fade.setAlpha(Math.round(255 * U.clamp(blurA, 0, 1)));
        c.drawBitmap(U.blur, null, rc, U.fade);
    }
}

/** "+" and "Done" capsules shown while the home screen is in jiggle mode. */
final class EditBar extends View {
    private final HomeActivity a;
    private final RectF plus = new RectF(), done = new RectF();
    private Shader rim;
    private int hot;

    EditBar(HomeActivity a) {
        super(a);
        this.a = a;
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        float m = U.dp(18), bh = U.dp(34);
        plus.set(m, h - bh, m + U.dp(52), h);
        done.set(w - m - U.dp(72), h - bh, w - m, h);
        rim = U.rim(h - bh, h);
    }

    @Override
    protected void onDraw(Canvas c) {
        float r = plus.height() / 2;
        U.glass(c, this, plus, r, hot == 1 ? 0x70FFFFFF : 0x4DFFFFFF, rim);
        U.glyph(c, U.G_PLUS, plus.centerX(), plus.centerY(), U.dp(17), 0xFFFFFFFF);
        U.glass(c, this, done, r, hot == 2 ? 0x70FFFFFF : 0x4DFFFFFF, rim);
        U.text.setTypeface(U.semi);
        U.text.setTextSize(U.dp(15));
        U.text.setColor(0xFFFFFFFF);
        U.text.setTextAlign(Paint.Align.CENTER);
        c.drawText("Done", done.centerX(), done.centerY() + U.dp(5.2f), U.text);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int h = plus.contains(e.getX(), e.getY()) ? 1 : done.contains(e.getX(), e.getY()) ? 2 : 0;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (h == 0) return false;
                hot = h;
                invalidate();
                return true;
            case MotionEvent.ACTION_UP:
                if (h == hot && h == 1) a.showWidgetSheet();
                else if (h == hot && h == 2) a.setEdit(false);
                hot = 0;
                invalidate();
                return true;
            case MotionEvent.ACTION_CANCEL:
                hot = 0;
                invalidate();
                return true;
            default:
                return true;
        }
    }
}

/** Draws whatever is being dragged in jiggle mode, above everything else. */
final class DragLayer extends View {
    private final HomeActivity a;
    private final RectF rc = new RectF();

    DragLayer(HomeActivity a) {
        super(a);
        this.a = a;
    }

    @Override
    protected void onDraw(Canvas c) {
        Item it = a.dragItem;
        if (it == null) return;
        if (it.type == Item.APP) {
            if (it.app != null) {
                a.drawApp(c, it.app, a.dragX - U.icon / 2f, a.dragY - U.icon / 2f, U.icon, 1.16f, 0, false, false, false);
            }
        } else {
            float w = a.blockW(it.sx), h = a.blockH(it.sy);
            rc.set(a.dragX - w / 2, a.dragY - h / 2, a.dragX + w / 2, a.dragY + h / 2);
            U.fill.setColor(0x33FFFFFF);
            c.drawRoundRect(rc, U.dp(22), U.dp(22), U.fill);
            U.stroke.setColor(0xB3FFFFFF);
            U.stroke.setStrokeWidth(U.dp(1.5f));
            c.drawRoundRect(rc, U.dp(22), U.dp(22), U.stroke);
        }
    }
}
