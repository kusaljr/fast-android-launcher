package com.f22.iosshell;

import android.app.NotificationManager;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.Settings;
import android.telephony.SignalStrength;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.view.Choreographer;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;

import com.f22.iosshell.ShellNotifications.N;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The full-screen Liquid Glass sheet. A thin shim: forwards touches to Rust, asks Rust for one
 * frame block per vsync, paints it. onDraw allocates nothing; it only exists while the shade is
 * being dragged or is open, and every listener it holds is dropped again on detach.
 */
final class SheetView extends ViewGroup implements Choreographer.FrameCallback {
    private static final int HDR = Core.HDR, EL = Core.EL, CB = Core.CARD_BASE, CS = Core.CARD;
    private static final int FB = Core.FOCUS_BASE;

    /** What the sheet is attached to: the shell's overlay, or a window of the Lock Screen. */
    static abstract class Host {
        abstract boolean sheetOn();

        abstract void detachSheet();

        /** Opens what a media session points at. */
        void open(PendingIntent pi) throws PendingIntent.CanceledException {
            pi.send();
        }
    }

    private final Host host;
    /** Control Center only: the Lock Screen shows its own notifications, with private ones hidden. */
    private final boolean ccOnly;
    private float downX, downY;
    private int drag; // ccOnly: 0 undecided, 1 passed on to Rust, -1 sideways and swallowed
    private final Context ctx;
    private final Glass g;
    private final float d;
    private final float[] o = new float[Core.OUT_LEN];
    private float[] info = new float[16];
    private int W, H;
    private final Paint pBack = new Paint(), pFrost = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF full = new RectF();
    private Bitmap frost;
    private float frostA;
    private boolean frostPending;
    /** The side to open once the frost is there, or -1. */
    private int opening = -1;
    private long frostDeadline, lastNs, frameNs;
    private boolean posted;
    // The liquid edge of the glass curtain, as two triangle grids computed in Rust.
    private static final int EV = Core.MESH_COLS * Core.MESH_ER, GV = Core.MESH_COLS * Core.MESH_GR;
    // Separate arrays, always drawn from offset 0: Canvas.drawVertices on API 33 computes the
    // (absent) texture pointer from the vertex offset and crashes natively if it is non-zero.
    private final float[] eraseV = new float[EV * 2], lipV = new float[GV * 2];
    private final int[] eraseC = new int[EV], lipC = new int[GV];
    private final short[] idxE = grid(Core.MESH_ER), idxG = grid(Core.MESH_GR);
    private final Paint pErase = new Paint(), pLip = new Paint();
    private boolean edgeOn, hidden;
    private float edgeLow;

    private static short[] grid(int rows) {
        int cols = Core.MESH_COLS, k = 0;
        short[] ix = new short[(rows - 1) * (cols - 1) * 6];
        for (int r = 0; r < rows - 1; r++) {
            for (int i = 0; i < cols - 1; i++) {
                int a = r * cols + i, b = a + 1, c = a + cols, e = c + 1;
                ix[k++] = (short) a;
                ix[k++] = (short) c;
                ix[k++] = (short) b;
                ix[k++] = (short) b;
                ix[k++] = (short) c;
                ix[k++] = (short) e;
            }
        }
        return ix;
    }
    private final Backdrop back;
    private final Content content;
    private final Focus focus;

    // Focus card: the control a long press lifted out of the grid, and its action rows.
    private static final int MAXR = 6;
    private static final int A_TAP = 1, A_AUTO = 2, A_EL = 100, A_DND = 200, A_RING = 300;
    private int fId = -1, fRows, fIcon, fTint, fIconCol;
    private boolean fOn;
    private String fTitle = "", fSub = "";
    private final String[] fLabel = new String[MAXR];
    private final int[] fAct = new int[MAXR];
    private final Intent[] fIntent = new Intent[MAXR];
    private final boolean[] fCheck = new boolean[MAXR];
    private float fW, fH, fR, fTw, fTh, pHot = -1, pHl, cA = -1;
    private int fL, fT, fRt, fB; // the focus view's own bounds: the card plus room to wobble
    private final Runnable longPress = this::onLongPress;

    /**
     * The focus card and the shadow it throws over the rest of the Control Center. Per frame only
     * a handful of round rects are re-recorded here (shadow, slab, rim). What is printed on the
     * card (icon, text, rows) is painted once into a GPU layer at full size; growing the card is
     * that one quad stretched from the top-left corner and cut by a round-rect outline, so no
     * glyph is rasterised and no path is clipped while it moves. The view is only as large as the
     * card plus room to overshoot, so the wobble damages that part of the screen and nothing
     * else. The layer exists only while a card is up.
     */
    private final class Focus extends ViewGroup {
        final ViewGroup cut;
        final View body;

