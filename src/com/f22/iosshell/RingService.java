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

/**
 * Rings: loops the alarm sound on the alarm stream, vibrates, and holds a foreground
 * notification with Snooze / Stop. What the user sees is the Dynamic Island when the phone is
 * in use, and the full-screen {@link AlarmActivity} when it is locked or the Island is off.
 */
public final class RingService extends Service {
    static RingService inst;
    boolean timer, canSnooze;
    String label = "Alarm";
    int alarmId;
    long since;
    private MediaPlayer mp;
    private Vibrator vib;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Runnable timeout = () -> stop(canSnooze);

    static void start(Context c, boolean timer, Alarm a) {
        Intent i = new Intent(c, RingService.class).putExtra("timer", timer);
        if (a != null) {
            i.putExtra("id", a.id).putExtra("label", a.label).putExtra("sound", a.sound)
                    .putExtra("snooze", a.snooze).putExtra("vibrate", a.vibrate);
        }
        c.startForegroundService(i);
    }

    static void stop(boolean snooze) {
        RingService s = inst;
        if (s == null) return;
        if (snooze && !s.timer) Alarms.snooze(s, s.alarmId);
        s.quiet();
        s.stopForeground(true);
        s.stopSelf();
        inst = null;
        AlarmActivity.close();
        Island.sync();
    }

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }

    private PendingIntent action(String act) {
        return PendingIntent.getBroadcast(this, 0, new Intent(this, ClockReceiver.class).setAction(act),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    @Override
    public int onStartCommand(Intent i, int flags, int startId) {
        if (i == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        quiet();
        inst = this;
        timer = i.getBooleanExtra("timer", false);
        alarmId = i.getIntExtra("id", -1);
        canSnooze = !timer && i.getBooleanExtra("snooze", true);
        String l = i.getStringExtra("label");
        label = timer ? "Timer" : l == null || l.isEmpty() ? "Alarm" : l;
        since = System.currentTimeMillis();

        KeyguardManager km = getSystemService(KeyguardManager.class);
        PowerManager pm = getSystemService(PowerManager.class);
        boolean island = Island.available() && pm.isInteractive() && !km.isKeyguardLocked() && !LockController.covering();
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel loud = new NotificationChannel("ring", "Alarms", NotificationManager.IMPORTANCE_HIGH);
        loud.setSound(null, null);
        loud.enableVibration(false);
        loud.setBypassDnd(true);
        nm.createNotificationChannel(loud);
        nm.createNotificationChannel(new NotificationChannel("ring_island", "Alarms (Dynamic Island)", NotificationManager.IMPORTANCE_LOW));
        Intent full = new Intent(this, AlarmActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_USER_ACTION);
        PendingIntent fpi = PendingIntent.getActivity(this, 1, full, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, island ? "ring_island" : "ring")
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm).setContentTitle(label)
                .setContentText(timer ? "Timer finished" : DateFormat.getTimeFormat(this).format(new Date(since)))
                .setCategory(Notification.CATEGORY_ALARM).setOngoing(true).setContentIntent(fpi)
                .addAction(new Notification.Action.Builder(null, "Stop", action(Alarms.STOP)).build());
        if (canSnooze) b.addAction(new Notification.Action.Builder(null, "Snooze", action(Alarms.SNOOZE)).build());
        if (!island) b.setFullScreenIntent(fpi, true);
        startForeground(41, b.build());

        Uri uri = null;
        String sound = i.getStringExtra("sound");
        if (sound != null && !sound.isEmpty()) uri = Uri.parse(sound);
        if (uri == null) uri = RingtoneManager.getActualDefaultRingtoneUri(this, RingtoneManager.TYPE_ALARM);
        if (uri == null) uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
        AudioAttributes aa = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
        for (int attempt = 0; attempt < 2 && mp == null; attempt++) {
            try {
                MediaPlayer m = new MediaPlayer();
                m.setAudioAttributes(aa);
                m.setDataSource(this, attempt == 0 && uri != null ? uri : RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE));
                m.setLooping(true);
                m.prepare();
                m.start();
                mp = m;
            } catch (Exception e) {
                mp = null; // a deleted custom sound: fall back to the ringtone
            }
        }
        if (timer || i.getBooleanExtra("vibrate", true)) {
            vib = getSystemService(Vibrator.class);
            if (vib != null) vib.vibrate(VibrationEffect.createWaveform(new long[] {0, 700, 500}, 0), aa);
        }
        h.removeCallbacks(timeout);
        h.postDelayed(timeout, 10 * 60000L);
        if (island) {
            Island.sync();
        } else {
            try {
                startActivity(full);
            } catch (RuntimeException ignored) {
            }
        }
        return START_NOT_STICKY;
    }

    private void quiet() {
        h.removeCallbacks(timeout);
        if (mp != null) {
            try {
                mp.stop();
            } catch (RuntimeException ignored) {
            }
            mp.release();
            mp = null;
        }
        if (vib != null) vib.cancel();
        vib = null;
    }

    @Override
    public void onDestroy() {
        quiet();
        if (inst == this) inst = null;
        super.onDestroy();
    }
}
