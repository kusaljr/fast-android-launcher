package com.f22.iosshell;

import android.Manifest;
import android.app.KeyguardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SurfaceTexture;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.MediaActionSound;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.util.Size;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.TextureView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.FrameLayout;

/**
 * Camera. Camera2 and the pictures live in {@link Cam}; the photography is the Rust core's
 * (camera.rs): HDR+ exposure fusion, the Night and Astrophotography stacks, portrait blur and the
 * colour profiles. This class is the viewfinder and its controls: one TextureView under one
 * custom view that draws everything else and springs it about.
 */
public final class CameraActivity extends AppAct implements Cam.Host, TextureView.SurfaceTextureListener, SensorEventListener {
    static final int MAIN = 0, WIDE = 1, FRONT = 2;

    SharedPreferences prefs;
    Cam cam;
    Cam.Info info;
    String[] lens;
    int lensIx, mode = Cam.PHOTO;
    // Settings, kept in prefs.
    int flash, hdr, timer, aspect, profile, sharp, grid, videoQ, lapse = 1;
    boolean fps60;
    boolean level = true, mirror = true, sound = true, astro;
    // Live state.
    int ev, devRot, countdown, recState, shotGot, shotTotal, jobs;
    float zoom = 1, ori, jitter = 1;
    boolean capturing, flat, steady, ready, resumed, asked;
    long recStart, recPaused, pausedAt;
    Bitmap thumb;
    /** The well's picture from before the shot in flight, should that shot fail. */
    private Bitmap thumbBefore;
    boolean saving;
    Uri lastUri, captureOut;
    boolean lastVideo, forCaller;

    private TextureView tv;
    private CamView view;
    private FrameLayout page;
    private MediaActionSound snd;
    private final float[] grav = new float[3];

    @Override
    boolean forceDark() {
        return true;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("camera", 0);
        flash = prefs.getInt("flash", 0);
        hdr = prefs.getInt("hdr", 1);
        timer = prefs.getInt("timer", 0);
        aspect = prefs.getInt("aspect", 0);
        profile = prefs.getInt("profile", 0);
        sharp = prefs.getInt("sharp", 1);
        grid = prefs.getInt("grid", 0);
        videoQ = prefs.getInt("videoQ", 0);
        level = prefs.getBoolean("level", true);
        mirror = prefs.getBoolean("mirror", true);
        sound = prefs.getBoolean("sound", true);
        astro = prefs.getBoolean("astro", false);
        lapse = Math.max(0, Math.min(Cam.LAPSE.length - 1, prefs.getInt("lapse", 1)));
        fps60 = prefs.getBoolean("fps60", false);
        cam = new Cam(this, this);
        lens = cam.lenses();
        // An ultrawide the camera service once refused to open is not offered again.
        if (prefs.getBoolean("wideBad", false)) lens[WIDE] = null;
        intent(getIntent());
        page = new FrameLayout(this);
        page.setBackgroundColor(0xFF000000);
        tv = new TextureView(this);
        tv.setSurfaceTextureListener(this);
        page.addView(tv, new FrameLayout.LayoutParams(1, 1));
        view = new CamView(this);
        page.addView(view, new FrameLayout.LayoutParams(-1, -1));
        push(page, false);
        if (!locked()) loadThumb();
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        intent(i);
        view.modeChanged();
        if (resumed) reopen();
    }

    private void intent(Intent i) {
        String a = i == null ? null : i.getAction();
        forCaller = MediaStore.ACTION_IMAGE_CAPTURE.equals(a) || MediaStore.ACTION_IMAGE_CAPTURE_SECURE.equals(a);
        captureOut = forCaller ? (Uri) i.getParcelableExtra(MediaStore.EXTRA_OUTPUT) : null;
        if (MediaStore.INTENT_ACTION_VIDEO_CAMERA.equals(a)) mode = Cam.VIDEO;
        else if (a != null && !Intent.ACTION_MAIN.equals(a) && video()) mode = Cam.PHOTO;
        if (MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE.equals(a)) {
            // Over the keyguard: nothing taken before this visit is shown or opened.
            thumb = null;
            lastUri = null;
        }
        sync();
    }

    boolean locked() {
        KeyguardManager km = getSystemService(KeyguardManager.class);
        return km != null && km.isKeyguardLocked();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        SensorManager sm = getSystemService(SensorManager.class);
        Sensor acc = sm == null ? null : sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (acc != null) sm.registerListener(this, acc, SensorManager.SENSOR_DELAY_GAME);
        if (!has(this, Manifest.permission.CAMERA)) {
            if (!asked) {
                asked = true;
                requestPermissions(new String[] {Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO}, 1);
            }
            view.toast("Allow camera access to take photos", 0);
            return;
        }
        reopen();
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        if (has(this, Manifest.permission.CAMERA)) {
            view.toast(null, 0);
            if (resumed) reopen();
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        ready = false;
        cancelCountdown();
        SensorManager sm = getSystemService(SensorManager.class);
        if (sm != null) sm.unregisterListener(this);
        // Stops a recording and saves it; a capture in flight keeps the frames it has.
        cam.close();
        capturing = false;
        recState = 0;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        cam.release();
        if (snd != null) snd.release();
        super.onDestroy();
    }

    @Override
    boolean onBack() {
        return view.closePanel();
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_CAMERA) {
            if (e.getRepeatCount() == 0) shutter();
            return true;
        }
        return super.onKeyDown(code, e);
    }

    @Override
    public boolean onKeyUp(int code, KeyEvent e) {
        return code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_UP || super.onKeyUp(code, e);
    }

    // ───────────────────────── viewfinder ─────────────────────────

    /** Video, Slow-mo or Time-lapse. */
    boolean video() {
        return Cam.kind(mode) != Cam.K_STILL;
    }

    boolean wide() {
        return video() || aspect == 1;
    }

