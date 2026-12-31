package com.f22.iosshell;

import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;

import java.util.ArrayList;

/** iOS system colours for the bundled apps, resolved for the light or dark appearance. */
final class T {
    static boolean dark;
    static int bg, group, card, label, label2, label3, sep, fill, press, blue, green, red, orange, yellow, raised;
    static final int GRAY = 0xFF8E8E93;

    static void set(boolean d) {
        if (d == dark && bg != 0) return;
        dark = d;
        bg = d ? 0xFF000000 : 0xFFFFFFFF;
        group = d ? 0xFF000000 : 0xFFF2F2F7;
        card = d ? 0xFF1C1C1E : 0xFFFFFFFF;
        raised = d ? 0xFF2C2C2E : 0xFFFFFFFF;
        label = d ? 0xFFFFFFFF : 0xFF000000;
        label2 = d ? 0x99EBEBF5 : 0x993C3C43;
        label3 = d ? 0x4DEBEBF5 : 0x4D3C3C43;
        sep = d ? 0xA6545458 : 0x4A3C3C43;
        fill = d ? 0x3D767680 : 0x1F767680;
        press = d ? 0xFF3A3A3C : 0xFFD1D1D6;
        blue = d ? 0xFF0A84FF : 0xFF007AFF;
        green = d ? 0xFF30D158 : 0xFF34C759;
        red = d ? 0xFFFF453A : 0xFFFF3B30;
        orange = d ? 0xFFFF9F0A : 0xFFFF9500;
        yellow = d ? 0xFFFFD60A : 0xFFE6B400;
    }

    private T() {}
}

/** Text and small-control drawing shared by the bundled apps. Main thread only. */
final class Ui {
    static final TextPaint tp = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    static final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    static final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    static final RectF r = new RectF();
    static final Path path = new Path();
    private static final float[] radii = new float[8];
    private static Shader disc;
    private static float discR;
    static Typeface light, thin, round;

    static {
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
    }

    static void init() {
        if (light != null) return;
        light = Typeface.create(Typeface.DEFAULT, 300, false);
        thin = Typeface.create(Typeface.DEFAULT, 200, false);
        round = Typeface.create(Typeface.DEFAULT, 500, false);
    }

    /** Sets up the shared text paint: size in dp, left aligned. */
    static TextPaint font(float size, Typeface f, int color) {
        tp.setTextSize(size * U.d);
        tp.setTypeface(f);
        tp.setColor(color);
        tp.setTextAlign(Paint.Align.LEFT);
        return tp;
    }

    static TextPaint font(float size, Typeface f, int color, Paint.Align al) {
        font(size, f, color);
        tp.setTextAlign(al);
        return tp;
    }

    /** Left-aligned text with the current font, cut with an ellipsis at maxW. No allocation. */
    static void text(Canvas c, String s, float x, float y, float maxW) {
        if (s == null || s.isEmpty()) return;
        if (maxW > 0 && tp.measureText(s) > maxW) {
            int k = Math.max(0, tp.breakText(s, true, maxW - tp.measureText("\u2026"), null));
            while (k > 0 && s.charAt(k - 1) == ' ') k--;
            c.drawText(s, 0, k, x, y, tp);
            c.drawText("\u2026", x + tp.measureText(s, 0, k), y, tp);
        } else {
            c.drawText(s, x, y, tp);
        }
    }

    static int mix(int a, int b, float t) {
        t = U.clamp(t, 0, 1);
        int o = 0;
        for (int sh = 0; sh < 32; sh += 8) {
            int x = (a >>> sh) & 255, y = (b >>> sh) & 255;
            o |= (Math.round(x + (y - x) * t) & 255) << sh;
        }
        return o;
    }

    /** Soft two-pass drop shadow without GPU Gaussian blur passes (safe for animating rects). */
    static void shadow(Canvas c, float l, float t, float rt, float b, float rad, float dy, float spread, float alpha) {
        if (alpha <= 0.01f) return;
        float s1 = spread * 0.45f;
        fill.setColor(0xFF000000);
        fill.setAlpha(Math.round(alpha * 0.42f * 255));
        c.drawRoundRect(l - spread, t + dy - spread * 0.6f, rt + spread, b + dy + spread, rad + spread, rad + spread, fill);
        fill.setAlpha(Math.round(alpha * 0.58f * 255));
        c.drawRoundRect(l - s1, t + dy * 0.6f - s1 * 0.4f, rt + s1, b + dy * 0.6f + s1, rad + s1, rad + s1, fill);
    }

