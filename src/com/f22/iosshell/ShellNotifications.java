package com.f22.iosshell;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

/**
 * The shell's one notification listener. Keeps a featherweight mirror of the live notifications
 * (strings + PendingIntent only, never the StatusBarNotification or its bitmaps), which feeds
 * both the Liquid Glass Notification Center and the Lock Screen with zero IPC. Also the token
 * that lets MediaSessionManager hand us the active media sessions.
 */
public final class ShellNotifications extends NotificationListenerService {

    static final class N {
        String key, pkg, app, title, text;
        String t1, l1, l2, ago; // laid out lazily by the sheet
        int id, bucket, lines, vis;
        long when;
        boolean clearable, autoCancel, laid;
        float h;
        PendingIntent pi;
        Bitmap icon;
    }

    static ShellNotifications inst;
    static final ArrayList<N> all = new ArrayList<>();
    static Runnable onChange;

    private static final HashMap<String, String> labels = new HashMap<>();
    private static final int[] bucket = new int[Core.MAXS], pkgHash = new int[Core.MAXS], order = new int[Core.MAXS];
    private static final long[] when = new long[Core.MAXS];
    private final Ranking ranking = new Ranking();

    @Override
    public void onListenerConnected() {
        inst = this;
        all.clear();
        try {
            StatusBarNotification[] a = getActiveNotifications();
            if (a != null) for (StatusBarNotification s : a) upsert(s);
        } catch (Throwable ignored) {
        }
        changed();
    }

    @Override
    public void onListenerDisconnected() {
        inst = null;
        all.clear();
        changed();
    }

    @Override
    public void onDestroy() {
        if (inst == this) inst = null;
        super.onDestroy();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        upsert(sbn);
        changed();
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (remove(sbn.getKey())) changed();
    }

    private static void changed() {
        Runnable r = onChange;
        if (r != null) r.run();
        Callback cb = sCallback.get();
        if (cb != null) cb.onNotificationsUpdated(lockSnapshot());
    }

    private static boolean remove(String key) {
        for (int i = all.size() - 1; i >= 0; i--) {
            if (all.get(i).key.equals(key)) {
                all.remove(i);
                return true;
            }
        }
        return false;
    }

    private static String str(CharSequence cs) {
        if (cs == null) return "";
        String s = cs.toString().trim();
        return s.length() > 320 ? s.substring(0, 320) : s;
    }

