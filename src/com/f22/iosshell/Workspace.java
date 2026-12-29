package com.f22.iosshell;

import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;

import java.util.ArrayList;

/**
 * Horizontal pager: home pages followed by the App Library. Dragging follows the finger
 * 1:1 with a rubber band past the ends; release hands the position and velocity to the
 * Rust critically-damped spring, which settles on the target page.
 *
 * Pages are moved with float translationX rather than integer scrollX: the display list
 * of every page stays untouched while paging (only a render-node property changes), and
 * motion is sub-pixel, which matters on a panel rendering at 540 logical pixels wide.
 */
final class Workspace extends ViewGroup {
    final HomeActivity a;
    final ArrayList<PageView> pages = new ArrayList<>();
    final LibraryView lib;

    float pos;
    int cur;

    private VelocityTracker vt;
    private float downX, downY, downPos;
    private int mode; // 0 undecided, 1 paging, 2 handed off
    private final int slop;
    private final float flingMin, flingMax;

    final U.Spring spring = new U.Spring() {
        @Override
        void on(float v, boolean done) {
            setPos(v);
            if (done) settle();
        }
    };

    Workspace(HomeActivity a) {
        super(a);
        this.a = a;
        ViewConfiguration vc = ViewConfiguration.get(a);
        slop = vc.getScaledTouchSlop();
        flingMin = 320 * U.d;
        flingMax = vc.getScaledMaximumFlingVelocity();
        spring.k = 330;
        spring.z = 1;
        spring.eps = 0.25f;
        lib = new LibraryView(a);
        addView(lib);
        setMotionEventSplittingEnabled(false);
    }

    int count() {
        return pages.size() + 1;
    }

