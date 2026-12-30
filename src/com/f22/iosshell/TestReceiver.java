package com.f22.iosshell;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Drives {@link TestCalls} from ADB (the manifest restricts senders to holders of DUMP):
 *   am broadcast -n com.f22.iosshell/.TestReceiver --es op register|unregister
 *   am broadcast -n com.f22.iosshell/.TestReceiver --es op incoming --es number 5550100
 *   am broadcast -n com.f22.iosshell/.TestReceiver --es op face --ei px 96|720|0   (a picture for 55501xx)
 *   am broadcast -n com.f22.iosshell/.TestReceiver --es op appcall|applive|append --es name Asha
 *   am broadcast -n com.f22.iosshell/.TestReceiver --es op message --es name Asha [--es text Hello [--el at ms]]
 *   am broadcast -n com.f22.iosshell/.TestReceiver --es op alert --es name Bank [--es text Hello]
 *   am broadcast -n com.f22.iosshell/.TestReceiver --es op net --es name "LTE nowifi"
 *   am broadcast -n com.f22.iosshell/.TestReceiver --es op reject|reveal
 * The last two shake the Lock Screen's padlock, as for a finger that was not recognised, and bring
 * the Home Screen in as after an unlock.
 */
public final class TestReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        String op = i.getStringExtra("op");
        try {
            if ("register".equals(op)) TestCalls.register(c, true);
            else if ("unregister".equals(op)) TestCalls.register(c, false);
            else if (op != null && op.startsWith("app")) TestCalls.appCall(c, op, String.valueOf(i.getStringExtra("name")));
            else if ("message".equals(op)) TestCalls.message(c, String.valueOf(i.getStringExtra("name")),
                    i.getStringExtra("text"), i.getLongExtra("at", System.currentTimeMillis()));
            else if ("alert".equals(op)) TestCalls.alert(c, String.valueOf(i.getStringExtra("name")), i.getStringExtra("text"));
            else if ("net".equals(op)) ShellService.testNet(String.valueOf(i.getStringExtra("name")));
            else if ("face".equals(op)) TestCalls.face(c, i.getIntExtra("px", 0));
            else if ("reject".equals(op)) LockActivity.reject();
            else if ("reveal".equals(op)) HomeActivity.revealNow();
            else if ("incoming".equals(op)) TestCalls.incoming(c, String.valueOf(i.getStringExtra("number")));
        } catch (RuntimeException e) {
            Log.w("IosShell", "test call: " + e);
        }
    }
}
