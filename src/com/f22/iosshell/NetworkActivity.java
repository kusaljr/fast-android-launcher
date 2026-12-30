package com.f22.iosshell;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.RectF;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.wifi.ScanResult;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.provider.Settings;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowInsets;
import android.view.WindowInsetsAnimation;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ScrollView;

import java.util.ArrayList;
import java.util.List;

/**
 * Wi-Fi networks and mobile data on Liquid Glass, in place of the system's panel. Opened from Control
 * Center it takes over its frosted backdrop, so the glass seems to stay. Order, merging, signal and
 * security of the networks, the springs and the shapes are Rust (net.rs, sys.rs, shade.rs); the lists
 * are asked for on a thread of their own.
 */
@SuppressWarnings("deprecation") // the Wi-Fi calls an app that targets API 28 may still make
public final class NetworkActivity extends Activity {
    private static final int MAX = 48;
    private static final long SCAN_MS = 30_000, JOIN_MS = 20_000;
    private static final float ROW = 58, TILE = 70;

    private static final class Net {
        String ssid;
        int waves, sec, id = -1;
        boolean on;
    }

    private static Bitmap frost;

    /** What the glass before this one stood on; copied, as it is recycled with it. */
    static void behind(Bitmap b) {
        frost = b == null || b.isRecycled() ? null : b.copy(Bitmap.Config.ARGB_8888, false);
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private HandlerThread thread;
    private Handler io;
    private WifiManager wm;
    private Glass g;
    private float d;
    private View back;
    private Column column;
    private Tiles tiles;
    private Rows rows;
    private Ask ask;
    private boolean closing, wifiOn, dataOn, air, offline;
    private String dataSub = "", hint = "";
    /** Being joined, and the network that was added for it (-1: it was a saved one). */
    private String joining, failed;
    private int added = -1;
    private final ArrayList<Net> nets = new ArrayList<>();
    private final float[] pWifi = Anim.make(0), pData = Anim.make(0);

    // ───────────────────────── lifecycle ─────────────────────────

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        U.ensure(this);
        d = U.d;
        g = new Glass(d);
        wm = getApplicationContext().getSystemService(WifiManager.class);
        thread = new HandlerThread("network");
        thread.start();
        io = new Handler(thread.getLooper());
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setNavigationBarContrastEnforced(false);
        getWindow().setStatusBarContrastEnforced(false);

        FrameLayout root = new FrameLayout(this);
        back = new Back(this);
        column = new Column(this);
        ask = new Ask(this);
        root.addView(back, new FrameLayout.LayoutParams(-1, -1));
        root.addView(column, new FrameLayout.LayoutParams(-1, -1));
        root.addView(ask, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        root.setOnApplyWindowInsetsListener((v, in) -> {
            android.graphics.Insets i = in.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars());
            column.setPadding(0, i.top, 0, i.bottom);
            if (!ask.riding) ask.above(in.getInsets(WindowInsets.Type.ime()).bottom);
            return WindowInsets.CONSUMED;
        });
        // The card rides up and down with the keyboard, frame by frame.
        root.setWindowInsetsAnimationCallback(new WindowInsetsAnimation.Callback(WindowInsetsAnimation.Callback.DISPATCH_MODE_STOP) {
            @Override
            public void onPrepare(WindowInsetsAnimation a) {
                ask.riding = true;
            }

            @Override
            public WindowInsets onProgress(WindowInsets in, List<WindowInsetsAnimation> l) {
                ask.above(in.getInsets(WindowInsets.Type.ime()).bottom);
                return in;
            }

            @Override
            public void onEnd(WindowInsetsAnimation a) {
                ask.riding = false;
            }
        });

        back.setAlpha(frost != null ? 1 : 0);
        column.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        page.k = 260;
        page.z = 0.86f;
        show(0);
        page.to(1);
        state(true);
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, 1);
        }
    }

    /** The glass comes in from a little closer and goes back there; only properties of its layer change. */
    private final U.Spring page = new U.Spring() {
        @Override
        void on(float v, boolean done) {
            show(v);
            if (!done) return;
            if (target == 0) {
                finish();
                overridePendingTransition(0, 0);
            } else {
                column.setLayerType(View.LAYER_TYPE_NONE, null);
            }
        }
    };

    private void show(float v) {
        float a = U.clamp(v, 0, 1);
        column.setAlpha(a);
        column.setScaleX(0.93f + 0.07f * v);
        column.setScaleY(0.93f + 0.07f * v);
        column.setTranslationY((1 - v) * 18 * d);
        if (closing || frost == null) back.setAlpha(a);
    }

    private void close() {
        if (closing) return;
        closing = true;
        ask.hide();
        column.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        page.z = 1;
        page.k = 420;
        page.to(0);
    }

    @Override
    protected void onStart() {
        super.onStart();
        ShellService.appBar(0);
        IntentFilter f = new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
        f.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
        f.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        f.addAction(WifiManager.SUPPLICANT_STATE_CHANGED_ACTION);
        f.addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED);
        registerReceiver(rx, f);
        getContentResolver().registerContentObserver(Settings.Global.getUriFor("mobile_data"), false, dataSeen);
        scan.run();
        load();
    }

    @Override
    protected void onStop() {
        super.onStop();
        ui.removeCallbacks(scan);
        try {
            unregisterReceiver(rx);
        } catch (IllegalArgumentException ignored) {
        }
        getContentResolver().unregisterContentObserver(dataSeen);
        ShellService.appBar(-1);
        if (!isFinishing() && !isChangingConfigurations()) finish(); // like Control Center, it does not wait behind
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacksAndMessages(null);
        page.stop();
        ask.pop.stop();
        thread.quitSafely();
        frost = null;
        ShellService.gpuIdle();
    }

    @Override
    public void onBackPressed() {
        if (ask.net != null) ask.hide(); else close();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        load();
    }

    // ───────────────────────── state ─────────────────────────

    private final ContentObserver dataSeen = new ContentObserver(ui) {
        @Override
        public void onChange(boolean self) {
            state(false);
        }
    };

    private final BroadcastReceiver rx = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (WifiManager.SUPPLICANT_STATE_CHANGED_ACTION.equals(a)) {
                boolean bad = i.getIntExtra(WifiManager.EXTRA_SUPPLICANT_ERROR, -1) == WifiManager.ERROR_AUTHENTICATING;
                if (bad && joining != null && !isInitialStickyBroadcast()) refused(true);
                return;
            }
            state(false);
            load();
        }
    };

    private final Runnable scan = new Runnable() {
        @Override
        public void run() {
            io.post(() -> {
                try {
                    wm.startScan();
                } catch (Throwable ignored) {
                }
            });
            ui.removeCallbacks(this);
            ui.postDelayed(this, SCAN_MS);
        }
    };

    private void state(boolean first) {
        air = Settings.Global.getInt(getContentResolver(), Settings.Global.AIRPLANE_MODE_ON, 0) != 0;
        wifiOn = wm.isWifiEnabled();
        dataOn = !air && Settings.Global.getInt(getContentResolver(), "mobile_data", 0) != 0;
        String name = "";
        try {
            TelephonyManager t = getSystemService(TelephonyManager.class);
            int sub = SubscriptionManager.getDefaultDataSubscriptionId();
            if (sub >= 0) t = t.createForSubscriptionId(sub);
            name = t.getNetworkOperatorName();
        } catch (Throwable ignored) {
        }
        String kind = ShellService.kindNow();
        dataSub = air ? "Airplane Mode is on" : !dataOn ? "Off"
                : kind.isEmpty() ? name : name.isEmpty() ? kind : kind + "  ·  " + name;
        if (first) {
            Anim.snap(pWifi, wifiOn ? 1 : 0);
            Anim.snap(pData, dataOn ? 1 : 0);
        } else {
            Anim.to(tiles, pWifi, wifiOn ? 1 : 0);
            Anim.to(tiles, pData, dataOn ? 1 : 0);
        }
        tiles.invalidate();
    }

    /** Reads what is in range, saved and connected away from the frames, and lists it. */
    private void load() {
        io.removeCallbacks(reader);
        io.postDelayed(reader, 60);
    }

    private final Runnable reader = () -> {
        ArrayList<Net> all = new ArrayList<>(), out = new ArrayList<>();
        boolean on = false, bad = false;
        String say = "";
        try {
            on = wm.isWifiEnabled();
            if (!on) {
                say = "Turn on Wi-Fi to see networks";
            } else if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                say = "Allow Location to see networks";
            } else if (!getSystemService(LocationManager.class).isLocationEnabled()) {
                say = "Turn on Location to see networks";
            } else {
                int[] name = new int[MAX], dbm = new int[MAX], flags = new int[MAX], order = new int[MAX];
                WifiInfo now = wm.getConnectionInfo();
                String cur = now != null && now.getSupplicantState() == SupplicantState.COMPLETED ? plain(now.getSSID()) : "";
                List<WifiConfiguration> saved = wm.getConfiguredNetworks();
                List<ScanResult> seen = wm.getScanResults();
                boolean found = cur.isEmpty();
                for (ScanResult r : seen) {
                    if (all.size() == MAX - 1) break;
                    if (r.SSID == null || r.SSID.isEmpty()) continue;
                    put(all, r.SSID, r.level, r.capabilities, name, dbm);
                    found |= r.SSID.equals(cur);
                }
                if (!found) put(all, cur, now.getRssi(), "", name, dbm);
                for (int i = 0; i < all.size(); i++) {
                    Net n = all.get(i);
                    if (n.ssid.equals(cur)) flags[i] |= 1;
                    if (saved != null) for (WifiConfiguration c : saved) {
                        if (!n.ssid.equals(plain(c.SSID))) continue;
                        n.id = c.networkId;
                        flags[i] |= 2;
                        break;
                    }
                }
                int k = Core.nativeNetRank(all.size(), name, dbm, flags, order);
                for (int i = 0; i < k; i++) {
                    Net n = all.get(order[i]);
                    n.on = (flags[order[i]] & 1) != 0;
                    out.add(n);
                }
                ConnectivityManager cm = getSystemService(ConnectivityManager.class);
                for (android.net.Network w : cm.getAllNetworks()) {
                    NetworkCapabilities nc = cm.getNetworkCapabilities(w);
                    if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        bad = !nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                    }
                }
                if (k == 0) say = "Searching…";
            }
        } catch (Throwable t) {
            say = "Networks could not be read";
        }
        final String s = say;
        final boolean none = bad;
        ui.post(() -> {
            hint = s;
            offline = none;
            nets.clear();
            nets.addAll(out);
            if (joining != null && !nets.isEmpty() && nets.get(0).on && nets.get(0).ssid.equals(joining)) joined();
            if (rows.getHeight() != rows.tall()) rows.requestLayout();
            rows.invalidate();
            tiles.invalidate();
        });
    };

    private static void put(ArrayList<Net> all, String ssid, int level, String caps, int[] name, int[] dbm) {
        Net n = new Net();
        n.ssid = ssid;
        n.waves = Core.nativeNetWaves(level);
        n.sec = Core.nativeNetSecurity(caps);
        name[all.size()] = ssid.hashCode();
        dbm[all.size()] = level;
        all.add(n);
    }

    private static String plain(String s) {
        if (s == null || s.equals(WifiManager.UNKNOWN_SSID)) return "";
        return s.length() > 1 && s.charAt(0) == '"' && s.endsWith("\"") ? s.substring(1, s.length() - 1) : s;
    }

    // ───────────────────────── joining ─────────────────────────

    private void pick(Net n) {
        rows.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
        if (n.on || n.sec == Core.NET_OTHER && n.id < 0) {
            leave(new Intent(Settings.ACTION_WIFI_SETTINGS)); // its details; or a sign-in only the system has
        } else if (n.id >= 0 || n.sec == Core.NET_OPEN) {
            join(n, null);
        } else {
            ask.show(n, false);
        }
    }

    private void join(Net n, String pass) {
        joining = n.ssid;
        failed = null;
        added = -1;
        rows.invalidate();
        ui.removeCallbacks(late);
        ui.postDelayed(late, JOIN_MS);
        final int known = pass == null ? n.id : -1, sec = n.sec;
        final String ssid = n.ssid;
        io.post(() -> {
            int id = known;
            boolean ok = false;
            try {
                if (id < 0) {
                    WifiConfiguration c = new WifiConfiguration();
                    c.SSID = "\"" + ssid + "\"";
                    c.setSecurityParams(sec == Core.NET_WEP ? WifiConfiguration.SECURITY_TYPE_WEP
                            : sec == Core.NET_PSK ? WifiConfiguration.SECURITY_TYPE_PSK
                            : sec == Core.NET_SAE ? WifiConfiguration.SECURITY_TYPE_SAE : WifiConfiguration.SECURITY_TYPE_OPEN);
                    if (sec == Core.NET_WEP) {
                        c.wepKeys[0] = "\"" + pass + "\"";
                    } else if (pass != null) {
                        c.preSharedKey = "\"" + pass + "\"";
                    }
                    id = wm.addNetwork(c);
                }
                ok = id >= 0 && wm.enableNetwork(id, true);
            } catch (Throwable ignored) {
            }
            final int made = known < 0 ? id : -1;
            final boolean fine = ok;
            ui.post(() -> {
                added = made;
                if (!fine) refused(false);
            });
        });
    }

    private final Runnable late = () -> refused(false);

    private void joined() {
        ui.removeCallbacks(late);
        joining = null;
        added = -1;
        rows.performHapticFeedback(HapticFeedbackConstants.CONFIRM);
    }

    private void refused(boolean password) {
        String s = joining;
        if (s == null) return;
        ui.removeCallbacks(late);
        joining = null;
        failed = s;
        final int id = added;
        added = -1;
        if (id >= 0) io.post(() -> { // ours, and of no use
            try {
                wm.removeNetwork(id);
            } catch (Throwable ignored) {
            }
        });
        rows.invalidate();
        if (closing) return;
        rows.performHapticFeedback(HapticFeedbackConstants.REJECT);
        if (password && id >= 0) for (Net n : nets) {
            if (!n.ssid.equals(s)) continue;
            n.id = -1;
            ask.show(n, true);
            break;
        }
        load();
    }

    private void leave(Intent i) {
        try {
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            finish();
        } catch (Throwable ignored) {
        }
    }

    // ───────────────────────── drawing ─────────────────────────

    /** One pane of glass over the frosted backdrop: a dark core, the body's light and the rim. */
    private void pane(Canvas c, float w, float h, float r) {
        Glass.Shape s = g.shape(w, h, r);
        c.save();
        c.translate(w / 2, h / 2);
        g.tint(c, s, 0x5E14161C, 1);
        g.body(c, s, 0.8f);
        g.rim(c, s, 1);
        c.restore();
    }

    private String fit(String s, float size, android.graphics.Typeface f, float w) {
        g.pText.setTypeface(f);
        g.pText.setTextSize(size);
        return TextUtils.ellipsize(s, g.pText, w, TextUtils.TruncateAt.END).toString();
    }

    private final Paint wave = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arc = new RectF();

    private void waves(Canvas c, float cx, float base, int lit) {
        wave.setColor(0xFFFFFFFF);
        wave.setStrokeWidth(2.3f * d);
        wave.setStrokeCap(Paint.Cap.ROUND);
        wave.setStyle(Paint.Style.STROKE);
        for (int i = 1; i <= 2; i++) {
            float r = (0.6f + 4.3f * i) * d;
            wave.setAlpha(i < lit ? 235 : 70);
            arc.set(cx - r, base - r, cx + r, base + r);
            c.drawArc(arc, 228, 84, false, wave);
        }
        wave.setStyle(Paint.Style.FILL);
        wave.setAlpha(235);
        c.drawCircle(cx, base - 0.4f * d, 1.8f * d, wave);
    }

    private void lock(Canvas c, float cx, float cy) {
        wave.setColor(0xFFFFFFFF);
        wave.setAlpha(150);
        wave.setStyle(Paint.Style.FILL);
        c.drawRoundRect(cx - 4.2f * d, cy - 0.8f * d, cx + 4.2f * d, cy + 5.6f * d, 1.6f * d, 1.6f * d, wave);
        wave.setStyle(Paint.Style.STROKE);
        wave.setStrokeWidth(1.5f * d);
        arc.set(cx - 2.6f * d, cy - 5.4f * d, cx + 2.6f * d, cy + 1.2f * d);
        c.drawArc(arc, 180, 180, false, wave);
    }

    private final class Back extends View {
        private final Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final RectF r = new RectF();

        Back(Context c) {
            super(c);
        }

        @Override
        public boolean hasOverlappingRendering() {
            return false;
        }

        @Override
        protected void onDraw(Canvas c) {
            Bitmap b = frost;
            if (b != null) {
                r.set(0, 0, getWidth(), getHeight());
                c.drawBitmap(b, null, r, p); // darkened already, as behind Control Center
            } else {
                c.drawColor(0xC8101218);
            }
        }
    }

    /** Switches, networks and buttons, one above the other; a tap beside them closes. */
    private final class Column extends ViewGroup {
        private final Panel panel;
        private final Buttons buttons;

        Column(Context c) {
            super(c);
            tiles = new Tiles(c);
            panel = new Panel(c);
            buttons = new Buttons(c);
            addView(tiles);
            addView(panel);
            addView(buttons);
            setOnClickListener(v -> close());
            setSoundEffectsEnabled(false);
        }

        @Override
        protected void onMeasure(int ws, int hs) {
            int w = MeasureSpec.getSize(ws), h = MeasureSpec.getSize(hs), in = MeasureSpec.makeMeasureSpec(w - 2 * U.dp(16), MeasureSpec.EXACTLY);
            int t = U.dp(2 * TILE), b = U.dp(52), gap = U.dp(12);
            tiles.measure(in, MeasureSpec.makeMeasureSpec(t, MeasureSpec.EXACTLY));
            buttons.measure(in, MeasureSpec.makeMeasureSpec(b, MeasureSpec.EXACTLY));
            int left = h - getPaddingTop() - getPaddingBottom() - U.dp(20) - t - b - 2 * gap - U.dp(16);
            panel.measure(in, MeasureSpec.makeMeasureSpec(Math.max(0, left), MeasureSpec.AT_MOST));
            setMeasuredDimension(w, h);
        }

        @Override
        protected void onLayout(boolean ch, int l, int t, int r, int b) {
            int x = U.dp(16), y = getPaddingTop() + U.dp(20), gap = U.dp(12);
            for (int i = 0; i < getChildCount(); i++) {
                View v = getChildAt(i);
                v.layout(x, y, x + v.getMeasuredWidth(), y + v.getMeasuredHeight());
                y += v.getMeasuredHeight() + gap;
            }
        }
    }

    private final class Tiles extends View {
        private int press = -1;

        Tiles(Context c) {
            super(c);
        }

        @Override
        protected void onDraw(Canvas c) {
            pane(c, getWidth(), getHeight(), 30 * d);
            String net = !wifiOn ? "Off" : joining != null ? "Joining " + joining + "…"
                    : !nets.isEmpty() && nets.get(0).on ? nets.get(0).ssid + (offline ? "  ·  No internet" : "") : "Not Connected";
            row(c, 0, Glass.I_WIFI, Glass.BLUE, "Wi-Fi", net, pWifi[0]);
            row(c, 1, Glass.I_CELL, Glass.GREEN, "Mobile Data", dataSub, pData[0]);
            g.pFill.setColor(0x24FFFFFF);
            c.drawRect(72 * d, TILE * d - 0.5f * d, getWidth() - 18 * d, TILE * d, g.pFill);
        }

        private void row(Canvas c, int i, int icon, int tint, String name, String sub, float p) {
            float cy = (i + 0.5f) * TILE * d, w = getWidth(), text = w - (72 + 82) * d;
            p = U.clamp(p, 0, 1);
            g.pFill.setColor(Glass.mix(0x38FFFFFF, tint, p));
            c.drawCircle(39 * d, cy, 20 * d, g.pFill);
            g.icon(c, icon, 39 * d, cy, 22 * d, Glass.WHITE, 1);
            g.text(c, name, 72 * d, cy - 3 * d, 17 * d, Glass.MED, Glass.WHITE, 1, Paint.Align.LEFT);
            g.text(c, fit(sub, 13.5f * d, Glass.REG, text), 72 * d, cy + 16 * d, 13.5f * d, Glass.REG, Glass.WHITE, 0.62f, Paint.Align.LEFT);
            float r = w - 18 * d, l = r - 52 * d, h = 31 * d;
            g.pFill.setColor(Glass.mix(0x40FFFFFF, Glass.GREEN, p));
            c.drawRoundRect(l, cy - h / 2, r, cy + h / 2, h / 2, h / 2, g.pFill);
            g.pFill.setColor(0xFFFFFFFF);
            float grow = press == i ? 1.5f * d : 0;
            c.drawRoundRect(l + 2 * d + (r - l - h) * p - grow * p, cy - h / 2 + 2 * d, l + h - 2 * d + (r - l - h) * p + grow * (1 - p),
                    cy + h / 2 - 2 * d, h / 2, h / 2, g.pFill);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            int i = e.getY() < TILE * d ? 0 : 1;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    press = i;
                    invalidate();
                    break;
                case MotionEvent.ACTION_UP:
                    if (press == i) flip(i);
                case MotionEvent.ACTION_CANCEL:
                    press = -1;
                    invalidate();
                    break;
            }
            return true;
        }

        private void flip(int i) {
            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            if (i == 0) {
                boolean to = !wifiOn, ok = false;
                try {
                    ok = wm.setWifiEnabled(to);
                } catch (Throwable ignored) {
                }
                if (!ok) return;
                wifiOn = to;
                Anim.to(this, pWifi, to ? 1 : 0);
            } else if (air) {
                performHapticFeedback(HapticFeedbackConstants.REJECT);
            } else if (HelperLink.data(!dataOn)) {
                dataOn = !dataOn;
                dataSub = dataOn ? "Turning on…" : "Off";
                Anim.to(this, pData, dataOn ? 1 : 0);
                ui.postDelayed(() -> state(false), 1500); // what came of it
            } else {
                performHapticFeedback(HapticFeedbackConstants.REJECT);
                dataSub = "Run after-restart.sh on your Mac first";
            }
            invalidate();
        }
    }

    /**
     * The list on its pane, as tall as it needs to be. The glass is a view of its own that is drawn once,
     * and the rows are a layer: a scroll only moves one texture over another.
     */
    private final class Panel extends FrameLayout {
        private final ScrollView scroll;

        Panel(Context c) {
            super(c);
            addView(new View(c) {
                @Override
                protected void onDraw(Canvas k) {
                    pane(k, getWidth(), getHeight(), 30 * d);
                }
            }, new LayoutParams(-1, -1));
            scroll = new ScrollView(c);
            scroll.setVerticalScrollBarEnabled(false);
            scroll.setOverScrollMode(OVER_SCROLL_NEVER); // the system's stretch is a shader pass a frame
            scroll.setClipToOutline(true);
            scroll.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View v, Outline o) {
                    o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), 18 * d); // inside the squircle's own corners
                }
            });
            rows = new Rows(c);
            rows.setLayerType(LAYER_TYPE_HARDWARE, null);
            scroll.addView(rows, new LayoutParams(-1, -2));
            addView(scroll, new LayoutParams(-1, -1));
        }

        @Override
        protected void onMeasure(int w, int h) {
            super.onMeasure(w, MeasureSpec.makeMeasureSpec(Math.min(rows.tall(), MeasureSpec.getSize(h)), MeasureSpec.EXACTLY));
        }
    }

    private final class Rows extends View {
        private int press = -1, lit = -1;
        /** Not at once: most touches are the start of a scroll, which need not redraw the list. */
        private final Runnable light = () -> {
            lit = press;
            invalidate();
        };

        Rows(Context c) {
            super(c);
        }

        int tall() {
            return U.dp(ROW * Math.max(1, nets.size()) + 12);
        }

        @Override
        protected void onMeasure(int w, int h) {
            setMeasuredDimension(MeasureSpec.getSize(w), tall());
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), top = 6 * d, h = ROW * d;
            if (nets.isEmpty()) {
                g.text(c, hint, w / 2, top + h / 2 + 5 * d, 15 * d, Glass.REG, Glass.WHITE, 0.62f, Paint.Align.CENTER);
                return;
            }
            for (int i = 0; i < nets.size(); i++) {
                Net n = nets.get(i);
                float t = top + i * h, cy = t + h / 2;
                if (lit == i) {
                    g.pFill.setColor(0x22FFFFFF);
                    c.drawRoundRect(8 * d, t + 2 * d, w - 8 * d, t + h - 2 * d, 20 * d, 20 * d, g.pFill);
                }
                String sub = n.ssid.equals(joining) ? "Joining…" : n.ssid.equals(failed) ? "Couldn’t join"
                        : n.on ? offline ? "No internet" : "Connected" : n.id >= 0 ? "Saved" : null;
                int tone = n.ssid.equals(failed) || n.on && offline ? Glass.ORANGE : Glass.WHITE;
                if (n.on) g.mark(c, 0, 24 * d, cy, 14 * d, Glass.BLUE, 1);
                g.text(c, fit(n.ssid, 16.5f * d, Glass.MED, w - 128 * d), 44 * d, cy + (sub == null ? 6 : -1) * d, 16.5f * d,
                        Glass.MED, Glass.WHITE, 1, Paint.Align.LEFT);
                if (sub != null) g.text(c, sub, 44 * d, cy + 16.5f * d, 13 * d, Glass.REG, tone, tone == Glass.WHITE ? 0.6f : 1, Paint.Align.LEFT);
                if (n.sec != Core.NET_OPEN) lock(c, w - 56 * d, cy);
                waves(c, w - 30 * d, cy + 5 * d, n.waves);
                if (i > 0) {
                    g.pFill.setColor(0x1CFFFFFF);
                    c.drawRect(44 * d, t - 0.5f * d, w - 18 * d, t, g.pFill);
                }
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            int i = (int) Math.floor((e.getY() - 6 * d) / (ROW * d));
            if (i < 0 || i >= nets.size()) i = -1;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    press = i;
                    postDelayed(light, 80);
                    break;
                case MotionEvent.ACTION_UP:
                    if (nets.isEmpty()) {
                        if (hint.contains("Location")) leave(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
                    } else if (i >= 0 && press == i) {
                        pick(nets.get(i));
                    }
                case MotionEvent.ACTION_CANCEL:
                    press = -1;
                    removeCallbacks(light);
                    if (lit >= 0) light.run();
                    break;
            }
            return true;
        }
    }

    private final class Buttons extends View {
        private int press = -1;

        Buttons(Context c) {
            super(c);
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = (getWidth() - 12 * d) / 2, h = getHeight();
            for (int i = 0; i < 2; i++) {
                c.save();
                c.translate(i * (w + 12 * d), 0);
                pane(c, w, h, h / 2);
                if (press == i) {
                    g.pFill.setColor(0x26FFFFFF);
                    c.drawRoundRect(0, 0, w, h, h / 2, h / 2, g.pFill);
                }
                g.text(c, i == 0 ? "Wi-Fi Settings" : "Done", w / 2, h / 2 + 5.8f * d, 16 * d, Glass.MED, Glass.WHITE, 1, Paint.Align.CENTER);
                c.restore();
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            int i = e.getX() < getWidth() / 2f ? 0 : 1;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    press = i;
                    invalidate();
                    break;
                case MotionEvent.ACTION_UP:
                    if (press == i) {
                        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                        if (i == 0) leave(new Intent(Settings.ACTION_WIFI_SETTINGS)); else close();
                    }
                case MotionEvent.ACTION_CANCEL:
                    press = -1;
                    invalidate();
                    break;
            }
            return true;
        }
    }

    /** The password of a new network, on a card of its own above the dimmed list. */
    private final class Ask extends FrameLayout {
        private final FrameLayout card;
        private final EditText field;
        private Net net;
        private boolean wrong, shown, riding;
        private int press = -1;
        private String title = "";

        final U.Spring pop = new U.Spring() {
            @Override
            void on(float v, boolean done) {
                float a = U.clamp(v, 0, 1);
                card.setAlpha(a);
                card.setScaleX(0.9f + 0.1f * v);
                card.setScaleY(0.9f + 0.1f * v);
                if (!closing) column.setAlpha(1 - 0.72f * a);
                if (done && target == 0) setVisibility(GONE);
            }
        };

        Ask(Context c) {
            super(c);
            setVisibility(GONE);
            pop.k = 330;
            pop.z = 0.84f;
            setOnClickListener(v -> hide());
            setSoundEffectsEnabled(false);
            card = new FrameLayout(c) {
                @Override
                protected void onDraw(Canvas k) {
                    paint(k, getWidth(), getHeight());
                }

                @Override
                public boolean onTouchEvent(MotionEvent e) {
                    return touch(e, getWidth());
                }
            };
            card.setWillNotDraw(false);
            LayoutParams lp = new LayoutParams(U.dp(320), U.dp(214), android.view.Gravity.CENTER);
            addView(card, lp);
            field = new EditText(c);
            field.setBackground(null);
            field.setPadding(0, 0, 0, 0);
            field.setSingleLine(true);
            field.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 16.5f * d);
            field.setTextColor(0xFFFFFFFF);
            field.setHintTextColor(0x80FFFFFF);
            field.setHint("Password");
            field.setHighlightColor(0x660A84FF);
            field.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
            field.setOnEditorActionListener((v, a, e) -> {
                go();
                return true;
            });
            field.addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int a, int b, int n) {
                }

                @Override
                public void onTextChanged(CharSequence s, int a, int b, int n) {
                    card.invalidate(); // Join lights up once it can be one
                }

                @Override
                public void afterTextChanged(Editable e) {
                }
            });
            LayoutParams f = new LayoutParams(-1, U.dp(48));
            f.topMargin = U.dp(84);
            f.leftMargin = U.dp(36);
            f.rightMargin = U.dp(84);
            card.addView(field, f);
            reveal(false);
        }

        void above(int keyboard) {
            card.setTranslationY(-keyboard / 2f);
        }

        void show(Net n, boolean again) {
            net = n;
            wrong = again;
            title = fit(n.ssid, 18 * d, Glass.MED, 272 * d);
            field.setText("");
            reveal(false);
            setVisibility(VISIBLE);
            if (pop.s[0] == 0) pop.on(0, false);
            pop.to(1);
            field.requestFocus();
            field.post(() -> getSystemService(InputMethodManager.class).showSoftInput(field, 0));
            card.invalidate();
        }

        void hide() {
            if (net == null) return;
            net = null;
            field.setText("");
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(getWindowToken(), 0);
            pop.to(0);
        }

        private void reveal(boolean on) {
            shown = on;
            int at = field.getSelectionEnd();
            field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    | (on ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD : InputType.TYPE_TEXT_VARIATION_PASSWORD));
            field.setTypeface(Glass.REG);
            if (at >= 0) field.setSelection(Math.min(at, field.length()));
            card.invalidate();
        }

        private boolean valid() {
            return net != null && field.length() >= (net.sec == Core.NET_PSK ? 8 : net.sec == Core.NET_WEP ? 5 : 1);
        }

        private void go() {
            if (!valid()) {
                performHapticFeedback(HapticFeedbackConstants.REJECT);
                return;
            }
            Net n = net;
            String p = field.getText().toString();
            hide();
            join(n, p);
        }

        private void paint(Canvas c, float w, float h) {
            g.slab(c, w, h, 32 * d);
            g.text(c, title, w / 2, 40 * d, 18 * d, Glass.MED, Glass.WHITE, 1, Paint.Align.CENTER);
            g.text(c, wrong ? "Incorrect password. Try again." : "Enter the password to join", w / 2, 62 * d, 13.5f * d, Glass.REG,
                    wrong ? Glass.ORANGE : Glass.WHITE, wrong ? 1 : 0.62f, Paint.Align.CENTER);
            g.pFill.setColor(0x4D000000);
            c.drawRoundRect(20 * d, 84 * d, w - 20 * d, 132 * d, 24 * d, 24 * d, g.pFill);
            g.text(c, shown ? "Hide" : "Show", w - 36 * d, 113.5f * d, 14.5f * d, Glass.MED, 0xFF64B5FF, 1, Paint.Align.RIGHT);
            float bw = (w - 52 * d) / 2;
            boolean ok = valid();
            for (int i = 0; i < 2; i++) {
                float l = 20 * d + i * (bw + 12 * d);
                g.pFill.setColor(i == 0 ? 0x30FFFFFF : ok ? Glass.BLUE : 0x1CFFFFFF);
                c.drawRoundRect(l, 148 * d, l + bw, 194 * d, 23 * d, 23 * d, g.pFill);
                if (press == i) {
                    g.pFill.setColor(0x2EFFFFFF);
                    c.drawRoundRect(l, 148 * d, l + bw, 194 * d, 23 * d, 23 * d, g.pFill);
                }
                g.text(c, i == 0 ? "Cancel" : "Join", l + bw / 2, 176.6f * d, 16 * d, Glass.MED, Glass.WHITE, i == 0 || ok ? 1 : 0.4f, Paint.Align.CENTER);
            }
            g.slabRim(c, w, h, 32 * d);
        }

        private boolean touch(MotionEvent e, float w) {
            int i = e.getY() > 140 * d ? e.getX() < w / 2 ? 0 : 1 : e.getY() > 84 * d && e.getX() > w - 84 * d ? 2 : -1;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    press = i;
                    card.invalidate();
                    break;
                case MotionEvent.ACTION_UP:
                    if (press == i && i >= 0) {
                        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                        if (i == 0) hide(); else if (i == 1) go(); else reveal(!shown);
                    }
                case MotionEvent.ACTION_CANCEL:
                    press = -1;
                    card.invalidate();
                    break;
            }
            return true;
        }
    }
}
