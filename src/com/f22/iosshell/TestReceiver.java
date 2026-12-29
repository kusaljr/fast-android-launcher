package com.f22.iosshell;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Drives {@link TestCalls} from ADB (the manifest restricts senders to holders of DUMP):
 *   am broadcast -n com.f22.iosshell/.TestReceiver --es op register|unregister
 *   am broadcast -n com.f22.iosshell/.TestReceiver --es op incoming --es number 5550100
 *   am broadcast -n com.f22.iosshell/.TestReceiver --es op appcall|applive|append --es name Asha
 *   am broadcast -n com.f22.iosshell/.TestReceiver --es op glow [--ez rejected true] [--ei at ms]
 * The last one plays the fingerprint glow, or with "at" holds that moment of it for a screenshot.
 */
public final class TestReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        String op = i.getStringExtra("op");
        try {
            if ("register".equals(op)) TestCalls.register(c, true);
            else if ("unregister".equals(op)) TestCalls.register(c, false);
            else if (op != null && op.startsWith("app")) TestCalls.appCall(c, op, String.valueOf(i.getStringExtra("name")));
            else if ("glow".equals(op)) {
                boolean no = i.getBooleanExtra("rejected", false);
                EdgeGlow.play(no, i.getIntExtra("at", -1));
                if (no) LockActivity.reject();
            }
            else if ("incoming".equals(op)) TestCalls.incoming(c, String.valueOf(i.getStringExtra("number")));
        } catch (RuntimeException e) {
            Log.w("IosShell", "test call: " + e);
        }
    }
}
