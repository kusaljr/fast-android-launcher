package com.f22.iosshell;

import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.util.LruCache;

import java.util.HashSet;

/**
 * Bounded cache of finished icon bitmaps: squircle-clipped, soft shadow baked in, decoded
 * at exactly the on-screen icon size and stored as GPU-only (HARDWARE) bitmaps so there is
 * no second copy on the Java/native heap.
 */
final class Icons {
    /** Enough for three full pages, the dock and the App Library cards. */
    static final int MAX_ICONS = 112;

    final int S, P, B;
    private final HomeActivity a;
    private final Handler bg, ui;
    private final LruCache<String, Bitmap> cache;
    private final HashSet<String> pending = new HashSet<>();

    // Background-thread scratch state.
    private final Path clip, rim;
    private final Paint shadow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint body = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int[] px;
    /** Source density: layers come out about 1.5x the drawn size, never more. */
    private final int dpi;
    private int rendered;
    /**
     * Rendering an icon maps that app's whole resource table. Those tables are only weakly
     * cached by the framework, so one collection after a batch hands tens of MB back.
     */
    private final Runnable release = () -> Runtime.getRuntime().gc();

    Icons(HomeActivity a, Handler bg, Handler ui) {
        this.a = a;
        this.bg = bg;
        this.ui = ui;
        S = U.icon;
        P = U.pad;
        B = S + 2 * P;
        px = new int[S * S];
        dpi = U.d > 2.2f ? 640 : U.d > 1.6f ? 480 : 320;
        final int bytes = B * B * 4;
        cache = new LruCache<String, Bitmap>(bytes * MAX_ICONS) {
            @Override
            protected int sizeOf(String k, Bitmap v) {
                return bytes;
            }
        };
        clip = U.squircle(S);
        float w = Math.max(1f, U.d * 0.75f);
        rim = new Path();
        Matrix m = new Matrix();
        m.setScale((S - w) / S, (S - w) / S, S / 2f, S / 2f);
        clip.transform(m, rim);
        shadow.setColor(0x01000000);
        shadow.setShadowLayer(3.2f * U.d, 0, 1.4f * U.d, 0x42000000);
        edge.setStyle(Paint.Style.STROKE);
        edge.setStrokeWidth(w);
        edge.setShader(new LinearGradient(0, 0, 0, S,
                new int[] {0x59FFFFFF, 0x0DFFFFFF, 0x00FFFFFF, 0x1F000000},
                new float[] {0f, 0.3f, 0.7f, 1f}, Shader.TileMode.CLAMP));
    }

    /** Cached bitmap, or null while it is being rendered off the UI thread. */
    Bitmap get(final App app) {
        Bitmap b = cache.get(app.key);
        if (b == null && pending.add(app.key)) {
            bg.post(() -> {
                final Bitmap r = render(app);
                if (++rendered % 12 == 0) release.run();
                ui.post(() -> {
                    pending.remove(app.key);
                    if (r != null) cache.put(app.key, r);
                    a.iconsChanged();
                    if (pending.isEmpty()) {
                        bg.removeCallbacks(release);
                        bg.postDelayed(release, 700);
                        a.iconsIdle();
                    }
                });
            });
        }
        return b;
    }

    boolean busy() {
        return !pending.isEmpty();
    }

    void forget(String pkg) {
        for (String k : cache.snapshot().keySet()) {
            if (k.startsWith(pkg + "/")) cache.remove(k);
        }
    }

    void trim(boolean all) {
        if (all) cache.evictAll();
        else cache.trimToSize(cache.maxSize() / 2);
    }

    private Bitmap render(App app) {
        try {
            Drawable d = null;
            if ("de.baumann.browser".equals(app.pkg)) {
                try {
                    PackageManager pm = a.getPackageManager();
                    d = pm.getApplicationInfo("com.android.chrome", PackageManager.MATCH_DISABLED_COMPONENTS).loadIcon(pm);
                } catch (Throwable ignored) {
                }
            }
            if (d == null) d = app.info.getIcon(dpi);
            if (d == null) return null;
            Bitmap src = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(src);
            if (d instanceof AdaptiveIconDrawable) {
                // Full-bleed: the layers are 108 units with a 72-unit viewport.
                AdaptiveIconDrawable ad = (AdaptiveIconDrawable) d;
                int o = Math.round(S * 0.25f);
                c.drawColor(0xFFFFFFFF);
                Drawable back = ad.getBackground(), fore = ad.getForeground();
                if (back != null) {
                    back.setBounds(-o, -o, S + o, S + o);
                    back.draw(c);
                }
                if (fore != null) {
                    fore.setBounds(-o, -o, S + o, S + o);
                    fore.draw(c);
                }
            } else {
                legacy(d, src, c);
            }

            Bitmap out = Bitmap.createBitmap(B, B, Bitmap.Config.ARGB_8888);
            Canvas oc = new Canvas(out);
            oc.translate(P, P);
            oc.drawPath(clip, shadow);
            body.setShader(new BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
            oc.drawPath(clip, body);
            body.setShader(null);
            oc.drawPath(rim, edge);
            src.recycle();

            Bitmap hw = out.copy(Bitmap.Config.HARDWARE, false);
            if (hw != null) {
                out.recycle();
                return hw;
            }
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Pre-adaptive icons come in every shape. Solid square-ish art is scaled to fill the
     * squircle; anything else (circles, cut-outs) sits on a white plate like iOS web clips.
     */
    private void legacy(Drawable d, Bitmap src, Canvas c) {
        d.setBounds(0, 0, S, S);
        d.draw(c);
        src.getPixels(px, 0, S, 0, 0, S, S);
        int l = S, t = S, r = -1, b = -1;
        for (int y = 0; y < S; y++) {
            for (int x = 0; x < S; x++) {
                if ((px[y * S + x] >>> 24) > 128) {
                    if (x < l) l = x;
                    if (x > r) r = x;
                    if (y < t) t = y;
                    if (y > b) b = y;
                }
            }
        }
        if (r < 0) return;
        float bw = r - l + 1, bh = b - t + 1, side = Math.max(bw, bh);
        boolean solid = Math.min(bw, bh) / side > 0.9f;
        if (solid) {
            float[] probe = {0.13f, 0.13f, 0.87f, 0.13f, 0.13f, 0.87f, 0.87f, 0.87f,
                    0.5f, 0.04f, 0.5f, 0.96f, 0.04f, 0.5f, 0.96f, 0.5f};
            for (int i = 0; i < probe.length && solid; i += 2) {
                int x = Math.min(S - 1, Math.round(l + probe[i] * (bw - 1)));
                int y = Math.min(S - 1, Math.round(t + probe[i + 1] * (bh - 1)));
                solid = (px[y * S + x] >>> 24) > 215;
            }
        }
        float cx = l + bw / 2, cy = t + bh / 2;
        float k = (solid ? 1.07f : 0.70f) * S / side;
        int plate = 0xFFFFFFFF;
        if (solid) {
            int y = Math.min(S - 1, Math.round(t + 0.05f * bh));
            plate = px[y * S + Math.round(cx)] | 0xFF000000;
        }
        src.eraseColor(plate);
        c.save();
        c.translate(S / 2f - cx * k, S / 2f - cy * k);
        c.scale(k, k);
        d.draw(c);
        c.restore();
    }
}
