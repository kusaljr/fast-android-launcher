package com.f22.iosshell;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.ContactsContract.Contacts;
import android.util.LruCache;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * People's pictures: round ones for the lists, cut beside the main thread and kept, a drop of liquid for
 * the call screen, and the backdrop made out of one. Whoever has no picture gets initials on a colour that
 * is always the same for that name.
 */
final class Faces {
    private static final int[][] TONES = {{0xFF7D8BA8, 0xFF56617C}, {0xFFE58A6B, 0xFFB9543F}, {0xFF6FA8DC, 0xFF3A6EA5},
            {0xFF7FB98A, 0xFF417A55}, {0xFFB08BD9, 0xFF7450A6}, {0xFFE0A84E, 0xFFAD7422}, {0xFFDB7A9E, 0xFFA34469}, {0xFF5FB5B2, 0xFF2F7C80}};
    private static final int GREY = 0;
    private static final LruCache<String, Bitmap> round = new LruCache<>(160);
    private static final HashSet<String> asked = new HashSet<>();
    private static final ArrayList<Runnable> waiting = new ArrayList<>();
    private static final ExecutorService loader = Executors.newSingleThreadExecutor(r -> new Thread(r, "faces"));
    private static final Handler ui = new Handler(Looper.getMainLooper());

    private static final Runnable tell = () -> {
        ArrayList<Runnable> all = new ArrayList<>(waiting);
        waiting.clear();
        for (Runnable r : all) r.run();
    };

    static int[] tone(String name) {
        if (Ui.initials(name).isEmpty()) return TONES[GREY];
        return TONES[1 + Math.floorMod(name.hashCode() * 31 + name.length(), TONES.length - 1)];
    }

    /**
     * A round picture, or initials. One that is not at hand yet is fetched, and `ready` runs once it is
     * (with others that arrived meanwhile): draw again then. Null: never mind.
     */
    static void draw(Canvas c, Context x, String name, String photo, float cx, float cy, float rad, Runnable ready) {
        Bitmap b = null;
        if (photo != null) {
            int px = Math.round(rad * 2);
            String key = photo + "@" + px;
            b = round.get(key);
            if (b == null && asked.add(key)) {
                final Context app = x.getApplicationContext();
                loader.execute(() -> {
                    final Bitmap made = cut(Tel.photo(app, photo), px);
                    ui.post(() -> {
                        if (made == null) return; // cannot be read: stays asked for
                        round.put(key, made);
                        asked.remove(key);
                        ui.removeCallbacks(tell);
                        ui.post(tell);
                    });
                });
            }
            if (b == null && ready != null && !waiting.contains(ready)) waiting.add(ready);
        }
        if (b != null) {
            c.drawBitmap(b, cx - b.getWidth() / 2f, cy - b.getHeight() / 2f, U.bmp);
            return;
        }
        // A picture of its own too: a gradient and two letters for every row took a third of the frame.
        String in = Ui.initials(name);
        int px = Math.round(rad * 2), tone[] = tone(name);
        String key = in + "#" + tone[0] + "@" + px;
        b = round.get(key);
        if (b == null) {
            b = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
            Canvas k = new Canvas(b);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setShader(new LinearGradient(0, 0, 0, px, tone[0], tone[1], Shader.TileMode.CLAMP));
            k.drawCircle(px / 2f, px / 2f, px / 2f, p);
            initials(k, in, px / 2f, px / 2f, px / 2f);
            b.prepareToDraw();
            round.put(key, b);
        }
        c.drawBitmap(b, cx - px / 2f, cy - px / 2f, U.bmp);
    }

    private static void initials(Canvas c, String in, float cx, float cy, float rad) {
        if (in.isEmpty()) {
            Ui.fill.setColor(0xFFFFFFFF);
            c.drawCircle(cx, cy - rad * 0.2f, rad * 0.3f, Ui.fill);
            c.drawArc(cx - rad * 0.55f, cy + rad * 0.2f, cx + rad * 0.55f, cy + rad * 1.1f, 180, 180, true, Ui.fill);
            return;
        }
        Ui.font(rad * 0.8f / U.d, U.medium, 0xFFFFFFFF, Paint.Align.CENTER);
        c.drawText(in, cx, cy + rad * 0.29f, Ui.tp);
    }

    private static Bitmap cut(Bitmap b, int px) {
        if (b == null || px < 1) return null;
        Bitmap out = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        p.setShader(fill(b, px / 2f, px / 2f, px / 2f));
        new Canvas(out).drawCircle(px / 2f, px / 2f, px / 2f, p);
        out.prepareToDraw();
        return out;
    }

    /** The picture as a paint that covers a circle. */
    private static BitmapShader fill(Bitmap b, float cx, float cy, float rad) {
        BitmapShader s = new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        s.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
        Matrix to = new Matrix();
        float k = 2 * rad / Math.min(b.getWidth(), b.getHeight());
        to.setScale(k, k);
        to.postTranslate(cx - b.getWidth() * k / 2, cy - b.getHeight() * k / 2);
        s.setLocalMatrix(to);
        return s;
    }