    /** The iOS switch, right edge at `right`, on-ness p in 0..1. */
    static void toggle(Canvas c, float right, float cy, float p) {
        float w = 51 * U.d, h = 31 * U.d, l = right - w, t = cy - h / 2;
        fill.setColor(mix(T.dark ? 0xFF39393D : 0xFFE9E9EA, T.green, p));
        c.drawRoundRect(l, t, right, t + h, h / 2, h / 2, fill);
        float kx = l + h / 2 + (w - h) * U.clamp(p, 0, 1), kr = h / 2 - 2 * U.d;
        fill.setColor(0x1E000000);
        c.drawCircle(kx, cy + 1.4f * U.d, kr + 0.8f * U.d, fill);
        fill.setColor(0xFFFFFFFF);
        c.drawCircle(kx, cy, kr, fill);
    }

    /** Rounded rectangle whose top and bottom pairs of corners can be square (list groups). */
    static Path group(float l, float t, float rt, float b, float rad, boolean top, boolean bottom) {
        radii[0] = radii[1] = radii[2] = radii[3] = top ? rad : 0;
        radii[4] = radii[5] = radii[6] = radii[7] = bottom ? rad : 0;
        path.rewind();
        r.set(l, t, rt, b);
        path.addRoundRect(r, radii, Path.Direction.CW);
        return path;
    }

    /** Contact picture, or the grey monogram disc iOS draws when there is none. */
    static void avatar(Canvas c, float cx, float cy, float rad, String initials, Bitmap photo) {
        if (photo != null) {
            c.save();
            path.rewind();
            path.addCircle(cx, cy, rad, Path.Direction.CW);
            c.clipPath(path);
            r.set(cx - rad, cy - rad, cx + rad, cy + rad);
            c.drawBitmap(photo, null, r, U.bmp);
            c.restore();
            return;
        }
        fill.setColor(0xFFFFFFFF); // a shader is modulated by the paint's alpha
        if (disc == null || discR != rad) {
            discR = rad;
            disc = new LinearGradient(0, -rad, 0, rad, 0xFFA7ADBA, 0xFF858A95, Shader.TileMode.CLAMP);
        }
        fill.setShader(disc);
        c.translate(cx, cy);
        c.drawCircle(0, 0, rad, fill);
        c.translate(-cx, -cy);
        fill.setShader(null);
        if (initials == null || initials.isEmpty()) {
            fill.setColor(0xFFFFFFFF);
            c.drawCircle(cx, cy - rad * 0.2f, rad * 0.34f, fill);
            c.save();
            path.rewind();
            path.addCircle(cx, cy, rad, Path.Direction.CW);
            c.clipPath(path);
            c.drawCircle(cx, cy + rad * 0.95f, rad * 0.66f, fill);
            c.restore();
        } else {
            font(rad * 0.86f / U.d, round, 0xFFFFFFFF, Paint.Align.CENTER);
            c.drawText(initials, cx, cy + rad * 0.31f, tp);
        }
    }

    static String initials(String name) {
        if (name == null) return "";
        StringBuilder b = new StringBuilder(2);
        boolean start = true;
        for (int i = 0; i < name.length() && b.length() < 2; i++) {
            char ch = name.charAt(i);
            if (Character.isLetter(ch)) {
                if (start) b.append(Character.toUpperCase(ch));
                start = false;
            } else {
                start = true;
            }
        }
        return b.toString();
    }

    /** A borderless, theme-coloured text field. */
    static EditText field(Context c, float size, String hint, int tint) {
        EditText e = new EditText(c);
        e.setBackground(null);
        e.setPadding(0, 0, 0, 0);
        e.setTextSize(TypedValue.COMPLEX_UNIT_PX, size * U.d);
        e.setTextColor(T.label);
        e.setHintTextColor(T.label3);
        e.setHint(hint);
        e.setHighlightColor(U.alpha(tint, 0.3f));
        e.setIncludeFontPadding(false);
        return e;
    }

    private Ui() {}
}

/**
 * Small values animated by the Rust spring: switches, tab lenses, key highlights. A value is a
 * float[5] = {position, velocity, target, stiffness, damping ratio}; while any is moving one
 * vsync callback steps them all and invalidates their views, then unregisters itself.
 */
final class Anim implements Choreographer.FrameCallback {
    private static final Anim I = new Anim();
    private final ArrayList<float[]> vals = new ArrayList<>();
    private final ArrayList<View> views = new ArrayList<>();
    private boolean running;
    private long last;

    static float[] make(float x) {
        return new float[] {x, 0, x, 320, 1};
    }

    static float[] make(float x, float stiffness, float zeta) {
        return new float[] {x, 0, x, stiffness, zeta};
    }

    static void to(View v, float[] s, float target) {
        s[2] = target;
        if (!I.vals.contains(s)) {
            I.vals.add(s);
            I.views.add(v);
        }
        if (!I.running) {
            I.running = true;
            I.last = 0;
            Choreographer.getInstance().postFrameCallback(I);
        }
    }

    static void snap(float[] s, float x) {
        s[0] = s[2] = x;
        s[1] = 0;
    }

