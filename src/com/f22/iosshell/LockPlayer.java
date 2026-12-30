package com.f22.iosshell;

import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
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
 * What is playing, on the Lock Screen: between the two round buttons, the title in the clock's glass, through
 * which the cover shows as far as the song has got, over the artist and the three buttons. No card: it lies on the
 * wallpaper. {@link LockScreenView} moves it and hands it touches; {@link LockLight} is the same progress
 * on the wallpaper's ridge.
 *
 * Views of their own, because they change while the clock and the notifications do not: only the light is
 * recorded again on every frame, the title only once its light has moved. Both listen and move only while
 * the Lock Screen can be seen.
 */
final class LockPlayer extends View implements Choreographer.FrameCallback {
    interface Host {
        /** {@link #on} may have changed; `now`: the screen is only just coming on, so without a show. */
        void playerChanged(boolean now);
    }

    static final float HEIGHT = 84; // dp
    static final int NONE = 0, BODY = 1, PREV = 2, PLAY = 3, NEXT = 4, TITLE = 5, LIGHT = 6;
    /** A paused track stays this long, as someone may well want to go on with it. */
    private static final long LINGER_MS = 10 * 60_000;
    private static final long BREATH_MS = 28;
    private static final int WHITE = 0xFFFFFFFF, SOFT = 0xDEFFFFFF, SHADE = 0x52000000;
    /** dp: the title's size when there is room and when there is none, its baseline, the artist's, the buttons. */
    private static final float BIG = 34, SMALL = 18, TITLE_Y = 26, BY_Y = 43, KEYS_Y = 66, KEY_GAP = 56;

