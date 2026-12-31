package com.f22.iosshell;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.hardware.HardwareBuffer;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.telephony.SignalStrength;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyDisplayInfo;
import android.telephony.TelephonyManager;
import android.text.format.DateFormat;
import android.view.Display;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.view.accessibility.AccessibilityEvent;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;

/**
 * The shell's one accessibility service.
 *
 * It owns the overlay windows. Idle footprint is two software-rendered edge strips (no GPU
 * context at all) that catch the pull-down and, optionally, paint an iOS-style status bar. The
 * hardware accelerated sheet is attached only while a finger is on it or it is open, and removed
 * again the moment the Rust core reports it closed.
 *
 * None of these windows exist while the phone is locked: accessibility overlays sit above the
 * keyguard, so they would double up with the Lock Screen's own status bar and notifications.
 * The Lock Screen lives in this process, so that is decided from its state directly (syncLock).
 *
 * It is also what lets the Home Screen open the App Switcher: One UI only animates a swipe up
 * into Recents over Samsung's own launcher. Over any other Home app it just injects a HOME key
 * press, and the global Recents action is offered to accessibility services alone (recents()).
 *
 * The service cannot read window content. Its single event type (window state changed) is only a
 * trigger to re-check the lock state and to re-pick the status bar glyph colour, and on the Lock
 * Screen tells when a finger on the sensor was not recognised (fingerprint()).
 */
public final class ShellService extends AccessibilityService {
    static ShellService inst;
    static final String PREFS = "shell";

    // ───────────────────────── app switcher ─────────────────────────

    /** Whether the service is switched on in Settings › Accessibility and bound. */
    static boolean recentsReady() {
        return inst != null;
    }