    @Override
    public void doFrame(long t) {
        float dt = last == 0 ? 1 / 90f : Math.min((t - last) * 1e-9f, 1 / 55f);
        last = t;
        for (int i = vals.size() - 1; i >= 0; i--) {
            float[] s = vals.get(i);
            boolean moving = Core.nativeSpring(s, s[2], (float) Math.sqrt(s[3]), s[4], dt, 0.002f) != 0;
            views.get(i).invalidate();
            if (!moving) {
                vals.remove(i);
                views.remove(i);
            }
        }
        running = !vals.isEmpty();
        if (running) Choreographer.getInstance().postFrameCallback(this);
    }
}

/** A page of an edge-to-edge app that keeps clear of the system bars by itself. */
interface Edge {
    /** Heights of the status bar, the gesture bar and, 0 while it is down, the keyboard. */
    void edges(int top, int bottom, int ime);
}

/** A pushed page that wants to refresh when it comes back to the front. */
interface Page {
    void onShow();
}

/**
 * Base of the bundled apps: an edge-to-edge window at the panel's fastest mode, the iOS
 * palette, a stack of pages with the push / modal transitions, and sheets on top.
 */
abstract class AppAct extends Activity {
    /** Bundled-app windows on screen. They draw with the process's one GL context (see ShellService.trim). */
    static volatile int shown;

    FrameLayout root;
    final Handler ui = new Handler(Looper.getMainLooper());
    final ArrayList<View> stack = new ArrayList<>();
    Sheet sheet;
    boolean dark, keyboard;
    /** Edge to edge (see {@link #bleed}): what the pages have to keep clear of themselves. Otherwise 0. */
    int insetT, insetB, insetIme;
    private View moving, under;
    private boolean movingIn, movingModal;

    private final U.Spring nav = new U.Spring() {
        @Override
        void on(float v, boolean done) {
            place(v);
            if (done) settle();
        }
    };

    /** Clock and Calculator are dark in both appearances, as on iOS. */
    boolean forceDark() {
        return false;
    }

    /** Whether pages reach under the system bars. Those that are not an {@link Edge} are padded. */
    boolean bleed() {
        return false;
    }

    /** Whether pages hold still while they slide: they are then one picture each, glass included. */
    boolean flat() {
        return false;
    }

    private void layers(int type) {
        if (!flat() || moving == null) return;
        moving.setLayerType(type, null);
        under.setLayerType(type, null);
    }

    private void fit(View v) {
        if (!bleed()) return;
        if (v instanceof Edge) ((Edge) v).edges(insetT, insetB, insetIme);
        else v.setPadding(0, insetT, 0, Math.max(insetB, insetIme));
    }

