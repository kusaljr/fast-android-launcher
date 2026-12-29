package com.f22.iosshell;

import java.util.Calendar;

/**
 * The whole JNI surface of libiosshell.so (rust_core/src): one library and one class for the
 * Home Screen, the Liquid Glass shade and the Lock Screen.
 */
final class Core {
    static {
        System.loadLibrary("iosshell");
    }

    private Core() {}

    // ───────────────────────── shared (sys.rs) ─────────────────────────

    /**
     * The one spring. Advances state = {position, velocity} in place with the exact closed-form
     * solution of a damped spring (stable at any frame time). omega = sqrt(stiffness); zeta >= 1 is
     * critically damped. Returns 1 while moving; at rest the state is snapped onto the target.
     */
    static native int nativeSpring(float[] state, float target, float omega, float zeta, float dt, float eps);

    /** Home Screen form: stiffness instead of omega; true once at rest. */
    static boolean spring(float[] state, float target, float stiffness, float zeta, float dt, float eps) {
        return nativeSpring(state, target, (float) Math.sqrt(stiffness), zeta, dt, eps) == 0;
    }

    /** Lock Screen form: stiffness + damping coefficient, never reports rest. */
    static void lockSpring(float[] state, float target, float stiffness, float damping, float dt) {
        float omega = (float) Math.sqrt(stiffness);
        nativeSpring(state, target, omega, damping / (2f * omega), dt, 0f);
    }

    /** UIScrollView's rubber band: signed distance past an edge, approaching dim. */
    static native float nativeRubber(float over, float dim);

    /** Hands the allocator's free pages back to the kernel (bionic M_PURGE). */
    static native void nativeTrim();

    // ───────────────────────── Home Screen (home.rs) ─────────────────────────

    /** Indices into {@code labels}, best match first. */
    static native int[] nativeSearchApps(String[] labels, String[] pkgs, String query);

    static final int FOLDER_HEAD = 8, FOLDER_MAX = 64;

    /**
     * One frame of an App Library category growing out of its card (p 0) into the panel in the middle
     * of the screen (p 1). geo = card {left, top, side, radius}, {padding, gap, small gap}, panel {left,
     * top, right, bottom, radius}, grid {column width, icon, top padding, row height, scroll}.
     * out = {left, top, right, bottom, radius, titleAlpha, titleDrop, labelAlpha}, then {x, y, size}
     * for each of the n icons. Returns how many of those there are.
     */
    static native int nativeFolder(float p, int n, float[] geo, float[] out);

    /**
     * The Home Screen arriving after an unlock, t seconds in. geo = {middle x, y, distance to the corners,
     * how far down the dock starts}, then the middle {x, y} of each of n blocks; out = {dx, dy, scale,
     * alpha} for each, then the dock's {dy, alpha}. False once everything is in its place.
     */
    static native boolean nativeReveal(float t, int n, float[] geo, float[] out);

    /**
     * One of our own apps shrinking from the full screen into its icon, t seconds in. geo = {screen width,
     * height, its corner radius, middle x, y of the icon, its side, its corner radius, 1 if there is one};
     * out = {left, top, right, bottom, corner radius, picture alpha, icon alpha, how far back Home still
     * is}. False once it is down.
     */
    static native boolean nativeLand(float t, float[] geo, float[] out);

    /** Superellipse (n = 4.6) outline as x0,y0,x1,y1,... in a size x size box. */
    static native float[] nativeSquirclePoints(float size, int segments);

    /** In-place frosted-glass blur + saturation boost of an ARGB buffer. */
    static native void nativeBlur(int[] argb, int w, int h, int radius, float saturation);

    /** 0 Social, 1 Finance, 2 Entertainment, 3 Utilities, 4 Productivity, 5 Other. */
    static native int nativeAppCategory(String pkg, String label, int systemCategory);

    // ───────────────────────── bundled apps (calc.rs, apps.rs) ─────────────────────────

    /** Evaluates a calculator expression into out[0]. 0 ok, 1 syntax error, 2 undefined / overflow. */
    static native int nativeCalc(String expr, int deg, double[] out);

    /** Display form: at most sig (1..15) significant digits, optional thousands separators, d.dddE±x when it will not fit. */
    static native String nativeCalcFmt(double v, int sig, int group);

    /** Keypad (T9) matches of the typed digits against contact names and numbers, best first. */
    static native int[] nativeT9(String[] names, String[] numbers, String digits);

    /** Full-text search: pairs of (note index, offset of the first hit in the body or -1), best first. */
    static native int[] nativeSearchNotes(String[] titles, String[] bodies, String query);

