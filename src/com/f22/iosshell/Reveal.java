package com.f22.iosshell;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.RenderNode;
import android.view.Choreographer;
import android.view.View;

/**
 * The Home Screen's entrance after an unlock. Rust says where everything is ({@link Core#nativeReveal});
 * this only hands the numbers to the GPU.
 *
 * Every icon is flattened, with its label, into a small texture of its own before the first frame, and
 * widgets, dock and search pill into theirs. A frame is then about thirty textured quads whose places
 * change: nothing is drawn again, no text is rasterised at a new size, nothing is allocated.
 */
final class Reveal implements Choreographer.FrameCallback {
    private static final int MAX = HomeActivity.COLS * HomeActivity.ROWS;

    private final HomeActivity a;
    private final float[] geo = new float[4 + 2 * MAX], out = new float[4 * MAX + 2];
    private final Item[] items = new Item[MAX];
    /** One or the other: icons are drawn by the page, widgets are views. */
    private final RenderNode[] nodes = new RenderNode[MAX];
    private final View[] views = new View[MAX];
    /** Recorded while its icon was still being rendered: to be recorded again. */
    private final boolean[] bare = new boolean[MAX];
    private int n;
    private PageView page;
    private float t;
    private long last;
    private boolean falling;

    private final Runnable go = this::go;

    Reveal(HomeActivity a) {
        this.a = a;
    }

    /** Takes everything off its place; it falls back as soon as the window is really on screen. */
    void play() {
        end();
        if (a.W == 0 || a.ws.cur >= a.ws.pages.size() || a.edit || a.overlayOpen()) return;
        PageView p = a.ws.pages.get(a.ws.cur);
        geo[0] = a.W / 2f;
        geo[1] = a.H / 2f;
        geo[2] = (float) Math.hypot(geo[0], geo[1]);
        geo[3] = a.H - a.dockView.getTop();
        float inset = (a.cellW - U.icon) / 2;
        n = 0;
        for (int i = 0; i < p.items.size() && n < MAX; i++) {
            Item it = p.items.get(i);
            boolean app = it.type == Item.APP;
            if (app ? it.app == null : it.view == null) continue;
            items[n] = it;
            at(n, it.x + (app ? a.cellW / 2 : inset + a.blockW(it.sx) / 2f), it.y + (app ? U.icon : a.blockH(it.sy)) / 2f);
            if (app) record(n);
            else views[n] = it.view;
            n++;
        }
        page = p;
        layers(View.LAYER_TYPE_HARDWARE);
        t = 0;
        apply();
        // The first frame makes the textures, and the window may not be up yet: begin after it.
        a.root.getViewTreeObserver().registerFrameCommitCallback(() -> a.ui.post(go));
        a.ui.postDelayed(go, 450);
    }

    private void at(int i, float x, float y) {
        geo[4 + 2 * i] = x;
        geo[5 + 2 * i] = y;
    }

    private void record(int i) {
        Item it = items[i];
        // Whole pixels, so that at rest the texture is exactly what the page would draw.
        int m = U.pad + 2, x = (int) Math.floor(it.x) - m, y = (int) Math.floor(it.y) - m;
        int w = (int) Math.ceil(a.cellW) + 2 * m, h = U.icon + U.dp(26) + 2 * m;
        RenderNode r = nodes[i];
        if (r == null) {
            nodes[i] = r = new RenderNode("reveal");
            r.setUseCompositingLayer(true, null);
        }
        r.setPosition(x, y, x + w, y + h);
        r.setPivotX(geo[4 + 2 * i] - x);
        r.setPivotY(geo[5 + 2 * i] - y);
        bare[i] = a.icons.get(it.app) == null;
        Canvas c = r.beginRecording(w, h);
        a.drawApp(c, it.app, it.x - x + (a.cellW - U.icon) / 2, it.y - y, U.icon, 1f, 0f, true, false, false);
        r.endRecording();
    }

    private void go() {
        a.ui.removeCallbacks(go);
        if (page == null || falling) return;
        falling = true;
        last = 0;
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    public void doFrame(long now) {
        if (page == null) return;
        // As for U.Spring: after a slow frame ease on, do not leap.
        t += last == 0 ? 1 / 90f : Math.min((now - last) * 1e-9f, 1 / 55f);
        last = now;
        if (apply()) Choreographer.getInstance().postFrameCallback(this);
        else end();
    }

    private boolean apply() {
        boolean moving = Core.nativeReveal(t, n, geo, out);
        int o = 0;
        for (int i = 0; i < n; i++, o += 4) {
            Item it = items[i];
            View v = views[i];
            if (v == null) {
                RenderNode r = nodes[i];
                r.setTranslationX(out[o]);
                r.setTranslationY(out[o + 1]);
                r.setScaleX(out[o + 2]);
                r.setScaleY(out[o + 2]);
                r.setAlpha(out[o + 3]);
                continue;
            }
            v.setTranslationX(it.x - it.tx + out[o]);
            v.setTranslationY(it.y - it.ty + out[o + 1]);
            v.setScaleX(out[o + 2]);
            v.setScaleY(out[o + 2]);
            v.setAlpha(out[o + 3]);
        }
        // The search pill rides on the dock. (Their x belongs to paging.)
        a.dockView.setTranslationY(out[o]);
        a.dockView.setAlpha(out[o + 1]);
        a.pill.setTranslationY(out[o]);
        a.pill.setAlpha(out[o + 1]);
        page.invalidate();
        return moving;
    }

    /** Draws item {@code it} of page {@code p} where it is in its fall. False if it is not in one. */
    boolean draw(Canvas c, PageView p, Item it) {
        if (p != page || !c.isHardwareAccelerated()) return false;
        for (int i = 0; i < n; i++) {
            if (items[i] != it || nodes[i] == null) continue;
            if (bare[i] && a.icons.get(it.app) != null) record(i);
            c.drawRenderNode(nodes[i]);
            return true;
        }
        return false;
    }

    /** Everything in its place and the textures given back, whatever was going on. */
    void end() {
        if (page == null) return;
        a.ui.removeCallbacks(go);
        Choreographer.getInstance().removeFrameCallback(this);
        falling = false;
        t = 1e3f; // long over: the resting place
        apply();
        layers(View.LAYER_TYPE_NONE);
        for (int i = 0; i < n; i++) {
            items[i] = null;
            nodes[i] = null;
            views[i] = null;
        }
        page = null;
    }

    private void layers(int type) {
        for (int i = 0; i < n; i++) if (views[i] != null) views[i].setLayerType(type, null);
        a.dockView.setLayerType(type, null);
        a.pill.setLayerType(type, null);
    }
}