    void onKeyboard(boolean up) {
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        U.ensure(this);
        Ui.init();
        G.init(this);
        dark = forceDark() || (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        T.set(dark);
        Window w = getWindow();
        w.setDecorFitsSystemWindows(false);
        w.setStatusBarColor(0);
        w.setNavigationBarColor(0);
        w.setNavigationBarContrastEnforced(false);
        w.setStatusBarContrastEnforced(false);
        w.setBackgroundDrawable(new ColorDrawable(T.bg));
        WindowManager.LayoutParams lp = w.getAttributes();
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        lp.preferredDisplayModeId = U.fastest(getDisplay());
        w.setAttributes(lp);
        WindowInsetsController ic = w.getDecorView().getWindowInsetsController();
        if (ic != null) {
            int both = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            ic.setSystemBarsAppearance(dark ? 0 : both, both);
        }
        root = new FrameLayout(this);
        // Several of these activities can be alive at once with different appearances: whichever
        // is about to draw selects the palette.
        root.getViewTreeObserver().addOnPreDrawListener(() -> {
            T.set(dark);
            return true;
        });
        root.setOnApplyWindowInsetsListener((v, in) -> {
            Insets s = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            int ime = in.getInsets(WindowInsets.Type.ime()).bottom;
            boolean up = ime > s.bottom;
            if (bleed()) {
                insetT = s.top;
                insetB = s.bottom;
                insetIme = up ? ime : 0;
                for (View p : stack) fit(p);
            } else {
                v.setPadding(0, s.top, 0, Math.max(s.bottom, ime));
            }
            if (up != keyboard) {
                keyboard = up;
                onKeyboard(up);
            }
            return WindowInsets.CONSUMED;
        });
        setContentView(root);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        Flight.watch(this, e);
        return super.dispatchTouchEvent(e);
    }

    @Override
    protected void onStart() {
        super.onStart();
        shown++;
    }

    @Override
    protected void onStop() {
        shown = Math.max(0, shown - 1);
        ShellService.gpuIdle();
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        T.set(dark);
        ShellService.appBar(dark ? 0 : 1);
        Island.sync();
    }

    @Override
    protected void onPause() {
        ShellService.appBar(-1);
        super.onPause();
        ui.post(Island::sync);
    }

    // ───────────────────────── pages ─────────────────────────

    View top() {
        return stack.isEmpty() ? null : stack.get(stack.size() - 1);
    }

    /** Slides a page in from the right, or up from the bottom when modal. */
    void push(View v, boolean modal) {
        finishNav();
        View below = top();
        v.setTag(modal);
        stack.add(v);
        root.addView(v, stack.size() - 1, new FrameLayout.LayoutParams(-1, -1));
        fit(v);
        if (below == null) return;
        moving = v;
        under = below;
        movingIn = true;
        movingModal = modal;
        layers(View.LAYER_TYPE_HARDWARE);
        nav.k = 420;
        nav.eps = 0.001f;
        nav.snap(0);
        place(0);
        nav.to(1);
    }

    /** Puts a page on top without a transition (the initial stack). */
    void pushNow(View v) {
        finishNav();
        View below = top();
        v.setTag(false);
        stack.add(v);
        root.addView(v, stack.size() - 1, new FrameLayout.LayoutParams(-1, -1));
        fit(v);
        if (below != null) below.setVisibility(View.INVISIBLE);
    }

    void pop() {
        if (stack.size() < 2) return;
        finishNav();
        hideKeyboard();
        moving = stack.remove(stack.size() - 1);
        under = top();
        under.setVisibility(View.VISIBLE);
        movingIn = false;
        layers(View.LAYER_TYPE_HARDWARE);
        movingModal = Boolean.TRUE.equals(moving.getTag());
        nav.snap(1);
        place(1);
        nav.to(0);
        if (under instanceof Page) ((Page) under).onShow();
    }

    private void place(float p) {
        if (moving == null) return;
        if (movingModal) {
            moving.setTranslationY((1 - p) * root.getHeight());
        } else {
            moving.setTranslationX((1 - p) * root.getWidth());
            under.setTranslationX(-0.28f * p * root.getWidth());
        }
    }

    private void settle() {
        if (moving == null) return;
        layers(View.LAYER_TYPE_NONE);
        if (movingIn) under.setVisibility(View.INVISIBLE);
        else root.removeView(moving);
        under.setTranslationX(0);
        moving.setTranslationX(0);
        moving.setTranslationY(0);
        moving = under = null;
    }

    private void finishNav() {
        if (moving == null) return;
        nav.snap(movingIn ? 1 : 0);
        place(nav.s[0]);
        settle();
    }

    /** A page-level reason to swallow Back (an open search, an editor with focus). */
    boolean onBack() {
        return false;
    }

    @Override
    public void onBackPressed() {
        if (sheet != null) sheet.dismiss();
        else if (onBack()) return;
        else if (stack.size() > 1) pop();
        else super.onBackPressed();
    }

    void showKeyboard(final EditText e) {
        e.requestFocus();
        e.post(() -> {
            InputMethodManager im = getSystemService(InputMethodManager.class);
            if (im != null) im.showSoftInput(e, 0);
        });
    }

    void hideKeyboard() {
        InputMethodManager im = getSystemService(InputMethodManager.class);
        if (im != null) im.hideSoftInputFromWindow(root.getWindowToken(), 0);
        View f = getCurrentFocus();
        if (f != null) f.clearFocus();
    }

    /** True if every permission is held; otherwise asks for the missing ones. */
    boolean need(String... perms) {
        ArrayList<String> ask = new ArrayList<>();
        for (String p : perms) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) ask.add(p);
        if (ask.isEmpty()) return true;
        requestPermissions(ask.toArray(new String[0]), 1);
        return false;
    }

    static boolean has(Context c, String perm) {
        return c.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }
}

/** The 44 dp navigation bar: back / text button, title or segmented control, trailing buttons, search. */
final class Bar extends FrameLayout {
    interface Query {
        void on(String q);
    }

    static final class Item {
        int g = G.NONE;
        String text;
        Runnable run;
        boolean bold, off;
        float l, r;
    }

    final AppAct a;
    final int tint;
    String title = "";
    float titleA = 1;
    /** A bottom toolbar: the title is a small status line. */
    boolean tool;
    Item left;
    final ArrayList<Item> right = new ArrayList<>();
    String[] seg;
    int segSel;
    Sheet.Pick onSeg;
    private final float[] segP = Anim.make(0);
    private float segL, segW;
    EditText edit;
    private Query query;
    private Runnable onCancel;
    private Item down;
    private final Item cancel = new Item();

    Bar(AppAct a, int tint) {
        super(a);
        this.a = a;
        this.tint = tint;
        setWillNotDraw(false);
        cancel.text = "Cancel";
    }

    Bar title(String t) {
        title = t;
        invalidate();
        return this;
    }

    /** Leading button. G.CHEV_L with a text is the back button. */
    Bar left(int g, String text, Runnable run) {
        left = new Item();
        left.g = g;
        left.text = text;
        left.run = run;
        invalidate();
        return this;
    }

