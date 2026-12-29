package com.f22.iosshell;

import android.content.ComponentName;
import android.content.Context;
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
