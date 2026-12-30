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
        /** Personal: a locked phone may only name the app. msg: someone wrote it. laidHidden: what t1/l1/l2 hold. */
        boolean hide, msg, call, laidHidden;
        float h;
        PendingIntent pi;
        Bitmap icon;

        /** Only the app may be named: always in Private Mode, otherwise on a locked phone if it is personal. */
        boolean hidden(boolean locked) {
            return priv || locked && (hide || call);
        }

        /** What may be shown; title and text themselves always stay the real ones. */
        String title(boolean locked) {
            return hidden(locked) ? app : title;
        }

        String text(boolean locked) {
            return hidden(locked) ? call ? "Call in progress" : LockPrivacy.placeholder(msg) : text;
        }
    }

    static ShellNotifications inst;
    static final ArrayList<N> all = new ArrayList<>();
    static Runnable onChange;
    /** Private Mode (Settings): no notification says who it is from or what it says, unlocked or not. */
    static boolean priv;

    private static final HashMap<String, String> labels = new HashMap<>();
    private static final int[] bucket = new int[Core.MAXS], pkgHash = new int[Core.MAXS], order = new int[Core.MAXS];
    private static final long[] when = new long[Core.MAXS];
    private final Ranking ranking = new Ranking();

    static boolean isPrivate(Context c) {
        return c.getSharedPreferences(ShellService.PREFS, MODE_PRIVATE).getBoolean("private", false);
    }

    static void setPrivate(Context c, boolean on) {
        c.getSharedPreferences(ShellService.PREFS, MODE_PRIVATE).edit().putBoolean("private", on).apply();
        priv = on;
        changed();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        priv = isPrivate(this);
    }

    @Override
    public void onListenerConnected() {
        inst = this;
        all.clear();
        AppCalls.clear();
        try {
            StatusBarNotification[] a = getActiveNotifications();
            if (a != null) for (StatusBarNotification s : a) upsert(s, false);
        } catch (Throwable ignored) {
        }
        changed();
    }

    @Override
    public void onListenerDisconnected() {
        inst = null;
        all.clear();
        AppCalls.clear();
        changed();
    }

    @Override
    public void onDestroy() {
        if (inst == this) inst = null;
        super.onDestroy();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        upsert(sbn, true);
        changed();
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        AppCalls.removed(sbn.getKey());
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

    /** fresh: it was posted just now, rather than found when we connected. */
    private void upsert(StatusBarNotification sbn, boolean fresh) {
        String key = sbn.getKey();
        remove(key);
        Notification n = sbn.getNotification();
        if (n == null || (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
        // Our own call / alarm / timer notifications are shown by the Island and the apps
        // themselves; only the "call back" reminder belongs in Notification Centre.
        if (getPackageName().equals(sbn.getPackageName()) && !"remind".equals(n.getChannelId()) && !TestCalls.APP_CHANNEL.equals(n.getChannelId())
                && !TestCalls.MSG_CHANNEL.equals(n.getChannelId()) && !TestCalls.ALERT_CHANNEL.equals(n.getChannelId())) return;
        // Ringing in Signal, WhatsApp...: the Island or the call screen has it, with its buttons.
        boolean call = AppCalls.posted(this, sbn, label(sbn.getPackageName()));
        if (call && AppCalls.ringing() != null && AppCalls.ringing().key.equals(key)) return;
        Bundle x = n.extras;
        if (x == null) return;
        // A player's playback notification only repeats what Control Center and the Island already
        // show with controls. Whatever else the same app posts (downloads, uploads) stays.
        if (x.containsKey(Notification.EXTRA_MEDIA_SESSION)) return;
        String title = str(x.getCharSequence(Notification.EXTRA_TITLE));
        String text = str(x.getCharSequence(Notification.EXTRA_TEXT));
        if (text.isEmpty()) text = str(x.getCharSequence(Notification.EXTRA_BIG_TEXT));
        // Custom-layout notifications carry no title/text extras: fall back to their ticker.
        if (title.isEmpty() && text.isEmpty()) text = str(n.tickerText);
        if (title.isEmpty() && text.isEmpty()) return;

        int importance = NotificationManager.IMPORTANCE_DEFAULT, vis = n.visibility;
        boolean let = true;
        boolean msg = Notification.CATEGORY_MESSAGE.equals(n.category) || x.containsKey(Notification.EXTRA_MESSAGES);
        try {
            RankingMap map = getCurrentRanking();
            if (map != null && map.getRanking(key, ranking)) {
                importance = ranking.getImportance();
                msg |= ranking.isConversation();
                let = ranking.matchesInterruptionFilter();
                // The user's own per-channel choice can only make it stricter than what the app asked for.
                int own = ranking.getLockscreenVisibilityOverride();
                if (own >= Notification.VISIBILITY_SECRET) vis = Math.min(vis, own);
            }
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
        e.vis = vis;
        e.pi = n.contentIntent;
        e.clearable = sbn.isClearable();
        e.autoCancel = (n.flags & Notification.FLAG_AUTO_CANCEL) != 0;
        String cat = n.category;
        String tpl = x.getString(Notification.EXTRA_TEMPLATE);
        msg |= tpl != null && tpl.contains("MessagingStyle");
        e.msg = msg;
        e.call = call;
        e.hide = LockPrivacy.hide(vis, msg, cat, e.pkg, e.title, e.text);
        boolean live = Notification.CATEGORY_CALL.equals(cat) || Notification.CATEGORY_TRANSPORT.equals(cat)
                || Notification.CATEGORY_NAVIGATION.equals(cat) || Notification.CATEGORY_ALARM.equals(cat)
                || Notification.CATEGORY_STOPWATCH.equals(cat);
        if (live) {
            e.bucket = 0; // live activities: calls, media, navigation, timers
        } else if (msg) {
            e.bucket = 1; // conversations
        } else if (sbn.isOngoing() || importance <= NotificationManager.IMPORTANCE_LOW) {
            e.bucket = 3; // silent / persistent system chatter sinks to the bottom
        } else {
            e.bucket = 2; // regular alerts
        }
        all.add(e);
        while (all.size() > Core.MAXS) all.remove(0);
        Messages.posted(this, sbn, e, fresh && let && importance >= NotificationManager.IMPORTANCE_DEFAULT,
                importance >= NotificationManager.IMPORTANCE_HIGH);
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

    /**
     * Fills dst with the notifications in display order (sorted + grouped by the Rust core).
     * Locked, the secret ones are left out; for the rest the caller must use N.title(true) / N.text(true).
     */
    static int snapshot(N[] dst, boolean locked) {
        N[] src = new N[Math.min(all.size(), Core.MAXS)];
        int n = 0;
        for (int i = 0; i < src.length; i++) {
            N e = all.get(i);
            if (locked && e.vis == Notification.VISIBILITY_SECRET) continue;
            src[n] = e;
            bucket[n] = e.bucket;
            pkgHash[n] = e.pkg.hashCode();
            when[n++] = e.when;
        }
        Core.nativeSortNotifications(n, bucket, pkgHash, when, order);
        int m = Math.min(n, dst.length);
        for (int i = 0; i < m; i++) dst[i] = src[order[i]];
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

    /** Newest first, at most MAX_ITEMS, private and sensitive ones reduced to the app that posted them. */
    private static List<NotifItem> lockSnapshot() {
        ShellNotifications l = inst;
        if (l == null || all.isEmpty()) return Collections.emptyList();
        ArrayList<NotifItem> out = new ArrayList<>(Math.min(all.size(), MAX_ITEMS));
        for (int i = 0; i < all.size(); i++) {
            N n = all.get(i);
            if (n.vis == Notification.VISIBILITY_SECRET) continue;
            String title = n.title(true), text = n.text(true);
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