    /** Trailing button; the first one added sits at the edge. */
    Item add(int g, String text, Runnable run) {
        Item i = new Item();
        i.g = g;
        i.text = text;
        i.run = run;
        right.add(i);
        invalidate();
        return i;
    }

    Bar segments(String[] names, int sel, Sheet.Pick on) {
        seg = names;
        segSel = sel;
        onSeg = on;
        Anim.snap(segP, sel);
        return this;
    }

    @Override
    protected void onMeasure(int w, int h) {
        super.onMeasure(w, MeasureSpec.makeMeasureSpec(U.dp(44), MeasureSpec.EXACTLY));
    }

    boolean searching() {
        return edit != null;
    }

    /** Replaces the bar with a search field and Cancel, as tapping a UISearchBar does. */
    void search(String hint, Query q, Runnable cancelled) {
        if (edit != null) return;
        query = q;
        onCancel = cancelled;
        edit = Ui.field(a, 17, hint, tint);
        edit.setSingleLine(true);
        edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        edit.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        edit.setGravity(Gravity.CENTER_VERTICAL);
        edit.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int st, int c, int af) {
            }

            @Override
            public void onTextChanged(CharSequence s, int st, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (query != null) query.on(s.toString());
            }
        });
        LayoutParams lp = new LayoutParams(-1, -1);
        lp.leftMargin = U.dp(48);
        lp.rightMargin = U.dp(92);
        addView(edit, lp);
        a.showKeyboard(edit);
        invalidate();
    }

    void endSearch() {
        if (edit == null) return;
        a.hideKeyboard();
        removeView(edit);
        edit = null;
        Query q = query;
        query = null;
        if (q != null) q.on("");
        if (onCancel != null) onCancel.run();
        invalidate();
    }

    private float item(Canvas c, Item i, float x, boolean fromRight, float cy) {
        float d = U.d, gw = i.g != G.NONE ? 24 * d : 0, tw = 0;
        int col = U.alpha(i.off ? T.label3 : tint, i == down ? 0.35f : 1f);
        if (i.text != null) {
            Ui.font(17, i.bold ? U.semi : U.regular, col);
            tw = Ui.tp.measureText(i.text);
        }
        float w = gw + tw + (gw > 0 && tw > 0 ? 2 * d : 0);
        float l = fromRight ? x - w : x;
        if (i.g != G.NONE) G.draw(c, i.g, l + gw / 2, cy, 22 * d, col);
        if (i.text != null) c.drawText(i.text, l + gw + (gw > 0 ? 2 * d : 0), cy + 6 * d, Ui.tp);
        i.l = l - 10 * d;
        i.r = l + w + 10 * d;
        return w;
    }

    @Override
    protected void onDraw(Canvas c) {
        float d = U.d, w = getWidth(), cy = getHeight() / 2f;
        if (edit != null) {
            Ui.fill.setColor(T.fill);
            c.drawRoundRect(16 * d, cy - 18 * d, w - 84 * d, cy + 18 * d, 11 * d, 11 * d, Ui.fill);
            G.draw(c, G.SEARCH, 32 * d, cy, 16 * d, T.label2);
            item(c, cancel, w - 16 * d, true, cy);
            return;
        }
        float lw = 0, x = w - 16 * d;
        if (left != null) lw = item(c, left, left.g == G.CHEV_L ? 6 * d : 16 * d, false, cy);
        for (Item i : right) x -= item(c, i, x, true, cy) + 18 * d;
        if (seg != null) {
            float cw = Math.min(88 * d, (w - 150 * d) / seg.length), sw = cw * seg.length;
            segL = (w - sw) / 2;
            segW = cw;
            Ui.fill.setColor(T.fill);
            c.drawRoundRect(segL, cy - 16 * d, segL + sw, cy + 16 * d, 9 * d, 9 * d, Ui.fill);
            float px = segL + segP[0] * cw;
            Ui.shadow(c, px + 2 * d, cy - 14 * d, px + cw - 2 * d, cy + 14 * d, 7 * d, d, 1.5f * d, 0.10f);
            Ui.fill.setColor(T.dark ? 0xFF636366 : 0xFFFFFFFF);
            c.drawRoundRect(px + 2 * d, cy - 14 * d, px + cw - 2 * d, cy + 14 * d, 7 * d, 7 * d, Ui.fill);
            for (int i = 0; i < seg.length; i++) {
                Ui.font(13, i == segSel ? U.semi : U.medium, T.label, Paint.Align.CENTER);
                c.drawText(seg[i], segL + cw * (i + 0.5f), cy + 4.6f * d, Ui.tp);
            }
        } else if (titleA > 0.01f && title != null) {
            Ui.font(tool ? 12 : 17, tool ? U.regular : U.semi, U.alpha(T.label, titleA), Paint.Align.CENTER);
            float max = w - 2 * Math.max(lw + 24 * d, w - x) - 8 * d;
            String t = title;
            if (Ui.tp.measureText(t) > max && max > 0) {
                int k = Ui.tp.breakText(t, true, max, null);
                t = t.substring(0, Math.max(0, k - 1)) + "\u2026";
            }
            c.drawText(t, w / 2, cy + (tool ? 4.2f : 6) * d, Ui.tp);
        }
    }

    private Item hit(float x) {
        if (edit != null) return x > getWidth() - U.dp(88) ? cancel : null;
        if (left != null && x < left.r) return left;
        for (Item i : right) if (x >= i.l && x <= i.r) return i;
        return null;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                down = hit(x);
                if (down != null && down.off) down = null;
                invalidate();
                return true;
            case MotionEvent.ACTION_UP: {
                Item i = down;
                down = null;
                invalidate();
                if (i != null && i == hit(x)) {
                    if (i == cancel) endSearch();
                    else if (i.run != null) i.run.run();
                } else if (seg != null && edit == null && x >= segL && x < segL + segW * seg.length) {
                    int k = (int) ((x - segL) / segW);
                    if (k != segSel) {
                        segSel = k;
                        Anim.to(this, segP, k);
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        if (onSeg != null) onSeg.on(k);
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                down = null;
                invalidate();
                return true;
            default:
                return true;
        }
    }
}

/** The floating Liquid Glass tab bar: a capsule with a lens that springs between the tabs. */
final class Tabs extends View {
    private final int[] glyphs;
    private final String[] labels;
    private final int tint;
    private final Sheet.Pick pick;
    private final float[] lens = Anim.make(0, 260, 0.78f);
    private Shader rim;
    int sel;

    Tabs(Context c, int[] glyphs, String[] labels, int tint, Sheet.Pick pick) {
        super(c);
        this.glyphs = glyphs;
        this.labels = labels;
        this.tint = tint;
        this.pick = pick;
    }

    static int height() {
        return U.dp(76);
    }

    void select(int i) {
        if (i == sel) return;
        sel = i;
        Anim.to(this, lens, i);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        rim = U.rim(U.dp(4), U.dp(66));
    }

    @Override
    protected void onDraw(Canvas c) {
        float d = U.d, l = 18 * d, r = getWidth() - 18 * d, t = 4 * d, b = 66 * d, rad = (b - t) / 2;
        Ui.shadow(c, l, t, r, b, rad, 4 * d, 4 * d, T.dark ? 0.34f : 0.14f);
        Ui.fill.setColor(T.dark ? 0xF21C1C1E : 0xF2FFFFFF);
        c.drawRoundRect(l, t, r, b, rad, rad, Ui.fill);
        Ui.line.setStrokeWidth(Math.max(1, 0.8f * d));
        if (T.dark) {
            Ui.line.setColor(0xFFFFFFFF);
            Ui.line.setShader(rim);
        } else {
            Ui.line.setColor(0x14000000);
        }
        c.drawRoundRect(l, t, r, b, rad, rad, Ui.line);
        Ui.line.setShader(null);
        float cw = (r - l - 8 * d) / glyphs.length, lx = l + 4 * d + lens[0] * cw;
        // The lens stretches a little while it travels, like a drop being pulled along.
        float stretch = Math.min(10 * d, Math.abs(lens[1]) * 2.2f * d);
        Ui.fill.setColor(T.dark ? 0x26FFFFFF : 0x12000000);
        c.drawRoundRect(lx - stretch, t + 4 * d, lx + cw + stretch, b - 4 * d, rad, rad, Ui.fill);
        for (int i = 0; i < glyphs.length; i++) {
            float cx = l + 4 * d + cw * (i + 0.5f);
            int col = Ui.mix(T.dark ? 0xFF98989F : 0xFF6E6E73, tint, 1 - Math.min(1, Math.abs(lens[0] - i)));
            G.draw(c, glyphs[i], cx, t + 23 * d, 25 * d, col);
            Ui.font(10.5f, U.medium, col, Paint.Align.CENTER);
            c.drawText(labels[i], cx, t + 50 * d, Ui.tp);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            float l = U.dp(22), cw = (getWidth() - 2 * l) / glyphs.length;
            int i = (int) U.clamp((e.getX() - l) / cw, 0, glyphs.length - 1);
            if (e.getY() > U.dp(70)) return false;
            if (i != sel) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                select(i);
            }
            pick.on(i);
        }
        return true;
    }
}