    private final Host host;
    private final float d;
    private final Handler main;
    private final Glass glass;
    private final TextPaint name = new TextPaint(Paint.ANTI_ALIAS_FLAG), cover = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG), edge = new TextPaint(Paint.ANTI_ALIAS_FLAG),
            by = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    final LockLight light;

    // the session
    private final MediaSessionManager msm;
    private final ComponentName listener;
    private boolean listening, on, waking;
    private MediaController mc;
    private int state;
    private String title = "", artist = "";
    private long duration, basePos, baseTime;
    private float speed;
    private int artGen;
    /** The colours now, those before them and those they turn into; `turn` 0..1 is how far they have. */
    private final int[] ink = {0xFFECECEC, 0xFFECECEC}, was = ink.clone(), will = ink.clone();
    private float turn = 1;
    private int tint = 0xFFE6F0FF;

    // the drawing
    private CharSequence titleCut = "", artistCut = "";
    private float titleL, titleW;
    /** Lit glass, then clear glass, with the light's edge at x = 0. */
    private LinearGradient fill;
    private final Matrix shift = new Matrix();
    private float drawnAt = -1;
    private String times = "";
    private long shownSec = -1;
    private float clock, energy;
    /** `calm`: nothing but the slow breathing of the light, for which a third of the frames is plenty. */
    private boolean framing, hidden, calm;
    private long last;
    private int pressed;
    /** Where the finger has taken the song, 0..1, or -1; and where it was when the finger took it. */
    private float seek = -1, seekFrom;
    /** Where the light is, and its speed: it glides to wherever the song is, and never jumps. */
    private final float[] glide = {0, 0};
    private boolean gliding;

    LockPlayer(Context c, Host host) {
        super(c);
        this.host = host;
        U.ensure(c);
        d = U.d;
        main = new Handler(c.getMainLooper());
        glass = new Glass(d);
        msm = c.getSystemService(MediaSessionManager.class);
        listener = new ComponentName(c, ShellNotifications.class);
        android.graphics.Typeface tall = android.graphics.Typeface.create("sans-serif-condensed", android.graphics.Typeface.BOLD);
        style(name, tall, BIG, WHITE);
        style(cover, tall, BIG, WHITE);
        style(edge, tall, BIG, WHITE);
        edge.setStyle(Paint.Style.STROKE);
        edge.setStrokeJoin(Paint.Join.ROUND);
        style(by, U.medium, 12.5f, SOFT);
        by.setTextAlign(Paint.Align.CENTER);
        by.setFontFeatureSettings("tnum");
        light = new LockLight(c);
        paints();
    }

    /** The clock's glass, so that the title is cut from the same. */
    void tint(int rgb) {
        tint = rgb;
        paints();
    }

    private void paints() {
        int clear = 0x80000000 | tint & 0xFFFFFF;
        fill = new LinearGradient(-5 * d, 0, 5 * d, 0, LockLight.mix(ink[0], WHITE, 0.25f), clear, Shader.TileMode.CLAMP);
        name.setShader(fill);
        light.ink(ink[0], ink[1]);
        redraw();
    }

    private void redraw() {
        drawnAt = -1;
        invalidate();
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
        shownSec = -1;
        cut();
        loadArt();
    }

    /** The song's colour, from its cover. Until it is there the last one stays: better than a flash of grey. */
    private void loadArt() {
        final MediaController c = mc;
        final int gen = ++artGen;
        final int w = (int) Math.ceil(titleW), h = Math.round(name.getTextSize() * 1.2f);
        cover.setShader(null);
        new Thread(() -> {
            Art a = Art.load(getContext(), c, 24, 24, 0, 0);
            Bitmap b = Art.glass(c, w, h);
            main.post(() -> {
                if (gen != artGen) return;
                if (b != null) {
                    BitmapShader s = new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                    shift.setTranslate(titleL, TITLE_Y * d - 0.95f * name.getTextSize());
                    s.setLocalMatrix(shift);
                    cover.setShader(s);
                }
                System.arraycopy(ink, 0, was, 0, 2);
                System.arraycopy(a.light, 0, will, 0, 2);
                turn = 0;
                frames();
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
        advance();
        redraw();
    }

    private long position() {
        long at = basePos;
        if (state == PlaybackState.STATE_PLAYING) at += (long) ((SystemClock.elapsedRealtime() - baseTime) * speed);
        return Math.max(0, duration > 0 ? Math.min(at, duration) : at);
    }

    // ───────────────────────── touch, from LockScreenView, in our own pixels ─────────────────────────

    int press(float x, float y) {
        pressed = y < 48 * d ? TITLE : BODY;
        for (int i = PREV; i <= NEXT; i++) {
            if (Math.abs(y - KEYS_Y * d) < 21 * d && Math.abs(x - getWidth() / 2f - (i - PLAY) * KEY_GAP * d) < 28 * d) pressed = i;
        }
        invalidate();
        return pressed;
    }

    /** A finger on the light itself, in LockScreenView's pixels. */
    boolean grab(float x, float y) {
        if (duration <= 0 || !light.near(x, y)) return false;
        pressed = LIGHT;
        return true;
    }

    boolean seeking() {
        return seek >= 0;
    }

    /** The finger moves sideways. On the title that takes the song along; false if it means something else. */
    boolean scrub() {
        if (pressed != TITLE && pressed != LIGHT || duration <= 0) return false;
        seek = seekFrom = at();
        return true;
    }

    boolean onBody() {
        return seek < 0 && (pressed == BODY || pressed == TITLE);
    }

    /** dx: how far the finger has gone. The whole song is the screen's width, so the light stays under it. */
    void drag(float dx) {
        seek = U.clamp(seekFrom + dx / Math.max(1, light.getWidth()), 0, 1);
        shownSec = -1;
        frames();
        advance();
        redraw();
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
                else if ((id == TITLE || id == LIGHT) && seek >= 0) {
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
        advance();
        redraw();
    }

    // ───────────────────────── drawing ─────────────────────────

    /** Where LockScreenView wants it this frame. Out of sight, all stands still. */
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
        if (framing && calm && !hidden) { // do not wait for the next breath
            Choreographer.getInstance().removeFrameCallback(this);
            framing = calm = false;
        }
        if (framing || hidden || !listening || energy == 0 && goal() == 0 && !gliding && turn == 1) return;
        framing = true;
        last = 0;
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    public void doFrame(long now) {
        framing = false;
        if (hidden || !listening) return;
        float gone = last == 0 ? 1 / 90f : (now - last) * 1e-9f, dt = Math.min(gone, 1 / 30f);
        last = now;
        float goal = goal();
        energy += (goal - energy) * (1 - (float) Math.exp(-7 * dt));
        if (Math.abs(goal - energy) < 0.004f) energy = goal;
        clock = energy > 0 ? (clock + Math.min(gone, 0.1f)) % Core.LIGHT_LOOP : 0;
        if (turn < 1) {
            turn = Math.min(1, turn + dt / 0.6f);
            for (int i = 0; i < 2; i++) ink[i] = LockLight.mix(was[i], will[i], turn);
            paints();
        }
        float to = at();
        // Under a finger it follows at once; let go, or on to the next song, it takes its time.
        if (gliding) Core.lockSpring(glide, to, seek >= 0 ? 1600 : 170, seek >= 0 ? 80 : 26, dt);
        if (Math.abs(glide[0] - to) < 0.0006f && Math.abs(glide[1]) < 0.02f) settle(to);
        advance();
        if (energy > 0 || goal > 0 || gliding || turn < 1) {
            framing = true;
            boolean moves = gliding || turn < 1 || energy != goal || seek >= 0;
            calm = !moves;
            if (moves) Choreographer.getInstance().postFrameCallback(this);
            else Choreographer.getInstance().postFrameCallbackDelayed(this, BREATH_MS);
        }
    }

    private void settle(float at) {
        glide[0] = at;
        glide[1] = 0;
        gliding = false;
    }

    /** How much of the song is over, 0..1. Without a length (radio) all of it is lit. */
    private float at() {
        return seek >= 0 ? seek : duration > 0 ? position() / (float) duration : 1;
    }

    /** The light moves on every frame; the title only once it would look any different. */
    private void advance() {
        float to = at();
        if (!gliding && Math.abs(to - glide[0]) > 0.004f) {
            gliding = listening && !waking && !hidden;
            if (gliding) frames();
        }
        if (!gliding) settle(to);
        float at = U.clamp(glide[0], 0, 1);
        light.move(at, clock, energy);
        if (Math.abs(at - drawnAt) * titleW >= 0.5f) invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        cut();
        if (w != ow && mc != null && !title.isEmpty()) loadArt(); // cut to the title's size
    }

    /** A long title is set smaller, and only then cut. */
    private void cut() {
        float w = getWidth() - 8 * d;
        if (w <= 0) return;
        name.setTextSize(BIG * d);
        float full = name.measureText(title);
        if (full > w) name.setTextSize(Math.max(SMALL, BIG * w / full) * d);
        titleCut = TextUtils.ellipsize(title, name, w, TextUtils.TruncateAt.END);
        titleW = name.measureText(titleCut, 0, titleCut.length());
        titleL = (getWidth() - titleW) / 2;
        edge.setTextSize(name.getTextSize());
        cover.setTextSize(name.getTextSize());
        artistCut = TextUtils.ellipsize(artist, by, w, TextUtils.TruncateAt.END);
        redraw();
    }

    /** 1:05, not 01:05. */
    private static String clock(long sec) {
        String s = Core.time(sec * 1_000_000_000L, Core.FMT_CALL);
        return s.length() == 5 && s.charAt(0) == '0' ? s.substring(1) : s;
    }

    @Override
    public boolean hasOverlappingRendering() {
        return false; // text over buttons: fading needs no layer
    }

    @Override
    protected void onDraw(Canvas c) {
        float cx = getWidth() / 2f, at = drawnAt = U.clamp(glide[0], 0, 1), y = TITLE_Y * d;

        boolean covered = cover.getShader() != null && turn == 1; // then the plain light keeps under the cover
        shift.setTranslate(titleL + titleW * at + (covered ? -5 : (at * 2 - 1) * 5) * d, 0); // clear at 0, lit at 1, edge and all
        fill.setLocalMatrix(shift);
        edge.setStrokeWidth(2.6f * d);
        edge.setColor(0x57000000);
        c.drawText(titleCut, 0, titleCut.length(), titleL, y + 0.6f * d, edge);
        c.drawText(titleCut, 0, titleCut.length(), titleL, y, name);
        if (cover.getShader() != null) { // over the plain light, which it fades in from
            cover.setAlpha(Math.round(255 * turn));
            c.save();
            c.clipRect(titleL - 2 * d, 0, titleL + titleW * at, 36 * d);
            c.drawText(titleCut, 0, titleCut.length(), titleL, y, cover);
            c.restore();
        }
        edge.setStrokeWidth(0.7f * d);
        edge.setColor(0x40FFFFFF);
        c.drawText(titleCut, 0, titleCut.length(), titleL, y, edge);

        CharSequence under = artistCut;
        if (seek >= 0) {
            long sec = (long) (seek * duration) / 1000;
            if (sec != shownSec) {
                shownSec = sec;
                times = clock(sec) + " / " + clock(duration / 1000);
            }
            under = times;
        }
        by.setColor(SHADE);
        c.drawText(under, 0, under.length(), cx, (BY_Y + 0.9f) * d, by);
        by.setColor(seek >= 0 ? WHITE : SOFT);
        c.drawText(under, 0, under.length(), cx, BY_Y * d, by);

        for (int i = PREV; i <= NEXT; i++) {
            float bx = cx + (i - PLAY) * KEY_GAP * d, s = i == PLAY ? 30 * d : 26 * d, ky = KEYS_Y * d;
            if (pressed == i) {
                p.setColor(0x24FFFFFF);
                c.drawCircle(bx, ky, 19 * d, p);
                s *= 0.9f;
            }
            int icon = i == PREV ? Glass.I_PREV : i == NEXT ? Glass.I_NEXT : playing() ? Glass.I_PAUSE : Glass.I_PLAY;
            glass.icon(c, icon, bx, ky + 1.2f * d, s, 0xFF000000, 0.3f);
            glass.icon(c, icon, bx, ky, s, WHITE, 1);
        }
    }
}
