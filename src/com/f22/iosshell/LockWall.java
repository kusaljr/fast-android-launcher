package com.f22.iosshell;

import android.app.WallpaperColors;
import android.app.WallpaperManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BlurMaskFilter;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.function.Consumer;

/**
 * What the Lock Screen knows about the current wallpaper: how tall the clock may be, what stands in
 * front of it and how its glass is tinted. Read by Rust (lock.rs) from a third-size copy, once per
 * wallpaper and off the UI thread. All that stays in memory is 13 floats and a mask of a few KB.
 */
final class LockWall {
    static final int BOTTOM = 0, MASK_TOP = 1, MASK_END = 2, TINT = 4, GLASS = 7, RIM = 10, SHADOW = 11, SCRIM = 12;

    /** Indexed by the constants above; lengths are fractions of the screen height. */
    final float[] v = new float[13];
    /** The subject between MASK_TOP and MASK_END, full width; null when nothing hides the clock. */
    Bitmap mask;
    /** The wallpaper blurred, for the glass to stand on. */
    Bitmap frost;

    /** How far the light on the ridge reaches, dp. */
    static final float GLOW = 34;
    /** The skyline's height in each column, or null; then the ridge drawn glowing and as a hairline, and the light's head. */
    float[] ridge;
    Bitmap line, thin, head;
    /** The first screen row of those two, and the screen's height. */
    int lineTop, height;

    private static LockWall sLast;

    /** The blurred wallpaper last made for the Lock Screen, or null. */
    static Bitmap frost() {
        return sLast == null ? null : sLast.frost;
    }

    private static long sLastKey = -1, sPending = -1;
    /** Whoever asked last: the view may have been replaced while its wallpaper was being read. */
    private static Consumer<LockWall> sDone;

    private LockWall() {}

