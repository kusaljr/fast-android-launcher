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

    private static final String FACE = "face.png";

    /** Gives test calls a picture, that many pixels wide: small ones and large ones are shown differently. 0: none. */
    static void face(Context c, int px) {
        java.io.File f = new java.io.File(c.getCacheDir(), FACE);
        f.delete();
        if (px < 1) return;
        Bitmap b = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
        android.graphics.Canvas k = new android.graphics.Canvas(b);
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        k.scale(px / 100f, px / 100f);
        p.setShader(new android.graphics.LinearGradient(0, 0, 60, 100, 0xFFFFB56B, 0xFF3E7CB1, android.graphics.Shader.TileMode.CLAMP));
        k.drawRect(0, 0, 100, 100, p);
        p.setShader(null);
        p.setColor(0xFF2B1B17);
        k.drawOval(27, 16, 73, 72, p);
        p.setColor(0xFFC23B53);
        k.drawOval(12, 74, 88, 140, p);
        p.setColor(0xFFC98F6B);
        k.drawRoundRect(42, 56, 58, 82, 8, 8, p);
        p.setColor(0xFFE0A884);
        k.drawOval(33, 26, 67, 70, p);
        p.setColor(0xFF2B1B17);
        k.drawArc(30, 18, 70, 54, 180, 180, true, p);
        k.drawCircle(43, 47, 2, p);
        k.drawCircle(57, 47, 2, p);
        try (java.io.OutputStream o = new java.io.FileOutputStream(f)) {
            b.compress(Bitmap.CompressFormat.PNG, 100, o);
        } catch (java.io.IOException ignored) {
        }
    }

    /** Who calls, if it is a test call with a picture. */
    static com.f22.iosshell.Person who(Context c, String number) {
        java.io.File f = new java.io.File(c.getCacheDir(), FACE);
        if (!number.startsWith("55501") || !f.exists()) return null;
        com.f22.iosshell.Person p = new com.f22.iosshell.Person();
        p.name = "Asha Rai";
        p.lookup = "test" + f.lastModified();
        p.photo = Uri.fromFile(f) + "?" + f.lastModified();
        p.numbers.add(number);
        return p;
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
            setAudioRoute(android.telecom.CallAudioState.ROUTE_SPEAKER);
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
        l.setAudioRoute(android.telecom.CallAudioState.ROUTE_SPEAKER); // or a hand near the phone turns the screen off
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
