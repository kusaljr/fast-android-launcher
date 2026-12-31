package com.f22.iosshell;

import android.app.Activity;
import android.app.ActivityOptions;
import android.app.WallpaperColors;
import android.app.WallpaperManager;
import android.appwidget.AppWidgetHost;
import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.os.UserHandle;
import android.os.UserManager;
import android.provider.MediaStore;
import android.provider.Telephony;
import android.text.TextUtils;
import android.util.SizeF;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;

public final class HomeActivity extends Activity {
    static final int SRC_HOME = 0, SRC_DOCK = 1, SRC_LIB = 2;
    static final int COLS = 4, ROWS = 6, DOCK_MAX = 4;
    static final int[][] SIZES = {{2, 2}, {4, 2}, {4, 4}};
    static final String[] SIZE_NAMES = {"Small", "Medium", "Large"};
    static final String[] CATS = {"Social", "Finance", "Entertainment", "Utilities", "Productivity", "Other"};
    private static final int REQ_BIND = 1, REQ_CONFIG = 2, HOST_ID = 0x1F22;
    /** First-run ordering so page one opens on the apps people actually reach for. */
    private static final String[] FRONT = {"gallery", "photos", "camera", "settings", "clock", "calendar",
            "calculator", "vending", "youtube", "maps", "gm", "whatsapp", "instagram", "facebook",
            "notes", "myfiles", "contacts", "music", "spotify", "weather"};

    // Geometry, in pixels.
    int W, H, topInset, botInset, dockH;
    float padX, cellW, gridTop, rowH;

    boolean edit;
    Item dragItem;
    float dragX, dragY;

    ArrayList<App> apps = new ArrayList<>();
    final HashMap<String, App> byKey = new HashMap<>();
    String[] labels = new String[0], pkgs = new String[0];
    final ArrayList<Item> items = new ArrayList<>();
    final ArrayList<App> dock = new ArrayList<>();
    private ArrayList<String> dockKeys = new ArrayList<>();
    private final HashSet<String> hidden = new HashSet<>();
    final HashMap<String, Integer> launches = new HashMap<>();
    private boolean loaded;

    Icons icons;
    Workspace ws;
    DockView dockView;
    PillView pill;
    Backdrop backdrop;
    EditBar editBar;
    DragLayer dragLayer;
    FrameLayout root, home, host;

    private SharedPreferences prefs;
    private LauncherApps la;
    AppWidgetHost widgetHost;
    AppWidgetManager widgets;
    Handler ui, bg;

    private float libP, ovP, ovDim;
    private int pendingId = -1, pendingSize;
    private boolean started;
    /** Between onStart and onStop: the shell must not trim the GL context this window draws with. */
    static volatile boolean shown;

    // ------------------------------------------------------------- behind the Lock Screen

    private static WeakReference<HomeActivity> current = new WeakReference<>(null);
    /** Nothing of Home may be seen or touched: the window is wallpaper only, and allowed over the keyguard. */
    private boolean veiled;
    /** Until when coming to the front still counts as the unlock that just happened. */
    private long revealBy;
    final Reveal reveal = new Reveal(this);
    /** An app going home: another's, whose card One UI moves, or one of ours. */
    final Landing landing = new Landing(this);
    final Flight flight = new Flight(this);

    /** See {@link LockController#homeVeiled}. The content goes before the permission is given. */
    static void veil() {
        HomeActivity a = current.get();
        if (a == null || a.veiled) return;
        a.veiled = true;
        a.reveal.end();
        a.root.setVisibility(View.INVISIBLE);
        a.setShowWhenLocked(true);
    }

    /** Back to an ordinary Home, the permission going before the content returns. */
    static void unveil() {
        HomeActivity a = current.get();
        if (a == null || !a.veiled) return;
        a.ui.removeCallbacks(a.toLock);
        a.setShowWhenLocked(false);
        a.root.setVisibility(View.VISIBLE);
        a.veiled = false;
        a.revealBy = SystemClock.uptimeMillis() + 1500;
        a.revealIfDue();
        if (a.resumed) a.clockTick.run();
    }

    /** Behind another app this lapses: going Home later is not an unlock. */
    private void revealIfDue() {
        if (!started || veiled || SystemClock.uptimeMillis() > revealBy) return;
        revealBy = 0;
        reveal.play();
    }

    static boolean exists() {
        return current.get() != null;
    }

    static HomeActivity get() {
        return current.get();
    }

    /** The same without a lock, for {@link TestReceiver}. */
    static void revealNow() {
        HomeActivity a = current.get();
        if (a != null && a.started && !a.veiled) a.reveal.play();
    }

    private final Runnable toLock = () -> {
        if (this.resumed && veiled && !LockController.reclaimToLock(this)) unveil();
    };