        Focus(Context c) {
            super(c);
            body = new View(c) {
                @Override
                protected void onDraw(Canvas cv) {
                    drawFocusBody(cv);
                }
            };
            cut = new ViewGroup(c) {
                @Override
                protected void onLayout(boolean changed, int l, int t, int r, int b) {
                }
            };
            cut.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View v, Outline ol) {
                    ol.setRoundRect(0, 0, Math.max(1, Math.round(fW)), Math.max(1, Math.round(fH)), fR);
                }
            });
            cut.setClipToOutline(true);
            cut.addView(body);
            addView(cut);
        }

        /** Card rect for this control (it depends on the row count): size view and layer to it. */
        void fit(float x, float y, float w, float h) {
            int iw = (int) Math.ceil(w), ih = (int) Math.ceil(h);
            int mx = Math.round(0.16f * w + 6 * d), my = Math.round(0.16f * h + 14 * d);
            fL = (int) Math.floor(x) - mx;
            fT = (int) Math.floor(y) - my;
            fRt = fL + iw + 2 * mx;
            fB = fT + ih + 2 * my;
            layout(fL, fT, fRt, fB);
            cut.layout(0, 0, iw, ih);
            body.layout(0, 0, iw, ih);
            body.setPivotX(0);
            body.setPivotY(0);
            body.setLayerType(LAYER_TYPE_HARDWARE, null);
            body.invalidate();
        }

        void drop() {
            body.setLayerType(LAYER_TYPE_NONE, null);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
        }

        @Override
        public boolean hasOverlappingRendering() {
            return false;
        }

        @Override
        protected void dispatchDraw(Canvas c) {
            if (fId < 0 || o[FB] < 0.5f || fTw <= 0) return;
            float x = o[FB + 1] - fL, y = o[FB + 2] - fT;
            c.save();
            c.translate(x, y);
            // cast shadow, then the slab
            g.pFill.setColor(0xFF000000);
            g.pFill.setAlpha((int) (72 * o[FB + 6]));
            c.drawRoundRect(-2 * d, 5 * d, fW + 2 * d, fH + 11 * d, fR + 3 * d, fR + 3 * d, g.pFill);
            g.slab(c, fW, fH, fR);
            c.restore();
            super.dispatchDraw(c);
            c.save();
            c.translate(x, y);
            g.slabRim(c, fW, fH, fR);
            c.restore();
        }
    }

    /** Frost + scrim. Recorded once per open; the parent clips it to the liquid edge. */
    private final class Backdrop extends View {
        Backdrop(Context c) {
            super(c);
        }

        @Override
        public boolean hasOverlappingRendering() {
            return false; // alpha is applied per draw op, no offscreen buffer
        }

        @Override
        protected void onDraw(Canvas c) {
            drawBackdrop(c);
        }
    }

    /**
     * All the glass. Lives on a GPU layer, so opening, closing and dragging the shade is a
     * single textured quad with alpha/scale/translate set as RenderNode properties: no Java
     * draw calls and no glyph or path re-rasterisation per frame. It only repaints when Rust
     * says tile state actually changed (press, slider, sheen, cards, toggles).
     */
    private final class Content extends View {
        Content(Context c) {
            super(c);
            setLayerType(LAYER_TYPE_HARDWARE, null);
        }

        @Override
        protected void onDraw(Canvas c) {
            drawContent(c);
        }
    }
    private final Handler main = new Handler(Looper.getMainLooper());

    // live system state (strings are rebuilt only when the underlying value changes)
    private String time = "", date = "", battPct = "", battSub = "", carrier = "";
    /** Focus as the tile spells it, on two lines. */
    private String focus1 = "", focus2 = "";
    private int signal;
    private String mediaTitle = "Not Playing", mediaSub = "";
    /** Album art of the current track, held only while the sheet is up; null shows the note glyph. */
    private BitmapShader cover;
    private int coverPx, coverGen;
    private final Paint pCover = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Matrix coverM = new Matrix();
    private boolean charging, playing, hasMedia, torch, air, dnd, rotLock, wifiOn, cellOn;
    private float battLevel = 1;
    private int lastB = -1, lastVol = -1, maxVol = 15;
    private SimpleDateFormat fTime, fDate;
    private final Date now = new Date();

    private AudioManager am;
    private NotificationManager nm;
    private CameraManager cm;
    private WifiManager wifi;
    private BluetoothAdapter bt;
    private MediaSessionManager msm;
    private MediaController mc;
    private ComponentName listenerCn;
    private String torchId;
    private boolean started, torchReg, canWrite;
    private volatile int pendingBright = -1, pendingVol = -1;
    private final Runnable flushSliders = this::flushSliders;

    private void flushSliders() {
        int b = pendingBright;
        if (b >= 0) {
            pendingBright = -1;
            try {
                Settings.System.putInt(ctx.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, b);
            } catch (Throwable ignored) {
            }
        }
        int v = pendingVol;
        if (v >= 0) {
            pendingVol = -1;
            try {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0);
            } catch (Throwable ignored) {
            }
        }
    }

    // notifications
    private final N[] cards = new N[Core.MAXN];
    private int nCards;
    private final int[] ids = new int[Core.MAXN], flags = new int[Core.MAXN], dq = new int[Core.MAXN];
    private final float[] hs = new float[Core.MAXN];
    private boolean loadingIcons;
    private final LinkedHashMap<String, Bitmap> iconCache = new LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Bitmap> e) {
            return size() > 16; // hard cap: 16 x 38dp bitmaps, ~190 KB worst case
        }
    };

    private final Runnable onNotifs = () -> rebuild(true);

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(a)) {
                Core.nativeClose(1);
            } else if (Intent.ACTION_CLOSE_SYSTEM_DIALOGS.equals(a)) {
                Core.nativeClose(0);
            } else if (Intent.ACTION_BATTERY_CHANGED.equals(a)) {
                battery(i);
            } else if (Intent.ACTION_TIME_TICK.equals(a) || Intent.ACTION_TIME_CHANGED.equals(a)) {
                clock();
                for (int k = 0; k < nCards; k++) cards[k].ago = ago(cards[k].when);
            } else {
                refresh(false);
            }
            kick();
        }
    };

    private final CameraManager.TorchCallback torchCb = new CameraManager.TorchCallback() {
        @Override
        public void onTorchModeChanged(String id, boolean enabled) {
            if (id.equals(torchId)) {
                torch = enabled;
                Core.nativeSetActive(Core.FLASH, enabled ? 1 : 0, 0);
                if (fId == Core.FLASH) refocus();
                kick();
            }
        }
    };

    private final MediaController.Callback mediaCb = new MediaController.Callback() {
        @Override
        public void onPlaybackStateChanged(PlaybackState s) {
            media();
            kick();
        }

        @Override
        public void onMetadataChanged(MediaMetadata m) {
            media();
            loadCover();
            kick();
        }

        @Override
        public void onSessionDestroyed() {
            pickSession();
            kick();
        }
    };

    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsCb = l -> {
        pickSession();
        kick();
    };

    SheetView(ShellService s) {
        this(s, new Host() {
            @Override
            boolean sheetOn() {
                return s.sheetOn();
            }

            @Override
            void detachSheet() {
                s.detachSheet();
            }
        }, false);
    }

    SheetView(Context s, Host host, boolean ccOnly) {
        super(s);
        this.host = host;
        this.ccOnly = ccOnly;
        ctx = s;
        d = s.getResources().getDisplayMetrics().density;
        g = new Glass(d);
        pErase.setColor(0xFFFFFFFF);
        pErase.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
        pLip.setColor(0xFFFFFFFF);
        back = new Backdrop(s);
        content = new Content(s);
        focus = new Focus(s);
        addView(back);
        addView(content);
        addView(focus);
        setHapticFeedbackEnabled(true);
        setFocusable(true);
        // Gives the window BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE at add time without hiding any
        // bar: while this window is focused, a top-edge swipe is ours and is never rerouted.
        setSystemUiVisibility(SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    // ───────────────────────── frosted backdrop ─────────────────────────

    /** A screenshot was requested: stay invisible for a moment so we are not in our own frost. */
    void frostBegin() {
        if (frost != null) frost.recycle();
        frost = null;
        frostA = 0;
        frostPending = true;
        frostDeadline = SystemClock.uptimeMillis() + 110;
    }

    /**
     * Opens by itself, with no finger to follow: only once the window is up and the frost has come,
     * which takes most of a tenth of a second. Started any sooner, it would first be seen half open.
     */
    void openWhenReady(int side) {
        opening = side;
        frostDeadline = SystemClock.uptimeMillis() + 300;
    }

    void setFrost(Bitmap b) {
        frostPending = false;
        if (b != null && !host.sheetOn()) {
            b.recycle();
            return;
        }
        if (frost != null && frost != b) frost.recycle();
        frost = b;
        if (b != null) b.setHasAlpha(false); // nothing to blend: the cheapest full-screen quad there is
        back.invalidate();
        kick();
    }

    void configure(int w, int h, float[] inf) {
        W = w;
        H = h;
        info = inf;
        full.set(0, 0, w, h);
        // Plain scrim, for when there is no frost. The frost brings its own vignette (Rust).
        pBack.setShader(new RadialGradient(w * 0.5f, h * 0.30f, Math.max(w, h) * 0.78f,
                new int[] {0xC8101526, 0xD6080A10, 0xE8040508}, new float[] {0f, 0.55f, 1f},
                Shader.TileMode.CLAMP));
        for (N n : ShellNotifications.all) n.laid = false;
        if (started) rebuild(false);
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec), h = MeasureSpec.getSize(hSpec);
        setMeasuredDimension(w, h);
        int ws = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), hs2 = MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY);
        back.measure(ws, hs2);
        content.measure(ws, hs2);
        focus.measure(ws, hs2);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        back.layout(0, 0, r - l, b - t);
        content.layout(0, 0, r - l, b - t);
        focus.layout(fL, fT, fRt, fB);
        content.setPivotY(0);
    }

    /**
     * The curtain. Children keep their recorded display lists (frost quad + tile layer); only
     * this short list is re-recorded per frame: a scissor, then two small vertex-coloured grids.
     * Nothing here is rasterised on the CPU.
     */
    @Override
    protected void dispatchDraw(Canvas c) {
        if (!edgeOn) {
            super.dispatchDraw(c);
            return;
        }
        if (hidden) return;
        c.save();
        c.clipRect(0, 0, W, edgeLow + 1);
        super.dispatchDraw(c);
        // carve the liquid edge out of the sheet (feathered, so it is anti-aliased)
        c.drawVertices(Canvas.VertexMode.TRIANGLES, EV * 2, eraseV, 0, null, 0, eraseC, 0,
                idxE, 0, idxE.length, pErase);
        c.restore();
        // the glass lip: pooled light inside, specular hairline, shadow cast below
        c.drawVertices(Canvas.VertexMode.TRIANGLES, GV * 2, lipV, 0, null, 0, lipC, 0,
                idxG, 0, idxG.length, pLip);
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
        return true;
    }

    // ───────────────────────── lifecycle ─────────────────────────

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        started = true;
        if (am == null) {
            Context app = ctx.getApplicationContext();
            am = app.getSystemService(AudioManager.class);
            nm = app.getSystemService(NotificationManager.class);
            cm = U.cameraManager(app);
            wifi = app.getSystemService(WifiManager.class);
            msm = app.getSystemService(MediaSessionManager.class);
            BluetoothManager bm = app.getSystemService(BluetoothManager.class);
            bt = bm != null ? bm.getAdapter() : null;
            listenerCn = new ComponentName(app, ShellNotifications.class);
            maxVol = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        }
        boolean h24 = DateFormat.is24HourFormat(ctx);
        fTime = new SimpleDateFormat(h24 ? "HH:mm" : "h:mm", Locale.getDefault());
        fDate = new SimpleDateFormat("EEEE, d MMMM", Locale.getDefault());

        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_TIME_TICK);
        f.addAction(Intent.ACTION_TIME_CHANGED);
        f.addAction(Intent.ACTION_BATTERY_CHANGED);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_CLOSE_SYSTEM_DIALOGS);
        f.addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED);
        f.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
        f.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        f.addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED);
        f.addAction("android.media.VOLUME_CHANGED_ACTION");
        f.addAction(AudioManager.RINGER_MODE_CHANGED_ACTION);
        Intent sticky = ctx.registerReceiver(receiver, f);
        if (sticky != null && Intent.ACTION_BATTERY_CHANGED.equals(sticky.getAction())) battery(sticky);

        torchId = U.torchId();
        if (torchId != null) {
            registerTorch();
        } else {
            U.torchIdAsync(ctx, () -> {
                torchId = U.torchId();
                if (started && torchId != null) registerTorch();
            });
        }
        try {
            msm.addOnActiveSessionsChangedListener(sessionsCb, listenerCn);
        } catch (Throwable ignored) {
        }
        ShellNotifications.onChange = onNotifs;

        lastB = -1;
        lastVol = -1;
        lastNs = 0;
        frameNs = 0;
        canWrite = Settings.System.canWrite(ctx);
        clock();
        refresh(true);
        pickSession();
        rebuild(false);
        hidden = true; // until the first frame decides (frost screenshot may be in flight)
        back.setAlpha(0);
        content.setAlpha(0);
        cA = 0;
        back.invalidate();
        content.invalidate();
        kick();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        started = false;
        opening = -1;
        main.removeCallbacks(longPress);
        fId = -1;
        fTw = fTh = 0;
        focus.drop();
        ShellNotifications.onChange = null;
        try {
            ctx.unregisterReceiver(receiver);
        } catch (Throwable ignored) {
        }
        if (torchReg) {
            torchReg = false;
            try {
                cm.unregisterTorchCallback(torchCb);
            } catch (Throwable ignored) {
            }
        }
        try {
            msm.removeOnActiveSessionsChangedListener(sessionsCb);
        } catch (Throwable ignored) {
        }
        bind(null);
        for (int i = 0; i < nCards; i++) cards[i] = null;
        nCards = 0;
        if (frost != null) frost.recycle();
        frost = null;
        frostA = 0;
        frostPending = false;
        edgeOn = false;
        hidden = false;
        if (posted) {
            Choreographer.getInstance().removeFrameCallback(this);
            posted = false;
        }
    }

    // ───────────────────────── frame loop ─────────────────────────

    void kick() {
        if (!posted) {
            posted = true;
            Choreographer.getInstance().postFrameCallback(this);
        }
    }

    @Override
    public void doFrame(long ns) {
        posted = false;
        if (!isAttachedToWindow()) return;
        if (opening >= 0) {
            if (frostPending && SystemClock.uptimeMillis() < frostDeadline) {
                kick();
                return;
            }
            Core.nativeOpen(opening);
            opening = -1;
        }
        frameNs = ns;
        int fl = Core.nativeFrame(ns, o);
        if ((fl & Core.F_DISMISS) != 0) {
            int n = Core.nativePollDismiss(dq);
            for (int k = 0; k < n; k++) {
                for (int i = 0; i < nCards; i++) {
                    if (cards[i] != null && cards[i].id == dq[k]) {
                        ShellNotifications.dismiss(cards[i]);
                        break;
                    }
                }
            }
            rebuild(true);
            // Re-sync o[] at dt=0 so drawNC() never renders the shifted cards[] at the old indices.
            fl |= Core.nativeFrame(ns, o);
        }
        if ((fl & Core.F_CLOSED) != 0) {
            host.detachSheet();
            return;
        }
        float dt = lastNs == 0 || ns - lastNs > 100_000_000L ? 1f / 90f : (ns - lastNs) * 1e-9f;
        lastNs = ns;
        boolean more = (fl & Core.F_ANIM) != 0;
        boolean hide = frostPending && SystemClock.uptimeMillis() < frostDeadline;
        if (hide) more = true; // screenshot in flight: stay out of our own frost
        if (hide != hidden) {
            hidden = hide;
            back.setAlpha(hide ? 0f : 1f);
            focus.setAlpha(hide ? 0f : 1f);
            invalidate();
        }
        // Liquid edge: Rust fills the two triangle grids, we hand them to the GPU.
        if (o[31] > 0.5f) {
            Core.nativeEdgeMesh(eraseV, eraseC, lipV, lipC);
            edgeLow = o[30];
            edgeOn = true;
            invalidate();
        } else if (edgeOn) {
            edgeOn = false;
            invalidate();
        }
        if (frost != null && frostA < 1f) {
            frostA = Math.min(1f, frostA + dt * 9f);
            back.invalidate();
            more = true;
        }
        // Property-only updates: HWUI re-composites the cached layer, nothing is re-recorded.
        // A focus card pushes the grid back: the same cached quad, a little smaller about the
        // centre of the screen and sunk into the dark glass behind it. Both are properties of
        // the layer, so there is no extra pass over the screen.
        float fk = o[FB] * o[FB + 6];
        float fs = 1f - 0.055f * fk, ca = hide ? 0f : 1f - 0.5f * fk;
        if (ca != cA) {
            cA = ca;
            content.setAlpha(ca);
        }
        content.setScaleX(o[24] * fs);
        content.setScaleY(o[24] * fs);
        content.setTranslationX(W * (0.5f - o[27]) * (1f - fs));
        content.setTranslationY(o[7] + H * 0.5f * (1f - fs));
        content.setPivotX(W * o[27]);
        if ((fl & Core.F_CONTENT) != 0) content.invalidate();
        if (o[FB] > 0.5f) {
            if (fTw != o[FB + 9] || fTh != o[FB + 10]) {
                fTw = o[FB + 9];
                fTh = o[FB + 10];
                focus.fit(o[FB + 13], o[FB + 14], fTw, fTh);
            }
            fW = o[FB + 3];
            fH = o[FB + 4];
            fR = o[FB + 5];
            focus.cut.setTranslationX(o[FB + 1] - fL);
            focus.cut.setTranslationY(o[FB + 2] - fT);
            focus.cut.invalidateOutline();
            focus.body.setScaleX(fW / fTw);
            focus.body.setScaleY(fH / fTh);
            if (pHot != o[FB + 7] || pHl != o[FB + 8]) {
                pHot = o[FB + 7];
                pHl = o[FB + 8];
                focus.body.invalidate();
            }
        } else if (fId >= 0 || fTw > 0) {
            fId = -1; // poured back into its tile: give the layer back
            fTw = fTh = 0;
            focus.drop();
            focus.invalidate();
        }
        if ((fl & Core.F_FOCUS) != 0) focus.invalidate();
        if (more) kick(); else lastNs = 0;
    }

    // ───────────────────────── input ─────────────────────────

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int a = e.getActionMasked();
        if (a > MotionEvent.ACTION_CANCEL) return true;
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) main.removeCallbacks(longPress);
        if (ccOnly) {
            if (a != MotionEvent.ACTION_DOWN && drag < 0) return true;
            if (a == MotionEvent.ACTION_MOVE && drag == 0 && sideways(e)) a = MotionEvent.ACTION_CANCEL;
        }
        int ev = Core.nativeTouch(0, a, e.getRawX(), e.getRawY(), e.getEventTime());
        if (ccOnly && a == MotionEvent.ACTION_DOWN) {
            downX = e.getRawX();
            downY = e.getRawY();
            // Sliders and an open focus card keep the finger whichever way it goes.
            boolean slider = ev >>> 24 == Core.EV_PRESS && ((ev & 0xFFFFFF) == Core.BRIGHT || (ev & 0xFFFFFF) == Core.VOL);
            drag = slider || (fId >= 0 && o[FB + 15] > 0.5f) ? 1 : 0;
        }
        if (ev != 0) onEvent(ev);
        kick();
        return true;
    }

    /** Decides a drag by the rule Rust uses (shade.rs, M_PRESS): sideways would page to Notification Center. */
    private boolean sideways(MotionEvent e) {
        float dx = Math.abs(e.getRawX() - downX), dy = Math.abs(e.getRawY() - downY);
        if (dx <= 8 * d && dy <= 8 * d) return false;
        drag = dx > dy ? -1 : 1;
        main.removeCallbacks(longPress);
        return drag < 0;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP) {
                // Back puts an open focus card away first, then the shade.
                if (fId >= 0 && o[FB + 15] > 0.5f) Core.nativeFocusClose(); else Core.nativeClose(0);
                kick();
            }
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    void onEvent(int ev) {
        int type = ev >>> 24, arg = ev & 0xFFFFFF;
        switch (type) {
            case Core.EV_PRESS:
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                main.removeCallbacks(longPress);
                if (arg != Core.CLEAR) main.postDelayed(longPress, ViewConfiguration.getLongPressTimeout());
                break;
            case Core.EV_FOCUS_HOT:
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                break;
            case Core.EV_FOCUS:
                focusAct(arg);
                break;
            case Core.EV_TAP:
                tap(arg);
                break;
            case Core.EV_TAP_CARD:
                if (arg < nCards && cards[arg] != null) openNotification(cards[arg]);
                break;
            case Core.EV_SLIDER:
            case Core.EV_SLIDER_END:
                slide(arg >> 16, (arg & 0xFFFF) / 10000f, type == Core.EV_SLIDER_END);
                break;
            default:
                break;
        }
    }

    // ───────────────────────── focus card (long press) ─────────────────────────

    /** The finger stayed on a control: lift it out of the grid instead of toggling it. */
    private void onLongPress() {
        if (!started) return;
        int r = Core.nativeLongPress();
        if (r < 0) return;
        int id = r & 0xFF;
        // a resting finger still nudges a slider by a pixel or two: put the value back
        if (id == Core.BRIGHT || id == Core.VOL) slide(id - Core.BRIGHT, (r >> 8) / 10000f, false);
        if (id >= Core.PREV && id <= Core.NEXT) id = Core.MEDIA;
        fId = id;
        drag = 1;
        buildFocus(id);
        Core.nativeFocusOpen(id, fRows);
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        kick();
    }

    private void head(int icon, int tint, int iconCol, boolean on, String title, String sub) {
        fIcon = icon;
        fTint = tint;
        fIconCol = iconCol;
        fOn = on;
        g.pText.setTypeface(Glass.MED);
        g.pText.setTextSize(17 * d);
        fTitle = fit(title, o[FB + 9] > 0 ? o[FB + 9] - 92 * d : 208 * d);
        g.pText.setTypeface(Glass.REG);
        g.pText.setTextSize(13 * d);
        fSub = fit(sub, o[FB + 9] > 0 ? o[FB + 9] - 92 * d : 208 * d);
    }

    private void row(String label, int act, boolean check) {
        if (fRows >= MAXR) return;
        fLabel[fRows] = label;
        fAct[fRows] = act;
        fIntent[fRows] = null;
        fCheck[fRows++] = check;
    }

    /** A row that opens a system screen; left out when nothing on this phone answers it. */
    private void link(String label, Intent in) {
        if (fRows >= MAXR) return;
        try {
            if (in.resolveActivity(ctx.getPackageManager()) == null) return;
        } catch (Throwable t) {
            return;
        }
        fLabel[fRows] = label;
        fAct[fRows] = 0;
        fIntent[fRows] = in;
        fCheck[fRows++] = false;
    }

    /** Title, state and rows of one control. Runs when its card opens and when its state changes. */
    private void buildFocus(int id) {
        ContentResolver cr = ctx.getContentResolver();
        fRows = 0;
        switch (id) {
            case Core.AIR:
                head(Glass.I_AIR, Glass.ORANGE, Glass.WHITE, air, "Airplane Mode", air ? "On" : "Off");
                link("Airplane Mode Settings", new Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS));
                link("Connections", new Intent(Settings.ACTION_WIRELESS_SETTINGS));
                break;
            case Core.CELL:
                head(Glass.I_CELL, Glass.GREEN, Glass.WHITE, cellOn, "Mobile Data", cellOn ? "On" : "Off");
                if (!air && HelperLink.ready()) row(cellOn ? "Turn Mobile Data Off" : "Turn Mobile Data On", A_TAP, false);
                link("Mobile Networks", new Intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS));
                link("Data Usage", new Intent(Settings.ACTION_DATA_USAGE_SETTINGS));
                break;
            case Core.WIFI:
                head(Glass.I_WIFI, Glass.BLUE, Glass.WHITE, wifiOn, "Wi-Fi",
                        !wifiOn ? "Off" : onWifi() ? "Connected" : "Not Connected");
                row(wifiOn ? "Turn Wi-Fi Off" : "Turn Wi-Fi On", A_TAP, false);
                link("Wi-Fi Settings", new Intent(Settings.ACTION_WIFI_SETTINGS));
                break;
            case Core.BT: {
                boolean on = false;
                try {
                    on = bt != null && bt.isEnabled();
                } catch (Throwable ignored) {
                }
                head(Glass.I_BT, Glass.BLUE, Glass.WHITE, on, "Bluetooth", on ? "On" : "Off");
                row(on ? "Turn Bluetooth Off" : "Turn Bluetooth On", A_TAP, false);
                link("Bluetooth Settings", new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
                break;
            }
            case Core.MEDIA:
                head(Glass.I_NOTE, 0x50FFFFFF, Glass.WHITE, hasMedia, mediaTitle, mediaSub);
                row(playing ? "Pause" : "Play", A_EL + Core.PLAY, false);
                row("Next Track", A_EL + Core.NEXT, false);
                row("Previous Track", A_EL + Core.PREV, false);
                row(hasMedia ? "Open Player" : "Open YouTube Music", A_EL + Core.MEDIA, false);
                break;
            case Core.BRIGHT: {
                boolean auto = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, 0) == 1;
                head(Glass.I_SUN, Glass.WARM, Glass.AMBER, true, "Brightness",
                        Math.round(100 * Core.nativeCurve(1, Math.max(0, lastB) / 255f)) + "%"
                                + (auto ? "  ·  Auto" : ""));
                row("Auto-Brightness", A_AUTO, auto);
                link("Night Light", new Intent(Settings.ACTION_NIGHT_DISPLAY_SETTINGS));
                link("Display Settings", new Intent(Settings.ACTION_DISPLAY_SETTINGS));
                break;
            }
            case Core.VOL: {
                int mode = am.getRingerMode();
                head(Glass.I_SPK, Glass.PEARL, Glass.INK, true, "Volume",
                        "Media " + Math.round(100f * Math.max(0, lastVol) / maxVol) + "%");
                row("Ring", A_RING + AudioManager.RINGER_MODE_NORMAL, mode == AudioManager.RINGER_MODE_NORMAL);
                row("Vibrate", A_RING + AudioManager.RINGER_MODE_VIBRATE, mode == AudioManager.RINGER_MODE_VIBRATE);
                row("Silent", A_RING + AudioManager.RINGER_MODE_SILENT, mode == AudioManager.RINGER_MODE_SILENT);
                link("Sound Settings", new Intent(Settings.ACTION_SOUND_SETTINGS));
                break;
            }
            case Core.FLASH:
                head(Glass.I_FLASH, Glass.PEARL, Glass.BLUE, torch, "Flashlight", torch ? "On" : "Off");
                row(torch ? "Turn Flashlight Off" : "Turn Flashlight On", A_TAP, false);
                break;
            case Core.ROT:
                head(Glass.I_ROT, Glass.PEARL, Glass.RED, rotLock, "Rotation Lock", rotLock ? "On" : "Off");
                row(rotLock ? "Unlock Rotation" : "Lock Rotation", A_TAP, false);
                link("Display Settings", new Intent(Settings.ACTION_DISPLAY_SETTINGS));
                break;
            case Core.MIRROR:
                head(Glass.I_MIRROR, 0, Glass.WHITE, false, "Screen Mirroring", "");
                row("Choose a Screen", A_TAP, false);
                break;
            case Core.POWER:
                head(Glass.I_POWER, 0, Glass.WHITE, false, "Power", "");
                row("Power Off or Restart", A_TAP, false);
                link("Battery Settings", new Intent(Intent.ACTION_POWER_USAGE_SUMMARY));
                break;
            case Core.DND: {
                int f = nm.getCurrentInterruptionFilter();
                head(Glass.I_MOON, Glass.INDIGO, Glass.WHITE, dnd, "Focus",
                        f == NotificationManager.INTERRUPTION_FILTER_PRIORITY ? "Do Not Disturb"
                                : f == NotificationManager.INTERRUPTION_FILTER_ALARMS ? "Alarms Only"
                                : f == NotificationManager.INTERRUPTION_FILTER_NONE ? "Total Silence" : "Off");
                row("Do Not Disturb", A_DND + NotificationManager.INTERRUPTION_FILTER_PRIORITY,
                        f == NotificationManager.INTERRUPTION_FILTER_PRIORITY);
                row("Alarms Only", A_DND + NotificationManager.INTERRUPTION_FILTER_ALARMS,
                        f == NotificationManager.INTERRUPTION_FILTER_ALARMS);
                row("Total Silence", A_DND + NotificationManager.INTERRUPTION_FILTER_NONE,
                        f == NotificationManager.INTERRUPTION_FILTER_NONE);
                link("Focus Settings", new Intent("android.settings.ZEN_MODE_SETTINGS"));
                break;
            }
            case Core.BATT:
                head(Glass.I_BOLT, Glass.GREEN, Glass.WHITE, charging, "Battery  " + battPct, battSub);
                link("Battery Settings", new Intent(Intent.ACTION_POWER_USAGE_SUMMARY));
                link("Power Saving", new Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS));
                break;
            case Core.CAM:
                head(Glass.I_CAM, 0, Glass.WHITE, false, "Camera", "");
                link("Take Photo", new Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA));
                link("Record Video", new Intent(MediaStore.INTENT_ACTION_VIDEO_CAMERA));
                break;
            case Core.CALC:
                head(Glass.I_CALC, 0, Glass.WHITE, false, "Calculator", "");
                row("Open Calculator", A_TAP, false);
                break;
            case Core.CLOCK:
                head(Glass.I_TIMER, 0, Glass.WHITE, false, "Clock", "");
                link("Timer", new Intent(ctx, ClockActivity.class).putExtra("tab", 3));
                link("Alarms", new Intent(ctx, ClockActivity.class).putExtra("tab", 1));
                link("Stopwatch", new Intent(ctx, ClockActivity.class).putExtra("tab", 2));
                break;
            default:
                head(Glass.I_GEAR, 0, Glass.WHITE, false, "Settings", "");
                row("Open Settings", A_TAP, false);
                link("Display", new Intent(Settings.ACTION_DISPLAY_SETTINGS));
                link("Sounds and Vibration", new Intent(Settings.ACTION_SOUND_SETTINGS));
                link("Apps", new Intent(Settings.ACTION_APPLICATION_SETTINGS));
                break;
        }
        if (fRows == 0) row("Open", A_TAP, false);
    }

    private boolean onWifi() {
        try {
            ConnectivityManager c = ctx.getSystemService(ConnectivityManager.class);
            NetworkCapabilities nc = c.getNetworkCapabilities(c.getActiveNetwork());
            return nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        } catch (Throwable t) {
            return false;
        }
    }

    /** A system value behind the open card changed: rewrite its rows (and re-fit the glass). */
    private void refocus() {
        if (fId < 0 || !started) return;
        buildFocus(fId);
        Core.nativeFocusOpen(fId, fRows);
        focus.body.invalidate();
    }

    private void focusAct(int r) {
        if (fId < 0 || r < 0 || r >= fRows) return;
        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
        int a = fAct[r];
        if (fIntent[r] != null) {
            launch(fIntent[r]); // leaves the shade: the card pours back as the glass lifts
            return;
        }
        if (a == A_TAP) {
            tap(fId);
        } else if (a == A_AUTO) {
            if (Settings.System.canWrite(ctx)) {
                ContentResolver cr = ctx.getContentResolver();
                boolean auto = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, 0) == 1;
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, auto ? 0 : 1);
            } else {
                grantWrite();
            }
        } else if (a >= A_RING) {
            try {
                am.setRingerMode(a - A_RING);
            } catch (Throwable ignored) {
            }
        } else if (a >= A_DND) {
            if (nm.isNotificationPolicyAccessGranted()) {
                int want = a - A_DND;
                if (nm.getCurrentInterruptionFilter() == want) want = NotificationManager.INTERRUPTION_FILTER_ALL;
                nm.setInterruptionFilter(want);
                dnd = want != NotificationManager.INTERRUPTION_FILTER_ALL;
                Core.nativeSetActive(Core.DND, dnd ? 1 : 0, 0);
            } else {
                launch(new Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS));
            }
        } else if (a >= A_EL) {
            tap(a - A_EL);
        }
        refocus();
        kick();
    }

    /** What is printed on the glass, at full card size. Repainted only when a row or state changes. */
    private void drawFocusBody(Canvas c) {
        if (fId < 0 || fTw <= 0) return;
        float tw = fTw, head = o[FB + 11], rh = o[FB + 12];
        float ic = 23 * d, icx = 17 * d + ic, icy = head / 2 + 1 * d;
        boolean art = fId == Core.MEDIA && cover(c, icx - ic, icy - ic, ic * 2, 9 * d);
        if (!art) {
            g.pFill.setColor(fOn && fTint != 0 ? fTint : 0x34FFFFFF);
            c.drawCircle(icx, icy, ic, g.pFill);
        }
        int icol = fOn ? fIconCol : Glass.WHITE;
        if (art) {
            // the cover stands in for the glyph
        } else if (fIcon == Glass.I_SUN) {
            g.icon(c, Glass.I_SUN, icx, icy, ic * 0.92f, icol, 1);
            g.icon(c, Glass.I_RAYS, icx, icy, ic * 1.12f, icol, 1);
        } else {
            g.icon(c, fIcon, icx, icy, ic * 1.12f, icol, 1);
        }
        float tx = icx + ic + 13 * d;
        if (fSub.isEmpty()) {
            g.text(c, fTitle, tx, icy + 6 * d, 17 * d, Glass.MED, Glass.WHITE, 1, Paint.Align.LEFT);
        } else {
            g.text(c, fTitle, tx, icy - 2.5f * d, 17 * d, Glass.MED, Glass.WHITE, 1, Paint.Align.LEFT);
            g.text(c, fSub, tx, icy + 15.5f * d, 13 * d, Glass.REG, Glass.WHITE, 0.62f, Paint.Align.LEFT);
        }
        int hot = (int) o[FB + 7];
        float hl = o[FB + 8];
        for (int i = 0; i < fRows; i++) {
            float t = head + i * rh;
            if (i == hot && hl > 0.02f) {
                g.pFill.setColor(Glass.WHITE);
                g.pFill.setAlpha((int) (46 * hl));
                c.drawRect(0, t, tw, t + rh, g.pFill);
            }
            g.pFill.setColor(0x26FFFFFF);
            c.drawRect(0, t, tw, t + Math.max(1f, 0.6f * d), g.pFill);
            g.text(c, fLabel[i], 20 * d, t + rh / 2 + 5.6f * d, 16 * d, Glass.REG, Glass.WHITE, 1, Paint.Align.LEFT);
            if (fCheck[i]) {
                g.mark(c, 0, tw - 27 * d, t + rh / 2, 15 * d, Glass.BLUE, 1);
            } else if (fIntent[i] != null) {
                g.mark(c, 1, tw - 24 * d, t + rh / 2, 13 * d, Glass.WHITE, 0.38f);
            }
        }
    }

    private void tap(int id) {
        ContentResolver cr = ctx.getContentResolver();
        switch (id) {
            case Core.AIR:
                launch(new Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS));
                break;
            case Core.CELL:
                // The helper switches it (see HelperLink); without one, open system network settings.
                if (air || !HelperLink.data(!cellOn)) {
                    launch(new Intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS));
                    break;
                }
                cellOn = !cellOn;
                Core.nativeSetActive(Core.CELL, cellOn ? 1 : 0, 0);
                main.postDelayed(this::recheck, 1500); // what came of it
                break;
            case Core.WIFI: {
                // A real toggle: allowed for apps that target API 28 or lower.
                boolean ok = false;
                try {
                    if (wifi != null) ok = wifi.setWifiEnabled(!wifi.isWifiEnabled());
                } catch (Throwable ignored) {
                }
                if (!ok) launch(new Intent(Settings.ACTION_WIFI_SETTINGS));
                break;
            }
            case Core.BT: {
                boolean ok = false;
                try {
                    if (bt != null) ok = bt.isEnabled() ? bt.disable() : bt.enable();
                } catch (Throwable ignored) {
                }
                if (!ok) launch(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
                break;
            }
            case Core.MEDIA:
                if (mc != null) {
                    try {
                        PendingIntent pi = mc.getSessionActivity();
                        if (pi != null) {
                            host.open(pi);
                        } else {
                            Intent li = ctx.getPackageManager().getLaunchIntentForPackage(mc.getPackageName());
                            if (li != null) ctx.startActivity(li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                        }
                        Core.nativeClose(0);
                    } catch (Throwable ignored) {
                    }
                } else {
                    launchPkg(Media.MUSIC); // nothing has a session: open the default player
                }
                break;
            case Core.PREV:
                transport(KeyEvent.KEYCODE_MEDIA_PREVIOUS);
                break;
            case Core.PLAY:
                transport(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
                break;
            case Core.NEXT:
                transport(KeyEvent.KEYCODE_MEDIA_NEXT);
                break;
            case Core.FLASH:
                if (torchId != null) {
                    try {
                        cm.setTorchMode(torchId, !torch);
                    } catch (Throwable ignored) {
                    }
                }
                break;
            case Core.ROT:
                if (Settings.System.canWrite(ctx)) {
                    rotLock = !rotLock;
                    Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, rotLock ? 0 : 1);
                    Core.nativeSetActive(Core.ROT, rotLock ? 1 : 0, 0);
                } else {
                    grantWrite();
                }
                break;
            case Core.DND:
                if (nm.isNotificationPolicyAccessGranted()) {
                    dnd = !dnd;
                    nm.setInterruptionFilter(dnd ? NotificationManager.INTERRUPTION_FILTER_PRIORITY
                            : NotificationManager.INTERRUPTION_FILTER_ALL);
                    Core.nativeSetActive(Core.DND, dnd ? 1 : 0, 0);
                } else {
                    launch(new Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS));
                }
                break;
            case Core.BATT:
                launch(new Intent(Intent.ACTION_POWER_USAGE_SUMMARY));
                break;
            case Core.CAM:
                launch(new Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA));
                break;
            case Core.CALC:
                launch(new Intent(ctx, CalcActivity.class));
                break;
            case Core.CLOCK:
                launch(new Intent(ctx, ClockActivity.class).putExtra("tab", 3));
                break;
            case Core.SETT:
                launch(new Intent(Settings.ACTION_SETTINGS));
                break;
            case Core.MIRROR:
                launch(new Intent(Settings.ACTION_CAST_SETTINGS));
                break;
            case Core.POWER:
                if (ShellService.power()) Core.nativeClose(0);
                break;
            case Core.CLEAR:
                Core.nativeClearAll();
                break;
            default:
                break;
        }
    }

    private void grantWrite() {
        launch(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + ctx.getPackageName())));
    }

    private void recheck() {
        if (started) refresh(false);
    }

    private boolean launch(Intent i) {
        try {
            ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            Core.nativeClose(0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean launchPkg(String pkg) {
        Intent i = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
        return i != null && launch(i);
    }

    private void transport(int key) {
        try {
            if (mc != null) {
                MediaController.TransportControls t = mc.getTransportControls();
                if (key == KeyEvent.KEYCODE_MEDIA_NEXT) {
                    t.skipToNext();
                } else if (key == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
                    t.skipToPrevious();
                } else if (playing) {
                    t.pause();
                } else {
                    t.play();
                }
                return;
            }
        } catch (Throwable ignored) {
        }
        // No session anywhere: Play starts the default player (YouTube Music) and shows it.
        if (key == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE && Media.play(ctx) && launchPkg(Media.MUSIC)) return;
        am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, key));
        am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, key));
    }

    private void registerTorch() {
        if (torchReg || cm == null || torchId == null) return;
        try {
            cm.registerTorchCallback(torchCb, main);
            torchReg = true;
        } catch (Throwable ignored) {
        }
    }

    private void slide(int s, float v, boolean end) {
        if (s == 0) {
            if (!canWrite) {
                canWrite = Settings.System.canWrite(ctx);
                if (!canWrite) {
                    if (end) grantWrite();
                    return;
                }
            }
            int b = Math.max(1, Math.round(255 * Core.nativeCurve(0, v)));
            if (b != lastB) {
                lastB = b;
                pendingBright = b;
                U.bg().removeCallbacks(flushSliders);
                U.bg().post(flushSliders);
            }
        } else {
            int idx = Math.round(v * maxVol);
            if (idx != lastVol) {
                lastVol = idx;
                pendingVol = idx;
                U.bg().removeCallbacks(flushSliders);
                U.bg().post(flushSliders);
            }
        }
    }

    private void openNotification(N n) {
        try {
            if (n.pi != null) n.pi.send();
        } catch (Throwable ignored) {
        }
        if (n.autoCancel && n.clearable) ShellNotifications.dismiss(n);
        Core.nativeClose(0);
    }

    // ───────────────────────── system state ─────────────────────────

    private void clock() {
        now.setTime(System.currentTimeMillis());
        time = fTime.format(now);
        date = fDate.format(now);
        Bs bs = Bs.of(java.time.LocalDate.now().toEpochDay());
        if (bs != null) date += " \u00B7 " + Bs.num(bs.day) + " " + Bs.MONTHS[bs.month]; // as on the Lock Screen
    }

    private void battery(Intent i) {
        int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 0);
        int scale = Math.max(1, i.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
        int status = i.getIntExtra(BatteryManager.EXTRA_STATUS, 0);
        int temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
        int pct = Math.round(level * 100f / scale);
        charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL;
        battLevel = pct / 100f;
        battPct = pct + "%";
        battSub = (status == BatteryManager.BATTERY_STATUS_FULL ? "Full" : charging ? "Charging" : "On Battery")
                + "  ·  " + (temp / 10) + "." + (temp % 10) + "°C";
        Core.nativeSetActive(Core.BATT, charging ? 1 : 0, 0);
        if (fId == Core.BATT) refocus();
    }

    private void refresh(boolean instant) {
        int ins = instant ? 1 : 0;
        ContentResolver cr = ctx.getContentResolver();
        air = Settings.Global.getInt(cr, Settings.Global.AIRPLANE_MODE_ON, 0) != 0;
        network();
        cellOn = !air && Settings.Global.getInt(cr, "mobile_data", 1) != 0;
        try {
            wifiOn = wifi.isWifiEnabled();
        } catch (Throwable t) {
            wifiOn = false;
        }
        boolean btOn = false;
        try {
            btOn = bt != null && bt.isEnabled();
        } catch (Throwable ignored) {
        }
        rotLock = Settings.System.getInt(cr, Settings.System.ACCELEROMETER_ROTATION, 1) == 0;
        int filter = nm.getCurrentInterruptionFilter();
        dnd = filter != NotificationManager.INTERRUPTION_FILTER_ALL
                && filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN;
        boolean alarms = filter == NotificationManager.INTERRUPTION_FILTER_ALARMS,
                silence = filter == NotificationManager.INTERRUPTION_FILTER_NONE;
        focus1 = alarms ? "Alarms" : silence ? "Total" : "Do Not";
        focus2 = alarms ? "Only" : silence ? "Silence" : "Disturb";
        Core.nativeSetActive(Core.AIR, air ? 1 : 0, ins);
        Core.nativeSetActive(Core.CELL, cellOn ? 1 : 0, ins);
        Core.nativeSetActive(Core.WIFI, wifiOn ? 1 : 0, ins);
        Core.nativeSetActive(Core.BT, btOn ? 1 : 0, ins);
        Core.nativeSetActive(Core.ROT, rotLock ? 1 : 0, ins);
        Core.nativeSetActive(Core.DND, dnd ? 1 : 0, ins);
        Core.nativeSetActive(Core.FLASH, torch ? 1 : 0, ins);

        int b = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128);
        if (b != lastB) {
            lastB = b;
            Core.nativeSetSlider(0, Core.nativeCurve(1, b / 255f), ins);
        }
        int vol = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        if (vol != lastVol) {
            lastVol = vol;
            Core.nativeSetSlider(1, vol / (float) maxVol, ins);
        }
        refocus();
    }

    /** The name and the strength of the network, from the SIM that is used for data. */
    private void network() {
        carrier = "";
        signal = 0;
        if (air) {
            carrier = "Airplane Mode";
            return;
        }
        try {
            TelephonyManager tm = ctx.getSystemService(TelephonyManager.class);
            int sub = SubscriptionManager.getDefaultDataSubscriptionId();
            if (sub != SubscriptionManager.INVALID_SUBSCRIPTION_ID) tm = tm.createForSubscriptionId(sub);
            carrier = tm.getNetworkOperatorName();
            if (carrier == null || carrier.isEmpty()) {
                carrier = tm.getSimState() == TelephonyManager.SIM_STATE_ABSENT ? "No SIM" : "No Service";
                return;
            }
            SignalStrength ss = tm.getSignalStrength();
            if (ss != null) signal = ss.getLevel();
        } catch (Throwable ignored) {
        }
        g.pText.setTypeface(Glass.MED);
        g.pText.setTextSize(14 * d);
        carrier = fit(carrier, info[2] * 0.5f);
    }

    private void pickSession() {
        MediaController pick = null;
        try {
            pick = Media.pick(msm.getActiveSessions(listenerCn));
        } catch (Throwable ignored) {
        }
        bind(pick);
        media();
    }

    private void bind(MediaController c) {
        if (mc != null && c != null && mc.getSessionToken().equals(c.getSessionToken())) return;
        if (mc != null) {
            try {
                mc.unregisterCallback(mediaCb);
            } catch (Throwable ignored) {
            }
        }
        mc = c;
        cover = null;
        coverGen++;
        if (mc != null) {
            try {
                mc.registerCallback(mediaCb, main);
            } catch (Throwable ignored) {
            }
            loadCover();
        }
    }

    /** Fetches the album art off the main thread; the old one stays up until the new one is here. */
    private void loadCover() {
        final MediaController c = mc;
        if (c == null) return;
        final int gen = ++coverGen, px = Math.round(56 * d);
        new Thread(() -> {
            Bitmap b = Art.cover(c, px);
            main.post(() -> {
                if (gen != coverGen) return;
                cover = b == null ? null : new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                coverPx = px;
                content.invalidate();
                if (fId == Core.MEDIA) refocus();
                kick();
            });
        }, "sheet-cover").start();
    }

    /** The album art in a rounded square. False, drawing nothing, when there is none. */
    private boolean cover(Canvas c, float l, float t, float size, float rad) {
        if (cover == null) return false;
        coverM.setScale(size / coverPx, size / coverPx);
        coverM.postTranslate(l, t);
        cover.setLocalMatrix(coverM);
        pCover.setShader(cover);
        c.drawRoundRect(l, t, l + size, t + size, rad, rad, pCover);
        return true;
    }

    private void media() {
        String t = null, s = null;
        playing = false;
        hasMedia = mc != null;
        if (mc != null) {
            try {
                MediaMetadata md = mc.getMetadata();
                if (md != null) {
                    t = md.getString(MediaMetadata.METADATA_KEY_TITLE);
                    s = md.getString(MediaMetadata.METADATA_KEY_ARTIST);
                    if (s == null) s = md.getString(MediaMetadata.METADATA_KEY_ALBUM);
                }
                PlaybackState ps = mc.getPlaybackState();
                playing = ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
                if (s == null || s.isEmpty()) {
                    PackageManager pm = ctx.getPackageManager();
                    s = String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(mc.getPackageName(), 0)));
                }
            } catch (Throwable ignored) {
            }
        }
        float tw = info[14] * 0.79f, sc = info[5];
        g.pText.setTypeface(Glass.MED);
        g.pText.setTextSize(15 * d * sc);
        mediaTitle = fit(t == null || t.isEmpty() ? "Not Playing" : t, tw);
        g.pText.setTypeface(Glass.REG);
        g.pText.setTextSize(13 * d * sc);
        mediaSub = fit(s == null ? "" : s, tw);
        if (fId == Core.MEDIA) refocus();
    }

    private String fit(String s, float w) {
        return TextUtils.ellipsize(s, g.pText, w, TextUtils.TruncateAt.END).toString();
    }

    // ───────────────────────── notifications ─────────────────────────

    private static String ago(long when) {
        long s = (System.currentTimeMillis() - when) / 1000;
        if (s < 60) return "now";
        if (s < 3600) return (s / 60) + "m";
        if (s < 86400) return (s / 3600) + "h";
        return (s / 86400) + "d";
    }

    private void layoutCard(N n, boolean locked) {
        float tw = info[11] - 62 * d - 14 * d;
        g.pText.setTypeface(Glass.MED);
        g.pText.setTextSize(15.5f * d);
        // The card already names the app above the title: a hidden one is just "New Message" under it.
        boolean hidden = n.hidden(locked);
        n.t1 = fit(hidden ? n.text(locked) : n.title, tw);
        g.pText.setTypeface(Glass.REG);
        g.pText.setTextSize(14 * d);
        String body = hidden ? "" : n.text;
        n.l1 = n.l2 = null;
        n.lines = 0;
        if (!body.isEmpty()) {
            int k = g.pText.breakText(body, true, tw, null);
            if (k >= body.length()) {
                n.l1 = body;
                n.lines = 1;
            } else {
                int sp = body.lastIndexOf(' ', k);
                if (sp > k / 2) k = sp;
                n.l1 = body.substring(0, k).trim();
                n.l2 = fit(body.substring(k).trim(), tw);
                n.lines = 2;
            }
        }
        n.h = (62 + 18 * n.lines) * d;
        n.laid = true;
        n.laidHidden = hidden;
    }

    void rebuild(boolean animate) {
        // Notification Center is not reachable while locked (ShellService.syncLock takes the sheet away,
        // and the Lock Screen's own is ccOnly), but should that ever slip, it slips without content.
        boolean locked = ccOnly || ShellService.lockedDown(ctx);
        nCards = ccOnly ? 0 : ShellNotifications.snapshot(cards, locked);
        boolean missing = false;
        for (int i = 0; i < nCards; i++) {
            N n = cards[i];
            if (!n.laid || n.laidHidden != n.hidden(locked)) layoutCard(n, locked);
            n.ago = ago(n.when);
            if (n.icon == null) {
                n.icon = iconCache.get(n.pkg);
                if (n.icon == null) missing = true;
            }
            ids[i] = n.id;
            hs[i] = n.h;
            flags[i] = n.clearable ? 1 : 0;
        }
        Core.nativeSetCards(nCards, ids, hs, flags, animate ? 1 : 0);
        if (frameNs != 0) {
            // Keep o[] aligned with the updated cards[] immediately (dt=0) so an async
            // notification update never draws a mismatched frame before the next vsync.
            Core.nativeFrame(frameNs, o);
        }
        if (missing && !loadingIcons) loadIcons();
        kick();
    }

    /** App icons are decoded off the UI thread, once, into small capped bitmaps. */
    private void loadIcons() {
        final ArrayList<String> need = new ArrayList<>();
        for (int i = 0; i < nCards; i++) {
            if (cards[i].icon == null && !need.contains(cards[i].pkg)) need.add(cards[i].pkg);
        }
        if (need.isEmpty()) return;
        loadingIcons = true;
        final int sz = Math.round(38 * d);
        new Thread(() -> {
            final Bitmap[] bm = new Bitmap[need.size()];
            PackageManager pm = ctx.getPackageManager();
            for (int i = 0; i < bm.length; i++) {
                try {
                    Drawable dr = pm.getApplicationIcon(need.get(i));
                    Bitmap b = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888);
                    dr.setBounds(0, 0, sz, sz);
                    dr.draw(new Canvas(b));
                    bm[i] = b;
                } catch (Throwable ignored) {
                }
            }
            main.post(() -> {
                loadingIcons = false;
                for (int i = 0; i < bm.length; i++) if (bm[i] != null) iconCache.put(need.get(i), bm[i]);
                for (int i = 0; i < nCards; i++) {
                    if (cards[i] != null && cards[i].icon == null) cards[i].icon = iconCache.get(cards[i].pkg);
                }
                content.invalidate();
            });
        }, "liquid-icons").start();
    }

    // ───────────────────────── drawing ─────────────────────────

    private void drawBackdrop(Canvas c) {
        if (frostA > 0f && frost != null) {
            int fa = (int) (255 * frostA);
            pFrost.setAlpha(fa);
            c.drawBitmap(frost, null, full, pFrost);
            if (fa < 255) {
                pBack.setAlpha(255 - fa);
                c.drawRect(full, pBack);
            }
        } else {
            pBack.setAlpha(255);
            c.drawRect(full, pBack);
        }
    }

    private void drawContent(Canvas c) {
        float page = o[1];
        if (page < 0.999f) {
            c.save();
            c.translate(o[16], o[17]);
            drawNC(c);
            c.restore();
        }
        if (page > 0.001f) {
            c.save();
            c.translate(o[18], o[19]);
            drawCC(c);
            c.restore();
        }
        // Page dots belong to Notification Center and to the way across; Control Center has none.
        float p = Math.max(0, Math.min(1, page)), da = Math.min(1, 2 * (1 - p));
        if (!ccOnly && da > 0.01f) {
            float dy = H - 20 * d;
            g.pFill.setColor(Glass.WHITE);
            g.pFill.setAlpha((int) (da * (70 + 150 * (1 - p))));
            c.drawCircle(W / 2f - 6 * d, dy, 2.6f * d, g.pFill);
            g.pFill.setAlpha((int) (da * (70 + 150 * p)));
            c.drawCircle(W / 2f + 6 * d, dy, 2.6f * d, g.pFill);
        }
        if (o[5] > 0.01f) drawSheen(c, page);
    }

    private void enter(Canvas c, int b) {
        c.save();
        c.translate(o[b] + o[b + 2] / 2, o[b + 1] + o[b + 3] / 2);
        float sc = o[b + 4];
        c.scale(sc, sc);
    }

    /** Round glass toggle: body, chromatic active fill, glyph. */
    private void toggle(Canvas c, int id, int icon, int onBg, int onIcon, float iconK) {
        int b = HDR + id * EL;
        float w = o[b + 2], glow = o[b + 5];
        enter(c, b);
        g.glass(c, g.shape(w, o[b + 3], w / 2), glow, onBg, 1);
        g.icon(c, icon, 0, 0, w * iconK, Glass.mix(Glass.WHITE, onIcon, glow), 1);
        c.restore();
    }

    /** A toggle inside the connectivity pod: flat, since the glass is the pod's. */
    private void dot(Canvas c, int id, int icon, int onBg, float iconK) {
        int b = HDR + id * EL;
        float w = o[b + 2];
        enter(c, b);
        g.pFill.setColor(Glass.mix(0x2EFFFFFF, onBg, o[b + 5]));
        c.drawCircle(0, 0, w / 2, g.pFill);
        g.icon(c, icon, 0, 0, w * iconK, Glass.WHITE, 1);
        c.restore();
    }

    /** A small round button on its own: so little glass shows only by its edge, which is lit twice. */
    private void drop(Canvas c, int id, int icon, float iconK) {
        int b = HDR + id * EL;
        float w = o[b + 2];
        Glass.Shape sh = g.shape(w, w, w / 2);
        enter(c, b);
        g.glass(c, sh, 0, 0, 1);
        g.rim(c, sh, 1);
        g.icon(c, icon, 0, 0, w * iconK, Glass.WHITE, 1);
        c.restore();
    }

    /** A bare glyph that is a button; a soft disc shows under it while it is pressed. */
    private void glyph(Canvas c, int id, int icon, float size, float a) {
        int b = HDR + id * EL;
        float sc = o[b + 4];
        enter(c, b);
        if (sc < 0.995f) {
            g.pFill.setColor(Glass.WHITE);
            g.pFill.setAlpha((int) Math.min(60, (1 - sc) * 900));
            c.drawCircle(0, 0, Math.min(o[b + 2], o[b + 3]) * 0.5f, g.pFill);
        }
        g.icon(c, icon, 0, 0, size, Glass.WHITE, a);
        c.restore();
    }

    private void slider(Canvas c, int id, int s) {
        int b = HDR + id * EL;
        float w = o[b + 2], h = o[b + 3];
        int q = 8 + s * 4;
        float val = o[q], sx = o[q + 1], sy = o[q + 2];
        float pin = o[q + 3] > 0.5f ? h / 2 : -h / 2;
        Glass.Shape sh = g.shape(w, h, w / 2);
        enter(c, b);
        // elastic stretch about the pinned end (computed in Rust, volume preserving)
        c.translate(0, pin);
        c.scale(sx, sy);
        c.translate(0, -pin);
        g.body(c, sh, 1);
        if (val > 0.004f) {
            c.save();
            c.clipRect(-w / 2, h / 2 - val * h, w / 2, h / 2);
            g.tint(c, sh, Glass.PEARL, 0.95f);
            c.restore();
        }
        g.rim(c, sh, 1);
        float iy = h / 2 - w * 0.5f, is = w * 0.46f;
        int col = val * h > w * 0.5f ? s == 0 ? Glass.AMBER : Glass.BLUE : Glass.WHITE;
        if (s == 0) {
            float k = 0.72f + 0.38f * val; // sun grows with brightness
            g.icon(c, Glass.I_SUN, 0, iy, is * k, col, 1);
            g.icon(c, Glass.I_RAYS, 0, iy, is * (0.8f + 0.5f * val), col, 0.35f + 0.65f * val);
        } else {
            float ix = -is * 0.08f;
            g.icon(c, Glass.I_SPK, ix, iy, is, col, 1);
            if (val > 0.005f) g.icon(c, Glass.I_WAVE, ix, iy, is, col, 1);
            if (val > 0.34f) g.icon(c, Glass.I_WAVE + 1, ix, iy, is, col, 1);
            if (val > 0.67f) g.icon(c, Glass.I_WAVE + 2, ix, iy, is, col, 1);
        }
        c.restore();
    }

    private void drawCC(Canvas c) {
        float x0 = info[0], cw = info[2], s = info[5], big = info[14], rad = info[15];
        float ds = d * s;

        // the corners beside the camera, and the status line under it
        drop(c, Core.SETT, Glass.I_GEAR, 0.52f);
        drop(c, Core.POWER, Glass.I_POWER, 0.46f);
        float sy = info[12], x = x0 + 3 * d;
        if (air) {
            g.icon(c, Glass.I_AIR, x + 7 * d, sy, 15 * d, Glass.WHITE, 1);
        } else {
            g.pFill.setColor(Glass.WHITE);
            for (int i = 0; i < 4; i++) {
                float bx = x + i * 4.5f * d;
                g.pFill.setAlpha(i < signal ? 255 : 80);
                c.drawRoundRect(bx, sy + (1.2f - 2.3f * i) * d, bx + 3.1f * d, sy + 5.2f * d, d, d, g.pFill);
            }
        }
        g.text(c, carrier, x + 23 * d, sy + 5 * d, 14 * d, Glass.MED, Glass.WHITE, 1, Paint.Align.LEFT);
        int b = HDR + Core.BATT * EL;
        enter(c, b);
        x = o[b + 2] / 2 - 3 * d;
        g.battery(c, x - 12 * d, 0, 27 * d, battLevel,
                charging ? Glass.GREEN : battLevel <= 0.2f ? Glass.RED : Glass.WHITE, 1);
        g.text(c, battPct, x - 30 * d, 5 * d, 14 * d, Glass.MED, Glass.WHITE, 1, Paint.Align.RIGHT);
        if (wifiOn) g.icon(c, Glass.I_WIFI, x - 45 * d - g.pText.measureText(battPct), -0.5f * d, 16 * d, Glass.WHITE, 1);
        c.restore();

        // connectivity
        b = HDR + Core.POD * EL;
        Glass.Shape card = g.shape(big, big, rad);
        enter(c, b);
        g.glass(c, card, 0, 0, 1);
        c.restore();
        dot(c, Core.AIR, Glass.I_AIR, Glass.ORANGE, 0.52f);
        dot(c, Core.CELL, Glass.I_CELL, Glass.GREEN, 0.56f);
        dot(c, Core.WIFI, Glass.I_WIFI, Glass.BLUE, 0.54f);
        dot(c, Core.BT, Glass.I_BT, Glass.BLUE, 0.56f);

        // now playing
        b = HDR + Core.MEDIA * EL;
        enter(c, b);
        g.glass(c, card, 0, 0, 1);
        float l = -big / 2 + big * 0.105f, t = l, as = big * 0.28f;
        if (!cover(c, l, t, as, as * 0.22f)) {
            g.pFill.setColor(hasMedia ? 0x40FFFFFF : 0x24FFFFFF);
            c.drawRoundRect(l, t, l + as, t + as, as * 0.22f, as * 0.22f, g.pFill);
            g.icon(c, Glass.I_NOTE, l + as / 2, t + as / 2, as * 0.62f, Glass.WHITE, hasMedia ? 0.95f : 0.5f);
        }
        g.text(c, mediaTitle, l, t + as + 20 * ds, 15 * ds, Glass.MED, Glass.WHITE, hasMedia ? 1f : 0.6f, Paint.Align.LEFT);
        g.text(c, mediaSub, l, t + as + 36.5f * ds, 13 * ds, Glass.REG, Glass.WHITE, 0.6f, Paint.Align.LEFT);
        c.restore();
        float ma = hasMedia ? 1f : 0.42f, ms = big * 0.125f;
        glyph(c, Core.PREV, Glass.I_PREV, ms, ma);
        glyph(c, Core.PLAY, playing ? Glass.I_PAUSE : Glass.I_PLAY, ms * 1.15f, ma);
        glyph(c, Core.NEXT, Glass.I_NEXT, ms, ma);

        toggle(c, Core.ROT, Glass.I_ROT, Glass.PEARL, Glass.RED, 0.52f);
        toggle(c, Core.MIRROR, Glass.I_MIRROR, 0, Glass.WHITE, 0.44f);

        // Focus: its name while it is off, white with the name of the mode while it is on
        b = HDR + Core.DND * EL;
        float w = o[b + 2], h = o[b + 3], glow = o[b + 5];
        enter(c, b);
        g.glass(c, g.shape(w, h, h / 2), glow, Glass.PEARL, 1);
        float icx = -w / 2 + h / 2, tx = -w / 2 + h * 0.94f;
        g.pFill.setColor(Glass.mix(0x2EFFFFFF, Glass.INDIGO, glow));
        c.drawCircle(icx, 0, h * 0.33f, g.pFill);
        g.icon(c, Glass.I_MOON, icx, 0, h * 0.36f, Glass.WHITE, 1);
        int ink = Glass.mix(Glass.WHITE, Glass.INK, glow);
        if (dnd) {
            g.text(c, focus1, tx, -3.5f * ds, 15 * ds, Glass.MED, ink, 1, Paint.Align.LEFT);
            g.text(c, focus2, tx, 14 * ds, 15 * ds, Glass.MED, ink, 1, Paint.Align.LEFT);
        } else {
            g.text(c, "Focus", tx, 5.4f * ds, 15 * ds, Glass.MED, ink, 1, Paint.Align.LEFT);
        }
        c.restore();

        slider(c, Core.BRIGHT, 0);
        slider(c, Core.VOL, 1);

        toggle(c, Core.FLASH, Glass.I_FLASH, Glass.PEARL, Glass.BLUE, 0.46f);
        toggle(c, Core.CLOCK, Glass.I_TIMER, 0, Glass.WHITE, 0.48f);
        toggle(c, Core.CALC, Glass.I_CALC, 0, Glass.WHITE, 0.44f);
        toggle(c, Core.CAM, Glass.I_CAM, 0, Glass.WHITE, 0.48f);
    }

    private void drawNC(Canvas c) {
        float cx = W / 2f, empty = o[21];
        g.text(c, date, cx, info[6], 19 * d, Glass.MED, Glass.WHITE, 0.9f, Paint.Align.CENTER);
        g.text(c, time, cx, info[7], 88 * d, Glass.LIGHT, Glass.WHITE, 1, Paint.Align.CENTER);
        g.text(c, "Notification Center", info[10] + 8 * d, info[8], 20 * d, Glass.MED, Glass.WHITE,
                (1 - empty) * 0.96f, Paint.Align.LEFT);

        if (o[22] > 0.5f) {
            int b = HDR + Core.CLEAR * EL;
            float h = o[b + 3];
            enter(c, b);
            g.glass(c, g.shape(o[b + 2], h, h / 2), 0, 0, 1);
            g.text(c, "Clear All", 0, 4.4f * d, 12.5f * d, Glass.MED, Glass.WHITE, 0.95f, Paint.Align.CENTER);
            c.restore();
        }

        float oy = o[17];
        for (int i = 0; i < nCards; i++) {
            int b = CB + i * CS;
            float a = o[b + 4];
            N n = cards[i];
            if (a < 0.01f || n == null) continue;
            float x = o[b], y = o[b + 1], w = o[b + 2], h = o[b + 3];
            if (y + oy > H || y + h + oy < 0) continue; // scrolled off screen
            c.save();
            c.translate(x + w / 2, y + h / 2);
            c.scale(o[b + 5], o[b + 5]);
            Glass.Shape sh = g.shape(w, h, 26 * d);
            g.shadow(c, sh, a);
            g.glass(c, sh, 0, 0, a);
            float l = -w / 2, t = -h / 2;
            if (n.icon != null) {
                g.pBmp.setAlpha((int) (255 * a));
                c.drawBitmap(n.icon, l + 13 * d, t + 13 * d, g.pBmp);
            } else {
                g.pFill.setColor(0x30FFFFFF);
                g.pFill.setAlpha((int) (48 * a));
                c.drawRoundRect(l + 13 * d, t + 13 * d, l + 51 * d, t + 51 * d, 10 * d, 10 * d, g.pFill);
                g.icon(c, Glass.I_BELL, l + 32 * d, t + 32 * d, 22 * d, Glass.WHITE, 0.8f * a);
            }
            float tx = l + 62 * d;
            g.text(c, n.app, tx, t + 25 * d, 12 * d, Glass.MED, Glass.WHITE, 0.58f * a, Paint.Align.LEFT);
            g.text(c, n.ago, w / 2 - 15 * d, t + 25 * d, 12 * d, Glass.REG, Glass.WHITE, 0.5f * a, Paint.Align.RIGHT);
            g.text(c, n.t1, tx, t + 45 * d, 15.5f * d, Glass.MED, Glass.WHITE, a, Paint.Align.LEFT);
            if (n.lines > 0) g.text(c, n.l1, tx, t + 64 * d, 14 * d, Glass.REG, Glass.WHITE, 0.84f * a, Paint.Align.LEFT);
            if (n.lines > 1) g.text(c, n.l2, tx, t + 82 * d, 14 * d, Glass.REG, Glass.WHITE, 0.84f * a, Paint.Align.LEFT);
            c.restore();
        }

        if (empty > 0.01f) {
            float ey = Math.max(info[8] + 120 * d, H * 0.56f);
            g.icon(c, Glass.I_BELL, cx, ey - 44 * d, 44 * d, Glass.WHITE, 0.32f * empty);
            g.text(c, "No Notifications", cx, ey + 8 * d, 20 * d, Glass.MED, Glass.WHITE, 0.6f * empty, Paint.Align.CENTER);
        }
    }

    private void lit(Canvas c, float x, float y, float w, float h, float r, float inten) {
        if (inten < 0.02f) return;
        Paint p = g.pSheen;
        p.setStyle(Paint.Style.FILL);
        p.setAlpha((int) (inten * 56));
        c.drawRoundRect(x, y, x + w, y + h, r, r, p);
        p.setStyle(Paint.Style.STROKE);
        p.setAlpha((int) (inten * 255));
        c.drawRoundRect(x, y, x + w, y + h, r, r, p);
    }

    /** Touch sheen: a soft light that trails the finger and lights up the rims of nearby glass. */
    private void drawSheen(Canvas c, float page) {
        g.m.setTranslate(o[3], o[4]);
        g.sheen.setLocalMatrix(g.m);
        g.pSheen.setShader(g.sheen);
        if (page > 0.5f) {
            float ox = o[18], oy = o[19], rc = info[15];
            for (int id = 0; id < Core.CLEAR; id++) {
                if (id >= Core.AIR && id <= Core.BT || id >= Core.PREV && id <= Core.NEXT) continue; // no glass of their own
                if (id == Core.BATT) continue;
                int b = HDR + id * EL;
                float w = o[b + 2], h = o[b + 3];
                float r = (id == Core.POD || id == Core.MEDIA) ? rc : Math.min(w, h) / 2;
                lit(c, ox + o[b], oy + o[b + 1], w, h, r, o[b + 6]);
            }
        } else {
            float ox = o[16], oy = o[17];
            int b = HDR + Core.CLEAR * EL;
            if (o[22] > 0.5f) lit(c, ox + o[b], oy + o[b + 1], o[b + 2], o[b + 3], o[b + 3] / 2, o[b + 6]);
            for (int i = 0; i < nCards; i++) {
                b = CB + i * CS;
                if (o[b + 4] < 0.01f) continue;
                lit(c, ox + o[b], oy + o[b + 1], o[b + 2], o[b + 3], 26 * d, o[b + 6] * o[b + 4]);
            }
        }
    }
}
