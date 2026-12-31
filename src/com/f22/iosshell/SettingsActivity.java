package com.f22.iosshell;

import android.app.Activity;
import android.app.NotificationManager;
import android.app.role.RoleManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ScrollView;
import android.widget.Toast;

import java.io.InputStream;

/**
 * "iOS Shell" in Spotlight and the App Library: the one control panel. Switches for the Lock
 * Screen, the Liquid Glass shade and the iOS status bar, live previews, permission status, and
 * the commands that put the stock phone back.
 */
public final class SettingsActivity extends Activity {
    static final String FLAGS = "statusbar-expansion system-icons clock notification-icons";
    static final String CMD_BLOCK = "cmd statusbar send-disable-flag " + FLAGS;
    static final String CMD_RESTORE = "cmd statusbar send-disable-flag none";

    private Panel view;
    SharedPreferences prefs;

    /** True while this screen is visible (it shares the process's GL context with the shade). */
    static volatile boolean shown;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences(ShellService.PREFS, MODE_PRIVATE);
        getWindow().setStatusBarColor(0xFF07080E);
        getWindow().setNavigationBarColor(0xFF10142A);
        view = new Panel(this);
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setVerticalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sv.addView(view);
        setContentView(sv);
        handle(getIntent());
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        Flight.watch(this, e);
        return super.dispatchTouchEvent(e);
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        handle(i);
    }

    @Override
    protected void onStart() {
        super.onStart();
        shown = true;
    }

    @Override
    protected void onStop() {
        shown = false;
        ShellService.gpuIdle();
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        view.refresh();
    }

    @Override
    public void onWindowFocusChanged(boolean f) {
        super.onWindowFocusChanged(f);
        if (f) view.refresh();
    }

    /**
     * For ADB: `--ez blocked true|false` records that the status-bar flags were (un)applied,
     * `--es open cc|nc|lock|recents` opens a preview, `--ez lock` / `--ez shade` flip a switch.
     */
    private void handle(Intent i) {
        if (i == null) return;
        if (i.hasExtra("blocked")) applied(i.getBooleanExtra("blocked", false));
        if (i.hasExtra("lock")) LockController.setEnabled(this, i.getBooleanExtra("lock", true));
        if (i.hasExtra("shade")) ShellService.setShade(this, i.getBooleanExtra("shade", true));
        if (i.hasExtra("record")) CallRecorder.setAuto(this, i.getBooleanExtra("record", true));
        final String open = i.getStringExtra("open");
        if (open != null) view.postDelayed(() -> preview(open), 350);
        view.refresh();
    }

    /** Records that the status-bar flags were (un)applied this boot and flips the iOS bar to match. */
    void applied(boolean on) {
        prefs.edit().putBoolean("blocked", on).putLong("boot", ShellService.bootStamp()).commit();
        ShellService s = ShellService.inst;
        if (s != null) s.syncBar();
    }

    void preview(String what) {
        if ("lock".equals(what)) {
            go(new Intent(this, LockActivity.class).putExtra(LockActivity.EXTRA_PREVIEW, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION));
            return;
        }
        ShellService s = ShellService.inst;
        if (s == null) {
            Toast.makeText(this, "Turn on \"iOS Shell\" in Accessibility first", Toast.LENGTH_SHORT).show();
            go(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } else if ("recents".equals(what)) {
            ShellService.recents();
        } else {
            if (!prefs.getBoolean("shade", true)) {
                Toast.makeText(this, "The Liquid Glass shade is switched off", Toast.LENGTH_SHORT).show();
                return;
            }
            s.open("nc".equals(what) ? Core.SIDE_NC : Core.SIDE_CC);
        }
    }

    void go(Intent i) {
        try {
            startActivity(i);
        } catch (Throwable ignored) {
        }
    }

    boolean secureHas(String key) {
        String s = Settings.Secure.getString(getContentResolver(), key);
        return s != null && s.contains(getPackageName() + "/");
    }

    /**
     * The disable flag needs the shell's STATUS_BAR permission. We try it directly (works under
     * a Shizuku/root shell wrapper); otherwise the exact ADB line is copied for the user.
     */
    void setBlocked(final boolean on) {
        final String cmd = on ? CMD_BLOCK : CMD_RESTORE;
        new Thread(() -> {
            boolean ok = false;
            try {
                Process p = Runtime.getRuntime().exec(new String[] {"sh", "-c", cmd + " 2>&1"});
                InputStream in = p.getInputStream();
                byte[] buf = new byte[512];
                StringBuilder sb = new StringBuilder();
                int n;
                while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n));
                String out = sb.toString().toLowerCase();
                ok = p.waitFor() == 0 && !out.contains("exception") && !out.contains("denied")
                        && !out.contains("error");
            } catch (Throwable ignored) {
            }
            final boolean done = ok;
            runOnUiThread(() -> {
                if (done) {
                    applied(on);
                } else {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("adb", "adb shell " + cmd));
                    Toast.makeText(this, "Needs ADB or Shizuku — command copied", Toast.LENGTH_LONG).show();
                }
                view.refresh();
            });
        }, "shell-cmd").start();
    }

    // ───────────────────────── view ─────────────────────────

    static final class Panel extends View implements Choreographer.FrameCallback {
        // Rows 0-4 are switches, 5-8 previews (two per line), 9-15 permission status.
        private static final int SW = 5, PV = 4, ST = 7, ROWS = SW + PV + ST;
        private static final String[] TITLE = {"Lock Screen", "Liquid Glass Shade", "iOS Status Bar", "Private Mode",
                "Auto-Record Calls",
                "Control Center", "Notification Center", "Lock Screen", "App Switcher",
                "Accessibility Service", "Notification Listener", "Write Settings", "Do Not Disturb Access",
                "Display Over Other Apps", "Default Home App", "Microphone Access"};
        private static final String[] SUB = {"Shown over the stock keyguard", "Edge pull-downs and the split shade",
                "Hides the stock icons · ADB / Shizuku", "Notifications hide the sender and message",
                "Save calls automatically to Recordings",
                "top-right", "top-left", "preview", "bottom swipe",
                "Shade, status bar, App Switcher", "Live notifications + media", "Brightness & rotation lock",
                "Focus toggle", "Lets the Lock Screen open", "Home Screen", "Automatic & manual call recording"};
        private static final String[] WHAT = {"cc", "nc", "lock", "recents"};

        private final SettingsActivity act;
        private final Glass g;
        private final float d;
        private final float[] x = new float[ROWS], y = new float[ROWS], w = new float[ROWS], h = new float[ROWS];
        private final float[][] spring = new float[ROWS][2];
        private final float[][] knob = new float[SW][2];
        private final boolean[] on = new boolean[SW], ok = new boolean[ST];
        private boolean posted;
        private int pressed = -1;
        private long lastNs;
        private float x0, cw, noteY, total;
        private final Paint bg = new Paint(), blobA = new Paint(), blobB = new Paint();

        Panel(SettingsActivity a) {
            super(a);
            act = a;
            d = a.getResources().getDisplayMetrics().density;
            g = new Glass(d);
            for (float[] s : spring) s[0] = 1f;
        }

        void refresh() {
            on[0] = LockController.isEnabled(act);
            on[1] = act.prefs.getBoolean("shade", true);
            on[2] = act.prefs.getBoolean("blocked", false)
                    && Math.abs(act.prefs.getLong("boot", -9) - ShellService.bootStamp()) <= 2;
            on[3] = ShellNotifications.isPrivate(act);
            on[4] = CallRecorder.isAuto(act);
            ok[0] = ShellService.inst != null || act.secureHas("enabled_accessibility_services");
            ok[1] = act.secureHas("enabled_notification_listeners");
            ok[2] = Settings.System.canWrite(act);
            NotificationManager nm = act.getSystemService(NotificationManager.class);
            ok[3] = nm != null && nm.isNotificationPolicyAccessGranted();
            ok[4] = Settings.canDrawOverlays(act);
            RoleManager rm = act.getSystemService(RoleManager.class);
            ok[5] = rm != null && rm.isRoleHeld(RoleManager.ROLE_HOME);
            ok[6] = CallRecorder.hasPerm(act);
            kick();
            invalidate();
        }

        private void layout(int vw) {
            x0 = 18 * d;
            cw = vw - 2 * x0;
            float gap = 8 * d, yy = 104 * d;
            for (int i = 0; i < ROWS; i++) {
                boolean pv = i >= SW && i < SW + PV;
                if (i == SW || i == SW + PV) yy += 8 * d;
                h[i] = (pv ? 58 : i < SW ? 60 : 52) * d;
                w[i] = pv ? (cw - gap) / 2 : cw;
                x[i] = pv && ((i - SW) & 1) == 1 ? x0 + w[i] + gap : x0;
                y[i] = yy;
                if (!pv || ((i - SW) & 1) == 1) yy += h[i] + gap;
            }
            noteY = yy + 6 * d;
            total = noteY + 108 * d;
        }

        @Override
        protected void onMeasure(int ws, int hs) {
            int vw = MeasureSpec.getSize(ws);
            layout(vw);
            setMeasuredDimension(vw, Math.max(MeasureSpec.getSize(hs), Math.round(total)));
        }

        @Override
        protected void onSizeChanged(int vw, int hh, int ow, int oh) {
            bg.setShader(new LinearGradient(0, 0, 0, hh, 0xFF07080E, 0xFF10142A, Shader.TileMode.CLAMP));
            blobA.setShader(new RadialGradient(vw * 0.85f, hh * 0.16f, vw * 0.75f, 0x665E5CE6, 0x005E5CE6,
                    Shader.TileMode.CLAMP));
            blobB.setShader(new RadialGradient(vw * 0.1f, hh * 0.62f, vw * 0.8f, 0x4D0A84FF, 0x000A84FF,
                    Shader.TileMode.CLAMP));
        }

        private void kick() {
            if (!posted) {
                posted = true;
                Choreographer.getInstance().postFrameCallback(this);
            }
        }

        @Override
        public void doFrame(long ns) {
            posted = false;
            float dt = lastNs == 0 || ns - lastNs > 100_000_000L ? 1f / 90f : (ns - lastNs) * 1e-9f;
            lastNs = ns;
            int moving = 0;
            // The shell's one Rust spring: bouncy press, critically damped switch knob.
            for (int i = 0; i < ROWS; i++) {
                moving |= Core.nativeSpring(spring[i], i == pressed ? 0.955f : 1f, 27f, 0.5f, dt, 0.0008f);
            }
            for (int i = 0; i < SW; i++) moving |= Core.nativeSpring(knob[i], on[i] ? 1f : 0f, 20f, 1f, dt, 0.0008f);
            invalidate();
            if (moving != 0) kick(); else lastNs = 0;
        }

        private int rowAt(float px, float py) {
            for (int i = 0; i < ROWS; i++) {
                if (px >= x[i] && px <= x[i] + w[i] && py >= y[i] && py <= y[i] + h[i]) return i;
            }
            return -1;
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    pressed = rowAt(e.getX(), e.getY());
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (pressed >= 0 && rowAt(e.getX(), e.getY()) != pressed) pressed = -1;
                    break;
                case MotionEvent.ACTION_UP:
                    int r = pressed;
                    pressed = -1;
                    if (r >= 0) click(r);
                    break;
                default:
                    pressed = -1;
                    break;
            }
            kick();
            return true;
        }

        private void click(int r) {
            String pkg = "package:" + act.getPackageName();
            switch (r) {
                case 0: LockController.setEnabled(act, !on[0]); break;
                case 1: ShellService.setShade(act, !on[1]); break;
                case 2: act.setBlocked(!on[2]); break;
                case 3: ShellNotifications.setPrivate(act, !on[3]); break;
                case 4:
                    if (!on[4] && !CallRecorder.hasPerm(act)) {
                        act.requestPermissions(new String[] {android.Manifest.permission.RECORD_AUDIO,
                                android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 2);
                    }
                    CallRecorder.setAuto(act, !on[4]);
                    break;
                case 9: act.go(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); break;
                case 10: act.go(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); break;
                case 11: act.go(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse(pkg))); break;
                case 12: act.go(new Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)); break;
                case 13: act.go(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse(pkg))); break;
                case 14: act.go(new Intent(Settings.ACTION_HOME_SETTINGS)); break;
                case 15:
                    if (!CallRecorder.hasPerm(act)) {
                        act.requestPermissions(new String[] {android.Manifest.permission.RECORD_AUDIO,
                                android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 2);
                    } else {
                        act.go(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse(pkg)));
                    }
                    break;
                default:
                    // Something is about to cover this screen: be still under it, or every frame
                    // of its entrance has two full screens to draw.
                    for (float[] s : spring) {
                        s[0] = 1;
                        s[1] = 0;
                    }
                    act.preview(WHAT[r - SW]);
                    return;
            }
            refresh();
        }

        @Override
        protected void onDraw(Canvas c) {
            int vw = getWidth(), hh = getHeight();
            c.drawRect(0, 0, vw, hh, bg);
            c.drawRect(0, 0, vw, hh, blobA);
            c.drawRect(0, 0, vw, hh, blobB);
            g.text(c, "iOS Shell", x0 + 4 * d, 56 * d, 31 * d, Glass.MED, Glass.WHITE, 1, Paint.Align.LEFT);
            g.text(c, "Home · Liquid Glass shade · Lock Screen — one process, one Rust core", x0 + 5 * d, 80 * d,
                    11.5f * d, Glass.REG, Glass.WHITE, 0.6f, Paint.Align.LEFT);

            for (int i = 0; i < ROWS; i++) {
                float rw = w[i], rh = h[i];
                boolean pv = i >= SW && i < SW + PV;
                Glass.Shape sh = g.shape(rw, rh, Math.min(24 * d, rh / 2));
                c.save();
                c.translate(x[i] + rw / 2, y[i] + rh / 2);
                c.scale(spring[i][0], spring[i][0]);
                g.shadow(c, sh, 1);
                g.glass(c, sh, pv ? 0.20f : 0f, (i & 1) == 1 ? Glass.BLUE : Glass.INDIGO, 1);
                float l = -rw / 2 + 18 * d;
                g.text(c, TITLE[i], l, -2 * d, (pv ? 14.5f : 15.5f) * d, Glass.MED, Glass.WHITE, 1, Paint.Align.LEFT);
                g.text(c, i == 2 && on[2] ? "Applied — stock icons and shade hidden" : SUB[i], l, 14.5f * d,
                        11.5f * d, Glass.REG, i == 2 && on[2] ? Glass.GREEN : Glass.WHITE, i == 2 && on[2] ? 1f : 0.6f,
                        Paint.Align.LEFT);
                if (i < SW) {
                    float sw = 48 * d, shh = 28 * d, sx = rw / 2 - 16 * d - sw, sy = -shh / 2, k = knob[i][0];
                    g.pFill.setColor(Glass.mix(0xFF48484C, Glass.GREEN, k));
                    c.drawRoundRect(sx, sy, sx + sw, sy + shh, shh / 2, shh / 2, g.pFill);
                    g.pFill.setColor(Glass.WHITE);
                    c.drawCircle(sx + shh / 2 + (sw - shh) * k, 0, shh / 2 - 2.5f * d, g.pFill);
                } else if (!pv) {
                    boolean good = ok[i - SW - PV];
                    float pw = 74 * d, ph = 26 * d, px = rw / 2 - 14 * d - pw;
                    int col = good ? Glass.GREEN : Glass.ORANGE;
                    g.pFill.setColor(col);
                    g.pFill.setAlpha(60);
                    c.drawRoundRect(px, -ph / 2, px + pw, ph / 2, ph / 2, ph / 2, g.pFill);
                    g.pFill.setAlpha(255);
                    c.drawCircle(px + 13 * d, 0, 3.6f * d, g.pFill);
                    g.text(c, good ? "Active" : "Enable", px + 22 * d, 4.3f * d, 12 * d, Glass.MED, col, 1,
                            Paint.Align.LEFT);
                }
                c.restore();
            }

            float l = x0 + 6 * d, mono = 9.2f * d;
            g.text(c, "Back to the stock phone, in one step each (from a computer):", l, noteY + 12 * d, 11 * d,
                    Glass.MED, Glass.WHITE, 0.8f, Paint.Align.LEFT);
            g.text(c, "adb shell " + CMD_RESTORE, l, noteY + 32 * d, mono, Typeface.MONOSPACE, Glass.WHITE, 0.82f,
                    Paint.Align.LEFT);
            g.text(c, "adb shell cmd role add-role-holder android.app.role.HOME \\", l, noteY + 50 * d, mono,
                    Typeface.MONOSPACE, Glass.WHITE, 0.82f, Paint.Align.LEFT);
            g.text(c, "    com.sec.android.app.launcher", l, noteY + 64 * d, mono, Typeface.MONOSPACE, Glass.WHITE,
                    0.82f, Paint.Align.LEFT);
            g.text(c, "The status-bar switch resets on reboot. Uninstalling iOS Shell undoes everything.", l,
                    noteY + 86 * d, 9.6f * d, Glass.REG, Glass.WHITE, 0.5f, Paint.Align.LEFT);
        }
    }
}
