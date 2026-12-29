package com.f22.iosshell;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

/** Call notification buttons and the "Remind Me" alarm. Not exported: only our own PendingIntents reach it. */
public final class CallReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        String act = i.getAction();
        if (CallService.ANSWER.equals(act)) {
            CallService.answer();
        } else if (CallService.DECLINE.equals(act)) {
            CallService.decline(null);
        } else if (CallService.END.equals(act)) {
            CallService.end();
        } else if (CallService.REMIND.equals(act)) {
            String number = i.getStringExtra("number"), name = i.getStringExtra("name");
            if (number == null || number.isEmpty()) return;
            NotificationManager nm = c.getSystemService(NotificationManager.class);
            nm.createNotificationChannel(new NotificationChannel("remind", "Call reminders", NotificationManager.IMPORTANCE_HIGH));
            PendingIntent dial = PendingIntent.getActivity(c, number.hashCode(), new Intent(c, PhoneActivity.class)
                    .setAction(Intent.ACTION_DIAL).setData(Uri.fromParts("tel", number, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            nm.notify(number.hashCode(), new Notification.Builder(c, "remind").setSmallIcon(android.R.drawable.stat_sys_phone_call)
                    .setContentTitle("Call Back " + (name == null || name.isEmpty() ? number : name)).setContentText("Reminder")
                    .setCategory(Notification.CATEGORY_REMINDER).setAutoCancel(true).setContentIntent(dial).build());
        }
    }
}
