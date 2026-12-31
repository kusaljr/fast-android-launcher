package com.f22.iosshell;

import android.accessibilityservice.AccessibilityService;
import android.app.Activity;
import android.app.KeyguardManager;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.Settings;
import android.telephony.SignalStrength;
import android.telephony.TelephonyManager;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.WindowMetrics;

import java.lang.ref.WeakReference;
import java.util.List;

public final class LockActivity extends Activity
        implements LockScreenView.Host, ShellNotifications.Callback {

    static final String EXTRA_PREVIEW = "preview";
    /** Set when we put ourselves back after a Home gesture: go straight to the system PIN prompt. */
    private static final String EXTRA_UNLOCK = "unlock";
    /** Lock Screen auto-sleep timeout when untouched (matches stock iOS / Samsung keyguard). */
    private static final long LOCK_SLEEP_MS = 10_000L;

    private static volatile WeakReference<LockActivity> sCurrent = new WeakReference<>(null);
    /** Between onStart and onStop: the shell's overlays and GPU trim keep clear of it. */
    static volatile boolean showing;

    static boolean exists() {
        LockActivity a = sCurrent.get();
        return a != null && !a.isFinishing() && !a.isDestroyed();
    }

    private LockScreenView mView;
    private CameraManager mCameraManager;
    private String mTorchCameraId;
    private boolean mTorchOn;
    private boolean mPreviewMode;
    private boolean mReceiversRegistered;
    private boolean mResumed;
    private boolean mUnlockOnResume;
    private long mHomeAt;

    static void reject() {
        LockActivity a = sCurrent.get();
        if (a != null && showing && a.mView != null) a.mView.reject();
    }

    /**
     * Closes an instance that lies stopped below something, to be started anew: a task brought back is
     * preceded by the system's old picture of it, a new one (thanks to our theme) by nothing.
     */
    static void retire() {
        LockActivity a = sCurrent.get();
        if (a == null || a.isFinishing() || a.isDestroyed()) return;
        a.finishAndRemoveTask();
        a.overridePendingTransition(0, 0);
    }

    static void dismissIfShowing() {
        LockActivity a = sCurrent.get();
        if (a != null && !a.isFinishing() && !a.isDestroyed()) {
            a.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    a.finishCleanly();
                }
            });
        }
    }

    private final CameraManager.TorchCallback mTorchCallback = new CameraManager.TorchCallback() {
        @Override
        public void onTorchModeChanged(String cameraId, boolean enabled) {
            if (mTorchCameraId != null && mTorchCameraId.equals(cameraId)) {
                mTorchOn = enabled;
                if (mView != null) {
                    mView.setTorchOn(enabled);
                }
            }
        }
    };

    private final BroadcastReceiver mTickReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || mView == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_TIME_TICK.equals(action)
                    || Intent.ACTION_TIME_CHANGED.equals(action)
                    || Intent.ACTION_DATE_CHANGED.equals(action)) {
                mView.updateTimeAndDate();
                refreshCellular();
            } else if (Intent.ACTION_BATTERY_CHANGED.equals(action)) {
                applyBatteryIntent(intent);
            }
        }
    };

    /**
     * Home on a locked phone puts the launcher above us, and since that may not show over the keyguard,
     * the stock lockscreen appears. This broadcast precedes the launch; alarms and calls do not send it.
     */
    private final BroadcastReceiver mHomeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            mHomeAt = SystemClock.uptimeMillis();
            if (!mResumed) reclaimFromHome();
        }
    };

    private final BroadcastReceiver mWallpaperReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (mView != null) mView.refreshLook();
        }
    };

    private void reclaimFromHome() {
        if (SystemClock.uptimeMillis() - mHomeAt > 1000L || isFinishing()) return;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm == null || !pm.isInteractive()) return;
        if (LockController.isCameraFromLock()) {
            // This precedes the launch of Home, which hands over to us once the Camera is off the
            // screen (HomeActivity.toLock). Here only in case another launcher is the Home app.
            mHomeAt = 0L;
            if (mView != null) {
                mView.postDelayed(() -> {
                    if (!mResumed && !isFinishing()) LockController.reclaimToLock(this);
                }, 900L);
            }
            return;
        }
        if (!isKeyguardLocked()) return;
        mHomeAt = 0L;
        startActivity(new Intent(this, LockActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION)
                .putExtra(EXTRA_UNLOCK, true));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        sCurrent = new WeakReference<>(this);
        LockController.onLockDelivered();
        mPreviewMode = getIntent() != null && getIntent().getBooleanExtra(EXTRA_PREVIEW, false);

        mUnlockOnResume = getIntent() != null && getIntent().getBooleanExtra(EXTRA_UNLOCK, false);
        registerReceiver(mHomeReceiver, new IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS));
        registerReceiver(mWallpaperReceiver, new IntentFilter(Intent.ACTION_WALLPAPER_CHANGED));

        configureWindow();
        resolveTorchCamera();

        mView = new LockScreenView(this, this);
        mView.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout()).top;
            int bottom = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom;
            mView.setInsets(top, bottom);
            return insets;
        });
        setContentView(mView);
        configureInsetsController();

        refreshBattery();
        ShellNotifications.setCallback(this);
        mView.setNotifications(ShellNotifications.getSnapshot());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        LockController.onLockDelivered();
        mPreviewMode = intent.getBooleanExtra(EXTRA_PREVIEW, false);
        mUnlockOnResume = intent.getBooleanExtra(EXTRA_UNLOCK, false);
        dropSheet(); // the screen went off: no frame may come to run a closing animation
        if (mView != null) {
            mView.snapToRest();
            if (LockController.isCameraFromLock()) mView.prepareEntrance();
        }
    }

    private void configureInsetsController() {
        WindowInsetsController ic = getWindow().getInsetsController();
        if (ic != null) {
            ic.setSystemBarsAppearance(0,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
            ic.hide(WindowInsets.Type.systemBars()); // we draw our own home indicator
            // Must be the transient kind: with any other, Android reroutes a swipe from the top edge to
            // the stock status bar and our own pull-down never sees it.
            ic.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    /**
     * Edge swipes make the stock bars peek in for seconds as dark bands over our own. Asking for the bars
     * outright ends a peek (they are transparent then), after which they can be hidden normally.
     */
    @Override
    public void onEdgeSwipeEnded() {
        WindowInsetsController ic = getWindow().getInsetsController();
        if (ic == null || mView == null) return;
        ic.show(WindowInsets.Type.systemBars());
        mView.postDelayed(() -> ic.hide(WindowInsets.Type.systemBars()), 120);
    }

    private void configureWindow() {
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(false);
        }
        Window win = getWindow();
        win.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
        win.setStatusBarColor(Color.TRANSPARENT);
        win.setNavigationBarColor(Color.TRANSPARENT);
        win.setDecorFitsSystemWindows(false);

        WindowManager.LayoutParams lp = win.getAttributes();
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        // Request the panel's peak refresh rate (90 Hz on Galaxy F22)
        try {
            Display disp = getDisplay();
            if (disp != null) {
                float bestHz = 0f;
                int bestModeId = 0;
                for (Display.Mode m : disp.getSupportedModes()) {
                    if (m.getRefreshRate() > bestHz) {
                        bestHz = m.getRefreshRate();
                        bestModeId = m.getModeId();
                    }
                }
                if (bestHz > 0f) {
                    lp.preferredRefreshRate = bestHz;
                    lp.preferredDisplayModeId = bestModeId;
                }
            }
        } catch (Throwable ignored) {}
        win.setAttributes(lp);
    }

    private void resolveTorchCamera() {
        mCameraManager = U.cameraManager(this);
        mTorchCameraId = U.torchId();
        if (mTorchCameraId == null) {
            U.torchIdAsync(this, () -> {
                if (isFinishing() || isDestroyed()) return;
                mTorchCameraId = U.torchId();
                registerTorch();
            });
        }
    }

    private void registerTorch() {
        if (mCameraManager == null || mTorchCameraId == null || !showing) return;
        try {
            mCameraManager.registerTorchCallback(mTorchCallback, null);
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onStart() {
        super.onStart();
        showing = true;
        ShellService.lockChanged();
        // Covers a bouncer abandoned by switching the screen off, where no cancel callback arrives.
        if (mView != null) {
            mView.snapToRest();
            if (LockController.isCameraFromLock()) mView.prepareEntrance();
            mView.refreshLook(); // a wallpaper set while no broadcast could reach us
        }
        registerTorch();
    }

    @Override
    protected void onResume() {
        super.onResume();
        mResumed = true;
        LockController.onCameraReturned();
        mView.postDelayed(mEnter, 450); // if nothing below reports the window
        if (mUnlockOnResume) {
            mUnlockOnResume = false;
            // The keyguard is still animating back to occluded and drops requests made meanwhile.
            mView.postDelayed(() -> {
                if (mResumed && isKeyguardLocked()) onUnlockRequested(null);
            }, 450);
        }
        if (!mReceiversRegistered) {
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_TIME_TICK);
            f.addAction(Intent.ACTION_TIME_CHANGED);
            f.addAction(Intent.ACTION_DATE_CHANGED);
            f.addAction(Intent.ACTION_BATTERY_CHANGED);
            registerReceiver(mTickReceiver, f);
            mReceiversRegistered = true;
            watchNetwork(true);
        }
        if (mView != null) {
            mView.updateTimeAndDate();
            refreshBattery();
            refreshCellular();
            mView.setNotifications(ShellNotifications.getSnapshot());
        }
        resetSleepTimer();
    }

    private final Runnable mEnter = () -> {
        if (mView != null) mView.enter();
    };

    private final Runnable mAutoSleep = this::autoSleep;

    private void autoSleep() {
        if (!mResumed || mPreviewMode || mSheetOn || isFinishing() || isDestroyed()) return;
        if (!isKeyguardLocked()) return;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null && pm.isInteractive()) {
            ShellService.lockScreen();
        }
    }

    private void resetSleepTimer() {
        if (mView == null) return;
        mView.removeCallbacks(mAutoSleep);
        if (mResumed && !mPreviewMode && !mSheetOn) {
            mView.postDelayed(mAutoSleep, LOCK_SLEEP_MS);
        }
    }

    private void cancelSleepTimer() {
        if (mView != null) mView.removeCallbacks(mAutoSleep);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        resetSleepTimer();
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public void onEnterAnimationComplete() {
        super.onEnterAnimationComplete();
        if (mResumed) mEnter.run();
    }

    @Override
    protected void onPause() {
        cancelSleepTimer();
        mView.removeCallbacks(mEnter);
        mResumed = false;
        reclaimFromHome();
        if (mReceiversRegistered) {
            try {
                unregisterReceiver(mTickReceiver);
            } catch (Throwable ignored) {}
            mReceiversRegistered = false;
            watchNetwork(false);
        }
        super.onPause();
    }

    @Override
    protected void onStop() {
        dropSheet();
        if (mCameraManager != null) {
            try {
                mCameraManager.unregisterTorchCallback(mTorchCallback);
            } catch (Throwable ignored) {}
        }
        super.onStop();
        showing = false;
        ShellService.lockChanged();
        ShellService.gpuIdle();
        // Left behind on an unlocked phone (Home within the lock grace period, or a preview): nothing
        // will broadcast USER_PRESENT, so free everything now. Screen-off also stops us; keep that one,
        // and keep alive while Camera was launched from this Lock Screen so closing it returns here.
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null && pm.isInteractive() && !isKeyguardLocked()
                && !LockController.isCameraFromLock() && !isChangingConfigurations()) {
            finishCleanly();
        }
    }

    private boolean isKeyguardLocked() {
        KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        return km != null && km.isKeyguardLocked();
    }

    @Override
    protected void onDestroy() {
        dropSheet();
        unregisterReceiver(mHomeReceiver);
        unregisterReceiver(mWallpaperReceiver);
        if (sCurrent.get() == this) {
            sCurrent = new WeakReference<>(null);
            showing = false;
            ShellNotifications.setCallback(null);
        }
        ShellService.lockChanged();
        if (mView != null) {
            mView.releaseResources();
            mView = null;
        }
        mCameraManager = null;
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (mSheetOn) { // normally the sheet has the focus and handles Back itself
            Core.nativeClose(0);
            mSheet.kick();
            return;
        }
        if (mView != null && mView.closeNotificationCenter()) return;
        if (mPreviewMode) {
            finishCleanly();
        }
        // When genuinely locked, ignore back press so lockscreen stays secure and crisp.
    }

    @Override
    public void onNotificationsUpdated(final List<ShellNotifications.NotifItem> items) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (mView != null) {
                    mView.setNotifications(items);
                }
            }
        });
    }

    @Override
    public void onUnlockRequested(final ShellNotifications.NotifItem notifToOpen) {
        unlockThen(() -> openNotification(notifToOpen));
    }

    @Override
    public void onOpenPlayer(android.media.session.MediaController player) {
        if (player == null) return;
        final PendingIntent pi = player.getSessionActivity();
        final String pkg = player.getPackageName();
        unlockThen(() -> {
            try {
                if (pi != null) {
                    pi.send();
                    return;
                }
            } catch (PendingIntent.CanceledException ignored) {
            }
            Media.open(this, pkg);
        });
    }

    private void unlockThen(final Runnable then) {
        KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        if (km != null && km.isKeyguardLocked()) {
            cancelSleepTimer();
            km.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
                @Override
                public void onDismissSucceeded() {
                    then.run();
                    finishCleanly();
                }

                @Override
                public void onDismissCancelled() {
                    if (mView != null) {
                        mView.resetUnlockState();
                    }
                    resetSleepTimer();
                }

                @Override
                public void onDismissError() {
                    // Finishing while still locked would uncover the stock lockscreen.
                    if (isKeyguardLocked()) {
                        if (mView != null) mView.resetUnlockState();
                        resetSleepTimer();
                    } else {
                        finishCleanly();
                    }
                }
            });
        } else {
            then.run();
            finishCleanly();
        }
    }

    @Override
    public void onToggleTorch() {
        if (mCameraManager == null || mTorchCameraId == null) {
            resolveTorchCamera();
        }
        if (mCameraManager == null || mTorchCameraId == null) return;
        try {
            boolean next = !mTorchOn;
            mCameraManager.setTorchMode(mTorchCameraId, next);
            mTorchOn = next;
            if (mView != null) {
                mView.setTorchOn(next);
            }
        } catch (Throwable ignored) {}
    }

    @Override
    public void onLaunchCamera() {
        // Locked: the secure camera runs over the keyguard without a PIN and cannot see old photos.
        // We stay underneath (even during the lock grace period or without a PIN) so closing the
        // camera — via Back or swiping Home — returns to the Lock Screen rather than Home.
        boolean locked = isKeyguardLocked();
        if (!mPreviewMode) LockController.onCameraLaunched();
        Intent cam = new Intent(locked
                ? MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE
                : MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA);
        // The phone's own Camera, by name: with a second one installed the action alone would put a
        // chooser on the Lock Screen.
        for (ResolveInfo r : getPackageManager().queryIntentActivities(cam, PackageManager.MATCH_DEFAULT_ONLY)) {
            if ((r.activityInfo.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) == 0) continue;
            cam.setClassName(r.activityInfo.packageName, r.activityInfo.name);
            break;
        }
        cam.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startCameraSafe(cam);
        if (mPreviewMode) finishCleanly();
    }

    private void startCameraSafe(Intent cam) {
        try {
            startActivity(cam);
        } catch (Throwable t) {
            LockController.onCameraReturned();
            Log.e("IosLock", "No camera for " + cam.getAction(), t);
        }
    }

    private void openNotification(ShellNotifications.NotifItem item) {
        if (item == null || item.contentIntent == null) return;
        try {
            item.contentIntent.send();
            if (item.autoCancel) ShellNotifications.dismiss(item.key);
        } catch (PendingIntent.CanceledException e) {
            Log.w("IosLock", "Notification intent already cancelled: " + item.pkg);
        }
    }

    // ───────────────────────── Control Center ─────────────────────────
    //
    // The shell's own overlays stay detached while we are up (ShellService.syncLock), so the real
    // sheet is hosted here, in a window of this activity: it shows over the keyguard because we do,
    // stays below the PIN prompt and calls, and cannot outlive us. The window exists only from
    // touch-down until Rust reports the glass closed. It has to be a window rather than a child of
    // our layout because the liquid edge is cut out of whatever surface the sheet draws on.

    private SheetView mSheet;
    private boolean mSheetOn;
    /** Rust has recognised the pull, rather than just a finger resting in the corner. */
    private boolean mPulling;

    private final SheetView.Host mSheetHost = new SheetView.Host() {
        @Override
        boolean sheetOn() {
            return mSheetOn;
        }

        @Override
        void detachSheet() {
            LockActivity.this.detachSheet();
        }

        @Override
        void open(PendingIntent pi) {
            unlockThen(() -> {
                try {
                    pi.send();
                } catch (PendingIntent.CanceledException e) {
                    Log.w("IosLock", "Media session intent already cancelled");
                }
            });
        }
    };

    /** Whatever Control Center opens may not show over the keyguard: ask for the PIN first. */
    private final class SheetContext extends ContextWrapper {
        SheetContext() {
            super(LockActivity.this);
        }

        @Override
        public void startActivity(Intent i) {
            if (MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA.equals(i.getAction())) {
                onLaunchCamera();
                return;
            }
            // The sheet falls back to another intent when this one has no taker, so tell it now.
            if (i.resolveActivity(getPackageManager()) == null) throw new ActivityNotFoundException(i.toString());
            unlockThen(() -> {
                try {
                    LockActivity.this.startActivity(i);
                } catch (RuntimeException e) {
                    Log.w("IosLock", "Cannot open " + i, e);
                }
            });
        }
    }

    @Override
    public boolean onControlCenterTouch(MotionEvent e) {
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) {
            mPulling = false;
            // On touch-down, not on drag, as in ShellService.edgeTouch: the frost is ready in time.
            if (!attachSheet()) return false;
        } else if (!mSheetOn || a > MotionEvent.ACTION_CANCEL) {
            return true;
        }
        // Rust completes a cancelled edge gesture as an opening one; without a pull, just let go.
        if (a == MotionEvent.ACTION_CANCEL && !mPulling) a = MotionEvent.ACTION_UP;
        int ev = Core.nativeTouch(Core.SIDE_CC, a, e.getRawX(), e.getRawY(), e.getEventTime());
        if (ev >>> 24 == Core.EV_OPEN) mPulling = true;
        mSheet.kick();
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) mSheet.postDelayed(mHideBars, 120);
        return true;
    }

    /**
     * The sheet starts out asking for the stock bars, which are transparent then. Were they hidden,
     * the pull itself would make them peek in as dark bands (see onEdgeSwipeEnded).
     */
    private final Runnable mHideBars = () -> {
        WindowInsetsController ic = mSheetOn ? mSheet.getWindowInsetsController() : null;
        if (ic != null) ic.hide(WindowInsets.Type.systemBars());
    };

    private boolean attachSheet() {
        if (mSheetOn) return true;
        if (isFinishing() || !getSharedPreferences(ShellService.PREFS, MODE_PRIVATE).getBoolean("shade", true)) return false;
        if (mSheet == null) mSheet = createSheet();
        WindowManager.LayoutParams own = getWindow().getAttributes();
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION,
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.setFitInsetsTypes(0);
        lp.windowAnimations = 0;
        lp.preferredRefreshRate = own.preferredRefreshRate;
        lp.preferredDisplayModeId = own.preferredDisplayModeId;
        lp.setTitle("LiquidSheetLock");
        mSheet.frostBegin();
        requestFrost(mSheet);
        try {
            getWindowManager().addView(mSheet, lp);
            mSheetOn = true;
            cancelSleepTimer();
        } catch (RuntimeException e) {
            Log.w("IosLock", "Control Center window refused", e);
        }
        return mSheetOn;
    }

    /**
     * Lays the shade out exactly as ShellService.measure() does, from the same context when it is
     * there: the Rust layout is shared, and the service does not redo it after we are gone.
     */
    private SheetView createSheet() {
        Context c = ShellService.inst != null ? ShellService.inst : this;
        WindowMetrics m = ((WindowManager) c.getSystemService(WINDOW_SERVICE)).getCurrentWindowMetrics();
        Rect b = m.getBounds();
        float d = c.getResources().getDisplayMetrics().density;
        int top = m.getWindowInsets().getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top;
        int id = c.getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (top <= 0 && id != 0) top = c.getResources().getDimensionPixelSize(id);
        if (top <= 0) top = Math.round(24 * d);
        float[] info = new float[16];
        Core.nativeInit(b.width(), b.height(), d, top, info);
        SheetView s = new SheetView(new SheetContext(), mSheetHost, true);
        s.configure(b.width(), b.height(), info);
        return s;
    }

    /** One small blurred screenshot per open, as for the shell's own sheet; a plain scrim without it. */
    private void requestFrost(final SheetView sheet) {
        ShellService s = ShellService.inst;
        if (s == null) {
            sheet.setFrost(null);
            return;
        }
        final View root = getWindow().getDecorView();
        final int w = root.getWidth(), h = root.getHeight();
        try {
            s.takeScreenshot(Display.DEFAULT_DISPLAY, Runnable::run, new AccessibilityService.TakeScreenshotCallback() {
                @Override
                public void onSuccess(AccessibilityService.ScreenshotResult r) {
                    Bitmap out = null;
                    try (HardwareBuffer hb = r.getHardwareBuffer()) {
                        int fw = 68, fh = Math.max(1, Math.min(240, Math.round(68f * h / Math.max(1, w))));
                        int[] px = new int[fw * fh];
                        if (Core.nativeFrostBuffer(hb, px, fw, fh, 5) != 0) {
                            out = Bitmap.createBitmap(px, fw, fh, Bitmap.Config.ARGB_8888);
                        }
                    } catch (Throwable ignored) {
                    }
                    final Bitmap frost = out;
                    runOnUiThread(() -> sheet.setFrost(frost));
                }

                @Override
                public void onFailure(int code) {
                    runOnUiThread(() -> sheet.setFrost(null));
                }
            });
        } catch (Throwable t) {
            sheet.setFrost(null);
        }
    }

    /** The glass has closed, or must be gone at once. Immediate, so nothing of it outlives the activity. */
    private void detachSheet() {
        if (!mSheetOn) return;
        mSheetOn = false;
        mSheet.removeCallbacks(mHideBars);
        try {
            getWindowManager().removeViewImmediate(mSheet);
        } catch (RuntimeException e) {
            Log.w("IosLock", "Control Center window already gone", e);
        }
        resetSleepTimer();
    }

    /** Closes without animation and frees the sheet. */
    private void dropSheet() {
        if (mSheetOn) {
            Core.nativeClose(1);
            detachSheet();
        }
        mSheet = null;
    }

    private final ConnectivityManager.NetworkCallback mNetwork = new ConnectivityManager.NetworkCallback() {
        @Override
        public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
            int bars = 0;
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                int dbm = c.getSignalStrength(); // SIGNAL_STRENGTH_UNSPECIFIED is hugely negative
                bars = dbm > -62 || dbm < -200 ? 3 : dbm > -74 ? 2 : 1;
            }
            if (mView != null) mView.setWifi(bars);
        }

        @Override
        public void onLost(Network n) {
            if (mView != null) mView.setWifi(0);
        }
    };

    private void watchNetwork(boolean on) {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        try {
            if (on) cm.registerDefaultNetworkCallback(mNetwork, new Handler(Looper.getMainLooper()));
            else cm.unregisterNetworkCallback(mNetwork);
        } catch (RuntimeException e) {
            Log.w("IosLock", "Network status unavailable", e);
        }
    }

    private void refreshCellular() {
        if (mView == null) return;
        TelephonyManager tm = (TelephonyManager) getSystemService(TELEPHONY_SERVICE);
        if (Settings.Global.getInt(getContentResolver(), Settings.Global.AIRPLANE_MODE_ON, 0) != 0) {
            mView.setCellular("Airplane Mode", -1);
        } else if (tm == null || tm.getSimState() == TelephonyManager.SIM_STATE_ABSENT) {
            mView.setCellular("No SIM", -1);
        } else {
            SignalStrength s = tm.getSignalStrength();
            String name = tm.getNetworkOperatorName();
            mView.setCellular(name == null || name.isEmpty() ? "No Service" : name, s == null ? 0 : s.getLevel());
        }
    }

    private void refreshBattery() {
        try {
            Intent bat = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (bat != null) {
                applyBatteryIntent(bat);
            }
        } catch (Throwable ignored) {}
    }

    private void applyBatteryIntent(Intent bat) {
        int level = bat.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        int status = bat.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        int pct = (level >= 0 && scale > 0) ? Math.round((level * 100f) / scale) : 100;
        boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL;
        if (mView != null) {
            mView.updateBattery(pct, charging);
        }
    }

    private void finishCleanly() {
        if (isFinishing() || isDestroyed()) return;
        dropSheet(); // before the shell's own overlay may come back: both drive the one Rust shade
        LockController.onUnlocked();
        finishAndRemoveTask();
        overridePendingTransition(0, 0);
    }
}
