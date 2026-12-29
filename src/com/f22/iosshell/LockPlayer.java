package com.f22.iosshell;

import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Shader;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.SystemClock;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.Choreographer;
import android.view.View;

/**
 * What is playing, on the Lock Screen: cover, title, the Island's wavy seek bar and the three buttons.
 * {@link LockScreenView} draws the glass under it, moves it and hands it touches.
 *
 * A view of its own, because the wave moves on every frame: only this is recorded again then, not the
 * clock and the notifications. It listens and moves only while the Lock Screen can be seen.
 */
final class LockPlayer extends View implements Choreographer.FrameCallback {
    interface Host {
        /** {@link #on} may have changed; `now`: the screen is only just coming on, so without a show. */
        void playerChanged(boolean now);
    }

    static final float HEIGHT = 158; // dp
    static final int NONE = 0, BODY = 1, PREV = 2, PLAY = 3, NEXT = 4, SEEK = 5;
    /** A paused track stays this long, as someone may well want to go on with it. */
    private static final long LINGER_MS = 10 * 60_000;
    private static final int WHITE = 0xFFFFFFFF, SOFT = 0xB8FFFFFF;

    private final Host host;
    private final float d;
    private final Handler main;
    private final Glass glass;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final TextPaint name = new TextPaint(Paint.ANTI_ALIAS_FLAG), by = new TextPaint(Paint.ANTI_ALIAS_FLAG),
            time = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Squiggle wave = new Squiggle();
    private final float[] bars = new float[5];

    // the session
    private final MediaSessionManager msm;
    private final ComponentName listener;
    private boolean listening, on, waking;
    private MediaController mc;
    private int state;
    private String title = "", artist = "";
    private long duration, basePos, baseTime;
    private float speed, seed;
    private int artGen;
    /** Whose cover it is: kept while the screen is off, so that it is there at once when it comes on. */
    private String artOf = "";
    private Art art = new Art();
    private final Paint cover = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private Shader coverShader;
    private float fade = 1;

    // the drawing
    private CharSequence titleCut = "", artistCut = "";
    private String past = "", left = "";
    private long shownSec = -1;
    private float seekL, seekR;
    private double clock;
    private float energy;
    private boolean framing, hidden;
    private long last;
    private int pressed;
    private float seek = -1;

    LockPlayer(Context c, Host host) {
        super(c);
        this.host = host;
        U.ensure(c);
        d = U.d;
        main = new Handler(c.getMainLooper());
        glass = new Glass(d);
        msm = c.getSystemService(MediaSessionManager.class);
        listener = new ComponentName(c, ShellNotifications.class);
        style(name, U.semi, 16, WHITE);
        style(by, U.regular, 14, SOFT);
        style(time, U.medium, 11.5f, SOFT);
        time.setFontFeatureSettings("tnum"); // or the bar between them would twitch every second
    }

    private void style(TextPaint t, android.graphics.Typeface f, float size, int color) {
        t.setTypeface(f);
        t.setTextSize(size * d);
        t.setColor(color);
    }

    /** Whether there is anything to show. */
    boolean on() {
        return on;
    }

    MediaController controller() {
        return mc;
    }

    // ───────────────────────── the session ─────────────────────────

