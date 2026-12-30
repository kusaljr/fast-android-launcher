package com.f22.iosshell;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Person;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.service.notification.StatusBarNotification;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Messages that have just arrived, for the Dynamic Island to announce: with the stock shade blocked
 * nothing else pops up, and a buzz alone does not say what came. Everything Signal, WhatsApp and
 * Messenger alert about counts, and conversations of any other app; of everything else, what the
 * stock shade would have popped up. Main thread, but for pictures.
 */
final class Messages {
    static final class M {
        String key, pkg, name, text;
        PendingIntent open;
        /** The app wants the notification gone once it has been opened. */
        boolean cancel;
        /** Sender (or group) with the app's icon on the corner; see AppCalls.chip. */
        Bitmap chip;
        /** text broken into n lines for the card, by the Island. */
        final String[] lines = new String[3];
        int n;
    }

    private static final String[] APPS = {"org.thoughtcrime.securesms", "com.whatsapp", "com.whatsapp.w4b", "com.facebook.orca"};
    /** WhatsApp counts in the title: "Family (3 messages)". */
    private static final Pattern COUNT = Pattern.compile("\\s*\\(\\d+ (new )?messages?\\)");
    private static final Handler main = new Handler(Looper.getMainLooper());

    /** The latest message seen per notification: apps repost old ones whenever a new one comes. */
    private static final LinkedHashMap<String, String> seen = new LinkedHashMap<String, String>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> e) {
            return size() > 64;
        }
    };

    /** alerts: it made itself heard, and Do Not Disturb let it. urgent: it is of the kind that pops up. */
    static void posted(Context c, StatusBarNotification sbn, ShellNotifications.N e, boolean alerts, boolean urgent) {
        boolean chat = e.msg || chat(e.pkg);
        if (!chat && !urgent || e.call) return;
        Notification n = sbn.getNotification();
        if ((n.flags & (Notification.FLAG_ONGOING_EVENT | Notification.FLAG_FOREGROUND_SERVICE)) != 0) return;
        Bundle x = n.extras;
        String name = e.title, text = e.text;
        long at = n.when;
        Icon face = n.getLargeIcon();
        boolean mine = false;
        Parcelable[] all = x.getParcelableArray(Notification.EXTRA_MESSAGES);
        if (all != null && all.length > 0 && all[all.length - 1] instanceof Bundle) {
            Bundle m = (Bundle) all[all.length - 1];
            Person who = person(m, "sender_person"), me = person(x, Notification.EXTRA_MESSAGING_PERSON);
            String from = who != null && who.getName() != null ? str(who.getName()) : str(m.getCharSequence("sender"));
            // No sender means the user: a reply from the watch, the web or the notification itself.
            mine = who == null && from.isEmpty() || who != null && me != null && who.getKey() != null && who.getKey().equals(me.getKey());
            at = m.getLong("time", at);
            String body = str(m.getCharSequence("text"));
            if (!body.isEmpty()) text = body;
            String group = str(x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE));
            if (!group.isEmpty()) {
                name = group;
                if (!from.isEmpty() && !from.equals(group)) text = from + ": " + text;
            } else if (!from.isEmpty()) {
                name = from;
            }
            if (face == null && who != null) face = who.getIcon();
        }
        String stamp = at + "|" + text;
        String before = seen.put(e.key, stamp);
        if (stamp.equals(before) || mine || !alerts || !Island.available()) return;
        // A download counting up and the like: announced once, as the app asked.
        if (!chat && before != null && (n.flags & Notification.FLAG_ONLY_ALERT_ONCE) != 0) return;
        final M m = new M();
        m.key = e.key;
        m.pkg = e.pkg;
        if (ShellNotifications.priv) {
            // Private Mode: the app's icon is all that tells one message from another.
            m.name = LockPrivacy.placeholder(chat);
            m.text = "Tap to open";
            face = null;
        } else {
            m.name = COUNT.matcher(name).replaceAll("").trim();
            m.text = text.replace('\n', ' ').trim();
        }
        m.open = n.contentIntent;
        m.cancel = e.autoCancel && e.clearable;
        final Icon pic = face;
        new Thread(() -> {
            float d = c.getResources().getDisplayMetrics().density * Island.FACE / 44; // chip() makes them 44 across
            int px = Math.round(AppCalls.CHIP * d);
            Bitmap f = AppCalls.bitmap(c, pic, px), i = AppCalls.appIcon(c, m.pkg, px);
            main.post(() -> {
                m.chip = AppCalls.chip(c, f, i, d);
                Island.message(m);
            });
        }, "island-msg").start();
    }

    static void open(M m) {
        try {
            if (m.open != null) m.open.send();
        } catch (PendingIntent.CanceledException ignored) {
        }
        if (m.cancel) ShellNotifications.dismiss(m.key);
    }

    private static boolean chat(String pkg) {
        for (String s : APPS) if (s.equals(pkg)) return true;
        return false;
    }

    private static Person person(Bundle b, String key) {
        Parcelable p = b.getParcelable(key);
        return p instanceof Person ? (Person) p : null;
    }

    private static String str(CharSequence s) {
        if (s == null) return "";
        String t = s.toString().trim();
        return t.length() > 320 ? t.substring(0, 320) : t;
    }

    private Messages() {}
}