    /** Opens the system App Switcher (Recents, with its "Close all"). False if it could not. */
    static boolean recents() {
        ShellService s = inst;
        try {
            return s != null && s.performGlobalAction(GLOBAL_ACTION_RECENTS);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The system's Power Off / Restart screen. False if the service is not there to ask for it. */
    static boolean power() {
        ShellService s = inst;
        try {
            return s != null && s.performGlobalAction(GLOBAL_ACTION_POWER_DIALOG);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Turns the screen off (used by LockActivity's inactivity timeout). */
    static boolean lockScreen() {
        ShellService s = inst;
        try {
            return s != null && s.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private WindowManager wm;
    private Strip left, right;
    private SheetView sheet;
    private boolean sheetOn, stripsOn;
    private final float[] info = new float[16];
    private int W, H, sb, cutL, cutR, cutB;
    /** Package of the last app window to come to the front (the Island hides music over its own player). */
    private String frontPkg;
    private float d;
    private final Handler main = new Handler(Looper.getMainLooper());

    // ── iOS status bar state ──
    private boolean bar, barDark, barCharging, barWifi, barWifiBad, barMobile, barAir;
    private String barKind = "";
    private Network wifiNet;
    private static final long WIFI_CHECK_MS = 4000;
    private final HashMap<String, Boolean> barTintCache = new HashMap<>();
    private String lastBarPkg, samplePkg;
    /** A bundled app is in front and has set the glyph colour itself. */
    private boolean appTint;
    private int lastNightMode = -1;
    private int barPct = 100, barSignal = 4, barWifiLevel = 3;
    private String barTime = "";
    private String barPctText = "100";
    private SimpleDateFormat barFmt;
    private final Date barNow = new Date();
    private final Paint bp = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final RectF br = new RectF();
    private static final Typeface SEMIBOLD = Typeface.create(Typeface.DEFAULT, 600, false);
    private static final Typeface BOLD = Typeface.create(Typeface.DEFAULT, 700, false);

    /** Top-edge touch catcher; paints the iOS status bar glyphs for its half when enabled. */
    private static final class Strip extends View {
        private final ShellService svc;
        private final int side;

        Strip(ShellService s, int side) {
            super(s);
            svc = s;
            this.side = side;
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_OUTSIDE) {
                svc.touched();
                return false;
            }
            svc.edgeTouch(side, e);
            return true;
        }

        @Override
        protected void onDraw(Canvas c) {
            if (!svc.bar || Island.covering()) return;
            c.translate(-getLeftOnScreen(), 0);
            svc.ear(c, side);
        }

        private int getLeftOnScreen() {
            return side == Core.SIDE_NC ? 0 : svc.W - svc.W / 2;
        }
    }

    // ───────────────────────── lifecycle ─────────────────────────

    @Override
    protected void onServiceConnected() {
        inst = this;
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        measure();
        left = new Strip(this, Core.SIDE_NC);
        right = new Strip(this, Core.SIDE_CC);
        km = getSystemService(KeyguardManager.class);
        pm = getSystemService(PowerManager.class);
        shadeOn = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("shade", true);
        locked = lockedNow();
        if (!locked) attachStrips();
        syncBar();
        Island.create(this, wm);
        Island.configure(W, H, cutL, cutR, cutB, sb, d);
    }

    // ───────────────────────── lockscreen ─────────────────────────

    private static final int LOCK_POLLS = 8, LOCK_POLL_MS = 120;

    private KeyguardManager km;
    private PowerManager pm;
    /** True while our windows must not exist: screen off, keyguard up, Lock Screen in front, or shade off. */
    private boolean locked;
    private boolean shadeOn = true;
    private int lockPolls;

    /**
     * Screen off/on, unlock, and every Lock Screen lifecycle change land here, from LockController's
     * one receiver and from LockActivity itself: same process, same thread, so there is no window
     * in which the strips and the Lock Screen can both be up.
     */
    static void lockChanged() {
        ShellService s = inst;
        if (s != null && s.left != null) {
            s.watchLock();
            // Also on a wake that stays locked: a call or alarm goes full screen. The call screen follows
            // the lock state too, for the caller's name.
            AppCalls.changed();
        }
    }

    // ── what the Dynamic Island asks of its host ──

    /** No overlay may exist: locked, screen off, or the shade is switched off. */
    boolean islandBlocked() {
        return locked;
    }

    boolean interactive() {
        return pm.isInteractive();
    }

    boolean keyguard() {
        return LockController.covering() || km.isKeyguardLocked();
    }

    /** The phone is locked, or our Lock Screen covers it: notification content must stay hidden. */
    static boolean lockedDown(Context c) {
        return LockController.covering() || c.getSystemService(KeyguardManager.class).isKeyguardLocked();
    }

    String front() {
        return frontPkg;
    }

    /** The "Liquid Glass shade" switch of the settings screen. */
    static void setShade(Context c, boolean on) {
        c.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("shade", on).apply();
        ShellService s = inst;
        if (s != null) {
            s.shadeOn = on;
            s.syncLock();
        }
    }

    /**
     * isKeyguardLocked() stays true while an activity (camera, call, Lock Screen) occludes the keyguard.
     * Samsung only locks 5 s after a screen timeout, but the Lock Screen is up right away: hence covering().
     */
    /**
     * The bundled apps (Phone, Notes, Clock, Calculator) share this package with the Home Screen,
     * so the per-package tint cache cannot tell them apart: while one is in front it states its
     * own glyph colour. dark: 1 dark glyphs, 0 light glyphs, -1 leaving (sample whatever is next).
     */
    static void appBar(int dark) {
        ShellService s = inst;
        if (s == null) return;
        s.main.removeCallbacks(s.sample);
        s.appTint = dark >= 0;
        if (dark < 0) {
            s.lastBarPkg = null;
            if (s.bar && !s.locked) s.main.postDelayed(s.sample, 500);
        } else if (s.barDark != (dark == 1)) {
            s.barDark = dark == 1;
            s.redrawBar();
        }
    }

    private boolean lockedNow() {
        return !shadeOn || LockController.covering() || !pm.isInteractive() || km.isKeyguardLocked();
    }

    /** The one place that decides; broadcasts, window events and touches are only triggers for it. */
    private boolean syncLock() {
        boolean now = lockedNow();
        if (now == locked) return now;
        locked = now;
        if (now) {
            main.removeCallbacks(sample);
            main.removeCallbacks(dismissStock);
            // Synchronous: with the display off no frame arrives to run the closing animation, and
            // an open sheet would still be there, over the lockscreen, on the next wake.
            Core.nativeClose(1);
            detachSheet();
            detachStrips();
        } else {
            if (bar) {
                barClock(); // may be minutes stale
                resample(900);
            }
            attachStrips();
        }
        Island.sync();
        return now;
    }

    /** Sync now, then for about a second: the keyguard state can trail or lead the event announcing it. */
    private void watchLock() {
        lockPolls = LOCK_POLLS;
        main.removeCallbacks(lockPoll);
        syncLock();
        main.postDelayed(lockPoll, LOCK_POLL_MS);
    }

    private final Runnable lockPoll = () -> {
        syncLock();
        if (--lockPolls > 0 && pm.isInteractive()) main.postDelayed(this.lockPoll, LOCK_POLL_MS);
    };

    private void attachStrips() {
        if (stripsOn || left == null) return;
        try {
            wm.addView(left, watching(stripParams(Gravity.TOP | Gravity.LEFT)));
            wm.addView(right, stripParams(Gravity.TOP | Gravity.RIGHT));
        } catch (Throwable ignored) {
        }
        stripsOn = true;
        hush();
    }

    private static boolean quiet;

    /**
     * While the Home Screen is being edited its "+" and "Done" stand where the time and battery are, as on
     * iOS: the strips leave, and with them the touches they take.
     */
    static void quiet(boolean on) {
        if (quiet == on) return;
        quiet = on;
        if (inst != null) inst.hush();
    }

    private void hush() {
        if (left == null) return;
        left.setVisibility(quiet ? View.GONE : View.VISIBLE);
        right.setVisibility(quiet ? View.GONE : View.VISIBLE);
    }

    private void detachStrips() {
        if (!stripsOn) return;
        stripsOn = false;
        try {
            wm.removeView(left);
        } catch (Throwable ignored) {
        }
        try {
            wm.removeView(right);
        } catch (Throwable ignored) {
        }
    }

    private void measure() {
        WindowMetrics m = wm.getCurrentWindowMetrics();
        Rect b = m.getBounds();
        W = b.width();
        H = b.height();
        d = getResources().getDisplayMetrics().density;
        WindowInsets in = m.getWindowInsets();
        int top = in.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top;
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (top <= 0 && id != 0) top = getResources().getDimensionPixelSize(id);
        if (top <= 0) top = Math.round(24 * d);
        sb = top;
        cutL = cutR = cutB = 0;
        DisplayCutout dc = in.getDisplayCutout();
        if (dc != null && !dc.getBoundingRectTop().isEmpty()) {
            cutL = dc.getBoundingRectTop().left;
            cutR = dc.getBoundingRectTop().right;
            cutB = dc.getBoundingRectTop().bottom;
        }
        Core.nativeInit(W, H, d, sb, info);
    }

    WindowManager.LayoutParams base(int w, int h, int flags) {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(w, h,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                flags | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.setFitInsetsTypes(0);
        lp.windowAnimations = 0;
        return lp;
    }

    private WindowManager.LayoutParams stripParams(int gravity) {
        WindowManager.LayoutParams lp = base(W / 2, sb + Math.round(8 * d),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL);
        lp.gravity = gravity;
        lp.setTitle("LiquidEdge");
        return lp;
    }

    /** One strip is also told, without where, that the screen below was touched: see touched(). */
    private static WindowManager.LayoutParams watching(WindowManager.LayoutParams lp) {
        lp.flags |= WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
        return lp;
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        int night = c.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        if (lastNightMode != -1 && night != lastNightMode) {
            barTintCache.clear();
            resample(900);
        }
        lastNightMode = night;
        if (wm == null) return;
        measure();
        Island.configure(W, H, cutL, cutR, cutB, sb, d);
        if (stripsOn) {
            try {
                wm.updateViewLayout(left, watching(stripParams(Gravity.TOP | Gravity.LEFT)));
                wm.updateViewLayout(right, stripParams(Gravity.TOP | Gravity.RIGHT));
            } catch (Throwable ignored) {
            }
        }
        if (sheet != null) {
            sheet.configure(W, H, info);
            if (sheetOn) sheet.kick();
        }
        redrawBar();
    }

    private static boolean ignoreTintPkg(String pkg) {
        return pkg.equals("android")
                || pkg.equals("com.android.systemui")
                || pkg.contains("inputmethod")
                || pkg.contains("keyboard")
                || pkg.contains("honeyboard");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        if (wm == null || left == null) return;
        if (locked) watchLock(); else syncLock();
        CharSequence raw = e == null ? null : e.getPackageName();
        if (raw == null || raw.length() == 0) return;
        String pkg = raw.toString();
        if (pkg.equals(SYSTEM_UI) && LockController.covering()) fingerprint(e);
        if (ignoreTintPkg(pkg)) return;
        // Our own focusable sheet also announces itself: it is not an app coming to the front.
        if (!pkg.equals(frontPkg) && !(sheetOn && pkg.equals(getPackageName()))) {
            frontPkg = pkg;
            Island.sync();
        }
        if (!bar || locked || appTint) return;
        if (!pkg.equals(lastBarPkg)) {
            lastBarPkg = pkg;
            // What this app had last time is the best guess until its window has settled.
            Boolean cached = barTintCache.get(pkg);
            if (cached != null && cached != barDark && !sheetOn) {
                barDark = cached;
                redrawBar();
            }
        }
        resample(700); // the same app too: its next screen may be of the other colour
    }

    private static final String SYSTEM_UI = "com.android.systemui";

    /**
     * What the side key's sensor thought of the finger. No API tells apps, but while something of ours
     * covers the keyguard One UI says it in a small pill of its own, and a window appearing is announced
     * to us with the words in it. They are compared to the originals in One UI's own resources, so this
     * works in every language. The pill stays up for three seconds and only changes its text for another
     * finger, which is not announced: a second miss within that time passes unseen here.
     */
    private void fingerprint(AccessibilityEvent e) {
        if (e.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || e.getText().size() != 1) return;
        String said = String.valueOf(e.getText().get(0));
        Resources ui, fw = Resources.getSystem();
        try {
            ui = createPackageContext(SYSTEM_UI, 0).getResources();
        } catch (PackageManager.NameNotFoundException x) {
            return;
        }
        boolean no = says(ui, SYSTEM_UI, "kg_fingerprint_no_match", said);
        for (int i = 0; !no && i < MISSES.length; i++) {
            no = says(ui, SYSTEM_UI, "kg_fingerprint_acquired_" + MISSES[i], said)
                    || says(fw, "android", "fingerprint_acquired_" + MISSES[i], said)
                    || says(fw, "android", "sem_fingerprint_acquired_" + MISSES[i], said);
        }
        if (!no) return;
        LockActivity.reject(); // One UI has already played its own rejection haptic
    }

    private static final String[] MISSES = {"partial", "insufficient", "too_fast", "too_slow", "light",
            "too_wet", "image_dirty", "imager_dirty"};

    private static boolean says(Resources r, String pkg, String name, String said) {
        int id = r.getIdentifier(name, "string", pkg);
        return id != 0 && said.contentEquals(r.getText(id));
    }

    @Override
    public void onInterrupt() {
    }

    private void teardown() {
        main.removeCallbacks(lockPoll);
        main.removeCallbacks(trim);
        Island.destroy();
        setBar(false);
        detachSheet();
        detachStrips();
        left = right = null;
        if (inst == this) inst = null;
    }

    @Override
    public boolean onUnbind(Intent i) {
        teardown();
        return super.onUnbind(i);
    }

    @Override
    public void onDestroy() {
        teardown();
        super.onDestroy();
    }

    // ───────────────────────── shade sheet ─────────────────────────

    /** Belt and braces for a lost race with the system's top-swipe reroute: fold the stock shade. */
    private final Runnable dismissStock = () -> {
        try {
            performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE);
        } catch (Throwable ignored) {
        }
    };

    /**
     * One screenshot per open, shrunk to ~68x150 and blurred once in Rust: a real frosted
     * backdrop for the price of a 40 KB bitmap and zero per-frame blur. The pixels never leave
     * this process and are dropped when the sheet closes.
     */
    private final TakeScreenshotCallback shot = new TakeScreenshotCallback() {
        @Override
        public void onSuccess(ScreenshotResult r) {
            Bitmap out = null;
            HardwareBuffer hb = r.getHardwareBuffer();
            try {
                int fw = W <= H ? 68 : Math.min(240, Math.round(68f * W / H));
                int fh = W <= H ? Math.min(240, Math.round(68f * H / W)) : 68;
                int[] px = new int[fw * fh];
                // Rust maps the gralloc buffer, averages it down and frosts it; Java only wraps
                // the 40 KB result. No full-size copy, no GPU readback.
                if (Core.nativeFrostBuffer(hb, px, fw, fh, 5) != 0) {
                    out = Bitmap.createBitmap(px, fw, fh, Bitmap.Config.ARGB_8888);
                }
            } catch (Throwable ignored) {
            } finally {
                hb.close();
            }
            final Bitmap f = out;
            main.post(() -> {
                if (sheet != null) sheet.setFrost(f);
            });
        }

        @Override
        public void onFailure(int code) {
            main.post(() -> {
                if (sheet != null) sheet.setFrost(null);
            });
        }
    };

    void edgeTouch(int side, MotionEvent e) {
        int a = e.getActionMasked();
        if (a > MotionEvent.ACTION_CANCEL) return;
        if (a == MotionEvent.ACTION_DOWN ? syncLock() : locked) return;
        // Attach on touch-down, not on drag: once our (invisible) sheet is the focused window and
        // owns the system-bar insets, DisplayPolicy no longer reroutes the pull-down to StatusBar.
        if (a == MotionEvent.ACTION_DOWN) attachSheet();
        int ev = Core.nativeTouch(side, a, e.getRawX(), e.getRawY(), e.getEventTime());
        if ((ev >>> 24) == Core.EV_OPEN) {
            attachSheet();
            if (a == MotionEvent.ACTION_CANCEL) {
                // The system won the race and handed the gesture to StatusBar; Rust has already
                // turned it into an open fling. Make sure the stock shade does not stay behind us.
                main.post(dismissStock);
                main.postDelayed(dismissStock, 260);
                main.postDelayed(dismissStock, 620);
            }
        }
        if (sheetOn) sheet.kick();
    }

    /** Programmatic open, used by the setup screen's preview buttons. */
    void open(int side) {
        if (syncLock()) return;
        boolean fresh = !sheetOn;
        attachSheet();
        if (fresh && sheetOn) sheet.openWhenReady(side);
        else Core.nativeOpen(side);
        sheet.kick();
    }

    /**
     * Once a window has been hardware accelerated, HWUI keeps its GL context, Skia's scratch
     * render targets and the driver's heap for the life of the process (~30 MB here), because
     * the trim that frees them is only sent to apps that go to the background, and the always-on
     * (software) strips keep us "visible". So half a minute after the sheet has gone we do it
     * ourselves, then give the freed heap back to the kernel. With a Home Screen in the process the
     * context itself stays, with its shaders, icons and glyphs: without them Home takes 70 ms longer
     * to appear, and an app that is swiped away hangs in the air for as long. Otherwise the next
     * pull-down simply recreates it.
     */
    private final Runnable trim = () -> {
        // The Home Screen, Lock Screen and settings screen share this process and its GL context:
        // never pull it from under one that is on screen. Whichever is showing calls gpuIdle()
        // again when it stops, so there is nothing to poll for.
        if (sheetOn || HomeActivity.shown || LockActivity.showing || SettingsActivity.shown || AppAct.shown > 0) return;
        try {
            // Hidden, but on the "max-target-P" list, which is why the manifest targets API 28.
            int level = HomeActivity.exists() ? TRIM_MEMORY_UI_HIDDEN : TRIM_MEMORY_COMPLETE;
            Class<?> g = Class.forName("android.view.WindowManagerGlobal");
            g.getMethod("trimMemory", int.class).invoke(g.getMethod("getInstance").invoke(null), level);
        } catch (Throwable t) {
            try {
                // Public fallback: destroying any render context purges GPU resources that
                // have not been used for 30 s (hence the delay), but keeps the context.
                new android.graphics.HardwareRenderer().destroy();
            } catch (Throwable ignored) {
            }
        }
        // Keep the lightweight SheetView + Glass paths warm so the next pull-down never stalls
        // rebuilding 29 icon paths and re-binding system services on ACTION_DOWN; its heavy bitmaps
        // (frost, cover, cards) were already freed in onDetachedFromWindow(). Also skip forced
        // System.gc()/runFinalization() on the UI thread (caused 38+ ms stop-the-world hitches).
        // The GPU teardown itself runs on the render thread: purge freed native pages once done.
        main.postDelayed(Core::nativeTrim, 1500);
    };

    private static final long TRIM_DELAY_MS = 31_000;

    /** A hardware accelerated surface of ours just left the screen: free the GPU side in a while. */
    static void gpuIdle() {
        ShellService s = inst;
        if (s == null) return;
        s.main.removeCallbacks(s.trim);
        s.main.postDelayed(s.trim, TRIM_DELAY_MS);
    }

    private void attachSheet() {
        if (sheetOn) return;
        main.removeCallbacks(trim);
        main.removeCallbacks(sample);
        // After an app update or a listener crash the system can leave the notification
        // listener unbound for a while; never show an empty Notification Centre because of it.
        if (ShellNotifications.inst == null) {
            try {
                android.service.notification.NotificationListenerService.requestRebind(
                        new android.content.ComponentName(this, ShellNotifications.class));
            } catch (Throwable ignored) {
            }
        }
        if (sheet == null) {
            sheet = new SheetView(this);
            sheet.configure(W, H, info);
        }
        // Focusable so Back reaches it; hardware accelerated only for this window.
        WindowManager.LayoutParams lp = base(WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.setTitle("LiquidSheet");
        lp.preferredDisplayModeId = U.fastest(getSystemService(android.hardware.display.DisplayManager.class)
                .getDisplay(Display.DEFAULT_DISPLAY));
        sheet.frostBegin();
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, Runnable::run, shot);
        } catch (Throwable t) {
            sheet.setFrost(null);
        }
        try {
            wm.addView(sheet, lp);
            sheetOn = true;
        } catch (Throwable ignored) {
        }
    }

    boolean sheetOn() {
        return sheetOn;
    }

    void detachSheet() {
        if (!sheetOn) return;
        sheetOn = false;
        try {
            wm.removeView(sheet);
        } catch (Throwable ignored) {
        }
        gpuIdle();
    }

    // ───────────────────────── iOS status bar ─────────────────────────

    /** Minutes-resolution boot stamp: the status-bar disable flags do not survive a reboot. */
    static long bootStamp() {
        return (System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 60000L;
    }

    /** Reads what ADB / the setup screen last applied and switches the iOS bar to match. */
    void syncBar() {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        boolean on = p.getBoolean("blocked", false) && Math.abs(p.getLong("boot", -9) - bootStamp()) <= 2;
        setBar(on);
    }

    private static final String DATA_SIM = "android.intent.action.ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED";

    private final BroadcastReceiver barRx = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (Intent.ACTION_BATTERY_CHANGED.equals(i.getAction())) {
                if (!barBattery(i)) return;
            } else if (DATA_SIM.equals(i.getAction())) {
                watchKind(true);
                return;
            } else {
                syncLock(); // once a minute, as a backstop
                if (inApp()) resample(0); // a video, say, changes with no touch
                barClock();
                barAir = Settings.Global.getInt(getContentResolver(), Settings.Global.AIRPLANE_MODE_ON, 0) != 0;
            }
            redrawBar();
        }
    };

    /** What carries the data now: over mobile data its kind (LTE, H+...) is shown. */
    private final ConnectivityManager.NetworkCallback netCb = new ConnectivityManager.NetworkCallback() {
        @Override
        public void onCapabilitiesChanged(Network n, NetworkCapabilities caps) {
            final boolean cell = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    && !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
            main.post(() -> mobile(cell));
        }

        @Override
        public void onLost(Network n) {
            main.post(() -> mobile(false));
        }
    };

    private void mobile(boolean on) {
        if (on == barMobile) return;
        barMobile = on;
        redrawBar();
    }

    /** Wi-Fi by itself: without internet it is not what carries the data, but it is still connected. */
    private final ConnectivityManager.NetworkCallback wifiCb = new ConnectivityManager.NetworkCallback() {
        @Override
        public void onCapabilitiesChanged(Network n, NetworkCapabilities caps) {
            final int lvl = Math.max(1, Math.min(3, WifiManager.calculateSignalLevel(caps.getSignalStrength(), 4)));
            final boolean ok = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            main.post(() -> {
                boolean same = barWifi && lvl == barWifiLevel;
                wifiNet = n;
                barWifi = true;
                barWifiLevel = lvl;
                if (ok) {
                    main.removeCallbacks(wifiBad);
                    same &= !barWifiBad;
                    barWifiBad = false;
                } else if (!barWifiBad && !main.hasCallbacks(wifiBad)) {
                    main.postDelayed(wifiBad, WIFI_CHECK_MS); // just connected, it is still being tried
                }
                if (!same) redrawBar();
            });
        }

        @Override
        public void onLost(Network n) {
            main.post(() -> {
                if (!n.equals(wifiNet)) return; // roamed: another one has taken over
                main.removeCallbacks(wifiBad);
                wifiNet = null;
                barWifi = barWifiBad = false;
                redrawBar();
            });
        }
    };

    private final Runnable wifiBad = () -> {
        if (!barWifi || barWifiBad) return;
        barWifiBad = true;
        redrawBar();
    };

    /** The kind of mobile network of the SIM that is used for data. */
    private final class KindCb extends TelephonyCallback implements TelephonyCallback.DisplayInfoListener {
        @Override
        public void onDisplayInfoChanged(TelephonyDisplayInfo i) {
            String k = kind(i.getNetworkType(), i.getOverrideNetworkType());
            if (k.equals(barKind)) return;
            barKind = k;
            if (barMobile) redrawBar();
        }
    }

    private KindCb kindCb;
    private TelephonyManager kindTm;

    /** "LTE" and the like, or nothing. */
    static String kindNow() {
        ShellService s = inst;
        return s == null ? "" : s.barKind;
    }

    static String kind(int type, int over) {
        switch (over) {
            case TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA:
            case TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED: return "5G";
            case TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_CA:
            case TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_ADVANCED_PRO: return "LTE+";
        }
        switch (type) {
            case TelephonyManager.NETWORK_TYPE_NR: return "5G";
            case TelephonyManager.NETWORK_TYPE_LTE: return "LTE";
            case TelephonyManager.NETWORK_TYPE_HSPAP: return "H+";
            case TelephonyManager.NETWORK_TYPE_HSPA:
            case TelephonyManager.NETWORK_TYPE_HSDPA:
            case TelephonyManager.NETWORK_TYPE_HSUPA: return "H";
            case TelephonyManager.NETWORK_TYPE_UMTS:
            case TelephonyManager.NETWORK_TYPE_TD_SCDMA: return "3G";
            case TelephonyManager.NETWORK_TYPE_EDGE: return "E";
            case TelephonyManager.NETWORK_TYPE_GPRS:
            case TelephonyManager.NETWORK_TYPE_GSM: return "G";
            default: return "";
        }
    }

    private void watchKind(boolean on) {
        try {
            if (kindCb != null) kindTm.unregisterTelephonyCallback(kindCb);
        } catch (Throwable ignored) {
        }
        kindCb = null;
        if (!on) return;
        try {
            kindTm = getSystemService(TelephonyManager.class);
            int sub = SubscriptionManager.getDefaultDataSubscriptionId();
            if (sub != SubscriptionManager.INVALID_SUBSCRIPTION_ID) kindTm = kindTm.createForSubscriptionId(sub);
            kindCb = new KindCb();
            kindTm.registerTelephonyCallback(getMainExecutor(), kindCb);
        } catch (Throwable ignored) {
            kindCb = null;
        }
    }

    /** For ADB: shows "LTE" and the like, or "wifi" / "nowifi" for Wi-Fi with and without internet, until the network next changes. */
    static void testNet(String s) {
        ShellService v = inst;
        if (v == null) return;
        v.barWifi = s.contains("wifi");
        v.barWifiBad = s.contains("nowifi");
        String k = s.replace("nowifi", "").replace("wifi", "").trim();
        v.barMobile = !k.isEmpty();
        if (v.barMobile) v.barKind = k;
        v.redrawBar();
    }

    private final class SignalCb extends TelephonyCallback implements TelephonyCallback.SignalStrengthsListener {
        @Override
        public void onSignalStrengthsChanged(SignalStrength s) {
            int l = Math.max(0, Math.min(4, s.getLevel()));
            if (l != barSignal) {
                barSignal = l;
                redrawBar();
            }
        }
    }

    private SignalCb signalCb;

    void setBar(boolean on) {
        if (on == bar) return;
        bar = on;
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        TelephonyManager tm = getSystemService(TelephonyManager.class);
        if (on) {
            barFmt = new SimpleDateFormat(DateFormat.is24HourFormat(this) ? "HH:mm" : "h:mm", Locale.getDefault());
            barClock();
            barAir = Settings.Global.getInt(getContentResolver(), Settings.Global.AIRPLANE_MODE_ON, 0) != 0;
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_TIME_TICK);
            f.addAction(Intent.ACTION_TIME_CHANGED);
            f.addAction(Intent.ACTION_TIMEZONE_CHANGED);
            f.addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED);
            f.addAction(Intent.ACTION_BATTERY_CHANGED);
            f.addAction(DATA_SIM);
            Intent st = registerReceiver(barRx, f);
            if (st != null && Intent.ACTION_BATTERY_CHANGED.equals(st.getAction())) barBattery(st);
            try {
                cm.registerDefaultNetworkCallback(netCb);
            } catch (Throwable ignored) {
            }
            try {
                cm.registerNetworkCallback(new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), wifiCb);
            } catch (Throwable ignored) {
            }
            watchKind(true);
            try {
                signalCb = new SignalCb();
                tm.registerTelephonyCallback(getMainExecutor(), signalCb);
            } catch (Throwable ignored) {
                signalCb = null;
            }
            if (!locked) main.postDelayed(sample, 600);
        } else {
            main.removeCallbacks(sample);
            try {
                unregisterReceiver(barRx);
            } catch (Throwable ignored) {
            }
            try {
                cm.unregisterNetworkCallback(netCb);
            } catch (Throwable ignored) {
            }
            try {
                cm.unregisterNetworkCallback(wifiCb);
            } catch (Throwable ignored) {
            }
            watchKind(false);
            main.removeCallbacks(wifiBad);
            barWifi = barWifiBad = barMobile = false;
            wifiNet = null;
            try {
                if (signalCb != null) tm.unregisterTelephonyCallback(signalCb);
            } catch (Throwable ignored) {
            }
            signalCb = null;
        }
        redrawBar();
    }

    private void barClock() {
        barNow.setTime(System.currentTimeMillis());
        barTime = barFmt.format(barNow);
    }

    /** Returns true only when something visible changed (battery broadcasts are chatty). */
    private boolean barBattery(Intent i) {
        int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 0);
        int scale = Math.max(1, i.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
        int status = i.getIntExtra(BatteryManager.EXTRA_STATUS, 0);
        int pct = Math.round(level * 100f / scale);
        boolean ch = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL;
        if (pct == barPct && ch == barCharging) return false;
        barPct = pct;
        barCharging = ch;
        barPctText = String.valueOf(pct);
        return true;
    }

    boolean barOn() {
        return bar && stripsOn && !quiet;
    }

    /** Where the glyphs of either side stand when there is no Island, from that side of the screen. */
    float rest(int side) {
        if (side == Core.SIDE_NC) return cutL > 0 ? cutL * 0.5f : 46 * d;
        return cutR > 0 ? (W - cutR) * 0.5f : 58 * d;
    }

    /**
     * One side of the status bar, in screen coordinates: where the Island pushes it, as much of it as it
     * lets through. The strips do this, except while the card is open or moving: then the Island does, so
     * that both are always in the same frame.
     */
    void ear(Canvas c, int side) {
        float al = Island.earAlpha(), x = Island.earX(side, rest(side)), cy = sb * 0.5f + 1.5f * d;
        if (al < 0.01f) return;
        if (side != Core.SIDE_NC) x = W - x;
        if (al >= 1) {
            drawBar(c, side, x);
            return;
        }
        // Glyphs lie over one another: they fade as one.
        float s = Island.earScale();
        int n = c.saveLayerAlpha(x - 50 * d, 0, x + 50 * d, sb + 8 * d, Math.round(al * 255));
        c.scale(s, s, x, cy);
        drawBar(c, side, x);
        c.restoreToCount(n);
    }

    void redrawBar() {
        if (left != null) left.invalidate();
        if (right != null) right.invalidate();
    }

    /** iOS-style glyphs for one half of the status bar, around cx: time on the left, signal/Wi-Fi/battery on the right. */
    private void drawBar(Canvas c, int side, float cx) {
        final Paint p = bp;
        final int ink = barDark ? 0xFF000000 : 0xFFFFFFFF;
        final float cy = sb * 0.5f + 1.5f * d;
        if (barDark) {
            p.setShadowLayer(2.2f * d, 0, 0, 0xB0FFFFFF); // unseen on white; what is left of them should it turn black
        } else {
            p.setShadowLayer(2.2f * d, 0, 0.6f * d, 0x50000000); // keeps white glyphs legible on mid-tones
        }
        p.setStyle(Paint.Style.FILL);
        p.setColor(ink);
        if (side == Core.SIDE_NC) {
            p.setTypeface(SEMIBOLD);
            p.setTextSize(16.5f * d);
            p.setTextAlign(Paint.Align.CENTER);
            c.drawText(barTime, cx, cy + 5.9f * d, p);
            return;
        }
        boolean cell = barMobile && !barAir && !barKind.isEmpty();
        // Beside the Island there is no room for both: what carries the data stays.
        boolean wifi = barWifi && !(cell && Island.shown()), bad = wifi && barWifiBad;
        float kindW = 0;
        if (cell) {
            p.setTypeface(SEMIBOLD);
            p.setTextSize(12.5f * d);
            p.setTextAlign(Paint.Align.LEFT);
            kindW = p.measureText(barKind) + 6 * d;
        }
        float sigW = 17 * d, wifiW = wifi ? 22.5f * d : 0, batW = 27 * d;
        float x = cx - (sigW + 6 * d + kindW + wifiW + batW) * 0.5f;
        float base = cy + 5.6f * d;

        // cellular bars (or nothing lit in airplane mode)
        for (int i = 0; i < 4; i++) {
            float bx = x + i * 4.5f * d, h = (4.2f + 2.4f * i) * d;
            p.setAlpha(!barAir && i < barSignal ? 255 : 80);
            c.drawRoundRect(bx, base - h, bx + 3.1f * d, base, d, d, p);
        }
        x += sigW + 6 * d;

        if (cell) {
            p.setAlpha(255);
            c.drawText(barKind, x, base - 0.4f * d, p);
            x += kindW;
        }

        if (wifi) {
            float wx = x + 8.2f * d, wy = base - 0.8f * d;
            float ex = wx + 6.1f * d;
            c.save();
            // The "!" stands over the right end of the waves, in a gap of its own.
            if (bad) c.clipOutRect(ex - 2.5f * d, base - 10.6f * d, ex + 4 * d, base + d);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2.4f * d);
            p.setStrokeCap(Paint.Cap.ROUND);
            for (int i = 1; i <= 2; i++) {
                float r = (0.6f + 4.1f * i) * d;
                p.setAlpha(!bad && i < barWifiLevel ? 255 : 80);
                br.set(wx - r, wy - r, wx + r, wy + r);
                c.drawArc(br, 228, 84, false, p);
            }
            p.setStyle(Paint.Style.FILL);
            p.setAlpha(bad ? 80 : 255);
            c.drawCircle(wx, wy - 0.4f * d, 1.8f * d, p);
            c.restore();
            if (bad) { // connected, but there is no internet behind it
                p.setAlpha(255);
                c.drawRoundRect(ex - 1.1f * d, base - 9.6f * d, ex + 1.1f * d, base - 3.4f * d, 1.1f * d, 1.1f * d, p);
                c.drawCircle(ex, base - 1.2f * d, 1.25f * d, p);
            }
            x += wifiW;
        }

        // battery with the percentage inside, like iOS 16+
        float bl = x, bt = cy - 6.2f * d, bw = 24.5f * d, bh = 12.4f * d, rr = 3.9f * d;
        p.setAlpha(96);
        c.drawRoundRect(bl, bt, bl + bw, bt + bh, rr, rr, p);
        c.drawRoundRect(bl + bw + 1.1f * d, cy - 2.1f * d, bl + bw + 2.6f * d, cy + 2.1f * d, d, d, p);
        float fillR = bl + bw * Math.max(0.08f, Math.min(1f, barPct / 100f));
        int fillInk = barCharging ? 0xFF30D158 : barPct <= 20 ? 0xFFFF453A : ink;
        p.clearShadowLayer();
        c.save();
        c.clipRect(bl, bt, fillR, bt + bh);
        p.setColor(fillInk);
        c.drawRoundRect(bl, bt, bl + bw, bt + bh, rr, rr, p);
        c.restore();
        p.setTypeface(BOLD);
        p.setTextSize(9.6f * d);
        p.setTextAlign(Paint.Align.CENTER);
        float tx = bl + bw * 0.5f, ty = cy + 3.5f * d;
        p.setColor(ink);
        c.drawText(barPctText, tx, ty, p); // over the empty part
        c.save();
        c.clipRect(bl, bt, fillR, bt + bh);
        p.setColor(barCharging || barPct <= 20 || !barDark ? 0xFF000000 : 0xFFFFFFFF);
        c.drawText(barPctText, tx, ty, p); // inverted over the filled part
        c.restore();
    }

