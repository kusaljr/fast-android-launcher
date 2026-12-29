package com.f22.iosshell;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.text.format.DateFormat;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;

final class Alarm {
    int id, hour, min, mask;
    boolean on = true, snooze = true, vibrate = true;
    String label = "Alarm", sound = "";
    /** Switch position, animated. */
    float[] p;

    String save() {
        return id + "\t" + hour + "\t" + min + "\t" + mask + "\t" + (on ? 1 : 0) + "\t" + (snooze ? 1 : 0) + "\t"
                + (vibrate ? 1 : 0) + "\t" + sound + "\t" + label.replace('\t', ' ').replace('\n', ' ');
    }

    static Alarm parse(String line) {
        try {
            String[] f = line.split("\t", -1);
            Alarm a = new Alarm();
            a.id = Integer.parseInt(f[0]);
            a.hour = Integer.parseInt(f[1]);
            a.min = Integer.parseInt(f[2]);
            a.mask = Integer.parseInt(f[3]);
            a.on = f[4].equals("1");
            a.snooze = f[5].equals("1");
            a.vibrate = f[6].equals("1");
            a.sound = f[7];
            a.label = f[8];
            return a;
        } catch (RuntimeException e) {
            return null;
        }
    }
}

/** The alarm list and its AlarmManager bookkeeping. Every alarm has its own exact alarm-clock entry. */
final class Alarms {
    static final String FIRE = "com.f22.iosshell.ALARM", TIMER = "com.f22.iosshell.TIMER",
            STOP = "com.f22.iosshell.RING_STOP", SNOOZE = "com.f22.iosshell.RING_SNOOZE";
    static final int SNOOZE_MIN = 9, SNOOZE_BASE = 100000;
    private static final String[] DAYS = {"Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"};

    static ArrayList<Alarm> load(Context c) {
        ArrayList<Alarm> out = new ArrayList<>();
        for (String l : c.getSharedPreferences("clock", 0).getString("alarms", "").split("\n")) {
            Alarm a = l.isEmpty() ? null : Alarm.parse(l);
            if (a != null) out.add(a);
        }
        return out;
    }

    /** Persists the list and brings AlarmManager in line with it. */
    static void save(Context c, ArrayList<Alarm> list) {
        StringBuilder b = new StringBuilder();
        for (Alarm a : list) b.append(a.save()).append('\n');
        c.getSharedPreferences("clock", 0).edit().putString("alarms", b.toString()).apply();
        schedule(c, list);
    }

