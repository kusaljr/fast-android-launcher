package com.f22.iosshell;

import android.app.WallpaperColors;
import android.app.WallpaperManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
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
        byte[] mask = new byte[w * h];
        int rows = Core.nativeWallpaper(px, w, h, top, left, right, look.v, mask);
        if (look.v[BOTTOM] <= 0f) return null;
        if (rows > 0) {
            look.mask = Bitmap.createBitmap(w, rows, Bitmap.Config.ALPHA_8);
            look.mask.copyPixelsFromBuffer(ByteBuffer.wrap(mask, 0, w * rows));
            look.mask.prepareToDraw();
        }
        Core.nativeBlur(px, w, h, 13, 1.45f); // the look of HomeActivity.loadWallpaper, at this size
        look.frost = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
        return look;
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