/**
 * Action sheets and alerts, drawn over the current page: a spring slides the sheet up (or fades
 * the alert in) and the callbacks fire before it animates away.
 */
final class Sheet extends FrameLayout {
    interface Pick {
        void on(int i);
    }

    interface Text {
        void on(String s);
    }

    private final AppAct a;
    private boolean alert, closing;
    private String title, okLabel = "OK";
    private String[] items;
    private int destructive = -1, checked = -1, hot = -2;
    private Pick pick;
    private Text onText;
    private Runnable onOk;
    private boolean okRed;
    private StaticLayout msg;
    private EditText edit;
    private float p, top;
    private final RectF card = new RectF();

    private final U.Spring sp = new U.Spring() {
        @Override
        void on(float v, boolean done) {
            p = v;
            if (alert) setAlpha(U.clamp(v, 0, 1));
            invalidate();
            if (done && closing) {
                a.root.removeView(Sheet.this);
                if (a.sheet == Sheet.this) a.sheet = null;
            }
        }
    };

    private Sheet(AppAct a) {
        super(a);
        this.a = a;
        setWillNotDraw(false);
        setClickable(true);
    }

    private void show() {
        if (a.sheet != null) a.sheet.dismiss();
        a.sheet = this;
        a.root.addView(this, new LayoutParams(-1, -1));
        sp.k = alert ? 500 : 340;
        sp.z = alert ? 1 : 0.86f;
        sp.snap(0);
        if (alert) setAlpha(0);
        sp.to(1);
    }

