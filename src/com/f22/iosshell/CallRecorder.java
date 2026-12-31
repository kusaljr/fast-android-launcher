package com.f22.iosshell;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.MediaMetadataRetriever;
import android.media.MediaRecorder;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.telecom.Call;
import android.util.Log;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.WeakHashMap;

/**
 * Automatic & manual call recorder for CallService / InCallActivity / PhoneActivity.
 *
 * All MediaRecorder lifecycle and file I/O run on U.bg() so CallService and InCallActivity
 * never block a UI frame. Cascades Android audio sources cleanly for non-root Android 13:
 * VOICE_CALL -> VOICE_RECOGNITION (permitted via ShellService's AccessibilityService UID) ->
 * VOICE_COMMUNICATION -> MIC.
 */
final class CallRecorder {
    private static final String TAG = "CallRec";
    private static final String KEY_AUTO = "auto_record";

    private static final int[] SOURCES = {
        MediaRecorder.AudioSource.VOICE_CALL,
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        MediaRecorder.AudioSource.MIC,
    };

    static final class Item {
        final File file;
        final String name;
        final String number;
        final boolean incoming;
        final long when;
        final long durationMs;

        Item(File file, String name, String number, boolean incoming, long when, long durationMs) {
            this.file = file;
            this.name = name;
            this.number = number;
            this.incoming = incoming;
            this.when = when;
            this.durationMs = durationMs;
        }
    }

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final WeakHashMap<Call, Boolean> handled = new WeakHashMap<>();
    private static final HashMap<String, Long> durCache = new HashMap<>();

    private static MediaRecorder recorder;
    private static File activeFile;
    private static volatile boolean active;
    private static volatile long startedAt;
    private static volatile Call activeCall;
    private static volatile Runnable onState;

    private CallRecorder() {}

    static boolean isAuto(Context c) {
        return c.getSharedPreferences(ShellService.PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO, true);
    }

    static void setAuto(Context c, boolean on) {
        c.getSharedPreferences(ShellService.PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_AUTO, on).apply();
    }