    /** The view has decided where the picture goes: the TextureView takes exactly that shape, so nothing is stretched. */
    void place(RectF r) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) tv.getLayoutParams();
        int w = Math.round(r.width()), h = Math.round(r.height()), t = Math.round(r.top);
        if (lp.width != w || lp.height != h || lp.topMargin != t) {
            lp.width = w;
            lp.height = h;
            lp.topMargin = t;
            tv.setLayoutParams(lp);
        }
    }

    private void sync() {
        if (cam == null) return;
        cam.mode = mode;
        cam.flash = video() ? (flash == Cam.FL_TORCH ? Cam.FL_TORCH : Cam.FL_OFF) : flash;
        cam.want60 = fps60;
        cam.hdr = hdr;
        cam.ev = ev;
        cam.zoom = zoom;
        cam.astro = astro;
    }

    /** (Re)starts the camera for the current lens, mode and aspect; the viewfinder fades over the gap. */
    void reopen() {
        if (!resumed || !tv.isAvailable() || !has(this, Manifest.permission.CAMERA)) return;
        if (lens[lensIx] == null) lensIx = lens[MAIN] != null ? MAIN : FRONT;
        if (lens[lensIx] == null) {
            view.toast("No camera", 0);
            return;
        }
        sync();
        view.relayout();
        // A TextureView that is still changing shape resets its buffer size when it gets there:
        // open only once it has, from onSurfaceTextureSizeChanged, so the camera's size stands.
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) tv.getLayoutParams();
        if (tv.getWidth() != lp.width || tv.getHeight() != lp.height) return;
        ready = false;
        tv.animate().cancel();
        tv.setAlpha(0.25f);
        cam.open(lens[lensIx], Cam.kind(mode), aspect, mode == Cam.VIDEO && videoQ != 0 ? 720 : 1080, tv.getSurfaceTexture());
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) {
        reopen();
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) {
        reopen();
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture s) {
        cam.close();
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture s) {
    }

    // ───────────────────────── Cam.Host ─────────────────────────

    @Override
    public void camReady(Cam.Info i) {
        info = i;
        ready = true;
        zoom = U.clamp(zoom, i.zoomMin, i.zoomMax);
        tv.animate().alpha(1).setDuration(160).start();
        view.toast(null, 0);
        view.invalidate();
    }

    @Override
    public void camError(String m) {
        Log.w(Cam.TAG, "error: " + m);
        capturing = false;
        failedShot();
        if (lensIx == WIDE) {
            // The hidden ultrawide failed - it would not open, or (this phone) its HAL accepts the
            // session then errors the device the moment it streams: back to the main lens, for good.
            lens[WIDE] = null;
            ready = false;
            prefs.edit().putBoolean("wideBad", true).apply();
            zoom = 1;
            lensIx = MAIN;
            reopen();
            view.toast("Ultra-wide isn\u2019t available on this phone", 2200);
            return;
        }
        view.toast(m, 3000);
    }

    @Override
    public void camFocus(int state) {
        view.focusState(state);
    }

    @Override
    public void camShot(int got, int total, boolean done, boolean ok) {
        shotGot = got;
        shotTotal = total;
        capturing = !done;
        if (done && !ok) {
            failedShot();
            view.toast("Could not take the photo", 2500);
        }
        view.invalidate();
    }

    /** The shot whose viewfinder grab is in the well came to nothing: the well shows the last real picture again. */
    private void failedShot() {
        if (!saving) return;
        saving = false;
        thumb = thumbBefore;
        thumbBefore = null;
        if (view != null) view.invalidate();
    }

    @Override
    public void camThumb(Bitmap t) {
        thumb = t;
        thumbBefore = null;
        view.invalidate();
    }

    @Override
    public void camJobs(int pending) {
        jobs = pending;
        view.invalidate();
    }

    @Override
    public void camSaved(Uri uri, Bitmap t, boolean video, boolean caller) {
        if (caller || forCaller) {
            Intent r = new Intent();
            if (captureOut == null) {
                r.setData(uri);
                r.putExtra("data", t);
                r.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
            setResult(RESULT_OK, r);
            finish();
            return;
        }
        lastUri = uri;
        lastVideo = video;
        saving = false;
        thumbBefore = null;
        if (t != null) thumb = t;
        prefs.edit().putString("last", uri.toString()).putBoolean("lastVideo", video).apply();
        view.popThumb();
    }

    @Override
    public void camRecording(int state) {
        long now = SystemClock.elapsedRealtime();
        if (state == 1 && recState == 0) {
            recStart = now;
            recPaused = 0;
        } else if (state == 2) {
            pausedAt = now;
        } else if (state == 1 && recState == 2) {
            recPaused += now - pausedAt;
        }
        if (state == 0 && recState != 0) play(MediaActionSound.STOP_VIDEO_RECORDING);
        recState = state;
        view.recording(state != 0);
    }

    long recordedMs() {
        long now = recState == 2 ? pausedAt : SystemClock.elapsedRealtime();
        return recState == 0 ? 0 : now - recStart - recPaused;
    }

    // ───────────────────────── actions ─────────────────────────

    void setMode(int m) {
        if (m < 0 || m > Cam.NIGHT || m == mode || recState != 0 || capturing || countdown > 0) return;
        int was = Cam.kind(mode);
        mode = m;
        ev = 0;
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        view.modeChanged();
        cam.unfocus();
        sync();
        if (was != Cam.kind(m)) reopen();
        else cam.update();
    }

    void setLens(int ix, float z) {
        if (recState != 0 && ix != lensIx) return;
        if (capturing || lens[ix] == null) return;
        ev = 0;
        if (ix != lensIx) {
            lensIx = ix;
            zoom = z;
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            reopen();
        } else {
            view.zoomTo(z);
        }
    }

    void setZoom(float z) {
        if (info == null) return;
        zoom = U.clamp(z, info.zoomMin, info.zoomMax);
        cam.zoom = zoom;
        cam.update();
        view.invalidate();
    }

    void setEv(int e) {
        if (info == null) return;
        e = Math.max(info.evMin, Math.min(info.evMax, e));
        if (e == ev) return;
        ev = e;
        cam.ev = e;
        cam.update();
    }

    /** Focus at a point of the viewfinder, (0,0) its top left as the user sees it. */
    void focusAt(float nx, float ny, boolean lock) {
        if (info == null || !ready) return;
        if (info.front) nx = 1 - nx;
        float sx, sy;
        switch (info.orientation) {
            case 270: sx = 1 - ny; sy = nx; break;
            case 180: sx = 1 - nx; sy = 1 - ny; break;
            case 0: sx = nx; sy = ny; break;
            default: sx = ny; sy = 1 - nx; break;
        }
        setEv(0);
        cam.focus(sx, sy, lock);
    }

    /** Clockwise degrees that turn the sensor's frame upright for the way the phone is held. */
    int rotation() {
        if (info == null) return 90;
        return info.front ? (info.orientation - devRot + 360) % 360 : (info.orientation + devRot) % 360;
    }

    void shutter() {
        if (!ready || info == null) return;
        if (video()) {
            if (recState != 0) {
                cam.stopRecord();
            } else if (mode == Cam.SLOMO && info.slowFps == 0) {
                view.toast("Slow-mo isn\u2019t available on this camera", 2200);
            } else {
                play(MediaActionSound.START_VIDEO_RECORDING);
                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                cam.record(rotation(), Cam.LAPSE[lapse]);
            }
            return;
        }
        if (capturing) {
            // Astro: end the stack here and keep what it has gathered.
            if (mode == Cam.NIGHT && astro) {
                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                cam.stopShot();
            }
            return;
        }
        if (countdown > 0) {
            cancelCountdown();
            return;
        }
        if (jobs >= 2) {
            view.toast("Still saving\u2026", 1200);
            return;
        }
        if (timer > 0) {
            countdown = timer == 1 ? 3 : 10;
            view.tick();
            ui.postDelayed(tick, 1000);
        } else {
            fire();
        }
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (--countdown > 0) {
                view.tick();
                ui.postDelayed(this, 1000);
            } else {
                view.invalidate();
                fire();
            }
        }
    };

    void cancelCountdown() {
        ui.removeCallbacks(tick);
        countdown = 0;
        if (view != null) view.invalidate();
    }

    private void fire() {
        if (!ready || capturing) return;
        capturing = true;
        shotGot = 0;
        shotTotal = mode == Cam.NIGHT ? (astro ? Cam.ASTRO_FRAMES : Cam.NIGHT_FRAMES) : mode == Cam.PHOTO && hdr > 0 ? 3 : 1;
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        view.shutterPulse();
        if (!forCaller && tv.getWidth() > 0) {
            // What the viewfinder shows this instant goes into the well at once (a GPU read-back
            // of a few milliseconds); the finished picture replaces it when Rust is done.
            long t0 = SystemClock.elapsedRealtimeNanos();
            Bitmap grab = tv.getBitmap(144, Math.max(2, Math.round(144f * tv.getHeight() / tv.getWidth())));
            if (grab != null) {
                if (!saving) thumbBefore = thumb;
                thumb = grab;
                saving = true;
                view.popThumb();
            }
            Log.i(Cam.TAG, "instant thumbnail in " + (SystemClock.elapsedRealtimeNanos() - t0) / 100_000 / 10f + " ms");
        }
        play(MediaActionSound.SHUTTER_CLICK);
        sync();
        cam.shoot(rotation(), info.front && mirror, profile, sharp, captureOut);
    }

    private void play(int which) {
        if (!sound) return;
        if (snd == null) snd = new MediaActionSound();
        snd.play(which);
    }

    void flip() {
        if (recState != 0 || capturing) return;
        int to = lensIx == FRONT ? MAIN : FRONT;
        if (lens[to] == null) return;
        zoom = 1;
        setLens(to, 1);
    }

    /** A top bar or panel choice changed. */
    void changed(String key, int value) {
        prefs.edit().putInt(key, value).apply();
        sync();
        if (key.equals("aspect") || key.equals("videoQ") || key.equals("fps60")) reopen();
        else cam.update();
        view.invalidate();
    }

    void changed(String key, boolean value) {
        prefs.edit().putBoolean(key, value).apply();
        sync();
        if (key.equals("fps60")) reopen();
        else cam.update();
        view.invalidate();
    }

    void openLast() {
        if (saving) {
            view.toast("Saving\u2026", 1000);
            return;
        }
        if (lastUri == null) return;
        final Intent i = new Intent(Intent.ACTION_VIEW).setDataAndType(lastUri, lastVideo ? "video/mp4" : "image/jpeg")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        final Runnable go = () -> {
            try {
                startActivity(i);
            } catch (RuntimeException e) {
                view.toast("No gallery app", 2000);
            }
        };
        KeyguardManager km = getSystemService(KeyguardManager.class);
        if (km != null && km.isKeyguardLocked()) {
            km.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
                @Override
                public void onDismissSucceeded() {
                    go.run();
                }
            });
        } else {
            go.run();
        }
    }

    private void loadThumb() {
        final String last = prefs.getString("last", null);
        if (last == null) return;
        lastVideo = prefs.getBoolean("lastVideo", false);
        new Thread(() -> {
            try {
                final Uri u = Uri.parse(last);
                final Bitmap b = getContentResolver().loadThumbnail(u, new Size(192, 192), null);
                ui.post(() -> {
                    if (thumb == null) {
                        thumb = b;
                        lastUri = u;
                        view.invalidate();
                    }
                });
            } catch (Exception e) {
                // Deleted since: the well simply stays empty.
            }
        }, "cam-thumb").start();
    }

    // ───────────────────────── accelerometer: rotation, level, stillness ─────────────────────────

    @Override
    public void onSensorChanged(SensorEvent e) {
        float x = e.values[0], y = e.values[1], z = e.values[2];
        float d = Math.abs(x - grav[0]) + Math.abs(y - grav[1]) + Math.abs(z - grav[2]);
        boolean first = grav[0] == 0 && grav[1] == 0 && grav[2] == 0;
        float k = first ? 1 : 0.12f;
        for (int i = 0; i < 3; i++) grav[i] += (e.values[i] - grav[i]) * k;
        // Hand tremor shows as the gap between a reading and its running mean.
        jitter += (d - jitter) * 0.04f;
        boolean still = jitter < 0.075f;
        boolean nowFlat = grav[0] * grav[0] + grav[1] * grav[1] < grav[2] * grav[2] * 0.25f;
        boolean redraw = still != steady || nowFlat != flat;
        steady = still;
        flat = nowFlat;
        if (!flat) {
            // As OrientationEventListener: 0 upright, growing clockwise.
            float a = 90 - (float) Math.toDegrees(Math.atan2(grav[1], -grav[0]));
            a = (a % 360 + 360) % 360;
            if (Math.abs(a - ori) > 0.15f) {
                ori = a;
                redraw |= level;
            }
            float off = Math.abs(((a - devRot) % 360 + 540) % 360 - 180);
            if (off > 60) {
                devRot = Math.round(a / 90f) % 4 * 90;
                view.rotated();
            }
        }
        if (redraw) view.invalidate();
    }

    @Override
    public void onAccuracyChanged(Sensor s, int accuracy) {
    }
}