    @Override
    public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        if (visible == listening) return;
        if (visible) {
            try {
                msm.addOnActiveSessionsChangedListener(sessions, listener, main);
                listening = true;
                bind(Media.pick(msm.getActiveSessions(listener)));
            } catch (RuntimeException e) {
                listening = false; // no notification access: nothing to show either
            }
            energy = playing() ? 1 : 0;
            waking = true;
            check(true);
            waking = false;
        } else {
            stop();
        }
    }

    /** Off screen for now, or for good. */
    void stop() {
        if (listening) {
            listening = false;
            msm.removeOnActiveSessionsChangedListener(sessions);
        }
        bind(null);
        main.removeCallbacks(recheck);
        framing = false;
        Choreographer.getInstance().removeFrameCallback(this);
        pressed = NONE;
        seek = -1;
    }

    private final MediaSessionManager.OnActiveSessionsChangedListener sessions = l -> {
        bind(Media.pick(l));
        check(false);
    };

    private final MediaController.Callback callback = new MediaController.Callback() {
        @Override
        public void onPlaybackStateChanged(PlaybackState s) {
            boolean was = playing();
            read(s);
            if (was != playing()) repick(); // another app may have taken over
            check(false);
        }

        @Override
        public void onMetadataChanged(MediaMetadata m) {
            read(m);
            check(false);
        }

        @Override
        public void onSessionDestroyed() {
            bind(null);
            repick();
            check(false);
        }
    };

    private void repick() {
        try {
            bind(Media.pick(msm.getActiveSessions(listener)));
        } catch (RuntimeException ignored) {
        }
    }

    private void bind(MediaController c) {
        if (mc != null && c != null && mc.getSessionToken().equals(c.getSessionToken())) return;
        if (mc != null) {
            try {
                mc.unregisterCallback(callback);
            } catch (RuntimeException ignored) {
            }
        }
        mc = c;
        artGen++;
        if (c == null) {
            state = PlaybackState.STATE_NONE;
            return; // the text stays for as long as the card needs to leave
        }
        title = artist = "";
        duration = 0;
        try {
            c.registerCallback(callback, main);
            read(c.getPlaybackState());
            read(c.getMetadata());
        } catch (RuntimeException ignored) {
        }
    }

    private void read(PlaybackState s) {
        state = s == null ? PlaybackState.STATE_NONE : s.getState();
        basePos = s == null ? 0 : s.getPosition();
        baseTime = s == null ? 0 : s.getLastPositionUpdateTime();
        speed = s == null ? 0 : s.getPlaybackSpeed();
        shownSec = -1;
        heard(mc, state);
    }

    private static String str(MediaMetadata m, String a, String b) {
        CharSequence s = m.getText(a);
        if (s == null || s.length() == 0) s = m.getText(b);
        return s == null ? "" : s.toString();
    }

    private void read(MediaMetadata m) {
        String t = m == null ? "" : str(m, MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
        if (t.isEmpty()) return; // between two tracks: the old one until the new one has a name
        title = t;
        artist = str(m, MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE);
        duration = m.getLong(MediaMetadata.METADATA_KEY_DURATION);
        seed = Squiggle.seed(title);
        shownSec = -1;
        cut();
        loadArt();
    }

    private void loadArt() {
        final MediaController c = mc;
        final String of = c.getPackageName() + '\n' + title + '\n' + artist;
        final int gen = ++artGen;
        if (!of.equals(artOf)) { // the wrong cover is worse than none
            artOf = of;
            art = new Art();
            coverShader = null;
        }
        final int px = Math.round(52 * d);
        new Thread(() -> {
            Art a = Art.load(getContext(), c, px, px, 0, 0);
            main.post(() -> {
                if (gen != artGen) return;
                boolean fresh = coverShader == null;
                art = a;
                Bitmap b = a.thumb != null ? a.thumb : a.icon;
                coverShader = b == null ? null : new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                if (coverShader != null) {
                    Matrix m = new Matrix();
                    m.setTranslate(14 * d, 14 * d);
                    coverShader.setLocalMatrix(m);
                }
                cover.setShader(coverShader);
                if (fresh) fade = 0;
                frames();
                invalidate();
            });
        }, "lock-art").start();
    }

    // ───────────────────────── swiped away ─────────────────────────

    /**
     * The session the user swiped off the Lock Screen. It plays on and stays away, over songs and nights,
     * until it is started again after a pause. The Island, which always listens, tells of that too.
     */
    private static MediaSession.Token cleared;
    /** Since when the cleared session has been silent; 0 while it plays. */
    private static long silentSince;
    /** Players stop for a moment between two tracks: that is no pause. */
    private static final long PAUSE_MS = 1500;

    static void heard(MediaController c, int state) {
        if (cleared == null || c == null || !cleared.equals(c.getSessionToken())) return;
        boolean plays = state == PlaybackState.STATE_PLAYING;
        long now = SystemClock.elapsedRealtime();
        if (!plays) {
            if (silentSince == 0 && state != PlaybackState.STATE_BUFFERING) silentSince = now;
        } else {
            if (silentSince != 0 && now - silentSince > PAUSE_MS) cleared = null;
            silentSince = 0;
        }
    }

    void dismiss() {
        if (mc == null) return;
        cleared = mc.getSessionToken();
        silentSince = playing() ? 0 : SystemClock.elapsedRealtime();
        check(true);
    }

    private boolean playing() {
        return state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING;
    }

    private boolean wanted() {
        if (mc == null || title.isEmpty() || mc.getSessionToken().equals(cleared)) return false;
        switch (state) {
            case PlaybackState.STATE_NONE:
            case PlaybackState.STATE_STOPPED:
            case PlaybackState.STATE_ERROR:
                return false;
            case PlaybackState.STATE_PAUSED:
                return SystemClock.elapsedRealtime() - baseTime < LINGER_MS;
            default: // playing, or on its way to
                return true;
        }
    }

    private final Runnable recheck = () -> check(true);

    /** Comes at once; leaves only when it is still unwanted a moment later, as players stop between tracks. */
    void check(boolean now) {
        main.removeCallbacks(recheck);
        boolean want = listening && wanted();
        if (want || now) {
            on = want;
            host.playerChanged(waking);
        } else if (on) {
            main.postDelayed(recheck, 700);
        }
        frames();
        invalidate();
    }

    private long position() {
        long at = basePos;
        if (state == PlaybackState.STATE_PLAYING) at += (long) ((SystemClock.elapsedRealtime() - baseTime) * speed);
        return Math.max(0, duration > 0 ? Math.min(at, duration) : at);
    }

    // ───────────────────────── touch, from LockScreenView, in our own pixels ─────────────────────────

    int find(float x, float y) {
        float cx = getWidth() / 2f;
        if (Math.abs(y - 128 * d) < 26 * d) {
            for (int i = PREV; i <= NEXT; i++) if (Math.abs(x - cx - (i - PLAY) * 84 * d) < 38 * d) return i;
        }
        return duration > 0 && Math.abs(y - 90 * d) < 15 * d && x > seekL - 12 * d && x < seekR + 12 * d ? SEEK : BODY;
    }

    int press(float x, float y) {
        pressed = find(x, y);
        if (pressed == SEEK) drag(x);
        invalidate();
        return pressed;
    }

    boolean seeking() {
        return pressed == SEEK;
    }

    boolean onBody() {
        return pressed == BODY;
    }

    void drag(float x) {
        seek = U.clamp((x - seekL) / Math.max(1, seekR - seekL), 0, 1);
        shownSec = -1;
        frames();
        invalidate();
    }

    /** The finger is gone; `ok`: it meant what it pressed. */
    void release(boolean ok) {
        int id = pressed;
        pressed = NONE;
        try {
            if (ok && mc != null) {
                MediaController.TransportControls t = mc.getTransportControls();
                if (id == PREV) t.skipToPrevious();
                else if (id == NEXT) t.skipToNext();
                else if (id == PLAY && playing()) t.pause();
                else if (id == PLAY) t.play();
                else if (id == SEEK && seek >= 0) {
                    basePos = (long) (seek * duration); // stay there until the player reports back
                    baseTime = SystemClock.elapsedRealtime();
                    t.seekTo(basePos);
                }
            }
        } catch (RuntimeException ignored) {
        }
        seek = -1;
        shownSec = -1;
        frames();
        invalidate();
    }

    // ───────────────────────── drawing ─────────────────────────

    /** Where LockScreenView wants it this frame. Out of sight, the wave stands still. */
    void place(float x, float y, float scale, float alpha) {
        boolean gone = alpha <= 0.01f;
        setTranslationX(x);
        setTranslationY(y);
        setScaleX(scale);
        setScaleY(scale);
        setAlpha(gone ? 0 : alpha);
        if (gone == hidden) return;
        hidden = gone;
        frames();
    }

    private float goal() {
        return playing() && seek < 0 ? 1 : 0;
    }

    private void frames() {
        if (framing || hidden || !listening || energy == 0 && goal() == 0 && fade == 1) return;
        framing = true;
        last = 0;
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    public void doFrame(long now) {
        framing = false;
        if (hidden || !listening) return;
        float dt = last == 0 ? 1 / 90f : Math.min((now - last) * 1e-9f, 1 / 30f);
        last = now;
        float goal = goal();
        energy += (goal - energy) * (1 - (float) Math.exp(-7 * dt));
        if (Math.abs(goal - energy) < 0.004f) energy = goal;
        clock = energy > 0 ? clock + dt : 0;
        fade = Math.min(1, fade + dt / 0.25f);
        invalidate();
        if (energy > 0 || goal > 0 || fade < 1) {
            framing = true;
            Choreographer.getInstance().postFrameCallback(this);
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        cut();
    }

    private void cut() {
        float w = getWidth() - (78 + 56) * d;
        if (w <= 0) return;
        titleCut = TextUtils.ellipsize(title, name, w, TextUtils.TruncateAt.END);
        artistCut = TextUtils.ellipsize(artist, by, w, TextUtils.TruncateAt.END);
    }

    /** 1:05, not 01:05. */
    private static String clock(long sec) {
        String s = Core.time(sec * 1_000_000_000L, Core.FMT_CALL);
        return s.length() == 5 && s.charAt(0) == '0' ? s.substring(1) : s;
    }

    @Override
    public boolean hasOverlappingRendering() {
        return false; // text, bar and buttons side by side: fading needs no layer
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), cx = w / 2;

        p.setColor(0x24FFFFFF);
        if (coverShader == null || fade < 1) c.drawRoundRect(14 * d, 14 * d, 66 * d, 66 * d, 11 * d, 11 * d, p);
        if (coverShader != null) {
            cover.setAlpha(Math.round(255 * fade));
            c.drawRoundRect(14 * d, 14 * d, 66 * d, 66 * d, 11 * d, 11 * d, cover);
        }
        c.drawText(titleCut, 0, titleCut.length(), 78 * d, (artistCut.length() == 0 ? 45.5f : 36) * d, name);
        c.drawText(artistCut, 0, artistCut.length(), 78 * d, 56 * d, by);

        Core.nativeBars((float) clock, energy, bars);
        float bw = 2.6f * d, x = w - 18 * d - bars.length * bw - (bars.length - 1) * 2.3f * d;
        p.setColor(art.colors[0]);
        for (float v : bars) {
            float h = Math.max(bw, v * 18 * d) / 2;
            c.drawRoundRect(x, 40 * d - h, x + bw, 40 * d + h, bw / 2, bw / 2, p);
            x += bw + 2.3f * d;
        }

        float y = 90 * d, at = 0, side = 16 * d;
        if (duration > 0) {
            long pos = seek >= 0 ? (long) (seek * duration) : position();
            at = pos / (float) duration;
            if (pos / 1000 != shownSec) {
                shownSec = pos / 1000;
                past = clock(shownSec);
                left = "-" + clock(duration / 1000 - shownSec);
                float room = side + Math.max(time.measureText(past), time.measureText(left)) + 10 * d;
                seekL = room;
                seekR = w - room;
            }
            c.drawText(past, side, y + 4.2f * d, time);
            c.drawText(left, w - side - time.measureText(left), y + 4.2f * d, time);
        } else {
            seekL = side;
            seekR = w - side;
        }
        wave.draw(c, p, seekL, seekL + (seekR - seekL) * at, seekR, y, energy, clock, seed, seek >= 0,
                art.colors[0], 0x4DFFFFFF, d);

        for (int i = PREV; i <= NEXT; i++) {
            float bx = cx + (i - PLAY) * 84 * d, s = i == PLAY ? 34 * d : 30 * d;
            if (pressed == i) {
                p.setColor(0x24FFFFFF);
                c.drawCircle(bx, 128 * d, 25 * d, p);
                s *= 0.9f;
            }
            glass.icon(c, i == PREV ? Glass.I_PREV : i == NEXT ? Glass.I_NEXT : playing() ? Glass.I_PAUSE : Glass.I_PLAY,
                    bx, 128 * d, s, WHITE, 1);
        }
    }
}
