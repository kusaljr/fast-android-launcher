package com.f22.iosshell;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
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
import android.view.WindowManager;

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

/**
 * The Dynamic Island: a black pill around the camera notch that carries whatever is going on in
 * the background (a ringing or ongoing call, a ringing alarm, the timer, the stopwatch, music) and
 * pours open into a card with its controls.
 *
 * It is one small software-rendered accessibility overlay, hosted by ShellService: no GPU context,
 * and no window at all while nothing is active, the phone is locked or the screen is sideways.
 * Compact, the window is exactly the pill; it grows to the card only for as long as that is open.
 * The morph is one Rust spring (island.rs); Java draws the frame it returns.
 */
final class Island implements Choreographer.FrameCallback {
    static final int NONE = 0, RING = 1, ALARM = 2, CALL = 3, TIMER = 4, WATCH = 5, MUSIC = 6,
            APP_RING = 7, APP_CALL = 8; // the same two, for a call inside another app
    private static final int B_DECLINE = 1, B_ACCEPT = 2, B_MUTE = 3, B_SPEAKER = 4, B_END = 5, B_SNOOZE = 6, B_STOP = 7,
            B_PAUSE = 8, B_CANCEL = 9, B_LAP = 10, B_RUN = 11, B_PREV = 12, B_PLAY = 13, B_NEXT = 14, B_SEEK = 15,
            B_APP_DECLINE = 16, B_APP_ACCEPT = 17, B_APP_END = 18;
    private static final int GREEN = 0xFF30D158, ORANGE = 0xFFFF9F0A, RED = 0xFFFF453A, GRAY = 0xFF8E8E93, WHITE = 0xFFFFFFFF;
    /** Spring position at which the pill has drawn back into the notch. */
    private static final float HIDDEN = -0.6f;
    private static final long PAUSE_LINGER_MS = 6000, AUTO_CLOSE_MS = 7000;

    private static Island inst;

    /** Something the Island shows may have changed. Main thread; cheap when nothing did. */
    static void sync() {
        Island i = inst;
        if (i != null) i.update();
    }

    /** True when an unlocked, upright phone would show calls and alarms here instead of full screen. */
    static boolean available() {
        Island i = inst;
        return i != null && i.W < i.H && !i.svc.islandBlocked();
    }

    /** Edges of the compact pill in screen pixels, for the status bar to move out of the way; 0 when absent. */
    static int left() {
        Island i = inst;
        return i == null || !i.attached || i.target == HIDDEN ? 0 : Math.round(i.geo[0] - i.geo[1] / 2);
    }

    static int right() {
        Island i = inst;
        return i == null || !i.attached || i.target == HIDDEN ? 0 : Math.round(i.geo[0] + i.geo[1] / 2);
    }

    /** The card is open (or on its way): it covers the status bar, which stops drawing under it. */
    static boolean covering() {
        Island i = inst;
        return i != null && i.attached && i.big;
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
        i.d = d;
        if (i.kind != NONE) i.layout();
        i.update();
    }

    private final ShellService svc;
    private final WindowManager wm;
    private final Handler main;
    private final V view;
    private WindowManager.LayoutParams lp;
    private boolean attached, big, animating;
    private int kind, W, H, cutL, cutR, cutB, sb;
    private float d, target;
    private long last, opened;
    /** {p, velocity}; geo and f as island.rs documents them. */
    private final float[] sp = new float[2], geo = new float[8], f = new float[8], bars = new float[5];