    static boolean hasPerm(Context c) {
        return c.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean isRecording() {
        return active;
    }

    static long elapsedNanos() {
        return active && startedAt > 0 ? Math.max(0L, SystemClock.elapsedRealtime() - startedAt) * 1_000_000L : 0L;
    }

    static void setListener(Runnable r) {
        onState = r;
    }

    private static void notifyState() {
        Runnable r = onState;
        if (r != null) main.post(r);
    }

    /** True once automatic recording has already been attempted (or manually stopped) for this call. */
    static boolean wasHandled(Call c) {
        return c != null && Boolean.TRUE.equals(handled.get(c));
    }

    static void onCallActive(Context c, Call call, String displayName, String number, boolean incoming) {
        if (call == null || active || wasHandled(call) || !isAuto(c)) return;
        handled.put(call, Boolean.TRUE);
        start(c, call, displayName, number, incoming);
    }

    static void toggle(Context c, Call call, String displayName, String number, boolean incoming) {
        if (active) {
            if (call != null) handled.put(call, Boolean.TRUE);
            stop();
        } else if (call != null) {
            handled.put(call, Boolean.TRUE);
            start(c, call, displayName, number, incoming);
        }
    }

    static void start(Context c, final Call call, final String displayName, final String number, final boolean incoming) {
        if (!hasPerm(c)) {
            Log.w(TAG, "RECORD_AUDIO not granted");
            return;
        }
        final Context app = c.getApplicationContext();
        U.bg().post(() -> startBg(app, call, displayName, number, incoming));
    }

    static void stop() {
        U.bg().post(CallRecorder::stopBg);
    }

    static File dir(Context c) {
        File pub = new File(Environment.getExternalStorageDirectory(), "Recordings/CallRecordings");
        if ((pub.isDirectory() || pub.mkdirs()) && pub.canWrite()) return pub;
        File priv = c.getExternalFilesDir("CallRecordings");
        if (priv != null && (priv.isDirectory() || priv.mkdirs())) return priv;
        File fallback = new File(c.getFilesDir(), "CallRecordings");
        fallback.mkdirs();
        return fallback;
    }

    private static String clean(String s, int max) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length() && b.length() < max; i++) {
            char ch = s.charAt(i);
            if (Character.isLetterOrDigit(ch) || ch == '+' || ch == '-' || ch == ' ') b.append(ch);
        }
        return b.toString().trim().replace(' ', '_');
    }

    private static void startBg(Context app, Call call, String displayName, String number, boolean incoming) {
        if (active) return;
        File folder = dir(app);
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String dirTag = incoming ? "in" : "out";
        String safeName = clean(displayName, 28);
        String safeNum = clean(number, 20);
        if (safeName.isEmpty()) safeName = "Unknown";
        String fname = stamp + "_" + dirTag + "_" + safeName + (safeNum.isEmpty() || safeNum.equals(safeName) ? "" : "__" + safeNum) + ".m4a";
        File out = new File(folder, fname);

        for (int src : SOURCES) {
            MediaRecorder mr = new MediaRecorder();
            try {
                mr.setAudioSource(src);
                mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                mr.setAudioSamplingRate(44100);
                mr.setAudioEncodingBitRate(64000);
                mr.setAudioChannels(1);
                mr.setOutputFile(out.getAbsolutePath());
                mr.prepare();
                mr.start();
                recorder = mr;
                activeFile = out;
                activeCall = call;
                startedAt = SystemClock.elapsedRealtime();
                active = true;
                Log.i(TAG, "Recording started (source=" + src + "): " + out.getName());
                notifyState();
                return;
            } catch (Throwable t) {
                try {
                    mr.reset();
                } catch (Throwable ignored) {
                }
                try {
                    mr.release();
                } catch (Throwable ignored) {
                }
                if (out.exists()) out.delete();
                Log.d(TAG, "AudioSource " + src + " failed: " + t.getMessage());
            }
        }
        Log.w(TAG, "All audio sources failed");
    }

    private static void stopBg() {
        MediaRecorder mr = recorder;
        File f = activeFile;
        recorder = null;
        activeFile = null;
        activeCall = null;
        active = false;
        startedAt = 0;
        if (mr != null) {
            try {
                mr.stop();
            } catch (Throwable ignored) {
            }
            try {
                mr.reset();
            } catch (Throwable ignored) {
            }
            try {
                mr.release();
            } catch (Throwable ignored) {
            }
        }
        if (f != null && f.exists() && f.length() < 1024) {
            f.delete();
        }
        notifyState();
    }

    /** Lists all recordings (public + app-private fallback), newest first. Call off UI thread. */
    static ArrayList<Item> list(Context c) {
        ArrayList<File> files = new ArrayList<>();
        collect(new File(Environment.getExternalStorageDirectory(), "Recordings/CallRecordings"), files);
        File priv = c.getExternalFilesDir("CallRecordings");
        if (priv != null) collect(priv, files);
        collect(new File(c.getFilesDir(), "CallRecordings"), files);

        File[] arr = files.toArray(new File[0]);
        Arrays.sort(arr, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        ArrayList<Item> out = new ArrayList<>(arr.length);
        MediaMetadataRetriever mmr = null;
        for (File f : arr) {
            if (active && f.equals(activeFile)) continue;
            if (f.length() < 512) continue;
            String key = f.getName() + ":" + f.length();
            Long cached = durCache.get(key);
            long dur = cached != null ? cached : 0L;
            if (cached == null) {
                try {
                    if (mmr == null) mmr = new MediaMetadataRetriever();
                    mmr.setDataSource(f.getAbsolutePath());
                    String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                    if (d != null) dur = Long.parseLong(d);
                } catch (Throwable ignored) {
                }
                durCache.put(key, dur);
            }
            out.add(parse(f, dur));
        }
        if (mmr != null) {
            try {
                mmr.release();
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static void collect(File d, ArrayList<File> out) {
        if (d == null || !d.isDirectory()) return;
        File[] list = d.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.isFile() && f.getName().endsWith(".m4a")) out.add(f);
        }
    }

    private static Item parse(File f, long durMs) {
        String base = f.getName();
        if (base.endsWith(".m4a")) base = base.substring(0, base.length() - 4);
        boolean incoming = false;
        String name = base, number = "";
        long when = f.lastModified();
        // Format: YYYYMMDD_HHmmss_<in|out>_<Name>[__<Number>]
        if (base.length() > 19 && base.charAt(8) == '_' && base.charAt(15) == '_') {
            try {
                Date d = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).parse(base.substring(0, 15));
                if (d != null) when = d.getTime();
            } catch (Throwable ignored) {
            }
            String rest = base.substring(16);
            int u = rest.indexOf('_');
            if (u > 0) {
                incoming = "in".equals(rest.substring(0, u));
                String tail = rest.substring(u + 1);
                int sep = tail.indexOf("__");
                if (sep >= 0) {
                    name = tail.substring(0, sep).replace('_', ' ');
                    number = tail.substring(sep + 2).replace('_', ' ');
                } else {
                    name = tail.replace('_', ' ');
                }
            }
        }
        if (name.isEmpty()) name = "Call Recording";
        return new Item(f, name, number, incoming, when, durMs);
    }

    static boolean delete(Item it) {
        if (it == null || it.file == null) return false;
        return it.file.delete();
    }
}
