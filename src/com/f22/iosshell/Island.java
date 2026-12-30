package com.f22.iosshell;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Region;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.drawable.Drawable;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.SystemClock;
import android.telecom.Call;
import android.telecom.CallAudioState;
import android.text.format.DateFormat;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowManager;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Date;
import java.util.List;

/** The default music player and which media session speaks for "now playing". */
final class Media {
    /** YouTube Music (ReVanced): what Play starts when nothing has a session. */
    static final String MUSIC = "app.revanced.android.apps.youtube.music";

    /** A playing session wins; with none playing the default player's; otherwise the most recent. */
    static MediaController pick(List<MediaController> l) {
        MediaController first = null, music = null;
        if (l == null) return null;
        for (int i = 0; i < l.size(); i++) {
            MediaController c = l.get(i);
            PlaybackState ps = c.getPlaybackState();
            if (ps != null && ps.getState() == PlaybackState.STATE_PLAYING) return c;
            if (first == null) first = c;
            if (music == null && MUSIC.equals(c.getPackageName())) music = c;
        }
        return music != null ? music : first;
    }

    /** Sends the default player a Play key. False if it is not installed. */
    static boolean play(Context c) {
        try {
            c.getPackageManager().getApplicationInfo(MUSIC, 0);
        } catch (Exception e) {
            return false;
        }
        try {
            for (int act = KeyEvent.ACTION_DOWN; act <= KeyEvent.ACTION_UP; act++) {
                c.sendBroadcast(new Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(MUSIC)
                        .putExtra(Intent.EXTRA_KEY_EVENT, new KeyEvent(act, KeyEvent.KEYCODE_MEDIA_PLAY)));
            }
        } catch (RuntimeException ignored) {
        }
        return true;
    }

    static boolean open(Context c, String pkg) {
        try {
            Intent i = c.getPackageManager().getLaunchIntentForPackage(pkg);
            if (i == null) return false;
            c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private Media() {}
}

/** The seek bar of the Island's and the Lock Screen's player: a wave up to the thumb, a plain line past it. */
final class Squiggle {
    private final float[] ys = new float[160];
    private final Path line = new Path();

    /** 0..1: every song gets its own wave. */
    static float seed(String title) {
        return ((title.hashCode() * 0x9E3779B1) >>> 16) / 65536f;
    }

    /** From l to r with the thumb at x; energy 0 is flat, `held` stretches the thumb. */
    void draw(Canvas c, Paint p, float l, float x, float r, float y, float energy, double clock, float seed,
            boolean held, int ink, int rest, float d) {
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2.6f * d);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setColor(rest);
        if (x < r) c.drawLine(x, y, r, y, p);
        p.setColor(ink);
        float step = 2.5f * d;
        int n = Core.nativeSquiggle(l, x, step, 20 * d, 6.5f * d * energy, (float) (clock % Core.SQUIGGLE_LOOP), seed, ys);
        // Curves through the midpoints, so the samples never show as corners.
        line.rewind();
        line.moveTo(l, y + ys[0]);
        for (int i = 1; i < n - 1; i++) {
            float ax = l + i * step, bx = i + 1 == n - 1 ? x : ax + step;
            line.quadTo(ax, y + ys[i], (ax + bx) / 2, y + (ys[i] + ys[i + 1]) / 2);
        }
        line.lineTo(x, y);
        c.drawPath(line, p);
        p.setStyle(Paint.Style.FILL);
        float th = (held ? 10 : 8) * d;
        c.drawRoundRect(x - 2 * d, y - th, x + 2 * d, y + th, 2 * d, 2 * d, p);
    }
}

/** What the Island draws of a track's artwork, made off the main thread. */
final class Art {
    private static final int EDGE = 24;

    /** The player's icon, the artwork for the pill, and the artwork as the whole card's background. */
    Bitmap icon, thumb, card;
    /** Accent, ink on the accent, shade; see island.rs. */
    final int[] colors = {0xFFE4E4E4, 0xFF202020, 0xFF1C1C1E};

    /** The cover's own two main colours, as light. */
    final int[] light = {0xFFECECEC, 0xFFECECEC};

    /** cardW 0: only what the pill needs. */
    static Art load(Context c, MediaController mc, int iconPx, int thumbPx, int cardW, int cardH) {
        Art a = new Art();
        try {
            android.content.pm.PackageManager pm = c.getPackageManager();
            Drawable dr = pm.getApplicationIcon(mc.getPackageName());
            a.icon = Bitmap.createBitmap(iconPx, iconPx, Bitmap.Config.ARGB_8888);
            dr.setBounds(0, 0, iconPx, iconPx);
            dr.draw(new Canvas(a.icon));
        } catch (Exception ignored) {
        }
        try {
            Bitmap b = source(mc);
            if (b == null) return a;
            a.thumb = crop(b, thumbPx, thumbPx);
            int[] px = new int[EDGE * EDGE];
            crop(b, EDGE, EDGE).getPixels(px, 0, EDGE, 0, 0, EDGE, EDGE);
            Core.nativePalette(px, a.colors);
            Core.nativeCoverLight(px, a.light);
            if (cardW > 0) a.card = shade(crop(b, cardW, cardH), a.colors[2]);
        } catch (RuntimeException ignored) {
        }
        return a;
    }