    /** out = {words, characters, lines}. */
    static native void nativeTextStats(String text, int[] out);

    static final int FMT_STOPWATCH = 0, FMT_COUNTDOWN = 1, FMT_CALL = 2, FMT_TENTHS = 3;

    /** Writes a duration into out without allocating; returns the length. */
    static native int nativeFmtTime(long nanos, int mode, char[] out);

    /** Fastest lap | slowest lap << 16 among the first n, or -1 when there is nothing to compare. */
    static native int nativeLapStats(long[] laps, int n);

    /** Days until an alarm next rings. dow 0 = Sunday, bit d of mask repeats on day d, mask 0 = once. */
    static native int nativeNextAlarm(int dow, int nowMin, int alarmMin, int mask);

    private static final char[] TIME = new char[24];

    /** UI thread only. */
    static String time(long nanos, int mode) {
        return new String(TIME, 0, nativeFmtTime(nanos, mode, TIME));
    }

    // ───────────────────────── Dynamic Island (island.rs) ─────────────────────────

    /**
     * Steps the morph springs state = {height p, v, width q, v} towards target (0 compact, 1 expanded) and writes
     * out = {left, top, right, bottom, radius, compactAlpha, expandedAlpha, expandedScale} for
     * geo = {cx, compactW, compactH, compactTop, expandedW, expandedH, expandedTop, expandedRadius}.
     * Returns 1 while moving.
     */
    static native int nativeIsland(float[] state, float target, float dt, float[] geo, float[] out);

    /**
     * The status bar's clock and its battery group either side of the Island, for {@link ShellService#ear}.
     * Steps state = {out 0..1, velocity} towards shown. geo = {room left, right of the Island, where they
     * stand without one, least}, each as {left, right} and measured from that side of the screen;
     * out = {left x, right x, alpha, scale}. True while they move by themselves.
     */
    static native boolean nativeEars(float[] state, float shown, float dt, float[] geo, float[] out);

    /** The open card becomes another one: carries nativeIsland's state over from one geo to the other, size unchanged. */
    static native void nativeReshape(float[] state, float[] from, float[] to);

    /** Sizes of nativeLiquid's state and out; SITES, LIQUID and OUTLINE in island.rs. */
    static final int LIQUID_SITES = 64, LIQUID = LIQUID_SITES * 2 + 2, OUTLINE = 4 + LIQUID_SITES * 6;

    /**
     * One frame of the Island's liquid surface around frame (nativeIsland's out). touch = {x, y down,
     * dx, dy dragged since, 1 while down}; lim is about how far the surface may stray, d the density.
     * out = {reach outwards, inwards, start x, y, then per site two control points and an end}.
     * Returns 1 until it is at rest and the outline is the plain rounded rectangle.
     */
    static native int nativeLiquid(float[] state, float[] frame, float[] touch, float lim, float d, float dt, float[] out);

    /** Equalizer / waveform bar heights (0..1) at time t; energy 1 playing, 0 flat. */
    static native void nativeBars(float t, float energy, float[] out);

    /** Seconds after which nativeSquiggle's t may start over unnoticed; SQUIGGLE_LOOP in island.rs. */
    static final int SQUIGGLE_LOOP = 100;

    /**
     * Wavy seek bar from x0 to the thumb at x1: y offsets every step pixels from x0, the last one
     * at x1 itself. seed (0..1) gives each song its own wave. Returns how many.
     */
    static native int nativeSquiggle(float x0, float x1, float step, float len, float amp, float t, float seed, float[] out);

    /** Colours of the music card from (up to 1024) pixels of the art: out = {accent, ink on it, shade}. */
    static native void nativePalette(int[] argb, int[] out);

    // ───────────────────────── calls in other apps (calls.rs) ─────────────────────────

    static final int CALL_CATEGORY = 1, CALL_LIVE = 2, CALL_FULL = 4, CALL_ANSWER = 8, CALL_DECLINE = 16, CALL_END = 32;

    /**
     * Reads a notification: 0 no call, else 1 ringing / 2 under way, plus the 1-based index of the
     * button that answers << 4, declines << 8, hangs up << 12. flags: CALL_*.
     */
    static native int nativeCallNote(int style, int flags, String[] buttons);

    /**
     * One frame of the incoming call screen. state is 7 floats, {knob, velocity, ...}; drag is the knob
     * under the finger, or -1. out = {knob, hintAlpha, shimmer, ring1, alpha1, ring2, alpha2,
     * contentAlpha, contentRise, taken}. Returns 1 while a spring moves.
     */
    static native int nativeCallFrame(float[] state, float drag, int taken, float dt, float[] out);

