package com.f22.iosshell;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Person;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.RectF;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.os.Parcelable;
import android.os.PowerManager;
import android.service.notification.StatusBarNotification;

import java.util.ArrayList;

/**
 * Calls inside other apps (Signal, WhatsApp, Messenger...). Telecom never hears of them: all there is
 * is the notification the app posts, so that is what is read here, and its own buttons are what
 * answers, declines and hangs up. Unlocked they show in the Dynamic Island; locked, a ringing one
 * gets {@link AppCallActivity}. Main thread only.
 */
final class AppCalls {
    static final class C {
        String key, pkg, app, name;
        boolean ringing, video;
        /** Wall clock time the call connected; 0 if that is not known (dialled, or found under way). */
        long since;
        PendingIntent answer, decline, end, open;
        /** Caller's picture if the app gives one, else the app's icon. Software bitmaps. */
        Bitmap face, icon;
        /** face with the app's icon on its corner, CHIP dp square. */
        Bitmap chip;
    }

    static final ArrayList<C> calls = new ArrayList<>();
    static final float CHIP = 48;

    /** The app that last rang here, and when: its next call under way starts from there. */
    private static String rang;
    private static long rangAt;

    /** The call screen, while it is up. */
    static Runnable listener;

    static C ringing() {
        for (C c : calls) if (c.ringing) return c;
        return null;
    }

    static C ongoing() {
        for (C c : calls) if (!c.ringing) return c;
        return null;
    }

    /** Time on the call, "" if unknown. */
    static String elapsed(C c) {
        return c.since == 0 ? "" : Core.time(Math.max(0, System.currentTimeMillis() - c.since) * 1000000L, Core.FMT_CALL);
    }

    /** The app's own call screen is not what the user is looking at. */
    static boolean away(C c, String front) {
        return !c.pkg.equals(front) || "com.f22.iosshell".equals(c.pkg); // ours only ever posts test calls
    }

    /** Takes in a notification if it is a live call. False if it is not one. */
    static boolean posted(Context ctx, StatusBarNotification sbn, String app) {
        C old = find(sbn.getKey());
        C c = read(ctx, sbn, app, old);
        if (c == null) {
            if (old != null) removed(old.key);
            return false;
        }
        if (c.ringing) {
            rang = c.pkg;
            rangAt = 0;
        } else if (c.since == 0) {
            if (old != null && !old.ringing) c.since = old.since;
            else if (c.pkg.equals(rang) && (rangAt == 0 || System.currentTimeMillis() - rangAt < 10000)) c.since = System.currentTimeMillis();
            rang = null; // answered: the next one starts afresh
        }
        if (old != null) {
            calls.set(calls.indexOf(old), c);
        } else {
            calls.add(c);
        }
        // Unlocked, a call is the Island's. Otherwise it needs the whole screen, once: the user may leave it.
        if (c.ringing && (old == null || !old.ringing) && (locked(ctx) || !Island.available())) show(ctx);
        changed();
        return true;
    }

    static void removed(String key) {
        C c = find(key);
        if (c == null) return;
        calls.remove(c);
        if (c.ringing) rangAt = System.currentTimeMillis();
        changed();
    }

    static void clear() {
        if (calls.isEmpty()) return;
        calls.clear();
        changed();
    }

    private static C find(String key) {
        for (C c : calls) if (c.key.equals(key)) return c;
        return null;
    }

    static void changed() {
        Island.sync();
        if (listener != null) listener.run();
    }

    static boolean locked(Context c) {
        return ShellService.lockedDown(c) || !c.getSystemService(PowerManager.class).isInteractive();
    }

    static void show(Context c) {
        try {
            c.startActivity(new Intent(c, AppCallActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NO_USER_ACTION | Intent.FLAG_ACTIVITY_NO_ANIMATION));
        } catch (RuntimeException ignored) {
        }
    }

    /** Presses one of the app's buttons; without one, opens the app. */
    static void send(C c, PendingIntent pi) {
        if (c == null) return;
        if (pi == null) pi = c.open;
        if (pi == null) return;
        try {
            pi.send();
        } catch (PendingIntent.CanceledException ignored) {
        }
    }

    // ───────────────────────── reading the notification ─────────────────────────