/** Everything on top of the viewfinder, drawn in one view: bars, strip, shutter, overlays, the settings panel. */
final class CamView extends View {
    private static final int YELLOW = 0xFFFFD60A, RED = 0xFFFF453A, WHITE = 0xFFFFFFFF, DIM = 0x99FFFFFF, GLASS = 0x59000000;
    private static final String[] MODES = {"TIME-LAPSE", "SLO-MO", "VIDEO", "PHOTO", "PORTRAIT", "NIGHT"};
    /** Distance between two modes of the strip, dp. */
    private static final float STEP = 100;
    // Hit targets.
    private static final int NONE = 0, PREVIEW = 1, SHUTTER = 2, THUMB = 3, FLIP = 4, BAR = 10, PILL = 20, STRIP = 30, PINCH = 40, SPEED = 50;
    // Top bar items.
    private static final int B_FLASH = 0, B_HDR = 1, B_ASTRO = 2, B_TIMER = 3, B_ASPECT = 4, B_QUALITY = 5, B_MORE = 6, B_FPS = 7;
    private static final String[] ROWS = {"Colour profile", "Sharpness", "Grid", "Horizon level", "Mirror selfie", "Shutter sound", "Video"};
    private static final String[][] OPTS = {{"Natural", "Vivid", "Leica", "B&W"}, {"Soft", "Balanced", "Crisp"}, {"Off", "3\u00D73", "Golden"},
            {"Off", "On"}, {"Off", "On"}, {"Off", "On"}, {"1080p", "720p"}};

