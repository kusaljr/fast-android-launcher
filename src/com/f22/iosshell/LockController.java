package com.f22.iosshell;

import android.app.Application;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.provider.Settings;
import android.util.Log;

/**
 * Puts the iOS Lock Screen in front of the stock keyguard, and tells the rest of the shell when
 * the phone is locked. Everything runs on the main thread of the one shell process.
 *
 * No foreground service and no status notification are needed to stay alive: the process hosts
 * the Home app and two services the system itself keeps bound (accessibility, notifications).
 * Launching an activity from the background is allowed for the same reason, with the
 * "display over other apps" grant as a second key.
 */
public final class LockController extends Application {
    private static final String TAG = "IosShell";

    /** From SCREEN_OFF until the user gets past the Lock Screen. */
    private static boolean sArmed;
    /** Whether the launch made at SCREEN_OFF actually reached LockActivity. */
    private static boolean sDelivered;
    /** True while the user jumped from an armed Lock Screen into the Camera and has not returned. */
    private static boolean sCamera;
    private static Context sApp;

    @Override
    public void onCreate() {
        super.onCreate();
        sApp = this;
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_USER_PRESENT);
        f.setPriority(IntentFilter.SYSTEM_HIGH_PRIORITY);
        registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                screen(c, i.getAction());
            }
        }, f);

        // Updated or restarted while locked: the SCREEN_OFF that should have launched us is long gone.
        KeyguardManager km = getSystemService(KeyguardManager.class);
        if (isEnabled(this) && km != null && km.isKeyguardLocked()) arm(this);
    }

    /** The one place screen and unlock broadcasts arrive, so the order of the reactions is fixed. */
    private static void screen(Context c, String action) {
        if (Intent.ACTION_SCREEN_OFF.equals(action)) {
            // The edge strips and an open shade go first, then the Lock Screen is launched while
            // the panel is dark so it already occludes the keyguard on wake. Always launched, even
            // if an instance exists: it may be buried under another app.
            ShellService.lockChanged();
            if (isEnabled(c)) arm(c);
        } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
            // Only a retry. If the first launch landed, whatever is above us now (alarm, incoming
            // call) belongs there; if we were unlocked by fingerprint, sArmed is off.
            if (sArmed && !sDelivered && isEnabled(c)) launch(c);
            ShellService.lockChanged();
        } else if (Intent.ACTION_USER_PRESENT.equals(action)) {
            // Our PIN prompt closes the Lock Screen itself, before this: whatever still finds it up
            // is a finger on the sensor. The glow comes last, so it cannot hold up the unlock.
            boolean finger = covering() && !LockActivity.asking();
            disarm();
            LockActivity.dismissIfShowing();
            ShellService.lockChanged();
            if (finger) EdgeGlow.recognised();
        }
    }

    private static void arm(Context c) {
        sArmed = true;
        sDelivered = false;
        sCamera = false;
        launch(c);
    }

    private static void launch(Context c) {
        AudioManager am = c.getSystemService(AudioManager.class);
        if (am != null && am.getMode() != AudioManager.MODE_NORMAL) return; // never cover the call screen
        start(c);
    }

    private static void start(Context c) {
        try {
            c.startActivity(new Intent(c, LockActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NO_ANIMATION));
        } catch (Throwable t) {
            Log.e(TAG, "LockActivity launch failed (overlay grant: " + Settings.canDrawOverlays(c) + ")", t);
        }
    }

    static boolean isEnabled(Context c) {
        return c.getSharedPreferences(ShellService.PREFS, MODE_PRIVATE).getBoolean("lock", true);
    }

    static void setEnabled(Context c, boolean on) {
        c.getSharedPreferences(ShellService.PREFS, MODE_PRIVATE).edit().putBoolean("lock", on).apply();
        if (!on) {
            disarm();
            LockActivity.dismissIfShowing();
            ShellService.lockChanged();
        }
    }

    static void onLockDelivered() {
        sDelivered = true;
        if (sArmed) HomeActivity.veil();
    }

    static void onUnlocked() {
        disarm();
        ShellService.lockChanged();
    }

    static void onCameraLaunched() {
        if (sArmed) sCamera = true;
    }

    /** The Lock Screen is in front again. */
    static void onCameraReturned() {
        sCamera = false;
    }

    /** Nothing leads back to the Lock Screen any more. */
    private static void disarm() {
        sArmed = false;
        sCamera = false;
        HomeActivity.unveil();
    }

    /**
     * A swipe up from the bottom edge, or out of the Camera, makes the system open Home whatever we do.
     * Were Home an ordinary activity, the stock keyguard would show in front of it until the Lock Screen
     * is back; so while the Lock Screen is up Home is a bare pane of wallpaper that may show over the keyguard.
     */
    static boolean homeVeiled() {
        return sArmed && sDelivered && (sCamera || sApp.getSystemService(KeyguardManager.class).isKeyguardLocked());
    }

    static boolean isCameraFromLock() {
        return sArmed && sCamera;
    }

    /** Home is in front of a locked phone: put the Lock Screen back. False if there is none to go back to. */
    static boolean reclaimToLock(Context c) {
        if (!homeVeiled() || !isEnabled(c)) return false;
        LockActivity.retire();
        start(c); // even during a call: it is Home we cover here, and that has nothing to show
        return true;
    }

    /**
     * True while the Lock Screen is, or is about to be, what the user sees: on screen now, or
     * armed at screen-off and waiting behind the dark panel. Samsung's keyguard only reports
     * locked 5 s after a screen timeout, so the keyguard state alone is not enough.
     */
    static boolean covering() {
        return LockActivity.showing || (sArmed && (sCamera || LockActivity.exists()));
    }
}