    /** 1 if letting go of the knob here answers. */
    static native int nativeCallRelease(float knob, float velocity);

    // ───────────────────────── Liquid Glass shade (shade.rs) ─────────────────────────

    static final int N_EL = 22, MAXN = 24, MAXS = 64;
    static final int HDR = 32, EL = 8, CARD_BASE = HDR + N_EL * EL, CARD = 7;
    /** Focus card block: on, x, y, w, h, radius, recede, hot row, hot glow, full w, full h, header h,
     *  row h, full x, full y, opening. */
    static final int FOCUS_BASE = CARD_BASE + MAXN * CARD, FOCUS_LEN = 16;
    static final int OUT_LEN = FOCUS_BASE + FOCUS_LEN;

    static final int POD = 0, AIR = 1, CELL = 2, WIFI = 3, BT = 4, MEDIA = 5, PREV = 6, PLAY = 7,
            NEXT = 8, BRIGHT = 9, VOL = 10, FLASH = 11, ROT = 12, DND = 13, BATT = 14, CAM = 15,
            CALC = 16, CLOCK = 17, SETT = 18, MIRROR = 19, POWER = 20, CLEAR = 21;

    static final int EV_OPEN = 1, EV_TAP = 2, EV_TAP_CARD = 3, EV_SLIDER = 4, EV_SLIDER_END = 5,
            EV_PRESS = 6, EV_FOCUS = 7, EV_FOCUS_HOT = 8;
    static final int F_ANIM = 1, F_CLOSED = 2, F_DISMISS = 4, F_CONTENT = 8, F_FOCUS = 16;

    static final int SIDE_NC = 1, SIDE_CC = 2;

    /** Lays out both pages for a screen; fills info[16] with the shared metrics. */
    static native void nativeInit(float w, float h, float density, float statusBar, float[] info);

    /** Gesture state machine. src: 0 sheet, 1 left edge strip, 2 right edge strip. Returns an EV_* word. */
    static native int nativeTouch(int src, int action, float x, float y, long timeMs);

    /** Steps every spring and writes the frame block. Returns F_* flags. */
    static native int nativeFrame(long frameTimeNanos, float[] out);

    /** Liquid edge as two triangle grids (erase grid, then glass lip grid), see shade.rs. */
    static final int MESH_COLS = 33, MESH_ER = 3, MESH_GR = 8;

    static native void nativeEdgeMesh(float[] eraseV, int[] eraseC, float[] lipV, int[] lipC);

    static native void nativeOpen(int side);

    static native void nativeClose(int instant);

    /**
     * The finger has rested on a control: takes the press off the tap path. Returns the control id
     * (for a slider, its value x 10000 in the bits above 8), or -1 if there is nothing to expand.
     */
    static native int nativeLongPress();

    /** Grows a glass card with {@code rows} action rows out of the control; re-fits it if already open. */
    static native void nativeFocusOpen(int id, int rows);

    static native void nativeFocusClose();

    static native void nativeSetActive(int id, int on, int instant);

    static native void nativeSetSlider(int slider, float value, int instant);

    static native void nativeSetCards(int n, int[] ids, float[] heights, int[] flags, int animate);

    static native int nativePollDismiss(int[] outIds);

    static native void nativeClearAll();

    static native int nativeSquirclePath(float w, float h, float r, float[] out);

    static native int nativeIconPath(int id, float[] out);

    static native void nativeSortNotifications(int n, int[] bucket, int[] pkg, long[] when, int[] order);

    static native float nativeCurve(int dir, float v);

    /**
     * Reads a screenshot's HardwareBuffer directly (AHardwareBuffer_lock), box-downsamples it to
     * fw x fh, frosts it, and writes ARGB into out. No Bitmap copy and no GPU context involved.
     */
    static native int nativeFrostBuffer(android.hardware.HardwareBuffer hb, int[] out, int fw, int fh, int radius);

    /** Status-bar tint straight from a screenshot buffer: 1 dark glyphs, 0 light, -1 unreadable. */
    static native int nativeBarTintBuffer(android.hardware.HardwareBuffer hb, int statusBar, int logicalW, int wasDark);

    // ───────────────────────── Lock Screen + calendar (lock.rs) ─────────────────────────

    /** out = {contentAlpha, contentScale, cardParallax, scrimFade, controlsAlpha}. */
    static native void nativeSwipeChoreography(float progress, float[] out);

    /** The padlock's offset (-1..1) t seconds after a finger was not recognised; 2 once it is over. */
    static native float nativeShake(float t);