    /** The Camera has left the screen: the Lock Screen can come back over the bare wallpaper. */
    @Override
    public void onEnterAnimationComplete() {
        super.onEnterAnimationComplete();
        if (LockController.isCameraFromLock()) toLock.run();
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        // The manifest says true, so that a Home created by a gesture on the locked phone is not preceded
        // by the stock keyguard; whether that holds is decided here, before there is anything to see.
        if (!LockController.homeVeiled()) setShowWhenLocked(false);
        Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
        U.init(this, bounds.width(), bounds.height());

        Window w = getWindow();
        w.setDecorFitsSystemWindows(false);
        w.setStatusBarColor(0);
        w.setNavigationBarColor(0);
        w.setNavigationBarContrastEnforced(false);
        w.setStatusBarContrastEnforced(false);
        WindowManager.LayoutParams lp = w.getAttributes();
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.preferredDisplayModeId = U.fastest(getDisplay());
        w.setAttributes(lp);

        ui = new Handler(Looper.getMainLooper());
        HandlerThread t = new HandlerThread("ioscore-bg");
        t.start();
        bg = new Handler(t.getLooper());
        prefs = getSharedPreferences("home", 0);
        la = getSystemService(LauncherApps.class);
        widgets = AppWidgetManager.getInstance(this);
        widgetHost = new AppWidgetHost(getApplicationContext(), HOST_ID);
        icons = new Icons(this, bg, ui);

        root = new FrameLayout(this) {
            @Override
            protected void onSizeChanged(int nw, int nh, int ow, int oh) {
                W = nw;
                H = nh;
                geom();
            }

            @Override
            protected void dispatchDraw(Canvas c) {
                super.dispatchDraw(c);
                flight.draw(c);
            }
        };
        current = new WeakReference<>(this);
        if (LockController.homeVeiled()) veil();
        root.setOnApplyWindowInsetsListener((v, in) -> {
            Insets s = in.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout());
            Insets n = in.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars());
            if (s.top != topInset || n.bottom != botInset) {
                topInset = s.top;
                botInset = n.bottom;
                geom();
            }
            return in;
        });
        backdrop = new Backdrop(this);
        home = new FrameLayout(this);
        ws = new Workspace(this);
        pill = new PillView(this);
        dockView = new DockView(this);
        editBar = new EditBar(this);
        editBar.setVisibility(View.GONE);
        host = new FrameLayout(this);
        dragLayer = new DragLayer(this);
        home.addView(ws, new FrameLayout.LayoutParams(-1, -1));
        home.addView(pill);
        home.addView(dockView);
        home.addView(editBar);
        root.addView(backdrop, new FrameLayout.LayoutParams(-1, -1));
        root.addView(home, new FrameLayout.LayoutParams(-1, -1));
        root.addView(host, new FrameLayout.LayoutParams(-1, -1));
        root.addView(dragLayer, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);

        restore();
        loadApps();
        loadWallpaper();
        la.registerCallback(packages, ui);
        registerReceiver(wallpaperChanged, new IntentFilter(Intent.ACTION_WALLPAPER_CHANGED));
        IntentFilter df = new IntentFilter(Intent.ACTION_DATE_CHANGED);
        df.addAction(Intent.ACTION_TIME_CHANGED);
        df.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        registerReceiver(dateChanged, df);
        lastDay = LocalDate.now().toEpochDay();
    }

    // ---------------------------------------------------------------- geometry

    private void geom() {
        if (W == 0) return;
        padX = U.dp(12);
        cellW = (W - 2 * padX) / COLS;
        dockH = U.icon + U.dp(34);
        int dockBottom = Math.max(botInset, U.dp(10)) + U.dp(4);
        int pillH = U.dp(30), pillBottom = dockBottom + dockH + U.dp(12);
        gridTop = topInset + U.dp(14);
        rowH = (H - pillBottom - pillH - U.dp(6) - gridTop) / ROWS;

        FrameLayout.LayoutParams d = new FrameLayout.LayoutParams(W - 2 * (int) padX, dockH, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        d.bottomMargin = dockBottom;
        dockView.setLayoutParams(d);
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(U.dp(150), pillH, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        p.bottomMargin = pillBottom;
        pill.setLayoutParams(p);
        editBar.setLayoutParams(new FrameLayout.LayoutParams(-1, topInset + U.dp(8), Gravity.TOP));

        for (Item it : items) it.placed = false;
        for (App a : apps) a.disp = null;
        relayout();
        ws.lib.changed();
    }

    int blockW(int sx) {
        return Math.round(sx * cellW - (cellW - U.icon));
    }

    int blockH(int sy) {
        return Math.round(sy * rowH - (rowH - U.icon));
    }

    private static int fit(boolean[] occ, int sx, int sy) {
        for (int cy = 0; cy + sy <= ROWS; cy++) {
            next:
            for (int cx = 0; cx + sx <= COLS; cx++) {
                for (int dy = 0; dy < sy; dy++) {
                    for (int dx = 0; dx < sx; dx++) {
                        if (occ[(cy + dy) * COLS + cx + dx]) continue next;
                    }
                }
                return cy * COLS + cx;
            }
        }
        return -1;
    }

    /** Flows the ordered item list onto 4x6 pages, iOS style: first free slot that fits. */
    void relayout() {
        if (W == 0) return;
        boolean[] occ = new boolean[COLS * ROWS];
        int page = 0;
        for (int i = 0; i < items.size(); i++) {
            Item it = items.get(i);
            int pos = fit(occ, it.sx, it.sy);
            if (pos < 0) {
                page++;
                Arrays.fill(occ, false);
                pos = 0;
            }
            for (int dy = 0; dy < it.sy; dy++) {
                for (int dx = 0; dx < it.sx; dx++) occ[pos + dy * COLS + dx] = true;
            }
            float nx = padX + (pos % COLS) * cellW, ny = gridTop + (pos / COLS) * rowH;
            if (!it.placed || it.page != page) {
                it.x = nx;
                it.y = ny;
                it.placed = true;
            }
            it.page = page;
            it.cx = pos % COLS;
            it.cy = pos / COLS;
            it.tx = nx;
            it.ty = ny;
        }
        int n = page + 1;
        ws.setPages(Math.max(n, ws.pages.size()));
        for (PageView pv : ws.pages) pv.items.clear();
        for (int i = 0; i < items.size(); i++) {
            Item it = items.get(i);
            PageView pv = ws.pages.get(it.page);
            pv.items.add(it);
            if (it.view != null && it.view.getParent() != pv) {
                PageView.detach(it.view);
                pv.addView(it.view);
            }
        }
        ws.setPages(n);
        for (PageView pv : ws.pages) {
            pv.requestLayout();
            pv.invalidate();
        }
        pill.set(ws.pos / W, ws.count());
        startTick();
    }

    // ------------------------------------------------------------- per-frame

    private boolean ticking;
    private long tickLast;

    void startTick() {
        if (!ticking) {
            ticking = true;
            Choreographer.getInstance().postFrameCallback(tick);
        }
    }

    /** Eases items into their slots and drives the jiggle while editing. */
    private final Choreographer.FrameCallback tick = t -> {
        ticking = false;
        float dt = tickLast == 0 || t - tickLast > 100_000_000L ? 1 / 90f : (t - tickLast) * 1e-9f;
        tickLast = t;
        float k = 1 - (float) Math.exp(-dt * 16);
        // The jiggle rests while a sheet or menu covers the home screen.
        boolean more = edit && !overlayOpen();
        long now = SystemClock.uptimeMillis();
        for (int i = 0; i < items.size(); i++) {
            Item it = items.get(i);
            if (it.x != it.tx || it.y != it.ty) {
                it.x += (it.tx - it.x) * k;
                it.y += (it.ty - it.y) * k;
                if (Math.abs(it.tx - it.x) < 0.5f && Math.abs(it.ty - it.y) < 0.5f) {
                    it.x = it.tx;
                    it.y = it.ty;
                } else {
                    more = true;
                }
            }
            View v = it.view;
            if (v != null) {
                v.setTranslationX(it.x - it.tx);
                v.setTranslationY(it.y - it.ty);
                v.setRotation(edit ? PageView.jiggle(now, i) * 0.28f : 0);
                v.setAlpha(it == dragItem ? 0.45f : 1f);
            }
        }
        float at = W > 0 ? ws.pos / W : 0;
        for (int i = 0; i < ws.pages.size(); i++) {
            if (Math.abs(i - at) < 1.2f) ws.pages.get(i).invalidate();
        }
        if (edit) dockView.invalidate();
        if (more) startTick();
        else tickLast = 0;
    };

    private boolean iconsPosted;

    void iconsChanged() {
        if (iconsPosted) return;
        iconsPosted = true;
        root.postOnAnimation(() -> {
            iconsPosted = false;
            invalidateTree(root);
        });
    }

    private final Runnable prewarm = () -> {
        if (this.preloaded && started && !edit && !overlayOpen() && !icons.busy()) ws.prewarm();
    };

    /** Every requested icon is in the cache: a quiet moment to pre-render the other pages. */
    void iconsIdle() {
        ui.removeCallbacks(prewarm);
        ui.postDelayed(prewarm, 300);
    }

    static void invalidateTree(View v) {
        v.invalidate();
        if (v instanceof ViewGroup && !(v instanceof WidgetCard)) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) invalidateTree(g.getChildAt(i));
        }
    }

    // --------------------------------------------------------------- drawing

    void drawApp(Canvas c, App app, float left, float top, float size, float scale, float rot,
            boolean label, boolean badge, boolean dimmed) {
        float f = size / U.icon, cx = left + size / 2, cy = top + size / 2;
        boolean xf = scale != 1f || rot != 0f;
        if (xf) {
            c.save();
            if (rot != 0f) c.rotate(rot, cx, cy);
            if (scale != 1f) c.scale(scale, scale, cx, cy);
        }
        Bitmap b = icons.get(app);
        if (b != null) {
            float p = U.pad * f;
            U.r.set(left - p, top - p, left + size + p, top + size + p);
            c.drawBitmap(b, null, U.r, dimmed ? U.dim : U.bmp);
            if (icons.isClock(app)) drawClockHands(c, cx, cy, size * 0.435f, dimmed);
        } else {
            c.save();
            c.translate(left, top);
            c.scale(f, f);
            U.fill.setColor(0x2EFFFFFF);
            c.drawPath(U.squircle, U.fill);
            c.restore();
        }
        if (badge) drawBadge(c, left + U.dp(2), top + U.dp(2));
        if (xf) c.restore();
        // The label stays outside the press/jiggle transform: text drawn under a changing
        // scale or rotation has to be re-rasterised (shadow blur included) every frame.
        if (label) drawLabel(c, app, cx, top + size + U.dp(17.5f));
    }

    void drawLabel(Canvas c, App app, float cx, float y) {
        if (app.disp == null) {
            app.disp = TextUtils.ellipsize(app.label, U.label, cellW - U.dp(13), TextUtils.TruncateAt.END);
        }
        c.drawText(app.disp, 0, app.disp.length(), cx, y, U.label);
    }

    static void drawBadge(Canvas c, float cx, float cy) {
        U.fill.setColor(0xF2DADADF);
        c.drawCircle(cx, cy, U.dp(10.5f), U.fill);
        U.stroke.setColor(0xFF2C2C2E);
        U.stroke.setStrokeWidth(U.dp(2.2f));
        c.drawLine(cx - U.dp(4.6f), cy, cx + U.dp(4.6f), cy, U.stroke);
    }

    private static final Calendar CLOCK_CAL = Calendar.getInstance();

    /** Live hour, minute and second hands over the cached Clock icon dial. */
    private static void drawClockHands(Canvas c, float cx, float cy, float r, boolean dimmed) {
        CLOCK_CAL.setTimeInMillis(System.currentTimeMillis());
        float sec = CLOCK_CAL.get(Calendar.SECOND);
        float min = CLOCK_CAL.get(Calendar.MINUTE) + sec / 60f;
        float hr = (CLOCK_CAL.get(Calendar.HOUR_OF_DAY) % 12) + min / 60f;
        int ink = dimmed ? 0xFF121214 : 0xFF1C1C1E;
        int orange = dimmed ? 0xFFA86200 : 0xFFFF9500;
        int pin = dimmed ? 0xFFA8A8A8 : 0xFFFFFFFF;
        clockHand(c, cx, cy, hr * 30f, r * 0.52f, r * 0.088f, ink);
        clockHand(c, cx, cy, min * 6f, r * 0.80f, r * 0.068f, ink);
        U.fill.setColor(ink);
        c.drawCircle(cx, cy, r * 0.062f, U.fill);
        double an = Math.toRadians(sec * 6f - 90f);
        float sx = (float) Math.cos(an), sy = (float) Math.sin(an);
        U.stroke.setColor(orange);
        U.stroke.setStrokeWidth(Math.max(1.2f, r * 0.026f));
        c.drawLine(cx - sx * r * 0.18f, cy - sy * r * 0.18f, cx + sx * r * 0.86f, cy + sy * r * 0.86f, U.stroke);
        U.fill.setColor(orange);
        c.drawCircle(cx, cy, r * 0.044f, U.fill);
        U.fill.setColor(pin);
        c.drawCircle(cx, cy, r * 0.018f, U.fill);
    }

    private static void clockHand(Canvas c, float cx, float cy, float deg, float len, float w, int color) {
        double an = Math.toRadians(deg - 90f);
        float sx = (float) Math.cos(an), sy = (float) Math.sin(an);
        U.stroke.setColor(color);
        U.stroke.setStrokeWidth(w * 0.44f);
        c.drawLine(cx, cy, cx + sx * len * 0.24f, cy + sy * len * 0.24f, U.stroke);
        U.stroke.setStrokeWidth(w);
        c.drawLine(cx + sx * len * 0.18f, cy + sy * len * 0.18f, cx + sx * len, cy + sy * len, U.stroke);
    }

    private boolean resumed;
    private long lastDay;

    private final BroadcastReceiver dateChanged = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            checkDate(true);
        }
    };

    private void checkDate(boolean force) {
        long day = LocalDate.now().toEpochDay();
        if (force || day != lastDay) {
            lastDay = day;
            icons.newDay();
            invalidateTree(root);
        }
    }

    private boolean pageHasClock(int page) {
        for (Item it : items) {
            if (it.type == Item.APP && it.page == page && icons.isClock(it.app)) return true;
        }
        return false;
    }

    private boolean dockHasClock() {
        for (App a : dock) if (icons.isClock(a)) return true;
        return false;
    }

    private final Runnable clockTick = new Runnable() {
        @Override
        public void run() {
            if (!resumed) return;
            checkDate(false);
            if (overlayOpen()) {
                invalidateTree(host);
            } else if (ws.cur >= ws.pages.size()) {
                View g = ws.lib.getChildAt(0);
                if (g != null) g.invalidate();
            } else {
                if (pageHasClock(ws.cur)) ws.pages.get(ws.cur).invalidate();
                if (dockHasClock()) dockView.invalidate();
            }
            ui.removeCallbacks(this);
            ui.postDelayed(this, nextSecond() + 8);
        }
    };

    /** Until a clock should next move, in ms. While an app flies home it sits a second out. */
    static long nextSecond() {
        long ms = 1000 - System.currentTimeMillis() % 1000;
        HomeActivity a = current.get();
        return a != null && (a.flight.on() || ms < a.landing.calm()) ? ms + 1000 : ms;
    }

    // ------------------------------------------------------------ app model

    private final Runnable reload = this::loadApps;

    private final LauncherApps.Callback packages = new LauncherApps.Callback() {
        private void changed(String pkg) {
            if (pkg != null) icons.forget(pkg);
            ui.removeCallbacks(reload);
            ui.postDelayed(reload, 250);
        }

        @Override
        public void onPackageRemoved(String p, UserHandle u) {
            changed(p);
        }

        @Override
        public void onPackageAdded(String p, UserHandle u) {
            changed(p);
        }

        @Override
        public void onPackageChanged(String p, UserHandle u) {
            changed(p);
        }

        @Override
        public void onPackagesAvailable(String[] p, UserHandle u, boolean replacing) {
            changed(null);
        }

        @Override
        public void onPackagesUnavailable(String[] p, UserHandle u, boolean replacing) {
            changed(null);
        }
    };

    private void loadApps() {
        bg.post(() -> {
            final ArrayList<App> list = new ArrayList<>();
            try {
                UserManager um = getSystemService(UserManager.class);
                UserHandle me = Process.myUserHandle();
                for (UserHandle u : la.getProfiles()) {
                    for (LauncherActivityInfo i : la.getActivityList(null, u)) {
                        App a = new App();
                        a.info = i;
                        a.cn = i.getComponentName();
                        a.pkg = a.cn.getPackageName();
                        a.user = u;
                        CharSequence l = i.getLabel();
                        a.label = l == null ? a.pkg : l.toString().trim();
                        a.key = a.cn.flattenToShortString() + (u.equals(me) ? "" : "#" + um.getSerialNumberForUser(u));
                        ApplicationInfo ai = i.getApplicationInfo();
                        a.system = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                        a.cat = Core.nativeAppCategory(a.pkg, a.label, ai.category);
                        a.installed = i.getFirstInstallTime();
                        list.add(a);
                    }
                }
            } catch (RuntimeException e) {
                return;
            }
            Collections.sort(list, (x, y) -> x.label.compareToIgnoreCase(y.label));
            ui.post(() -> onApps(list));
        });
    }

    private void onApps(ArrayList<App> list) {
        if (loaded) dockKeys = keys(dock);
        apps = list;
        byKey.clear();
        labels = new String[list.size()];
        pkgs = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            App a = list.get(i);
            byKey.put(a.key, a);
            labels[i] = a.label;
            pkgs[i] = a.pkg;
        }
        if (!prefs.getBoolean("seeded", false) && !loaded) {
            seed();
        } else {
            adoptBundled();
            for (Iterator<Item> it = items.iterator(); it.hasNext(); ) {
                Item i = it.next();
                if (i.type != Item.APP) continue;
                i.app = byKey.get(i.key);
                if (i.app == null) it.remove();
            }
            dock.clear();
            for (String k : dockKeys) {
                App a = byKey.get(k);
                if (a == null && k.startsWith("com.android.chrome/")) a = find("de.baumann.browser");
                if (a != null && !dock.contains(a) && dock.size() < DOCK_MAX) dock.add(a);
            }
            App foss = find("de.baumann.browser");
            if (foss != null && !dock.contains(foss) && dock.size() < DOCK_MAX) {
                dock.add(Math.min(2, dock.size()), foss);
                for (Iterator<Item> it = items.iterator(); it.hasNext(); ) {
                    Item i = it.next();
                    if (i.type == Item.APP && foss.key.equals(i.key)) it.remove();
                }
            }
            HashSet<String> placed = new HashSet<>(hidden);
            for (Item i : items) if (i.type == Item.APP) placed.add(i.key);
            for (App a : dock) placed.add(a.key);
            for (App a : list) if (!placed.contains(a.key)) items.add(Item.app(a));
        }
        loaded = true;
        save();
        relayout();
        rebuildLibrary();
        dockView.invalidate();
        onPage(ws.cur);
        invalidateTree(host);
        ui.removeCallbacks(preload);
        ui.postDelayed(preload, 350);
    }

    /**
     * Once the first page is on screen, render the remaining icons while nothing is moving,
     * so the first swipe to another page never waits on (or stutters behind) icon decoding.
     */
    private boolean preloaded;

    private final Runnable preload = () -> {
        preloaded = true;
        ArrayList<App> order = new ArrayList<>(dock);
        for (Item i : items) if (i.type == Item.APP && i.app != null) order.add(i.app);
        order.addAll(apps);
        HashSet<String> seen = new HashSet<>();
        for (App a : order) {
            if (seen.size() >= Icons.MAX_ICONS) break;
            if (seen.add(a.key)) icons.get(a);
        }
        if (!icons.busy()) iconsIdle();
    };

    /**
     * Once, on a layout made before they existed: the bundled Phone, Clock, Notes and Calculator
     * take the dock and Home Screen places of the stock apps they stand in for. The stock icons
     * are not lost, they are re-added after the last app like anything newly installed.
     */
    private void adoptBundled() {
        adopt("bundled", new String[][] {{"com.samsung.android.dialer/", ".PhoneActivity"}, {"com.sec.android.app.clockpackage/", ".ClockActivity"},
                {"com.samsung.android.app.notes/", ".NotesActivity"}, {"com.sec.android.app.popupcalculator/", ".CalcActivity"}});
        // There was a bundled Camera once: the phone's own takes its place back.
        App cam = find("com.sec.android.app.camera");
        String old = getPackageName() + "/.CameraActivity";
        if (cam != null && !byKey.containsKey(old)) {
            boolean docked = dockKeys.contains(old);
            if (docked) dockKeys.replaceAll(k -> k.equals(old) ? cam.key : k);
            Item slot = null;
            for (Item i : items) if (i.type == Item.APP && old.equals(i.key)) slot = i;
            if (docked || slot != null) {
                items.removeIf(i -> i.type == Item.APP && (cam.key.equals(i.key) || docked && old.equals(i.key)));
                if (slot != null) slot.key = cam.key;
                hidden.remove(cam.key);
            }
        }
        // The Calendar replaces Digital Patro for good: that one leaves the Home Screen (it stays in the App Library).
        if (adopt("bundledCalendar", new String[][] {{"com.rudrakx.calendar/", ".CalendarActivity"}})) {
            for (App x : apps) if (x.pkg.equals("com.rudrakx.calendar")) hidden.add(x.key);
        }
    }

    /** True the one time it did something. */
    private boolean adopt(String flag, String[][] map) {
        if (prefs.getBoolean(flag, false)) return false;
        boolean any = false;
        for (String[] m : map) {
            final String ours = getPackageName() + "/" + m[1];
            if (!byKey.containsKey(ours)) continue;
            any = true;
            boolean docked = dockKeys.contains(ours);
            for (int k = 0; k < dockKeys.size() && !docked; k++) {
                if (dockKeys.get(k).startsWith(m[0])) {
                    dockKeys.set(k, ours);
                    docked = true;
                }
            }
            Item slot = null;
            for (Item i : items) if (i.type == Item.APP && i.key != null && i.key.startsWith(m[0]) && slot == null) slot = i;
            if (docked || slot != null) {
                final Item keep = slot;
                items.removeIf(i -> i.type == Item.APP && ours.equals(i.key) && i != keep);
            }
            if (slot != null) {
                if (docked) items.remove(slot);
                else slot.key = ours;
            }
        }
        if (any) prefs.edit().putBoolean(flag, true).apply();
        return any;
    }

    private App find(String pkg) {
        if (pkg == null) return null;
        for (App a : apps) if (a.pkg.equals(pkg)) return a;
        return null;
    }

    private App resolve(Intent i, String... hints) {
        App a = null;
        try {
            ResolveInfo r = getPackageManager().resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY);
            if (r != null && r.activityInfo != null) {
                // By activity first: this package holds several apps (Phone, Notes, Clock, Calculator).
                ComponentName cn = new ComponentName(r.activityInfo.packageName, r.activityInfo.name);
                for (App x : apps) if (x.cn.equals(cn)) a = x;
                if (a == null) a = find(r.activityInfo.packageName);
            }
        } catch (RuntimeException ignored) {
        }
        for (int h = 0; a == null && h < hints.length; h++) {
            for (App x : apps) {
                if (x.pkg.contains(hints[h])) {
                    a = x;
                    break;
                }
            }
        }
        return a;
    }

    /** First run: Phone, Messages, Chrome, Camera in the dock; the Calendar, with its month, across the top. */
    private void seed() {
        dock.clear();
        items.clear();
        App[] want = {
            resolve(new Intent(Intent.ACTION_DIAL), "dialer", "phone"),
            find(Telephony.Sms.getDefaultSmsPackage(this)),
            find("de.baumann.browser"),
            resolve(new Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA), "camera"),
        };
        if (want[1] == null) want[1] = resolve(new Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")), "messaging", "mms");
        if (want[2] == null) want[2] = resolve(new Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")), "browser");
        for (App a : want) if (a != null && !dock.contains(a)) dock.add(a);

        Item cal = Item.widget(Item.BUILTIN, Builtin.CALENDAR, 4, 2);
        attach(cal);
        items.add(cal);
        ArrayList<App> rest = new ArrayList<>(apps);
        rest.removeAll(dock);
        final HashMap<App, Integer> rank = new HashMap<>();
        for (App a : rest) {
            int r = FRONT.length;
            String hay = (a.pkg + " " + a.label).toLowerCase();
            for (int i = 0; i < FRONT.length; i++) {
                if (hay.contains(FRONT[i])) {
                    r = i;
                    break;
                }
            }
            rank.put(a, r);
        }
        Collections.sort(rest, (x, y) -> {
            int d = rank.get(x) - rank.get(y);
            return d != 0 ? d : x.label.compareToIgnoreCase(y.label);
        });
        for (App a : rest) items.add(Item.app(a));
    }

    private static ArrayList<String> keys(List<App> l) {
        ArrayList<String> out = new ArrayList<>();
        for (App a : l) out.add(a.key);
        return out;
    }

    private void restore() {
        for (String line : prefs.getString("items", "").split("\n")) {
            if (line.isEmpty()) continue;
            Item it = Item.parse(line);
            if (it == null) continue;
            if (it.type != Item.APP && !attach(it)) {
                if (it.type == Item.WIDGET) widgetHost.deleteAppWidgetId(it.id);
                continue;
            }
            items.add(it);
        }
        for (String k : prefs.getString("dock", "").split("\n")) if (!k.isEmpty()) dockKeys.add(k);
        for (String k : prefs.getString("hidden", "").split("\n")) if (!k.isEmpty()) hidden.add(k);
        for (String l : prefs.getString("launch", "").split("\n")) {
            int tab = l.lastIndexOf('\t');
            if (tab <= 0) continue;
            try {
                launches.put(l.substring(0, tab), Integer.parseInt(l.substring(tab + 1)));
            } catch (NumberFormatException ignored) {
            }
        }
    }

    void save() {
        if (!loaded) return;
        StringBuilder s = new StringBuilder();
        for (Item it : items) s.append(it.save()).append('\n');
        prefs.edit().putString("items", s.toString())
                .putString("dock", TextUtils.join("\n", keys(dock)))
                .putString("hidden", TextUtils.join("\n", hidden))
                .putBoolean("seeded", true).apply();
    }

    private int launchCount(App a) {
        Integer n = launches.get(a.key);
        return n == null ? 0 : n;
    }

    /** Most-used apps first (ties alphabetical); drives Suggestions and card ordering. */
    ArrayList<App> ranked(List<App> src) {
        ArrayList<App> out = new ArrayList<>(src);
        Collections.sort(out, (x, y) -> {
            int d = launchCount(y) - launchCount(x);
            return d != 0 ? d : x.label.compareToIgnoreCase(y.label);
        });
        return out;
    }

    private void rebuildLibrary() {
        ArrayList<LibraryView.Cat> cats = ws.lib.cats;
        cats.clear();
        if (apps.isEmpty()) {
            ws.lib.changed();
            return;
        }
        LibraryView.Cat sug = new LibraryView.Cat();
        sug.name = "Suggestions";
        ArrayList<App> top = ranked(apps);
        sug.apps.addAll(top.subList(0, Math.min(8, top.size())));
        cats.add(sug);
        LibraryView.Cat rec = new LibraryView.Cat();
        rec.name = "Recently Added";
        ArrayList<App> recent = new ArrayList<>(apps);
        Collections.sort(recent, (x, y) -> Long.compare(y.installed, x.installed));
        rec.apps.addAll(recent.subList(0, Math.min(8, recent.size())));
        cats.add(rec);
        for (int c = 0; c < CATS.length; c++) {
            LibraryView.Cat cat = new LibraryView.Cat();
            cat.name = CATS[c];
            for (App a : apps) if (a.cat == c) cat.apps.add(a);
            if (cat.apps.isEmpty()) continue;
            ArrayList<App> r = ranked(cat.apps);
            cat.apps.clear();
            cat.apps.addAll(r);
            cats.add(cat);
        }
        ws.lib.changed();
    }

    // -------------------------------------------------------------- actions

    void launch(App app, View v, float l, float t, float size) {
        try {
            int[] o = new int[2];
            v.getLocationOnScreen(o);
            Rect r = new Rect((int) (o[0] + l), (int) (o[1] + t), (int) (o[0] + l + size), (int) (o[1] + t + size));
            Bundle opts = ActivityOptions.makeScaleUpAnimation(v, (int) l, (int) t, (int) size, (int) size).toBundle();
            try {
                la.startMainActivity(app.cn, app.user, r, opts);
            } catch (SecurityException e) {
                startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(app.cn)
                        .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED), opts);
            }
            launches.merge(app.key, 1, Integer::sum);
            StringBuilder s = new StringBuilder();
            for (HashMap.Entry<String, Integer> e : launches.entrySet()) {
                s.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
            }
            prefs.edit().putString("launch", s.toString()).apply();
        } catch (RuntimeException e) {
            Toast.makeText(this, "Can't open " + app.label, Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * The icon of an app that is being closed, on this page or in the dock, and where that is on screen.
     * Failing the very activity, any of that app's: tasks do not always start where the icon points.
     */
    App findIcon(ComponentName cn, UserHandle user, RectF out) {
        for (int pass = 0; pass < 2; pass++) {
            if (pass == 1 && cn.getPackageName().equals(getPackageName())) break; // ours are many apps in one
            if (ws.cur < ws.pages.size()) {
                for (Item it : ws.pages.get(ws.cur).items) {
                    if (it.type != Item.APP || it.app == null || !matches(it.app, cn, user, pass == 0)) continue;
                    float l = it.x + (cellW - U.icon) / 2;
                    out.set(l, it.y, l + U.icon, it.y + U.icon);
                    return it.app;
                }
            }
            for (int i = 0; i < dock.size() && ws.cur < ws.pages.size(); i++) {
                if (!matches(dock.get(i), cn, user, pass == 0)) continue;
                float l = dockView.getLeft() + dockView.left(i), t = dockView.getTop() + dockView.top();
                out.set(l, t, l + U.icon, t + U.icon);
                return dock.get(i);
            }
        }
        return null;
    }

    private static boolean matches(App a, ComponentName cn, UserHandle user, boolean exact) {
        return (exact ? cn.equals(a.cn) : cn.getPackageName().equals(a.pkg)) && (user == null || user.equals(a.user));
    }

    /** Whether the page and the dock should leave this icon out: its app is on the way to it. */
    boolean flying(App app) {
        return landing.flying(app) || flight.flying(app);
    }

    void invalidateIcon(App app) {
        if (dock.contains(app)) dockView.invalidate();
        for (PageView p : ws.pages) if (p.getVisibility() == View.VISIBLE) p.invalidate();
    }

    private Item homeItem(App app) {
        for (Item it : items) if (it.app == app) return it;
        return null;
    }

    void showAppMenu(final App app, float l, float t, float size, int src) {
        final boolean inDock = dock.contains(app);
        final Item hi = homeItem(app);
        ArrayList<MenuOverlay.Entry> m = new ArrayList<>();
        if (inDock) m.add(new MenuOverlay.Entry("Unpin from Dock", U.G_DOCK, () -> unpin(app)));
        else if (dock.size() < DOCK_MAX) m.add(new MenuOverlay.Entry("Pin to Dock", U.G_DOCK, () -> pin(app)));
        if (!inDock && hi == null) m.add(new MenuOverlay.Entry("Add to Home Screen", U.G_PLUS_SQ, () -> addToHome(app)));
        m.add(new MenuOverlay.Entry("App Info", U.G_INFO, () -> {
            try {
                la.startAppDetailsActivity(app.cn, app.user, null, null);
            } catch (RuntimeException e) {
                startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + app.pkg)));
            }
        }));
        if (src != SRC_LIB) m.add(new MenuOverlay.Entry("Edit Home Screen", U.G_EDIT, () -> setEdit(true)));
        if (hi != null) m.add(new MenuOverlay.Entry("Remove from Home Screen", U.G_MINUS, () -> removeItem(hi)));
        if (!app.system && !app.pkg.equals(getPackageName())) { // the bundled apps are the shell itself
            MenuOverlay.Entry del = new MenuOverlay.Entry("Uninstall App", U.G_TRASH, () -> {
                try {
                    startActivity(new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + app.pkg))
                            .putExtra(Intent.EXTRA_USER, app.user));
                } catch (RuntimeException e) {
                    Toast.makeText(this, "Can't uninstall " + app.label, Toast.LENGTH_SHORT).show();
                }
            });
            del.color = U.RED;
            m.add(del);
        }
        new MenuOverlay(this, new RectF(l, t, l + size, t + size), app, m).show();
    }

    void showWidgetMenu(final Item it) {
        ArrayList<MenuOverlay.Entry> m = new ArrayList<>();
        for (int i = 0; i < SIZES.length; i++) {
            final int size = i;
            MenuOverlay.Entry e = new MenuOverlay.Entry(SIZE_NAMES[i], U.G_SMALL + i, () -> resize(it, size));
            e.check = it.sx == SIZES[i][0] && it.sy == SIZES[i][1];
            m.add(e);
        }
        if (!edit) m.add(new MenuOverlay.Entry("Edit Home Screen", U.G_EDIT, () -> setEdit(true)));
        MenuOverlay.Entry del = new MenuOverlay.Entry("Remove Widget", U.G_MINUS, () -> removeItem(it));
        del.color = U.RED;
        m.add(del);
        RectF r = new RectF();
        ws.pages.get(Math.min(it.page, ws.pages.size() - 1)).blockOnScreen(it, r);
        new MenuOverlay(this, r, null, m).show();
    }

    void setEdit(boolean on) {
        if (edit == on) return;
        reveal.end();
        edit = on;
        editBar.setVisibility(on ? View.VISIBLE : View.GONE);
        if (on) {
            editBar.setAlpha(0);
            editBar.animate().alpha(1).setDuration(180);
        }
        ShellService.quiet(on && started);
        WindowInsetsController ic = getWindow().getInsetsController();
        if (ic != null) {
            ic.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            if (on) ic.hide(WindowInsets.Type.statusBars());
            else ic.show(WindowInsets.Type.statusBars());
        }
        if (!on) {
            if (dragItem != null) dragEnd();
            save();
        }
        dockView.invalidate();
        startTick();
    }

    void removeItem(Item it) {
        if (!items.remove(it)) return;
        if (it.type == Item.APP) {
            hidden.add(it.key);
        } else {
            PageView.detach(it.view);
            if (it.type == Item.WIDGET) widgetHost.deleteAppWidgetId(it.id);
        }
        relayout();
        save();
    }

    /** Tapping a built-in widget opens the matching app (ours for the calendar). */
    void openBuiltin(Item it) {
        String[] hints = it.id == Builtin.CALENDAR ? new String[] {".CalendarActivity"}
                : it.id == Builtin.CLOCK ? new String[] {"clock"} : null;
        if (hints == null) {
            try {
                startActivity(new Intent(Intent.ACTION_POWER_USAGE_SUMMARY));
            } catch (RuntimeException ignored) {
            }
            return;
        }
        for (String h : hints) {
            for (App a : apps) {
                if (a.key.endsWith(h) || (a.pkg + " " + a.label).toLowerCase().contains(h)) {
                    launch(a, it.view, 0, 0, Math.min(it.view.getWidth(), it.view.getHeight()));
                    return;
                }
            }
        }
    }

    void pin(App app) {
        if (dock.size() >= DOCK_MAX || dock.contains(app)) return;
        Item hi = homeItem(app);
        if (hi != null) items.remove(hi);
        hidden.remove(app.key);
        dock.add(app);
        relayout();
        dockView.invalidate();
        save();
    }

    void unpin(App app) {
        if (!dock.remove(app)) return;
        items.add(Item.app(app));
        relayout();
        dockView.invalidate();
        save();
    }

    void addToHome(App app) {
        if (homeItem(app) != null) return;
        hidden.remove(app.key);
        Item it = Item.app(app);
        items.add(it);
        relayout();
        save();
        ws.snapTo(it.page);
    }

    // -------------------------------------------------------------- widgets

    private boolean attach(Item it) {
        try {
            if (it.type == Item.BUILTIN) {
                it.view = new WidgetCard(this, new Builtin(this, it.id));
                // Cached as a small GPU texture: moving a page never re-rasterises it.
                it.view.setLayerType(View.LAYER_TYPE_HARDWARE, null);
                return true;
            }
            AppWidgetProviderInfo info = widgets.getAppWidgetInfo(it.id);
            if (info == null) return false;
            AppWidgetHostView hv = widgetHost.createView(this, it.id, info);
            hv.setPadding(0, 0, 0, 0);
            it.view = new WidgetCard(this, hv);
            it.view.setLayerType(View.LAYER_TYPE_HARDWARE, null);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private Bundle sizeOptions(int sx, int sy) {
        int w = Math.round(blockW(sx) / U.d), h = Math.round(blockH(sy) / U.d);
        Bundle o = new Bundle();
        o.putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, w);
        o.putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, w);
        o.putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, h);
        o.putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, h);
        return o;
    }

    private void sizeWidget(Item it) {
        if (it.type != Item.WIDGET || !(it.view instanceof WidgetCard) || W == 0) return;
        View hv = ((WidgetCard) it.view).getChildAt(0);
        if (!(hv instanceof AppWidgetHostView)) return;
        try {
            ArrayList<SizeF> sizes = new ArrayList<>();
            sizes.add(new SizeF(blockW(it.sx) / U.d, blockH(it.sy) / U.d));
            ((AppWidgetHostView) hv).updateAppWidgetSize(sizeOptions(it.sx, it.sy), sizes);
        } catch (RuntimeException ignored) {
        }
    }

    /** New widgets land at the top of the page you are looking at. */
    private void insert(Item it) {
        int page = Math.min(ws.cur, ws.pages.size() - 1), idx = items.size();
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).page >= page) {
                idx = i;
                break;
            }
        }
        items.add(idx, it);
        relayout();
        sizeWidget(it);
        save();
        ws.snapTo(it.page);
    }

    void resize(Item it, int size) {
        it.sx = SIZES[size][0];
        it.sy = SIZES[size][1];
        relayout();
        sizeWidget(it);
        save();
    }

    void addBuiltin(int kind, int size) {
        Item it = Item.widget(Item.BUILTIN, kind, SIZES[size][0], SIZES[size][1]);
        if (attach(it)) insert(it);
    }

    /** Bind (asking the user if the system requires it), configure if needed, then place. */
    void addWidget(AppWidgetProviderInfo info, int size) {
        int id = widgetHost.allocateAppWidgetId();
        pendingId = id;
        pendingSize = size;
        Bundle opts = sizeOptions(SIZES[size][0], SIZES[size][1]);
        boolean ok;
        try {
            ok = widgets.bindAppWidgetIdIfAllowed(id, info.getProfile(), info.provider, opts);
        } catch (RuntimeException e) {
            ok = false;
        }
        if (ok) {
            configure();
            return;
        }
        try {
            startActivityForResult(new Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
                    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, info.provider)
                    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER_PROFILE, info.getProfile())
                    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_OPTIONS, opts), REQ_BIND);
        } catch (RuntimeException e) {
            cancelPending();
        }
    }

    private void configure() {
        AppWidgetProviderInfo info = widgets.getAppWidgetInfo(pendingId);
        if (info == null) {
            cancelPending();
            return;
        }
        int optional = AppWidgetProviderInfo.WIDGET_FEATURE_CONFIGURATION_OPTIONAL
                | AppWidgetProviderInfo.WIDGET_FEATURE_RECONFIGURABLE;
        if (info.configure != null && (info.widgetFeatures & optional) != optional) {
            try {
                widgetHost.startAppWidgetConfigureActivityForResult(this, pendingId, 0, REQ_CONFIG, null);
                return;
            } catch (RuntimeException ignored) {
                // Not startable (unexported, etc.): place the widget unconfigured.
            }
        }
        finishAdd();
    }

    private void finishAdd() {
        Item it = Item.widget(Item.WIDGET, pendingId, SIZES[pendingSize][0], SIZES[pendingSize][1]);
        pendingId = -1;
        if (attach(it)) insert(it);
        else widgetHost.deleteAppWidgetId(it.id);
    }

    private void cancelPending() {
        if (pendingId >= 0) widgetHost.deleteAppWidgetId(pendingId);
        pendingId = -1;
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (pendingId < 0) return;
        if (req == REQ_BIND) {
            if (res == RESULT_OK) configure();
            else cancelPending();
        } else if (req == REQ_CONFIG) {
            if (res == RESULT_OK) finishAdd();
            else cancelPending();
        }
    }

    // ------------------------------------------------------- drag to reorder

    private int hoverPage = -1, hoverCx, hoverCy;
    private int edgeDir;
    private final Runnable edgeTurn = () -> {
        int dir = edgeDir;
        edgeDir = 0;
        int target = ws.cur + dir;
        if (dragItem != null && target >= 0 && target < ws.pages.size()) ws.snapTo(target);
    };

    void dragStart(Item it, float x, float y) {
        dragItem = it;
        dragX = x;
        dragY = y;
        hoverPage = -1;
        dragLayer.invalidate();
        startTick();
    }

    void dragMove(float x, float y) {
        if (dragItem == null) return;
        dragX = x;
        dragY = y;
        dragLayer.invalidate();
        int dir = x < U.dp(22) ? -1 : x > W - U.dp(22) ? 1 : 0;
        if (dir != edgeDir) {
            ui.removeCallbacks(edgeTurn);
            edgeDir = dir;
            if (dir != 0) ui.postDelayed(edgeTurn, 650);
        }
        if (ws.spring.running || ws.cur >= ws.pages.size()) return;
        // For multi-cell blocks, track the block's top-left cell rather than the finger.
        float fx = x - (dragItem.sx - 1) * cellW / 2, fy = y - (dragItem.sy - 1) * rowH / 2;
        int cx = Math.max(0, Math.min(COLS - 1, (int) ((fx - padX) / cellW)));
        int cy = Math.max(0, Math.min(ROWS - 1, (int) ((fy - gridTop) / rowH)));
        if (cx == hoverCx && cy == hoverCy && ws.cur == hoverPage) return;
        hoverCx = cx;
        hoverCy = cy;
        hoverPage = ws.cur;

        Item target = null, lastOnPage = null;
        for (Item it : items) {
            if (it.page != hoverPage) continue;
            if (it != dragItem) lastOnPage = it;
            if (cx >= it.cx && cx < it.cx + it.sx && cy >= it.cy && cy < it.cy + it.sy) target = it;
        }
        if (target == dragItem) return;
        int from = items.indexOf(dragItem), to;
        if (target != null) {
            to = items.indexOf(target);
            items.remove(from);
        } else if (lastOnPage != null) {
            int li = items.indexOf(lastOnPage);
            items.remove(from);
            to = from < li ? li : li + 1;
        } else {
            return;
        }
        items.add(Math.min(to, items.size()), dragItem);
        relayout();
    }

    void dragEnd() {
        Item it = dragItem;
        if (it == null) return;
        ui.removeCallbacks(edgeTurn);
        edgeDir = 0;
        dragItem = null;
        if (it.type == Item.APP) {
            // Let the icon glide from the finger into its slot.
            it.x = dragX - cellW / 2;
            it.y = dragY - U.icon / 2f;
        }
        dragLayer.invalidate();
        save();
        startTick();
    }

    // ------------------------------------------------------------- overlays

    boolean overlayOpen() {
        return host.getChildCount() > 0;
    }

    boolean canPullSpotlight() {
        return !edit && ws.cur < ws.pages.size();
    }

    void openSpotlight(boolean az) {
        if (!overlayOpen()) new Spotlight(this, az).show();
    }

    /** card = the category's card in the library: left, top, side, radius, padding, gap, small gap. */
    void openFolder(LibraryView.Cat cat, float[] card) {
        if (!overlayOpen()) new FolderOverlay(this, cat, card).show();
    }

    void showWidgetSheet() {
        if (!overlayOpen()) new WidgetSheet(this).show();
    }

    /**
     * Overlays fade the home layer out while the frosted backdrop comes up behind it.
     *
     * While it is partly transparent the home layer is flattened into one GPU texture, so
     * a transition frame is three quads (backdrop, home, overlay) rather than a redraw of
     * every icon and label with modulated alpha; measured on the F22 that is the
     * difference between ~86% and ~97% of frames reaching the screen on time. The layer
     * is never scaled: a new scale each frame would re-rasterise all text.
     */
    void overlayProgress() {
        float p = 0, fadeOut = 0, dim = 0;
        for (int i = 0; i < host.getChildCount(); i++) {
            Overlay o = (Overlay) host.getChildAt(i);
            p = Math.max(p, o.p);
            fadeOut = Math.max(fadeOut, o.p * o.homeFade);
            dim = Math.max(dim, o.p * o.dim);
        }
        ovP = U.clamp(p, 0, 1);
        ovDim = dim;
        float alpha = 1 - U.clamp(fadeOut, 0, 1);
        boolean gone = alpha < 0.03f;
        int layer = alpha < 1f && !gone ? View.LAYER_TYPE_HARDWARE : View.LAYER_TYPE_NONE;
        if (home.getLayerType() != layer) home.setLayerType(layer, null);
        home.setAlpha(alpha);
        home.setVisibility(gone ? View.INVISIBLE : View.VISIBLE);
        updateBackdrop();
        if (edit && !overlayOpen()) startTick();
    }

    void overlayOpening() {
        if (home.getLayerType() != View.LAYER_TYPE_HARDWARE) home.setLayerType(View.LAYER_TYPE_HARDWARE, null);
    }

    private void updateBackdrop() {
        backdrop.set(Math.max(libP, ovP), Math.max(libP * 0.14f, ovDim));
    }

    void closeOverlays(boolean animate) {
        for (int i = host.getChildCount() - 1; i >= 0; i--) {
            Overlay o = (Overlay) host.getChildAt(i);
            if (animate) o.dismiss();
            else o.dismissNow();
        }
    }

    // ------------------------------------------------------------ scrolling

    private final Runnable hideDots = () -> pill.dots(false);
    private final Runnable dropLayers = () -> ws.layers(false);

    void scrolling(boolean on) {
        ui.removeCallbacks(hideDots);
        if (on) {
            pill.dots(true);
            for (PageView p : ws.pages) p.cancelPress();
            ui.removeCallbacks(dropLayers);
            if (!edit) ws.layers(true);
        }
    }

    void onScroll(float page) {
        libP = U.clamp(page - (ws.pages.size() - 1), 0, 1);
        dockView.setTranslationX(-libP * W);
        pill.setTranslationX(-libP * W);
        pill.set(page, ws.count());
        updateBackdrop();
    }

    void onPage(int cur) {
        ui.removeCallbacks(hideDots);
        ui.postDelayed(hideDots, 700);
        ui.removeCallbacks(dropLayers);
        ui.postDelayed(dropLayers, 350);
        // Warm the neighbours so a swipe never reveals placeholder icons.
        for (Item it : items) {
            if (it.app != null && Math.abs(it.page - cur) <= 1) icons.get(it.app);
        }
    }

    // ------------------------------------------------------------ wallpaper

    private final BroadcastReceiver wallpaperChanged = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            loadWallpaper();
        }
    };

    /**
     * Builds the frosted-glass source: the wallpaper at quarter resolution, blurred and
     * saturated by the Rust core. Needs storage permission on Android 13; without it the
     * glass falls back to plain translucent tints.
     */
    private void loadWallpaper() {
        bg.post(() -> {
            Bitmap out = null;
            boolean darkText = false;
            WallpaperManager wm = WallpaperManager.getInstance(this);
            try {
                WallpaperColors wc = wm.getWallpaperColors(WallpaperManager.FLAG_SYSTEM);
                darkText = wc != null && (wc.getColorHints() & WallpaperColors.HINT_SUPPORTS_DARK_TEXT) != 0;
            } catch (Throwable ignored) {
            }
            try {
                Drawable d = wm.getDrawable();
                if (d != null) {
                    int w = Math.max(1, U.sw / 4), h = Math.max(1, U.sh / 4);
                    int dw = d.getIntrinsicWidth(), dh = d.getIntrinsicHeight();
                    if (dw <= 0 || dh <= 0) {
                        dw = w;
                        dh = h;
                    }
                    // Centre-crop like the system wallpaper, via a 2x intermediate.
                    Bitmap mid = Bitmap.createBitmap(w * 2, h * 2, Bitmap.Config.ARGB_8888);
                    float s = Math.max(w * 2f / dw, h * 2f / dh), ow = dw * s, oh = dh * s;
                    d.setBounds(Math.round((w * 2 - ow) / 2), Math.round((h * 2 - oh) / 2),
                            Math.round((w * 2 + ow) / 2), Math.round((h * 2 + oh) / 2));
                    d.setFilterBitmap(true);
                    d.draw(new Canvas(mid));
                    out = Bitmap.createScaledBitmap(mid, w, h, true);
                    if (out != mid) mid.recycle();
                    int[] px = new int[w * h];
                    out.getPixels(px, 0, w, 0, 0, w, h);
                    Core.nativeBlur(px, w, h, 10, 1.45f);
                    out.setPixels(px, 0, w, 0, 0, w, h);
                }
                wm.forgetLoadedWallpaper();
            } catch (Throwable t) {
                out = null;
            }
            final Bitmap b = out;
            final boolean dark = darkText;
            ui.post(() -> {
                U.setBlur(b);
                WindowInsetsController ic = getWindow().getInsetsController();
                if (ic != null) {
                    ic.setSystemBarsAppearance(dark ? WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS : 0,
                            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
                }
                invalidateTree(root);
            });
        });
    }

    // ------------------------------------------------------------ lifecycle

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        shown = true;
        ShellService.quiet(edit);
        try {
            widgetHost.startListening();
        } catch (RuntimeException ignored) {
        }
        for (Item it : items) if (it.type == Item.BUILTIN && it.view != null) invalidateTree(((ViewGroup) it.view).getChildAt(0));
        revealIfDue();
    }

    @Override
    protected void onStop() {
        super.onStop();
        reveal.end();
        started = false;
        shown = false;
        ShellService.quiet(false); // still editing, when a widget is being set up
        landing.end();
        flight.end();
        ShellService.gpuIdle();
        // Not in onPause: a new intent reaches a resumed activity as pause, intent, resume.
        edgeTaken = false;
        recedeReset();
        try {
            widgetHost.stopListening();
        } catch (RuntimeException ignored) {
        }
        if (pendingId < 0) {
            closeOverlays(false);
            setEdit(false);
        }
    }

    // --------------------------------------------------------- app switcher

    /** How far the wallpaper is darkened behind One UI's Recents; the hand-off lands on it. */
    private static final float SWITCH_SCRIM = 0.74f;
    private long edgeAt;
    private float edgeX, edgeY, edgeDx, edgeDy;
    private boolean edgeTaken, switcherHint, swSent;

    /**
     * The Home Screen falling back as the App Switcher comes forward: 0 at rest, 1 gone.
     * Recents itself arrives as a hard cut, so the home layer shrinks away and the wallpaper
     * darkens to exactly what Recents shows behind its cards, and the request to the system
     * goes out part-way through so its start-up time is spent inside this motion.
     */
    private final U.Spring sw = new U.Spring() {
        @Override
        void on(float v, boolean done) {
            float p = U.clamp(v, 0, 1);
            if (target == 1f && !swSent && v >= 0.42f) {
                swSent = true;
                if (ShellService.recents()) ui.postDelayed(swBack, 900);
                else to(0);
            }
            receded(p);
            if (done && target == 0f) home.setLayerType(View.LAYER_TYPE_NONE, null);
        }
    };

    /** Nothing took over (Recents refused, or the swipe was abandoned): come back. */
    private final Runnable swBack = () -> {
        swSent = false;
        if (sw.s[0] > 0f || sw.target != 0f) {
            sw.k = 420;
            sw.to(0);
        }
    };

    private void receded(float p) {
        float sc = 1 - 0.085f * p;
        home.setScaleX(sc);
        home.setScaleY(sc);
        home.setAlpha(1 - p * p);
        backdrop.scrim(p * SWITCH_SCRIM);
    }

    /** The home layer behind an app that is flying into it: 1 out of sight, 0 at rest. */
    void behind(float p) {
        home.setLayerType(p > 0 ? View.LAYER_TYPE_HARDWARE : View.LAYER_TYPE_NONE, null);
        receded(Math.min(p, 0.97f)); // never quite: the first frame is to make its texture
    }

    private void recede(float to, float k) {
        flight.end();
        // One texture for the whole home layer: each frame is a scaled, faded quad.
        if (home.getLayerType() != View.LAYER_TYPE_HARDWARE) home.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        ui.removeCallbacks(swBack);
        sw.k = k;
        sw.to(to);
    }

    /** Puts the home layer back at rest without animating (it is not on screen). */
    private void recedeReset() {
        ui.removeCallbacks(swBack);
        swSent = false;
        if (sw.s[0] == 0f && sw.target == 0f) return;
        sw.snap(0);
        receded(0);
        home.setLayerType(View.LAYER_TYPE_NONE, null);
    }

    private boolean switcherBusy() {
        return overlayOpen() || edit || ws.cur >= ws.pages.size();
    }

    /**
     * Notes a touch that lands in the system's bottom gesture strip and is then taken away
     * from this window (ACTION_CANCEL): that is the system starting its swipe-up gesture.
     * Over a third-party Home, One UI ends that gesture by injecting a HOME key press when
     * the finger lifts, which reaches {@link #onNewIntent}; only a 0.7 s hold opens Recents.
     * The finger can no longer be followed from here, so the home layer leans back a little
     * at once and finishes the move when the HOME press arrives.
     */
    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                edgeTaken = false;
                edgeX = edgeDx = e.getRawX();
                edgeY = edgeDy = e.getRawY();
                edgeAt = edgeY >= H - U.dp(44) ? e.getEventTime() : 0;
                break;
            case MotionEvent.ACTION_MOVE:
                edgeDx = e.getRawX();
                edgeDy = e.getRawY();
                break;
            case MotionEvent.ACTION_CANCEL:
                // Taken while heading up, not sideways (that is the edge Back gesture).
                edgeTaken = edgeAt != 0 && edgeY - edgeDy >= Math.abs(edgeDx - edgeX);
                if (edgeTaken && !switcherBusy() && ShellService.recentsReady() && sw.target == 0f) {
                    recede(0.3f, 240);
                    ui.postDelayed(swBack, 1100);
                }
                break;
            case MotionEvent.ACTION_UP:
                edgeAt = 0;
                break;
        }
        return super.dispatchTouchEvent(e);
    }

    /** Shows the system App Switcher. False if the switcher service is not switched on. */
    boolean appSwitcher() {
        if (!ShellService.recentsReady()) {
            if (!switcherHint) {
                switcherHint = true;
                Toast.makeText(this, "To open the App Switcher from here, turn on \"iOS Shell\" in "
                        + "Settings \u203A Accessibility \u203A Installed apps", Toast.LENGTH_LONG).show();
            }
            return false;
        }
        if (sw.target != 1f) {
            swSent = false;
            recede(1f, 620);
        }
        return true;
    }

    /**
     * Which modes there are follows the "Motion smoothness" setting, and the Home Screen outlives a change of
     * it: asking once left the whole phone at 60 Hz after the setting was back at 90.
     */
    private void keepFastest() {
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        int m = U.fastest(getDisplay());
        if (m == 0 || m == lp.preferredDisplayModeId) return;
        lp.preferredDisplayModeId = m;
        getWindow().setAttributes(lp);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        keepFastest();
        if (veiled) {
            if (LockController.homeVeiled()) {
                // Normally the Lock Screen is on its way back already; this is for when nothing brought it.
                ui.removeCallbacks(toLock);
                ui.postDelayed(toLock, LockController.isCameraFromLock() ? 400 : 700);
                return;
            }
            unveil();
        }
        checkDate(false);
        clockTick.run();
        // Back before the launcher was ever stopped (Recents dismissed at once).
        if (swSent) swBack.run();
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        ui.removeCallbacks(clockTick);
        ui.removeCallbacks(toLock);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (veiled) return;
        boolean closed = landing.asked(intent) || flight.begin();
        // HOME straight after the system took a bottom-edge swipe from us: the user swiped
        // up on the Home Screen. On a home page that opens the App Switcher, as on iOS.
        boolean swipe = edgeTaken && SystemClock.uptimeMillis() - edgeAt < 1500;
        edgeTaken = false;
        if (swipe && !switcherBusy() && appSwitcher()) return;
        // Otherwise unwind, like iOS: close what is open, then return to the first page.
        if (overlayOpen()) closeOverlays(true);
        else if (edit) setEdit(false);
        else if (started && !closed) ws.snapTo(0); // an app closes onto the page it was opened from
    }

    @Override
    public void onBackPressed() {
        if (overlayOpen()) ((Overlay) host.getChildAt(host.getChildCount() - 1)).back();
        else if (edit) setEdit(false);
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_BACKGROUND) icons.trim(level >= TRIM_MEMORY_COMPLETE);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacks(toLock);
        if (current.get() == this) current = new WeakReference<>(null);
        la.unregisterCallback(packages);
        unregisterReceiver(wallpaperChanged);
        unregisterReceiver(dateChanged);
        ui.removeCallbacks(clockTick);
        ui.removeCallbacks(preload);
        ui.removeCallbacks(prewarm);
        bg.getLooper().quitSafely();
    }
}