    /** The part of the cover that a w x h line of text shows, as glass; null without a cover. Not for the main thread. */
    static Bitmap glass(MediaController mc, int w, int h) {
        try {
            Bitmap b = source(mc);
            if (b == null || w <= 0 || h <= 0) return null;
            int tall = Math.max(w, h);
            int[] px = new int[w * tall];
            crop(b, w, tall).getPixels(px, 0, w, 0, 0, w, tall);
            int y = Core.nativeCoverGlass(px, w, h);
            Bitmap out = Bitmap.createBitmap(px, y * w, w, w, h, Bitmap.Config.ARGB_8888);
            out.prepareToDraw();
            return out;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Just the cover, px square, or null when the track has none. Not for the main thread. */
    static Bitmap cover(MediaController mc, int px) {
        try {
            Bitmap b = source(mc);
            return b == null ? null : crop(b, px, px);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Bitmap source(MediaController mc) {
        MediaMetadata m = mc.getMetadata();
        if (m == null) return null;
        Bitmap b = m.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
        if (b == null) b = m.getBitmap(MediaMetadata.METADATA_KEY_ART);
        if (b == null) b = m.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
        // Software canvases (the Island's, and crop's) cannot draw a GPU-backed bitmap: copy those first.
        if (b != null && b.getConfig() == Bitmap.Config.HARDWARE) b = b.copy(Bitmap.Config.ARGB_8888, false);
        return b;
    }

    /** The middle of b, scaled to fill w x h. Halves its way down first, so nothing shimmers. */
    private static Bitmap crop(Bitmap b, int w, int h) {
        while (b.getWidth() >= 2 * w && b.getHeight() >= 2 * h) {
            b = Bitmap.createScaledBitmap(b, b.getWidth() / 2, b.getHeight() / 2, true);
        }
        float k = Math.max(w / (float) b.getWidth(), h / (float) b.getHeight());
        int sw = Math.min(b.getWidth(), Math.round(w / k)), sh = Math.min(b.getHeight(), Math.round(h / k));
        int sx = (b.getWidth() - sw) / 2, sy = (b.getHeight() - sh) / 2;
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        new Canvas(out).drawBitmap(b, new Rect(sx, sy, sx + sw, sy + sh), new Rect(0, 0, w, h), new Paint(Paint.FILTER_BITMAP_FLAG));
        return out;
    }

    /** Darkens the art where the text and the seek bar go, and to black around the camera notch. */
    private static Bitmap shade(Bitmap b, int tint) {
        int w = b.getWidth(), h = b.getHeight();
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.DITHER_FLAG);
        p.setShader(new LinearGradient(0, 0, w, 0, new int[]{U.alpha(tint, 0.78f), U.alpha(tint, 0.56f), U.alpha(tint, 0.16f)},
                new float[]{0, 0.5f, 1}, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        p.setShader(new LinearGradient(0, 0, 0, h, new int[]{0xFF000000, 0xB3000000, 0, 0, U.alpha(tint, 0.84f)},
                new float[]{0, 0.2f, 0.42f, 0.46f, 0.7f}, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        b.setHasAlpha(false);
        return b;
    }
}

/**
 * The Dynamic Island: a black pill around the camera notch that carries whatever is going on in
 * the background (a ringing or ongoing call, a ringing alarm, the timer, the stopwatch, music) and
 * pours open into a card with its controls. A message that arrives opens it for a few seconds too.
 *
 * It is one small software-rendered accessibility overlay, hosted by ShellService: no GPU context,
 * and no window at all while nothing is active, the phone is locked or the screen is sideways.
 * Compact, the window is exactly the pill; it grows to the card only for as long as that is open.
 * The morph is one Rust spring with a liquid surface around it (island.rs); Java draws the frame they return.
 */
final class Island implements Choreographer.FrameCallback {
    static final int NONE = 0, RING = 1, ALARM = 2, CALL = 3, TIMER = 4, WATCH = 5, MUSIC = 6,
            APP_RING = 7, APP_CALL = 8, // the same two, for a call inside another app
            MSG = 9;
    private static final int B_DECLINE = 1, B_ACCEPT = 2, B_MUTE = 3, B_SPEAKER = 4, B_END = 5, B_SNOOZE = 6, B_STOP = 7,
            B_PAUSE = 8, B_CANCEL = 9, B_LAP = 10, B_RUN = 11, B_PREV = 12, B_PLAY = 13, B_NEXT = 14, B_SEEK = 15,
            B_APP_DECLINE = 16, B_APP_ACCEPT = 17, B_APP_END = 18;
    private static final int GREEN = 0xFF30D158, ORANGE = 0xFFFF9F0A, RED = 0xFFFF453A, GRAY = 0xFF8E8E93, WHITE = 0xFFFFFFFF;
    /** Spring position at which the pill has drawn back into the notch. */
    private static final float HIDDEN = -0.6f;
    private static final long PAUSE_LINGER_MS = 6000, AUTO_CLOSE_MS = 7000, MSG_MS = 5500;

    private static Island inst;

    /** Something the Island shows may have changed. Main thread; cheap when nothing did. */
    static void sync() {
        Island i = inst;
        if (i != null) i.update();
    }

    /** Announces a message, in place of the one before it. Whatever rings goes first. */
    static void message(Messages.M m) {
        Island i = inst;
        if (i == null) return;
        boolean again = i.kind == MSG && i.attached && i.target != HIDDEN; // open, or only just closing
        i.note = m;
        i.noteDone = false;
        i.fresh = 0;
        if (i.want() != MSG) {
            i.note = null;
            return;
        }
        if (!again) {
            i.update();
            return;
        }
        i.layout();
        i.size(true);
        i.expand();
    }

    /** True when an unlocked, upright phone would show calls and alarms here instead of full screen. */
    /** Something of it is on screen: what is sampled in the middle of the status bar is the Island itself. */
    static boolean shown() {
        Island i = inst;
        return i != null && i.attached;
    }

    static boolean available() {
        Island i = inst;
        return i != null && i.W < i.H && !i.svc.islandBlocked();
    }

    /** Where one side of the status bar stands, from that side of the screen; rest is where without an Island. */
    static float earX(int side, float rest) {
        Island i = inst;
        if (i == null || !i.attached && !i.bowing()) return rest;
        float x = i.ears[side == Core.SIDE_NC ? 0 : 1];
        return i.attached || i.card ? i.attached ? x : rest : rest + (x - rest) * i.bow;
    }

    static float earAlpha() {
        Island i = inst;
        if (i != null && i.bowing() && i.card) return 1 - i.bow;
        return i == null || !i.attached ? 1 : i.ears[2];
    }

    static float earScale() {
        Island i = inst;
        return i == null || !i.attached ? 1 : i.ears[3];
    }

    /** The card is open, or on its way: the status bar is drawn here, and not by its own strips. */
    static boolean covering() {
        Island i = inst;
        return i != null && i.attached && i.big && i.ours;
    }

    // ───────────────────────── the call screen ─────────────────────────

    /** What the call screen has to know of where it comes from: {left, top, right, bottom, radius}, then the middle of the picture on the card, or 0. */
    static final int NEST = 7;
    /** Longer than a hand-over ever takes: then something went wrong, and the Island goes on by itself. */
    private static final int HAND_MS = 1600;

    /** The Island's shape is the call screen's now, or about to be: until that is settled nothing here changes. */
    private boolean handing;
    /** What was in it, or will be: a call's pill or its card, or NONE. */
    private int guest;
    private boolean card;
    private final Runnable lost = this::lost;

    private void lost() {
        handing = false;
        if (attached && open() && !banner()) main.postDelayed(autoClose, AUTO_CLOSE_MS);
        update();
    }

    /** How far the status bar has made room for the pill that is on its way, 0..1. */
    private float bow;

    private boolean bowing() {
        return handing && !attached && bow > 0;
    }

    /** The call screen, closing, is this near to being the Island. */
    static void bow(float near) {
        Island i = inst;
        near = U.clamp(near, 0, 1);
        if (i == null || !i.handing || i.guest == NONE || Math.abs(near - i.bow) < 0.004f) return;
        i.bow = near;
        i.svc.redrawBar();
    }

    private void hold(int kind, boolean open) {
        handing = true;
        bow = 0;
        guest = kind == RING || kind == CALL ? kind : NONE;
        card = open;
        main.removeCallbacks(autoClose);
        main.removeCallbacks(lost);
        main.postDelayed(lost, HAND_MS);
    }

    private void nest(float[] at) {
        System.arraycopy(f, 0, at, 0, 5);
        at[5] = card ? geo[0] - geo[4] / 2 + (EDGE + 22) * d : 0;
        at[6] = card ? geo[6] + geo[5] / 2 : 0;
    }

    /** The notch, with nothing in it. */
    private void bare(float[] at) {
        float n = cutR > cutL ? cutR - cutL : 90 * d, x = cutR > cutL ? (cutL + cutR) / 2f : W / 2f, h = Math.max(cutB, 28 * d);
        at[0] = x - n / 2;
        at[1] = 0;
        at[2] = x + n / 2;
        at[3] = h;
        at[4] = Math.min(h, n) / 2;
        at[5] = at[6] = 0;
    }

    /**
     * The call screen is about to open: it begins as exactly what is here, which stays until it is
     * {@link #handed}. False if there is no Island to come out of.
     */
    static boolean lend(float[] at) {
        Island i = inst;
        if (i == null || i.W >= i.H || i.svc.islandBlocked()) return false;
        boolean call = i.attached && (i.kind == RING || i.kind == CALL);
        i.hold(call ? i.kind : NONE, call && i.sp[0] > 0.5f);
        if (call) {
            if (!i.animating) Core.nativeIsland(i.sp, i.sp[0], 0, i.geo, i.f);
            i.nest(at);
        } else {
            i.bare(at);
        }
        return true;
    }

    /** The call screen has been drawn over it: gone at once, and nobody sees it. */
    static void handed() {
        Island i = inst;
        if (i == null || !i.handing) return;
        i.main.removeCallbacks(i.lost);
        i.handing = false;
        if (i.attached && (i.kind == RING || i.kind == CALL)) {
            i.detach();
            i.svc.redrawBar();
        }
        i.update();
    }

    /** Where the call screen has to go, now that it closes: the pill or the card it will be, or the notch if the call is over. */
    static boolean borrow(float[] at) {
        Island i = inst;
        if (i == null || i.W >= i.H || i.svc.islandBlocked()) return false;
        int k = CallService.ringing() != null ? RING : CallService.ongoing() ? CALL : NONE;
        if (k == NONE) {
            i.bare(at);
            return true;
        }
        if (i.attached) i.detach();
        i.hold(k, k == RING);
        i.kind = k;
        i.settle();
        i.nest(at);
        i.out[0] = 1;
        i.out[1] = 0;
        i.ears(0);
        i.kind = NONE;
        return true;
    }

    /** Springs and frame of what is about to be there, at rest. */
    private void settle() {
        layout();
        sp[0] = sp[2] = card ? 1 : 0;
        sp[1] = sp[3] = 0;
        Core.nativeIsland(sp, sp[0], 0, geo, f);
    }

    /** The call screen has shrunk to what {@link #borrow} said: this is what is there from now on. */
    static void landed() {
        Island i = inst;
        if (i == null || !i.handing) return;
        i.main.removeCallbacks(i.lost);
        i.handing = false;
        int k = i.want();
        if (k == i.guest && k != NONE && !i.attached) {
            i.kind = k;
            i.settle();
            i.target = i.card ? 1 : 0;
            i.out[0] = i.card ? 0 : 1;
            i.out[1] = 0;
            i.ears(0);
            i.attach();
            if (i.card) {
                i.size(true);
                i.opened = SystemClock.uptimeMillis();
            }
            i.svc.redrawBar();
        }
        i.update();
    }

    /** What the Island had in it, or will have, for the shape that has taken its place. In screen coordinates. */
    static void ghost(Canvas c, float al, boolean face) {
        Island i = inst;
        if (i == null || i.guest == NONE || al < 0.02f) return;
        int k = i.kind;
        boolean l = i.live;
        float g = i.goal;
        i.kind = i.guest;
        i.view.faceless = !face;
        if (i.card) i.view.expanded(c, al);
        else i.view.compact(c, al);
        i.view.faceless = false;
        i.kind = k;
        i.live = l;
        i.goal = g;
    }

    static void create(ShellService s, WindowManager wm) {
        inst = new Island(s, wm);
    }

    static void destroy() {
        Island i = inst;
        inst = null;
        if (i != null) i.close();
    }

    static void configure(int w, int h, int cutL, int cutR, int cutB, int sb, float d) {
        Island i = inst;
        if (i == null) return;
        i.W = w;
        i.H = h;
        i.cutL = cutL;
        i.cutR = cutR;
        i.cutB = cutB;
        i.sb = sb;
        if (i.d != d) i.view.shadow(d);
        i.d = d;
        if (i.kind != NONE) i.layout();
        i.update();
    }

    private final ShellService svc;
    private final WindowManager wm;
    private final Handler main;
    private final V view;
    private WindowManager.LayoutParams lp;
    /** animating: the morph spring moves. framing: a frame callback is due, for that or for what is live. */
    private boolean attached, big, animating, framing;
    private int kind, W, H, cutL, cutR, cutB, sb;
    private float d, target;
    private long last, opened;
    /** {p, velocity} of the height, then of the width; geo and f as island.rs documents them. */
    private final float[] sp = new float[4], geo = new float[8], was = new float[8], f = new float[8], bars = new float[5];

    // the liquid surface: see nativeLiquid
    private final float[] pool = new float[Core.LIQUID], touch = new float[5], edge = new float[Core.OUTLINE];
    /** wet: the surface moves, edge is its outline. landing: the spring is there, the surface not quite. */
    private boolean wet, landing;
    /** The clock and battery are still on their way in or out. */
    private boolean fading;

    // the status bar's clock and battery, either side: see nativeEars
    private final float[] out = {1, 0}, room = new float[6], ears = {0, 0, 1, 1};
    /**
     * ours: the big window draws them, the strips do not. It takes them over once the opening card has
     * made them disappear, and gives them back when all is still again. Three windows cannot change
     * within one frame, so while giving, for HANDOVER_MS, both draw them, in exactly the same place.
     */
    private boolean ours, giving;
    /** The highest card since the window became big. */
    private float tall;
    private static final int HANDOVER_MS = 45;
    private final Runnable land = this::land;

    /** The message on show; done once its card is closing. */
    private Messages.M note;
    private boolean noteDone;

    // music
    private MediaSessionManager msm;
    private final ComponentName listener;
    private boolean listening;
    private long lastListen, pausedAt;
    private MediaController mc;
    private boolean playing;
    private String title = "", artist = "";
    private long duration;
    /** The session's last word on where it is, so that no frame has to ask it across processes. */
    private long basePos, baseTime;
    private float speed;
    private boolean rolling;
    private Art art = new Art();
    private int artGen;
    /** The open card's artwork is being made. */
    private boolean loading;
    /** The artwork filling the open card, the one it fades in over, and how far it has. */
    private Bitmap bg, bgOld;
    private float fade = 1;
    /** How far a message that has just come has arrived on the card, 0..1. */
    private float fresh = 1;

    // what moves on its own inside the Island: the equalizer or the wavy seek bar
    /** Seconds of movement so far, and how lively it is now (0 flat .. 1) and is heading to be. */
    private double clock;
    private float energy, goal;
    /** 0..1, from the title: every song gets its own wave. */
    private float seed;
    /** One is on show, as of the last full draw; where, in view pixels. */
    private boolean live, odd;
    private final Rect liveR = new Rect();

    private Island(ShellService s, WindowManager wm) {
        svc = s;
        this.wm = wm;
        main = new Handler(s.getMainLooper());
        U.ensure(s);
        Ui.init();
        G.init(s);
        Chrono.load(s);
        listener = new ComponentName(s, ShellNotifications.class);
        msm = s.getSystemService(MediaSessionManager.class);
        view = new V(s);
        listen();
    }

    private void close() {
        main.removeCallbacksAndMessages(null);
        detach();
        try {
            msm.removeOnActiveSessionsChangedListener(sessions);
        } catch (RuntimeException ignored) {
        }
        bind(null);
    }

    // ───────────────────────── what to show ─────────────────────────

    private boolean open() {
        return target == 1;
    }

    private int want() {
        return want(true);
    }

    /** closing: a message still counts while its card is on the way back into the pill. */
    private int want(boolean closing) {
        if (svc.islandBlocked() || W >= H) return NONE;
        if (CallService.ringing() != null && !InCallActivity.visible) return RING;
        AppCalls.C app = AppCalls.ringing();
        if (app != null && !AppCallActivity.visible && AppCalls.away(app, svc.front())) return APP_RING;
        if (RingService.inst != null && !AlarmActivity.showing) return ALARM;
        // On its way back into a pill that will be something else's: that takes over once it is there.
        if (note != null && (!noteDone || closing && kind == MSG && (animating || landing) && target == 0)) return MSG;
        if (CallService.ongoing() && !InCallActivity.visible) return CALL;
        app = AppCalls.ongoing();
        if (app != null && !AppCallActivity.visible && AppCalls.away(app, svc.front())) return APP_CALL;
        if (!ClockActivity.visible) {
            if (Chrono.tmState == Chrono.PAUSED || Chrono.tmState == Chrono.RUNNING && Chrono.tmRemaining() > 0) return TIMER;
            if (Chrono.swRunning || kind == WATCH && open() && Chrono.swActive()) return WATCH;
        }
        if (mc != null && !mc.getPackageName().equals(svc.front())) {
            if (playing || kind == MUSIC && open() || SystemClock.uptimeMillis() - pausedAt < PAUSE_LINGER_MS) return MUSIC;
        }
        return NONE;
    }

    private final Runnable updater = this::update;

    private void update() {
        if (handing) return;
        if (!listening && SystemClock.uptimeMillis() - lastListen > 5000) listen();
        int want = want();
        if (want == NONE) {
            if (svc.islandBlocked() || W >= H) fallback();
            if (attached && target != HIDDEN) {
                if (svc.islandBlocked()) {
                    detach(); // no frames arrive behind a dark panel: go at once
                } else if (open() || animating || landing) {
                    // Back into the pill first; doFrame() takes it on from there.
                    main.removeCallbacks(autoClose);
                    if (open()) {
                        target = 0;
                        kick();
                    }
                } else {
                    target = HIDDEN;
                    kick();
                    svc.redrawBar();
                }
            }
            return;
        }
        if (want != kind || !attached || target == HIDDEN) {
            if (want != MSG) note = null; // something louder came, or it is over
            kind = want;
            layout();
            if (attached && big) size(true); // the card may be taller than the one before
            if (!attached) {
                // A message has news: it comes out of the notch already on its way.
                sp[0] = sp[2] = kind == MSG ? -0.2f : HIDDEN;
                sp[1] = sp[3] = kind == MSG ? 6 : 0;
                Core.nativeIsland(sp, sp[0], 0, geo, f);
                out[0] = 1;
                out[1] = 0;
                ears(0);
                attach();
            }
            // A call, an alarm or a message announces itself; everything else starts as the pill.
            target = 0;
            if (banner() || kind == MSG) expand();
            kick();
            svc.redrawBar();
        }
        view.invalidate();
        main.removeCallbacks(tick);
        main.postDelayed(tick, 100);
    }

    /** Locked or sideways there is no Island: what rings, and a call behind the keyguard, go full screen. */
    private void fallback() {
        if (!svc.interactive()) return;
        boolean ring = CallService.ringing() != null;
        if (CallService.current() != null && !InCallActivity.visible && (ring || CallService.ongoing() && svc.keyguard())) {
            CallService.show(svc);
        } else if (AppCalls.ringing() != null && !AppCallActivity.visible && svc.keyguard()) {
            AppCalls.show(svc);
        } else if (RingService.inst != null && !AlarmActivity.showing) {
            start(new Intent(svc, AlarmActivity.class));
        }
    }

    /** What announces itself with the open card, and keeps it open. */
    private boolean banner() {
        return kind == RING || kind == APP_RING || kind == ALARM;
    }

    /**
     * The card with one row in it, in dp: how high it is, the room left on every side of the round things
     * at its ends (22 in radius), and where its text begins. So high that a line of text next to the
     * middle just clears the notch.
     */
    private static final int ROW = 92, EDGE = ROW / 2 - 22, TEXT = EDGE + 44 + 13, CORNER = 40;

    /** Compact pill and expanded card for the current activity. */
    private void layout() {
        System.arraycopy(geo, 0, was, 0, geo.length);
        float notch = cutR > cutL ? cutR - cutL : 0;
        float side = (kind == MUSIC ? 36 : kind == CALL || kind == APP_CALL ? 60 : kind == RING || kind == APP_RING ? 44 : 54) * d;
        float ch = notch > 0 ? Math.max(cutB + 2 * d, 30 * d) - 2 * d : 30 * d;
        float ctop = notch > 0 ? 2 * d : Math.max(2 * d, (sb - ch) / 2);
        geo[0] = notch > 0 ? (cutL + cutR) / 2f : W / 2f;
        geo[1] = Math.max(notch, ch * 0.5f) + 2 * side;
        geo[2] = ch;
        geo[3] = ctop;
        geo[4] = Math.min(W - 16 * d, 420 * d);
        geo[5] = (kind == MUSIC ? 147 : ROW) * d;
        geo[6] = ctop;
        geo[7] = CORNER * d;
        if (kind == MSG) fit();
        // Open already: from the card that was there it grows, or shrinks, into this one.
        if (attached && big) Core.nativeReshape(sp, was, geo);
    }

    /** A message's picture (the bitmap is made for it), larger than the other cards' round things, and its text. */
    static final int FACE = 50, FACE_EDGE = (ROW - FACE) / 2, FACE_TEXT = FACE_EDGE + FACE + 14, LINE = 20;
    private static final float NAME_SP = 18.5f, BODY_SP = 16;

    /** Breaks the message into lines over the whole width of the card, which gets as high as they need. */
    private void fit() {
        float most = geo[4] - (FACE_TEXT + EDGE + 2) * d;
        Ui.font(BODY_SP, U.regular, WHITE);
        String s = note.text;
        note.n = 0;
        while (note.n < note.lines.length) {
            int k = note.n == note.lines.length - 1 ? s.length() : Ui.tp.breakText(s, true, most, null);
            if (k < s.length()) {
                int sp = s.lastIndexOf(' ', k);
                if (sp > k / 2) k = sp;
                else if (k > 0 && Character.isHighSurrogate(s.charAt(k - 1))) k--;
            }
            String line = s.substring(0, k).trim();
            note.lines[note.n++] = line;
            s = s.substring(k).trim();
            if (s.isEmpty() || k == 0) break;
        }
        geo[5] = (ROW + (LINE - 1) * (note.n - 1)) * d;
        geo[7] = Math.min(geo[5] / 2, (CORNER + 6) * d);
    }

    // ───────────────────────── window ─────────────────────────

    private void attach() {
        lp = svc.base(1, 1, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.setTitle("LiquidIsland");
        big = false;
        measure();
        try {
            wm.addView(view, lp);
            attached = true;
        } catch (RuntimeException ignored) {
        }
    }

    private void detach() {
        main.removeCallbacks(tick);
        main.removeCallbacks(autoClose);
        if (framing) Choreographer.getInstance().removeFrameCallback(this);
        main.removeCallbacks(land);
        animating = framing = live = wet = landing = fading = ours = giving = false;
        tall = 0;
        java.util.Arrays.fill(pool, 0);
        touch[4] = 0;
        dropCard();
        if (attached) {
            attached = false;
            try {
                wm.removeViewImmediate(view);
            } catch (RuntimeException ignored) {
            }
        }
        kind = NONE;
        note = null;
        target = 0;
        svc.redrawBar();
    }

    /** Room around the pill, in dp, for its surface to move in. */
    private static final int SPILL = 5;

    /**
     * The window is as tall as the pill, or (big) as the card plus room for its shadow and the spring's
     * overshoot. It is always as wide as the card, though: a window that changes its width moves, and the
     * system moves it before there is a picture to go with it, so the pill would jump aside and slide back.
     * Beside the pill it lets touches through ({@link #touchable}); where it cannot, it has to be narrow.
     */
    private void measure() {
        float m = 16 * d;
        // Even, like the screen: both sizes are centred on the same pixel, and nothing jumps between them.
        lp.width = 2 * Math.round(big || REGION != null ? Math.min(W - 16 * d, 420 * d) / 2 + m : geo[1] / 2 + SPILL * d);
        tall = big ? Math.max(tall, geo[5]) : 0; // a card that shrinks into another still needs its room
        lp.height = Math.round(big ? geo[6] + tall + 28 * d : geo[3] + geo[2] + SPILL * d);
        lp.x = Math.round(geo[0] - W / 2f);
        lp.y = 0;
        if (big) lp.flags |= WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
        else lp.flags &= ~WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
    }

    /** ViewTreeObserver's way to say what part of a window takes touches; not public before Android 14. Null without. */
    private static final Method REGION;
    private static Class<?> regionListener;
    private static Method regionMode;
    private static Field regionField;

    static {
        Method m = null;
        try {
            regionListener = Class.forName("android.view.ViewTreeObserver$OnComputeInternalInsetsListener");
            Class<?> info = Class.forName("android.view.ViewTreeObserver$InternalInsetsInfo");
            regionMode = info.getMethod("setTouchableInsets", int.class);
            regionField = info.getField("touchableRegion");
            m = ViewTreeObserver.class.getMethod("addOnComputeInternalInsetsListener", regionListener);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
        REGION = m;
    }

    /** Asked with every layout and drawing of the window: the card takes touches when open, else the pill. */
    private Object touchable(Object proxy, Method m, Object[] args) throws ReflectiveOperationException {
        if (m.getDeclaringClass() == Object.class) {
            return m.getName().equals("equals") ? proxy == args[0] : m.getName().equals("hashCode") ? (Object) System.identityHashCode(proxy) : "island";
        }
        float x = view.getWidth() / 2f, half = open() ? geo[4] / 2 + 8 * d : geo[1] / 2 + SPILL * d;
        Region g = (Region) regionField.get(args[0]);
        g.set(Math.round(x - half), 0, Math.round(x + half), open() ? Math.round(geo[6] + geo[5] + 8 * d) : view.getHeight());
        regionMode.invoke(args[0], 3); // TOUCHABLE_INSETS_REGION
        return null;
    }

    private void size(boolean large) {
        big = large;
        if (!large) dropCard();
        else if (kind == MUSIC && bg == null && !loading) loadArt();
        if (lp == null) return;
        measure();
        if (attached) {
            try {
                wm.updateViewLayout(view, lp);
            } catch (RuntimeException ignored) {
            }
        }
        svc.redrawBar();
    }

    private void expand() {
        if (!big) size(true);
        else if (kind == MUSIC && bg == null && !loading) loadArt(); // the card was open for something else
        target = 1;
        opened = SystemClock.uptimeMillis();
        main.removeCallbacks(autoClose);
        if (!banner()) main.postDelayed(autoClose, kind == MSG ? MSG_MS : AUTO_CLOSE_MS);
        kick();
    }

    private void collapse() {
        main.removeCallbacks(autoClose);
        if (target != 1) return;
        if (kind == MSG) noteDone = true;
        target = 0;
        kick();
    }

    private final Runnable autoClose = this::collapse;

    private void kick() {
        landing = giving = false;
        main.removeCallbacks(land);
        if (animating || !attached) return;
        animating = true;
        frames();
    }

    /** Steps the clock and battery; the frame (f) is known. True while they fade by themselves. */
    private boolean ears(float dt) {
        float l = ears[0], r = ears[1], al = ears[2];
        room[0] = f[0];
        room[1] = W - f[2];
        room[2] = svc.rest(Core.SIDE_NC);
        room[3] = svc.rest(Core.SIDE_CC);
        room[4] = 26 * d;
        room[5] = 38 * d;
        boolean more = Core.nativeEars(out, target == 1 ? 0 : 1, dt, room, ears);
        if (target == 1 && big && ears[2] < 0.01f) ours = true;
        if (!ours && (Math.abs(ears[0] - l) > 0.05f || Math.abs(ears[1] - r) > 0.05f || ears[2] != al)
                || ours && al >= 0.01f && target == 1) svc.redrawBar();
        return more;
    }

    /** The surface was touched, or let go. */
    private void stir() {
        if (!attached) return;
        if (!wet) {
            // Should it be drawn before its first frame, it needs an outline.
            if (!animating) Core.nativeIsland(sp, sp[0], 0, geo, f);
            Core.nativeLiquid(pool, f, touch, 0, d, 0, edge);
            wet = true;
        }
        frames();
    }

    private void frames() {
        if (framing || !attached) return;
        framing = true;
        last = 0;
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    public void doFrame(long t) {
        framing = false;
        if (!attached) return;
        float dt = last == 0 ? 1 / 90f : Math.min((t - last) * 1e-9f, 0.1f);
        last = t;
        boolean full = animating || wet || fading;
        if (full) {
            float step = Math.min(dt, 1 / 30f);
            if (!animating) {
                Core.nativeIsland(sp, sp[0], 0, geo, f);
            } else if (Core.nativeIsland(sp, target, step, geo, f) == 0) {
                animating = false;
                landing = true;
            } else if (target == 0 && sp[0] < 0.08f && want(false) == NONE) {
                target = HIDDEN; // squeezed into a pill with nothing to show: on into the notch, in one move
                svc.redrawBar();
            }
            wet = Core.nativeLiquid(pool, f, touch, (big ? 10 : SPILL * 0.7f) * d, d, step, edge) != 0;
            fading = ears(step);
        }
        boolean more = animating || wet || fading;
        if (fresh < 1) {
            fresh = Math.min(1, fresh + dt / 0.42f);
            full = more = true;
        }
        if (fade < 1) {
            fade = Math.min(1, fade + dt / 0.2f);
            if (fade == 1) bgOld = null;
            full = more = true;
        }
        if (live) {
            if (energy != goal) {
                energy += (goal - energy) * (1 - (float) Math.exp(-7 * dt));
                if (Math.abs(goal - energy) < 0.004f) energy = goal;
                full = true;
            }
            clock = energy > 0 ? clock + dt : 0; // flat shows no phase: start over, small and exact
            more |= energy > 0 || goal > 0;
        }
        // The rest of the Island stands still, so only a small patch is repainted: every frame in the
        // card, which soon closes; every other one in the pill, which may be up for hours, and where
        // presenting a frame costs far more than drawing its few bars.
        if (full) view.invalidate();
        else if (live && (open() || (odd = !odd))) view.invalidate(liveR);
        if (more) {
            framing = true;
            Choreographer.getInstance().postFrameCallback(this);
        }
        // Closing, the window only shrinks to the pill once what still sways fits into it.
        if (!landing || giving || target != 1 && big && fading
                || target == 0 && big && wet && Math.max(edge[0], edge[1]) > (SPILL - 2) * d) return;
        if (big && ours && target != 1) { // the strips first take the clock and battery back
            ours = false;
            giving = true;
            svc.redrawBar();
            main.postDelayed(land, HANDOVER_MS);
            return;
        }
        land();
    }

    /** The spring has come to rest: the window follows. */
    private void land() {
        giving = false;
        if (!landing || !attached) return;
        landing = false;
        if (target == HIDDEN) {
            detach();
            // Whatever asked for the Island while it was drawing back gets it now.
            main.post(updater);
        } else if (target == 0) {
            if (big) size(false);
            update(); // a paused stopwatch or stopped music only lingers while the card is open
        }
    }

    /** Low-rate redraws for what only changes now and then: the clocks and readings. */
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!attached) return;
            if (want() != kind) {
                update(); // re-arms this tick if there is still something to show
                return;
            }
            long every;
            switch (kind) {
                case MUSIC: every = 500; break;
                case WATCH: every = open() ? 50 : 250; break;
                case TIMER: every = 250; break;
                case MSG: every = 500; break;
                default: every = 100; break;
            }
            if (!animating) view.invalidate();
            main.postDelayed(this, every);
        }
    };

    // ───────────────────────── music ─────────────────────────

    private final MediaSessionManager.OnActiveSessionsChangedListener sessions = l -> {
        bind(Media.pick(l));
        update();
    };

    private final MediaController.Callback mediaCb = new MediaController.Callback() {
        @Override
        public void onPlaybackStateChanged(PlaybackState s) {
            boolean was = playing;
            read(s);
            if (was != playing) {
                // Another app may have taken over: re-pick before deciding what to show.
                try {
                    bind(Media.pick(msm.getActiveSessions(listener)));
                } catch (RuntimeException ignored) {
                }
            }
            update();
        }

        @Override
        public void onMetadataChanged(MediaMetadata m) {
            read(m);
            loadArt();
            view.invalidate();
        }

        @Override
        public void onSessionDestroyed() {
            bind(null);
            update();
        }
    };

    /** Needs the notification listener grant; retried from update() until it is there. */
    private void listen() {
        lastListen = SystemClock.uptimeMillis();
        try {
            msm.addOnActiveSessionsChangedListener(sessions, listener, main);
            listening = true;
            bind(Media.pick(msm.getActiveSessions(listener)));
        } catch (RuntimeException e) {
            listening = false;
        }
    }

    private void bind(MediaController c) {
        if (mc != null && c != null && mc.getSessionToken().equals(c.getSessionToken())) return; // its callbacks keep us current
        if (mc != null) {
            try {
                mc.unregisterCallback(mediaCb);
            } catch (RuntimeException ignored) {
            }
        }
        mc = c;
        playing = rolling = false;
        basePos = duration = 0;
        title = artist = "";
        artGen++;
        art = new Art();
        if (c != null) {
            try {
                c.registerCallback(mediaCb, main);
                read(c.getPlaybackState());
                read(c.getMetadata());
            } catch (RuntimeException ignored) {
            }
            loadArt();
        }
    }

    private static String str(MediaMetadata m, String a, String b) {
        CharSequence s = m.getText(a);
        if (s == null || s.length() == 0) s = m.getText(b);
        return s == null ? "" : s.toString();
    }

    private void read(PlaybackState ps) {
        int st = ps == null ? PlaybackState.STATE_NONE : ps.getState();
        boolean now = st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING;
        if (playing && !now) {
            pausedAt = SystemClock.uptimeMillis();
            main.removeCallbacks(updater);
            main.postDelayed(updater, PAUSE_LINGER_MS + 100);
        }
        playing = now;
        rolling = st == PlaybackState.STATE_PLAYING;
        basePos = ps == null ? 0 : ps.getPosition();
        baseTime = ps == null ? 0 : ps.getLastPositionUpdateTime();
        speed = ps == null ? 0 : ps.getPlaybackSpeed();
        LockPlayer.heard(mc, st);
    }

    private void read(MediaMetadata m) {
        if (m == null) return;
        title = str(m, MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
        artist = str(m, MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE);
        duration = m.getLong(MediaMetadata.METADATA_KEY_DURATION);
        seed = Squiggle.seed(title);
    }

    /** Fetches the current track's artwork; at the card's size only while the card is open. */
    private void loadArt() {
        final MediaController c = mc;
        if (c == null) return;
        final int gen = ++artGen;
        final boolean card = kind == MUSIC && (big || touch[4] != 0);
        // Larger than the card by what the springs and the surface add to it: scaling it in every frame is slow.
        final int w = card ? 2 * Math.round(geo[4] / 2 + 11 * d) : 0, h = card ? (int) Math.ceil(geo[5] + 14 * d) : 0;
        loading = card;
        new Thread(() -> {
            Art a = Art.load(svc, c, Math.round(18 * d), Math.round(21 * d), w, h);
            main.post(() -> {
                if (gen != artGen) return;
                art = a;
                loading = false;
                if (card && (big || touch[4] != 0)) {
                    bgOld = fade > 0.5f ? bg : bgOld;
                    bg = a.card;
                    // Only just opening, it appears with the card: there is nothing yet to fade over.
                    fade = bgOld == null && sp[0] < 0.6f ? 1 : 0;
                    frames();
                }
                a.card = null; // only bg holds it, and only until the card closes
                view.invalidate();
            });
        }, "island-art").start();
    }

    private void dropCard() {
        bg = bgOld = null;
        fade = 1;
    }

    private long position() {
        long p = basePos;
        if (rolling) p += (long) ((SystemClock.elapsedRealtime() - baseTime) * speed);
        return Math.max(0, duration > 0 ? Math.min(p, duration) : p);
    }

    // ───────────────────────── actions ─────────────────────────

    private void start(Intent i) {
        try {
            svc.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException ignored) {
        }
    }

    /** A tap on the card itself: into the app behind it. */
    private void body() {
        switch (kind) {
            case RING:
            case CALL:
                hold(kind, true); // the call screen takes it from here
                CallService.show(svc);
                return;
            case APP_RING:
            case APP_CALL: {
                AppCalls.C app = kind == APP_RING ? AppCalls.ringing() : AppCalls.ongoing();
                if (app != null) AppCalls.send(app, app.open);
                break;
            }
            case MSG:
                if (note != null) Messages.open(note);
                break;
            case ALARM:
                start(new Intent(svc, AlarmActivity.class));
                break;
            case TIMER:
                start(new Intent(svc, ClockActivity.class).putExtra("tab", 3));
                break;
            case WATCH:
                start(new Intent(svc, ClockActivity.class).putExtra("tab", 2));
                break;
            case MUSIC:
                if (mc != null) {
                    try {
                        PendingIntent pi = mc.getSessionActivity();
                        if (pi != null) pi.send();
                        else Media.open(svc, mc.getPackageName());
                    } catch (Exception e) {
                        Media.open(svc, mc.getPackageName());
                    }
                }
                break;
            default:
                break;
        }
        collapse();
    }

    private void act(int id) {
        MediaController.TransportControls tc = null;
        AppCalls.C app;
        try {
            if (mc != null) tc = mc.getTransportControls();
        } catch (RuntimeException ignored) {
        }
        switch (id) {
            case B_DECLINE: CallService.decline(null); break;
            case B_ACCEPT: CallService.answer(); break;
            case B_APP_DECLINE: if ((app = AppCalls.ringing()) != null) AppCalls.send(app, app.decline); break;
            case B_APP_ACCEPT: if ((app = AppCalls.ringing()) != null) AppCalls.send(app, app.answer); break;
            case B_APP_END: if ((app = AppCalls.ongoing()) != null) AppCalls.send(app, app.end); break;
            case B_MUTE: CallService.mute(!CallService.muted()); break;
            case B_SPEAKER: CallService.speaker(); break;
            case B_END: CallService.end(); break;
            case B_SNOOZE: RingService.stop(true); break;
            case B_STOP: RingService.stop(false); break;
            case B_PAUSE: Chrono.tmPauseResume(svc); break;
            case B_CANCEL: Chrono.tmCancel(svc); break;
            case B_LAP: Chrono.swLapOrReset(svc); break;
            case B_RUN: Chrono.swToggle(svc); break;
            case B_PREV: if (tc != null) tc.skipToPrevious(); break;
            case B_NEXT: if (tc != null) tc.skipToNext(); break;
            case B_PLAY:
                if (tc != null) {
                    if (playing) tc.pause();
                    else tc.play();
                }
                break;
            default: break;
        }
        if (open() && !banner()) {
            main.removeCallbacks(autoClose);
            main.postDelayed(autoClose, AUTO_CLOSE_MS);
        }
        view.invalidate();
    }

    // ───────────────────────── the view ─────────────────────────

    private final class V extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final RectF r = new RectF();
        private final Path clip = new Path(), line = new Path(), skin = new Path();
        private final Rect cb = new Rect();
        /** How much light each eighth of the edge catches, from where it is brightest, and that in the tint of now. */
        private final float[] GLASS = {1f, 0.5f, 0.30f, 0.42f, 0.8f, 0.42f, 0.30f, 0.5f, 1f};
        private Shader glass;
        private int glassInk;
        private final Matrix fit = new Matrix();
        /** The shadow: its corners, how dark it is from the outside in, and a paint for whole pixels. */
        private final Bitmap[] corner = new Bitmap[4];
        private float[] fall;
        private int spread, bend;
        private final Paint soft = new Paint();
        private final Squiggle wave = new Squiggle();
        /** Of the equalizer: centre and colour. The seek bar uses seekL, seekR and seekY. */
        private float barX, barY, seekY;
        private int barInk;
        private final float[] hx = new float[6], hy = new float[6], hr = new float[6];
        private final int[] hid = new int[6];
        private int hn, pressed;
        /** The caller's picture is drawn by the call screen, which takes it along. */
        private boolean faceless;
        private final Runnable again = this::invalidate;
        private float downX, downY, seekL, seekR, seek = -1;
        private boolean moved, swipedUp, held;

        private final Runnable longPress = () -> {
            if (!open() && !moved) {
                held = true;
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                expand();
            }
        };

        V(Context c) {
            super(c);
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (REGION == null) return;
            try {
                REGION.invoke(getViewTreeObserver(), Proxy.newProxyInstance(Island.class.getClassLoader(),
                        new Class<?>[]{regionListener}, Island.this::touchable));
            } catch (ReflectiveOperationException ignored) {
            }
        }

        private int tint(int color, float al) {
            return U.alpha(color, (color >>> 24) / 255f * al);
        }

        @Override
        protected void onDraw(Canvas c) {
            if (kind == NONE) return;
            if (live && !animating && !wet && fade == 1 && energy == goal && c.getClipBounds(cb)
                    && cb.left >= liveR.left - 2 && cb.right <= liveR.right + 2
                    && cb.top >= liveR.top - 2 && cb.bottom <= liveR.bottom + 2) {
                c.translate(getWidth() / 2f - geo[0], 0);
                c.drawColor(0xFF000000);
                if (open()) {
                    backdrop(c, 1);
                    squiggle(c, 1);
                } else {
                    bars(c, 1);
                }
                return;
            }
            live = false;
            if (!animating) Core.nativeIsland(sp, sp[0], 0, geo, f);
            c.translate(getWidth() / 2f - geo[0], 0);
            float l = f[0], t = f[1], rt = f[2], b = f[3], rad = f[4], pos = sp[0];
            float ac = f[5] * U.clamp(1 + pos * 4.5f, 0, 1), ae = f[6];
            if (kind == MSG && open()) ac = 0; // straight to the card, without a flash of the pill
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFF000000);
            if (big && (ours || giving) && svc.barOn()) { // under the card, which draws back from over them
                svc.ear(c, Core.SIDE_NC);
                svc.ear(c, Core.SIDE_CC);
            }
            if (ae > 0.02f) shade(c, 0.45f * ae);
            skin.rewind();
            if (wet) {
                skin.moveTo(edge[2], edge[3]);
                for (int i = 4; i < edge.length; i += 6)
                    skin.cubicTo(edge[i], edge[i + 1], edge[i + 2], edge[i + 3], edge[i + 4], edge[i + 5]);
                skin.close();
                c.drawPath(skin, p);
            } else {
                r.set(l, t, rt, b);
                skin.addRoundRect(r, rad, rad, Path.Direction.CW);
                c.drawRoundRect(r, rad, rad, p);
            }
            c.save();
            c.clipPath(skin);
            if (ac > 0.02f) compact(c, ac);
            if (ae > 0.02f) {
                if (kind == MUSIC) backdrop(c, ae);
                float sc = f[7];
                float mid = geo[6] + geo[5] / 2;
                c.translate(0, (t + b) / 2 - mid);
                c.scale(sc, sc, geo[0], mid);
                expanded(c, ae);
            }
            c.restore();
            rim(c, ae);
            if (live && (goal > 0 || energy > 0)) frames();
        }

        /**
         * The card's shadow, blurred once: doing it for every frame took longer than all the rest of it.
         * Drawn as four corners, never scaled, and one-pixel lines between them: what software is quick at.
         */
        void shadow(float d) {
            spread = Math.round(21 * d);
            bend = Math.round(CORNER * d) + spread; // the card's corner, as far as the blur carries it
            int n = spread + bend, size = 2 * n + 1;
            Bitmap all = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Paint q = new Paint(Paint.ANTI_ALIAS_FLAG);
            q.setMaskFilter(new BlurMaskFilter(12 * d, BlurMaskFilter.Blur.NORMAL));
            new Canvas(all).drawRoundRect(spread, spread, size - spread, size - spread, CORNER * d, CORNER * d, q);
            for (int k = 0; k < 4; k++) corner[k] = Bitmap.createBitmap(all, (k & 1) * (n + 1), (k >> 1) * (n + 1), n, n);
            fall = new float[n];
            for (int k = 0; k < n; k++) fall[k] = (all.getPixel(k, n) >>> 24) / 255f;
        }

        /** Lays the shadow round the frame. What the card covers in any case is left out. */
        private void shade(Canvas c, float al) {
            int n = spread + bend, down = Math.round(5 * d), deep = Math.round(16 * d);
            int l = Math.round(f[0]) - spread, rt = Math.round(f[2]) + spread,
                    t = Math.round(f[1]) + down - spread, b = Math.round(f[3]) + down + spread;
            int w = Math.min(n, (rt - l) / 2), h = Math.min(n, (b - t) / 2);
            soft.setColor(U.alpha(0xFF000000, al)); // only the alpha counts
            for (int k = 0; k < 4; k++) {
                int x = (k & 1) == 0 ? l : rt - n, y = k < 2 ? t : b - n;
                c.save();
                c.clipRect((k & 1) == 0 ? l : rt - w, k < 2 ? t : b - h, (k & 1) == 0 ? l + w : rt, k < 2 ? t + h : b);
                c.drawBitmap(corner[k], x, y, soft);
                c.restore();
            }
            for (int k = 0; k < Math.min(n, spread + deep); k++) {
                soft.setColor(U.alpha(0xFF000000, al * fall[k]));
                if (rt - w > l + w) c.drawRect(l + w, b - k - 1, rt - w, b - k, soft);
                if (b - h > t + h) {
                    c.drawRect(l + k, t + h, l + k + 1, b - h, soft);
                    c.drawRect(rt - k - 1, t + h, rt - k, b - h, soft);
                }
            }
        }

        /** What the edge is tinted with: the colour of what is inside. */
        private int accent() {
            switch (kind) {
                case RING:
                case APP_RING:
                case CALL:
                case APP_CALL: return GREEN;
                case MUSIC: return art.colors[0];
                case MSG: return 0xFF9CCBFF;
                default: return ORANGE;
            }
        }

        /**
         * The edge is glass and catches the light, or a black Island over a dark wallpaper would not be
         * seen at all: brightest at the upper left and, from within, at the lower right. As the Island
         * opens and closes the light runs round it, and it flares while the surface sways; at rest it
         * stands still and costs nothing.
         */
        private void rim(Canvas c, float ae) {
            float in = U.clamp(1 + 1.6f * sp[0], 0, 1); // gone by the time it is behind the notch
            if (in < 0.02f) return;
            int ink = accent();
            if (glass == null || ink != glassInk) {
                glassInk = ink;
                int lit = mix(ink, 0xFFFFFFFF, 0.72f), low = mix(ink, 0xFFFFFFFF, 0.25f);
                int[] ring = new int[GLASS.length];
                for (int i = 0; i < ring.length; i++) ring[i] = U.alpha(GLASS[i] > 0.5f ? lit : low, GLASS[i]);
                glass = new SweepGradient(0, 0, ring, null);
            }
            float sway = wet ? Math.min(1, Math.max(edge[0], edge[1]) / (7 * d)) : 0;
            // Round the shape as if it were a circle, so that the light lies on its corners.
            fit.setRotate(225 + 180 * sp[2]);
            fit.postScale((f[2] - f[0]) / 2, (f[3] - f[1]) / 2);
            fit.postTranslate((f[0] + f[2]) / 2, (f[1] + f[3]) / 2);
            glass.setLocalMatrix(fit);
            p.setShader(glass);
            p.setStyle(Paint.Style.STROKE);
            p.setColor(U.alpha(0xFF000000, in * (0.24f + 0.16f * sway))); // only the alpha counts
            p.setStrokeWidth((3.6f + 1.2f * sway) * d);
            c.drawPath(skin, p);
            p.setColor(U.alpha(0xFF000000, in * (0.86f + 0.14f * sway)));
            p.setStrokeWidth(1.25f * d);
            c.drawPath(skin, p);
            p.setStyle(Paint.Style.FILL);
            p.setShader(null);
        }

        private int mix(int a, int b, float t) {
            int o = 0xFF000000;
            for (int k = 0; k < 24; k += 8) o |= Math.round((a >> k & 255) * (1 - t) + (b >> k & 255) * t) << k;
            return o;
        }

        /** Declares a rectangle (in the coordinates everything is drawn in) as moving by itself. */
        private void live(float l, float t, float rt, float b, float to) {
            float x = getWidth() / 2f - geo[0];
            liveR.set((int) Math.floor(l + x), (int) Math.floor(t), (int) Math.ceil(rt + x), (int) Math.ceil(b));
            goal = to;
            live = true;
        }

        private void wave(Canvas c, float cx, float cy, float to, int color, float al) {
            barX = cx;
            barY = cy;
            barInk = color;
            live(cx - 12 * d, cy - 9.5f * d, cx + 12 * d, cy + 9.5f * d, to);
            bars(c, al);
        }

        private void bars(Canvas c, float al) {
            Core.nativeBars((float) clock, energy, bars);
            float bw = 2.6f * d, gap = 2.3f * d, x = barX - (bars.length * bw + (bars.length - 1) * gap) / 2;
            p.setColor(tint(barInk, al));
            for (float v : bars) {
                float h = Math.max(bw, v * 17 * d);
                c.drawRoundRect(x, barY - h / 2, x + bw, barY + h / 2, bw / 2, bw / 2, p);
                x += bw + gap;
            }
        }

        /** The album art behind the music card, in place on whole pixels while the card is at rest. */
        private void backdrop(Canvas c, float al) {
            p.setColor(tint(art.colors[2], al));
            if (bg == null || fade < 1) c.drawPaint(p); // as far as the clip
            if (bgOld != null && fade < 1) fill(c, bgOld, al);
            if (bg != null) fill(c, bg, al * fade);
            p.setColor(0xFF000000);
        }

        private void fill(Canvas c, Bitmap b, float al) {
            // The spring overshoots the card's size: grow the art along, never leave an edge bare.
            // So does the surface, past that.
            float out = wet ? edge[0] : 0;
            float k = Math.max(1, Math.max((f[2] - f[0] + 2 * out) / b.getWidth(), (f[3] - f[1] + out) / b.getHeight()));
            p.setColor(U.alpha(0xFF000000, al)); // only the alpha counts
            float x = Math.round(geo[0] - b.getWidth() * k / 2), y = Math.round(f[1]);
            if (k < 1.004f) {
                c.drawBitmap(b, x, y, p);
            } else {
                r.set(x, y, x + b.getWidth() * k, y + b.getHeight() * k);
                c.drawBitmap(b, null, r, p);
            }
        }

        /** The seek bar: a wave up to the thumb while playing, a plain line past it. */
        private void squiggle(Canvas c, float al) {
            float frac = seek >= 0 ? seek : duration > 0 ? U.clamp(position() / (float) duration, 0, 1) : 0;
            float x = seekL + (seekR - seekL) * frac;
            wave.draw(c, p, seekL, x, seekR, seekY, energy, clock, seed, seek >= 0, tint(art.colors[0], al), tint(0x4DFFFFFF, al), d);
        }

        /** Skip to the previous (dir -1) or next (1) track. */
        private void skip(Canvas c, float cx, float cy, int dir, int ink) {
            float h = 6.5f * d;
            line.rewind();
            line.moveTo(cx - dir * h, cy - h);
            line.lineTo(cx + dir * h * 0.55f, cy);
            line.lineTo(cx - dir * h, cy + h);
            line.close();
            p.setColor(ink);
            p.setStyle(Paint.Style.FILL_AND_STROKE);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setStrokeWidth(1.6f * d);
            c.drawPath(line, p);
            p.setStyle(Paint.Style.FILL);
            float bx = cx + dir * h;
            c.drawRoundRect(bx - 1.3f * d, cy - h - 0.8f * d, bx + 1.3f * d, cy + h + 0.8f * d, 1.3f * d, 1.3f * d, p);
        }

        private void cover(Canvas c, float l, float t, float size, float rad, float al) {
            r.set(l, t, l + size, t + size);
            if (art.thumb != null) {
                c.save();
                clip.rewind();
                clip.addRoundRect(r, rad, rad, Path.Direction.CW);
                c.clipPath(clip);
                p.setColor(tint(WHITE, al));
                c.drawBitmap(art.thumb, null, r, p);
                c.restore();
            } else {
                p.setColor(tint(0xFF3A3A3C, al));
                c.drawRoundRect(r, rad, rad, p);
                G.draw(c, G.MUSIC, l + size / 2, t + size / 2, size * 0.6f, tint(WHITE, al));
            }
        }

        /** The pill: one glyph left of the notch, one live reading right of it. */
        private void compact(Canvas c, float al) {
            float cx = geo[0], cw = geo[1], ch = geo[2], cy = geo[3] + ch / 2;
            float l = cx - cw / 2, rt = cx + cw / 2;
            float notchL = cutR > cutL ? cutL : cx - ch * 0.25f, notchR = cutR > cutL ? cutR : cx + ch * 0.25f;
            float xl = (l + notchL) / 2 + 2 * d, xr = (rt + notchR) / 2 - 2 * d;
            String text = null;
            int ink = ORANGE;
            switch (kind) {
                case RING:
                case APP_RING:
                    G.draw(c, G.PHONE, xl, cy, 16 * d, tint(GREEN, al));
                    wave(c, xr, cy, 1, GREEN, al);
                    return;
                case CALL: {
                    Call call = CallService.current();
                    long e = call == null ? -1 : CallService.elapsed(call);
                    ink = call != null && CallService.state(call) == Call.STATE_HOLDING ? GRAY : GREEN;
                    G.draw(c, G.PHONE, l + 17 * d, cy, 14 * d, tint(ink, al));
                    Ui.font(13.5f, U.semi, tint(ink, al));
                    c.drawText(e < 0 ? "\u2026" : Core.time(e, Core.FMT_CALL), l + 27 * d, cy + 4.8f * d, Ui.tp);
                    wave(c, xr, cy, ink == GREEN && e >= 0 ? 1 : 0, ink, al);
                    return;
                }
                case APP_CALL: {
                    AppCalls.C app = AppCalls.ongoing();
                    if (app == null) return;
                    G.draw(c, G.PHONE, l + 17 * d, cy, 14 * d, tint(GREEN, al));
                    Ui.font(13.5f, U.semi, tint(GREEN, al));
                    c.drawText(app.since == 0 ? "Call" : AppCalls.elapsed(app), l + 27 * d, cy + 4.8f * d, Ui.tp);
                    wave(c, xr, cy, 1, GREEN, al);
                    return;
                }
                case MUSIC:
                    cover(c, xl - 10.5f * d, cy - 10.5f * d, 21 * d, 6 * d, al);
                    wave(c, xr, cy, playing ? 1 : 0, art.thumb != null ? art.colors[0] : WHITE, al);
                    return;
                case MSG:
                    if (note == null) return;
                    r.set(xl - 10.5f * d, cy - 10.5f * d, xl + 12.5f * d, cy + 12.5f * d);
                    p.setColor(U.alpha(0xFF000000, al)); // only the alpha counts
                    c.drawBitmap(note.chip, null, r, p);
                    return;
                case ALARM:
                    G.draw(c, G.BELL, xl, cy, 17 * d, tint(ORANGE, al));
                    text = RingService.inst != null && RingService.inst.timer ? "Timer" : "Alarm";
                    break;
                case TIMER:
                    G.draw(c, G.TIMER, xl, cy, 17 * d, tint(ORANGE, al));
                    text = Core.time(Chrono.tmRemaining() * 1000000L, Core.FMT_COUNTDOWN);
                    if (Chrono.tmState == Chrono.PAUSED) ink = GRAY;
                    break;
                case WATCH:
                    G.draw(c, G.STOPWATCH, xl, cy, 17 * d, tint(ORANGE, al));
                    text = Core.time(Chrono.swElapsed(), Core.FMT_CALL);
                    break;
                default:
                    return;
            }
            Ui.font(13.5f, U.semi, tint(ink, al), Paint.Align.CENTER);
            c.drawText(text, xr, cy + 4.8f * d, Ui.tp);
        }

        private void hit(int id, float cx, float cy, float rad) {
            if (hn >= hid.length) return;
            hx[hn] = cx;
            hy[hn] = cy;
            hr[hn] = rad;
            hid[hn++] = id;
        }

        private void disc(Canvas c, int id, int g, float cx, float cy, int fill, int ink, float al) {
            float k = pressed == id ? 0.6f : 1;
            G.disc(c, g, cx, cy, 22 * d, tint(fill, al * k), tint(ink, al));
            hit(id, cx, cy, 28 * d);
        }

        private void pill(Canvas c, int id, String s, float right, float cy, int fill, int ink, float al) {
            float w = 78 * d, h = 40 * d, k = pressed == id ? 0.6f : 1;
            p.setColor(tint(fill, al * k));
            c.drawRoundRect(right - w, cy - h / 2, right, cy + h / 2, h / 2, h / 2, p);
            Ui.font(16, U.semi, tint(ink, al), Paint.Align.CENTER);
            c.drawText(s, right - w / 2, cy + 5.6f * d, Ui.tp);
            hit(id, right - w / 2, cy, w / 2);
        }

        /** Title over subtitle, left aligned, cut to fit before the buttons. */
        private void lines(Canvas c, String a, String b, float x, float cy, float maxW, int subInk, float al) {
            Ui.font(17, U.semi, tint(WHITE, al));
            Ui.text(c, a, x, cy - 3 * d, maxW);
            Ui.font(13.5f, U.regular, tint(subInk, al));
            Ui.text(c, b, x, cy + 16 * d, maxW);
        }

        /** A big reading, with a line below it if there is something to say. */
        private void reading(Canvas c, String a, String b, float x, float cy, int ink, float al) {
            Ui.font(b == null ? 32 : 28, Ui.light, tint(ink, al));
            c.drawText(a, x, cy + (b == null ? 11 : 4) * d, Ui.tp);
            if (b == null) return;
            Ui.font(13, U.medium, tint(GRAY, al));
            c.drawText(b, x, cy + 21 * d, Ui.tp);
        }

        /** Of a message that is arriving, how far its i-th part has. */
        private float rise(int i) {
            float x = U.clamp((fresh - 0.12f * i) / 0.5f, 0, 1);
            return 1 - (1 - x) * (1 - x) * (1 - x);
        }

        /** The card: one row in the middle of it, with the same room all round (music: two). */
        private void expanded(Canvas c, float al) {
            hn = 0;
            float cx = geo[0], l = cx - geo[4] / 2, rt = cx + geo[4] / 2, cy = geo[6] + geo[5] / 2;
            float ax = l + (EDGE + 22) * d, bx = rt - (EDGE + 22) * d, step = 54 * d, tx = l + TEXT * d, gap = (22 + 12) * d;
            switch (kind) {
                case RING:
                case CALL: {
                    Call call = kind == RING ? CallService.ringing() : CallService.current();
                    if (call == null) return;
                    Person who = CallService.person(svc, call);
                    String name = CallService.name(svc, call), num = Tel.pretty(CallService.number(call));
                    if (!faceless) Faces.draw(c, svc, who != null ? who.name : "", who != null ? who.photo : null, ax, cy, 22 * d, again);
                    if (al < 0.99f && !faceless) {
                        p.setColor(U.alpha(0xFF000000, 1 - al));
                        c.drawCircle(ax, cy, 23 * d, p);
                    }
                    if (kind == RING) {
                        lines(c, name, who != null ? num : "Incoming Call", tx, cy, bx - step - gap - tx, GRAY, al);
                        disc(c, B_ACCEPT, G.PHONE, bx, cy, GREEN, WHITE, al);
                        disc(c, B_DECLINE, G.PHONE_DOWN, bx - step, cy, RED, WHITE, al);
                    } else {
                        int st = CallService.state(call);
                        long e = CallService.elapsed(call);
                        String status = st == Call.STATE_HOLDING ? "On Hold" : e < 0 ? "Calling\u2026" : Core.time(e, Core.FMT_CALL);
                        if (CallService.held() != null && CallService.active() != null) status += " \u00b7 2 Calls";
                        step = 50 * d; // three of them
                        lines(c, name, status, tx, cy, bx - 2 * step - gap - tx, st == Call.STATE_HOLDING || e < 0 ? GRAY : GREEN, al);
                        boolean spk = CallService.route() == CallAudioState.ROUTE_SPEAKER, mute = CallService.muted();
                        disc(c, B_END, G.PHONE_DOWN, bx, cy, RED, WHITE, al);
                        disc(c, B_SPEAKER, G.SPEAKER, bx - step, cy, spk ? WHITE : 0xFF3A3A3C, spk ? 0xFF000000 : WHITE, al);
                        disc(c, B_MUTE, G.MIC_OFF, bx - 2 * step, cy, mute ? WHITE : 0xFF3A3A3C, mute ? 0xFF000000 : WHITE, al);
                    }
                    break;
                }
                case APP_RING:
                case APP_CALL: {
                    AppCalls.C app = kind == APP_RING ? AppCalls.ringing() : AppCalls.ongoing();
                    if (app == null) return;
                    p.setColor(U.alpha(0xFF000000, al)); // only the alpha counts
                    c.drawBitmap(app.chip, ax - 22 * d, cy - 22 * d, p);
                    p.setColor(0xFF000000);
                    String sub = app.video ? "Video Call" : "Audio Call"; // which app is on the picture's corner
                    if (kind == APP_RING) {
                        lines(c, app.name, sub, tx, cy, bx - (app.decline != null ? step : 0) - gap - tx, GRAY, al);
                        disc(c, B_APP_ACCEPT, G.PHONE, bx, cy, GREEN, WHITE, al);
                        if (app.decline != null) disc(c, B_APP_DECLINE, G.PHONE_DOWN, bx - step, cy, RED, WHITE, al);
                    } else {
                        boolean on = app.since != 0;
                        lines(c, app.name, on ? AppCalls.elapsed(app) : sub, tx, cy, bx - gap - tx, on ? GREEN : GRAY, al);
                        // Muting and the speaker are the app's own: a tap on the card opens it.
                        if (app.end != null) disc(c, B_APP_END, G.PHONE_DOWN, bx, cy, RED, WHITE, al);
                    }
                    break;
                }
                case MSG: {
                    if (note == null) return;
                    // The picture pops up, then line after line rises into place.
                    float k = rise(0), z = 0.6f + 0.4f * k + 0.35f * k * (1 - k), ty = geo[6] + (ROW / 2 - 3) * d;
                    p.setColor(U.alpha(0xFF000000, al * k)); // only the alpha counts
                    c.save();
                    c.scale(z, z, ax, cy);
                    c.drawBitmap(note.chip, ax - FACE / 2f * d, cy - FACE / 2f * d, p);
                    c.restore();
                    float end = rt - (EDGE + 2) * d, w;
                    tx = l + FACE_TEXT * d;
                    w = end - tx;
                    k = rise(1);
                    Ui.font(NAME_SP, U.semi, tint(WHITE, al * k));
                    Ui.text(c, note.name, tx, ty + 9 * d * (1 - k), w - 42 * d);
                    Ui.font(14, U.regular, tint(GRAY, al * k), Paint.Align.RIGHT);
                    c.drawText("now", end, ty + 9 * d * (1 - k), Ui.tp);
                    for (int i = 0; i < note.n; i++) {
                        k = rise(2 + i);
                        Ui.font(BODY_SP, U.regular, tint(0xD9FFFFFF, al * k));
                        Ui.text(c, note.lines[i], tx, ty + (LINE * (i + 1) + 1 + 9 * (1 - k)) * d, w);
                    }
                    break;
                }
                case ALARM: {
                    RingService rs = RingService.inst;
                    if (rs == null) return;
                    float pulse = 1 + 0.09f * (float) Math.sin(SystemClock.uptimeMillis() % 100000 / 1000f * 9);
                    G.disc(c, G.BELL, ax, cy, 22 * d * pulse, tint(0x40FF9F0A, al), tint(ORANGE, al));
                    float right = rt - EDGE * d;
                    pill(c, B_STOP, "Stop", right, cy, ORANGE, 0xFF000000, al);
                    if (rs.canSnooze) pill(c, B_SNOOZE, "Snooze", right - 86 * d, cy, 0x4DFF9F0A, ORANGE, al);
                    lines(c, rs.label, rs.timer ? "Timer finished" : DateFormat.getTimeFormat(svc).format(new Date(rs.since)),
                            tx, cy, right - (rs.canSnooze ? 164 : 78) * d - 12 * d - tx, GRAY, al);
                    break;
                }
                case TIMER: {
                    boolean paused = Chrono.tmState == Chrono.PAUSED;
                    long left = Chrono.tmRemaining();
                    float frac = Chrono.tmTotal > 0 ? U.clamp(left / (float) Chrono.tmTotal, 0, 1) : 0;
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(3.5f * d);
                    p.setStrokeCap(Paint.Cap.ROUND);
                    p.setColor(tint(0x40FF9F0A, al));
                    c.drawCircle(ax, cy, 20.2f * d, p);
                    p.setColor(tint(ORANGE, al));
                    r.set(ax - 20.2f * d, cy - 20.2f * d, ax + 20.2f * d, cy + 20.2f * d);
                    c.drawArc(r, -90, 360 * frac, false, p);
                    p.setStyle(Paint.Style.FILL);
                    reading(c, Core.time(left * 1000000L, Core.FMT_COUNTDOWN), paused ? "Paused" : null, tx, cy, paused ? GRAY : ORANGE, al);
                    disc(c, B_CANCEL, G.CLOSE, bx, cy, 0xFF3A3A3C, WHITE, al);
                    disc(c, B_PAUSE, paused ? G.PLAY : G.PAUSE, bx - step, cy, 0x4DFF9F0A, ORANGE, al);
                    break;
                }
                case WATCH: {
                    boolean run = Chrono.swRunning;
                    G.disc(c, G.STOPWATCH, ax, cy, 22 * d, tint(0x40FF9F0A, al), tint(ORANGE, al));
                    reading(c, Core.time(Chrono.swElapsed(), Core.FMT_STOPWATCH), Chrono.lapN > 0 ? "Lap " + (Chrono.lapN + 1) : null,
                            tx, cy, run ? WHITE : GRAY, al);
                    disc(c, B_RUN, run ? G.PAUSE : G.PLAY, bx, cy, 0x4DFF9F0A, ORANGE, al);
                    disc(c, B_LAP, run ? G.FLAG : G.CLOSE, bx - step, cy, 0xFF3A3A3C, WHITE, al);
                    break;
                }
                case MUSIC: {
                    // Like the Pixel's player: the track with one big button, then the wavy seek bar between
                    // the skip buttons, its times below its ends. The same room all round, EDGE.
                    int soft = tint(0xB8FFFFFF, al), accent = art.colors[0];
                    float top = geo[6], in = l + EDGE * d, px = rt - (EDGE + 26) * d, py = top + (EDGE + 26) * d;
                    float sy = top + 105 * d, off = (EDGE + 8) * d, wide = px - (26 + 14) * d - in;
                    seekL = l + (EDGE + 36) * d;
                    seekR = rt - (EDGE + 36) * d;
                    seekY = sy;
                    Ui.font(18, U.semi, tint(WHITE, al));
                    Ui.text(c, title.isEmpty() ? "Not Playing" : title, in, py - 4 * d, wide);
                    float ic = 0;
                    if (art.icon != null) { // which app, before the artist
                        p.setColor(U.alpha(0xFF000000, al)); // only the alpha counts
                        c.drawBitmap(art.icon, Math.round(in), Math.round(py + 6 * d), p);
                        ic = 24 * d;
                    }
                    Ui.font(14, U.regular, soft);
                    Ui.text(c, artist, in + ic, py + 20 * d, wide - ic);
                    if (duration > 0) {
                        long shown = seek >= 0 ? (long) (seek * duration) : position();
                        Ui.font(11.5f, U.medium, soft);
                        c.drawText(Core.time(shown * 1000000L, Core.FMT_CALL), seekL, sy + 21 * d, Ui.tp);
                        Ui.font(11.5f, U.medium, soft, Paint.Align.RIGHT);
                        c.drawText(Core.time(duration * 1000000L, Core.FMT_CALL), seekR, sy + 21 * d, Ui.tp);
                    }
                    // A circle when paused, a rounded square when playing; it morphs with the wave.
                    float half = (pressed == B_PLAY ? 24 : 26) * d, round = half + (17 * d - half) * energy;
                    p.setColor(tint(accent, al));
                    c.drawRoundRect(px - half, py - half, px + half, py + half, round, round, p);
                    G.draw(c, playing ? G.PAUSE : G.PLAY, px, py, 27 * d, tint(art.colors[1], al));
                    hit(B_PLAY, px, py, 34 * d);
                    for (int i = -1; i <= 1; i += 2) {
                        float x = i < 0 ? l + off : rt - off;
                        int id = i < 0 ? B_PREV : B_NEXT;
                        if (pressed == id) {
                            p.setColor(tint(0x33FFFFFF, al));
                            c.drawCircle(x, sy, 19 * d, p);
                        }
                        skip(c, x, sy, i, tint(WHITE, al));
                        hit(id, x, sy, 24 * d);
                    }
                    live(seekL - 4 * d, sy - 11 * d, seekR + 4 * d, sy + 11 * d, playing && seek < 0 ? 1 : 0);
                    squiggle(c, al);
                    if (duration > 0) hit(B_SEEK, cx, sy, 0);
                    break;
                }
                default:
                    break;
            }
        }

        private int find(float x, float y) {
            for (int i = 0; i < hn; i++) {
                if (hid[i] == B_SEEK) {
                    if (Math.abs(y - hy[i]) < 16 * d && x > seekL - 12 * d && x < seekR + 12 * d) return B_SEEK;
                    continue;
                }
                float dx = x - hx[i], dy = y - hy[i];
                if (dx * dx + dy * dy <= hr[i] * hr[i]) return hid[i];
            }
            return 0;
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            float x = e.getX() - (getWidth() / 2f - geo[0]), y = e.getY();
            boolean banner = banner();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_OUTSIDE:
                    if (!banner && kind != MSG) collapse(); // typing on must not wipe a message away
                    return true;
                case MotionEvent.ACTION_DOWN:
                    downX = x;
                    downY = y;
                    moved = swipedUp = held = false;
                    pressed = open() ? find(x, y) : 0;
                    if (pressed == B_SEEK) seek = U.clamp((x - seekL) / (seekR - seekL), 0, 1);
                    if (!open()) postDelayed(longPress, 380);
                    main.removeCallbacks(autoClose);
                    if (pressed != B_SEEK) {
                        touch[0] = x;
                        touch[1] = y;
                        touch[2] = touch[3] = 0;
                        touch[4] = 1;
                        stir();
                        if (kind == MUSIC && !big && bg == null && !loading) loadArt(); // most likely to be opened
                    }
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (pressed == B_SEEK) {
                        seek = U.clamp((x - seekL) / (seekR - seekL), 0, 1);
                        invalidate();
                        return true;
                    }
                    if (Math.abs(x - downX) > 12 * d || Math.abs(y - downY) > 12 * d) moved = true;
                    if (downY - y > 22 * d && !swipedUp) {
                        swipedUp = true;
                        // It goes with the finger, not once that is lifted.
                        if (open() && pressed == 0) {
                            touch[4] = 0;
                            collapse();
                        }
                    }
                    touch[2] = x - downX;
                    touch[3] = y - downY;
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    removeCallbacks(longPress);
                    int id = pressed;
                    pressed = 0;
                    if (touch[4] != 0) {
                        touch[4] = 0;
                        stir();
                    }
                    invalidate();
                    boolean up = e.getActionMasked() == MotionEvent.ACTION_UP;
                    if (id == B_SEEK) {
                        if (up && mc != null && duration > 0) {
                            try {
                                long to = (long) (seek * duration);
                                mc.getTransportControls().seekTo(to);
                                basePos = to; // stay there until the player reports back
                                baseTime = SystemClock.elapsedRealtime();
                            } catch (RuntimeException ignored) {
                            }
                        }
                        seek = -1;
                        if (!banner) main.postDelayed(autoClose, AUTO_CLOSE_MS);
                        return true;
                    }
                    if (!big && (!up || moved)) dropCard();
                    if (!up || held) return true;
                    if (!open()) {
                        if (!moved) {
                            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                            expand();
                        }
                        return true;
                    }
                    // Where it began: the surface may be drawn out of the card and let go there.
                    boolean inside = downX >= f[0] && downX <= f[2] && downY >= f[1] && downY <= f[3];
                    if (swipedUp || !inside) {
                        // Swiping a banner away keeps the call or alarm ringing in the pill.
                        if (swipedUp || !banner) collapse();
                        return true;
                    }
                    if (id != 0 && find(x, y) == id) {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                        act(id);
                    } else if (id == 0 && !moved && SystemClock.uptimeMillis() - opened > 250) {
                        body();
                    } else if (!banner) {
                        main.postDelayed(autoClose, AUTO_CLOSE_MS);
                    }
                    return true;
                }
                default:
                    return true;
            }
        }
    }
}
