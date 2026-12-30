package com.f22.iosshell;

import android.app.Activity;
import android.content.ComponentName;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.RectF;
import android.graphics.RenderNode;
import android.os.Build;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.RoundedCorner;
import android.view.View;
import android.view.Window;

import java.lang.ref.WeakReference;

/**
 * One of our own apps going home. {@link Landing} is of no use to these: over an app of the package that
 * is also Home, One UI runs no gesture at all but presses HOME when the finger lifts, and the app is
 * gone at a stroke. Both windows are ours, though, so the flight can be too.
 *
 * The app sees the system take the swipe away from it, and has itself photographed while the finger is
 * still moving, off the main thread. When HOME arrives the system is asked for no animation of its own;
 * the first thing Home shows is that photograph, filling the screen, and from there Rust flies it into
 * its icon ({@link Core#nativeLand}). A frame is three textured quads, Home, picture and icon, whose
 * places change: nothing is drawn again and nothing is allocated.
 */
final class Flight implements Choreographer.FrameCallback {
    /** How long after the swipe was taken HOME can still be its end; how long the app's window can take to go. */
    private static final long SWIPE_MS = 1500, GONE_MS = 90;

    // The app in front. There is only one, so there is only one of each of these.
    private static float downX, downY, x, y;
    private static boolean edge;
    /** Which swipe this is: what belongs to an earlier one has no say. */
    private static int shot;
    private static Bitmap photo;
    private static ComponentName of;
    /** Its window, while it has been told to go without an animation of the system's. */
    private static WeakReference<Window> cut;
    private static int style;

    private final HomeActivity a;
    private final float[] geo = new float[9], out = new float[8];
    private final RectF place = new RectF();
    private final Outline shape = new Outline();
    private final RenderNode picture = new RenderNode("picture"), icon = new RenderNode("icon"), words = new RenderNode("words");
    private final Runnable go = this::go;
    private Bitmap bmp;
    private App app;
    /** The call screen's: it flies into the Island, which is iw x ih. */
    private boolean island;
    private final float[] nest = new float[Island.NEST];
    private float iw, ih;
    private boolean on, moving;
    private float t;
    private long last, holdUntil;
    private int usual, mine;

    Flight(HomeActivity a) {
        this.a = a;
        icon.setUseCompositingLayer(true, null);
        picture.setHasOverlappingRendering(false);
        picture.setClipToOutline(true);
        picture.setPivotX(0);
        picture.setPivotY(0);
        icon.setPivotX(0);
        icon.setPivotY(0);
    }

    // ───────────────────────── the app ─────────────────────────