    private void upsert(StatusBarNotification sbn) {
        String key = sbn.getKey();
        remove(key);
        Notification n = sbn.getNotification();
        if (n == null || (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
        // Our own call / alarm / timer notifications are shown by the Island and the apps
        // themselves; only the "call back" reminder belongs in Notification Centre.
        if (getPackageName().equals(sbn.getPackageName()) && !"remind".equals(n.getChannelId())) return;
        Bundle x = n.extras;
        if (x == null) return;
        String title = str(x.getCharSequence(Notification.EXTRA_TITLE));
        String text = str(x.getCharSequence(Notification.EXTRA_TEXT));
        if (text.isEmpty()) text = str(x.getCharSequence(Notification.EXTRA_BIG_TEXT));
        // Custom-layout notifications carry no title/text extras: fall back to their ticker.
        if (title.isEmpty() && text.isEmpty()) text = str(n.tickerText);
        if (title.isEmpty() && text.isEmpty()) return;

        int importance = NotificationManager.IMPORTANCE_DEFAULT;
        try {
            RankingMap map = getCurrentRanking();
            if (map != null && map.getRanking(key, ranking)) importance = ranking.getImportance();
        } catch (Throwable ignored) {
        }
        if (importance <= NotificationManager.IMPORTANCE_MIN) return;

        N e = new N();
        e.key = key;
        e.id = key.hashCode();
        e.pkg = sbn.getPackageName();
        e.app = label(e.pkg);
        if (title.isEmpty()) {
            title = e.app;
        }
        e.title = title;
        e.text = text.replace('\n', ' ');
        e.when = sbn.getPostTime();
        e.vis = n.visibility;
        e.pi = n.contentIntent;
        e.clearable = sbn.isClearable();
        e.autoCancel = (n.flags & Notification.FLAG_AUTO_CANCEL) != 0;
        String cat = n.category;
        String tpl = x.getString(Notification.EXTRA_TEMPLATE);
        boolean live = Notification.CATEGORY_CALL.equals(cat) || Notification.CATEGORY_TRANSPORT.equals(cat)
                || Notification.CATEGORY_NAVIGATION.equals(cat) || Notification.CATEGORY_ALARM.equals(cat)
                || Notification.CATEGORY_STOPWATCH.equals(cat);
        if (live) {
            e.bucket = 0; // live activities: calls, media, navigation, timers
        } else if (Notification.CATEGORY_MESSAGE.equals(cat) || (tpl != null && tpl.contains("MessagingStyle"))) {
            e.bucket = 1; // conversations
        } else if (sbn.isOngoing() || importance <= NotificationManager.IMPORTANCE_LOW) {
            e.bucket = 3; // silent / persistent system chatter sinks to the bottom
        } else {
            e.bucket = 2; // regular alerts
        }
        all.add(e);
        while (all.size() > Core.MAXS) all.remove(0);
    }

    private String label(String pkg) {
        String l = labels.get(pkg);
        if (l != null) return l;
        try {
            PackageManager pm = getPackageManager();
            l = String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (Throwable t) {
            l = pkg;
        }
        if (labels.size() > 64) labels.clear();
        labels.put(pkg, l);
        return l;
    }

    /** Fills dst with the notifications in display order (sorted + grouped by the Rust core). */
    static int snapshot(N[] dst) {
        int n = Math.min(all.size(), Core.MAXS);
        for (int i = 0; i < n; i++) {
            N e = all.get(i);
            bucket[i] = e.bucket;
            pkgHash[i] = e.pkg.hashCode();
            when[i] = e.when;
        }
        Core.nativeSortNotifications(n, bucket, pkgHash, when, order);
        int m = Math.min(n, dst.length);
        for (int i = 0; i < m; i++) dst[i] = all.get(order[i]);
        for (int i = m; i < dst.length; i++) dst[i] = null;
        return m;
    }

    static void dismiss(N e) {
        remove(e.key);
        ShellNotifications l = inst;
        if (l != null) {
            try {
                l.cancelNotification(e.key);
            } catch (Throwable ignored) {
            }
        }
    }

    // ───────────────────────── Lock Screen view of the same mirror ─────────────────────────

    static final int MAX_ITEMS = 24; // MAX_CARDS in lock.rs

    /** One lock screen card. Built only while a lock screen is on show. */
    static final class NotifItem {
        final String key, pkg, appName, title, text;
        final long postTime;
        final PendingIntent contentIntent;
        final boolean clearable, autoCancel;

        NotifItem(N n, String title, String text) {
            key = n.key;
            pkg = n.pkg;
            appName = n.app;
            this.title = title;
            this.text = text;
            postTime = n.when;
            contentIntent = n.pi;
            clearable = n.clearable;
            autoCancel = n.autoCancel;
        }
    }

    interface Callback {
        void onNotificationsUpdated(List<NotifItem> items);
    }

    private static WeakReference<Callback> sCallback = new WeakReference<>(null);

    /** The lock screen registers while it exists; with none, a notification costs it nothing. */
    static void setCallback(Callback cb) {
        sCallback = new WeakReference<>(cb);
    }

    static List<NotifItem> getSnapshot() {
        return lockSnapshot();
    }

    /** Newest first, at most MAX_ITEMS, honouring "hide sensitive content on the lock screen". */
    private static List<NotifItem> lockSnapshot() {
        ShellNotifications l = inst;
        if (l == null || all.isEmpty()) return Collections.emptyList();
        boolean hidePrivate = Settings.Secure.getInt(l.getContentResolver(),
                "lock_screen_allow_private_notifications", 1) == 0;
        ArrayList<NotifItem> out = new ArrayList<>(Math.min(all.size(), MAX_ITEMS));
        for (int i = 0; i < all.size(); i++) {
            N n = all.get(i);
            if (n.vis == Notification.VISIBILITY_SECRET) continue;
            String title = n.title, text = n.text;
            if (hidePrivate && n.vis != Notification.VISIBILITY_PUBLIC) {
                title = n.app;
                text = "Notification";
            }
            if (title.length() > 64) title = title.substring(0, 64);
            if (text.length() > 110) text = text.substring(0, 110);
            out.add(new NotifItem(n, title, text));
        }
        Collections.sort(out, (a, b) -> Long.compare(b.postTime, a.postTime));
        while (out.size() > MAX_ITEMS) out.remove(out.size() - 1);
        return out;
    }

    static void dismiss(String key) {
        ShellNotifications l = inst;
        if (l != null && key != null) {
            try {
                l.cancelNotification(key);
            } catch (Throwable ignored) {
            }
        }
    }

    static boolean isAccessGranted(Context ctx) {
        String flat = Settings.Secure.getString(ctx.getContentResolver(), "enabled_notification_listeners");
        return flat != null && flat.contains(new ComponentName(ctx, ShellNotifications.class).flattenToString());
    }

    /** The posting app's icon with rounded corners, cut once instead of clipped every frame. */
    static Bitmap loadTinyIcon(Context ctx, NotifItem item, int sizePx) {
        try {
            Drawable d = ctx.getPackageManager().getApplicationIcon(item.pkg);
            Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            d.setBounds(0, 0, sizePx, sizePx);
            d.draw(c);
            Path corners = new Path();
            corners.setFillType(Path.FillType.INVERSE_WINDING);
            corners.addRoundRect(0, 0, sizePx, sizePx, sizePx * 0.265f, sizePx * 0.265f, Path.Direction.CW);
            Paint erase = new Paint(Paint.ANTI_ALIAS_FLAG);
            erase.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
            c.drawPath(corners, erase);
            return bmp;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