    // music
    private MediaSessionManager msm;
    private final ComponentName listener;
    private boolean listening;
    private long lastListen, pausedAt;
    private MediaController mc;
    private boolean playing;
    private String title = "", artist = "";
    private long duration;
    private Bitmap art;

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
        if (svc.islandBlocked() || W >= H) return NONE;
        if (CallService.ringing() != null && !InCallActivity.visible) return RING;
        AppCalls.C app = AppCalls.ringing();
        if (app != null && !AppCallActivity.visible && AppCalls.away(app, svc.front())) return APP_RING;
        if (RingService.inst != null && !AlarmActivity.showing) return ALARM;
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
        if (!listening && SystemClock.uptimeMillis() - lastListen > 5000) listen();
        int want = want();
        if (want == NONE) {
            if (svc.islandBlocked() || W >= H) fallback();
            if (attached && target != HIDDEN) {
                if (svc.islandBlocked()) {
                    detach(); // no frames arrive behind a dark panel: go at once
                } else {
                    target = HIDDEN;
                    kick();
                    svc.redrawBar();
                }
            }
            return;
        }
        if (want != kind || !attached || target == HIDDEN) {
            kind = want;
            layout();
            if (!attached) {
                sp[0] = HIDDEN;
                sp[1] = 0;
                attach();
            }
            // A call or an alarm announces itself as a banner; everything else starts as the pill.
            target = 0;
            if (banner()) expand();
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

    /** Compact pill and expanded card for the current activity. */
    private void layout() {
        float notch = cutR > cutL ? cutR - cutL : 0;
        float side = (kind == MUSIC ? 36 : kind == CALL || kind == APP_CALL ? 60 : kind == RING || kind == APP_RING ? 44 : 54) * d;
        float ch = notch > 0 ? Math.max(cutB + 2 * d, 30 * d) - 2 * d : 30 * d;
        float ctop = notch > 0 ? 2 * d : Math.max(2 * d, (sb - ch) / 2);
        geo[0] = notch > 0 ? (cutL + cutR) / 2f : W / 2f;
        geo[1] = Math.max(notch, ch * 0.5f) + 2 * side;
        geo[2] = ch;
        geo[3] = ctop;
        geo[4] = Math.min(W - 16 * d, 420 * d);
        geo[5] = ch + (kind == MUSIC ? 152 : 76) * d;
        geo[6] = ctop;
        geo[7] = 36 * d;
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
        if (animating) Choreographer.getInstance().removeFrameCallback(this);
        animating = false;
        if (attached) {
            attached = false;
            try {
                wm.removeViewImmediate(view);
            } catch (RuntimeException ignored) {
            }
        }
        kind = NONE;
        target = 0;
        svc.redrawBar();
    }

    /** The window is the pill, or (big) the card plus room for its shadow and the spring's overshoot. */
    private void measure() {
        float m = 16 * d;
        lp.width = Math.round(big ? geo[4] + 2 * m : geo[1] + 4 * d);
        lp.height = Math.round(big ? geo[6] + geo[5] + 28 * d : geo[3] + geo[2] + 3 * d);
        lp.x = Math.round(geo[0] - W / 2f);
        lp.y = 0;
        if (big) lp.flags |= WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
        else lp.flags &= ~WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
    }

    private void size(boolean large) {
        big = large;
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
        target = 1;
        opened = SystemClock.uptimeMillis();
        main.removeCallbacks(autoClose);
        if (!banner()) main.postDelayed(autoClose, AUTO_CLOSE_MS);
        kick();
    }

    private void collapse() {
        main.removeCallbacks(autoClose);
        if (target != 1) return;
        target = 0;
        kick();
    }

    private final Runnable autoClose = this::collapse;

    private void kick() {
        if (animating || !attached) return;
        animating = true;
        last = 0;
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    public void doFrame(long t) {
        if (!animating) return;
        float dt = last == 0 ? 1 / 90f : Math.min((t - last) * 1e-9f, 1 / 30f);
        last = t;
        boolean moving = Core.nativeIsland(sp, target, dt, geo, f) != 0;
        view.invalidate();
        if (moving) {
            Choreographer.getInstance().postFrameCallback(this);
            return;
        }
        animating = false;
        if (target == HIDDEN) {
            detach();
            // Whatever asked for the Island while it was drawing back gets it now.
            main.post(updater);
        } else if (target == 0) {
            if (big) size(false);
            update(); // a paused stopwatch or stopped music only lingers while the card is open
        }
    }

    /** Low-rate redraws for what moves inside the pill: the waveform, the equalizer, the clocks. */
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
                case MUSIC: every = playing ? 100 : 500; break;
                case WATCH: every = open() ? 50 : 250; break;
                case TIMER: every = 250; break;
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
            read();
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
            read();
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
        if (mc != null && c != null && mc.getSessionToken().equals(c.getSessionToken())) {
            read();
            return;
        }
        if (mc != null) {
            try {
                mc.unregisterCallback(mediaCb);
            } catch (RuntimeException ignored) {
            }
        }
        mc = c;
        playing = false;
        art = null;
        title = artist = "";
        if (c != null) {
            try {
                c.registerCallback(mediaCb, main);
            } catch (RuntimeException ignored) {
            }
            read();
        }
    }

    private static String str(MediaMetadata m, String a, String b) {
        CharSequence s = m.getText(a);
        if (s == null || s.length() == 0) s = m.getText(b);
        return s == null ? "" : s.toString();
    }

    private void read() {
        if (mc == null) return;
        try {
            PlaybackState ps = mc.getPlaybackState();
            boolean now = ps != null && (ps.getState() == PlaybackState.STATE_PLAYING || ps.getState() == PlaybackState.STATE_BUFFERING);
            if (playing && !now) {
                pausedAt = SystemClock.uptimeMillis();
                main.removeCallbacks(updater);
                main.postDelayed(updater, PAUSE_LINGER_MS + 100);
            }
            playing = now;
            MediaMetadata m = mc.getMetadata();
            if (m == null) return;
            title = str(m, MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
            artist = str(m, MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE);
            duration = m.getLong(MediaMetadata.METADATA_KEY_DURATION);
            Bitmap b = m.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
            if (b == null) b = m.getBitmap(MediaMetadata.METADATA_KEY_ART);
            if (b == null) b = m.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
            // A thumbnail is all the card shows: never hold the player's full-size artwork. This
            // window is software rendered, which cannot draw a GPU-backed bitmap: copy those first.
            if (b != null && b.getConfig() == Bitmap.Config.HARDWARE) b = b.copy(Bitmap.Config.ARGB_8888, false);
            int px = Math.round(52 * d);
            art = b == null ? null : Bitmap.createScaledBitmap(b, px, px, true);
        } catch (RuntimeException ignored) {
        }
    }

    private long position() {
        try {
            PlaybackState ps = mc == null ? null : mc.getPlaybackState();
            if (ps == null) return 0;
            long p = ps.getPosition();
            if (ps.getState() == PlaybackState.STATE_PLAYING) {
                p += (long) ((SystemClock.elapsedRealtime() - ps.getLastPositionUpdateTime()) * ps.getPlaybackSpeed());
            }
            return Math.max(0, duration > 0 ? Math.min(p, duration) : p);
        } catch (RuntimeException e) {
            return 0;
        }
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
                CallService.show(svc);
                break;
            case APP_RING:
            case APP_CALL: {
                AppCalls.C app = kind == APP_RING ? AppCalls.ringing() : AppCalls.ongoing();
                if (app != null) AppCalls.send(app, app.open);
                break;
            }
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
        private final Path clip = new Path();
        private final float[] hx = new float[6], hy = new float[6], hr = new float[6];
        private final int[] hid = new int[6];
        private int hn, pressed;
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

        private int tint(int color, float al) {
            return U.alpha(color, (color >>> 24) / 255f * al);
        }

        @Override
        protected void onDraw(Canvas c) {
            if (kind == NONE) return;
            if (!animating) Core.nativeIsland(sp, sp[0], 0, geo, f);
            c.translate(getWidth() / 2f - geo[0], 0);
            float l = f[0], t = f[1], rt = f[2], b = f[3], rad = f[4], pos = sp[0];
            float ac = f[5] * U.clamp(1 + pos * 2.6f, 0, 1), ae = f[6];
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFF000000);
            if (ae > 0.02f) p.setShadowLayer(12 * d * ae, 0, 5 * d * ae, U.alpha(0xFF000000, 0.45f * ae));
            c.drawRoundRect(l, t, rt, b, rad, rad, p);
            p.clearShadowLayer();
            clip.rewind();
            r.set(l, t, rt, b);
            clip.addRoundRect(r, rad, rad, Path.Direction.CW);
            c.save();
            c.clipPath(clip);
            if (ac > 0.02f) compact(c, ac);
            if (ae > 0.02f) {
                float sc = f[7];
                c.scale(sc, sc, geo[0], geo[6] + geo[5] / 2);
                expanded(c, ae);
            }
            c.restore();
        }

        private void wave(Canvas c, float cx, float cy, float energy, int color) {
            Core.nativeBars(SystemClock.uptimeMillis() % 100000 / 1000f, energy, bars);
            float bw = 2.6f * d, gap = 2.3f * d, x = cx - (bars.length * bw + (bars.length - 1) * gap) / 2;
            p.setColor(color);
            for (float v : bars) {
                float h = Math.max(bw, v * 17 * d);
                c.drawRoundRect(x, cy - h / 2, x + bw, cy + h / 2, bw / 2, bw / 2, p);
                x += bw + gap;
            }
        }

        private void cover(Canvas c, float l, float t, float size, float rad, float al) {
            r.set(l, t, l + size, t + size);
            if (art != null) {
                c.save();
                clip.rewind();
                clip.addRoundRect(r, rad, rad, Path.Direction.CW);
                c.clipPath(clip);
                p.setColor(tint(WHITE, al));
                c.drawBitmap(art, null, r, p);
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
                    wave(c, xr, cy, 1, tint(GREEN, al));
                    return;
                case CALL: {
                    Call call = CallService.current();
                    long e = call == null ? -1 : CallService.elapsed(call);
                    ink = call != null && CallService.state(call) == Call.STATE_HOLDING ? GRAY : GREEN;
                    G.draw(c, G.PHONE, l + 17 * d, cy, 14 * d, tint(ink, al));
                    Ui.font(13.5f, U.semi, tint(ink, al));
                    c.drawText(e < 0 ? "\u2026" : Core.time(e, Core.FMT_CALL), l + 27 * d, cy + 4.8f * d, Ui.tp);
                    wave(c, xr, cy, ink == GREEN && e >= 0 ? 1 : 0, tint(ink, al));
                    return;
                }
                case APP_CALL: {
                    AppCalls.C app = AppCalls.ongoing();
                    if (app == null) return;
                    G.draw(c, G.PHONE, l + 17 * d, cy, 14 * d, tint(GREEN, al));
                    Ui.font(13.5f, U.semi, tint(GREEN, al));
                    c.drawText(app.since == 0 ? "Call" : AppCalls.elapsed(app), l + 27 * d, cy + 4.8f * d, Ui.tp);
                    wave(c, xr, cy, 1, tint(GREEN, al));
                    return;
                }
                case MUSIC:
                    cover(c, xl - 10.5f * d, cy - 10.5f * d, 21 * d, 6 * d, al);
                    wave(c, xr, cy, playing ? 1 : 0, tint(WHITE, al));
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
            Ui.text(c, a, x, cy - 2 * d, maxW);
            Ui.font(13.5f, U.regular, tint(subInk, al));
            Ui.text(c, b, x, cy + 17 * d, maxW);
        }

        private void caption(Canvas c, String left, String right, int ink, float al) {
            float l = geo[0] - geo[4] / 2, rt = geo[0] + geo[4] / 2, base = geo[6] + geo[2] / 2 + 4.6f * d;
            Ui.font(12.5f, U.medium, tint(GRAY, al));
            if (left != null) c.drawText(left, l + 24 * d, base, Ui.tp);
            if (right != null) {
                Ui.font(12.5f, U.semi, tint(ink, al), Paint.Align.RIGHT);
                c.drawText(right, rt - 24 * d, base, Ui.tp);
            }
        }

        /** The card: a caption either side of the notch, then one row (music: three) of content. */
        private void expanded(Canvas c, float al) {
            hn = 0;
            float cx = geo[0], l = cx - geo[4] / 2, rt = cx + geo[4] / 2, y0 = geo[6] + geo[2], cy = y0 + 32 * d;
            float bx = rt - 38 * d, step = 54 * d, tx = l + 72 * d;
            switch (kind) {
                case RING:
                case CALL: {
                    Call call = kind == RING ? CallService.ringing() : CallService.current();
                    if (call == null) return;
                    Person who = CallService.person(svc, call);
                    String name = CallService.name(svc, call), num = Tel.pretty(CallService.number(call));
                    Ui.avatar(c, l + 40 * d, cy, 22 * d, who != null ? Ui.initials(who.name) : "", who != null ? Tel.photo(svc, who.photo) : null);
                    if (al < 0.99f) {
                        p.setColor(U.alpha(0xFF000000, 1 - al));
                        c.drawCircle(l + 40 * d, cy, 23 * d, p);
                    }
                    if (kind == RING) {
                        caption(c, "Incoming Call", null, GREEN, al);
                        lines(c, name, who != null ? num : "mobile", tx, cy, bx - step - 30 * d - tx, GRAY, al);
                        disc(c, B_ACCEPT, G.PHONE, bx, cy, GREEN, WHITE, al);
                        disc(c, B_DECLINE, G.PHONE_DOWN, bx - step, cy, RED, WHITE, al);
                    } else {
                        int st = CallService.state(call);
                        long e = CallService.elapsed(call);
                        String status = st == Call.STATE_HOLDING ? "On Hold" : e < 0 ? "Calling\u2026" : Core.time(e, Core.FMT_CALL);
                        caption(c, CallService.held() != null && CallService.active() != null ? "2 Calls" : "Call", status, GREEN, al);
                        lines(c, name, who != null ? num : "mobile", tx, cy, bx - 2 * step - 30 * d - tx, GRAY, al);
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
                    c.drawBitmap(app.chip, l + 18 * d, cy - 22 * d, p);
                    p.setColor(0xFF000000);
                    String sub = app.app + (app.video ? " Video" : " Audio");
                    if (kind == APP_RING) {
                        caption(c, "Incoming Call", null, GREEN, al);
                        lines(c, app.name, sub, tx, cy, bx - (app.decline != null ? step : 0) - 30 * d - tx, GRAY, al);
                        disc(c, B_APP_ACCEPT, G.PHONE, bx, cy, GREEN, WHITE, al);
                        if (app.decline != null) disc(c, B_APP_DECLINE, G.PHONE_DOWN, bx - step, cy, RED, WHITE, al);
                    } else {
                        caption(c, "Call", AppCalls.elapsed(app), GREEN, al);
                        lines(c, app.name, sub, tx, cy, bx - 30 * d - tx, GRAY, al);
                        // Muting and the speaker are the app's own: a tap on the card opens it.
                        if (app.end != null) disc(c, B_APP_END, G.PHONE_DOWN, bx, cy, RED, WHITE, al);
                    }
                    break;
                }
                case ALARM: {
                    RingService rs = RingService.inst;
                    if (rs == null) return;
                    float pulse = 1 + 0.09f * (float) Math.sin(SystemClock.uptimeMillis() % 100000 / 1000f * 9);
                    G.disc(c, G.BELL, l + 40 * d, cy, 22 * d * pulse, tint(0x40FF9F0A, al), tint(ORANGE, al));
                    caption(c, rs.timer ? "Timer" : "Alarm", null, ORANGE, al);
                    float right = rt - 18 * d;
                    pill(c, B_STOP, "Stop", right, cy, ORANGE, 0xFF000000, al);
                    if (rs.canSnooze) pill(c, B_SNOOZE, "Snooze", right - 86 * d, cy, 0x4DFF9F0A, ORANGE, al);
                    lines(c, rs.label, rs.timer ? "Timer finished" : DateFormat.getTimeFormat(svc).format(new Date(rs.since)),
                            tx, cy, right - (rs.canSnooze ? 172 : 86) * d - 8 * d - tx, GRAY, al);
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
                    c.drawCircle(l + 40 * d, cy, 19 * d, p);
                    p.setColor(tint(ORANGE, al));
                    r.set(l + 21 * d, cy - 19 * d, l + 59 * d, cy + 19 * d);
                    c.drawArc(r, -90, 360 * frac, false, p);
                    p.setStyle(Paint.Style.FILL);
                    caption(c, "Timer", paused ? "Paused" : null, GRAY, al);
                    Ui.font(32, Ui.light, tint(paused ? GRAY : ORANGE, al));
                    c.drawText(Core.time(left * 1000000L, Core.FMT_COUNTDOWN), tx, cy + 11 * d, Ui.tp);
                    disc(c, B_CANCEL, G.CLOSE, bx, cy, 0xFF3A3A3C, WHITE, al);
                    disc(c, B_PAUSE, paused ? G.PLAY : G.PAUSE, bx - step, cy, 0x4DFF9F0A, ORANGE, al);
                    break;
                }
                case WATCH: {
                    boolean run = Chrono.swRunning;
                    G.disc(c, G.STOPWATCH, l + 40 * d, cy, 22 * d, tint(0x40FF9F0A, al), tint(ORANGE, al));
                    caption(c, "Stopwatch", Chrono.lapN > 0 ? "Lap " + (Chrono.lapN + 1) : null, GRAY, al);
                    Ui.font(32, Ui.light, tint(run ? WHITE : GRAY, al));
                    c.drawText(Core.time(Chrono.swElapsed(), Core.FMT_STOPWATCH), tx, cy + 11 * d, Ui.tp);
                    disc(c, B_RUN, run ? G.PAUSE : G.PLAY, bx, cy, 0x4DFF9F0A, ORANGE, al);
                    disc(c, B_LAP, run ? G.FLAG : G.CLOSE, bx - step, cy, 0xFF3A3A3C, WHITE, al);
                    break;
                }
                case MUSIC: {
                    caption(c, "Now Playing", null, GRAY, al);
                    cover(c, l + 20 * d, y0 + 4 * d, 50 * d, 11 * d, al);
                    lines(c, title.isEmpty() ? "Not Playing" : title, artist, l + 82 * d, y0 + 28 * d, rt - 62 * d - (l + 82 * d), GRAY, al);
                    wave(c, rt - 36 * d, y0 + 29 * d, playing ? 1 : 0, tint(WHITE, al));
                    // scrubber
                    float sy = y0 + 72 * d;
                    seekL = l + 24 * d;
                    seekR = rt - 24 * d;
                    long pos = position();
                    float frac = seek >= 0 ? seek : duration > 0 ? U.clamp(pos / (float) duration, 0, 1) : 0;
                    float th = (seek >= 0 ? 7 : 5) * d;
                    p.setColor(tint(0x4DFFFFFF, al));
                    c.drawRoundRect(seekL, sy - th / 2, seekR, sy + th / 2, th / 2, th / 2, p);
                    p.setColor(tint(WHITE, al));
                    c.drawRoundRect(seekL, sy - th / 2, seekL + (seekR - seekL) * frac, sy + th / 2, th / 2, th / 2, p);
                    if (duration > 0) {
                        long shown = seek >= 0 ? (long) (seek * duration) : pos;
                        Ui.font(11, U.medium, tint(GRAY, al));
                        c.drawText(Core.time(shown * 1000000L, Core.FMT_CALL), seekL, sy + 17 * d, Ui.tp);
                        Ui.font(11, U.medium, tint(GRAY, al), Paint.Align.RIGHT);
                        c.drawText("-" + Core.time((duration - shown) * 1000000L, Core.FMT_CALL), seekR, sy + 17 * d, Ui.tp);
                        hit(B_SEEK, cx, sy, 0);
                    }
                    // transport
                    float ty = y0 + 116 * d;
                    int[] ids = {B_PREV, B_PLAY, B_NEXT}, gl = {G.PREV, playing ? G.PAUSE : G.PLAY, G.NEXT};
                    for (int i = 0; i < 3; i++) {
                        float x = cx + (i - 1) * 78 * d;
                        if (pressed == ids[i]) {
                            p.setColor(tint(0x33FFFFFF, al));
                            c.drawCircle(x, ty, 24 * d, p);
                        }
                        G.draw(c, gl[i], x, ty, (i == 1 ? 34 : 28) * d, tint(WHITE, al));
                        hit(ids[i], x, ty, 30 * d);
                    }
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
                    if (!banner) collapse();
                    return true;
                case MotionEvent.ACTION_DOWN:
                    downX = x;
                    downY = y;
                    moved = swipedUp = held = false;
                    pressed = open() ? find(x, y) : 0;
                    if (pressed == B_SEEK) seek = U.clamp((x - seekL) / (seekR - seekL), 0, 1);
                    if (!open()) postDelayed(longPress, 380);
                    main.removeCallbacks(autoClose);
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (pressed == B_SEEK) {
                        seek = U.clamp((x - seekL) / (seekR - seekL), 0, 1);
                        invalidate();
                        return true;
                    }
                    if (Math.abs(x - downX) > 12 * d || Math.abs(y - downY) > 12 * d) moved = true;
                    if (downY - y > 22 * d) swipedUp = true;
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    removeCallbacks(longPress);
                    int id = pressed;
                    pressed = 0;
                    invalidate();
                    boolean up = e.getActionMasked() == MotionEvent.ACTION_UP;
                    if (id == B_SEEK) {
                        if (up && mc != null && duration > 0) {
                            try {
                                mc.getTransportControls().seekTo((long) (seek * duration));
                            } catch (RuntimeException ignored) {
                            }
                        }
                        seek = -1;
                        if (!banner) main.postDelayed(autoClose, AUTO_CLOSE_MS);
                        return true;
                    }
                    if (!up || held) return true;
                    if (!open()) {
                        if (!moved) {
                            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                            expand();
                        }
                        return true;
                    }
                    boolean inside = x >= f[0] && x <= f[2] && y >= f[1] && y <= f[3];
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