    void dismiss() {
        if (closing) return;
        closing = true;
        if (edit != null) a.hideKeyboard();
        sp.z = 1;
        sp.k = 520;
        sp.to(0);
    }

    /** Bottom action sheet. `destructive` is drawn red, `checked` gets a tick; -1 for neither. */
    static void actions(AppAct a, String title, String[] items, int destructive, int checked, Pick pick) {
        Sheet s = new Sheet(a);
        s.title = title;
        s.items = items;
        s.destructive = destructive;
        s.checked = checked;
        s.pick = pick;
        s.show();
    }

    static void confirm(AppAct a, String title, String message, String ok, boolean red, Runnable onOk) {
        Sheet s = new Sheet(a);
        s.alert = true;
        s.title = title;
        s.okLabel = ok;
        s.okRed = red;
        s.onOk = onOk;
        s.message(message);
        s.show();
    }

    /** Alert with one text field. */
    static void prompt(AppAct a, String title, String message, String hint, String initial, int inputType, Text onText) {
        Sheet s = new Sheet(a);
        s.alert = true;
        s.title = title;
        s.okLabel = "Save";
        s.onText = onText;
        s.message(message);
        EditText e = Ui.field(a, 15, hint, T.blue);
        e.setSingleLine(true);
        e.setInputType(inputType);
        e.setText(initial == null ? "" : initial);
        e.setSelection(e.length());
        e.setPadding(U.dp(8), 0, U.dp(8), 0);
        e.setGravity(Gravity.CENTER_VERTICAL);
        e.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        e.setOnEditorActionListener((v, id, ev) -> {
            s.ok();
            return true;
        });
        s.edit = e;
        s.addView(e, new LayoutParams(U.dp(238), U.dp(34)));
        s.show();
        a.showKeyboard(e);
    }

    private void message(String m) {
        if (m == null || m.isEmpty()) return;
        TextPaint tp = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        tp.setTextSize(13 * U.d);
        tp.setColor(T.label);
        msg = StaticLayout.Builder.obtain(m, 0, m.length(), tp, U.dp(238))
                .setAlignment(Layout.Alignment.ALIGN_CENTER).setLineSpacing(2 * U.d, 1f).build();
    }

    private void ok() {
        if (closing) return;
        String t = edit != null ? edit.getText().toString().trim() : null;
        dismiss();
        if (onText != null) onText.on(t);
        if (onOk != null) onOk.run();
    }

    private float rowH() {
        return U.dp(56);
    }

    private float sheetH() {
        return (title != null ? U.dp(44) : 0) + items.length * rowH() + U.dp(8) + rowH() + U.dp(10);
    }

    @Override
    protected void onLayout(boolean ch, int l, int t, int r, int b) {
        if (edit == null) return;
        alertBox();
        int x = Math.round(card.left + U.dp(16)), y = Math.round(card.bottom - U.dp(44 + 16 + 34));
        edit.layout(x, y, x + U.dp(238), y + U.dp(34));
    }

    private void alertBox() {
        float w = U.dp(270), h = U.dp(20 + 22) + (msg != null ? msg.getHeight() + U.dp(4) : 0)
                + (edit != null ? U.dp(34 + 14) : 0) + U.dp(18 + 44);
        float l = (getWidth() - w) / 2, t = Math.max(U.dp(12), (getHeight() - h) / 2);
        card.set(l, t, l + w, t + h);
    }

