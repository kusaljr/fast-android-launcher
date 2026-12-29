package com.f22.iosshell;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Boot, app update, clock or time-zone change: AlarmManager has forgotten or mistimed every
 * alarm, so arm them all again. This is the only exported receiver of the Clock, and all it can
 * be made to do is that idempotent re-arm; the wake-ups themselves go to {@link ClockReceiver}.
 */
public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        Chrono.load(c);
        Alarms.schedule(c, Alarms.load(c));
        Chrono.tmArm(c);
    }
}