    void setPages(int n) {
        while (pages.size() < n) {
            PageView p = new PageView(a);
            pages.add(p);
            addView(p, pages.size() - 1);
        }
        while (pages.size() > n) removeView(pages.remove(pages.size() - 1));
        if (cur > count() - 1) {
            cur = count() - 1;
            spring.snap(cur * (float) getWidth());
            setPos(cur * (float) getWidth());
        }
        requestLayout();
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec), h = MeasureSpec.getSize(hSpec);
        setMeasuredDimension(w, h);
        int cw = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY);
        int ch = MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY);
        for (int i = 0; i < getChildCount(); i++) getChildAt(i).measure(cw, ch);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int w = r - l, h = b - t;
        for (int i = 0; i < pages.size(); i++) pages.get(i).layout(0, 0, w, h);
        lib.layout(0, 0, w, h);
        setPos(!spring.running && mode != 1 ? cur * (float) w : pos);
    }

    void setPos(float p) {
        pos = p;
        int w = getWidth();
        if (w == 0) return;
        float page = p / w;
        for (int i = 0; i < pages.size(); i++) place(pages.get(i), i, page, w);
        place(lib, pages.size(), page, w);
        a.onScroll(page);
    }

    /** Only the (at most two) pages on screen stay visible; the rest cost nothing. */
    private void place(View v, int i, float page, int w) {
        if (Math.abs(i - page) < 1f) {
            v.setTranslationX(i * (float) w - pos);
            if (v.getVisibility() != VISIBLE) {
                v.setVisibility(VISIBLE);
                if (layered) v.setLayerType(LAYER_TYPE_HARDWARE, null);
            }
        } else if (v.getVisibility() == VISIBLE) {
            v.setVisibility(INVISIBLE);
            v.setLayerType(LAYER_TYPE_NONE, null);
        }
    }

    private boolean layered;

    /**
     * While paging, each visible page is flattened into a GPU texture, so a frame is two
     * textured quads no matter how many icons, labels and widgets the pages hold. The
     * textures are dropped again shortly after the pages come to rest.
     */
    void layers(boolean on) {
        if (layered == on) return;
        layered = on;
        for (int i = 0; i < getChildCount(); i++) {
            View v = getChildAt(i);
            v.setLayerType(on && v.getVisibility() == VISIBLE ? LAYER_TYPE_HARDWARE : LAYER_TYPE_NONE, null);
        }
    }

    private int warm = -1;
    private boolean warmed;
    private final Runnable warmStep = () -> warmNext(warm + 1);

    /**
     * Run once at idle after start-up: each page that is not on screen is drawn a single
     * time into a throwaway GPU layer parked off-screen. That records its display list and
     * fills the text-layout, glyph and label-shadow caches, so the first swipe to a page
     * costs the same as every later one instead of stalling for several frames.
     */
    void prewarm() {
        if (warmed || getWidth() == 0 || spring.running || mode != 0 || layered) return;
        warmed = true;
        warmNext(0);
    }

    private void warmNext(int i) {
        endWarm();
        while (i < getChildCount() && getChildAt(i).getVisibility() == VISIBLE) i++;
        if (i >= getChildCount()) return;
        View v = getChildAt(i);
        v.setTranslationX(getWidth() * 2f);
        v.setLayerType(LAYER_TYPE_HARDWARE, null);
        v.setVisibility(VISIBLE);
        warm = i;
        postDelayed(warmStep, 100);
    }

    /** Puts the page being pre-rendered back to sleep (unless it has been swiped in). */
    private void endWarm() {
        removeCallbacks(warmStep);
        int i = warm, w = getWidth();
        warm = -1;
        if (i < 0 || i >= getChildCount() || w == 0) return;
        View v = getChildAt(i);
        if (Math.abs(i - pos / w) >= 1f) {
            v.setVisibility(INVISIBLE);
            v.setLayerType(LAYER_TYPE_NONE, null);
        }
    }

    void snapTo(int page) {
        page = Math.max(0, Math.min(count() - 1, page));
        cur = page;
        spring.s[0] = pos;
        spring.to(page * (float) getWidth());
    }

    void jumpTo(int page) {
        cur = Math.max(0, Math.min(count() - 1, page));
        spring.snap(cur * (float) getWidth());
        setPos(cur * (float) getWidth());
        a.onPage(cur);
    }

    private void settle() {
        int w = getWidth();
        if (w > 0) cur = Math.round(pos / w);
        a.onPage(cur);
    }

    private void track(MotionEvent e) {
        if (vt == null) vt = VelocityTracker.obtain();
        // Raw coordinates: the view scrolls under the finger while tracking.
        float ox = e.getRawX() - e.getX(), oy = e.getRawY() - e.getY();
        e.offsetLocation(ox, oy);
        vt.addMovement(e);
        e.offsetLocation(-ox, -oy);
    }

    private boolean decide(MotionEvent e) {
        float dx = e.getX() - downX, dy = e.getY() - downY;
        if (Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy)) {
            mode = 1;
            downX = e.getX();
            downPos = pos;
            a.scrolling(true);
            return true;
        }
        if (dy > slop * 1.5f && dy > Math.abs(dx) * 1.4f && a.canPullSpotlight()) {
            mode = 2;
            a.openSpotlight(false);
            return true;
        }
        return false;
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
        if (a.overlayOpen()) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                endWarm();
                downX = e.getX();
                downY = e.getY();
                downPos = pos;
                mode = 0;
                if (vt != null) vt.clear();
                track(e);
                if (spring.running) {
                    // Catch a page that is still gliding.
                    spring.stop();
                    mode = 1;
                    a.scrolling(true);
                    return true;
                }
                return false;
            case MotionEvent.ACTION_MOVE:
                track(e);
                return mode != 0 || decide(e);
            default:
                return mode != 0;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                return true;
            case MotionEvent.ACTION_MOVE:
                track(e);
                if (mode == 0 && !a.overlayOpen()) decide(e);
                if (mode == 1) {
                    int w = getWidth();
                    float p = downPos - (e.getX() - downX), max = (count() - 1) * w;
                    if (p < 0) p = -Core.nativeRubber(-p, w);
                    else if (p > max) p = max + Core.nativeRubber(p - max, w);
                    setPos(p);
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (mode == 1) release();
                mode = 0;
                return true;
            default:
                return true;
        }
    }

    private void release() {
        int w = getWidth();
        float v = 0;
        if (vt != null) {
            vt.computeCurrentVelocity(1000, flingMax);
            v = -vt.getXVelocity();
        }
        float page = pos / w;
        int target;
        if (Math.abs(v) > flingMin) target = v > 0 ? (int) Math.floor(page) + 1 : (int) Math.ceil(page) - 1;
        else target = Math.round(page);
        target = Math.max(cur - 1, Math.min(cur + 1, target));
        target = Math.max(0, Math.min(count() - 1, target));
        cur = target;
        float dest = target * (float) w, dist = dest - pos;
        // A critically damped spring overshoots only if it starts faster than w0 * distance.
        // Cap the hand-off velocity just below that so a hard fling glides in and stops
        // dead on the page instead of sailing past and coming back.
        float w0 = (float) Math.sqrt(spring.k), cap = Math.abs(dist) * w0 * 0.96f;
        if (v * dist <= 0) v = 0;
        spring.s[0] = pos;
        spring.s[1] = U.clamp(v, -cap, cap);
        spring.to(dest);
    }
}
