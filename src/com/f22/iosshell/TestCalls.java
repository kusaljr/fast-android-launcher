package com.f22.iosshell;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Person;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.telecom.Connection;
import android.telecom.ConnectionRequest;
import android.telecom.ConnectionService;
import android.telecom.DisconnectCause;
import android.telecom.PhoneAccount;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;

/**
 * A loopback calling account for testing the in-call screen and the Island without touching the
 * cellular network: its calls connect to nobody. It only exists while registered through
 * {@link TestReceiver}, which takes the DUMP permission (the ADB shell), and Telecom keeps the
 * account disabled until `telecom set-phone-account-enabled` switches it on.
 */
public final class TestCalls extends ConnectionService {
    static final String APP_CHANNEL = "test_call", MSG_CHANNEL = "test_message", ALERT_CHANNEL = "test_alert";

    /** What a messenger posts: a conversation with the sender's picture, opening our settings. No text: takes it away. */
    static void message(Context c, String name, String text, long at) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (text == null) {
            nm.cancel(MSG_CHANNEL, 1);
            nm.deleteNotificationChannel(MSG_CHANNEL);
            return;
        }
        nm.createNotificationChannel(new NotificationChannel(MSG_CHANNEL, "Test message", NotificationManager.IMPORTANCE_DEFAULT));
        Bitmap face = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
        face.eraseColor(0xFFBF5AF2);
        Person who = new Person.Builder().setName(name).setIcon(Icon.createWithBitmap(face)).build();
        nm.notify(MSG_CHANNEL, 1, new Notification.Builder(c, MSG_CHANNEL).setSmallIcon(android.R.drawable.stat_notify_chat)
                .setStyle(new Notification.MessagingStyle(new Person.Builder().setName("Me").build()).addMessage(text, at, who))
                .setContentIntent(PendingIntent.getActivity(c, 0, new Intent(c, SettingsActivity.class), PendingIntent.FLAG_IMMUTABLE))
                .setAutoCancel(true).build());
    }

    /** What a bank or a delivery app posts: a plain notification of the kind that pops up. No text: takes it away. */
    static void alert(Context c, String title, String text) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (text == null) {
            nm.cancel(ALERT_CHANNEL, 1);
            nm.deleteNotificationChannel(ALERT_CHANNEL);
            return;
        }
        nm.createNotificationChannel(new NotificationChannel(ALERT_CHANNEL, "Test alert", NotificationManager.IMPORTANCE_HIGH));
        nm.notify(ALERT_CHANNEL, 1, new Notification.Builder(c, ALERT_CHANNEL).setSmallIcon(android.R.drawable.stat_notify_more)
                .setContentTitle(title).setContentText(text)
                .setContentIntent(PendingIntent.getActivity(c, 0, new Intent(c, SettingsActivity.class), PendingIntent.FLAG_IMMUTABLE))
                .setAutoCancel(true).build());
    }

    /** What Signal or WhatsApp post for a call: a category, two buttons and a full screen intent. */
    static void appCall(Context c, String op, String name) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if ("append".equals(op)) {
            nm.cancel(APP_CHANNEL, 1);
            nm.deleteNotificationChannel(APP_CHANNEL);
            return;
        }
        nm.createNotificationChannel(new NotificationChannel(APP_CHANNEL, "Test call", NotificationManager.IMPORTANCE_LOW));
        boolean ring = "appcall".equals(op);
        Notification.Builder b = new Notification.Builder(c, APP_CHANNEL).setSmallIcon(android.R.drawable.stat_sys_phone_call)
                .setContentTitle(name).setContentText(ring ? "Incoming call" : "Ongoing call").setOngoing(true)
                .setCategory(Notification.CATEGORY_CALL);
        if (ring) {
            b.setFullScreenIntent(press(c, "none", name), true);
            b.addAction(new Notification.Action.Builder(null, "Decline", press(c, "append", name)).build());
            b.addAction(new Notification.Action.Builder(null, "Answer", press(c, "applive", name)).build());
        } else {
            b.addAction(new Notification.Action.Builder(null, "Hang up", press(c, "append", name)).build());
        }
        nm.notify(APP_CHANNEL, 1, b.build());
    }

    private static PendingIntent press(Context c, String op, String name) {
        return PendingIntent.getBroadcast(c, op.hashCode(), new Intent(c, TestReceiver.class).putExtra("op", op).putExtra("name", name),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static PhoneAccountHandle handle(Context c) {
        return new PhoneAccountHandle(new ComponentName(c, TestCalls.class), "loopback");
    }

    static void register(Context c, boolean on) {
        TelecomManager tm = c.getSystemService(TelecomManager.class);
        if (on) {
            tm.registerPhoneAccount(PhoneAccount.builder(handle(c), "Loopback test")
                    .setCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER).addSupportedUriScheme(PhoneAccount.SCHEME_TEL).build());
        } else {
            tm.unregisterPhoneAccount(handle(c));
        }
    }

    static void incoming(Context c, String number) {
        Bundle x = new Bundle();
        x.putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, Uri.fromParts("tel", number, null));
        c.getSystemService(TelecomManager.class).addNewIncomingCall(handle(c), x);
    }

    private static final class Line extends Connection {
        Line(Uri address) {
            setAddress(address, TelecomManager.PRESENTATION_ALLOWED);
            setConnectionCapabilities(CAPABILITY_HOLD | CAPABILITY_SUPPORT_HOLD | CAPABILITY_MUTE);
            setAudioModeIsVoip(true);
        }

        private void over(int cause) {
            setDisconnected(new DisconnectCause(cause));
            destroy();
        }

        @Override
        public void onAnswer() {
            setActive();
        }

        @Override
        public void onReject() {
            over(DisconnectCause.REJECTED);
        }

        @Override
        public void onDisconnect() {
            over(DisconnectCause.LOCAL);
        }

        @Override
        public void onAbort() {
            over(DisconnectCause.CANCELED);
        }

        @Override
        public void onHold() {
            setOnHold();
        }

        @Override
        public void onUnhold() {
            setActive();
        }
    }

    @Override
    public Connection onCreateIncomingConnection(PhoneAccountHandle account, ConnectionRequest request) {
        Uri from = request.getExtras() == null ? null : request.getExtras().getParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS);
        Line l = new Line(from != null ? from : request.getAddress());
        l.setRinging();
        return l;
    }

    @Override
    public Connection onCreateOutgoingConnection(PhoneAccountHandle account, ConnectionRequest request) {
        final Line l = new Line(request.getAddress());
        l.setDialing();
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (l.getState() == Connection.STATE_DIALING) l.setActive();
        }, 2500);
        return l;
    }
}