    /** See lock.rs for the array layouts. */
    static native float nativeLayoutCards(float[] in, int apps, float p, float scroll,
            float restBottom, float listTop, float cardH, float gap, float peek, float header, float[] out);

    /**
     * Reads a small copy of the wallpaper: finds the skyline, fits the clock's height to it and masks
     * the subject in front of it. top, left, right bound the clock as fractions. For out see
     * {@link LockWall}; the return value is the number of mask rows, 0 for no depth effect.
     */
    static native int nativeWallpaper(int[] argb, int w, int h, float top, float left, float right,
            float[] out, byte[] mask);

    /** Clock bottom above a resting deck of that many cards, nc of the way to compact. */
    static native float nativeClockBottom(int cards, float full, float compact,
            float restBottom, float cardH, float gap, float peek, float nc);

    /**
     * Outlines of the tall clock around x = 0, y = 0..h, as a command stream (see Pen in lock.rs) of at
     * most 512 floats led by the stroke weight. pad keeps a leading zero. Returns its length.
     */
    static native int nativeClock(int hour, int minute, int pad, float maxW, float h, float[] out);

    /** One frame of list momentum on state = {position, velocity}, in place. */
    static native void nativeScrollStep(float[] state, float max, float dt);

    /** "Monday, Dec 28 · १३ पुष". month 1..12, dayOfWeek 0 = Sunday. */
    static native String nativeFormatDate(int year, int month, int day, int dayOfWeek);

    /** Bikram Sambat date: out = {year, month 0..11, day, month length}; 0 when outside the table. */
    static native int nativeBs(long epochDay, int[] out);

    // ───────────────────────── Nepali patro (sky.rs) ─────────────────────────

    /** out = {tithi 0..29, nakshatra 0..26, sunrise, sunset in minutes} for Kathmandu. */
    static native void nativePatro(long epochDay, int[] out);

    static final int PATRO_MONTH = 75;

    /**
     * out = {first day since 1970, days, number of events, the tithi of each of 32 days, then
     * day << 8 | event for each event}. False outside the table.
     */
    static native boolean nativePatroMonth(int year, int month, int[] out);

    static String formatDateNow() {
        Calendar cal = Calendar.getInstance();
        return nativeFormatDate(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH), cal.get(Calendar.DAY_OF_WEEK) - 1);
    }

    // ───────────────────────── Camera (camera.rs) ─────────────────────────

    /** A capture session: the frames of one shutter press. Free it with {@link #nativeCamFree}. */
    static native long nativeCamNew();

    static native void nativeCamFree(long session);

    /**
     * Copies the crop (cx, cy, cw, ch) of one YUV_420_888 image out of its direct plane buffers
     * (row and pixel strides as the Image reports them); the Image can be closed on return.
     * flags: 1 = stack (align to the first frame and add to the running sum right away, which
     * is how Night, HDR and a 40 frame Astro capture all cost the same memory), 2 = also
     * remove hot pixels (Astro). Without flags up to three frames are kept as they are: a
     * single shot, or the EV bracket of HDR+. Returns the frames taken so far, or < 0.
     */
    static native int nativeCamAdd(long session, java.nio.ByteBuffer y, java.nio.ByteBuffer u, java.nio.ByteBuffer v,
            int yStride, int uvStride, int uvPixel, int w, int h, int cx, int cy, int cw, int ch, int flags);

    /**
     * Merges the session and finishes it (noise reduction, portrait blur, tone, colour profile,
     * sharpening) into nv21 (the crop turned upright, w * h * 3 / 2 bytes, ready for YuvImage) and
     * thumb, a small ARGB_8888 bitmap of the same shape with even sides.
     * params = {mode (0 photo, 1 night, 2 portrait, 3 astro), hdr (0, 1, 2 = EV bracket),
     * profile (0 Pixel Natural, 1 Vivid, 2 Leica Moody, 3 Monochrome), sharpness (0..2),
     * rotation (clockwise degrees), mirror, faces, then left, top, right, bottom of each face as
     * fractions of the frame}. Returns 1.
     */
    /** Ingests one RGBA_8888 bitmap (a decoded JPEG) as the session's single frame. Returns < 0 on error. */
    static native int nativeCamAddBitmap(long session, android.graphics.Bitmap src);

    static native int nativeCamFinish(long session, float[] params, byte[] nv21, android.graphics.Bitmap thumb);

    /** Milliseconds the last finish spent in stage i: merge, luma NR, chroma NR, portrait, tone, sharpen, output, ... */
    static native int nativeCamStage(int i);

    /** 0..100 through the finish that is running. */
    static native int nativeCamProgress();
}
