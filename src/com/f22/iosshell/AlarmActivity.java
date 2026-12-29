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

/** The ringing screen over the Lock Screen: time, label, a big Snooze and a Stop. */
public final class AlarmActivity extends Activity {
    private static AlarmActivity inst;
    static boolean showing;

    static void close() {
        if (inst != null) inst.finishAndRemoveTask();
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (RingService.inst == null) {
            finish();
            return;
        }
        inst = this;
        U.ensure(this);
        Ui.init();
        G.init(this);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(0);
        getWindow().setNavigationBarColor(0);
        setContentView(new Face(this));
    }

    @Override
    protected void onStart() {
        super.onStart();
        showing = true;
        AppAct.shown++;
        Island.sync();
    }

    @Override
    protected void onStop() {
        showing = false;
        AppAct.shown = Math.max(0, AppAct.shown - 1);
        ShellService.gpuIdle();
        super.onStop();
        Island.sync();
    }

    @Override
    protected void onDestroy() {
        if (inst == this) inst = null;
        super.onDestroy();
    }

    /** Any hardware key silences it the gentle way, as on iOS. */
    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_UP) {
            RingService s = RingService.inst;
            RingService.stop(s != null && s.canSnooze);
            return true;
        }
        return super.onKeyDown(code, e);
    }

    @Override
    public void onBackPressed() {
    }

    private static final class Face extends View {
        private int hot;

        Face(Activity a) {
            super(a);
        }

        private float snoozeY() {
            return getHeight() * 0.62f;
        }

        private float stopY() {
            return getHeight() - U.dp(150);
        }

        @Override
        protected void onDraw(Canvas c) {
            RingService s = RingService.inst;
            float d = U.d, w = getWidth(), h = getHeight();
            c.drawColor(0xFF000000);
            if (s == null) return;
            long now = System.currentTimeMillis();
            Calendar cal = Calendar.getInstance();
            G.draw(c, s.timer ? G.TIMER : G.ALARM, w / 2, h * 0.16f, 34 * d, 0xFFFF9F0A);
            Ui.font(22, U.medium, 0xFFFFFFFF, Paint.Align.CENTER);
            c.drawText(s.label, w / 2, h * 0.16f + 52 * d, Ui.tp);
            Ui.font(96, Ui.thin, 0xFFFFFFFF, Paint.Align.CENTER);
            c.drawText(Alarms.time(getContext(), cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE)), w / 2, h * 0.40f, Ui.tp);
            if (s.canSnooze) {
                float y = snoozeY();
                Ui.fill.setColor(hot == 1 ? 0xFFB36F07 : 0xFFFF9F0A);
                c.drawRoundRect(w / 2 - 130 * d, y - 34 * d, w / 2 + 130 * d, y + 34 * d, 34 * d, 34 * d, Ui.fill);
                Ui.font(24, U.semi, 0xFF000000, Paint.Align.CENTER);
                c.drawText("Snooze", w / 2, y + 8.5f * d, Ui.tp);
            }
            float y = stopY();
            Ui.fill.setColor(hot == 2 ? 0xFF48484A : 0xFF2C2C2E);
            c.drawRoundRect(w / 2 - 84 * d, y - 28 * d, w / 2 + 84 * d, y + 28 * d, 28 * d, 28 * d, Ui.fill);
            Ui.font(20, U.semi, 0xFFFFFFFF, Paint.Align.CENTER);
            c.drawText("Stop", w / 2, y + 7 * d, Ui.tp);
            postInvalidateDelayed(60000 - now % 60000);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            RingService s = RingService.inst;
            float y = e.getY();
            int k = s != null && s.canSnooze && Math.abs(y - snoozeY()) < U.dp(44) ? 1 : Math.abs(y - stopY()) < U.dp(40) ? 2 : 0;
            if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                if (k != 0 && k == hot) RingService.stop(k == 1);
                k = 0;
            } else if (e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                k = 0;
            }
            if (k != hot) {
                hot = k;
                invalidate();
            }
            return true;
        }
    }
}