    // ───────────────────────── a drop ─────────────────────────

    /** A caller as a drop of liquid that never quite holds still (phone.rs), with two rings going out from it. */
    static final class Drop {
        private final float[] o = new float[148];
        private final Path path = new Path();
        private final Paint skin = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private Shader rim;
        private Bitmap of;
        private float madeFor;

        /** t in seconds, amp 0 (a circle) .. 1. */
        void draw(Canvas c, String name, Bitmap face, float cx, float cy, float rad, float t, float amp) {
            Core.nativeDrop(t, amp, o);
            path.rewind();
            for (int i = 0; i < 72; i++) {
                if (i == 0) path.moveTo(o[0] * rad, o[1] * rad); else path.lineTo(o[i * 2] * rad, o[i * 2 + 1] * rad);
            }
            path.close();
            if (rim == null || of != face || madeFor != rad) {
                of = face;
                madeFor = rad;
                int[] tone = tone(name);
                // A little more than it needs, for the waves to have something to show.
                skin.setShader(face != null ? fill(face, 0, 0, rad * 1.12f)
                        : new LinearGradient(0, -rad, 0, rad, tone[0], tone[1], Shader.TileMode.CLAMP));
                rim = new LinearGradient(-rad * 0.7f, -rad, rad * 0.7f, rad, new int[] {0xD9FFFFFF, 0x26FFFFFF, 0x1AFFFFFF, 0x99FFFFFF},
                        new float[] {0, 0.36f, 0.66f, 1}, Shader.TileMode.CLAMP);
                line.setStyle(Paint.Style.STROKE);
            }
            c.save();
            c.translate(cx, cy);
            line.setShader(null);
            for (int i = 0; i < 2; i++) {
                float s = o[144 + i * 2], a = o[145 + i * 2];
                if (a < 0.01f) continue;
                line.setColor(U.alpha(0xFFFFFFFF, a * 0.42f));
                line.setStrokeWidth(1.6f * U.d / s);
                c.save();
                c.scale(s, s);
                c.drawPath(path, line);
                c.restore();
            }
            c.drawPath(path, skin);
            line.setColor(0xFFFFFFFF);
            line.setShader(rim);
            line.setStrokeWidth(1.8f * U.d);
            c.drawPath(path, line);
            if (face == null) initials(c, Ui.initials(name), 0, 0, rad);
            c.restore();
        }
    }

    // ───────────────────────── a backdrop ─────────────────────────

    /** What a call or a contact card stands in front of. Opaque: nothing under it has to be drawn. */
    static final class Backdrop {
        Bitmap bmp;
        /** Screen pixels to one of the picture's. */
        float scale = 1;
        /** The picture itself fills the top of it. */
        boolean poster;
        /** The person's picture, if there is one, for the drop. */
        Bitmap face;

        void draw(Canvas c) {
            if (scale == 1) {
                c.drawBitmap(bmp, 0, 0, U.bmp);
            } else {
                c.save();
                c.scale(scale, scale);
                c.drawBitmap(bmp, 0, 0, U.bmp);
                c.restore();
            }
        }
    }

    interface Made {
        void on(Backdrop b);
    }

    private static String callOf = "";
    private static Backdrop call;
    private static final ArrayList<Made> callers = new ArrayList<>();

    /**
     * The backdrop of a call. Begun as soon as the call is there, so that it is ready when its screen
     * opens; if it is not, `then` (or null) hears of it. Kept until {@link #over}.
     */
    static Backdrop call(Context x, Person p, String name, Made then) {
        final String key = name + "|" + (p == null ? "" : p.lookup + "|" + p.photo);
        if (!key.equals(callOf)) {
            callOf = key;
            call = null;
            callers.clear();
            android.util.DisplayMetrics m = new android.util.DisplayMetrics();
            x.getSystemService(android.view.WindowManager.class).getDefaultDisplay().getRealMetrics(m);
            backdrop(x, p, name, Math.min(m.widthPixels, m.heightPixels), Math.max(m.widthPixels, m.heightPixels), b -> {
                if (!key.equals(callOf)) return;
                call = b;
                ArrayList<Made> all = new ArrayList<>(callers);
                callers.clear();
                for (Made k : all) k.on(b);
            });
        }
        if (call == null && then != null && !callers.contains(then)) callers.add(then);
        return call;
    }

    /** The last call is over. */
    static void over() {
        callOf = "";
        call = null;
        callers.clear();
    }

    /** Below this a picture that fills the screen looks like what it is. */
    private static final int POSTER = 300;

