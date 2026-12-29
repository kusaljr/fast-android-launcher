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

/** Alarm and timer wake-ups, and the ringing notification's buttons. Not exported. */
public final class ClockReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        String act = i.getAction();
        if (act == null) return;
        Chrono.load(c);
        ArrayList<Alarm> list = Alarms.load(c);
        switch (act) {
            case Alarms.FIRE: {
                int id = i.getIntExtra("id", -1);
                boolean snoozed = i.getBooleanExtra("snoozed", false);
                Alarm hit = null;
                for (Alarm a : list) if (a.id == id) hit = a;
                if (hit == null || (!hit.on && !snoozed)) return;
                if (hit.mask == 0 && !snoozed) hit.on = false; // a one-off alarm switches itself off
                Alarms.save(c, list);
                RingService.start(c, false, hit);
                break;
            }
            case Alarms.TIMER:
                if (Chrono.tmState != Chrono.RUNNING) return;
                Chrono.tmCancel(c);
                RingService.start(c, true, null);
                break;
            case Alarms.STOP:
                RingService.stop(false);
                break;
            case Alarms.SNOOZE:
                RingService.stop(true);
                break;
            default:
                break;
        }
    }
}