    /** When the alarm next rings, in wall-clock milliseconds. The day arithmetic is the Rust core's. */
    static long next(Alarm a, long now) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(now);
        int days = Core.nativeNextAlarm(cal.get(Calendar.DAY_OF_WEEK) - 1,
                cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE), a.hour * 60 + a.min, a.mask);
        cal.add(Calendar.DAY_OF_YEAR, days);
        cal.set(Calendar.HOUR_OF_DAY, a.hour);
        cal.set(Calendar.MINUTE, a.min);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }

    private static PendingIntent fire(Context c, int id, boolean snoozed) {
        Intent i = new Intent(c, ClockReceiver.class).setAction(FIRE).putExtra("id", id).putExtra("snoozed", snoozed);
        return PendingIntent.getBroadcast(c, (snoozed ? SNOOZE_BASE : 0) + id, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static PendingIntent show(Context c, int tab) {
        Intent i = new Intent(c, ClockActivity.class).putExtra("tab", tab).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return PendingIntent.getActivity(c, 10 + tab, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static void schedule(Context c, ArrayList<Alarm> list) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        long now = System.currentTimeMillis();
        for (Alarm a : list) {
            PendingIntent pi = fire(c, a.id, false);
            if (a.on) am.setAlarmClock(new AlarmManager.AlarmClockInfo(next(a, now), show(c, 1)), pi);
            else am.cancel(pi);
        }
    }

    static void cancel(Context c, Alarm a) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        am.cancel(fire(c, a.id, false));
        am.cancel(fire(c, a.id, true));
    }

    static void snooze(Context c, int id) {
        long t = System.currentTimeMillis() + SNOOZE_MIN * 60000L;
        c.getSystemService(AlarmManager.class).setAlarmClock(new AlarmManager.AlarmClockInfo(t, show(c, 1)), fire(c, id, true));
    }

    static String repeat(int mask) {
        mask &= 0x7F;
        if (mask == 0) return "Never";
        if (mask == 0x7F) return "Every day";
        if (mask == 0x3E) return "Weekdays";
        if (mask == 0x41) return "Weekends";
        StringBuilder b = new StringBuilder();
        for (int d = 0; d < 7; d++) if ((mask & (1 << d)) != 0) b.append(b.length() > 0 ? " " : "").append(DAYS[d]);
        return b.toString();
    }

    static String time(Context c, int hour, int min) {
        if (DateFormat.is24HourFormat(c)) return (hour < 10 ? "0" : "") + hour + ":" + (min < 10 ? "0" : "") + min;
        int h = hour % 12 == 0 ? 12 : hour % 12;
        return h + ":" + (min < 10 ? "0" : "") + min;
    }

    static String ampm(Context c, int hour) {
        return DateFormat.is24HourFormat(c) ? "" : hour < 12 ? "AM" : "PM";
    }

    private Alarms() {}
}

/**
 * Stopwatch and timer state. It lives here rather than in the Clock screen because the Dynamic
 * Island shows and controls both while the app is in the background, and because it has to
 * survive the process: the stopwatch is anchored to the wall clock on disk, the timer's end is
 * an exact AlarmManager alarm.
 */
final class Chrono {
    static final int IDLE = 0, RUNNING = 1, PAUSED = 2;

    static boolean swRunning;
    /** elapsedRealtimeNanos when a running stopwatch read zero; accumulated nanos when stopped. */
    private static long swBase, swAccum;
    static long[] laps = new long[32]; // cumulative time at each lap, oldest first
    static int lapN;

    static int tmState;
    static long tmTotal, tmEnd, tmLeft; // ms; tmEnd is wall-clock
    static String tmLabel = "Timer";
    private static boolean loaded;
    static Runnable listener;

    static void load(Context c) {
        if (loaded) return;
        loaded = true;
        SharedPreferences p = c.getSharedPreferences("clock", 0);
        swRunning = p.getBoolean("swRun", false);
        swAccum = p.getLong("swAccum", 0);
        // Re-anchor on this boot's monotonic clock.
        if (swRunning) swBase = SystemClock.elapsedRealtimeNanos() - Math.max(0, System.currentTimeMillis() - p.getLong("swWall", 0)) * 1000000L;
        String[] ls = p.getString("swLaps", "").split(",");
        for (String s : ls) {
            if (s.isEmpty()) continue;
            try {
                addLap(Long.parseLong(s));
            } catch (NumberFormatException ignored) {
            }
        }
        tmState = p.getInt("tmState", IDLE);
        tmTotal = p.getLong("tmTotal", 0);
        tmEnd = p.getLong("tmEnd", 0);
        tmLeft = p.getLong("tmLeft", 0);
        if (tmState == RUNNING && tmEnd <= System.currentTimeMillis()) tmState = IDLE;
    }

    private static void persist(Context c) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < lapN; i++) b.append(laps[i]).append(',');
        c.getSharedPreferences("clock", 0).edit().putBoolean("swRun", swRunning).putLong("swAccum", swAccum)
                .putLong("swWall", System.currentTimeMillis() - (swRunning ? swElapsed() / 1000000L : 0))
                .putString("swLaps", b.toString()).putInt("tmState", tmState).putLong("tmTotal", tmTotal)
                .putLong("tmEnd", tmEnd).putLong("tmLeft", tmLeft).apply();
        if (listener != null) listener.run();
        Island.sync();
    }

    // ── stopwatch ──

    static long swElapsed() {
        return swRunning ? SystemClock.elapsedRealtimeNanos() - swBase : swAccum;
    }

    static boolean swActive() {
        return swRunning || swAccum > 0;
    }

    static void swToggle(Context c) {
        if (swRunning) {
            swAccum = swElapsed();
            swRunning = false;
        } else {
            swBase = SystemClock.elapsedRealtimeNanos() - swAccum;
            swRunning = true;
        }
        persist(c);
    }

    private static void addLap(long total) {
        if (lapN == laps.length) laps = java.util.Arrays.copyOf(laps, lapN * 2);
        laps[lapN++] = total;
    }

    /** Lap while running, reset while stopped: the left button of the stopwatch. */
    static void swLapOrReset(Context c) {
        if (swRunning) {
            addLap(swElapsed());
        } else {
            swAccum = 0;
            lapN = 0;
        }
        persist(c);
    }

    // ── timer ──

    static long tmRemaining() {
        return tmState == RUNNING ? Math.max(0, tmEnd - System.currentTimeMillis()) : tmState == PAUSED ? tmLeft : 0;
    }

    private static PendingIntent tmIntent(Context c) {
        return PendingIntent.getBroadcast(c, 7, new Intent(c, ClockReceiver.class).setAction(Alarms.TIMER),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Arms (or disarms) the wake-up for the running timer. Also called after a reboot. */
    static void tmArm(Context c) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        if (tmState == RUNNING) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, tmEnd, tmIntent(c));
        else am.cancel(tmIntent(c));
    }

    static void tmStart(Context c, long ms) {
        if (ms <= 0) return;
        tmTotal = ms;
        tmEnd = System.currentTimeMillis() + ms;
        tmState = RUNNING;
        tmArm(c);
        persist(c);
    }

    static void tmPauseResume(Context c) {
        if (tmState == RUNNING) {
            tmLeft = tmRemaining();
            tmState = PAUSED;
        } else if (tmState == PAUSED) {
            tmEnd = System.currentTimeMillis() + tmLeft;
            tmState = RUNNING;
        }
        tmArm(c);
        persist(c);
    }

    static void tmCancel(Context c) {
        tmState = IDLE;
        tmArm(c);
        notice(c, false);
        persist(c);
    }

    /** Ongoing countdown in the stock shade while the Clock is not on screen. */
    static void notice(Context c, boolean show) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (!show || tmState != RUNNING) {
            nm.cancel(42);
            return;
        }
        nm.createNotificationChannel(new NotificationChannel("timer", "Timer", NotificationManager.IMPORTANCE_LOW));
        nm.notify(42, new Notification.Builder(c, "timer").setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("Timer").setOngoing(true).setShowWhen(true).setWhen(tmEnd).setUsesChronometer(true)
                .setChronometerCountDown(true).setCategory(Notification.CATEGORY_ALARM).setContentIntent(Alarms.show(c, 3)).build());
    }

    private Chrono() {}
}