    @Override
    protected void onDraw(Canvas c) {
        float d = U.d, w = getWidth(), h = getHeight(), pc = U.clamp(p, 0, 1);
        c.drawColor(U.alpha(0xFF000000, (T.dark ? 0.5f : 0.3f) * (alert ? 1 : pc)));
        int cardCol = T.dark ? 0xFF2C2C2E : 0xFFF7F7F7;
        if (alert) {
            alertBox();
            Ui.fill.setColor(cardCol);
            c.drawRoundRect(card, 18 * d, 18 * d, Ui.fill);
            float y = card.top + 20 * d;
            Ui.font(17, U.semi, T.label, Paint.Align.CENTER);
            c.drawText(title, w / 2, y + 16 * d, Ui.tp);
            y += 26 * d;
            if (msg != null) {
                c.save();
                c.translate(card.left + 16 * d, y);
                msg.getPaint().setColor(T.label);
                msg.draw(c);
                c.restore();
            }
            if (edit != null) {
                Ui.fill.setColor(T.dark ? 0xFF1C1C1E : 0xFFFFFFFF);
                float ey = card.bottom - (44 + 16 + 34) * d;
                c.drawRoundRect(card.left + 16 * d, ey, card.right - 16 * d, ey + 34 * d, 8 * d, 8 * d, Ui.fill);
            }
            float by = card.bottom - 44 * d;
            Ui.fill.setColor(T.sep);
            c.drawRect(card.left, by, card.right, by + Math.max(1, d / 2), Ui.fill);
            c.drawRect(w / 2, by, w / 2 + Math.max(1, d / 2), card.bottom, Ui.fill);
            Ui.font(17, U.regular, U.alpha(T.blue, hot == 0 ? 0.4f : 1), Paint.Align.CENTER);
            c.drawText("Cancel", (card.left + w / 2) / 2, by + 28 * d, Ui.tp);
            Ui.font(17, U.semi, U.alpha(okRed ? T.red : T.blue, hot == 1 ? 0.4f : 1), Paint.Align.CENTER);
            c.drawText(okLabel, (card.right + w / 2) / 2, by + 28 * d, Ui.tp);
            return;
        }
        float rh = rowH(), sh = sheetH(), l = 8 * d, r = w - 8 * d;
        top = h - (sh + a.insetB) * p;
        float y = top;
        float gh = (title != null ? 44 * d : 0) + items.length * rh;
        Ui.fill.setColor(cardCol);
        c.drawRoundRect(l, y, r, y + gh, 20 * d, 20 * d, Ui.fill);
        if (title != null) {
            Ui.font(13, U.medium, T.label2, Paint.Align.CENTER);
            c.drawText(title, w / 2, y + 27 * d, Ui.tp);
            y += 44 * d;
        }
        for (int i = 0; i < items.length; i++) {
            if (i == hot) {
                Ui.fill.setColor(T.fill);
                c.drawPath(Ui.group(l, y, r, y + rh, 20 * d, i == 0 && title == null, i == items.length - 1), Ui.fill);
            }
            if (i > 0 || title != null) {
                Ui.fill.setColor(T.sep);
                c.drawRect(l, y, r, y + Math.max(1, d / 2), Ui.fill);
            }
            Ui.font(19, U.regular, i == destructive ? T.red : T.blue, Paint.Align.CENTER);
            c.drawText(items[i], w / 2, y + rh / 2 + 6.5f * d, Ui.tp);
            if (i == checked) G.draw(c, G.CHECK, r - 30 * d, y + rh / 2, 18 * d, T.blue);
            y += rh;
        }
        y += 8 * d;
        Ui.fill.setColor(hot == -1 ? T.press : T.dark ? 0xFF2C2C2E : 0xFFFFFFFF);
        c.drawRoundRect(l, y, r, y + rh, 20 * d, 20 * d, Ui.fill);
        Ui.font(19, U.semi, T.blue, Paint.Align.CENTER);
        c.drawText("Cancel", w / 2, y + rh / 2 + 6.5f * d, Ui.tp);
    }

    /** Row under the finger: an item index, -1 for Cancel, -2 for the dimmed area, -3 for dead space. */
    private int hit(float x, float y) {
        if (alert) {
            if (!card.contains(x, y)) return -3;
            if (y < card.bottom - U.dp(44)) return -3;
            return x < getWidth() / 2f ? 0 : 1;
        }
        if (y < top) return -2;
        float yy = y - top - (title != null ? U.dp(44) : 0);
        if (yy < 0) return -3;
        int i = (int) (yy / rowH());
        if (i < items.length) return i;
        return yy - items.length * rowH() > U.dp(8) ? -1 : -3;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (closing) return true;
        int k = hit(e.getX(), e.getY());
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_MOVE:
                if (hot != (k == -3 ? -2 : k)) {
                    hot = k == -3 ? -2 : k;
                    invalidate();
                }
                break;
            case MotionEvent.ACTION_UP:
                hot = -2;
                invalidate();
                if (alert) {
                    if (k == 0) dismiss();
                    else if (k == 1) ok();
                } else if (k >= 0) {
                    dismiss();
                    if (pick != null) pick.on(k);
                } else if (k != -3) {
                    dismiss();
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                hot = -2;
                invalidate();
                break;
            default:
                break;
        }
        return true;
    }
}