    /** Makes the backdrop of a person, w x h, and hands it over on the main thread. */
    static void backdrop(Context x, final Person p, final String name, final int w, final int h, final Made then) {
        final Context app = x.getApplicationContext();
        loader.execute(() -> {
            final Backdrop b = new Backdrop();
            try {
                Bitmap big = p == null || p.lookup == null ? null : big(app, p);
                b.poster = big != null && Math.min(big.getWidth(), big.getHeight()) >= POSTER;
                b.face = big != null ? big : p == null ? null : Tel.photo(app, p.photo);
                b.scale = b.poster ? 1 : 2;
                int bw = (int) Math.ceil(w / b.scale), bh = (int) Math.ceil(h / b.scale);
                Bitmap out = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(out);
                Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
                if (b.poster) {
                    // The picture covers the upper two thirds; its reflection, which will be a blur, the rest.
                    float ph = bh * 0.66f, k = Math.max((float) bw / big.getWidth(), ph / big.getHeight());
                    m2(c, big, k, (bw - big.getWidth() * k) / 2, (ph - big.getHeight() * k) * 0.3f, ph, paint, false);
                    m2(c, big, k, (bw - big.getWidth() * k) / 2, (ph - big.getHeight() * k) * 0.3f, ph, paint, true);
                } else if (b.face != null) {
                    float k = Math.max((float) bw / b.face.getWidth(), (float) bh / b.face.getHeight());
                    c.translate((bw - b.face.getWidth() * k) / 2, (bh - b.face.getHeight() * k) / 2);
                    c.scale(k, k);
                    c.drawBitmap(b.face, 0, 0, paint);
                } else {
                    int[] t = tone(name);
                    paint.setShader(new LinearGradient(0, 0, bw * 0.5f, bh, new int[] {t[0], t[1], Ui.mix(t[1], 0xFF101420, 0.6f)},
                            null, Shader.TileMode.CLAMP));
                    c.drawRect(0, 0, bw, bh, paint);
                }
                int[] px = new int[bw * bh];
                out.getPixels(px, 0, bw, 0, 0, bw, bh);
                if (b.poster) Core.nativeMelt(px, bw, bh, bh * 0.34f, bh * 0.62f, 0x80000000, 1.35f);
                else Core.nativeMelt(px, bw, bh, 0, 0, b.face != null ? 0x73000000 : 0x59000000, 1.5f);
                out.setPixels(px, 0, bw, 0, 0, bw, bh);
                out.prepareToDraw();
                b.bmp = out;
            } catch (RuntimeException | OutOfMemoryError e) {
                android.util.Log.w("IosShell", "backdrop: " + e);
            }
            ui.post(() -> {
                if (b.bmp != null) then.on(b);
            });
        });
    }

    /** What the keypad's keys bend: the wallpaper as Home blurred it, or some colours in its place. */
    static void wall(final int w, final int h, final boolean dark, final Made then) {
        final Bitmap src = U.blur;
        loader.execute(() -> {
            final Backdrop b = new Backdrop();
            b.scale = 2;
            int bw = (w + 1) / 2, bh = (h + 1) / 2;
            Bitmap out = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
            if (src != null && !src.isRecycled()) {
                c.scale((float) bw / src.getWidth(), (float) bh / src.getHeight());
                c.drawBitmap(src, 0, 0, paint);
            } else {
                paint.setShader(new LinearGradient(0, 0, bw, bh, new int[] {0xFF3B5B92, 0xFF6C4F8F, 0xFF2C7A7B}, null, Shader.TileMode.CLAMP));
                c.drawRect(0, 0, bw, bh, paint);
            }
            int[] px = new int[bw * bh];
            out.getPixels(px, 0, bw, 0, 0, bw, bh);
            Core.nativeMelt(px, bw, bh, 0, 0, dark ? 0xB8000000 : 0xB3FFFFFF, 1.5f);
            out.setPixels(px, 0, bw, 0, 0, bw, bh);
            out.prepareToDraw();
            b.bmp = out;
            ui.post(() -> then.on(b));
        });
    }

    private static void m2(Canvas c, Bitmap b, float k, float x, float y, float ph, Paint p, boolean below) {
        c.save();
        if (below) {
            c.clipRect(0, ph, c.getWidth(), c.getHeight());
            c.translate(0, 2 * ph);
            c.scale(1, -1);
        } else {
            c.clipRect(0, 0, c.getWidth(), ph);
        }
        c.translate(x, y);
        c.scale(k, k);
        c.drawBitmap(b, 0, 0, p);
        c.restore();
    }

    /** The contact's full-size picture, no larger than the screen needs. Null if there is only a small one. */
    private static Bitmap big(Context c, Person p) {
        ContentResolver cr = c.getContentResolver();
        if (p.photo != null && p.photo.startsWith("file:")) return Tel.photo(c, p.photo); // a test call's
        Uri u = Contacts.getLookupUri(p.id, p.lookup);
        if (u == null) return null;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        try (InputStream in = Contacts.openContactPhotoInputStream(cr, u, true)) {
            if (in == null) return null;
            BitmapFactory.decodeStream(in, null, o);
        } catch (Exception e) {
            return null;
        }
        o.inJustDecodeBounds = false;
        o.inSampleSize = 1;
        while (Math.min(o.outWidth, o.outHeight) / (o.inSampleSize * 2) >= 1000) o.inSampleSize *= 2;
        try (InputStream in = Contacts.openContactPhotoInputStream(cr, u, true)) {
            return in == null ? null : BitmapFactory.decodeStream(in, null, o);
        } catch (Exception e) {
            return null;
        }
    }

    private Faces() {}
}
