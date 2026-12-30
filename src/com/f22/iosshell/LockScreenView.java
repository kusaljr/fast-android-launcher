package com.f22.iosshell;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.media.session.MediaController;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.Choreographer;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class LockScreenView extends ViewGroup implements Choreographer.FrameCallback {
    interface Host {
        void onUnlockRequested(ShellNotifications.NotifItem notifToOpen);
        void onToggleTorch();
        void onLaunchCamera();
        void onEdgeSwipeEnded();
        /** The player's card was tapped. */
        void onOpenPlayer(MediaController player);
        /** A gesture that began at the top right. False on ACTION_DOWN declines it. */
        boolean onControlCenterTouch(MotionEvent event);
    }

    private static final int MAX_CARDS = ShellNotifications.MAX_ITEMS;
    /** How much of the cards behind the front one shows, dp. */
    private static final float PEEK = 7f;
    /** Until the wallpaper has been read; laid out like {@link LockWall#v}. */
    private static final float[] DEFAULT_LOOK = {0.43f, 0f, 0f, 1f, 240f, 245f, 255f, 0.66f, 0.82f, 0.95f, 0.85f, 0.10f, 0.45f};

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
    private int mHour = 12, mMinute;
    private boolean mIs24 = true;
    private String mDateStr = "";
    private int mBatteryPct = 100;
    private boolean mCharging = false;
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
    private int mGlassPad;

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
    /** The deck is being pulled up rather than down; both open Notification Center. */
    private boolean mPullUp;
    /** Over the top of the open list while music plays: scrolled up into view, it scrolls down out of it again. */
    private boolean mPushDown;

    // What is playing: between the two buttons, under the clock in Notification Center. 0 away .. 1 there
    private final LockPlayer mPlayer;
    private final float[] mPlay = {0f, 0f};
    private float mPlayTarget;
    /** How far it is swiped aside, and where that ends: back at 0, or off the screen. */
    private final float[] mPlayX = {0f, 0f};
    private float mPlayXTarget, mPlayXBase;
    private float mPlayerHeight;
    /** Where it is drawn, from where it rests. */
    private float mPlayerDy;

    // Status bar
    private String mCarrier = "";
    private int mCellBars = -1;
    private int mWifiBars = 0;

    // Layout geometry (rebuilt only in onSizeChanged / layoutCards)
    private final Path mIconClipPath = new Path();
    private final RectF mTmpRect = new RectF();
    private final RectF mTorchRect = new RectF();
    private final RectF mCameraRect = new RectF();

    // The clock. Its outline is rebuilt (into the same paths) only when the time or height changes.
    /** Horizontal strokes are this much lighter than the stems, as in any well-cut typeface. */
    private static final float SQUASH = 0.88f;
    private static final float CLOCK_WIDTH = 0.88f; // of the screen
    private final Path mClockPath = new Path();
    private final Path mPart = new Path();
    private final Path mPartFill = new Path();
    private final float[] mClockOps = new float[512];
    private float mClockBuiltH = -1f;
    private float mClockTop, mClockCompact;
    /** Where the clock ends above the resting notifications: springs when they or the wallpaper change. */
    private final float[] mClockRest = {0f, 0f};
    private float mClockRestTarget;
    private LockWall mLook;
    private int mMaskTop, mMaskEnd;
    private Shader mClockShader, mClockRimShader;
    private final Matrix mMatrix = new Matrix();
    private final Paint mClockPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mClockRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mClockShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mClockPen = new Paint();
    private final Paint mMaskPaint = new Paint(Paint.FILTER_BITMAP_FLAG);

    // Round glass: the Home Screen's blurred wallpaper behind it when there is one
    private Bitmap mFrost;
    private final Paint mFrostPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    // Spring state (pos, vel)
    private final float[] mUnlockSpring = {0f, 0f}; // 0..mHeight (positive = dragged up)
    private float mUnlockTarget = 0f;
    private boolean mUnlockDismissing = false;

    private final float[] mTorchScaleSpring = {1f, 0f};
    private float mTorchScaleTarget = 1f;
    private final float[] mCameraScaleSpring = {1f, 0f};
    private float mCameraScaleTarget = 1f;

    // Coming back from the Camera, everything settles onto the wallpaper: 0 not there yet .. 1 at rest
    private final float[] mEntrance = {1f, 0f};
    private boolean mEntering;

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
    private static final int MODE_PLAYER = 7;
    private static final int MODE_PLAYER_SWIPE = 8;

    private int mGestureMode = MODE_NONE;
    private int mActiveCardIndex = -1;
    private float mDownX;
    private float mDownY;
    private float mLastX;
    private float mLastY;
    private boolean mDraggingCardHoriz = false;
    private VelocityTracker mVelocity;

    /** Seconds into the padlock's shake, or -1. */
    private float mRejectT = -1f;
    private float mShake;

    // Choreographer
    private boolean mAnimating = false;
    private long mLastFrameNs = 0L;

    // Pre-allocated Paints (zero allocation in onDraw)
    private final Paint mScrimPaint = new Paint();
    private final Paint mGlassFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGlassRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mCircleActivePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mHaloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGlyphPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGlyphFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mHomeBarPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

    private final TextPaint mDatePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint mWidgetTitlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint mNotifTitlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint mNotifBodyPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint mNotifTimePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint mMonogramPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint mBatteryNumPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private String mBatteryStr = "100";
    private final TextPaint mHintPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);

    private Shader mCircleFillShader;
    private Shader mCircleRimShader;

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

        setWillNotDraw(false);
        setClipChildren(false);
        mPlayer = new LockPlayer(context, this::playerChanged);
        addView(mPlayer.light);
        addView(mPlayer);
        initPaints();
        updateTimeAndDate();
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        LockLight light = mPlayer.light;
        light.layout(0, light.top(), r - l, light.top() + light.height());
        int x = Math.round(mTorchRect.right), y = playerTop();
        mPlayer.layout(x, y, r - l - x, y + Math.round(mPlayerHeight));
    }

    /** Whole pixels, for the text. */
    private int playerTop() {
        return Math.round(mTorchRect.centerY() - mPlayerHeight * 0.5f);
    }

    private void playerChanged(boolean now) {
        mPlayTarget = mPlayer.on() ? 1f : 0f;
        if (now) {
            mPlay[0] = mPlayTarget;
            mPlay[1] = 0f;
        }
        if (mPlayTarget == 1f && mPlayXTarget != 0f) { // back after it was swiped away
            mPlayXTarget = 0f;
            if (mPlay[0] < 0.05f || now) mPlayX[0] = mPlayX[1] = 0f;
        }
        retargetClock();
        if (now) mClockRest[0] = mClockRestTarget;
        startAnimation();
        invalidate();
    }

    /** The line the resting notifications stand on: with a player, out of sight below the screen. */
    private float restBottom(float play) {
        return mCardBottomLimit + (mHeight - mCardBottomLimit + mCardHeight + 2f * dp(PEEK) + mCardGap) * play;
    }

    /** Notification Center's list begins below the clock, and below the player if there is one. */
    private float listTop() {
        return mListTop + (mPlayerHeight + dp(4f)) * mPlay[0];
    }

    /** The notifications wait below the screen, for an upward swipe that does not start at its very edge. */
    private boolean raises() {
        return mPlayTarget == 1f && mNcTarget == 0f && !mNotifs.isEmpty() && mDownY < mHeight - dp(44f);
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

        mCircleActivePaint.setStyle(Paint.Style.FILL);
        mCircleActivePaint.setColor(0xECFFFFFF);

        mGlyphPaint.setStyle(Paint.Style.STROKE);
        mGlyphPaint.setStrokeCap(Paint.Cap.ROUND);
        mGlyphPaint.setStrokeJoin(Paint.Join.ROUND);

        mGlyphFillPaint.setStyle(Paint.Style.FILL);

        mHomeBarPaint.setStyle(Paint.Style.FILL);
        mHomeBarPaint.setColor(0xD2FFFFFF);

        mDatePaint.setTypeface(sansMed);
        mDatePaint.setColor(0xEBFFFFFF);
        mDatePaint.setTextSize(sp(19f));
        mDatePaint.setTextAlign(Paint.Align.CENTER);
        mDatePaint.setLetterSpacing(0.01f);

        mClockPen.setStyle(Paint.Style.STROKE);
        mClockPen.setStrokeJoin(Paint.Join.MITER);
        mClockRimPaint.setStyle(Paint.Style.STROKE);
        mClockRimPaint.setStrokeWidth(dp(1.15f));
        mClockShadowPaint.setStyle(Paint.Style.STROKE);
        mClockShadowPaint.setStrokeWidth(dp(3f));
        mMaskPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));

        mWidgetTitlePaint.setTypeface(sansBold);
        mWidgetTitlePaint.setColor(0xF2FFFFFF);
        mWidgetTitlePaint.setTextSize(sp(13f));
        mWidgetTitlePaint.setFontFeatureSettings("tnum");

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
        mIs24 = android.text.format.DateFormat.is24HourFormat(getContext());
        int h = cal.get(Calendar.HOUR_OF_DAY);
        mHour = mIs24 ? h : h % 12 == 0 ? 12 : h % 12;
        mMinute = cal.get(Calendar.MINUTE);
        mClockBuiltH = -1f;
        mDateStr = Core.formatDateNow(); // "Tuesday, Dec 29 · १४ पुष"
        prepareText();
        mPlayer.check(false); // paused for too long by now?
        invalidate();
    }

    void updateBattery(int pct, boolean charging) {
        mBatteryPct = Math.max(0, Math.min(100, pct));
        mBatteryStr = String.valueOf(mBatteryPct);
        mCharging = charging;
        invalidate();
    }

    /** Re-reads the wallpaper if it is not the one we already know. */
    void refreshLook() {
        if (mWidth <= 0 || mHeight <= 0) return;
        float margin = (1f - CLOCK_WIDTH) * 0.5f;
        LockWall.load(getContext(), mWidth, mHeight, mClockTop / mHeight, margin, 1f - margin, this::setLook);
    }

    private void setLook(LockWall look) {
        setFrost(look.frost);
        if (look == mLook && mClockShader != null) return;
        mLook = look;
        mPlayer.light.look(look);
        mPlayer.tint(glass(look.v, 1f));
        float[] v = look.v;
        mMaskTop = Math.round(v[LockWall.MASK_TOP] * mHeight);
        mMaskEnd = Math.round(v[LockWall.MASK_END] * mHeight);
        buildClockPaints();
        retargetClock();
        invalidate();
    }

    private void setFrost(Bitmap b) {
        if (b == mFrost) return;
        mFrost = b;
        if (b != null) {
            BitmapShader s = new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            mMatrix.setScale((float) mWidth / b.getWidth(), (float) mHeight / b.getHeight());
            s.setLocalMatrix(mMatrix);
            mFrostPaint.setShader(s);
        }
        invalidate();
    }

    private static int glass(float[] v, float alpha) {
        return Color.argb(Math.round(255f * alpha), Math.round(v[LockWall.TINT]),
                Math.round(v[LockWall.TINT + 1]), Math.round(v[LockWall.TINT + 2]));
    }

    /** Unit gradients, stretched over the clock by a matrix whenever its height changes. */
    private void buildClockPaints() {
        float[] v = mLook != null ? mLook.v : DEFAULT_LOOK;
        float foot = v[LockWall.GLASS + 2];
        mClockShader = new LinearGradient(0f, 0f, 0f, 1f,
                new int[]{glass(v, v[LockWall.GLASS]), glass(v, v[LockWall.GLASS + 1]), glass(v, foot), glass(v, foot * 0.92f), glass(v, foot * 0.66f)},
                new float[]{0f, 0.42f, 0.70f, 0.84f, 1f}, Shader.TileMode.CLAMP);
        int rim = Math.round(255f * v[LockWall.RIM]);
        mClockRimShader = new LinearGradient(0f, 0f, 1f, 1f,
                new int[]{Color.argb(rim, 255, 255, 255), Color.argb(Math.round(rim * 0.35f), 255, 255, 255),
                        Color.argb(Math.round(rim * 0.55f), 255, 255, 255), Color.argb(Math.round(rim * 0.2f), 255, 255, 255)},
                new float[]{0f, 0.4f, 0.7f, 1f}, Shader.TileMode.CLAMP);
        mClockPaint.setShader(mClockShader);
        mClockRimPaint.setShader(mClockRimShader);
        mClockBuiltH = -1f; // the gradients need their matrices
    }

    /** Lets the clock spring to the height that the wallpaper and the notifications now leave it. */
    private void retargetClock() {
        if (mHeight <= 0) return;
        layoutCards();
        float full = (mLook != null ? mLook.v : DEFAULT_LOOK)[LockWall.BOTTOM] * mHeight;
        mClockRestTarget = Core.nativeClockBottom(mNotifs.size(), full, mClockCompact,
                restBottom(mPlayTarget), mCardHeight, mCardGap, dp(PEEK), 0f);
        if (mClockRest[0] == 0f || !isShown()) {
            mClockRest[0] = mClockRestTarget;
            mClockRest[1] = 0f;
        } else {
            startAnimation();
        }
    }

    /** Rebuilds the digits' outline for a clock ending at {@code bottom}. No Java allocation. */
    private void buildClock(float bottom) {
        float h = Math.round(bottom - mClockTop);
        if (h == mClockBuiltH) return;
        mClockBuiltH = h;
        final float[] a = mClockOps;
        int n = Core.nativeClock(mHour, mMinute, mIs24 ? 1 : 0, mWidth * CLOCK_WIDTH, h / SQUASH, a);
        mClockPen.setStrokeWidth(a[0]);
        mClockPath.rewind();
        mPart.rewind();
        boolean stroked = false;
        for (int i = 1; i < n; ) {
            switch ((int) a[i]) {
                case 0: mPart.moveTo(a[i + 1], a[i + 2]); i += 3; break;
                case 1: mPart.lineTo(a[i + 1], a[i + 2]); i += 3; break;
                case 2: mPart.cubicTo(a[i + 1], a[i + 2], a[i + 3], a[i + 4], a[i + 5], a[i + 6]); i += 7; break;
                case 3: mPart.close(); i++; break;
                case 4: // round once squashed
                    mPart.addOval(a[i + 1] - a[i + 3], a[i + 2] - a[i + 3] / SQUASH,
                            a[i + 1] + a[i + 3], a[i + 2] + a[i + 3] / SQUASH, Path.Direction.CW);
                    i += 4;
                    break;
                default:
                    addPart(stroked);
                    stroked = a[i++] == 5f;
                    break;
            }
        }
        addPart(stroked);
        mMatrix.setScale(1f, SQUASH);
        mMatrix.postTranslate(mWidth * 0.5f, mClockTop);
        mClockPath.transform(mMatrix);

        mMatrix.setScale(mWidth, h);
        mMatrix.postTranslate(0f, mClockTop);
        mClockShader.setLocalMatrix(mMatrix);
        mClockRimShader.setLocalMatrix(mMatrix);
    }

    /** Merged rather than appended, so the rim follows the digit and not the strokes it is made of. */
    private void addPart(boolean stroked) {
        if (mPart.isEmpty()) return;
        Path p = mPart;
        if (stroked) {
            mPartFill.rewind();
            mClockPen.getFillPath(mPart, mPartFill);
            p = mPartFill;
        }
        if (!mClockPath.op(p, Path.Op.UNION)) mClockPath.addPath(p);
        mPart.rewind();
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
        retargetClock();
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
            m.put(mNotifs.get(i).key, new float[]{cardTop(i), mShiftVel[i], Math.max(mLayout[i * 3 + 2] * mEnter[i], reveal(i)),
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
        mNotifs.sort((x, y) -> Long.compare(y.postTime, x.postTime)); // another app may lead now
        regroup();
        restoreCards(before);
        for (int i = 0; i < mNotifs.size(); i++) { // e.g. the ongoing one left of a cleared stack
            if (mCardSwipeTarget[i] == 0f) continue;
            boolean front = stackOf(i).start == i;
            if (front && dismissable(i).isEmpty()) mCardSwipeTarget[i] = 0f;
        }
        prepareText();
        retargetClock();
    }

    /** The card that fronts the resting deck once the present one is gone: the newest left, of any app. */
    private int nextUp() {
        int other = mStacks.get(0).count;
        if (other == 1 || other >= mNotifs.size()) return 1;
        return mNotifs.get(1).postTime >= mNotifs.get(other).postTime ? 1 : other;
    }

    /** How far card i is uncovered by the front of the resting deck being swiped off it. */
    private float reveal(int i) {
        return i > 0 && mNc[0] < 0.01f && mCardSwipeX[0] != 0f && i == nextUp() ? Math.min(1f, Math.abs(mCardSwipeX[0]) / (mWidth * 0.3f)) : 0f;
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
            float more = i == 0 && mNotifs.size() > 1 ? dp(60f) : i == stackOf(i).start && stackOf(i).count > 1 ? dp(28f) : 0f;
            mBodies[i] = TextUtils.ellipsize(it.text.isEmpty() ? it.appName : it.text, mNotifBodyPaint,
                    Math.max(20f, textW - more), TextUtils.TruncateAt.END);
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
        mListEnd = Core.nativeLayoutCards(mLayoutIn, mStacks.size(), mNc[0], mScroll[0],
                restBottom(mPlay[0]), listTop(), mCardHeight, mCardGap, dp(PEEK), dp(30f), mLayout);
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

    /** The finger was not recognised: the padlock shakes its head. */
    void reject() {
        mRejectT = 0f;
        startAnimation();
    }

    /** About to be uncovered by the Camera: stay off the wallpaper until {@link #enter}. */
    void prepareEntrance() {
        mEntering = false;
        mEntrance[0] = mEntrance[1] = 0f;
        applyEntrance();
    }

    void enter() {
        if (mEntrance[0] >= 1f || mEntering) return;
        mEntering = true;
        startAnimation();
    }

    private void applyEntrance() {
        float p = Math.max(0f, Math.min(1f, mEntrance[0])), scale = 1.06f - 0.06f * mEntrance[0];
        // One texture while it lasts, so overlapping glass fades as a whole.
        int layer = p < 1f ? LAYER_TYPE_HARDWARE : LAYER_TYPE_NONE;
        if (getLayerType() != layer) setLayerType(layer, null);
        setAlpha(p);
        setScaleX(scale);
        setScaleY(scale);
    }

    /** Back to the resting layout with no animation, for when we are off screen. */
    void snapToRest() {
        stopAnimation();
        mRejectT = -1f;
        mEntering = false;
        mEntrance[0] = 1f;
        mEntrance[1] = 0f;
        applyEntrance();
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
        mClockRest[0] = mClockRestTarget;
        mClockRest[1] = 0f;
        mPlay[0] = mPlayTarget;
        mPlay[1] = 0f;
        mPlayX[0] = mPlayX[1] = mPlayXTarget = 0f;
        invalidate();
    }

    void releaseResources() {
        stopAnimation();
        mPlayer.stop();
        if (mVelocity != null) {
            mVelocity.recycle();
            mVelocity = null;
        }
        mIcons.clear();
        mCardGlass = null;
        mRestNode.discardDisplayList();
        mFrost = null;
        mFrostPaint.setShader(null);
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

        // Subtle vignette so white type holds on any wallpaper; the wallpaper decides how strong
        mScrimPaint.setShader(new LinearGradient(
                0f, 0f, 0f, mHeight,
                new int[]{0x78060912, 0x3C060912, 0x10060912, 0x38060912, 0x80060912},
                new float[]{0f, 0.22f, 0.48f, 0.78f, 1f},
                Shader.TileMode.CLAMP));

        // Padlock, date, then the clock right under it
        mLockCenterY = top + dp(18f);
        mDateBaselineY = top + dp(53f);
        mClockTop = top + dp(67f);
        mClockCompact = mClockTop + dp(120f);

        // Bottom controls
        mCircleRadius = dp(28f);
        float btnCenterY = mHeight - bot - dp(58f);
        float btnMarginX = dp(64f);
        mTorchRect.set(
                btnMarginX - mCircleRadius, btnCenterY - mCircleRadius,
                btnMarginX + mCircleRadius, btnCenterY + mCircleRadius);
        mCameraRect.set(
                mWidth - btnMarginX - mCircleRadius, btnCenterY - mCircleRadius,
                mWidth - btnMarginX + mCircleRadius, btnCenterY + mCircleRadius);

        mCircleFillShader = new LinearGradient(
                0f, -mCircleRadius, 0f, mCircleRadius,
                0x38FFFFFF, 0x1EFFFFFF, Shader.TileMode.CLAMP);
        mCircleRimShader = new LinearGradient(
                -mCircleRadius, -mCircleRadius, mCircleRadius, mCircleRadius,
                new int[]{0xA6FFFFFF, 0x26FFFFFF, 0x62FFFFFF},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);

        mHaloPaint.setShader(new RadialGradient(
                0f, 0f, mCircleRadius * 1.9f,
                new int[]{0x66FFFFFF, 0x22FFFFFF, 0x00FFFFFF},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));

        mHomeBarY = mHeight - Math.max(bot * 0.45f, dp(10f));

        // Notifications rest above the torch and camera buttons
        mCardPadH = dp(16f);
        mCardGap = dp(9f);
        mCardHeight = dp(68f);
        mCardRadius = dp(23f);
        mIconSize = dp(34f);
        mCardBottomLimit = btnCenterY - mCircleRadius - dp(20f);

        mListTop = mClockCompact + dp(22f);
        mCardRect.set(0f, 0f, mWidth - 2f * mCardPadH, mCardHeight);
        mPlayerHeight = dp(LockPlayer.HEIGHT);
        mCardGlass = renderGlass(mCardHeight);
        requestLayout();
        prepareText();
        buildClockPaints();
        mClockRest[0] = 0f; // no animation from another layout
        retargetClock();
        mLook = null;
        refreshLook();
    }

    /**
     * What lies on the blurred wallpaper of a card this high: a tint, light caught inside the edge, a glint
     * where it faces the light, and a soft shadow around it. No outline: glass has an edge, not a border.
     */
    private Bitmap renderGlass(float height) {
        mGlassPad = (int) Math.ceil(dp(14f));
        Bitmap out = Bitmap.createBitmap((int) Math.ceil(mCardRect.right) + 2 * mGlassPad,
                (int) Math.ceil(height) + 2 * mGlassPad, Bitmap.Config.ARGB_8888);
        RectF card = new RectF(0f, 0f, mCardRect.right, height);
        Canvas c = new Canvas(out);
        c.translate(mGlassPad, mGlassPad);
        Path path = new Path();
        path.addRoundRect(card, mCardRadius, mCardRadius, Path.Direction.CW);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        int save = c.save();
        c.clipOutPath(path);
        p.setColor(0x38000000);
        p.setMaskFilter(new BlurMaskFilter(dp(8f), BlurMaskFilter.Blur.NORMAL));
        c.translate(0f, dp(3f));
        c.drawPath(path, p);
        c.restoreToCount(save);
        p.setMaskFilter(null);

        p.setColor(0xFF000000);
        p.setShader(new LinearGradient(0f, 0f, 0f, height, 0x2EFFFFFF, 0x14FFFFFF, Shader.TileMode.CLAMP));
        c.drawPath(path, p);

        c.save();
        c.clipPath(path);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(dp(5f));
        p.setMaskFilter(new BlurMaskFilter(dp(4f), BlurMaskFilter.Blur.NORMAL));
        p.setShader(new LinearGradient(0f, 0f, 0f, height,
                new int[]{0x4CFFFFFF, 0x12FFFFFF, 0x26FFFFFF}, new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        c.drawPath(path, p);
        c.restore();

        p.setMaskFilter(new BlurMaskFilter(dp(0.5f), BlurMaskFilter.Blur.NORMAL));
        p.setStrokeWidth(dp(0.7f));
        p.setShader(new LinearGradient(0f, 0f, mCardRect.right, height * 2f,
                new int[]{0x66FFFFFF, 0x0CFFFFFF, 0x0CFFFFFF, 0x3CFFFFFF}, new float[]{0f, 0.4f, 0.65f, 1f}, Shader.TileMode.CLAMP));
        RectF in = new RectF(card);
        in.inset(dp(0.6f), dp(0.6f));
        c.drawRoundRect(in, mCardRadius - dp(0.6f), mCardRadius - dp(0.6f), p);
        out.prepareToDraw();
        return out;
    }

    /**
     * All of this at rest, as one texture. The light on the ridge moves in front of it on every frame, and
     * the clock's outlines and the glass are far too much to rasterise again for that.
     */
    private final RenderNode mRestNode = new RenderNode("lock-rest");

    @Override
    protected void onDraw(Canvas canvas) {
        if (mWidth <= 0 || mHeight <= 0) return;
        if (mAnimating || mGestureMode != MODE_NONE || mPlayTarget == 0f || !canvas.isHardwareAccelerated()) {
            if (mRestNode.hasDisplayList()) mRestNode.discardDisplayList();
            drawAll(canvas);
            return;
        }
        mRestNode.setPosition(0, 0, mWidth, mHeight);
        mRestNode.setUseCompositingLayer(true, null);
        drawAll(mRestNode.beginRecording(mWidth, mHeight));
        mRestNode.endRecording();
        canvas.drawRenderNode(mRestNode);
    }

    private void drawAll(Canvas canvas) {

        float dragProgress = mHeight > 0 ? Math.max(0f, Math.min(1f, mUnlockSpring[0] / (mHeight * 0.42f))) : 0f;
        Core.nativeSwipeChoreography(dragProgress, mChoreography);
        float contentAlpha = mChoreography[0];
        float contentScale = mChoreography[1];
        float cardParallax = mChoreography[2];
        float scrimFade = mChoreography[3];
        float controlsAlpha = mChoreography[4];

        // 1. Subtle dark vignette scrim directly over live wallpaper
        mScrimPaint.setAlpha(Math.round(255f * scrimFade * (mLook != null ? mLook.v : DEFAULT_LOOK)[LockWall.SCRIM]));
        canvas.drawRect(0f, 0f, mWidth, mHeight, mScrimPaint);
        float nc = Math.max(0f, Math.min(1f, mNc[0]));
        if (nc > 0f) canvas.drawColor(Color.argb(Math.round(92f * nc), 6, 9, 18));
        drawStatusBar(canvas);

        // 2. Padlock, date and clock (translate & softly scale on swipe up)
        float dragOffsetY = -mUnlockSpring[0];
        float heroY = dragOffsetY * 0.55f - mScroll[0];
        int heroSave = canvas.save();
        canvas.translate(0f, heroY);
        canvas.scale(contentScale, contentScale, mWidth * 0.5f, mClockTop);
        drawPadlock(canvas, mWidth * 0.5f + (mRejectT >= 0f ? mShake * dp(9f) : 0f), mLockCenterY, dragProgress, Math.round(255f * contentAlpha));

        // Dual-pass crisp shadow (zero Skia blur cache -> steady 90 Hz during scale!)
        mDatePaint.setColor(Color.argb(Math.round(72f * contentAlpha), 0, 0, 0));
        canvas.drawText(mDateStr, mWidth * 0.5f, mDateBaselineY + dp(1.2f), mDatePaint);
        mDatePaint.setColor(Color.argb(Math.round(242f * contentAlpha), 255, 255, 255));
        canvas.drawText(mDateStr, mWidth * 0.5f, mDateBaselineY, mDatePaint);
        canvas.restoreToCount(heroSave);
        drawClock(canvas, heroY, contentScale, contentAlpha, nc);

        placePlayer(dragOffsetY * (0.72f + cardParallax), contentAlpha, nc);

        // 3. Live Stacked Liquid Glass Notification Cards
        if (!mNotifs.isEmpty()) {
            int cardsSave = canvas.save();
            canvas.translate(0f, dragOffsetY * (0.72f + cardParallax));
            drawNotifications(canvas, contentAlpha);
            canvas.restoreToCount(cardsSave);
        } else if (nc > 0.02f) {
            mHintPaint.setAlpha(Math.round(190f * nc));
            canvas.drawText("No Notifications", mWidth * 0.5f, listTop() + dp(40f) * nc, mHintPaint);
        }

        // 4. The bottom Flashlight & Camera Circular Liquid Glass Buttons
        int ctrlSave = canvas.save();
        canvas.translate(0f, dragOffsetY * 0.25f + mNc[0] * dp(150f)); // slides off under the list
        drawTorchButton(canvas, controlsAlpha);
        drawCameraButton(canvas, controlsAlpha);

        // Subtle swipe hint when resting with few notifications
        if (dragProgress < 0.08f && nc == 0f && mNotifs.isEmpty() && mPlay[0] < 0.5f) {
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

    /**
     * The glass clock, behind whatever the wallpaper shows in front of it. Only the band that the
     * subject reaches into needs an offscreen layer, and the subject stays put while the clock moves.
     */
    private void drawClock(Canvas canvas, float dy, float scale, float alpha, float nc) {
        if (alpha <= 0.01f) return;
        // The resting height is on its spring already; Notification Center only blends towards compact.
        float bottom = Core.nativeClockBottom(0, mClockRest[0], mClockCompact,
                mCardBottomLimit, mCardHeight, mCardGap, dp(PEEK), nc);
        buildClock(bottom);
        float end = bottom + dy + dp(4f);
        boolean depth = mLook != null && mLook.mask != null && end > mMaskTop;
        int save = canvas.save();
        if (depth) canvas.clipRect(0, 0, mWidth, mMaskTop);
        paintClock(canvas, dy, scale, alpha);
        canvas.restoreToCount(save);
        if (!depth) return;
        save = canvas.saveLayer(0f, mMaskTop, mWidth, Math.min(end, mHeight), null);
        canvas.save();
        paintClock(canvas, dy, scale, alpha);
        canvas.restore();
        mTmpRect.set(0f, mMaskTop, mWidth, mMaskEnd);
        canvas.drawBitmap(mLook.mask, null, mTmpRect, mMaskPaint);
        // A spring may carry the clock a little past the mask: solid subject from there on.
        if (end > mMaskEnd) canvas.drawRect(0f, mMaskEnd, mWidth, end, mMaskPaint);
        canvas.restoreToCount(save);
    }

    private void paintClock(Canvas canvas, float dy, float scale, float alpha) {
        canvas.translate(0f, dy);
        canvas.scale(scale, scale, mWidth * 0.5f, mClockTop);
        float shadow = (mLook != null ? mLook.v : DEFAULT_LOOK)[LockWall.SHADOW];
        mClockShadowPaint.setColor(Color.argb(Math.round(255f * shadow * alpha), 0, 0, 0));
        canvas.drawPath(mClockPath, mClockShadowPaint);
        int a = Math.round(255f * alpha);
        mClockPaint.setAlpha(a);
        canvas.drawPath(mClockPath, mClockPaint);
        mClockRimPaint.setAlpha(a);
        canvas.drawPath(mClockPath, mClockRimPaint);
    }

    /** Round Liquid Glass at (cx, cy): frosted wallpaper, a veil that keeps glyphs legible, body and rim. */
    private void drawDisc(Canvas canvas, float cx, float cy, float r, float alpha) {
        int a = Math.round(255f * alpha);
        if (mFrost != null) {
            mFrostPaint.setAlpha(a);
            canvas.drawCircle(cx, cy, r, mFrostPaint);
        }
        float veil = 0.06f + 0.34f * (mLook != null ? mLook.v : DEFAULT_LOOK)[LockWall.SCRIM];
        mGlyphFillPaint.setColor(Color.argb(Math.round(veil * a), 10, 14, 20));
        canvas.drawCircle(cx, cy, r, mGlyphFillPaint);
        mGlassFillPaint.setShader(mCircleFillShader);
        mGlassFillPaint.setAlpha(a);
        mGlassRimPaint.setShader(mCircleRimShader);
        mGlassRimPaint.setAlpha(a);
        int save = canvas.save();
        canvas.translate(cx, cy);
        canvas.scale(r / mCircleRadius, r / mCircleRadius);
        canvas.drawCircle(0f, 0f, mCircleRadius, mGlassFillPaint);
        canvas.drawCircle(0f, 0f, mCircleRadius - mGlassRimPaint.getStrokeWidth() * 0.5f, mGlassRimPaint);
        canvas.restoreToCount(save);
    }

    /** Visibility of a card that lies `depth` deep in a pile. */
    private static float pileAlpha(int depth) {
        return depth == 0 ? 1f : depth == 1 ? 0.8f : depth == 2 ? 0.55f : 0f;
    }

    /**
     * Glass is see-through, so of a card behind another only the part that sticks out is drawn. At rest
     * that is the edges of one deck; as Notification Center opens the same edges grow into cards.
     */
    private void drawNotifications(Canvas canvas, float alpha) {
        if (alpha <= 0.01f) return;
        layoutCards();
        float open = Math.max(0f, Math.min(1f, mNc[0] * 3f));
        for (int g = mStacks.size() - 1; g >= 0; g--) {
            Stack s = mStacks.get(g);
            float stackDx = mCardSwipeX[s.start];
            float fan = Math.max(0f, Math.min(1f, s.fan[0])), fanned = Math.min(1f, fan * 3f);

            for (int i = s.start + s.count - 1; i >= s.start; i--) {
                int k = i - s.start;
                float inApp = pileAlpha(k) + (1f - pileAlpha(k)) * fanned;
                float dx = mCardSwipeX[i] + (k == 0 ? 0f : stackDx * (1f - fan) * open);
                float ca = alpha * (pileAlpha(i) + (inApp - pileAlpha(i)) * open)
                        * Math.max(0f, 1f - Math.abs(dx) / (mWidth * 0.65f));
                float y = cardTop(i), bare = reveal(i);
                if (bare > 0f) { // whichever it is, it lies right under the front card
                    y = cardTop(1);
                    ca = Math.max(ca, alpha * (0.8f + 0.2f * bare));
                }
                if (ca <= 0.01f || y > mHeight || y + mCardHeight + dp(4f) < 0f) continue;

                float content = Math.max(mLayout[i * 3 + 2], bare), piled = mLayout[(bare > 0f ? 1 : i) * 3 + 1];
                float scale = (piled + (1f - piled) * bare) * (0.92f + 0.08f * mEnter[i]);
                if (content > 0f) ca *= mEnter[i];
                int save = canvas.save();
                if (bare > 0f) {
                    float left = mCardPadH + mCardSwipeX[0], top = cardTop(0);
                    mIconClipPath.rewind();
                    mIconClipPath.addRoundRect(left, top, left + mCardRect.width(), top + mCardHeight,
                            mCardRadius, mCardRadius, Path.Direction.CW);
                    canvas.clipOutPath(mIconClipPath);
                } else if (i > 0 && (mNc[0] < 0.98f || (k > 0 && fan < 0.98f))) {
                    canvas.clipRect(0f, cardTop(cardBefore(i)) + mCardHeight, mWidth, mHeight);
                }
                drawCardFrost(canvas, Math.round(mCardPadH + dx), Math.round(y), scale, ca);
                canvas.translate(Math.round(mCardPadH + dx), Math.round(y)); // whole pixels keep text and glass crisp
                canvas.scale(scale, scale, mCardRect.centerX(), mCardHeight);
                drawCard(canvas, i, ca, content, k == 0 ? s.count - 1 : 0, 1f - fan);
                canvas.restoreToCount(save);
            }
            if (fan * open > 0.01f) {
                float baseline = mLayout[MAX_CARDS * 3 + g] + s.shift[0] + dp(19f);
                mWidgetTitlePaint.setAlpha(Math.round(235f * fan * open * alpha));
                canvas.drawText(mNotifs.get(s.start).appName, mCardPadH + dp(6f), baseline, mWidgetTitlePaint);
                mNotifTimePaint.setAlpha(Math.round(220f * fan * open * alpha));
                canvas.drawText("Show less", mWidth - mCardPadH - dp(6f), baseline, mNotifTimePaint);
            }
        }
    }

    /** The player goes where Notification Center puts it: from between the buttons to right under the clock. */
    private void placePlayer(float dy, float alpha, float nc) {
        float p = mPlay[0], in = mPlayXTarget != 0f ? 1f : p;
        float a = alpha * (mPlayXTarget != 0f ? 1f : Math.max(0f, Math.min(1f, p)));
        mPlayer.light.show(a * Math.max(0f, 1f - 2.5f * nc) * Math.max(0f, 1f - 2f * Math.abs(mPlayX[0]) / mWidth));
        // Swiped away it leaves sideways only; there is a button on either side, so it is soon gone.
        float aside = Math.round(mPlayX[0]);
        a *= Math.max(0f, 1f - 2.2f * Math.abs(aside) / mWidth);
        float up = mClockCompact + dp(12f) - playerTop() - mScroll[0];
        mPlayerDy = Math.round(dy + (1f - in) * dp(24f) + up * mNc[0]);
        mPlayer.place(aside, mPlayerDy, 0.94f + 0.06f * in, a);
    }

    private int playerAt(float x, float y) {
        x -= mPlayer.getLeft();
        y -= playerTop() + mPlayerDy;
        if (mPlayTarget == 0f || mPlay[0] < 0.6f || x < 0f || x > mPlayer.getWidth() || y < 0f || y > mPlayerHeight) return LockPlayer.NONE;
        return mPlayer.press(x, y);
    }

    /** The wallpaper seen through a card, in view coordinates so that it stays put while the card moves. */
    private void drawCardFrost(Canvas canvas, float x, float y, float scale, float ca) {
        float half = mCardRect.width() * 0.5f * scale, cx = x + mCardRect.centerX(), radius = mCardRadius * scale;
        mTmpRect.set(cx - half, y + mCardHeight * (1f - scale), cx + half, y + mCardHeight);
        drawFrost(canvas, radius, ca);
    }

    /** In mTmpRect. */
    private void drawFrost(Canvas canvas, float radius, float ca) {
        if (mFrost != null) {
            mFrostPaint.setAlpha(Math.round(255f * ca));
            canvas.drawRoundRect(mTmpRect, radius, radius, mFrostPaint);
        }
        mGlyphFillPaint.setColor(Color.argb(Math.round((mFrost != null ? 74f : 150f) * ca), 14, 19, 30));
        canvas.drawRoundRect(mTmpRect, radius, radius, mGlyphFillPaint);
    }

    /** The card drawn directly in front of card i: the lowest one visible of those before it. */
    private int cardBefore(int i) {
        Stack s = stackOf(i - 1);
        return s.fan[0] > 0.01f ? i - 1 : Math.min(i - 1, s.start + 2);
    }

    private void drawCard(Canvas canvas, int i, float ca, float content, int more, float moreAlpha) {
        ShellNotifications.NotifItem item = mNotifs.get(i);
        int cAlpha = Math.round(255f * ca);

        mBitmapPaint.setAlpha(cAlpha);
        canvas.drawBitmap(mCardGlass, -mGlassPad, -mGlassPad, mBitmapPaint);
        if (content <= 0.01f) return;
        ca *= content;
        cAlpha = Math.round(255f * ca);
        mBitmapPaint.setAlpha(cAlpha);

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
        if (i == 0 && mNc[0] < 0.5f) { // the front of the deck counts everything behind it
            more = mNotifs.size() - 1;
            moreAlpha = 1f - 2f * Math.max(0f, mNc[0]);
        } else if (i == 0) {
            moreAlpha *= Math.min(1f, 2f * mNc[0] - 1f);
        }
        if (more > 0 && moreAlpha > 0.01f) {
            mNotifTimePaint.setAlpha(Math.round(215f * ca * moreAlpha));
            canvas.drawText(i == 0 && mNc[0] < 0.5f ? "+" + more + " more" : "+" + more, mCardRect.right - dp(14f), cy + dp(13.5f), mNotifTimePaint);
        }
    }

    private void drawTorchButton(Canvas canvas, float alpha) {
        if (alpha <= 0.01f) return;
        float cx = mTorchRect.centerX();
        float cy = mTorchRect.centerY();
        float scale = mTorchScaleSpring[0];
        int a = Math.round(255f * alpha);

        if (!mTorchOn) drawDisc(canvas, cx, cy, mCircleRadius * scale, alpha);
        int save = canvas.save();
        canvas.translate(cx, cy);
        canvas.scale(scale, scale);

        if (mTorchOn) {
            mHaloPaint.setAlpha(Math.round(220f * alpha));
            canvas.drawCircle(0f, 0f, mCircleRadius * 1.9f, mHaloPaint);
            mCircleActivePaint.setAlpha(Math.round(238f * alpha));
            canvas.drawCircle(0f, 0f, mCircleRadius, mCircleActivePaint);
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

        drawDisc(canvas, cx, cy, mCircleRadius * scale, alpha);
        int save = canvas.save();
        canvas.translate(cx, cy);
        canvas.scale(scale, scale);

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
                if (playerAt(x, y) != LockPlayer.NONE) {
                    mGestureMode = MODE_PLAYER;
                    return true;
                }
                if (!mNcWasOpen && mPlay[0] > 0.6f && mPlayTarget == 1f && mPlayer.grab(x, y)) {
                    mGestureMode = MODE_PLAYER;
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
                    } else if (!mDraggingCardHoriz && Math.abs(dyTotal) > mTouchSlop
                            && (mNcWasOpen || dyTotal > 0f || mNotifs.size() > 1)) {
                        // A deck opens whichever way it is pulled; a lone card has nothing to open.
                        mActiveCardIndex = -1;
                        beginNc(y);
                        mPullUp = !mNcWasOpen && dyTotal < 0f;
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
                if (mGestureMode == MODE_PLAYER) {
                    if (mPlayer.seeking()) {
                        mPlayer.drag(dxTotal);
                        return true;
                    }
                    if (Math.hypot(dxTotal, dyTotal) <= mTouchSlop) return true;
                    boolean up = Math.abs(dyTotal) > Math.abs(dxTotal);
                    if (!up && mPlayer.scrub()) return true;
                    mPlayer.release(false); // not a tap: a swipe like any other
                    if (up && mNcWasOpen) {
                        beginNc(y);
                    } else if (up) {
                        mGestureMode = MODE_SWIPE_UNLOCK;
                    } else {
                        mGestureMode = MODE_PLAYER_SWIPE;
                        mPlayXBase = mPlayX[0] - dxTotal; // from here on, so without a jump
                    }
                }
                if (mGestureMode == MODE_PLAYER_SWIPE) {
                    mPlayX[0] = mPlayXBase + dxTotal;
                    mPlayX[1] = 0f;
                    invalidate();
                    return true;
                }
                if (mGestureMode == MODE_SWIPE_UNLOCK && dyTotal < 0f && mUnlockSpring[0] < 1f && raises()) {
                    if (dyTotal > -mTouchSlop) return true;
                    beginNc(y);
                    mPullUp = true;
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
                        if (mNcTarget == 0f ? mNotifs.size() > 1 : s.count > 1 && s.target == 0f) {
                            // The deck parts into apps; one app's cards go straight to the list.
                            if (mNcTarget == 1f || mStacks.size() == 1) s.target = 1f;
                            setNcTarget(true);
                            startAnimation();
                        } else {
                            mHost.onUnlockRequested(item);
                        }
                    }
                } else if (mGestureMode == MODE_PLAYER) {
                    if (!cancelled) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    if (!cancelled && mPlayer.onBody()) mHost.onOpenPlayer(mPlayer.controller());
                    mPlayer.release(!cancelled);
                } else if (mGestureMode == MODE_PLAYER_SWIPE) {
                    mPlayX[1] = vx;
                    // Far enough, or thrown; not when the finger was already on its way back.
                    boolean out = vx * mPlayX[0] > -300f * Math.abs(mPlayX[0])
                            && (Math.abs(mPlayX[0]) > mWidth * 0.28f || vx * mPlayX[0] > 1300f * Math.abs(mPlayX[0]));
                    if (!cancelled && out && mPlayX[0] != 0f) {
                        mPlayXTarget = Math.signum(mPlayX[0]) * mWidth * 1.15f;
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        mPlayer.dismiss(); // the music plays on
                    }
                    startAnimation();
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
        if (!mNcWasOpen) {
            if (mNotifs.isEmpty()) return -1;
            float peeks = dp(PEEK) * Math.min(2, mNotifs.size() - 1);
            return y >= cardTop(0) && y <= cardTop(0) + mCardHeight + peeks ? 0 : -1;
        }
        for (int g = 0; g < mStacks.size(); g++) {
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
        mPullUp = mPushDown = false;
        mDragY0 = y;
        mScrollBase = mScroll[0];
        mNc[1] = 0f;
        mScroll[1] = 0f;
    }

    /** Closed: pulling unfolds the deck. Open: drags scroll, and dragging up past the end folds it; or down, with music. */
    private void dragNc(float dy) {
        if (mNcWasOpen) {
            float max = maxScroll();
            float at = mScrollBase - dy;
            mPushDown = at < 0f && mPlayTarget == 1f;
            if (mPushDown) {
                mScroll[0] = 0f;
                mNc[0] = Math.max(0f, 1f + at / (mHeight * 0.38f));
                invalidate();
                return;
            }
            mScroll[0] = at < 0f ? -Core.nativeRubber(-at, dp(110f)) : Math.min(at, max);
            mNc[0] = at > max ? Math.max(0f, 1f - (at - max) / (mHeight * 0.45f)) : 1f;
        } else {
            float p = Math.max(0f, (mPullUp ? -dy : dy) / (mHeight * 0.38f));
            mNc[0] = p > 1f ? 1f + Core.nativeRubber(p - 1f, 0.12f) : p;
        }
        invalidate();
    }

    private void releaseNc(boolean cancelled, float vy) {
        boolean open;
        if (mPullUp || mPushDown) vy = -vy;
        if (cancelled) open = mNcWasOpen;
        else if (mNcWasOpen) open = mNc[0] > 0.99f || (mNc[0] > 0.75f && vy > -900f);
        else open = (mNc[0] > 0.28f && vy > -600f) || vy > 900f;

        if (mNcWasOpen && mNc[0] > 0.99f) mScroll[1] = -vy; // fling the list
        else mNc[1] = vy / (mHeight * 0.42f);
        if (open != mNcWasOpen) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        setNcTarget(open);
        if (open && !mNcWasOpen && mStacks.size() == 1) mStacks.get(0).target = 1f;
        mGestureMode = MODE_NONE;
        startAnimation();
    }

    /**
     * What swiping this card away clears: the card, or everything in it when it fronts an app's closed
     * stack. The resting deck mixes apps, so there it is the front card alone.
     */
    private List<ShellNotifications.NotifItem> dismissable(int card) {
        Stack s = stackOf(card);
        List<ShellNotifications.NotifItem> out = new ArrayList<>();
        int n = mNcTarget == 1f && s.target == 0f ? s.count : 1;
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

        if (mEntering) {
            Core.lockSpring(mEntrance, 1f, 210f, 29f, dt); // critically damped, about 0.3 s
            if (mEntrance[0] > 0.998f) {
                mEntrance[0] = 1f;
                mEntrance[1] = 0f;
                mEntering = false;
            } else {
                keepRunning = true;
            }
            applyEntrance();
        }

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

        if (mRejectT >= 0f) {
            mRejectT += dt;
            mShake = Core.nativeShake(mRejectT);
            if (mShake <= 1f) keepRunning = true;
            else mRejectT = -1f;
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

        // The clock making room for notifications, or growing back
        if (mClockRest[0] != mClockRestTarget) {
            Core.lockSpring(mClockRest, mClockRestTarget, 230f, 27f, dt);
            if (Math.abs(mClockRest[0] - mClockRestTarget) > 0.5f || Math.abs(mClockRest[1]) > 6f) {
                keepRunning = true;
            } else {
                mClockRest[0] = mClockRestTarget;
                mClockRest[1] = 0f;
            }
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

        // The player coming or going, and the notifications with it
        if (mPlay[0] != mPlayTarget || mPlay[1] != 0f) {
            Core.lockSpring(mPlay, mPlayTarget, 230f, 25f, dt);
            if (Math.abs(mPlay[0] - mPlayTarget) > 0.002f || Math.abs(mPlay[1]) > 0.02f) {
                keepRunning = true;
            } else {
                mPlay[0] = mPlayTarget;
                mPlay[1] = 0f;
            }
        }

        if (mGestureMode != MODE_PLAYER_SWIPE && (mPlayX[0] != mPlayXTarget || mPlayX[1] != 0f)) {
            Core.lockSpring(mPlayX, mPlayXTarget, 400f, 36f, dt);
            if (Math.abs(mPlayX[0] - mPlayXTarget) > 1.2f || Math.abs(mPlayX[1]) > 10f) {
                keepRunning = true;
            } else {
                mPlayX[0] = mPlayXTarget;
                mPlayX[1] = 0f;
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