    /** A touch may scroll or open something of another colour; looked at once the finger has been still for a while. */
    private void touched() {
        if (inApp()) resample(1000);
    }

    /** Another app is in front. Behind the Home Screen's bar is the wallpaper, which stays as it is. */
    private boolean inApp() {
        return bar && !locked && !appTint && lastBarPkg != null && !lastBarPkg.equals(getPackageName());
    }

    private void resample(long delay) {
        main.removeCallbacks(sample);
        main.postDelayed(sample, delay);
    }

    /**
     * Glyph colour follows what is behind the bar. Each look is a SurfaceFlinger readback, so there
     * is one only after a window has changed or the touches have stopped, never while they go on.
     */
    private final Runnable sample = () -> {
        if (!bar || sheetOn || locked || appTint || Island.covering() || !pm.isInteractive()) return;
        samplePkg = lastBarPkg;
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, Runnable::run, this.tintShot);
        } catch (Throwable ignored) {
        }
    };

    private final TakeScreenshotCallback tintShot = new TakeScreenshotCallback() {
        @Override
        public void onSuccess(ScreenshotResult r) {
            final String pkg = samplePkg;
            int res = -1;
            HardwareBuffer hb = r.getHardwareBuffer();
            try {
                res = Core.nativeBarTintBuffer(hb, sb, W, barDark ? 1 : 0, Island.shown() ? 1 : 0);
            } catch (Throwable ignored) {
            } finally {
                hb.close();
            }
            final int dark = res;
            main.post(() -> {
                if (dark < 0) return;
                boolean isDark = dark == 1;
                if (pkg != null) barTintCache.put(pkg, isDark);
                if ((pkg == null || pkg.equals(lastBarPkg)) && isDark != barDark && !sheetOn && !locked) {
                    barDark = isDark;
                    redrawBar();
                }
            });
        }

        @Override
        public void onFailure(int code) {
        }
    };
}