    /** UI thread. Hands the look to {@code done} there too: at once if this wallpaper is known. */
    static void load(Context context, int sw, int sh, float top, float left, float right, Consumer<LockWall> done) {
        final Context app = context.getApplicationContext();
        final WallpaperManager wm = WallpaperManager.getInstance(app);
        // The id changes with every wallpaper set, so it is the whole cache key next to the layout.
        final long key = ((long) wm.getWallpaperId(WallpaperManager.FLAG_SYSTEM) << 32)
                ^ (((long) sw << 20) + ((long) sh << 8) + Math.round(top * 255f));
        if (key == sLastKey) {
            done.accept(sLast);
            return;
        }
        sDone = done;
        if (key == sPending) return;
        sPending = key;
        final Handler ui = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            LockWall look = null;
            try {
                look = analyze(wm, sw, sh, top, left, right);
            } catch (Throwable ignored) { // the clock keeps its default look
            }
            final LockWall out = look;
            ui.post(() -> {
                if (sPending != key) return; // a newer wallpaper overtook this one
                sPending = -1;
                Consumer<LockWall> waiting = sDone;
                sDone = null;
                if (out == null) return;
                sLast = out;
                sLastKey = key;
                waiting.accept(out);
            });
        }, "lock-wall").start();
    }

    private static LockWall analyze(WallpaperManager wm, int sw, int sh, float top, float left, float right) {
        int w = Math.max(64, Math.min(512, sw / 3)) & ~3;
        int h = Math.max(64, Math.round((float) w * sh / sw));
        int[] px = new int[w * h];
        Bitmap small = wm.getWallpaperInfo() == null ? copy(wm, w, h) : null;
        if (small != null) {
            small.getPixels(px, 0, w, 0, 0, w, h);
            small.recycle();
        } else {
            // Live wallpaper, or no permission to read it: its colours are public, so match the
            // glass to those. A flat picture has no skyline, hence no depth effect.
            WallpaperColors c = wm.getWallpaperColors(WallpaperManager.FLAG_SYSTEM);
            Arrays.fill(px, c != null ? c.getPrimaryColor().toArgb() : 0xFF303844);
        }
        LockWall look = new LockWall();
        float[] ridge = new float[w];
        byte[] mask = new byte[w * h];
        int rows = Core.nativeWallpaper(px, w, h, top, left, right, look.v, mask, ridge);
        if (look.v[BOTTOM] <= 0f) return null;
        if (ridge[0] >= 0f) look.trace(ridge, sw, sh);
        if (rows > 0) {
            look.mask = Bitmap.createBitmap(w, rows, Bitmap.Config.ALPHA_8);
            look.mask.copyPixelsFromBuffer(ByteBuffer.wrap(mask, 0, w * rows));
            look.mask.prepareToDraw();
        }
        Core.nativeBlur(px, w, h, 13, 1.45f); // the look of HomeActivity.loadWallpaper, at this size
        look.frost = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
        return look;
    }

    /** Draws the ridge once and for all: from here on the light on it is a matter of moving a clip. */
    private void trace(float[] r, int sw, int sh) {
        float d = U.d, lo = 1f, hi = 0f;
        for (float y : r) {
            lo = Math.min(lo, y);
            hi = Math.max(hi, y);
        }
        height = sh;
        lineTop = (int) (lo * sh - GLOW * d);
        int h = (int) Math.ceil((hi - lo) * sh + 2 * GLOW * d);
        float step = (float) sw / r.length;
        Path path = new Path();
        path.moveTo(-step, r[0] * sh - lineTop);
        for (int i = 0; i < r.length; i++) { // through the midpoints, so the columns never show
            float x = (i + 0.5f) * step, y = r[i] * sh - lineTop, y1 = r[Math.min(i + 1, r.length - 1)] * sh - lineTop;
            path.quadTo(x, y, x + step / 2, (y + y1) / 2);
        }
        path.lineTo(sw + step, r[r.length - 1] * sh - lineTop);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        thin = Bitmap.createBitmap(sw, h, Bitmap.Config.ALPHA_8);
        p.setStrokeWidth(1.1f * d);
        new Canvas(thin).drawPath(path, p);
        line = Bitmap.createBitmap(sw, h, Bitmap.Config.ALPHA_8);
        Canvas c = new Canvas(line);
        p.setStrokeWidth(4 * d);
        p.setAlpha(100);
        p.setMaskFilter(new BlurMaskFilter(7 * d, BlurMaskFilter.Blur.NORMAL));
        c.drawPath(path, p);
        p.setStrokeWidth(2.2f * d);
        p.setAlpha(120);
        p.setMaskFilter(new BlurMaskFilter(2 * d, BlurMaskFilter.Blur.NORMAL));
        c.drawPath(path, p);
        p.setMaskFilter(null);
        p.setStrokeWidth(1.3f * d);
        p.setAlpha(200);
        c.drawPath(path, p);
        p.setAlpha(255);
        int g = Math.round(GLOW * d);
        head = Bitmap.createBitmap(2 * g, 2 * g, Bitmap.Config.ALPHA_8);
        p.setStyle(Paint.Style.FILL);
        p.setShader(new RadialGradient(g, g, g, new int[]{0xFF000000, 0xF2000000, 0x70000000, 0x24000000, 0},
                new float[]{0, 0.07f, 0.18f, 0.48f, 1}, Shader.TileMode.CLAMP));
        new Canvas(head).drawCircle(g, g, g, p);
        head.prepareToDraw();
        thin.prepareToDraw();
        line.prepareToDraw();
        ridge = r;
    }

    /** The wallpaper centre-cropped to w x h, as the system shows it; null if it may not be read. */
    private static Bitmap copy(WallpaperManager wm, int w, int h) {
        Bitmap src = null;
        try (ParcelFileDescriptor f = wm.getWallpaperFile(WallpaperManager.FLAG_SYSTEM)) {
            if (f != null) {
                // Decoded at a fraction of its size: the full picture never exists in memory.
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeFileDescriptor(f.getFileDescriptor(), null, o);
                o.inJustDecodeBounds = false;
                o.inSampleSize = 1;
                while (o.outWidth / (o.inSampleSize * 2) >= w && o.outHeight / (o.inSampleSize * 2) >= h) {
                    o.inSampleSize *= 2;
                }
                src = BitmapFactory.decodeFileDescriptor(f.getFileDescriptor(), null, o);
            }
        } catch (Exception ignored) {
        }
        Drawable d = null;
        if (src == null) { // a built-in default wallpaper has no file
            try {
                d = wm.getDrawable();
            } catch (RuntimeException ignored) {
            }
            if (d == null) return null;
        }
        int sw = src != null ? src.getWidth() : d.getIntrinsicWidth(), sh = src != null ? src.getHeight() : d.getIntrinsicHeight();
        if (sw <= 0 || sh <= 0) {
            sw = w;
            sh = h;
        }
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        float s = Math.max((float) w / sw, (float) h / sh), ow = sw * s, oh = sh * s;
        RectF to = new RectF((w - ow) / 2, (h - oh) / 2, (w + ow) / 2, (h + oh) / 2);
        if (src != null) {
            c.drawBitmap(src, null, to, new Paint(Paint.FILTER_BITMAP_FLAG));
            src.recycle();
        } else {
            d.setBounds(Math.round(to.left), Math.round(to.top), Math.round(to.right), Math.round(to.bottom));
            d.setFilterBitmap(true);
            d.draw(c);
            wm.forgetLoadedWallpaper();
        }
        return out;
    }
}
