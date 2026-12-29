package com.f22.iosshell;

import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.os.SystemClock;
import android.os.UserHandle;
import android.view.AttachedSurfaceControl;
import android.view.Surface;
import android.view.SurfaceControl;
import android.view.ViewTreeObserver;

/**
 * An app swiped away flies into its icon. One UI's own launcher runs that gesture whatever the Home app
 * is; with the intent that brings Home back it asks where the icon is, and without an answer the app's
 * card hangs in the air until Home is up and then drops out of the picture. (Android 12's
 * GestureNavContract, for which there is no public class.)
 *
 * The answer comes in two parts. The place goes out at once, so that the card heads for it from the
 * start. The icon itself follows as a layer of its own, which the launcher moves along under the fading
 * card: the card turns into the icon. The layer is the icon's own GPU buffer and the compositor does the
 * moving, so Home draws one frame, with that place left empty, and then nothing until the icon is down.
 */
final class Landing implements ViewTreeObserver.OnPreDrawListener {
    private static final String CONTRACT = "gesture_nav_contract_v1", CALLBACK = "android.intent.extra.REMOTE_CALLBACK",
            PLACE = "gesture_nav_contract_icon_position", LAYER = "gesture_nav_contract_surface_control",
            LANDED = "gesture_nav_contract_finish_callback";
    /** Longer than any flight. LOST_MS: should the launcher never report back, e.g. because it was killed. */
    private static final long FLIGHT_MS = 700, LOST_MS = 1300;

    private final HomeActivity a;
    private final Runnable end = this::end;
    private int flight;
    /** The launcher says that the card is down; `what` is which flight, so a late word is not mistaken. */
    private final Messenger landed = new Messenger(new Handler(Looper.getMainLooper(), m -> {
        if (m.what == flight) end();
        return true;
    }));
    private final RectF place = new RectF();
    private long calmUntil;
    private Message to;
    private App app;
    private Bitmap icon;
    private SurfaceControl layer;

    Landing(HomeActivity a) {
        this.a = a;
    }

    /** True if this intent comes from an app being swiped away. */
    boolean asked(Intent intent) {
        Bundle b = intent.getBundleExtra(CONTRACT);
        if (b == null) return false;
        intent.removeExtra(CONTRACT);
        end();
        ComponentName cn = b.getParcelable(Intent.EXTRA_COMPONENT_NAME);
        UserHandle user = b.getParcelable(Intent.EXTRA_USER);
        to = b.getParcelable(CALLBACK);
        if (cn == null || to == null || to.replyTo == null || a.W == 0) return false;
        calmUntil = SystemClock.uptimeMillis() + FLIGHT_MS;
        App found = a.findIcon(cn, user, place);
        if (found == null) { // not on this page: it shrinks away into the middle
            place.set(a.W / 2f, a.H / 2f, a.W / 2f, a.H / 2f);
            place.inset(-U.icon / 2f, -U.icon / 2f);
            answer();
            return true;
        }
        place.inset(-U.pad, -U.pad); // with its shadow, as it is in the bitmap
        answer();
        // The clock's hands are not in its bitmap: there the card just fades out over the icon in its place.
        Bitmap bmp = a.icons.get(found);
        if (Build.VERSION.SDK_INT < 33 || bmp == null || bmp.getConfig() != Bitmap.Config.HARDWARE
                || a.icons.isClock(found)) return true;
        flight++;
        app = found;
        icon = bmp;
        a.root.getViewTreeObserver().addOnPreDrawListener(this);
        a.ui.postDelayed(end, LOST_MS);
        a.invalidateIcon(app);
        return true;
    }

    /** Whether the page and the dock should leave this icon out: it is on its way. */
    boolean flying(App x) {
        return app != null && x == app;
    }

    /** For how much longer nothing on Home should ask to be drawn, in ms. */
    long calm() {
        return Math.max(0, calmUntil - SystemClock.uptimeMillis());
    }

    private void answer() {
        Bundle b = new Bundle();
        b.putParcelable(PLACE, place);
        if (layer != null) {
            Message done = Message.obtain();
            done.what = flight;
            done.replyTo = landed;
            b.putParcelable(LAYER, layer);
            b.putParcelable(LANDED, done);
        }
        Message m = Message.obtain();
        m.copyFrom(to);
        m.setData(b);
        try {
            to.replyTo.send(m);
        } catch (RemoteException ignored) { // the launcher is gone, and its card with it
        }
    }

    /** The window has its surface back and is about to draw its one frame: the icon can hang from it. */
    @Override
    public boolean onPreDraw() {
        AttachedSurfaceControl window = a.root.getRootSurfaceControl();
        if (window == null) return true;
        SurfaceControl s = new SurfaceControl.Builder().setName("landing icon").setFormat(PixelFormat.TRANSLUCENT).build();
        SurfaceControl.Transaction t = window.buildReparentTransaction(s);
        if (t == null) { // no surface yet
            s.release();
            return true;
        }
        a.root.getViewTreeObserver().removeOnPreDrawListener(this);
        Rect at = new Rect();
        place.round(at);
        try (HardwareBuffer b = icon.getHardwareBuffer()) { // as it is: nothing is drawn or copied
            t.setBuffer(s, b).setGeometry(s, null, at, Surface.ROTATION_0).setLayer(s, 1).setVisibility(s, true).apply();
        }
        layer = s;
        answer();
        return true;
    }

    /** The icon is the page's again; its layer goes once the page has drawn it, so nothing blinks. */
    void end() {
        calmUntil = 0;
        if (app == null) return;
        a.ui.removeCallbacks(end);
        a.root.getViewTreeObserver().removeOnPreDrawListener(this);
        App was = app;
        SurfaceControl s = layer;
        app = null;
        icon = null;
        layer = null;
        a.invalidateIcon(was);
        if (s == null) return;
        Runnable gone = () -> {
            if (!s.isValid()) return;
            new SurfaceControl.Transaction().reparent(s, null).apply();
            s.release();
        };
        if (HomeActivity.shown) a.root.getViewTreeObserver().registerFrameCommitCallback(() -> a.ui.post(gone));
        a.ui.postDelayed(gone, HomeActivity.shown ? 200 : 0); // no frame may come
    }
}
