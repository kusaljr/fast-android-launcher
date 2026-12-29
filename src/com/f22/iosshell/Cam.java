package com.f22.iosshell;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.Face;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.provider.MediaStore;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import java.io.File;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The camera behind CameraActivity: Camera2 on its own thread, frames copied into the Rust core
 * (camera.rs) on a second, and the merge, finish, JPEG and MediaStore work on a third, so the
 * viewfinder never waits for a picture. Every capability is read from CameraCharacteristics; the
 * phone's HAL is LIMITED with no RAW, so stills are bursts of YUV_420_888.
 */
final class Cam {
    static final String TAG = "IosCam";
    /** Modes of the strip, in its order. */
    static final int TIMELAPSE = 0, SLOMO = 1, VIDEO = 2, PHOTO = 3, PORTRAIT = 4, NIGHT = 5;
    /** What a session is configured for. */
    static final int K_STILL = 0, K_VIDEO = 1, K_LAPSE = 2, K_SLOW = 3;
    static final int[] LAPSE = {5, 10, 15, 30, 60};

    static int kind(int mode) {
        return mode == TIMELAPSE ? K_LAPSE : mode == SLOMO ? K_SLOW : mode == VIDEO ? K_VIDEO : K_STILL;
    }

    static final int FL_OFF = 0, FL_AUTO = 1, FL_ON = 2, FL_TORCH = 3;
    /** camera.rs: PHOTO, NIGHT, PORTRAIT, ASTRO and the nativeCamAdd flags. */
    private static final int R_PHOTO = 0, R_NIGHT = 1, R_PORTRAIT = 2, R_ASTRO = 3, F_STACK = 1, F_DEHOT = 2;
    static final int ASTRO_FRAMES = 40, NIGHT_FRAMES = 6;
    private static final float[] BRACKET = {0, -1.2f, 0.9f};

    /** Called on the main thread. */
    interface Host {
        void camReady(Info i);

        void camError(String message);

        /** 0 back to continuous, 1 focused, 2 could not focus, 3 focused and AE/AF locked. */
        void camFocus(int state);

        /** A capture's frames: got of total; done once the last is in (or it was stopped). */
        void camShot(int got, int total, boolean done, boolean ok);

        /** Pictures still being merged and saved. */
        void camJobs(int pending);

        /** The finished picture's thumbnail, as soon as it exists and before the file does. */
        void camThumb(Bitmap thumb);

        void camSaved(Uri uri, Bitmap thumb, boolean video, boolean forCaller);

        /** 0 stopped, 1 recording, 2 paused. */
        void camRecording(int state);
    }

    /** What the open camera can do, as the UI needs it. */
    static final class Info {
        String id;
        boolean front, flash, faces, video, fps60;
        /** Slow motion's capture rate, 0 if this camera has no high-speed mode. */
        int kind, orientation, evMin, evMax, tier, slowFps;
        float evStep = 0.1f, zoomMin = 1, zoomMax = 1;
        Size preview, capture;
    }

