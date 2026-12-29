package com.f22.iosshell;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.Choreographer;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class LockScreenView extends View implements Choreographer.FrameCallback {
    interface Host {
        void onUnlockRequested(ShellNotifications.NotifItem notifToOpen);
        void onToggleTorch();
        void onLaunchCamera();
        void onEdgeSwipeEnded();
        /** A gesture that began at the top right. False on ACTION_DOWN declines it. */
        boolean onControlCenterTouch(MotionEvent event);
    }

    /** App stacks shown before Notification Center is pulled down. */
    private static final int REST_STACKS = 4;
    private static final int MAX_CARDS = ShellNotifications.MAX_ITEMS;

    private final Host mHost;
    private final float mDensity;
    private final float mScaledDensity;
    private final int mTouchSlop;

    // Insets & dimensions
    private int mWidth;
    private int mHeight;
    private int mTopInset;
    private int mBottomInset;

    // State data
    private String mTimeStr = "12:00";
    private String mDateStr = "";
    private int mBatteryPct = 100;
    private int mBatteryTempC = 30;
    private boolean mCharging = false;
    private String mAlarmText = "Nepal · +05:45";
    private boolean mHasAlarm = false;
    private boolean mTorchOn = false;

    private final List<ShellNotifications.NotifItem> mNotifs = new ArrayList<>();
    private final HashMap<String, Bitmap> mIcons = new HashMap<>(); // by package
    private final float[] mCardSwipeX = new float[MAX_CARDS];
    private final float[] mCardSwipeVel = new float[MAX_CARDS];
    private final float[] mCardSwipeTarget = new float[MAX_CARDS]; // non-zero: on its way out
    // When the list changes, each card starts from where it was on screen and springs to its new slot
    private final float[] mShift = new float[MAX_CARDS];
    private final float[] mShiftVel = new float[MAX_CARDS];
    private final float[] mEnter = new float[MAX_CARDS]; // 0..1 for cards that were not visible before
    /** Cleared by the user, by post time: ignored until the system stops reporting them. */
    private final HashMap<String, Long> mCleared = new HashMap<>();
    // Text measured once per update rather than once per frame
    private final CharSequence[] mTitles = new CharSequence[MAX_CARDS];
    private final CharSequence[] mBodies = new CharSequence[MAX_CARDS];
    private final String[] mTimes = new String[MAX_CARDS];
    /** One card at the origin; every card is this, translated. */
    private final RectF mCardRect = new RectF();
    /** The card's glass (shadow, fill, sheen, rim) drawn once: a frame then costs one quad per card. */
    private Bitmap mCardGlass;
    private static final int GLASS_PAD = 2;

    /** One app's notifications: `count` cards from `start` in mNotifs. */
    private static final class Stack {
        final String pkg;
        int start, count;
        final float[] fan = {0f, 0f}; // 0 stacked .. 1 fanned out, velocity
        float target;
        final float[] shift = {0f, 0f}; // the header's own travel, as mShift is for cards
        float topBefore = Float.NaN;

        Stack(String pkg) { this.pkg = pkg; }
    }

    private List<Stack> mStacks = new ArrayList<>();
    private final float[] mLayoutIn = new float[MAX_CARDS * 2];
    private final float[] mLayout = new float[MAX_CARDS * 4];
    private float mListEnd;

    // Notification Center: how far it is pulled down (0..1, springs past 1) and its scroll offset
    private final float[] mNc = {0f, 0f};
    private float mNcTarget = 0f;
    private final float[] mScroll = {0f, 0f};
    private float mScrollBase;
    private float mDragY0;
    private boolean mNcWasOpen;

    // Status bar
    private String mCarrier = "";
    private int mCellBars = -1;
    private int mWifiBars = 0;

    // Layout geometry (rebuilt only in onSizeChanged / layoutCards)
    private final RectF mBatteryRect = new RectF();
    private final RectF mAlarmRect = new RectF();
    private final Path mBatteryPath = new Path();
    private final Path mAlarmPath = new Path();
    private final Path mIconClipPath = new Path();
    private final RectF mTmpRect = new RectF();
    private final RectF mTorchRect = new RectF();
    private final RectF mCameraRect = new RectF();

    // Spring state (pos, vel)
    private final float[] mUnlockSpring = {0f, 0f}; // 0..mHeight (positive = dragged up)
    private float mUnlockTarget = 0f;
    private boolean mUnlockDismissing = false;

    private final float[] mTorchScaleSpring = {1f, 0f};
    private float mTorchScaleTarget = 1f;
    private final float[] mCameraScaleSpring = {1f, 0f};
    private float mCameraScaleTarget = 1f;

    private final float[] mChoreography = new float[5];
    private final float[] mSpringTmp = new float[2];

    // Gesture tracking
    private static final int MODE_NONE = 0;
    private static final int MODE_SWIPE_UNLOCK = 1;
    private static final int MODE_CARD = 2;
    private static final int MODE_TORCH = 3;
    private static final int MODE_CAMERA = 4;
    private static final int MODE_NC = 5;
    private static final int MODE_CC = 6;

    private int mGestureMode = MODE_NONE;
    private int mActiveCardIndex = -1;
    private float mDownX;
    private float mDownY;
    private float mLastX;
    private float mLastY;
    private boolean mDraggingCardHoriz = false;
    private VelocityTracker mVelocity;

    // Choreographer
    private boolean mAnimating = false;
    private long mLastFrameNs = 0L;

    // Pre-allocated Paints (zero allocation in onDraw)
    private final Paint mScrimPaint = new Paint();
    private final Paint mGlassFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGlassRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGlassSheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mCircleActivePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mHaloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGlyphPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGlyphFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mRingBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mRingFgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mHomeBarPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

    private final TextPaint mDatePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint mClockPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint mWidgetTitlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint mWidgetSubPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint mNotifTitlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint mNotifBodyPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint mNotifTimePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint mMonogramPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint mBatteryNumPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private String mBatteryStr = "100";
    private final TextPaint mHintPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);

    private Shader mWidgetFillShader;
    private Shader mWidgetRimShader;
    private Shader mCircleFillShader;
    private Shader mCircleRimShader;

    private float mClockBaselineY;
    private float mDateBaselineY;
    private float mLockCenterY;
    private float mHomeBarY;
    private float mCardGap;
    private float mCardHeight;
    private float mCardRadius;
    private float mCardPadH;
    private float mCardBottomLimit;
    private float mListTop;
    private float mCircleRadius;
    private float mIconSize;

    LockScreenView(Context context, Host host) {
        super(context);
        mHost = host;
        mDensity = context.getResources().getDisplayMetrics().density;
        mScaledDensity = context.getResources().getDisplayMetrics().scaledDensity;
        mTouchSlop = ViewConfiguration.get(context).getScaledTouchSlop();

        initPaints();
        updateTimeAndDate();
    }

    private float dp(float v) {
        return v * mDensity;
    }

    private float sp(float v) {
        return v * mScaledDensity;
    }

    private void initPaints() {
        Typeface sansMed = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        Typeface sansBold = Typeface.create("sans-serif", Typeface.BOLD);
        Typeface sansReg = Typeface.create("sans-serif", Typeface.NORMAL);

        mGlassFillPaint.setStyle(Paint.Style.FILL);
        mGlassRimPaint.setStyle(Paint.Style.STROKE);
        mGlassRimPaint.setStrokeWidth(Math.max(1f, dp(0.95f)));
        mGlassSheenPaint.setStyle(Paint.Style.STROKE);
        mGlassSheenPaint.setStrokeWidth(Math.max(1f, dp(0.8f)));
        mGlassSheenPaint.setColor(0x36FFFFFF);

        mShadowPaint.setStyle(Paint.Style.FILL);
        mShadowPaint.setColor(0x28000000);

        mCircleActivePaint.setStyle(Paint.Style.FILL);
        mCircleActivePaint.setColor(0xECFFFFFF);

        mGlyphPaint.setStyle(Paint.Style.STROKE);
        mGlyphPaint.setStrokeCap(Paint.Cap.ROUND);
        mGlyphPaint.setStrokeJoin(Paint.Join.ROUND);

        mGlyphFillPaint.setStyle(Paint.Style.FILL);

        mRingBgPaint.setStyle(Paint.Style.STROKE);
        mRingBgPaint.setStrokeWidth(dp(2.6f));
        mRingBgPaint.setColor(0x40FFFFFF);

        mRingFgPaint.setStyle(Paint.Style.STROKE);
        mRingFgPaint.setStrokeWidth(dp(2.6f));
        mRingFgPaint.setStrokeCap(Paint.Cap.ROUND);

        mHomeBarPaint.setStyle(Paint.Style.FILL);
        mHomeBarPaint.setColor(0xD2FFFFFF);

        mDatePaint.setTypeface(sansMed);
        mDatePaint.setColor(0xEBFFFFFF);
        mDatePaint.setTextSize(sp(17.5f));
        mDatePaint.setTextAlign(Paint.Align.CENTER);
        mDatePaint.setLetterSpacing(0.01f);

        mClockPaint.setTypeface(sansBold);
        mClockPaint.setColor(0xF6FFFFFF);
        mClockPaint.setTextSize(sp(88f));
        mClockPaint.setTextAlign(Paint.Align.CENTER);
        mClockPaint.setLetterSpacing(-0.03f);
        mClockPaint.setFontFeatureSettings("tnum");

        mWidgetTitlePaint.setTypeface(sansBold);
        mWidgetTitlePaint.setColor(0xF2FFFFFF);
        mWidgetTitlePaint.setTextSize(sp(13f));
        mWidgetTitlePaint.setFontFeatureSettings("tnum");

        mWidgetSubPaint.setTypeface(sansMed);
        mWidgetSubPaint.setColor(0xC2FFFFFF);
        mWidgetSubPaint.setTextSize(sp(11f));

        mNotifTitlePaint.setTypeface(sansBold);
        mNotifTitlePaint.setColor(0xF5FFFFFF);
        mNotifTitlePaint.setTextSize(sp(13.5f));

        mNotifBodyPaint.setTypeface(sansReg);
        mNotifBodyPaint.setColor(0xD0FFFFFF);
        mNotifBodyPaint.setTextSize(sp(12.2f));

        mNotifTimePaint.setTypeface(sansMed);
        mNotifTimePaint.setColor(0xA6FFFFFF);
        mNotifTimePaint.setTextSize(sp(11f));
        mNotifTimePaint.setTextAlign(Paint.Align.RIGHT);

        mMonogramPaint.setTypeface(sansBold);
        mMonogramPaint.setColor(Color.WHITE);
        mMonogramPaint.setTextSize(sp(14f));
        mMonogramPaint.setTextAlign(Paint.Align.CENTER);

        mBatteryNumPaint.setTypeface(sansBold);
        mBatteryNumPaint.setTextSize(dp(9.2f));
        mBatteryNumPaint.setTextAlign(Paint.Align.CENTER);

        mHintPaint.setTypeface(sansMed);
        mHintPaint.setColor(0xB8FFFFFF);
        mHintPaint.setTextSize(sp(11.5f));
        mHintPaint.setTextAlign(Paint.Align.CENTER);
    }

    void setInsets(int top, int bottom) {
        if (mTopInset != top || mBottomInset != bottom) {
            mTopInset = top;
            mBottomInset = bottom;
            rebuildLayout();
            invalidate();
        }
    }

    void updateTimeAndDate() {
        Calendar cal = Calendar.getInstance();
        int h = cal.get(Calendar.HOUR_OF_DAY);
        int m = cal.get(Calendar.MINUTE);
        int h12 = h % 12;
        if (h12 == 0) h12 = 12;
        // Authentic clean iOS 24h/12h style — use 12h with leading zero suppressed or 24h.
        // Android locale default: use 24h if 24-hour format enabled, else 12h.
        boolean is24 = android.text.format.DateFormat.is24HourFormat(getContext());
        int displayH = is24 ? h : h12;
        mTimeStr = (displayH < 10 && is24 ? "0" : "") + displayH + ":" + (m < 10 ? "0" : "") + m;
        mDateStr = Core.formatDateNow();
        prepareText();
        invalidate();
    }

    void updateBattery(int pct, boolean charging, int tempTenthsC) {
        mBatteryPct = Math.max(0, Math.min(100, pct));
        mBatteryStr = String.valueOf(mBatteryPct);
        mCharging = charging;
        mBatteryTempC = Math.round(tempTenthsC / 10f);
        invalidate();
    }

    void updateAlarm(String label, boolean hasAlarm) {
        mHasAlarm = hasAlarm;
        mAlarmText = label != null && !label.isEmpty() ? label : "Nepal · +05:45";
        invalidate();
    }

    void setCellular(String carrier, int bars) {
        mCarrier = carrier;
        mCellBars = bars;
        invalidate();
    }

    void setWifi(int bars) {
        mWifiBars = bars;
        invalidate();
    }

    /** True if it was open. */
    boolean closeNotificationCenter() {
        if (mNcTarget == 0f) return false;
        setNcTarget(false);
        startAnimation();
        return true;
    }

    void setTorchOn(boolean on) {
        if (mTorchOn != on) {
            mTorchOn = on;
            invalidate();
        }
    }

    void setNotifications(List<ShellNotifications.NotifItem> items) {
        HashMap<String, float[]> before = snapshotCards();
        String held = mActiveCardIndex >= 0 && mActiveCardIndex < mNotifs.size() ? mNotifs.get(mActiveCardIndex).key : null;
        mNotifs.clear();
        int iconPx = Math.max(24, Math.round(dp(34f)));
        HashSet<String> used = new HashSet<>();
        HashMap<String, Long> stillThere = new HashMap<>();
        for (int i = 0; items != null && i < items.size() && mNotifs.size() < MAX_CARDS; i++) {
            ShellNotifications.NotifItem it = items.get(i);
            Long cleared = mCleared.get(it.key);
            if (cleared != null && it.postTime <= cleared) stillThere.put(it.key, cleared);
            else mNotifs.add(it);
        }
        mCleared.keySet().retainAll(stillThere.keySet());
        regroup();
        for (ShellNotifications.NotifItem it : mNotifs) {
            used.add(it.pkg);
            if (!mIcons.containsKey(it.pkg)) {
                mIcons.put(it.pkg, ShellNotifications.loadTinyIcon(getContext(), it, iconPx));
            }
        }
        mIcons.keySet().retainAll(used);
        restoreCards(before);
        // Keep hold of the card under the finger if it is still here; it may have a new index.
        mActiveCardIndex = -1;
        for (int i = 0; held != null && i < mNotifs.size(); i++) {
            if (mNotifs.get(i).key.equals(held)) mActiveCardIndex = i;
        }
        if (mGestureMode == MODE_CARD && mActiveCardIndex < 0) mGestureMode = MODE_NONE;
        prepareText();
        invalidate();
    }

    /** Per notification: y on screen, shift velocity, visibility, swipe x, swipe velocity, swipe target. */
    private HashMap<String, float[]> snapshotCards() {
        HashMap<String, float[]> m = new HashMap<>();
        if (mHeight <= 0) return m;
        layoutCards();
        for (int g = 0; g < mStacks.size(); g++) {
            mStacks.get(g).topBefore = mLayout[MAX_CARDS * 3 + g] + mStacks.get(g).shift[0];
        }
        for (int i = 0; i < mNotifs.size(); i++) {
            m.put(mNotifs.get(i).key, new float[]{cardTop(i), mShiftVel[i], mLayout[i * 3 + 2] * mEnter[i],
                    mCardSwipeX[i], mCardSwipeVel[i], mCardSwipeTarget[i]});
        }
        return m;
    }

    private void restoreCards(HashMap<String, float[]> before) {
        if (mHeight > 0) layoutCards();
        for (int g = 0; g < mStacks.size(); g++) {
            Stack s = mStacks.get(g);
            s.shift[0] = Float.isNaN(s.topBefore) ? 0f : s.topBefore - mLayout[MAX_CARDS * 3 + g];
        }
        for (int i = 0; i < mNotifs.size(); i++) {
            float[] b = before.get(mNotifs.get(i).key);
            // A notification that just arrived rises into place; on first show everything is in place.
            mShift[i] = b != null ? b[0] - mLayout[i * 3] : before.isEmpty() ? 0f : dp(46f);
            mShiftVel[i] = b != null ? b[1] : 0f;
            mEnter[i] = b != null ? Math.max(b[2], mLayout[i * 3 + 2] < 0.5f ? 1f : 0f) : before.isEmpty() ? 1f : 0f;
            mCardSwipeX[i] = b != null ? b[3] : 0f;
            mCardSwipeVel[i] = b != null ? b[4] : 0f;
            mCardSwipeTarget[i] = b != null ? b[5] : 0f;
        }
        startAnimation();
    }

    private void clearCards(List<ShellNotifications.NotifItem> gone) {
        HashMap<String, float[]> before = snapshotCards();
        for (ShellNotifications.NotifItem it : gone) {
            mCleared.put(it.key, it.postTime);
            ShellNotifications.dismiss(it.key);
        }
        mNotifs.removeAll(gone);
        regroup();
        restoreCards(before);
        for (int i = 0; i < mNotifs.size(); i++) { // e.g. the ongoing one left of a cleared stack
            if (mCardSwipeTarget[i] == 0f) continue;
            boolean front = stackOf(i).start == i;
            if (front && dismissable(i).isEmpty()) mCardSwipeTarget[i] = 0f;
        }
        prepareText();
    }

    private float cardTop(int i) {
        return mLayout[i * 3] + mShift[i];
    }

    private void prepareText() {
        if (mWidth <= 0) return;
        long now = System.currentTimeMillis();
        float textW = mCardRect.width() - dp(13f) - mIconSize - dp(11f) - dp(14f);
        for (int i = 0; i < mNotifs.size(); i++) {
            ShellNotifications.NotifItem it = mNotifs.get(i);
            mTimes[i] = formatRelativeTime(now - it.postTime);
            mTitles[i] = TextUtils.ellipsize(it.title, mNotifTitlePaint,
                    Math.max(20f, textW - mNotifTimePaint.measureText(mTimes[i]) - dp(8f)), TextUtils.TruncateAt.END);
            mBodies[i] = TextUtils.ellipsize(it.text.isEmpty() ? it.appName : it.text, mNotifBodyPaint,
                    Math.max(20f, textW - (i == stackOf(i).start && stackOf(i).count > 1 ? dp(28f) : 0f)), TextUtils.TruncateAt.END);
        }
    }

    /** Orders mNotifs by app, apps by their newest notification, keeping fanned-out stacks fanned out. */
    private void regroup() {
        LinkedHashMap<String, List<ShellNotifications.NotifItem>> byApp = new LinkedHashMap<>();
        for (ShellNotifications.NotifItem it : mNotifs) {
            byApp.computeIfAbsent(it.pkg, k -> new ArrayList<>()).add(it);
        }
        List<Stack> next = new ArrayList<>(byApp.size());
        mNotifs.clear();
        for (Map.Entry<String, List<ShellNotifications.NotifItem>> e : byApp.entrySet()) {
            Stack s = null;
            for (Stack old : mStacks) if (old.pkg.equals(e.getKey())) s = old;
            if (s == null) s = new Stack(e.getKey());
            s.start = mNotifs.size();
            s.count = e.getValue().size();
            if (s.count == 1) s.fan[0] = s.fan[1] = s.target = 0f;
            mNotifs.addAll(e.getValue());
            next.add(s);
        }
        mStacks = next;
    }

    private void layoutCards() {
        for (int g = 0; g < mStacks.size(); g++) {
            mLayoutIn[g * 2] = mStacks.get(g).count;
            mLayoutIn[g * 2 + 1] = mStacks.get(g).fan[0];
        }
        mListEnd = Core.nativeLayoutCards(mLayoutIn, mStacks.size(), REST_STACKS, mNc[0], mScroll[0],
                mCardBottomLimit, mListTop, mCardHeight, mCardGap, dp(7f), dp(30f), mLayout);
    }

    private Stack stackOf(int card) {
        for (Stack s : mStacks) if (card < s.start + s.count) return s;
        return null;
    }

    private void setNcTarget(boolean open) {
        mNcTarget = open ? 1f : 0f;
        if (!open) for (Stack s : mStacks) s.target = 0f;
    }

    private float maxScroll() {
        if (mNcTarget == 0f && mGestureMode != MODE_NC) return 0f;
        layoutCards();
        return Math.max(0f, mListEnd + dp(48f) - mHeight);
    }

    void resetUnlockState() {
        mUnlockDismissing = false;
        mUnlockTarget = 0f;
        startAnimation();
    }

    /** Back to the resting layout with no animation, for when we are off screen. */
    void snapToRest() {
        stopAnimation();
        mGestureMode = MODE_NONE;
        mUnlockDismissing = false;
        mUnlockTarget = 0f;
        mUnlockSpring[0] = 0f;
        mUnlockSpring[1] = 0f;
        mTorchScaleSpring[0] = mTorchScaleTarget = 1f;
        mCameraScaleSpring[0] = mCameraScaleTarget = 1f;
        mNc[0] = mNc[1] = mNcTarget = 0f;
        for (Stack s : mStacks) s.fan[0] = s.fan[1] = s.target = 0f;
        mScroll[0] = mScroll[1] = 0f;
        invalidate();
    }

    void releaseResources() {
        stopAnimation();
        if (mVelocity != null) {
            mVelocity.recycle();
            mVelocity = null;
        }
        mIcons.clear();
        mCardGlass = null;
        mNotifs.clear();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        mWidth = w;
        mHeight = h;
        rebuildLayout();
    }

    private void rebuildLayout() {
        if (mWidth <= 0 || mHeight <= 0) return;

        float top = Math.max(mTopInset, dp(22f));
        float bot = Math.max(mBottomInset, dp(12f));

        // Subtle vignette scrim so white iOS typography pops on any wallpaper
        mScrimPaint.setShader(new LinearGradient(
                0f, 0f, 0f, mHeight,
                new int[]{0x70060912, 0x26060912, 0x0C060912, 0x3A060912, 0x7A060912},
                new float[]{0f, 0.22f, 0.48f, 0.78f, 1f},
                Shader.TileMode.CLAMP));

        // Hero upper third
        mLockCenterY = top + dp(24f);
        mDateBaselineY = mLockCenterY + dp(38f);
        mClockBaselineY = mDateBaselineY + dp(84f);

        // Compact Liquid Glass Widgets Row
        float widgetY = mClockBaselineY + dp(20f);
        float widgetH = dp(46f);
        float widgetGap = dp(10f);
        float batW = dp(116f);
        float alarmW = dp(138f);
        float totalW = batW + widgetGap + alarmW;
        float startX = (mWidth - totalW) * 0.5f;

        mBatteryRect.set(startX, widgetY, startX + batW, widgetY + widgetH);
        mAlarmRect.set(startX + batW + widgetGap, widgetY, startX + batW + widgetGap + alarmW, widgetY + widgetH);
        float widgetR = widgetH * 0.48f;
        buildSquirclePath(mBatteryPath, mBatteryRect, widgetR, 4.2f, 8);
        buildSquirclePath(mAlarmPath, mAlarmRect, widgetR, 4.2f, 8);

        mWidgetFillShader = new LinearGradient(
                0f, widgetY, 0f, widgetY + widgetH,
                0x6C1A202E, 0x4E0F141E, Shader.TileMode.CLAMP);
        mWidgetRimShader = new LinearGradient(
                startX, widgetY, startX + totalW, widgetY + widgetH,
                new int[]{0x9CFFFFFF, 0x2AFFFFFF, 0x5CFFFFFF},
                new float[]{0f, 0.48f, 1f}, Shader.TileMode.CLAMP);

        // Bottom controls
        mCircleRadius = dp(28f);
        float btnCenterY = mHeight - bot - dp(58f);
        float btnMarginX = dp(44f);
        mTorchRect.set(
                btnMarginX - mCircleRadius, btnCenterY - mCircleRadius,
                btnMarginX + mCircleRadius, btnCenterY + mCircleRadius);
        mCameraRect.set(
                mWidth - btnMarginX - mCircleRadius, btnCenterY - mCircleRadius,
                mWidth - btnMarginX + mCircleRadius, btnCenterY + mCircleRadius);

        mCircleFillShader = new LinearGradient(
                0f, -mCircleRadius, 0f, mCircleRadius,
                0x761D2434, 0x5610141F, Shader.TileMode.CLAMP);
        mCircleRimShader = new LinearGradient(
                -mCircleRadius, -mCircleRadius, mCircleRadius, mCircleRadius,
                new int[]{0xA6FFFFFF, 0x26FFFFFF, 0x62FFFFFF},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);

        mHaloPaint.setShader(new RadialGradient(
                0f, 0f, mCircleRadius * 1.9f,
                new int[]{0x66FFFFFF, 0x22FFFFFF, 0x00FFFFFF},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));

        mHomeBarY = mHeight - Math.max(bot * 0.45f, dp(10f));

        // Notifications anchored cleanly above bottom buttons
        mCardPadH = dp(16f);
        mCardGap = dp(9f);
        mCardHeight = dp(68f);
        mCardRadius = dp(20f);
        mIconSize = dp(34f);
        mCardBottomLimit = btnCenterY - mCircleRadius - dp(26f);

        mListTop = widgetY + widgetH + dp(22f);
        mCardRect.set(0f, 0f, mWidth - 2f * mCardPadH, mCardHeight);
        Shader fill = new LinearGradient(
                0f, 0f, 0f, mCardHeight, 0xB81E2634, 0x9C101520, Shader.TileMode.CLAMP);
        Shader rim = new LinearGradient(
                0f, 0f, mCardRect.right, mCardHeight,
                new int[]{0x9EFFFFFF, 0x2CFFFFFF, 0x62FFFFFF},
                new float[]{0f, 0.46f, 1f}, Shader.TileMode.CLAMP);
        renderCardGlass(fill, rim);
        prepareText();
    }

    private void renderCardGlass(Shader fill, Shader rim) {
        Path path = new Path();
        buildSquirclePath(path, mCardRect, mCardRadius, 4.6f, 8);
        mCardGlass = Bitmap.createBitmap((int) Math.ceil(mCardRect.right) + 2 * GLASS_PAD,
                (int) Math.ceil(mCardHeight + dp(4f)) + 2 * GLASS_PAD, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(mCardGlass);
        c.translate(GLASS_PAD, GLASS_PAD + dp(4f));
        mShadowPaint.setAlpha(58);
        c.drawPath(path, mShadowPaint);
        c.translate(0f, -dp(4f));
        mGlassFillPaint.setShader(fill);
        mGlassFillPaint.setAlpha(255);
        c.drawPath(path, mGlassFillPaint);
        mGlassSheenPaint.setAlpha(82);
        c.drawLine(mCardRadius * 0.8f, dp(1.1f), mCardRect.right - mCardRadius * 0.8f, dp(1.1f), mGlassSheenPaint);
        mGlassRimPaint.setShader(rim);
        mGlassRimPaint.setAlpha(255);
        c.drawPath(path, mGlassRimPaint);
        mCardGlass.prepareToDraw();
    }

    private void buildSquirclePath(Path path, RectF r, float radius, float exponent, int samples) {
        path.reset();
        float[] pts = Core.nativeRoundSquircle(r.left, r.top, r.right, r.bottom, radius, exponent, samples);
        if (pts != null && pts.length >= 4) {
            path.moveTo(pts[0], pts[1]);
            for (int i = 2; i < pts.length; i += 2) {
                path.lineTo(pts[i], pts[i + 1]);
            }
            path.close();
            return;
        }
        path.addRoundRect(r, radius, radius, Path.Direction.CW);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (mWidth <= 0 || mHeight <= 0) return;

        float dragProgress = mHeight > 0 ? Math.max(0f, Math.min(1f, mUnlockSpring[0] / (mHeight * 0.42f))) : 0f;
        Core.nativeSwipeChoreography(dragProgress, mChoreography);
        float contentAlpha = mChoreography[0];
        float contentScale = mChoreography[1];
        float cardParallax = mChoreography[2];
        float scrimFade = mChoreography[3];
        float controlsAlpha = mChoreography[4];

        // 1. Subtle dark vignette scrim directly over live wallpaper
        mScrimPaint.setAlpha(Math.round(255f * scrimFade));
        canvas.drawRect(0f, 0f, mWidth, mHeight, mScrimPaint);
        float nc = Math.max(0f, Math.min(1f, mNc[0]));
        if (nc > 0f) canvas.drawColor(Color.argb(Math.round(92f * nc), 6, 9, 18));
        drawStatusBar(canvas);

        // 2. Hero Lock, Date, Clock, Widgets (translate & softly scale on swipe up)
        float dragOffsetY = -mUnlockSpring[0];
        int heroSave = canvas.save();
        canvas.translate(0f, dragOffsetY * 0.55f - mScroll[0]);
        canvas.scale(contentScale, contentScale, mWidth * 0.5f, mClockBaselineY);
        int heroLayerAlpha = Math.round(255f * contentAlpha);
        drawPadlock(canvas, mWidth * 0.5f, mLockCenterY, dragProgress, heroLayerAlpha);

        // Dual-pass crisp shadow (zero Skia blur cache -> steady 90 Hz during scale!)
        mDatePaint.setColor(Color.argb(Math.round(72f * contentAlpha), 0, 0, 0));
        canvas.drawText(mDateStr, mWidth * 0.5f, mDateBaselineY + dp(1.2f), mDatePaint);
        mDatePaint.setColor(Color.argb(Math.round(235f * contentAlpha), 255, 255, 255));
        canvas.drawText(mDateStr, mWidth * 0.5f, mDateBaselineY, mDatePaint);

        mClockPaint.setColor(Color.argb(Math.round(58f * contentAlpha), 0, 0, 0));
        canvas.drawText(mTimeStr, mWidth * 0.5f, mClockBaselineY + dp(2.8f), mClockPaint);
        mClockPaint.setColor(Color.argb(Math.round(246f * contentAlpha), 255, 255, 255));
        canvas.drawText(mTimeStr, mWidth * 0.5f, mClockBaselineY, mClockPaint);

        drawWidgets(canvas, contentAlpha);
        canvas.restoreToCount(heroSave);

        // 3. Live Stacked Liquid Glass Notification Cards
        if (!mNotifs.isEmpty()) {
            int cardsSave = canvas.save();
            canvas.translate(0f, dragOffsetY * (0.72f + cardParallax));
            drawNotifications(canvas, contentAlpha);
            canvas.restoreToCount(cardsSave);
        } else if (nc > 0.02f) {
            mHintPaint.setAlpha(Math.round(190f * nc));
            canvas.drawText("No Notifications", mWidth * 0.5f, mListTop + dp(40f) * nc, mHintPaint);
        }

        // 4. Bottom Flashlight & Camera Circular Liquid Glass Buttons
        int ctrlSave = canvas.save();
        canvas.translate(0f, dragOffsetY * 0.25f + mNc[0] * dp(150f)); // slides off under the list
        drawTorchButton(canvas, controlsAlpha);
        drawCameraButton(canvas, controlsAlpha);

        // Subtle swipe hint when resting with few notifications
        if (dragProgress < 0.08f && nc == 0f && mNotifs.isEmpty()) {
            mHintPaint.setAlpha(Math.round(165f * controlsAlpha));
            canvas.drawText("Swipe up to unlock", mWidth * 0.5f, mHomeBarY - dp(16f), mHintPaint);
        }
        canvas.restoreToCount(ctrlSave);

        // 5. Iconic iOS Home Indicator Pill
        float barW = dp(132f);
        float barH = dp(4.6f);
        float barOffset = dragOffsetY * 0.14f;
        mHomeBarPaint.setAlpha(Math.round(212f * Math.max(0.2f, controlsAlpha)));
        mTmpRect.set(
                (mWidth - barW) * 0.5f,
                mHomeBarY - barH * 0.5f + barOffset,
                (mWidth + barW) * 0.5f,
                mHomeBarY + barH * 0.5f + barOffset);
        canvas.drawRoundRect(mTmpRect, barH * 0.5f, barH * 0.5f, mHomeBarPaint);
    }

    private void drawStatusBar(Canvas canvas) {
        float cy = Math.max(mTopInset, dp(22f)) * 0.5f;
        mWidgetTitlePaint.setAlpha(240);
        canvas.drawText(mCarrier, dp(20f), cy + dp(4.6f), mWidgetTitlePaint);

        // Battery, right to left
        float right = mWidth - dp(20f);
        float bw = dp(25f), bh = dp(12f);
        mTmpRect.set(right - bw, cy - bh * 0.5f, right, cy + bh * 0.5f);
        mGlyphFillPaint.setColor(0x66FFFFFF);
        canvas.drawRoundRect(mTmpRect, dp(3.6f), dp(3.6f), mGlyphFillPaint);
        int save = canvas.save();
        canvas.clipRect(mTmpRect.left, mTmpRect.top, mTmpRect.left + bw * mBatteryPct / 100f, mTmpRect.bottom);
        mGlyphFillPaint.setColor(mCharging ? 0xFF32D74B : mBatteryPct <= 20 ? 0xFFFF453A : 0xF5FFFFFF);
        canvas.drawRoundRect(mTmpRect, dp(3.6f), dp(3.6f), mGlyphFillPaint);
        canvas.restoreToCount(save);
        mBatteryNumPaint.setColor(mCharging || mBatteryPct > 20 ? 0xFF10141E : Color.WHITE);
        canvas.drawText(mBatteryStr, mTmpRect.centerX(), cy + dp(3.3f), mBatteryNumPaint);

        // Wi-Fi fan
        float x = right - bw - dp(6f);
        if (mWifiBars > 0) {
            float r = dp(10.5f);
            float ax = x - r * 0.72f, ay = cy + dp(5f);
            for (int i = 3; i >= 1; i--) {
                float ri = r * i / 3f;
                mTmpRect.set(ax - ri, ay - ri, ax + ri, ay + ri);
                mGlyphPaint.setStrokeCap(Paint.Cap.BUTT);
                mGlyphPaint.setStrokeWidth(dp(2.1f));
                mGlyphPaint.setColor(i <= mWifiBars ? 0xF5FFFFFF : 0x55FFFFFF);
                if (i > 1) {
                    canvas.drawArc(mTmpRect, 225f, 90f, false, mGlyphPaint);
                } else {
                    mGlyphFillPaint.setColor(0xF5FFFFFF);
                    canvas.drawArc(mTmpRect, 225f, 90f, true, mGlyphFillPaint);
                }
                mGlyphPaint.setStrokeCap(Paint.Cap.ROUND);
            }
            x -= r * 1.44f + dp(5f);
        }

        // Cellular bars
        if (mCellBars >= 0) {
            for (int i = 3; i >= 0; i--) {
                float h = dp(4.2f + 2.3f * i);
                mTmpRect.set(x - dp(3f), cy + dp(5.4f) - h, x, cy + dp(5.4f));
                mGlyphFillPaint.setColor(i < mCellBars ? 0xF5FFFFFF : 0x55FFFFFF);
                canvas.drawRoundRect(mTmpRect, dp(1f), dp(1f), mGlyphFillPaint);
                x -= dp(4.6f);
            }
        }
    }

    private void drawPadlock(Canvas canvas, float cx, float cy, float openProgress, int alpha) {
        if (alpha <= 2) return;
        float bodyW = dp(12.5f);
        float bodyH = dp(10.5f);
        float shackleR = dp(4.2f);
        float lift = openProgress * dp(3.5f);

        mGlyphPaint.setColor(Color.argb(Math.round(alpha * 0.9f), 255, 255, 255));
        mGlyphPaint.setStrokeWidth(dp(1.8f));

        // Shackle
        float shackleLeft = cx - shackleR;
        float shackleRight = cx + shackleR;
        float shackleTop = cy - bodyH * 0.5f - shackleR * 1.45f - lift;
        mTmpRect.set(shackleLeft, shackleTop, shackleRight, shackleTop + shackleR * 2f);
        canvas.drawArc(mTmpRect, 180f, 180f, false, mGlyphPaint);
        canvas.drawLine(shackleLeft, shackleTop + shackleR, shackleLeft, cy - bodyH * 0.5f + dp(0.5f) - lift, mGlyphPaint);
        if (openProgress < 0.35f) {
            canvas.drawLine(shackleRight, shackleTop + shackleR, shackleRight, cy - bodyH * 0.5f + dp(0.5f), mGlyphPaint);
        }

        // Body
        mGlyphFillPaint.setColor(Color.argb(Math.round(alpha * 0.92f), 255, 255, 255));
        mTmpRect.set(cx - bodyW * 0.5f, cy - bodyH * 0.5f, cx + bodyW * 0.5f, cy + bodyH * 0.5f);
        canvas.drawRoundRect(mTmpRect, dp(2.8f), dp(2.8f), mGlyphFillPaint);
    }

    private void drawWidgets(Canvas canvas, float alpha) {
        int a = Math.round(255f * alpha);
        if (a <= 2) return;

        // Battery Liquid Glass Pill
        mShadowPaint.setAlpha(Math.round(40f * alpha));
        canvas.save();
        canvas.translate(0f, dp(3f));
        canvas.drawPath(mBatteryPath, mShadowPaint);
        canvas.drawPath(mAlarmPath, mShadowPaint);
        canvas.restore();

        mGlassFillPaint.setShader(mWidgetFillShader);
        mGlassFillPaint.setAlpha(a);
        mGlassRimPaint.setShader(mWidgetRimShader);
        mGlassRimPaint.setAlpha(a);

        canvas.drawPath(mBatteryPath, mGlassFillPaint);
        canvas.drawPath(mBatteryPath, mGlassRimPaint);
        // Subtle top inner Liquid Glass sheen on both widget pills
        mGlassSheenPaint.setAlpha(Math.round(68f * alpha));
        canvas.drawLine(
                mBatteryRect.left + dp(18f), mBatteryRect.top + dp(1.0f),
                mBatteryRect.right - dp(18f), mBatteryRect.top + dp(1.0f),
                mGlassSheenPaint);
        canvas.drawLine(
                mAlarmRect.left + dp(18f), mAlarmRect.top + dp(1.0f),
                mAlarmRect.right - dp(18f), mAlarmRect.top + dp(1.0f),
                mGlassSheenPaint);

        // Battery Circular Progress Ring
        float ringCx = mBatteryRect.left + dp(23f);
        float ringCy = mBatteryRect.centerY();
        float ringR = dp(12.5f);
        mRingBgPaint.setAlpha(Math.round(70f * alpha));
        canvas.drawCircle(ringCx, ringCy, ringR, mRingBgPaint);

        int ringColor;
        if (mCharging) {
            ringColor = 0xFF34D399; // crisp emerald green
        } else if (mBatteryPct <= 15) {
            ringColor = 0xFFFF453A; // iOS red
        } else if (mBatteryPct <= 30) {
            ringColor = 0xFFFFD60A; // iOS amber
        } else {
            ringColor = 0xFF32D74B; // iOS green
        }
        mRingFgPaint.setColor(ringColor);
        mRingFgPaint.setAlpha(a);
        mTmpRect.set(ringCx - ringR, ringCy - ringR, ringCx + ringR, ringCy + ringR);
        float sweep = Math.max(12f, (mBatteryPct / 100f) * 360f);
        canvas.drawArc(mTmpRect, -90f, sweep, false, mRingFgPaint);

        // Tiny charging bolt or center dot
        mGlyphFillPaint.setColor(Color.argb(a, 255, 255, 255));
        if (mCharging) {
            float bx = ringCx;
            float by = ringCy;
            mIconClipPath.reset();
            mIconClipPath.moveTo(bx + dp(1.2f), by - dp(5.2f));
            mIconClipPath.lineTo(bx - dp(3.4f), by + dp(0.6f));
            mIconClipPath.lineTo(bx - dp(0.2f), by + dp(0.6f));
            mIconClipPath.lineTo(bx - dp(1.4f), by + dp(5.2f));
            mIconClipPath.lineTo(bx + dp(3.4f), by - dp(0.8f));
            mIconClipPath.lineTo(bx + dp(0.2f), by - dp(0.8f));
            mIconClipPath.close();
            canvas.drawPath(mIconClipPath, mGlyphFillPaint);
        } else {
            canvas.drawCircle(ringCx, ringCy, dp(2.1f), mGlyphFillPaint);
        }

        // Battery text
        float btX = mBatteryRect.left + dp(43f);
        mWidgetTitlePaint.setAlpha(Math.round(245f * alpha));
        mWidgetSubPaint.setAlpha(Math.round(195f * alpha));
        canvas.drawText(mBatteryPct + "%", btX, ringCy - dp(1.5f), mWidgetTitlePaint);
        String subBat = mCharging ? "Charging" : (mBatteryTempC + "°C");
        canvas.drawText(subBat, btX, ringCy + dp(11.5f), mWidgetSubPaint);

        // Alarm / Status Liquid Glass Pill
        canvas.drawPath(mAlarmPath, mGlassFillPaint);
        canvas.drawPath(mAlarmPath, mGlassRimPaint);

        float acx = mAlarmRect.left + dp(23f);
        float acy = mAlarmRect.centerY();
        mGlyphPaint.setColor(Color.argb(Math.round(alpha * 235f), 255, 255, 255));
        mGlyphPaint.setStrokeWidth(dp(1.8f));
        float ar = dp(7.6f);
        canvas.drawCircle(acx, acy + dp(0.8f), ar, mGlyphPaint);
        if (mHasAlarm) {
            // Alarm ears
            canvas.drawLine(acx - ar * 0.85f, acy - ar * 0.6f, acx - ar * 0.35f, acy - ar * 1.05f, mGlyphPaint);
            canvas.drawLine(acx + ar * 0.85f, acy - ar * 0.6f, acx + ar * 0.35f, acy - ar * 1.05f, mGlyphPaint);
            // Hands
            canvas.drawLine(acx, acy + dp(0.8f), acx, acy - dp(3.0f), mGlyphPaint);
            canvas.drawLine(acx, acy + dp(0.8f), acx + dp(3.2f), acy + dp(2.2f), mGlyphPaint);
        } else {
            // Minimal clock hands for Nepal local time badge
            canvas.drawLine(acx, acy + dp(0.8f), acx, acy - dp(3.0f), mGlyphPaint);
            canvas.drawLine(acx, acy + dp(0.8f), acx + dp(2.8f), acy + dp(0.8f), mGlyphPaint);
        }

        float atX = mAlarmRect.left + dp(40f);
        canvas.drawText(mHasAlarm ? "Next Alarm" : "Local Time", atX, acy - dp(1.5f), mWidgetTitlePaint);
        canvas.drawText(mAlarmText, atX, acy + dp(11.5f), mWidgetSubPaint);
    }

    private void drawNotifications(Canvas canvas, float alpha) {
        if (alpha <= 0.01f) return;
        layoutCards();
        for (int g = mStacks.size() - 1; g >= 0; g--) {
            Stack s = mStacks.get(g);
            // Apps past the resting ones stay behind the last stack until the pull begins.
            boolean tucked = g >= REST_STACKS && mNc[0] < 0.01f;
            if (tucked && g > REST_STACKS) continue;
            float stackDx = mCardSwipeX[s.start];
            float fan = Math.max(0f, Math.min(1f, s.fan[0]));

            for (int i = tucked ? s.start : s.start + s.count - 1; i >= s.start; i--) {
                int k = i - s.start;
                boolean peeking = k > 0 && fan < 0.01f;
                if (peeking && k > 2) continue;
                float y = cardTop(i), content = mLayout[i * 3 + 2] * mEnter[i];
                float scale = mLayout[i * 3 + 1] * (0.92f + 0.08f * mEnter[i]);
                if (y > mHeight || y + mCardHeight + dp(4f) < 0f) continue;

                float dx = k == 0 ? stackDx : mCardSwipeX[i] + stackDx * (1f - fan);
                float ca = alpha * Math.max(0f, 1f - Math.abs(dx) / (mWidth * 0.65f));
                if (ca <= 0.01f) continue;

                int save = canvas.save();
                if (peeking || tucked) {
                    // Glass is see-through, so draw only the edge that sticks out below the card in front.
                    canvas.clipRect(0f, tucked ? mCardBottomLimit : cardTop(i - 1) + mCardHeight, mWidth, mHeight);
                    ca *= k == 2 ? 0.55f : 0.8f;
                    content = 0f;
                } else {
                    ca *= content;
                }
                canvas.translate(Math.round(mCardPadH + dx), Math.round(y)); // whole pixels keep text and glass crisp
                canvas.scale(scale, scale, mCardRect.centerX(), mCardHeight);
                drawCard(canvas, i, ca, content > 0f, k == 0 ? s.count - 1 : 0, 1f - fan);
                canvas.restoreToCount(save);
            }
            if (fan > 0.01f) {
                float baseline = mLayout[MAX_CARDS * 3 + g] + s.shift[0] + dp(19f);
                mWidgetTitlePaint.setAlpha(Math.round(235f * fan * alpha));
                canvas.drawText(mNotifs.get(s.start).appName, mCardPadH + dp(6f), baseline, mWidgetTitlePaint);
                mNotifTimePaint.setAlpha(Math.round(220f * fan * alpha));
                canvas.drawText("Show less", mWidth - mCardPadH - dp(6f), baseline, mNotifTimePaint);
            }
        }
    }

    private void drawCard(Canvas canvas, int i, float ca, boolean content, int more, float moreAlpha) {
        ShellNotifications.NotifItem item = mNotifs.get(i);
        int cAlpha = Math.round(255f * ca);

        mBitmapPaint.setAlpha(cAlpha);
        canvas.drawBitmap(mCardGlass, -GLASS_PAD, -GLASS_PAD, mBitmapPaint);
        if (!content) return;

        float cy = mCardRect.centerY();
        float iconLeft = dp(13f);
        mTmpRect.set(iconLeft, cy - mIconSize * 0.5f, iconLeft + mIconSize, cy + mIconSize * 0.5f);
        Bitmap bmp = mIcons.get(item.pkg);
        if (bmp != null) {
            canvas.drawBitmap(bmp, null, mTmpRect, mBitmapPaint); // corners already rounded
        } else {
            mGlyphFillPaint.setColor(Color.argb(Math.round(210f * ca), 72, 108, 170));
            canvas.drawRoundRect(mTmpRect, dp(9f), dp(9f), mGlyphFillPaint);
            mMonogramPaint.setAlpha(cAlpha);
            String letter = item.appName.isEmpty() ? "•" : item.appName.substring(0, 1).toUpperCase();
            canvas.drawText(letter, mTmpRect.centerX(), mTmpRect.centerY() + dp(5f), mMonogramPaint);
        }

        float textLeft = iconLeft + mIconSize + dp(11f);
        mNotifTitlePaint.setAlpha(Math.round(245f * ca));
        mNotifTimePaint.setAlpha(Math.round(170f * ca));
        mNotifBodyPaint.setAlpha(Math.round(208f * ca));
        canvas.drawText(mTitles[i], 0, mTitles[i].length(), textLeft, cy - dp(4f), mNotifTitlePaint);
        canvas.drawText(mTimes[i], mCardRect.right - dp(14f), cy - dp(4f), mNotifTimePaint);
        canvas.drawText(mBodies[i], 0, mBodies[i].length(), textLeft, cy + dp(13.5f), mNotifBodyPaint);
        if (more > 0 && moreAlpha > 0.01f) {
            mNotifTimePaint.setAlpha(Math.round(215f * ca * moreAlpha));
            canvas.drawText("+" + more, mCardRect.right - dp(14f), cy + dp(13.5f), mNotifTimePaint);
        }
    }

    private void drawTorchButton(Canvas canvas, float alpha) {
        if (alpha <= 0.01f) return;
        float cx = mTorchRect.centerX();
        float cy = mTorchRect.centerY();
        float scale = mTorchScaleSpring[0];
        int a = Math.round(255f * alpha);

        int save = canvas.save();
        canvas.translate(cx, cy);
        canvas.scale(scale, scale);

        if (mTorchOn) {
            mHaloPaint.setAlpha(Math.round(220f * alpha));
            canvas.drawCircle(0f, 0f, mCircleRadius * 1.9f, mHaloPaint);
            mCircleActivePaint.setAlpha(Math.round(238f * alpha));
            canvas.drawCircle(0f, 0f, mCircleRadius, mCircleActivePaint);
        } else {
            mShadowPaint.setAlpha(Math.round(45f * alpha));
            canvas.drawCircle(0f, dp(3f), mCircleRadius, mShadowPaint);
            mGlassFillPaint.setShader(mCircleFillShader);
            mGlassFillPaint.setAlpha(a);
            mGlassRimPaint.setShader(mCircleRimShader);
            mGlassRimPaint.setAlpha(a);
            canvas.drawCircle(0f, 0f, mCircleRadius, mGlassFillPaint);
            canvas.drawCircle(0f, 0f, mCircleRadius, mGlassRimPaint);
        }

        // Authentic iOS Flashlight vector icon
        int iconColor = mTorchOn ? Color.argb(a, 18, 22, 30) : Color.argb(Math.round(alpha * 244f), 255, 255, 255);
        mGlyphFillPaint.setColor(iconColor);
        mGlyphPaint.setColor(iconColor);
        mGlyphPaint.setStrokeWidth(dp(1.6f));

        // Flashlight head (trapezoid flared top)
        mIconClipPath.reset();
        mIconClipPath.moveTo(-dp(6.5f), -dp(11.5f));
        mIconClipPath.lineTo(dp(6.5f), -dp(11.5f));
        mIconClipPath.lineTo(dp(6.5f), -dp(7.5f));
        mIconClipPath.lineTo(dp(3.4f), -dp(3.6f));
        mIconClipPath.lineTo(dp(3.4f), dp(10.5f));
        mIconClipPath.lineTo(-dp(3.4f), dp(10.5f));
        mIconClipPath.lineTo(-dp(3.4f), -dp(3.6f));
        mIconClipPath.lineTo(-dp(6.5f), -dp(7.5f));
        mIconClipPath.close();
        canvas.drawPath(mIconClipPath, mGlyphFillPaint);

        // Top lens bar cutout line
        mGlyphPaint.setColor(mTorchOn ? 0xE6FFFFFF : 0x6010141E);
        canvas.drawLine(-dp(5.5f), -dp(8.4f), dp(5.5f), -dp(8.4f), mGlyphPaint);

        // Switch pill dot
        mGlyphFillPaint.setColor(mTorchOn ? 0xFFFFFFFF : 0xFF141822);
        mTmpRect.set(-dp(1.3f), -dp(0.8f), dp(1.3f), dp(3.8f));
        canvas.drawRoundRect(mTmpRect, dp(1.3f), dp(1.3f), mGlyphFillPaint);

        canvas.restoreToCount(save);
    }

    private void drawCameraButton(Canvas canvas, float alpha) {
        if (alpha <= 0.01f) return;
        float cx = mCameraRect.centerX();
        float cy = mCameraRect.centerY();
        float scale = mCameraScaleSpring[0];
        int a = Math.round(255f * alpha);

        int save = canvas.save();
        canvas.translate(cx, cy);
        canvas.scale(scale, scale);

        mShadowPaint.setAlpha(Math.round(45f * alpha));
        canvas.drawCircle(0f, dp(3f), mCircleRadius, mShadowPaint);
        mGlassFillPaint.setShader(mCircleFillShader);
        mGlassFillPaint.setAlpha(a);
        mGlassRimPaint.setShader(mCircleRimShader);
        mGlassRimPaint.setAlpha(a);
        canvas.drawCircle(0f, 0f, mCircleRadius, mGlassFillPaint);
        canvas.drawCircle(0f, 0f, mCircleRadius, mGlassRimPaint);

        // Authentic iOS Camera vector icon
        int iconColor = Color.argb(Math.round(alpha * 244f), 255, 255, 255);
        mGlyphFillPaint.setColor(iconColor);
        // Body
        mTmpRect.set(-dp(11.5f), -dp(6.5f), dp(11.5f), dp(8.5f));
        canvas.drawRoundRect(mTmpRect, dp(3.4f), dp(3.4f), mGlyphFillPaint);
        // Top viewfinder bump
        mIconClipPath.reset();
        mIconClipPath.moveTo(-dp(5.6f), -dp(6.2f));
        mIconClipPath.lineTo(-dp(3.8f), -dp(9.2f));
        mIconClipPath.lineTo(dp(3.8f), -dp(9.2f));
        mIconClipPath.lineTo(dp(5.6f), -dp(6.2f));
        mIconClipPath.close();
        canvas.drawPath(mIconClipPath, mGlyphFillPaint);
        // Lens cutout ring
        mGlyphFillPaint.setColor(Color.argb(Math.round(alpha * 190f), 18, 22, 32));
        canvas.drawCircle(0f, dp(1.0f), dp(5.2f), mGlyphFillPaint);
        mGlyphFillPaint.setColor(iconColor);
        canvas.drawCircle(0f, dp(1.0f), dp(3.5f), mGlyphFillPaint);
        // Flash dot
        mGlyphFillPaint.setColor(Color.argb(Math.round(alpha * 190f), 18, 22, 32));
        canvas.drawCircle(dp(7.6f), -dp(3.2f), dp(1.3f), mGlyphFillPaint);

        canvas.restoreToCount(save);
    }

    private static String formatRelativeTime(long ageMs) {
        if (ageMs < 45_000L) return "now";
        long mins = ageMs / 60_000L;
        if (mins < 60L) return mins + "m";
        long hrs = mins / 60L;
        if (hrs < 24L) return hrs + "h";
        long days = hrs / 24L;
        return days + "d";
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN && !mUnlockDismissing && inControlCenterZone(event)
                && mHost.onControlCenterTouch(event)) {
            mGestureMode = MODE_CC;
            return true;
        }
        if (mGestureMode == MODE_CC && action != MotionEvent.ACTION_DOWN) {
            mHost.onControlCenterTouch(event);
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) mGestureMode = MODE_NONE;
            return true;
        }
        if (mVelocity == null) {
            mVelocity = VelocityTracker.obtain();
        }
        mVelocity.addMovement(event);

        float x = event.getX();
        float y = event.getY();

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mDownX = x;
                mDownY = y;
                mLastX = x;
                mLastY = y;
                mDraggingCardHoriz = false;
                mUnlockDismissing = false;
                mActiveCardIndex = -1;

                mNcWasOpen = mNcTarget == 1f;
                if (!mNcWasOpen && hitCircle(mTorchRect, x, y, dp(10f))) {
                    mGestureMode = MODE_TORCH;
                    mTorchScaleTarget = 0.86f;
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    startAnimation();
                    return true;
                }
                if (!mNcWasOpen && hitCircle(mCameraRect, x, y, dp(10f))) {
                    mGestureMode = MODE_CAMERA;
                    mCameraScaleTarget = 0.86f;
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    startAnimation();
                    return true;
                }
                int hitCard = findCardAt(x, y);
                if (hitCard >= 0) {
                    mGestureMode = MODE_CARD;
                    mActiveCardIndex = hitCard;
                    return true;
                }
                if (mNcWasOpen) {
                    beginNc(y);
                    return true;
                }
                mGestureMode = MODE_SWIPE_UNLOCK;
                stopUnlockSpringOnly();
                return true;

            case MotionEvent.ACTION_MOVE:
                float dxTotal = x - mDownX;
                float dyTotal = y - mDownY;
                if (mGestureMode == MODE_TORCH) {
                    if (!hitCircle(mTorchRect, x, y, dp(18f))) {
                        mTorchScaleTarget = 1f;
                        startAnimation();
                    }
                    return true;
                }
                if (mGestureMode == MODE_CAMERA) {
                    if (!hitCircle(mCameraRect, x, y, dp(18f))) {
                        mCameraScaleTarget = 1f;
                        startAnimation();
                    }
                    return true;
                }
                if (mGestureMode == MODE_CARD && mActiveCardIndex >= 0) {
                    if (!mDraggingCardHoriz && Math.abs(dxTotal) > mTouchSlop && Math.abs(dxTotal) > Math.abs(dyTotal)) {
                        mDraggingCardHoriz = true;
                    } else if (!mDraggingCardHoriz && Math.abs(dyTotal) > mTouchSlop && (mNcWasOpen || dyTotal > 0f)) {
                        mActiveCardIndex = -1;
                        beginNc(y);
                        return true;
                    } else if (!mDraggingCardHoriz && dyTotal < -mTouchSlop * 1.4f && Math.abs(dyTotal) > Math.abs(dxTotal) * 1.4f) {
                        // Switch cleanly to swipe-up unlock!
                        mCardSwipeX[mActiveCardIndex] = 0f;
                        mActiveCardIndex = -1;
                        mGestureMode = MODE_SWIPE_UNLOCK;
                    }
                    if (mDraggingCardHoriz && mActiveCardIndex >= 0) {
                        mCardSwipeX[mActiveCardIndex] = dxTotal;
                        invalidate();
                    }
                    return true;
                }
                if (mGestureMode == MODE_SWIPE_UNLOCK && dyTotal > mTouchSlop && mUnlockSpring[0] < 1f) {
                    beginNc(y);
                }
                if (mGestureMode == MODE_NC) {
                    dragNc(y - mDragY0);
                    return true;
                }
                if (mGestureMode == MODE_SWIPE_UNLOCK) {
                    float upward = Math.max(0f, -dyTotal);
                    mUnlockSpring[0] = upward;
                    mUnlockSpring[1] = 0f;
                    invalidate();
                    return true;
                }
                return true;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                boolean cancelled = event.getActionMasked() == MotionEvent.ACTION_CANCEL;
                mVelocity.computeCurrentVelocity(1000);
                float vx = mVelocity.getXVelocity();
                float vy = mVelocity.getYVelocity();
                mVelocity.recycle();
                mVelocity = null;

                if (mGestureMode == MODE_TORCH) {
                    mTorchScaleTarget = 1f;
                    if (!cancelled && hitCircle(mTorchRect, x, y, dp(18f))) {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                        mHost.onToggleTorch();
                    }
                    startAnimation();
                } else if (mGestureMode == MODE_CAMERA) {
                    mCameraScaleTarget = 1f;
                    if (!cancelled && hitCircle(mCameraRect, x, y, dp(18f))) {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                        mHost.onLaunchCamera();
                    }
                    startAnimation();
                } else if (mGestureMode == MODE_CARD && mActiveCardIndex >= 0) {
                    int idx = mActiveCardIndex;
                    ShellNotifications.NotifItem item = idx < mNotifs.size() ? mNotifs.get(idx) : null;
                    if (mDraggingCardHoriz) {
                        if (!cancelled && item != null && !dismissable(idx).isEmpty()
                                && (Math.abs(mCardSwipeX[idx]) > mWidth * 0.28f || Math.abs(vx) > 1300f)) {
                            mCardSwipeTarget[idx] = (mCardSwipeX[idx] >= 0f ? 1f : -1f) * mWidth * 1.15f;
                            mCardSwipeVel[idx] = vx;
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        }
                        startAnimation();
                    } else if (!cancelled && item != null) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        Stack s = stackOf(idx);
                        if (s.count > 1 && s.target == 0f) {
                            s.target = 1f;
                            setNcTarget(true);
                            startAnimation();
                        } else {
                            mHost.onUnlockRequested(item);
                        }
                    }
                } else if (mGestureMode == MODE_NC) {
                    boolean tap = !cancelled && Math.abs(x - mDownX) < mTouchSlop && Math.abs(y - mDownY) < mTouchSlop;
                    Stack less = tap ? findShowLess(x, y) : null;
                    if (less != null) {
                        less.target = 0f;
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    }
                    releaseNc(cancelled, vy);
                } else if (mGestureMode == MODE_SWIPE_UNLOCK) {
                    if (!cancelled && (mUnlockSpring[0] > mHeight * 0.16f || vy < -1350f)) {
                        mUnlockDismissing = true;
                        mUnlockTarget = mHeight * 0.55f;
                        mUnlockSpring[1] = Math.max(0f, -vy * 0.65f);
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    } else {
                        mUnlockDismissing = false;
                        mUnlockTarget = 0f;
                        mUnlockSpring[1] = Math.max(-2500f, -vy * 0.35f);
                    }
                    startAnimation();
                }

                mGestureMode = MODE_NONE;
                mActiveCardIndex = -1;
                mDraggingCardHoriz = false;
                if (mDownY < Math.max(mTopInset, dp(30f)) || mDownY > mHeight - dp(30f)) mHost.onEdgeSwipeEnded();
                return true;
        }
        return super.onTouchEvent(event);
    }

    /** The same area as the shell's right edge strip on an unlocked phone. */
    private boolean inControlCenterZone(MotionEvent e) {
        return e.getX() >= mWidth * 0.5f && e.getY() <= Math.max(mTopInset, dp(22f)) + dp(8f);
    }

    private boolean hitCircle(RectF r, float x, float y, float slop) {
        float dx = x - r.centerX();
        float dy = y - r.centerY();
        float rad = r.width() * 0.5f + slop;
        return dx * dx + dy * dy <= rad * rad;
    }

    private int findCardAt(float x, float y) {
        if (x < mCardPadH || x > mWidth - mCardPadH) return -1;
        layoutCards();
        for (int g = 0; g < mStacks.size() && (mNcWasOpen || g < REST_STACKS); g++) {
            Stack s = mStacks.get(g);
            for (int k = 0; k < (s.target == 1f ? s.count : 1); k++) {
                float top = cardTop(s.start + k);
                if (y >= top && y <= top + mCardHeight) return s.start + k;
            }
        }
        return -1;
    }

    /** The fanned-out stack whose "Show less" is at this point, if any. */
    private Stack findShowLess(float x, float y) {
        if (x < mWidth * 0.6f) return null;
        layoutCards();
        for (int g = 0; g < mStacks.size(); g++) {
            float top = mLayout[MAX_CARDS * 3 + g];
            if (mStacks.get(g).target == 1f && y >= top - dp(6f) && y <= top + dp(30f)) return mStacks.get(g);
        }
        return null;
    }

    private void beginNc(float y) {
        mGestureMode = MODE_NC;
        mDragY0 = y;
        mScrollBase = mScroll[0];
        mNc[1] = 0f;
        mScroll[1] = 0f;
    }

    /** Closed: pulling down unfolds the stack. Open: drags scroll, and dragging up past the end folds it. */
    private void dragNc(float dy) {
        if (mNcWasOpen) {
            float max = maxScroll();
            float at = mScrollBase - dy;
            mScroll[0] = at < 0f ? -Core.nativeRubber(-at, dp(110f)) : Math.min(at, max);
            mNc[0] = at > max ? Math.max(0f, 1f - (at - max) / (mHeight * 0.45f)) : 1f;
        } else {
            float p = Math.max(0f, dy / (mHeight * 0.38f));
            mNc[0] = p > 1f ? 1f + Core.nativeRubber(p - 1f, 0.12f) : p;
        }
        invalidate();
    }

    private void releaseNc(boolean cancelled, float vy) {
        boolean open;
        if (cancelled) open = mNcWasOpen;
        else if (mNcWasOpen) open = mNc[0] > 0.99f || (mNc[0] > 0.75f && vy > -900f);
        else open = (mNc[0] > 0.28f && vy > -600f) || vy > 900f;

        if (mNcWasOpen && mNc[0] > 0.99f) mScroll[1] = -vy; // fling the list
        else mNc[1] = vy / (mHeight * 0.42f);
        if (open != mNcWasOpen) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        setNcTarget(open);
        mGestureMode = MODE_NONE;
        startAnimation();
    }

    /** What swiping this card away clears: the card, or everything in it when it fronts a closed stack. */
    private List<ShellNotifications.NotifItem> dismissable(int card) {
        Stack s = stackOf(card);
        List<ShellNotifications.NotifItem> out = new ArrayList<>();
        int n = s.target == 0f ? s.count : 1;
        for (int i = card; i < card + n && i < mNotifs.size(); i++) {
            if (mNotifs.get(i).clearable) out.add(mNotifs.get(i));
        }
        return out;
    }

    private void stopUnlockSpringOnly() {
        mUnlockSpring[1] = 0f;
    }

    private void startAnimation() {
        if (!mAnimating) {
            mAnimating = true;
            mLastFrameNs = System.nanoTime();
            Choreographer.getInstance().postFrameCallback(this);
        }
    }

    private void stopAnimation() {
        if (mAnimating) {
            mAnimating = false;
            Choreographer.getInstance().removeFrameCallback(this);
        }
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        if (!mAnimating) return;

        float dt = (frameTimeNanos - mLastFrameNs) * 1e-9f;
        mLastFrameNs = frameTimeNanos;
        if (dt <= 0f || dt > 0.05f) {
            dt = 1f / 90f; // nominal 90 Hz step
        }

        boolean keepRunning = false;

        // Unlock spring (critically damped iOS feel: stiffness=380, damping=39)
        if (mGestureMode != MODE_SWIPE_UNLOCK) {
            Core.lockSpring(mUnlockSpring, mUnlockTarget, 380f, 39f, dt);
            // Content is gone by here; waiting for the spring to settle would delay the PIN prompt.
            if (mUnlockDismissing && mUnlockSpring[0] > mUnlockTarget * 0.8f) {
                mUnlockDismissing = false;
                mHost.onUnlockRequested(null);
            }
            if (Math.abs(mUnlockSpring[0] - mUnlockTarget) > 0.8f || Math.abs(mUnlockSpring[1]) > 8f) {
                keepRunning = true;
            } else {
                mUnlockSpring[0] = mUnlockTarget;
                mUnlockSpring[1] = 0f;
            }
        }

        // Torch button press spring
        Core.lockSpring(mTorchScaleSpring, mTorchScaleTarget, 520f, 34f, dt);
        if (Math.abs(mTorchScaleSpring[0] - mTorchScaleTarget) > 0.002f || Math.abs(mTorchScaleSpring[1]) > 0.01f) {
            keepRunning = true;
        } else {
            mTorchScaleSpring[0] = mTorchScaleTarget;
            mTorchScaleSpring[1] = 0f;
        }

        // Camera button press spring
        Core.lockSpring(mCameraScaleSpring, mCameraScaleTarget, 520f, 34f, dt);
        if (Math.abs(mCameraScaleSpring[0] - mCameraScaleTarget) > 0.002f || Math.abs(mCameraScaleSpring[1]) > 0.01f) {
            keepRunning = true;
        } else {
            mCameraScaleSpring[0] = mCameraScaleTarget;
            mCameraScaleSpring[1] = 0f;
        }

        for (Stack s : mStacks) {
            if (s.fan[0] == s.target && s.fan[1] == 0f) continue;
            Core.lockSpring(s.fan, s.target, 260f, 25f, dt);
            if (Math.abs(s.fan[0] - s.target) > 0.002f || Math.abs(s.fan[1]) > 0.02f) {
                keepRunning = true;
            } else {
                s.fan[0] = s.target;
                s.fan[1] = 0f;
            }
        }

        // Notification Center: slightly under-damped, so the cards settle with a small physical bounce
        if (mGestureMode != MODE_NC) {
            Core.lockSpring(mNc, mNcTarget, 260f, 25f, dt);
            if (Math.abs(mNc[0] - mNcTarget) > 0.001f || Math.abs(mNc[1]) > 0.01f) {
                keepRunning = true;
            } else {
                mNc[0] = mNcTarget;
                mNc[1] = 0f;
            }
            float max = maxScroll();
            if (mScroll[0] != 0f || mScroll[1] != 0f) {
                Core.nativeScrollStep(mScroll, max, dt); // in place: no per-frame array
                final float[] s = mScroll;
                float edge = Math.max(0f, Math.min(max, s[0]));
                if (Math.abs(s[1]) > 8f || Math.abs(s[0] - edge) > 0.5f) {
                    keepRunning = true;
                } else {
                    mScroll[0] = edge;
                    mScroll[1] = 0f;
                }
            }
        }

        // Notification card horizontal springs
        for (int i = 0; i < mNotifs.size(); i++) {
            if (mGestureMode == MODE_CARD && mActiveCardIndex == i && mDraggingCardHoriz) continue;
            float target = mCardSwipeTarget[i];
            mSpringTmp[0] = mCardSwipeX[i];
            mSpringTmp[1] = mCardSwipeVel[i];
            Core.lockSpring(mSpringTmp, target, 400f, 36f, dt);
            mCardSwipeX[i] = mSpringTmp[0];
            mCardSwipeVel[i] = mSpringTmp[1];
            boolean gone = target != 0f && Math.abs(mCardSwipeX[i]) > mWidth * 0.9f;
            if (!gone && (Math.abs(mCardSwipeX[i] - target) > 1.2f || Math.abs(mCardSwipeVel[i]) > 10f)) {
                keepRunning = true;
            } else {
                mCardSwipeX[i] = target;
                mCardSwipeVel[i] = 0f;
                if (target != 0f) {
                    clearCards(dismissable(i));
                    keepRunning = true;
                    break;
                }
            }
        }

        // Cards and headers travelling to their new slots after the list changed
        for (Stack s : mStacks) {
            if (s.shift[0] == 0f && s.shift[1] == 0f) continue;
            Core.lockSpring(s.shift, 0f, 230f, 25f, dt);
            if (Math.abs(s.shift[0]) > 0.4f || Math.abs(s.shift[1]) > 6f) keepRunning = true;
            else s.shift[0] = s.shift[1] = 0f;
        }
        for (int i = 0; i < mNotifs.size(); i++) {
            if (mShift[i] == 0f && mShiftVel[i] == 0f && mEnter[i] == 1f) continue;
            mSpringTmp[0] = mShift[i];
            mSpringTmp[1] = mShiftVel[i];
            Core.lockSpring(mSpringTmp, 0f, 230f, 25f, dt);
            mShift[i] = mSpringTmp[0];
            mShiftVel[i] = mSpringTmp[1];
            mEnter[i] = Math.min(1f, mEnter[i] + dt * 5f);
            if (Math.abs(mShift[i]) > 0.4f || Math.abs(mShiftVel[i]) > 6f || mEnter[i] < 1f) keepRunning = true;
            else mShift[i] = mShiftVel[i] = 0f;
        }

        invalidate();
        if (keepRunning) {
            Choreographer.getInstance().postFrameCallback(this);
        } else {
            mAnimating = false;
        }
    }
}