    private final CameraActivity a;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG), bp = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Path path = new Path();
    private final RectF pv = new RectF(), r = new RectF(), panelR = new RectF();
    private final Matrix mx = new Matrix();
    private final float d = U.d;
    private float w, h, barH, shCx, shCy, stripY, pillsY;
    private final int[] bar = new int[8];
    private int nBar;
    private final float[] pillZ = new float[3];
    private final int[] pillLens = new int[3];
    private int nPill;

    private final float[] press = Anim.make(0, 700, 0.7f), panel = Anim.make(0, 420, 0.9f), strip = Anim.make(Cam.PHOTO, 300, 0.9f),
            pulse = Anim.make(0, 260, 1), ret = Anim.make(0, 500, 0.62f), pop = Anim.make(1, 520, 0.55f), rot = Anim.make(0, 220, 0.85f),
            rec = Anim.make(0, 420, 0.8f), vid = Anim.make(0, 300, 0.9f), tickS = Anim.make(1, 420, 0.6f), zoomS = Anim.make(1, 260, 1);

    private boolean panelOpen, zooming;
    private String toast;
    private Bitmap thumbOf;
    private BitmapShader thumbShader;
    // Focus reticle.
    private float fx, fy;
    private int fState = -1;
    private boolean fLock, fShown;
    // Touch.
    private int target, pressed = -1;
    private float downX, downY, pinch0, zoom0;
    private int ev0;
    private boolean moved, longed, evDrag;
    private final int slop;
    private final Runnable hideRet = () -> {
        if (!fLock) {
            fShown = false;
            invalidate();
        }
    };
    private final Runnable clearToast = () -> {
        toast = null;
        invalidate();
    };
    private final Runnable longPress = () -> {
        if (target != PREVIEW || moved) return;
        longed = true;
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        reticle(downX, downY, true);
    };

    CamView(CameraActivity a) {
        super(a);
        this.a = a;
        slop = ViewConfiguration.get(a).getScaledTouchSlop();
        Anim.snap(strip, a.mode);
        Anim.snap(vid, a.video() ? 1 : 0);
    }

    // ───────────────────────── layout ─────────────────────────

    @Override
    protected void onSizeChanged(int nw, int nh, int ow, int oh) {
        w = nw;
        h = nh;
        relayout();
    }

    void relayout() {
        if (w == 0) return;
        barH = 52 * d;
        float ph = w * (a.wide() ? 16f / 9 : 4f / 3);
        float top = barH + ph > h ? Math.max(0, h - ph) : barH;
        pv.set(0, top, w, Math.min(h, top + ph));
        shCx = w / 2;
        shCy = h - 62 * d;
        stripY = h - 128 * d;
        pillsY = Math.min(pv.bottom - 30 * d, stripY - 42 * d);
        a.place(pv);
        invalidate();
    }

    private void layoutBar() {
        nBar = 0;
        if (a.recState != 0) {
            if (a.info != null && a.info.flash) bar[nBar++] = B_FLASH;
            return;
        }
        boolean fl = a.info != null && a.info.flash;
        switch (a.mode) {
            case Cam.VIDEO:
                if (fl) bar[nBar++] = B_FLASH;
                bar[nBar++] = B_QUALITY;
                if (a.info != null && a.info.fps60) bar[nBar++] = B_FPS;
                break;
            case Cam.SLOMO:
            case Cam.TIMELAPSE:
                if (fl) bar[nBar++] = B_FLASH;
                bar[nBar++] = B_QUALITY;
                break;
            case Cam.NIGHT:
                bar[nBar++] = B_ASTRO;
                bar[nBar++] = B_TIMER;
                bar[nBar++] = B_ASPECT;
                break;
            case Cam.PORTRAIT:
                if (fl) bar[nBar++] = B_FLASH;
                bar[nBar++] = B_TIMER;
                bar[nBar++] = B_ASPECT;
                break;
            default:
                if (fl) bar[nBar++] = B_FLASH;
                bar[nBar++] = B_HDR;
                bar[nBar++] = B_TIMER;
                bar[nBar++] = B_ASPECT;
        }
        bar[nBar++] = B_MORE;
    }

    private void layoutPills() {
        nPill = 0;
        if (a.info == null) return;
        if (!a.info.front && a.lens[CameraActivity.WIDE] != null && a.recState == 0) {
            pillZ[nPill] = 0.5f;
            pillLens[nPill++] = CameraActivity.WIDE;
        }
        int own = a.lensIx == CameraActivity.WIDE ? CameraActivity.MAIN : a.lensIx;
        if (a.lensIx != CameraActivity.WIDE || a.recState == 0) {
            pillZ[nPill] = 1;
            pillLens[nPill++] = own;
            if (a.lensIx == CameraActivity.WIDE || a.info.zoomMax >= 2) {
                pillZ[nPill] = 2;
                pillLens[nPill++] = own;
            }
        } else {
            pillZ[nPill] = 0.5f;
            pillLens[nPill++] = CameraActivity.WIDE;
        }
    }

    private int activePill() {
        for (int i = 0; i < nPill; i++) {
            if (pillLens[i] == CameraActivity.WIDE) {
                if (a.lensIx == CameraActivity.WIDE) return i;
            } else if (a.lensIx != CameraActivity.WIDE && ((pillZ[i] == 1) == (a.zoom < 1.95f))) {
                return i;
            }
        }
        return -1;
    }

    private float pillX(int i) {
        return w / 2 + (i - (nPill - 1) / 2f) * 44 * d;
    }

    private float barX(int i) {
        // Recording leaves only the torch; it sits at the left so the timer keeps the centre.
        if (nBar == 1) return w / 6;
        return w * (i + 0.5f) / nBar;
    }

    // ───────────────────────── state from the activity ─────────────────────────

    void toast(String s, int ms) {
        removeCallbacks(clearToast);
        toast = s;
        if (s != null && ms > 0) postDelayed(clearToast, ms);
        invalidate();
    }

    boolean closePanel() {
        if (!panelOpen) return false;
        panelOpen = false;
        Anim.to(this, panel, 0);
        return true;
    }

    void modeChanged() {
        Anim.to(this, strip, a.mode);
        Anim.to(this, vid, a.video() ? 1 : 0);
        fShown = false;
        fLock = false;
        relayout();
    }

    void recording(boolean on) {
        Anim.to(this, rec, on ? 1 : 0);
        invalidate();
    }

    void rotated() {
        // The short way round to the new upright.
        float want = -a.devRot, cur = rot[0];
        while (want - cur > 180) want -= 360;
        while (want - cur < -180) want += 360;
        Anim.to(this, rot, want);
    }

    void shutterPulse() {
        Anim.snap(pulse, 1);
        Anim.to(this, pulse, 0);
    }

    void popThumb() {
        Anim.snap(pop, 0.6f);
        Anim.to(this, pop, 1);
    }

    void tick() {
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        Anim.snap(tickS, 1.5f);
        Anim.to(this, tickS, 1);
    }

    void zoomTo(float z) {
        Anim.snap(zoomS, a.zoom);
        zooming = true;
        Anim.to(this, zoomS, z);
    }

    void focusState(int s) {
        if (s == 0) {
            if (!fLock) fShown = false;
            fLock = false;
            fShown = false;
        } else {
            fState = s;
            fLock = s == 3;
            removeCallbacks(hideRet);
            if (!fLock) postDelayed(hideRet, 2600);
        }
        invalidate();
    }

    private void reticle(float x, float y, boolean lock) {
        fx = x;
        fy = y;
        fShown = true;
        fLock = false;
        fState = lock ? -2 : -1;
        removeCallbacks(hideRet);
        Anim.snap(ret, 1.5f);
        Anim.to(this, ret, 1);
        a.focusAt((x - pv.left) / pv.width(), (y - pv.top) / pv.height(), lock);
        invalidate();
    }

    // ───────────────────────── drawing ─────────────────────────

    private void text(Canvas c, String s, float x, float y, float size, int color, boolean bold) {
        Ui.font(size, bold ? U.semi : U.medium, color, Paint.Align.CENTER);
        c.drawText(s, x, y - (Ui.tp.ascent() + Ui.tp.descent()) / 2, Ui.tp);
    }

    private void fill(int color) {
        p.setStyle(Paint.Style.FILL);
        p.setColor(color);
    }

    private void line(int color, float width) {
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setStrokeWidth(width);
        p.setColor(color);
    }

    @Override
    protected void onDraw(Canvas c) {
        if (w == 0) return;
        if (zooming) {
            a.setZoom(zoomS[0]);
            if (zoomS[0] == zoomS[2]) zooming = false;
        }
        layoutBar();
        layoutPills();
        boolean busy = a.capturing || a.jobs > 0 || a.recState != 0 || a.countdown > 0;

        drawOverlay(c);

        // Legibility under the controls that sit on a 16:9 picture.
        if (pv.bottom > stripY - 30 * d) {
            fill(0x66000000);
            c.drawRect(0, stripY - 26 * d, w, h, p);
        }
        drawBar(c);
        drawPills(c);
        drawStrip(c);
        drawShutter(c);
        drawSides(c);
        if (toast != null) {
            Ui.font(14, U.medium, WHITE, Paint.Align.CENTER);
            float tw = Ui.tp.measureText(toast) / 2 + 16 * d, ty = pv.top + pv.height() * 0.42f;
            fill(0xB3000000);
            c.drawRoundRect(w / 2 - tw, ty - 18 * d, w / 2 + tw, ty + 18 * d, 18 * d, 18 * d, p);
            text(c, toast, w / 2, ty, 14, WHITE, false);
        }
        if (panel[0] > 0.002f) drawPanel(c);
        if (busy) postInvalidateOnAnimation();
    }

    private void drawOverlay(Canvas c) {
        c.save();
        c.clipRect(pv);
        if (a.grid != 0) {
            float f = a.grid == 1 ? 1 / 3f : 0.382f;
            line(0x59FFFFFF, Math.max(1, 0.7f * d));
            for (float t : new float[] {f, 1 - f}) {
                c.drawLine(pv.left + pv.width() * t, pv.top, pv.left + pv.width() * t, pv.bottom, p);
                c.drawLine(pv.left, pv.top + pv.height() * t, pv.right, pv.top + pv.height() * t, p);
            }
        }
        float cx = pv.centerX(), cy = pv.centerY();
        if (a.level && !a.flat && a.countdown == 0) {
            float tilt = ((a.ori - a.devRot) % 360 + 540) % 360 - 180;
            boolean ok = Math.abs(tilt) < 1;
            c.save();
            c.rotate(-a.devRot, cx, cy);
            line(0x99FFFFFF, 1.5f * d);
            c.drawLine(cx - 86 * d, cy, cx - 62 * d, cy, p);
            c.drawLine(cx + 62 * d, cy, cx + 86 * d, cy, p);
            c.rotate(-tilt, cx, cy);
            line(ok ? YELLOW : WHITE, (ok ? 2.2f : 1.5f) * d);
            c.drawLine(cx - 54 * d, cy, cx + 54 * d, cy, p);
            c.restore();
        }
        if (fShown) drawReticle(c);
        if (a.countdown > 0) {
            c.save();
            c.rotate(rot[0], cx, cy);
            c.scale(tickS[0], tickS[0], cx, cy);
            Ui.font(120, Ui.light, WHITE, Paint.Align.CENTER);
            Ui.tp.setShadowLayer(12 * d, 0, 0, 0x80000000);
            c.drawText(String.valueOf(a.countdown), cx, cy + 42 * d, Ui.tp);
            Ui.tp.clearShadowLayer();
            c.restore();
        }
        // What the mode is doing, in a line under the top edge.
        String note = null;
        if (a.mode == Cam.SLOMO && a.info != null && a.info.kind == Cam.K_SLOW && a.info.slowFps == 0) {
            note = "Slow-mo isn\u2019t available on this camera";
        } else if (a.mode == Cam.NIGHT && a.astro) {
            if (a.capturing) {
                note = "Stacking " + a.shotGot + " of " + a.shotTotal + " \u00B7 tap to finish";
            } else {
                long ns = a.cam.exposureNs;
                String sh = ns <= 0 ? "" : ns >= 250_000_000L ? String.format(java.util.Locale.US, " \u00B7 %.1f s", ns / 1e9f) : " \u00B7 1/" + Math.max(1, Math.round(1e9f / ns)) + " s";
                note = (a.steady ? "Astro \u00B7 steady" : "Astro \u00B7 rest the phone on something") + sh;
            }
        } else if (a.capturing && a.shotTotal > 1) {
            note = "Hold still";
        }
        if (note != null && a.countdown == 0) {
            Ui.font(13, U.medium, WHITE, Paint.Align.CENTER);
            float tw = Ui.tp.measureText(note) / 2 + 12 * d, ty = pv.top + 26 * d;
            fill(a.mode == Cam.NIGHT && a.astro && a.steady && !a.capturing ? 0xB31E6B2E : 0x99000000);
            c.drawRoundRect(w / 2 - tw, ty - 14 * d, w / 2 + tw, ty + 14 * d, 14 * d, 14 * d, p);
            text(c, note, w / 2, ty, 13, WHITE, false);
        }
        if (pulse[0] > 0.01f) {
            fill(U.alpha(0xFF000000, pulse[0] * 0.85f));
            c.drawRect(pv, p);
        }
        c.restore();
    }

    private void drawReticle(Canvas c) {
        float s = 36 * d * ret[0];
        int col = fState == 2 ? WHITE : YELLOW;
        line(col, 1.3f * d);
        c.drawRoundRect(fx - s, fy - s, fx + s, fy + s, 4 * d, 4 * d, p);
        for (int i = 0; i < 4; i++) {
            float ax = i == 0 ? -s : i == 1 ? s : 0, ay = i == 2 ? -s : i == 3 ? s : 0;
            c.drawLine(fx + ax, fy + ay, fx + ax * 0.84f, fy + ay * 0.84f, p);
        }
        // Exposure: a sun on a rail beside the box; drag up or down anywhere to move it.
        if (a.info != null && a.info.evMax > a.info.evMin) {
            float side = fx + 60 * d < w ? 1 : -1, rx = fx + side * 50 * d;
            float t = a.ev / (float) Math.max(a.info.evMax, -a.info.evMin), sy = fy - t * 44 * d;
            line(U.alpha(col, 0.55f), d);
            if (a.ev != 0) {
                c.drawLine(rx, fy - 52 * d, rx, sy - 10 * d, p);
                c.drawLine(rx, sy + 10 * d, rx, fy + 52 * d, p);
            }
            line(col, 1.3f * d);
            c.drawCircle(rx, sy, 3.6f * d, p);
            for (int i = 0; i < 8; i++) {
                double an = i * Math.PI / 4;
                float ca = (float) Math.cos(an), sa = (float) Math.sin(an);
                c.drawLine(rx + ca * 5.8f * d, sy + sa * 5.8f * d, rx + ca * 8 * d, sy + sa * 8 * d, p);
            }
            if (a.ev != 0) {
                text(c, String.format(java.util.Locale.US, "%+.1f", a.ev * a.info.evStep), rx + side * 22 * d, sy, 11, col, true);
            }
        }
        if (fLock) {
            float ty = Math.max(pv.top + 56 * d, fy - s - 20 * d);
            fill(YELLOW);
            c.drawRoundRect(fx - 44 * d, ty - 10 * d, fx + 44 * d, ty + 10 * d, 4 * d, 4 * d, p);
            text(c, "AE/AF LOCK", fx, ty, 11, 0xFF000000, true);
        }
    }

    private void bolt(Canvas c, float cx, float cy, float s, int color) {
        path.rewind();
        path.moveTo(cx + 0.12f * s, cy - 0.5f * s);
        path.lineTo(cx - 0.3f * s, cy + 0.07f * s);
        path.lineTo(cx - 0.03f * s, cy + 0.07f * s);
        path.lineTo(cx - 0.12f * s, cy + 0.5f * s);
        path.lineTo(cx + 0.3f * s, cy - 0.07f * s);
        path.lineTo(cx + 0.03f * s, cy - 0.07f * s);
        path.close();
        fill(color);
        c.drawPath(path, p);
    }

    private void drawBar(Canvas c) {
        float cy = barH / 2;
        for (int i = 0; i < nBar; i++) {
            float cx = barX(i);
            c.save();
            c.rotate(rot[0], cx, cy);
            if (pressed == BAR + i) c.scale(0.88f, 0.88f, cx, cy);
            switch (bar[i]) {
                case B_FLASH: {
                    int f = a.video() ? (a.flash == Cam.FL_TORCH ? Cam.FL_TORCH : Cam.FL_OFF) : a.flash;
                    if (f == Cam.FL_TORCH) {
                        fill(YELLOW);
                        c.drawCircle(cx, cy, 15 * d, p);
                    }
                    bolt(c, cx - (f == Cam.FL_AUTO ? 5 * d : 0), cy, 22 * d, f == Cam.FL_TORCH ? 0xFF000000 : f == Cam.FL_OFF ? WHITE : YELLOW);
                    if (f == Cam.FL_AUTO) text(c, "A", cx + 8 * d, cy + 1 * d, 13, YELLOW, true);
                    if (f == Cam.FL_OFF) {
                        line(WHITE, 1.6f * d);
                        c.drawLine(cx - 9 * d, cy - 9 * d, cx + 9 * d, cy + 9 * d, p);
                    }
                    break;
                }
                case B_HDR:
                    text(c, a.hdr == 2 ? "HDR+" : "HDR", cx, cy, 14, a.hdr == 0 ? DIM : a.hdr == 1 ? WHITE : YELLOW, true);
                    if (a.hdr == 0) {
                        line(DIM, 1.6f * d);
                        c.drawLine(cx - 18 * d, cy + 8 * d, cx + 18 * d, cy - 8 * d, p);
                    }
                    break;
                case B_ASTRO: {
                    int col = a.astro ? YELLOW : WHITE;
                    G.draw(c, G.STAR_FILL, cx - 22 * d, cy, 15 * d, col);
                    text(c, "Astro", cx + 8 * d, cy, 14, col, true);
                    break;
                }
                case B_TIMER: {
                    int col = a.timer == 0 ? WHITE : YELLOW;
                    G.draw(c, G.TIMER, cx - (a.timer == 0 ? 0 : 10 * d), cy, 22 * d, col);
                    if (a.timer != 0) text(c, a.timer == 1 ? "3" : "10", cx + 11 * d, cy, 14, col, true);
                    break;
                }
                case B_ASPECT:
                    line(WHITE, 1.3f * d);
                    c.drawRoundRect(cx - 19 * d, cy - 11 * d, cx + 19 * d, cy + 11 * d, 6 * d, 6 * d, p);
                    text(c, a.aspect == 1 ? "16:9" : "4:3", cx, cy, 12, WHITE, true);
                    break;
                case B_QUALITY: {
                    String q;
                    if (a.mode == Cam.TIMELAPSE) {
                        q = "1080p \u00B7 " + Cam.LAPSE[a.lapse] + "\u00D7";
                    } else if (a.mode == Cam.SLOMO) {
                        Cam.Info in = a.info;
                        boolean live = in != null && in.kind == Cam.K_SLOW;
                        q = !live ? "Slo-mo" : in.slowFps == 0 ? "Not available"
                                : in.capture.getHeight() + "p \u00B7 " + in.slowFps + " fps (" + in.slowFps / 30 + "\u00D7)";
                    } else {
                        q = (a.videoQ == 0 ? "1080p" : "720p") + (a.info != null && a.info.fps60 ? "" : " \u00B7 30");
                    }
                    text(c, q, cx, cy, 14, WHITE, true);
                    break;
                }
                case B_FPS: {
                    boolean hi = a.fps60;
                    line(hi ? YELLOW : WHITE, 1.3f * d);
                    c.drawRoundRect(cx - 19 * d, cy - 11 * d, cx + 19 * d, cy + 11 * d, 11 * d, 11 * d, p);
                    text(c, hi ? "60" : "30", cx, cy, 12, hi ? YELLOW : WHITE, true);
                    break;
                }
                default:
                    G.draw(c, panelOpen ? G.CHEV_D : G.MORE, cx, cy, 22 * d, panelOpen ? YELLOW : WHITE);
            }
            c.restore();
        }
        if (a.recState != 0) {
            long ms = a.recordedMs(), s = ms / 1000;
            String t = String.format(java.util.Locale.US, "%02d:%02d", s / 60, s % 60);
            // Time-lapse and slow motion: the time recorded, then the time it will play for.
            long play = a.mode == Cam.TIMELAPSE ? ms / Cam.LAPSE[a.lapse] / 1000
                    : a.mode == Cam.SLOMO && a.info != null ? ms * (a.info.slowFps / 30) / 1000 : -1;
            if (play >= 0) t += String.format(java.util.Locale.US, " \u2192 %02d:%02d", play / 60, play % 60);
            float half = (play >= 0 ? 76 : 40) * d;
            fill(a.recState == 2 ? 0xB3000000 : RED);
            c.drawRoundRect(w / 2 - half, cy - 14 * d, w / 2 + half, cy + 14 * d, 8 * d, 8 * d, p);
            if (a.recState == 2 || (ms / 500) % 2 == 0) {
                fill(a.recState == 2 ? DIM : WHITE);
                c.drawCircle(w / 2 - half + 13 * d, cy, 3.5f * d, p);
            }
            text(c, t, w / 2 + 6 * d, cy, 15, WHITE, true);
        }
    }

    private boolean speeds() {
        return a.mode == Cam.TIMELAPSE && a.recState == 0;
    }

    private float speedX(int i) {
        return w / 2 + (i - (Cam.LAPSE.length - 1) / 2f) * 50 * d;
    }

    private void drawPills(Canvas c) {
        if (speeds()) {
            // Time-lapse: how many seconds of the world go into one of video.
            float half = Cam.LAPSE.length * 25 * d;
            fill(GLASS);
            c.drawRoundRect(w / 2 - half - 2 * d, pillsY - 22 * d, w / 2 + half + 2 * d, pillsY + 22 * d, 22 * d, 22 * d, p);
            for (int i = 0; i < Cam.LAPSE.length; i++) {
                float cx = speedX(i);
                boolean on = i == a.lapse;
                fill(on ? 0x80000000 : 0x40000000);
                c.drawCircle(cx, pillsY, (on ? 19 : 16) * d, p);
                c.save();
                c.rotate(rot[0], cx, pillsY);
                text(c, Cam.LAPSE[i] + "\u00D7", cx, pillsY, on ? 12.5f : 11.5f, on ? YELLOW : WHITE, true);
                c.restore();
            }
            return;
        }
        if (nPill == 0 || a.countdown > 0) return;
        int on = activePill();
        float half = (nPill * 44 - 4) * d / 2;
        fill(GLASS);
        c.drawRoundRect(w / 2 - half - 4 * d, pillsY - 22 * d, w / 2 + half + 4 * d, pillsY + 22 * d, 22 * d, 22 * d, p);
        for (int i = 0; i < nPill; i++) {
            float cx = pillX(i), rad = (i == on ? 18 : 14) * d;
            fill(i == on ? 0x80000000 : 0x40000000);
            c.drawCircle(cx, pillsY, rad, p);
            String s;
            if (i != on) s = pillZ[i] == 0.5f ? ".5" : String.valueOf((int) pillZ[i]);
            else if (pillLens[i] == CameraActivity.WIDE) s = ".5\u00D7";
            else {
                float z = Math.round(a.zoom * 10) / 10f;
                s = (z == Math.round(z) ? String.valueOf(Math.round(z)) : String.valueOf(z)) + "\u00D7";
            }
            c.save();
            c.rotate(rot[0], cx, pillsY);
            text(c, s, cx, pillsY, i == on ? 12.5f : 11.5f, i == on ? YELLOW : WHITE, true);
            c.restore();
        }
    }

    private void drawStrip(Canvas c) {
        float alpha = 1 - rec[0];
        if (alpha < 0.02f) return;
        for (int i = 0; i < MODES.length; i++) {
            float x = w / 2 + (i - strip[0]) * STEP * d, near = 1 - Math.min(1, Math.abs(i - strip[0]));
            if (x < -70 * d || x > w + 70 * d) continue;
            if (near > 0.01f) {
                fill(U.alpha(GLASS, near * alpha));
                Ui.font(13, U.semi, 0, Paint.Align.CENTER);
                float tw = Ui.tp.measureText(MODES[i]) / 2 + 12 * d;
                c.drawRoundRect(x - tw, stripY - 14 * d, x + tw, stripY + 14 * d, 14 * d, 14 * d, p);
            }
            text(c, MODES[i], x, stripY, 13, U.alpha(Ui.mix(WHITE, YELLOW, near), (0.72f + 0.28f * near) * alpha), true);
        }
    }

    private void drawShutter(Canvas c) {
        float ring = 35 * d, v = vid[0], rc = rec[0];
        // Progress: frames coming in fill the first half of the ring, the finish the second.
        float prog = -1;
        if (a.capturing && a.shotTotal > 1) prog = (a.mode == Cam.NIGHT && a.astro ? 1f : 0.5f) * a.shotGot / a.shotTotal;
        else if (a.jobs > 0 && !a.capturing) prog = 0.5f + 0.5f * Core.nativeCamProgress() / 100f;
        line(WHITE, 3.6f * d);
        c.drawCircle(shCx, shCy, ring, p);
        if (prog >= 0) {
            line(YELLOW, 3.6f * d);
            r.set(shCx - ring, shCy - ring, shCx + ring, shCy + ring);
            c.drawArc(r, -90, Math.max(4, 360 * prog), false, p);
        }
        boolean stop = a.capturing && a.mode == Cam.NIGHT && a.astro;
        float in = 29 * d * (1 - 0.1f * press[0]);
        float sq = Math.max(rc, stop ? 1 : 0);
        float half = in * (1 - 0.52f * sq), rad = half * (1 - 0.74f * sq);
        fill(Ui.mix(a.capturing && !stop ? 0xFFBDBDBD : WHITE, RED, Math.max(v, 0)));
        if (stop) fill(WHITE);
        c.drawRoundRect(shCx - half, shCy - half, shCx + half, shCy + half, rad, rad, p);
        if (a.countdown > 0) text(c, "\u2715", shCx, shCy, 20, 0xFF000000, true);
    }

    private void drawSides(Canvas c) {
        float lx = 50 * d, rx = w - 50 * d, rad = 23 * d;
        // Left: the last picture; while recording video, pause and resume.
        if (a.recState != 0) {
            if (a.mode == Cam.VIDEO) {
                fill(GLASS);
                c.drawCircle(lx, shCy, rad, p);
                G.draw(c, a.recState == 2 ? G.PLAY : G.PAUSE, lx, shCy, 22 * d, WHITE);
            }
        } else {
            c.save();
            c.scale(pop[0], pop[0], lx, shCy);
            c.rotate(rot[0], lx, shCy);
            if (pressed == THUMB) c.scale(0.9f, 0.9f, lx, shCy);
            Bitmap t = a.thumb;
            if (t != null) {
                if (t != thumbOf) {
                    thumbOf = t;
                    thumbShader = new BitmapShader(t, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                }
                float sc = 2 * rad / Math.min(t.getWidth(), t.getHeight());
                mx.setScale(sc, sc);
                mx.postTranslate(lx - t.getWidth() * sc / 2, shCy - t.getHeight() * sc / 2);
                thumbShader.setLocalMatrix(mx);
                bp.setShader(thumbShader);
                c.drawCircle(lx, shCy, rad, bp);
            } else {
                fill(0x33FFFFFF);
                c.drawCircle(lx, shCy, rad, p);
            }
            line(WHITE, 1.6f * d);
            c.drawCircle(lx, shCy, rad, p);
            if (a.saving || a.jobs > 0) {
                // Still being finished and saved: an arc runs round the well.
                line(YELLOW, 2.4f * d);
                r.set(lx - rad - 3.5f * d, shCy - rad - 3.5f * d, lx + rad + 3.5f * d, shCy + rad + 3.5f * d);
                c.drawArc(r, android.os.SystemClock.uptimeMillis() % 900 * 0.4f - rot[0], 110, false, p);
                postInvalidateOnAnimation();
            }
            c.restore();
        }
        // Right: front / back.
        if (a.recState == 0 && a.lens[CameraActivity.FRONT] != null && a.lens[CameraActivity.MAIN] != null) {
            c.save();
            c.rotate(rot[0], rx, shCy);
            if (pressed == FLIP) c.scale(0.9f, 0.9f, rx, shCy);
            fill(0x40FFFFFF);
            c.drawCircle(rx, shCy, rad, p);
            line(WHITE, 1.8f * d);
            float q = 9.5f * d;
            r.set(rx - q, shCy - q, rx + q, shCy + q);
            for (int k = 0; k < 2; k++) {
                c.drawArc(r, k * 180 + 20, 130, false, p);
                double an = Math.toRadians(k * 180 + 150);
                float ex = rx + q * (float) Math.cos(an), ey = shCy + q * (float) Math.sin(an);
                float dir = k == 0 ? 1 : -1;
                c.drawLine(ex, ey, ex + dir * 1.2f * d, ey - dir * 5 * d, p);
                c.drawLine(ex, ey, ex + dir * 5 * d, ey + dir * 1.4f * d, p);
            }
            c.restore();
        }
    }

    private float rowH() {
        return 60 * d;
    }

    private void drawPanel(Canvas c) {
        float o = U.clamp(panel[0], 0, 1), m = 10 * d, top = barH + 2 * d - (1 - o) * 18 * d;
        panelR.set(m, top, w - m, top + ROWS.length * rowH() + 14 * d);
        fill(U.alpha(0xFF000000, 0.35f * o));
        c.drawRect(0, 0, w, h, p);
        int layer = c.saveLayerAlpha(panelR.left, panelR.top, panelR.right, panelR.bottom + d, Math.round(255 * o));
        fill(0xE01C1C1E);
        c.drawRoundRect(panelR, 26 * d, 26 * d, p);
        line(0x33FFFFFF, Math.max(1, 0.8f * d));
        c.drawRoundRect(panelR.left + d / 2, panelR.top + d / 2, panelR.right - d / 2, panelR.bottom - d / 2, 26 * d, 26 * d, p);
        for (int i = 0; i < ROWS.length; i++) {
            float y = panelR.top + 10 * d + i * rowH(), l = panelR.left + 14 * d, rt = panelR.right - 14 * d;
            Ui.font(12, U.medium, 0x99EBEBF5);
            c.drawText(ROWS[i], l + 2 * d, y + 13 * d, Ui.tp);
            float sy = y + 20 * d, sb = y + 52 * d, sw = (rt - l) / OPTS[i].length;
            fill(0x29FFFFFF);
            c.drawRoundRect(l, sy, rt, sb, 9 * d, 9 * d, p);
            int sel = value(i);
            fill(0x66FFFFFF);
            c.drawRoundRect(l + sel * sw + 2 * d, sy + 2 * d, l + (sel + 1) * sw - 2 * d, sb - 2 * d, 7 * d, 7 * d, p);
            for (int k = 0; k < OPTS[i].length; k++) {
                text(c, OPTS[i][k], l + (k + 0.5f) * sw, (sy + sb) / 2, 13, k == sel ? WHITE : 0xCCFFFFFF, k == sel);
            }
        }
        c.restoreToCount(layer);
    }

    private int value(int row) {
        switch (row) {
            case 0: return a.profile;
            case 1: return a.sharp;
            case 2: return a.grid;
            case 3: return a.level ? 1 : 0;
            case 4: return a.mirror ? 1 : 0;
            case 5: return a.sound ? 1 : 0;
            default: return a.videoQ;
        }
    }

    private void choose(int row, int k) {
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        switch (row) {
            case 0: a.changed("profile", a.profile = k); break;
            case 1: a.changed("sharp", a.sharp = k); break;
            case 2: a.changed("grid", a.grid = k); break;
            case 3: a.changed("level", a.level = k == 1); break;
            case 4: a.changed("mirror", a.mirror = k == 1); break;
            case 5: a.changed("sound", a.sound = k == 1); break;
            default:
                if (a.videoQ != k && a.recState == 0) a.changed("videoQ", a.videoQ = k);
        }
    }

    // ───────────────────────── touch ─────────────────────────

    private int hit(float x, float y) {
        if (Math.hypot(x - shCx, y - shCy) < 46 * d) return SHUTTER;
        if (Math.hypot(x - 50 * d, y - shCy) < 34 * d) return THUMB;
        if (Math.hypot(x - (w - 50 * d), y - shCy) < 34 * d) return FLIP;
        if (y < barH) {
            for (int i = 0; i < nBar; i++) if (Math.abs(x - barX(i)) < w / Math.max(nBar, 3) / 2) return BAR + i;
            return NONE;
        }
        if (Math.abs(y - pillsY) < 24 * d && speeds()) {
            for (int i = 0; i < Cam.LAPSE.length; i++) if (Math.abs(x - speedX(i)) < 25 * d) return SPEED + i;
        } else if (Math.abs(y - pillsY) < 24 * d && a.countdown == 0) {
            for (int i = 0; i < nPill; i++) if (Math.abs(x - pillX(i)) < 22 * d) return PILL + i;
        }
        if (Math.abs(y - stripY) < 22 * d && a.recState == 0) return STRIP;
        if (pv.contains(x, y)) return PREVIEW;
        return NONE;
    }

    private void click(int t, float x) {
        if (t == SHUTTER) {
            a.shutter();
        } else if (t >= SPEED) {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            a.changed("lapse", a.lapse = t - SPEED);
        } else if (t == THUMB) {
            if (a.recState != 0) a.cam.pauseRecording();
            else a.openLast();
        } else if (t == FLIP) {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            a.flip();
        } else if (t >= STRIP) {
            a.setMode(Math.round(strip[2] + (x - w / 2) / (STEP * d)));
        } else if (t >= PILL && t < STRIP) {
            int i = t - PILL;
            if (i < nPill) a.setLens(pillLens[i], pillLens[i] == CameraActivity.WIDE ? 1 : pillZ[i]);
        } else if (t >= BAR && t - BAR < nBar) {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            if (a.capturing || a.countdown > 0) return;
            switch (bar[t - BAR]) {
                case B_FLASH:
                    if (a.video()) a.flash = a.flash == Cam.FL_TORCH ? Cam.FL_OFF : Cam.FL_TORCH;
                    else a.flash = (a.flash + 1) % 4;
                    a.changed("flash", a.flash);
                    break;
                case B_HDR: a.changed("hdr", a.hdr = (a.hdr + 1) % 3); break;
                case B_ASTRO: a.changed("astro", a.astro = !a.astro); break;
                case B_TIMER: a.changed("timer", a.timer = (a.timer + 1) % 3); break;
                case B_ASPECT: a.changed("aspect", a.aspect = 1 - a.aspect); break;
                case B_QUALITY:
                    if (a.mode == Cam.VIDEO) a.changed("videoQ", a.videoQ = 1 - a.videoQ);
                    break;
                case B_FPS: a.changed("fps60", a.fps60 = !a.fps60); break;
                default:
                    panelOpen = !panelOpen;
                    Anim.to(this, panel, panelOpen ? 1 : 0);
            }
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX(), y = e.getY();
        int act = e.getActionMasked();
        if (panelOpen) {
            if (act == MotionEvent.ACTION_UP) {
                if (panelR.contains(x, y)) {
                    int row = (int) ((y - panelR.top - 10 * d) / rowH());
                    float l = panelR.left + 14 * d, rt = panelR.right - 14 * d;
                    if (row >= 0 && row < ROWS.length && x >= l && x < rt) choose(row, (int) ((x - l) / ((rt - l) / OPTS[row].length)));
                } else if (!panelR.contains(downX, downY)) {
                    closePanel();
                }
            } else if (act == MotionEvent.ACTION_DOWN) {
                downX = x;
                downY = y;
            }
            return true;
        }
        switch (act) {
            case MotionEvent.ACTION_DOWN:
                downX = x;
                downY = y;
                moved = longed = evDrag = false;
                ev0 = a.ev;
                target = hit(x, y);
                pressed = target;
                if (target == SHUTTER) Anim.to(this, press, 1);
                if (target == PREVIEW) postDelayed(longPress, 480);
                invalidate();
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                if (e.getPointerCount() == 2 && (target == PREVIEW || target == PINCH || target == NONE)) {
                    removeCallbacks(longPress);
                    target = PINCH;
                    zooming = false;
                    pinch0 = (float) Math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1));
                    zoom0 = a.zoom;
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if (target == PINCH) {
                    if (e.getPointerCount() >= 2 && pinch0 > 10) {
                        float dist = (float) Math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1));
                        a.setZoom(zoom0 * dist / pinch0);
                    }
                } else if (target == PREVIEW) {
                    float dx = x - downX, dy = y - downY;
                    if (!moved && Math.hypot(dx, dy) > slop) {
                        moved = true;
                        removeCallbacks(longPress);
                        evDrag = Math.abs(dy) > Math.abs(dx) && (fShown || longed);
                    }
                    if (evDrag && a.info != null) {
                        removeCallbacks(hideRet);
                        int span = Math.max(a.info.evMax, -a.info.evMin);
                        a.setEv(ev0 + Math.round(-dy / (150 * d) * span));
                        invalidate();
                    }
                } else if (target != NONE && hit(x, y) != target && pressed != -1) {
                    pressed = -1;
                    Anim.to(this, press, 0);
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                removeCallbacks(longPress);
                Anim.to(this, press, 0);
                if (act == MotionEvent.ACTION_UP) {
                    if (target == PREVIEW) {
                        float dx = x - downX;
                        if (!moved && !longed) reticle(x, y, false);
                        else if (moved && !evDrag && Math.abs(dx) > 56 * d && Math.abs(dx) > Math.abs(y - downY)) a.setMode(a.mode + (dx < 0 ? 1 : -1));
                        else if (evDrag && !fLock) postDelayed(hideRet, 2600);
                    } else if (target != NONE && target != PINCH && pressed == target) {
                        click(target, x);
                    }
                }
                pressed = -1;
                target = NONE;
                invalidate();
                return true;
            default:
                return true;
        }
    }
}