    private final Context ctx;
    private final Host host;
    private final CameraManager mgr;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final HandlerThread camT = new HandlerThread("cam"), ioT = new HandlerThread("cam-io");
    private final Handler h, io;
    private final ExecutorService dsp = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(() -> {
            // The default priority (its workers inherit it), so the scheduler gives the merge the
            // big cores; the viewfinder is the HAL's and the compositor's and does not wait on it.
            Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT);
            r.run();
        }, "cam-dsp");
        return t;
    });
    private final AtomicInteger gen = new AtomicInteger(), jobs = new AtomicInteger();

    // What the UI wants; read on the camera thread whenever a request is built.
    volatile int mode = PHOTO, flash, ev, hdr;
    volatile float zoom = 1;
    volatile boolean astro, want60;
    /** Shutter time of the latest preview frame, for the astro read-out. */
    volatile long exposureNs;

    // Camera thread only.
    private CameraDevice device;
    private CameraCaptureSession session;
    private CameraCharacteristics chars;
    private CaptureRequest.Builder pb;
    private Surface previewSurface, recSurface;
    private SurfaceTexture tex, surfaceOf;
    private ImageReader reader;
    private MediaRecorder recorder;
    private ParcelFileDescriptor recFd;
    private Uri recUri;
    private String openId;
    private Info info;
    private boolean video, zoomRatio, afAuto, aeLock, seqLock, recording, paused, hs;
    private int kind, aspect, videoH, lastAe, afWatch, afFrames, tier;
    private Range<Integer> hsPreview, hsRecord, fps60;
    /** Slow motion's frames as the sensor stamps them, for the log. */
    private long hsFirst, hsLast;
    private int hsN, hsClose;
    /** The upright picture on its way to the JPEG encoder; dsp thread only. */
    private byte[] nv;
    private Integer bracketEv;
    private Rect active, crop;
    private MeteringRectangle[] regions;
    private Size videoSize;
    private volatile Face[] faces;
    private volatile Pending cur;
    private Wait wait;

    /** One shutter press while its frames are coming in. */
    private static final class Pending {
        long handle;
        int total, got, lost, flags, rmode, rhdr, rot, step, w, h, evBase;
        boolean mirror, astro, bracket, stop, closed, jpeg;
        /** The detected faces, then the whole parameter block for nativeCamFinish. */
        float[] faces, params;
        Uri out;
        Runnable watchdog;
        /** Timing, for the log: shutter press, frames all in, and the time spent inside nativeCamAdd. */
        long t0, tIn, addMs;
    }

    /** Something a still capture is waiting for in the preview's results. */
    private interface Wait {
        boolean ready(TotalCaptureResult r);
    }

    Cam(Context c, Host host) {
        ctx = c.getApplicationContext();
        this.host = host;
        mgr = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
        camT.start();
        ioT.start();
        h = new Handler(camT.getLooper());
        io = new Handler(ioT.getLooper());
    }

    // ───────────────────────── lenses ─────────────────────────

    /** Back main, back ultrawide (or null), front (or null). */
    String[] lenses() {
        String main = null, wide = null, front = null;
        float mainFov = 0, wideFov = 0;
        ArrayList<String> ids = new ArrayList<>();
        try {
            for (String id : mgr.getCameraIdList()) ids.add(id);
        } catch (Exception e) {
            Log.w(TAG, "camera list", e);
        }
        for (String id : ids) {
            try {
                CameraCharacteristics c = mgr.getCameraCharacteristics(id);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (facing == null || map == null || map.getOutputSizes(SurfaceTexture.class) == null) continue;
                if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    if (front == null) front = id;
                    continue;
                }
                if (facing != CameraCharacteristics.LENS_FACING_BACK) continue;
                float[] focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                android.util.SizeF phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                float fov = focal == null || focal.length == 0 || phys == null ? 1 : phys.getWidth() / focal[0];
                if (main == null) {
                    main = id;
                    mainFov = fov;
                } else if (fov > mainFov * 1.2f && fov > wideFov) {
                    wide = id;
                    wideFov = fov;
                }
            } catch (Exception ignored) {
            }
        }
        return new String[] {main, wide, front};
    }

    // ───────────────────────── open / close ─────────────────────────

    /** Opens `id` (or re-configures the open one) for stills at `aspect` (0 = 4:3, 1 = 16:9) or for video. */
    void open(final String id, final int kind, final int aspect, final int videoH, final SurfaceTexture st) {
        final boolean video = kind != K_STILL;
        final int g = gen.incrementAndGet();
        h.post(() -> {
            if (g != gen.get()) return;
            try {
                if (device != null && id.equals(openId)) {
                    endCapture();
                    stopRecording();
                    this.video = video;
                    this.kind = kind;
                    this.aspect = aspect;
                    this.videoH = videoH;
                    tex = st;
                    configure(g);
                    return;
                }
                closeNow();
                this.video = video;
                this.kind = kind;
                this.aspect = aspect;
                this.videoH = videoH;
                tex = st;
                openId = id;
                tier = ctx.getSharedPreferences("camera", 0).getInt("tier" + id, 0);
                mgr.openCamera(id, new CameraDevice.StateCallback() {
                    @Override
                    public void onOpened(CameraDevice d) {
                        if (g != gen.get()) {
                            d.close();
                            return;
                        }
                        device = d;
                        configure(g);
                    }

                    @Override
                    public void onDisconnected(CameraDevice d) {
                        d.close();
                        if (device == d) device = null;
                    }

                    @Override
                    public void onError(CameraDevice d, int error) {
                        d.close();
                        if (device == d || device == null) {
                            device = null;
                            session = null;
                            if (g == gen.get() && !stepDown(g)) fail("Camera error " + error);
                        }
                    }
                }, h);
            } catch (SecurityException | CameraAccessException | IllegalArgumentException e) {
                fail(String.valueOf(e.getMessage()));
            }
        });
    }

    void close() {
        gen.incrementAndGet();
        h.post(this::closeNow);
    }

    /** After the last close: lets the pictures in flight finish, then ends the threads. */
    void release() {
        close();
        h.post(() -> {
            camT.quitSafely();
            ioT.quitSafely();
        });
        dsp.shutdown();
    }

    private void closeNow() {
        endCapture();
        stopRecording();
        try {
            if (session != null) session.close();
        } catch (Exception ignored) {
        }
        session = null;
        if (device != null) device.close();
        device = null;
        if (reader != null) reader.close();
        reader = null;
        if (previewSurface != null) previewSurface.release();
        previewSurface = null;
        surfaceOf = null;
        if (recSurface != null) recSurface.release();
        recSurface = null;
        hs = false;
        pb = null;
        wait = null;
        faces = null;
    }

    private void fail(final String m) {
        Log.e(TAG, "camera: " + m);
        main.post(() -> host.camError(m));
    }

    /** The big YUV stream beside the preview is beyond what a LIMITED HAL must do; fall back to one it must. */
    private boolean stepDown(int g) {
        if (video || tier > 0) return false;
        tier = 1;
        ctx.getSharedPreferences("camera", 0).edit().putInt("tier" + openId, 1).apply();
        Log.w(TAG, "full-size YUV stream refused; using the guaranteed size");
        final String id = openId;
        final int v = kind;
        final int a = aspect, vh = videoH;
        final SurfaceTexture st = tex;
        h.post(() -> {
            if (g != gen.get()) return;
            closeNow();
            openId = null;
            open(id, v, a, vh, st);
        });
        return true;
    }

    private static Size best(Size[] all, float asp, long maxArea) {
        // The size whose centre crop to `asp` is largest; on a tie the one that needs no crop.
        Size best = null;
        long bestArea = 0;
        if (all == null) return null;
        for (Size s : all) {
            long area = (long) s.getWidth() * s.getHeight();
            if (area > maxArea) continue;
            float a = (float) s.getWidth() / s.getHeight();
            long use = a > asp ? Math.round(s.getHeight() * asp) * (long) s.getHeight() : (long) s.getWidth() * Math.round(s.getWidth() / asp);
            if (use > bestArea || (use == bestArea && best != null && area < (long) best.getWidth() * best.getHeight())) {
                best = s;
                bestArea = use;
            }
        }
        return best;
    }

    private static boolean has(int[] modes, int m) {
        if (modes != null) for (int x : modes) if (x == m) return true;
        return false;
    }

    private void configure(final int g) {
        try {
            chars = mgr.getCameraCharacteristics(openId);
            StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            final Info i = new Info();
            i.id = openId;
            i.video = video;
            i.kind = kind;
            i.tier = tier;
            Integer facing = chars.get(CameraCharacteristics.LENS_FACING), so = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            i.front = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT;
            i.orientation = so == null ? 90 : so;
            i.flash = Boolean.TRUE.equals(chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
            Range<Integer> er = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
            android.util.Rational step = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
            if (er != null && step != null) {
                i.evMin = er.getLower();
                i.evMax = er.getUpper();
                i.evStep = step.floatValue();
            }
            active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            Range<Float> zr = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            Float maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            zoomRatio = zr != null;
            i.zoomMin = zoomRatio ? zr.getLower() : 1;
            i.zoomMax = zoomRatio ? zr.getUpper() : maxZoom == null ? 1 : maxZoom;
            i.faces = has(chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES),
                    CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE);

            float asp = video || aspect == 1 ? 16f / 9 : 4f / 3;
            i.preview = best(map.getOutputSizes(SurfaceTexture.class), asp, asp > 1.5f ? 1920L * 1080 : 1440L * 1080);
            if (i.preview == null) throw new IllegalStateException("no preview size");
            // 60 fps video, where the HAL's ordinary exposure ranges reach it (not on the F22).
            fps60 = null;
            Range<Integer>[] fr = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if (fr != null) for (Range<Integer> r : fr) if (r.getUpper() == 60 && (fps60 == null || r.getLower() > fps60.getLower())) fps60 = r;
            i.fps60 = fps60 != null;
            // Slow motion: the largest size the HAL records at 120 fps (else 240, else 60) in a
            // constrained high-speed session. Its viewfinder must be that size too.
            hsPreview = hsRecord = null;
            Size slow = null;
            if (kind == K_SLOW) {
                Size[] hss = map.getHighSpeedVideoSizes();
                for (int want : new int[] {120, 240, 60}) {
                    if (hss == null || slow != null) break;
                    for (Size z : hss) {
                        if (slow != null && (long) z.getWidth() * z.getHeight() <= (long) slow.getWidth() * slow.getHeight()) continue;
                        Range<Integer> fix = null, low = null;
                        for (Range<Integer> r : map.getHighSpeedVideoFpsRangesFor(z)) {
                            if (r.getUpper() != want) continue;
                            if (r.getLower() == want) fix = r;
                            else if (low == null || r.getLower() < low.getLower()) low = r;
                        }
                        if (fix == null) continue;
                        slow = z;
                        hsRecord = fix;
                        hsPreview = low == null ? fix : low;
                        i.slowFps = want;
                    }
                }
                if (slow != null) i.preview = slow;
                Log.i(TAG, "slow motion on " + openId + ": " + (slow == null ? "no high-speed configuration" : slow + " @ " + hsRecord + ", preview " + hsPreview));
            }
            hs = slow != null;
            // The running session lets go of the viewfinder before its buffers change size under it.
            if (session != null) {
                try {
                    session.close();
                } catch (Exception ignored) {
                }
                session = null;
            }
            tex.setDefaultBufferSize(i.preview.getWidth(), i.preview.getHeight());
            if (previewSurface == null || surfaceOf != tex) {
                if (previewSurface != null) previewSurface.release();
                previewSurface = new Surface(tex);
                surfaceOf = tex;
            }
            ArrayList<OutputConfiguration> outs = new ArrayList<>();
            outs.add(new OutputConfiguration(previewSurface));
            final ImageReader old = reader;
            reader = null;
            if (!video) {
                ArrayList<Size> yuv = new ArrayList<>();
                for (Size[] part : new Size[][] {map.getOutputSizes(ImageFormat.YUV_420_888), map.getHighResolutionOutputSizes(ImageFormat.YUV_420_888)}) {
                    if (part != null) for (Size s : part) yuv.add(s);
                }
                Size cs = best(yuv.toArray(new Size[0]), asp, tier == 0 ? 13_000_000L : 1920L * 1440);
                if (cs == null) throw new IllegalStateException("no YUV size");
                int cw = cs.getWidth(), ch = cs.getHeight();
                if ((float) cw / ch > asp) cw = Math.round(ch * asp);
                else ch = Math.round(cw / asp);
                // Whole JPEG blocks (16 px with 4:2:0 chroma) in both directions: the encoder is fed
                // the planes as they are and has nothing to pad a ragged edge with.
                cw &= ~15;
                ch &= ~15;
                crop = new Rect((cs.getWidth() - cw) / 2 & ~1, (cs.getHeight() - ch) / 2 & ~1, 0, 0);
                crop.right = crop.left + cw;
                crop.bottom = crop.top + ch;
                i.capture = new Size(cw, ch);
                // A night burst queues here while each frame is aligned and added.
                reader = ImageReader.newInstance(cs.getWidth(), cs.getHeight(), ImageFormat.YUV_420_888, NIGHT_FRAMES + 2);
                reader.setOnImageAvailableListener(this::onImage, io);
                outs.add(new OutputConfiguration(reader.getSurface()));
            } else if (kind == K_SLOW && !hs) {
                // No high-speed mode on this lens: a plain viewfinder, and the UI says so.
                if (recSurface != null) recSurface.release();
                recSurface = null;
                videoSize = i.preview;
                i.capture = i.preview;
            } else {
                Size[] rec = map.getOutputSizes(MediaRecorder.class);
                videoSize = slow;
                for (int want : new int[] {videoH, 720, 1080}) {
                    if (rec != null && videoSize == null) for (Size s : rec) if (s.getHeight() == want && s.getWidth() * 9 == want * 16) videoSize = s;
                }
                if (videoSize == null) videoSize = i.preview;
                i.capture = videoSize;
                // One persistent encoder surface for every recording of this session, sized by a
                // throw-away recorder, so pressing record never has to rebuild the session.
                if (recSurface != null) recSurface.release();
                recSurface = MediaCodec.createPersistentInputSurface();
                File tmp = new File(ctx.getCacheDir(), "rec.tmp");
                MediaRecorder r = newRecorder(null, tmp.getPath(), 0, 10);
                r.release();
                tmp.delete();
                outs.add(new OutputConfiguration(recSurface));
            }
            info = i;
            session = null;
            SessionConfiguration sc = new SessionConfiguration(hs ? SessionConfiguration.SESSION_HIGH_SPEED : SessionConfiguration.SESSION_REGULAR, outs, h::post,
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession s) {
                            if (old != null) old.close();
                            if (g != gen.get() || device == null) return;
                            session = s;
                            try {
                                pb = previewBuilder();
                                afAuto = aeLock = seqLock = false;
                                regions = null;
                                bracketEv = null;
                                update();
                                main.post(() -> {
                                    if (g == gen.get()) host.camReady(i);
                                });
                            } catch (CameraAccessException | RuntimeException e) {
                                fail(String.valueOf(e.getMessage()));
                            }
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession s) {
                            if (old != null) old.close();
                            Log.e(TAG, "session refused: camera " + openId + " kind " + kind + " high-speed " + hs);
                            if (g == gen.get() && !stepDown(g)) fail("Camera could not start");
                        }
                    });
            if (hs) {
                // The frame rate is part of how a high-speed session is set up, so the HAL is told
                // with the configuration and not only with the first request.
                CaptureRequest.Builder sp = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                sp.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, hsRecord);
                sc.setSessionParameters(sp.build());
            }
            device.createCaptureSession(sc);
        } catch (CameraAccessException | RuntimeException | java.io.IOException e) {
            Log.e(TAG, "configure", e);
            if (!stepDown(g)) fail(String.valueOf(e.getMessage()));
        }
    }

    // ───────────────────────── requests ─────────────────────────

    private CaptureRequest.Builder previewBuilder() throws CameraAccessException {
        CaptureRequest.Builder b = device.createCaptureRequest(video ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
        b.addTarget(previewSurface);
        if (video && recording) b.addTarget(recSurface);
        return b;
    }

    /** The preview request, repeating. A high-speed session only takes its own batched lists. */
    private void repeat() throws CameraAccessException {
        if (hs) session.setRepeatingBurst(((android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession) session).createHighSpeedRequestList(pb.build()), previewCb, h);
        else session.setRepeatingRequest(pb.build(), previewCb, h);
    }

    /** The preview request once, for a trigger. */
    private void once() throws CameraAccessException {
        if (hs) session.captureBurst(((android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession) session).createHighSpeedRequestList(pb.build()), null, h);
        else session.capture(pb.build(), null, h);
    }

    private boolean astroOn() {
        return !video && mode == NIGHT && astro;
    }

    /** Everything the preview and the stills must agree on: 3A, zoom, exposure, flash. */
    private void apply(CaptureRequest.Builder b, boolean still, boolean multi) {
        boolean astro = astroOn();
        int[] scenes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES);
        if (astro && has(scenes, CameraMetadata.CONTROL_SCENE_MODE_NIGHT)) {
            // The HAL's own night scene, a slow frame rate floor and +2 EV make its auto exposure
            // reach for long shutter times: manual exposure is not something a LIMITED HAL honours.
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_USE_SCENE_MODE);
            b.set(CaptureRequest.CONTROL_SCENE_MODE, CameraMetadata.CONTROL_SCENE_MODE_NIGHT);
        } else {
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
        }
        int[] af = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        int cont = video ? CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO : CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE;
        if (afAuto && has(af, CameraMetadata.CONTROL_AF_MODE_AUTO)) b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO);
        else if (has(af, cont)) b.set(CaptureRequest.CONTROL_AF_MODE, cont);
        int fl = info.flash ? flash : FL_OFF;
        if ((multi || mode == NIGHT) && fl != FL_TORCH) fl = FL_OFF;
        if (video && fl != FL_TORCH) fl = FL_OFF;
        b.set(CaptureRequest.CONTROL_AE_MODE, fl == FL_AUTO ? CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
                : fl == FL_ON ? CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH : CameraMetadata.CONTROL_AE_MODE_ON);
        b.set(CaptureRequest.FLASH_MODE, fl == FL_TORCH ? CameraMetadata.FLASH_MODE_TORCH : CameraMetadata.FLASH_MODE_OFF);
        int e = bracketEv != null ? bracketEv : ev + (astro ? Math.round(2f / info.evStep) : 0);
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, Math.max(info.evMin, Math.min(info.evMax, e)));
        Range<Integer>[] fps = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (hs) {
            // Fixed at the capture rate while recording; free to drop for a brighter viewfinder.
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, recording ? hsRecord : hsPreview);
        } else if (kind == K_VIDEO && want60 && fps60 != null) {
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps60);
        } else if (fps != null && fps.length > 0 && (astro || video)) {
            Range<Integer> pick = null;
            for (Range<Integer> r : fps) {
                if (astro) {
                    // The lowest floor: [8, 30] here, which lets a frame integrate for 125 ms.
                    if (pick == null || r.getLower() < pick.getLower() || (r.getLower().equals(pick.getLower()) && r.getUpper() > pick.getUpper())) pick = r;
                } else if (r.getUpper() == 30 && (pick == null || r.getLower() > pick.getLower())) {
                    pick = r;
                }
            }
            if (pick != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, pick);
        }
        boolean lock = aeLock || seqLock;
        if (Boolean.TRUE.equals(chars.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE))) b.set(CaptureRequest.CONTROL_AE_LOCK, lock);
        if (Boolean.TRUE.equals(chars.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE))) b.set(CaptureRequest.CONTROL_AWB_LOCK, seqLock);
        Integer maxAf = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF), maxAe = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
        if (regions != null) {
            if (maxAf != null && maxAf > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, regions);
            if (maxAe != null && maxAe > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, regions);
        }
        float z = Math.max(info.zoomMin, Math.min(info.zoomMax, zoom));
        if (zoomRatio) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, z);
        else if (active != null) b.set(CaptureRequest.SCALER_CROP_REGION, cropRegion(z));
        if (info.faces) {
            b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, mode == PORTRAIT && !video
                    ? CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE : CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF);
        }
        if (video && !hs && has(chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES), CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)) {
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON);
        }
        if (still) {
            // The ISP's sharpening halos and smeared detail cannot be undone afterwards, and the
            // Rust finish does both jobs better on a merged frame: ask for neither.
            if (has(chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES), CameraMetadata.EDGE_MODE_OFF)) {
                b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF);
            }
            int[] nr = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES);
            if (multi && has(nr, CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL)) b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL);
            else if (!multi && has(nr, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)) b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY);
        }
    }

    private Rect cropRegion(float z) {
        int w = Math.round(active.width() / z), hh = Math.round(active.height() / z);
        int l = (active.width() - w) / 2, t = (active.height() - hh) / 2;
        return new Rect(l, t, l + w, t + hh);
    }

    /** The part of the sensor a stream of aspect `asp` shows: the zoomed area, centre-cropped. */
    private Rect field(float asp) {
        Rect base = zoomRatio ? new Rect(0, 0, active.width(), active.height()) : cropRegion(Math.max(1, zoom));
        int w = base.width(), hh = base.height();
        if ((float) w / hh > asp) w = Math.round(hh * asp);
        else hh = Math.round(w / asp);
        int l = base.left + (base.width() - w) / 2, t = base.top + (base.height() - hh) / 2;
        return new Rect(l, t, l + w, t + hh);
    }

    private float aspectNow() {
        return video || aspect == 1 ? 16f / 9 : 4f / 3;
    }

    private final Runnable updater = this::updateNow;

    private void updateNow() {
        updating = false;
        if (session == null || pb == null) return;
        try {
            apply(pb, false, false);
            repeat();
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "preview", e);
        }
    }

    private volatile boolean updating;

    /** Re-issues the preview with the current settings (zoom, EV, flash, mode). Coalesced, any thread. */
    void update() {
        if (updating) return;
        updating = true;
        h.post(updater);
    }

    private final CameraCaptureSession.CaptureCallback previewCb = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest rq, TotalCaptureResult r) {
            Integer ae = r.get(CaptureResult.CONTROL_AE_STATE);
            if (ae != null) lastAe = ae;
            Long exp = r.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            if (exp != null) exposureNs = exp;
            if (hs && recording) {
                Long ts = r.get(CaptureResult.SENSOR_TIMESTAMP);
                if (ts != null) {
                    if (hsN > 0 && ts - hsLast < 4_000_000L) hsClose++;
                    if (hsN == 0) hsFirst = ts;
                    hsLast = ts;
                    hsN++;
                }
            }
            faces = mode == PORTRAIT ? r.get(CaptureResult.STATISTICS_FACES) : null;
            if (afWatch != 0) {
                Integer af = r.get(CaptureResult.CONTROL_AF_STATE);
                boolean ok = af != null && af == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED;
                boolean bad = af == null || af == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED;
                if ((++afFrames > 2 && (ok || bad)) || afFrames > 75) {
                    final boolean lock = afWatch == 2;
                    afWatch = 0;
                    if (lock) {
                        aeLock = true;
                        update();
                    }
                    final int state = lock ? 3 : ok ? 1 : 2;
                    main.post(() -> host.camFocus(state));
                }
            }
            Wait w = wait;
            if (w != null && w.ready(r)) wait = null;
        }
    };

    // ───────────────────────── focus ─────────────────────────

    /**
     * Focus and meter at a point given as fractions of the preview's field of view in the
     * sensor's own orientation. With `lock`, exposure and focus then hold until {@link #unfocus}.
     */
    void focus(final float sx, final float sy, final boolean lock) {
        h.post(() -> {
            if (session == null || pb == null || active == null) return;
            Rect f = field(aspectNow());
            int half = Math.round(Math.min(f.width(), f.height()) * 0.09f);
            int cx = f.left + Math.round(sx * f.width()), cy = f.top + Math.round(sy * f.height());
            Rect lim = zoomRatio ? new Rect(0, 0, active.width(), active.height()) : new Rect(active);
            if (!zoomRatio) lim.offsetTo(0, 0);
            Rect r = new Rect(Math.max(lim.left, cx - half), Math.max(lim.top, cy - half),
                    Math.min(lim.right - 1, cx + half), Math.min(lim.bottom - 1, cy + half));
            if (r.width() <= 0 || r.height() <= 0) return;
            regions = new MeteringRectangle[] {new MeteringRectangle(r, MeteringRectangle.METERING_WEIGHT_MAX)};
            afAuto = true;
            aeLock = false;
            h.removeCallbacks(unfocusNow);
            try {
                if (!has(chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES), CameraMetadata.CONTROL_AF_MODE_AUTO)) {
                    // A fixed-focus lens (the ultrawide, most selfie cameras): the tap only meters.
                    afAuto = false;
                    aeLock = lock;
                    apply(pb, false, false);
                    repeat();
                    main.post(() -> host.camFocus(lock ? 3 : 1));
                    if (!lock) h.postDelayed(unfocusNow, 5000);
                    return;
                }
                apply(pb, false, false);
                pb.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL);
                once();
                pb.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
                repeat();
                pb.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START);
                once();
                pb.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
                afWatch = lock ? 2 : 1;
                afFrames = 0;
                if (!lock) h.postDelayed(unfocusNow, 5000);
            } catch (CameraAccessException | RuntimeException e) {
                Log.w(TAG, "focus", e);
            }
        });
    }

    private final Runnable unfocusNow = this::unfocusNow;

    private void unfocusNow() {
        if (regions == null && !afAuto && !aeLock) return;
        regions = null;
        afAuto = aeLock = false;
        afWatch = 0;
        if (session != null && pb != null) {
            try {
                // Default regions again: a builder keeps what it was last given.
                pb = previewBuilder();
                apply(pb, false, false);
                pb.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL);
                once();
                pb.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
                repeat();
            } catch (CameraAccessException | RuntimeException e) {
                Log.w(TAG, "unfocus", e);
            }
        }
        main.post(() -> host.camFocus(0));
    }

    /** Back to continuous focus and free-running exposure. */
    void unfocus() {
        h.removeCallbacks(unfocusNow);
        h.post(unfocusNow);
    }

    // ───────────────────────── stills ─────────────────────────

    /**
     * Takes a picture in the current mode. `rot` turns the sensor's frame upright (clockwise
     * degrees); `out`, if given, receives the JPEG instead of the gallery (ACTION_IMAGE_CAPTURE).
     */
    void shoot(final int rot, final boolean mirror, final int profile, final int sharp, final Uri out) {
        final long t0 = android.os.SystemClock.elapsedRealtime();
        h.post(() -> {
            if (session == null || reader == null || cur != null || video) {
                main.post(() -> host.camShot(0, 0, true, false));
                return;
            }
            final Pending p = new Pending();
            final int m = mode;
            p.t0 = t0;
            p.rot = rot;
            p.mirror = mirror;
            p.out = out;
            p.w = crop.width();
            p.h = crop.height();
            p.evBase = ev;
            boolean fire = info.flash && m != NIGHT && (flash == FL_ON || (flash == FL_AUTO && lastAe == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED));
            p.total = 1;
            if (m == NIGHT) {
                p.astro = astro;
                p.rmode = astro ? R_ASTRO : R_NIGHT;
                p.total = astro ? ASTRO_FRAMES : NIGHT_FRAMES;
                p.flags = astro ? F_STACK | F_DEHOT : F_STACK;
            } else if (m == PORTRAIT) {
                p.rmode = R_PORTRAIT;
                p.faces = mapFaces();
            } else if (!fire && hdr == 1) {
                // A short same-exposure stack. In daylight (a fast shutter) the frames are clean
                // already and two do what three do in dim light, a frame's wait sooner.
                p.rhdr = 1;
                p.total = exposureNs > 0 && exposureNs < 12_000_000L ? 2 : 3;
                p.flags = F_STACK;
            } else if (!fire && hdr == 2) {
                p.rhdr = 2;
                p.total = BRACKET.length;
                p.bracket = true;
            }
            p.params = params(p, profile, sharp);
            p.handle = Core.nativeCamNew();
            if (p.handle == 0) {
                main.post(() -> host.camShot(0, 0, true, false));
                return;
            }
            p.watchdog = () -> {
                if (cur == p) {
                    Log.w(TAG, "capture stalled at " + p.got + "/" + p.total);
                    done(p);
                }
            };
            cur = p;
            h.postDelayed(p.watchdog, 9000);
            try {
                if (fire) {
                    precapture(p);
                } else if (p.astro) {
                    seqLock = true;
                    update();
                    one(p);
                } else if (p.bracket) {
                    one(p);
                } else {
                    ArrayList<CaptureRequest> burst = new ArrayList<>();
                    // One exposure for the whole burst: frames that differ in brightness would be
                    // taken for movement and left out of the merge.
                    seqLock = p.total > 1;
                    CaptureRequest rq = still(p.total > 1).build();
                    seqLock = false;
                    for (int k = 0; k < p.total; k++) burst.add(rq);
                    session.captureBurst(burst, stillCb(p), h);
                }
            } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
                Log.e(TAG, "shoot", e);
                done(p);
            }
        });
    }

    /** Astro: stop after the frame in flight and keep what has been stacked. */
    void stopShot() {
        h.post(() -> {
            Pending p = cur;
            if (p != null && p.astro) p.stop = true;
        });
    }

    private float[] params(Pending p, int profile, int sharp) {
        float[] v = new float[24];
        v[0] = p.rmode;
        v[1] = p.rhdr;
        v[2] = profile;
        v[3] = sharp;
        v[4] = p.rot;
        v[5] = p.mirror ? 1 : 0;
        float[] f = p.faces;
        if (f != null) {
            v[6] = f.length / 4;
            System.arraycopy(f, 0, v, 7, f.length);
        }
        return v;
    }

    /** The detected faces as fractions of the frame that will be captured. */
    private float[] mapFaces() {
        Face[] fs = faces;
        if (fs == null || fs.length == 0 || active == null) return null;
        Rect f = field(aspectNow());
        int n = Math.min(4, fs.length);
        float[] out = new float[n * 4];
        for (int k = 0; k < n; k++) {
            Rect b = fs[k].getBounds();
            out[4 * k] = U.clamp((b.left - f.left) / (float) f.width(), 0, 1);
            out[4 * k + 1] = U.clamp((b.top - f.top) / (float) f.height(), 0, 1);
            out[4 * k + 2] = U.clamp((b.right - f.left) / (float) f.width(), 0, 1);
            out[4 * k + 3] = U.clamp((b.bottom - f.top) / (float) f.height(), 0, 1);
        }
        return out;
    }

    private CaptureRequest.Builder still(boolean multi) throws CameraAccessException {
        CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
        b.addTarget(reader.getSurface());
        apply(b, true, multi);
        return b;
    }

    private void one(Pending p) throws CameraAccessException {
        session.capture(still(p.total > 1).build(), stillCb(p), h);
    }

    private CameraCaptureSession.CaptureCallback stillCb(final Pending p) {
        return new CameraCaptureSession.CaptureCallback() {
            @Override
            public void onCaptureFailed(CameraCaptureSession s, CaptureRequest r, CaptureFailure f) {
                p.lost++;
                frameIn(p);
            }
        };
    }

    /** Flash: let the HAL meter with a pre-flash, then take the one frame it fires for. */
    private void precapture(final Pending p) throws CameraAccessException {
        apply(pb, false, false);
        pb.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START);
        session.capture(pb.build(), null, h);
        pb.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE);
        final int[] n = {0, 0};
        wait = r -> {
            Integer ae = r.get(CaptureResult.CONTROL_AE_STATE);
            if (ae != null && ae == CameraMetadata.CONTROL_AE_STATE_PRECAPTURE) n[1] = 1;
            boolean settled = ae == null || (ae != CameraMetadata.CONTROL_AE_STATE_PRECAPTURE && ae != CameraMetadata.CONTROL_AE_STATE_SEARCHING);
            if (!((++n[0] > 3 && n[1] == 1 && settled) || n[0] > 45) || cur != p) return cur != p;
            try {
                CaptureRequest.Builder b = still(false);
                b.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE);
                session.capture(b.build(), stillCb(p), h);
            } catch (CameraAccessException | IllegalStateException e) {
                done(p);
            }
            return true;
        };
    }

    /** An image has reached the reader. On the io thread: copy it in (and, for a stack, merge it) and let it go. */
    private void onImage(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireNextImage();
        } catch (IllegalStateException e) {
            Log.w(TAG, "reader", e);
        }
        if (img == null) return;
        final Pending p = cur;
        try {
            if (p != null && p.jpeg) {
                long ta = android.os.SystemClock.elapsedRealtime();
                ByteBuffer bb = img.getPlanes()[0].getBuffer();
                byte[] data = new byte[bb.remaining()];
                bb.get(data);
                // Decode straight to ARGB_8888 and hand the pixels to the Rust core as one frame.
                android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
                o.inPreferredConfig = Bitmap.Config.ARGB_8888;
                Bitmap bmp = android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, o);
                int n = -3;
                if (bmp != null) {
                    // The whole frame is the crop; its upright size drives the output bitmap.
                    p.w = bmp.getWidth() & ~1;
                    p.h = bmp.getHeight() & ~1;
                    synchronized (p) {
                        n = p.closed ? 0 : Core.nativeCamAddBitmap(p.handle, bmp);
                    }
                    bmp.recycle();
                }
                p.addMs += android.os.SystemClock.elapsedRealtime() - ta;
                if (n > 0) p.got = n;
                else {
                    p.lost++;
                    Log.w(TAG, "ultrawide frame refused: " + n);
                }
            } else if (p != null) {
                Image.Plane[] pl = img.getPlanes();
                ByteBuffer y = pl[0].getBuffer(), u = pl[1].getBuffer(), v = pl[2].getBuffer();
                int n;
                long ta = android.os.SystemClock.elapsedRealtime();
                synchronized (p) {
                    n = p.closed || p.got >= p.total ? 0 : Core.nativeCamAdd(p.handle, y, u, v, pl[0].getRowStride(), pl[1].getRowStride(),
                            pl[1].getPixelStride(), img.getWidth(), img.getHeight(), crop.left, crop.top, p.w, p.h, p.flags);
                }
                p.addMs += android.os.SystemClock.elapsedRealtime() - ta;
                if (n > 0) p.got = n;
                else {
                    p.lost++;
                    Log.w(TAG, "frame refused: " + n);
                }
            }
        } finally {
            img.close();
        }
        if (p != null) h.post(() -> frameIn(p));
    }

    private void frameIn(final Pending p) {
        if (cur != p) return;
        h.removeCallbacks(p.watchdog);
        h.postDelayed(p.watchdog, 9000);
        final int got = p.got, total = p.total;
        boolean all = got + p.lost >= total || (p.astro && p.stop && got > 0);
        if (!all) main.post(() -> host.camShot(got, total, false, true));
        try {
            if (all) {
                done(p);
            } else if (p.astro) {
                one(p);
            } else if (p.bracket && got + p.lost > p.step) {
                // Next exposure of the bracket: move the preview there, let AE settle, then shoot.
                p.step = got + p.lost;
                final int target = Math.max(info.evMin, Math.min(info.evMax, p.evBase + Math.round(BRACKET[p.step] / info.evStep)));
                bracketEv = target;
                update();
                final int[] n = {0, 0};
                wait = r -> {
                    if (cur != p) return true;
                    Integer e = r.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION), ae = r.get(CaptureResult.CONTROL_AE_STATE);
                    if (e != null && e == target) n[1]++;
                    boolean settled = ae == null || ae == CameraMetadata.CONTROL_AE_STATE_CONVERGED
                            || ae == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED || ae == CameraMetadata.CONTROL_AE_STATE_LOCKED;
                    if (!((n[1] >= 2 && settled) || n[1] >= 6 || ++n[0] >= 16)) return false;
                    try {
                        one(p);
                    } catch (CameraAccessException | IllegalStateException ex) {
                        done(p);
                    }
                    return true;
                };
            }
        } catch (CameraAccessException | IllegalStateException e) {
            Log.e(TAG, "next frame", e);
            done(p);
        }
    }

    /** The capture is over: the preview gets its own settings back, the frames go to be finished. */
    private void done(final Pending p) {
        if (cur != p) return;
        cur = null;
        h.removeCallbacks(p.watchdog);
        wait = null;
        bracketEv = null;
        seqLock = false;
        update();
        final int got = p.got;
        p.tIn = android.os.SystemClock.elapsedRealtime();
        main.post(() -> host.camShot(got, p.total, true, got > 0));
        if (got == 0) {
            io.post(() -> {
                synchronized (p) {
                    p.closed = true;
                    Core.nativeCamFree(p.handle);
                }
            });
            return;
        }
        final int n = jobs.incrementAndGet();
        main.post(() -> host.camJobs(n));
        dsp.execute(() -> finish(p));
    }

    private void endCapture() {
        final Pending p = cur;
        if (p != null) done(p);
    }

    /** On the dsp thread: merge and finish in Rust, show the thumbnail, compress, file under DCIM/Camera. */
    private void finish(Pending p) {
        Uri uri = null;
        Bitmap thumb = null;
        boolean swap = p.rot == 90 || p.rot == 270;
        final int ow = swap ? p.h : p.w, oh = swap ? p.w : p.h;
        long t1 = android.os.SystemClock.elapsedRealtime(), t2 = t1, t3 = t1;
        try {
            thumb = Bitmap.createBitmap(ow >= oh ? 256 : 256 * ow / oh & ~1, ow >= oh ? 256 * oh / ow & ~1 : 256, Bitmap.Config.ARGB_8888);
            if (nv == null || nv.length != ow * oh * 3 / 2) nv = new byte[ow * oh * 3 / 2];
            int rc;
            synchronized (p) {
                p.closed = true;
                rc = Core.nativeCamFinish(p.handle, p.params, nv, thumb);
                Core.nativeCamFree(p.handle);
            }
            if (rc != 1) throw new IllegalStateException("finish " + rc);
            t2 = android.os.SystemClock.elapsedRealtime();
            // The real picture is on screen from here; the file follows.
            final Bitmap shown = thumb;
            if (p.out == null) main.post(() -> host.camThumb(shown));
            ContentResolver cr = ctx.getContentResolver();
            long now = System.currentTimeMillis();
            // The pixels are upright already (turned in Rust) and the tag says so, which is the
            // one combination every gallery agrees on. The JPEG is encoded straight from the YUV
            // planes, and the EXIF block goes in as it is written: no second pass over the file.
            android.graphics.YuvImage img = new android.graphics.YuvImage(nv, ImageFormat.NV21, ow, oh, null);
            if (p.out != null) {
                uri = p.out;
            } else {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Images.Media.DISPLAY_NAME, "IMG_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date(now)) + "_RCAM.jpg");
                cv.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                cv.put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera");
                cv.put(MediaStore.Images.Media.DATE_TAKEN, now);
                cv.put(MediaStore.Images.Media.WIDTH, ow);
                cv.put(MediaStore.Images.Media.HEIGHT, oh);
                cv.put(MediaStore.Images.Media.IS_PENDING, 1);
                uri = cr.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv);
                if (uri == null) throw new IllegalStateException("MediaStore refused the picture");
            }
            try (OutputStream o = new ExifOut(new java.io.BufferedOutputStream(cr.openOutputStream(uri), 1 << 16), exif(now, ow, oh))) {
                if (!img.compressToJpeg(new Rect(0, 0, ow, oh), 92, o)) throw new IllegalStateException("JPEG encoder failed");
            }
            t3 = android.os.SystemClock.elapsedRealtime();
            if (p.out == null) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Images.Media.IS_PENDING, 0);
                cr.update(uri, cv, null, null);
            }
            long t4 = android.os.SystemClock.elapsedRealtime();
            StringBuilder st = new StringBuilder();
            for (int k = 0; k < 12; k++) st.append(k == 0 ? "" : " ").append(Core.nativeCamStage(k));
            Log.i(TAG, "shot mode=" + p.rmode + " hdr=" + p.rhdr + " frames=" + p.got + " " + ow + "x" + oh + ": capture=" + (p.tIn - p.t0)
                    + "ms (add=" + p.addMs + "ms) queue=" + (t1 - p.tIn) + "ms finish=" + (t2 - t1) + "ms thumb@" + (t2 - p.t0) + "ms jpeg=" + (t3 - t2)
                    + "ms save=" + (t4 - t3) + "ms total=" + (t4 - p.t0) + "ms stages[" + st + "]");
        } catch (Throwable t) {
            Log.e(TAG, "picture lost", t);
            if (uri != null && p.out == null) {
                try {
                    ctx.getContentResolver().delete(uri, null, null);
                } catch (Exception ignored) {
                }
            }
            uri = null;
        }
        Core.nativeTrim();
        final Uri u = uri;
        final Bitmap tb = thumb;
        final int left = jobs.decrementAndGet();
        main.post(() -> {
            host.camJobs(left);
            if (u != null) host.camSaved(u, tb, false, p.out != null);
            else host.camError("Could not save the photo");
        });
    }

    /** The APP1 segment: maker, model, software, time, upright orientation, pixel size. */
    private static byte[] exif(long now, int w, int hgt) {
        String time = new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(new Date(now));
        String[] text = {Build.MANUFACTURER, Build.MODEL, "iOS Shell Camera", time};
        int[] tags = {0x010F, 0x0110, 0x0131, 0x0132};
        int n0 = 6, ifd0 = 8, data = ifd0 + 2 + n0 * 12 + 4, len = data;
        for (String t : text) len += t.length() + 1 + (t.length() + 1 & 1);
        int sub = len;
        len += 2 + 3 * 12 + 4 + 20;
        ByteBuffer b = ByteBuffer.allocate(10 + len);
        b.putShort((short) 0xFFE1).putShort((short) (len + 8)).put(new byte[] {'E', 'x', 'i', 'f', 0, 0});
        int base = b.position();
        b.putShort((short) 0x4D4D).putShort((short) 42).putInt(8).putShort((short) n0);
        int at = data;
        for (int k = 0; k < 2; k++) {
            b.putShort((short) tags[k]).putShort((short) 2).putInt(text[k].length() + 1).putInt(at);
            at += text[k].length() + 1 + (text[k].length() + 1 & 1);
        }
        b.putShort((short) 0x0112).putShort((short) 3).putInt(1).putShort((short) 1).putShort((short) 0);
        for (int k = 2; k < 4; k++) {
            b.putShort((short) tags[k]).putShort((short) 2).putInt(text[k].length() + 1).putInt(at);
            at += text[k].length() + 1 + (text[k].length() + 1 & 1);
        }
        b.putShort((short) 0x8769).putShort((short) 4).putInt(1).putInt(sub).putInt(0);
        for (String t : text) {
            b.put(t.getBytes(java.nio.charset.StandardCharsets.US_ASCII)).put((byte) 0);
            if ((t.length() + 1 & 1) != 0) b.put((byte) 0);
        }
        b.putShort((short) 3);
        b.putShort((short) 0x9003).putShort((short) 2).putInt(20).putInt(sub + 2 + 3 * 12 + 4);
        b.putShort((short) 0xA002).putShort((short) 4).putInt(1).putInt(w);
        b.putShort((short) 0xA003).putShort((short) 4).putInt(1).putInt(hgt);
        b.putInt(0).put(time.getBytes(java.nio.charset.StandardCharsets.US_ASCII)).put((byte) 0);
        if (b.position() - base != len) throw new IllegalStateException("exif layout");
        return b.array();
    }

    /** Slips the EXIF segment in behind the JPEG's first two bytes as the encoder writes them. */
    private static final class ExifOut extends java.io.FilterOutputStream {
        private byte[] app1;
        private int seen;

        ExifOut(OutputStream o, byte[] app1) {
            super(o);
            this.app1 = app1;
        }

        @Override
        public void write(int v) throws java.io.IOException {
            out.write(v);
            if (app1 != null && ++seen == 2) {
                out.write(app1);
                app1 = null;
            }
        }

        @Override
        public void write(byte[] v, int off, int n) throws java.io.IOException {
            while (app1 != null && n > 0) {
                write(v[off++]);
                n--;
            }
            out.write(v, off, n);
        }
    }

    // ───────────────────────── video ─────────────────────────

    /**
     * A recorder on the session's encoder surface. A time-lapse takes one frame in `speed` and a
     * slow motion takes them all, both for a 30 fps file; neither has a sound track.
     */
    private MediaRecorder newRecorder(java.io.FileDescriptor fd, String path, int rot, int speed) throws java.io.IOException {
        MediaRecorder r = new MediaRecorder(ctx);
        boolean audio = kind == K_VIDEO && ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        boolean f60 = kind == K_VIDEO && want60 && fps60 != null;
        if (audio) r.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE);
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        if (fd != null) r.setOutputFile(fd);
        else r.setOutputFile(path);
        r.setVideoEncodingBitRate((videoSize.getHeight() >= 1080 ? 17_000_000 : 10_000_000) * (f60 ? 3 : 2) / 2);
        r.setVideoFrameRate(f60 ? 60 : 30);
        if (kind == K_LAPSE) r.setCaptureRate(30.0 / speed);
        else if (hs) r.setCaptureRate(hsRecord.getUpper());
        r.setVideoSize(videoSize.getWidth(), videoSize.getHeight());
        r.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
        if (audio) {
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            r.setAudioSamplingRate(48000);
            r.setAudioEncodingBitRate(128_000);
        }
        r.setOrientationHint(rot);
        r.setInputSurface(recSurface);
        r.prepare();
        return r;
    }

    /** Starts recording; `speed` is the time-lapse factor. */
    void record(final int rot, final int speed) {
        h.post(() -> {
            if (session == null || !video || recording || recSurface == null) return;
            ContentResolver cr = ctx.getContentResolver();
            try {
                long now = System.currentTimeMillis();
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Video.Media.DISPLAY_NAME, "VID_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date(now))
                        + (kind == K_LAPSE ? "_TL" : kind == K_SLOW ? "_SLOMO" : "") + "_RCAM.mp4");
                cv.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                cv.put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Camera");
                cv.put(MediaStore.Video.Media.DATE_TAKEN, now);
                cv.put(MediaStore.Video.Media.IS_PENDING, 1);
                recUri = cr.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv);
                if (recUri == null) throw new IllegalStateException("MediaStore refused the video");
                recFd = cr.openFileDescriptor(recUri, "rw");
                recorder = newRecorder(recFd.getFileDescriptor(), null, rot, speed);
                recording = true;
                paused = false;
                hsN = hsClose = 0;
                pb = previewBuilder();
                apply(pb, false, false);
                repeat();
                recorder.start();
                Log.i(TAG, "recording kind=" + kind + " " + videoSize + (hs ? " @ " + hsRecord : kind == K_LAPSE ? " x" + speed : ""));
                main.post(() -> host.camRecording(1));
            } catch (Exception e) {
                Log.e(TAG, "record", e);
                recording = false;
                dropRecording(true);
                fail("Could not start recording");
            }
        });
    }

    void pauseRecording() {
        h.post(() -> {
            if (!recording || recorder == null || kind != K_VIDEO) return;
            try {
                if (paused) recorder.resume();
                else recorder.pause();
                paused = !paused;
                main.post(() -> host.camRecording(paused ? 2 : 1));
            } catch (IllegalStateException e) {
                Log.w(TAG, "pause", e);
            }
        });
    }

    void stopRecord() {
        h.post(this::stopRecording);
    }

    private void stopRecording() {
        if (!recording) return;
        recording = false;
        boolean ok = true;
        try {
            recorder.stop();
        } catch (RuntimeException e) {
            // Stopped before a single frame was encoded: there is no file to keep.
            ok = false;
        }
        final Uri uri = recUri;
        if (hs && hsN > 1) {
            Log.i(TAG, "slow motion: " + hsN + " frames in " + (hsLast - hsFirst) / 1_000_000 + " ms from the sensor ("
                    + hsN * 1_000_000_000L / Math.max(1, hsLast - hsFirst) + " fps, " + hsClose + " stamped under 4 ms apart), exposure " + exposureNs / 1000 + " us");
        }
        dropRecording(!ok);
        if (session != null && device != null) {
            try {
                pb = previewBuilder();
                apply(pb, false, false);
                repeat();
            } catch (CameraAccessException | RuntimeException e) {
                Log.w(TAG, "preview after recording", e);
            }
        }
        Bitmap thumb = null;
        if (ok && uri != null) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Video.Media.IS_PENDING, 0);
            ctx.getContentResolver().update(uri, cv, null, null);
            try {
                thumb = ctx.getContentResolver().loadThumbnail(uri, new Size(192, 192), null);
            } catch (Exception e) {
                Log.w(TAG, "video thumbnail", e);
            }
        }
        final Bitmap tb = thumb;
        final boolean saved = ok && uri != null;
        main.post(() -> {
            host.camRecording(0);
            if (saved) host.camSaved(uri, tb, true, false);
        });
    }

    private void dropRecording(boolean delete) {
        try {
            if (recorder != null) recorder.release();
        } catch (Exception ignored) {
        }
        recorder = null;
        try {
            if (recFd != null) recFd.close();
        } catch (Exception ignored) {
        }
        recFd = null;
        if (delete && recUri != null) {
            try {
                ctx.getContentResolver().delete(recUri, null, null);
            } catch (Exception ignored) {
            }
        }
        recUri = null;
    }
}