    /** Every touch of an app of ours: is this the system's swipe up from the bottom edge? */
    static void watch(Activity app, MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = x = e.getRawX();
                downY = y = e.getRawY();
                edge = downY >= app.getWindow().getDecorView().getHeight() - U.dp(44);
                break;
            case MotionEvent.ACTION_MOVE:
                x = e.getRawX();
                y = e.getRawY();
                break;
            case MotionEvent.ACTION_CANCEL:
                if (edge && downY - y >= Math.abs(x - downX)) shoot(app); // sideways is Back
                edge = false;
                break;
            case MotionEvent.ACTION_UP:
                edge = false;
                break;
        }
    }

    private static void shoot(Activity app) {
        HomeActivity h = HomeActivity.get();
        View v = app.getWindow().getDecorView();
        if (h == null || v.getWidth() != h.W || v.getHeight() != h.H) return;
        drop();
        int n = shot;
        // The system's own would shrink the app and blow up Home at the same time. Between two tasks
        // overridePendingTransition is not listened to, but what the windows themselves say is.
        cut = new WeakReference<>(app.getWindow());
        style = app.getWindow().getAttributes().windowAnimations;
        app.getWindow().setWindowAnimations(0);
        if (app instanceof InCallActivity) ((InCallActivity) app).solid(true);
        h.ui.postDelayed(() -> {
            if (n != shot) return;
            drop();
            if (app instanceof InCallActivity && InCallActivity.visible) ((InCallActivity) app).solid(false);
        }, SWIPE_MS);
        ComponentName cn = app.getComponentName();
        h.bg.post(() -> {
            // What is on the glass, whatever drew it: the camera's picture too.
            Bitmap b = Bitmap.createBitmap(h.W, h.H, Bitmap.Config.ARGB_8888);
            try {
                PixelCopy.request(app.getWindow(), b, r -> {
                    // Into GPU memory already here, not in Home's first frame.
                    Bitmap g = r == PixelCopy.SUCCESS ? b.copy(Bitmap.Config.HARDWARE, false) : null;
                    b.recycle();
                    if (g != null) h.ui.post(() -> {
                        if (n != shot) return;
                        photo = g;
                        of = cn;
                    });
                }, h.bg);
            } catch (IllegalArgumentException gone) { // no surface any more
                b.recycle();
            }
        });
    }

    /** Nothing came of it, or it is over: the app is as it was. */
    private static void drop() {
        shot++;
        if (photo != null) photo.recycle();
        photo = null;
        of = null;
        Window w = cut == null ? null : cut.get();
        cut = null;
        if (w != null) w.setWindowAnimations(style);
    }

    // ───────────────────────── Home ─────────────────────────

    /** HOME was pressed: true if it ends a swipe over an app of ours, which now flies to its icon. */
    boolean begin() {
        if (photo == null || a.W == 0) return on; // pressed again on the way: it is on its way
        end();
        bmp = photo;
        photo = null;
        mine = ++shot;
        island = InCallActivity.class.getName().equals(of.getClassName()) && Island.borrow(nest);
        app = island ? null : a.findIcon(of, null, place);
        iw = ih = U.icon;
        if (island) {
            place.set(nest[0], nest[1], nest[2], nest[3]);
            iw = place.width();
            ih = place.height();
        } else if (app == null) { // not on this page: it shrinks away into the middle
            place.set(a.W / 2f, a.H / 2f, a.W / 2f, a.H / 2f);
            place.inset(-U.icon / 2f, -U.icon / 2f);
        }
        usual = a.getWindow().getAttributes().windowAnimations;
        a.getWindow().setWindowAnimations(0);
        geo[0] = a.W;
        geo[1] = a.H;
        RoundedCorner rc = Build.VERSION.SDK_INT < 31 || a.getDisplay() == null ? null
                : a.getDisplay().getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT);
        geo[2] = rc == null ? 0 : rc.getRadius();
        geo[3] = place.centerX();
        geo[4] = place.centerY();
        geo[5] = iw;
        geo[6] = island ? nest[4] : U.icon * 0.23f;
        geo[7] = app == null && !island ? 0 : 1;
        geo[8] = ih / iw;

        picture.setPosition(0, 0, a.W, a.H);
        picture.beginRecording(a.W, a.H).drawBitmap(bmp, 0, 0, U.bmp);
        picture.endRecording();
        if (app != null) {
            int s = U.icon + 2 * U.pad;
            icon.setPosition(0, 0, s, s);
            a.drawApp(icon.beginRecording(s, s), app, U.pad, U.pad, U.icon, 1f, 0f, false, false, false);
            icon.endRecording();
            a.invalidateIcon(app);
        } else if (island) {
            int w = Math.round(iw), h = Math.round(ih);
            icon.setPosition(0, 0, w, h);
            Canvas c = icon.beginRecording(w, h);
            Ui.fill.setColor(0xFF000000);
            c.drawRoundRect(0, 0, w, h, nest[4], nest[4], Ui.fill);
            icon.endRecording();
            // What is written in it is never stretched, and comes when there is a pill to write in.
            words.setPosition(0, 0, w, h);
            words.setPivotX(w / 2f);
            words.setPivotY(h / 2f);
            c = words.beginRecording(w, h);
            c.translate(-nest[0], -nest[1]);
            Island.ghost(c, 1, true);
            words.endRecording();
        }
        on = true;
        t = 0;
        apply();
        // The first frame makes the textures, and nothing of it shows before the window is up: begin after it.
        a.root.getViewTreeObserver().registerFrameCommitCallback(() -> a.ui.post(go));
        a.ui.postDelayed(go, 400);
        return true;
    }

    boolean on() {
        return on;
    }

    /** Whether the page and the dock should leave this icon out: it is on its way. */
    boolean flying(App x) {
        return on && app != null && x == app;
    }

    private void go() {
        a.ui.removeCallbacks(go);
        if (!on || moving) return;
        moving = true;
        last = 0;
        holdUntil = SystemClock.uptimeMillis() + GONE_MS;
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    public void doFrame(long now) {
        if (!on) return;
        // The app's window is taken down on this very thread, just after ours has come up, and that takes
        // some 20 ms. The picture keeps still until then, rather than set off and stop short.
        if (t == 0 && inFront() && SystemClock.uptimeMillis() < holdUntil) {
            Choreographer.getInstance().postFrameCallback(this);
            return;
        }
        // As for U.Spring: after a slow frame ease on, do not leap.
        t += last == 0 ? 1 / 90f : Math.min((now - last) * 1e-9f, 1 / 55f);
        last = now;
        if (apply()) Choreographer.getInstance().postFrameCallback(this);
        else end();
    }

    private static boolean inFront() {
        Window w = cut == null ? null : cut.get();
        return w != null && w.getDecorView().getWindowVisibility() == View.VISIBLE;
    }

    private boolean apply() {
        boolean more = Core.nativeLand(t, geo, out);
        float w = out[2] - out[0], h = out[3] - out[1], s = w / a.W;
        picture.setTranslationX(out[0]);
        picture.setTranslationY(out[1]);
        picture.setScaleX(s);
        picture.setScaleY(s);
        picture.setAlpha(out[5]);
        shape.setRoundRect(0, 0, a.W, Math.round(h / s), out[4] / s); // cut off below, not squashed
        shape.setAlpha(1);
        picture.setOutline(shape);
        float sx = w / iw, sy = h / ih, pad = island ? 0 : U.pad;
        icon.setTranslationX(out[0] - pad * sx);
        icon.setTranslationY(out[1] - pad * sy);
        icon.setScaleX(sx);
        icon.setScaleY(sy);
        icon.setAlpha(out[6]);
        if (island) {
            float near = 1 - (w - iw) / (a.W - iw);
            words.setTranslationX((out[0] + out[2] - iw) / 2);
            words.setTranslationY((out[1] + out[3] - ih) / 2);
            words.setScaleX(sx);
            words.setScaleY(sx);
            words.setAlpha(U.clamp((near - 0.82f) / 0.16f, 0, 1));
            Island.bow((near - 0.7f) / 0.3f);
        }
        a.behind(out[7]);
        a.root.invalidate();
        return more;
    }

    /** Over everything on Home. */
    void draw(Canvas c) {
        if (!on || !c.isHardwareAccelerated()) return;
        if (out[5] > 0) c.drawRenderNode(picture);
        if (out[6] > 0) c.drawRenderNode(icon);
        if (island) c.drawRenderNode(words);
    }

    /** Down, or no longer wanted: the icon is the page's again and the photograph is given back. */
    void end() {
        if (!on) return;
        on = moving = false;
        if (island) {
            InCallActivity.visible = false;
            Island.landed();
        }
        island = false;
        a.ui.removeCallbacks(go);
        Choreographer.getInstance().removeFrameCallback(this);
        a.behind(0);
        if (app != null) a.invalidateIcon(app);
        a.root.invalidate();
        a.getWindow().setWindowAnimations(usual);
        if (mine == shot) drop(); // else the next swipe has begun already
        app = null;
        picture.discardDisplayList();
        icon.discardDisplayList();
        words.discardDisplayList();
        bmp.recycle(); // 5 MB that would otherwise wait for the collector
        bmp = null;
    }
}