    private static C read(Context ctx, StatusBarNotification sbn, String app, C old) {
        Notification n = sbn.getNotification();
        Bundle x = n.extras;
        if (x == null || (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return null;
        String tpl = x.getString(Notification.EXTRA_TEMPLATE);
        boolean styled = tpl != null && tpl.endsWith("CallStyle"), cat = Notification.CATEGORY_CALL.equals(n.category);
        if (!styled && !cat && n.fullScreenIntent == null) return null; // nearly everything stops here
        C c = new C();
        if (styled) {
            c.answer = intent(x, "android.answerIntent");
            c.decline = intent(x, "android.declineIntent");
            c.end = intent(x, "android.hangUpIntent");
        }
        Notification.Action[] acts = n.actions == null ? new Notification.Action[0] : n.actions;
        String[] titles = new String[acts.length];
        for (int i = 0; i < acts.length; i++) titles[i] = acts[i].title == null ? "" : acts[i].title.toString();
        boolean live = (n.flags & (Notification.FLAG_ONGOING_EVENT | Notification.FLAG_NO_CLEAR
                | Notification.FLAG_FOREGROUND_SERVICE)) != 0;
        int is = Core.nativeCallNote(styled ? x.getInt("android.callType") : 0,
                (cat ? Core.CALL_CATEGORY : 0) | (live ? Core.CALL_LIVE : 0)
                        | (n.fullScreenIntent != null ? Core.CALL_FULL : 0) | (c.answer != null ? Core.CALL_ANSWER : 0)
                        | (c.decline != null ? Core.CALL_DECLINE : 0) | (c.end != null ? Core.CALL_END : 0), titles);
        if (is == 0) return null;
        c.ringing = (is & 15) == 1;
        if (c.answer == null) c.answer = button(acts, is >> 4 & 15);
        if (c.decline == null) c.decline = button(acts, is >> 8 & 15);
        if (c.end == null) c.end = button(acts, is >> 12 & 15);

        c.key = sbn.getKey();
        c.pkg = sbn.getPackageName();
        c.app = app;
        c.video = x.getBoolean("android.callIsVideo");
        c.open = n.contentIntent != null ? n.contentIntent : n.fullScreenIntent;
        if (x.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER) && n.when > 0 && n.when <= System.currentTimeMillis()) c.since = n.when;
        Parcelable p = x.getParcelable("android.callPerson");
        Person who = p instanceof Person ? (Person) p : null;
        CharSequence name = who != null ? who.getName() : null;
        if (blank(name)) name = x.getCharSequence(Notification.EXTRA_TITLE);
        // Some put their own name first and the caller in the text.
        if (blank(name) || name.toString().trim().equalsIgnoreCase(app)) {
            CharSequence text = x.getCharSequence(Notification.EXTRA_TEXT);
            if (!blank(text)) name = text;
        }
        c.name = blank(name) ? app : name.toString().trim();

        Icon pic = who != null && who.getIcon() != null ? who.getIcon() : n.getLargeIcon();
        // Reposted every so often: the pictures are only made again when there is a new one.
        if (old != null && old.name.equals(c.name) && (old.face != null || pic == null)) {
            c.face = old.face;
            c.icon = old.icon;
            c.chip = old.chip;
            return c;
        }
        float d = ctx.getResources().getDisplayMetrics().density;
        int px = Math.round(116 * d);
        c.face = bitmap(ctx, pic, px);
        c.icon = appIcon(ctx, c.pkg, px);
        c.chip = chip(ctx, c.face, c.icon, d);
        return c;
    }

    /** The Island's picture, finished: it redraws in software, so a frame should be one plain copy. */
    static Bitmap chip(Context ctx, Bitmap face, Bitmap icon, float d) {
        Bitmap b = Bitmap.createBitmap(Math.round(CHIP * d), Math.round(CHIP * d), Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(b);
        U.ensure(ctx);
        Ui.init();
        Ui.avatar(cv, 22 * d, 22 * d, 22 * d, "", face != null ? face : icon);
        if (face != null && icon != null) // which app, on the corner of the caller's picture
            cv.drawBitmap(icon, null, new RectF(28 * d, 28 * d, CHIP * d, CHIP * d), U.bmp);
        return b;
    }

    private static PendingIntent button(Notification.Action[] acts, int i) {
        return i == 0 ? null : acts[i - 1].actionIntent;
    }

    private static boolean blank(CharSequence s) {
        return s == null || s.toString().trim().isEmpty();
    }

    private static PendingIntent intent(Bundle x, String key) {
        Parcelable p = x.getParcelable(key);
        return p instanceof PendingIntent ? (PendingIntent) p : null;
    }

    static Bitmap appIcon(Context ctx, String pkg, int px) {
        try {
            return bitmap(ctx.getPackageManager().getApplicationIcon(pkg), px);
        } catch (Exception e) {
            return null;
        }
    }

    static Bitmap bitmap(Context ctx, Icon i, int px) {
        try {
            return i == null ? null : bitmap(i.loadDrawable(ctx), px);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The Island is software rendered and cannot draw GPU-backed bitmaps, which icons often are. */
    private static Bitmap bitmap(Drawable d, int px) {
        if (d == null) return null;
        try {
            if (d instanceof BitmapDrawable) {
                Bitmap b = ((BitmapDrawable) d).getBitmap();
                if (b != null && b.getConfig() == Bitmap.Config.HARDWARE) b = b.copy(Bitmap.Config.ARGB_8888, false);
                if (b != null) return Bitmap.createScaledBitmap(b, px, px, true);
            }
            Bitmap out = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
            d.setBounds(0, 0, px, px);
            d.draw(new Canvas(out));
            return out;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private AppCalls() {}
}
