package com.f22.iosshell;

import android.graphics.Canvas;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;

import java.util.ArrayList;

/**
 * One home page. App icons are drawn straight onto the canvas (no per-icon views);
 * widgets are real child views positioned on the same 4x6 grid.
 */
final class PageView extends ViewGroup {
    final HomeActivity a;
    final ArrayList<Item> items = new ArrayList<>();

    private Item pressed, down;
    private float sx, sy, rawX, rawY;
    private long began = -1;
    private boolean moved, longFired, dragging, badge;
    private final int slop;

    private final U.Spring press = new U.Spring() {
        @Override
        void on(float v, boolean done) {
            if (done && target == 1f) pressed = null;
            invalidate();
        }
    };

    private final Runnable longPress = this::fireLongPress;
    private final Runnable startDrag = this::fireDrag;

    private void fireLongPress() {
        longFired = true;
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        release();
        if (down == null) {
            a.setEdit(true);
        } else if (down.type == Item.APP) {
            int[] o = new int[2];
            getLocationInWindow(o);
            a.showAppMenu(down.app, o[0] + down.tx + (a.cellW - U.icon) / 2, o[1] + down.ty, U.icon, HomeActivity.SRC_HOME);
        } else {
            a.showWidgetMenu(down);
        }
    }

    private void fireDrag() {
        if (down == null || !a.edit) return;
        dragging = true;
        getParent().requestDisallowInterceptTouchEvent(true);
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        a.dragStart(down, rawX, rawY);
    }

    PageView(HomeActivity a) {
        super(a);
        this.a = a;
        slop = ViewConfiguration.get(a).getScaledTouchSlop();
        setWillNotDraw(false);
        setClipChildren(false);
        setClipToPadding(false);
        press.s[0] = 1;
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        setMeasuredDimension(MeasureSpec.getSize(wSpec), MeasureSpec.getSize(hSpec));
        for (int i = 0; i < items.size(); i++) {
            Item it = items.get(i);
            if (it.view == null || it.view.getParent() != this) continue;
            it.view.measure(MeasureSpec.makeMeasureSpec(a.blockW(it.sx), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(a.blockH(it.sy), MeasureSpec.EXACTLY));
        }
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        for (int i = 0; i < items.size(); i++) {
            Item it = items.get(i);
            if (it.view == null || it.view.getParent() != this) continue;
            int x = Math.round(it.tx + (a.cellW - U.icon) / 2), y = Math.round(it.ty);
            it.view.layout(x, y, x + a.blockW(it.sx), y + a.blockH(it.sy));
        }
    }

    static float jiggle(long now, int i) {
        return (float) Math.sin(now * 0.0235 + (i % 2 == 0 ? 0 : Math.PI) + i * 0.9) * 1.6f;
    }

    @Override
    protected void dispatchDraw(Canvas c) {
        super.dispatchDraw(c);
        boolean edit = a.edit;
        long now = edit ? SystemClock.uptimeMillis() : 0;
        float inset = (a.cellW - U.icon) / 2;
        for (int i = 0, n = items.size(); i < n; i++) {
            Item it = items.get(i);
            if (it.type != Item.APP) {
                if (edit) HomeActivity.drawBadge(c, it.x + inset + U.dp(2), it.y + U.dp(2));
                continue;
            }
            if (it == a.dragItem || it.app == null || a.reveal.draw(c, this, it)) continue;
            if (a.flying(it.app)) {
                a.drawLabel(c, it.app, it.x + a.cellW / 2, it.y + U.icon + U.dp(17.5f));
                continue;
            }
            boolean p = it == pressed;
            a.drawApp(c, it.app, it.x + inset, it.y, U.icon, p ? press.s[0] : 1f,
                    edit ? jiggle(now, i) : 0f, true, edit, p && press.target < 1f);
        }
    }

    private Item hit(float x, float y) {
        float inset = (a.cellW - U.icon) / 2;
        for (int i = items.size() - 1; i >= 0; i--) {
            Item it = items.get(i);
            float w = it.type == Item.APP ? a.cellW : a.blockW(it.sx) + 2 * inset;
            float h = it.type == Item.APP ? U.icon + U.dp(24) : a.blockH(it.sy);
            if (x >= it.tx && x < it.tx + w && y >= it.ty - U.dp(6) && y < it.ty + h) return it;
        }
        return null;
    }

    private boolean onBadge(Item it, float x, float y) {
        float bx = it.tx + (a.cellW - U.icon) / 2 + U.dp(2), by = it.ty + U.dp(2);
        return Math.hypot(x - bx, y - by) < U.dp(17);
    }

    private void begin(MotionEvent e) {
        if (e.getDownTime() == began) return;
        began = e.getDownTime();
        sx = e.getX();
        sy = e.getY();
        rawX = e.getRawX();
        rawY = e.getRawY();
        down = hit(sx, sy);
        moved = longFired = dragging = false;
        badge = a.edit && down != null && onBadge(down, sx, sy);
        if (a.edit) {
            if (down != null && !badge) postDelayed(startDrag, 140);
        } else {
            if (down != null && down.type == Item.APP) {
                pressed = down;
                press.k = 900;
                press.z = 1;
                press.to(0.88f);
            }
            postDelayed(longPress, 430);
        }
    }

    private void release() {
        if (pressed != null) {
            press.k = 520;
            press.z = 0.5f;
            press.to(1f);
        }
    }

    private void cancelTimers() {
        removeCallbacks(longPress);
        removeCallbacks(startDrag);
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                begin(e);
                return a.edit;
            case MotionEvent.ACTION_MOVE:
                if (!moved && Math.hypot(e.getX() - sx, e.getY() - sy) > slop) {
                    moved = true;
                    cancelTimers();
                }
                return longFired;
            default:
                cancelTimers();
                return longFired;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                begin(e);
                return true;
            case MotionEvent.ACTION_MOVE:
                rawX = e.getRawX();
                rawY = e.getRawY();
                if (dragging) {
                    a.dragMove(rawX, rawY);
                } else if (!moved && Math.hypot(e.getX() - sx, e.getY() - sy) > slop) {
                    moved = true;
                    cancelTimers();
                    release();
                }
                return true;
            case MotionEvent.ACTION_UP:
                cancelTimers();
                if (dragging) a.dragEnd();
                else if (!moved && !longFired) tap();
                release();
                dragging = false;
                return true;
            case MotionEvent.ACTION_CANCEL:
                cancelTimers();
                if (dragging) a.dragEnd();
                release();
                dragging = false;
                return true;
            default:
                return true;
        }
    }

    private void tap() {
        if (a.edit) {
            if (down == null) a.setEdit(false);
            else if (badge) a.removeItem(down);
            else if (down.type != Item.APP) a.showWidgetMenu(down);
            return;
        }
        if (down == null) return;
        if (down.type == Item.APP) a.launch(down.app, this, down.tx + (a.cellW - U.icon) / 2, down.ty, U.icon);
        else if (down.type == Item.BUILTIN) a.openBuiltin(down);
    }

    /** Screen rectangle of a widget block, for anchoring its menu. */
    void blockOnScreen(Item it, android.graphics.RectF out) {
        int[] o = new int[2];
        getLocationInWindow(o);
        float x = o[0] + it.tx + (a.cellW - U.icon) / 2, y = o[1] + it.ty;
        out.set(x, y, x + a.blockW(it.sx), y + a.blockH(it.sy));
    }

    void cancelPress() {
        cancelTimers();
        release();
    }

    static void detach(View v) {
        if (v != null && v.getParent() instanceof ViewGroup) ((ViewGroup) v.getParent()).removeView(v);
    }
}
