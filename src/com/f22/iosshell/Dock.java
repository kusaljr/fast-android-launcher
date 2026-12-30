package com.f22.iosshell;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Shader;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;

import java.util.ArrayList;

/**
 * The floating glass at the bottom: the tabs, with a lens that is dragged along them, and a round search
 * button that pours out into a field while the tabs shrink to a drop. Shapes and motion are Rust's
 * (nativeDock); this paints them and holds the text field.
 */
final class Dock extends FrameLayout implements Choreographer.FrameCallback {
    interface Host extends Liquid.Behind {
        void tab(int i);

        void search(boolean on);

        void query(String q);

        void enter();
    }

    private final int[] glyphs;
    private final String[] names;
    private final Host host;
    private final Liquid glass = new Liquid(U.dp(5));
    private final float[] o = new float[Core.DOCK_OUT];
    final EditText field;
    private final AppAct a;
    private boolean running, clear;
    private long last;
    int sel;
    boolean searching;

    Dock(AppAct act, int[] glyphs, String[] names, Host host) {
        super(act);
        a = act;
        this.glyphs = glyphs;
        this.names = names;
        this.host = host;
        setWillNotDraw(false);
        glass.tint(T.dark ? 0x8C26262A : 0x9EFFFFFF).look(14, 17, T.dark ? 1.5f : 1.3f);
        field = Ui.field(act, 17, "Search", T.blue);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        field.setGravity(Gravity.CENTER_VERTICAL);
        field.setAlpha(0);
        field.setVisibility(INVISIBLE);
        field.setOnEditorActionListener((v, id, e) -> {
            host.enter();
            return true;
        });
        field.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int st, int c, int af) {
            }

            @Override
            public void onTextChanged(CharSequence s, int st, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                clear = s.length() > 0;
                invalidate();
                if (searching) host.query(s.toString());
            }
        });
        addView(field, new LayoutParams(-1, -1));
    }

    static int height() {
        return U.dp(90);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        Core.nativeDock(0, w, U.d, o);
        Core.nativeDock(1, sel, 0, o);
        Core.nativeDock(7, searching ? 1 : 0, 1, o);
    }

    @Override
    protected void onMeasure(int w, int h) {
        // Where the field comes to rest, right of the drop: it does not take part in the pouring.
        LayoutParams lp = (LayoutParams) field.getLayoutParams();
        lp.leftMargin = U.dp(20 + 50 + 8 + 42);
        lp.rightMargin = U.dp(20 + 42);
        super.onMeasure(w, MeasureSpec.makeMeasureSpec(height(), MeasureSpec.EXACTLY));
    }

    void select(int i, boolean glide) {
        sel = i;
        if (getWidth() == 0) return;
        Core.nativeDock(1, i, glide ? 1 : 0, o);
        run();
        invalidate();
    }

    void search(boolean on, boolean glide) {
        if (on == searching) return;
        searching = on;
        Core.nativeDock(7, on ? 1 : 0, glide ? 0 : 1, o);
        if (on) {
            field.setText("");
            field.setVisibility(VISIBLE);
            a.showKeyboard(field);
        } else {
            a.hideKeyboard();
        }
        host.search(on);
        run();
    }

    private void run() {
        if (running) return;
        running = true;
        last = 0;
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    public void doFrame(long t) {
        if (!running) return;
        float dt = last == 0 ? 1 / 90f : Math.min((t - last) * 1e-9f, 1 / 55f);
        last = t;
        running = (Core.nativeDock(6, dt, 0, o) & 1) != 0 && isAttachedToWindow();
        field.setAlpha(o[19]);
        if (!searching && o[19] == 0 && field.getVisibility() == VISIBLE) field.setVisibility(INVISIBLE);
        invalidate();
        if (running) Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        running = false;
        Choreographer.getInstance().removeFrameCallback(this);
    }

    @Override
    protected void onDraw(Canvas c) {
        float d = U.d;
        if (!T.dark) {
            Ui.fill.setColor(0xFFF4F4F6);
            Ui.fill.setShadowLayer(14 * d, 0, 5 * d, 0x2E000000);
            c.drawRoundRect(o[0] - o[2] + d, o[1] - o[3] + d, o[0] + o[2] - d, o[1] + o[3] - d, o[4], o[4], Ui.fill);
            c.drawRoundRect(o[5] - o[7] + d, o[6] - o[8] + d, o[5] + o[7] - d, o[6] + o[8] - d, o[9], o[9], Ui.fill);
            Ui.fill.clearShadowLayer();
        }
        glass.a(o[0], o[1], o[2], o[3], o[4]).b(o[5], o[6], o[7], o[8], o[9], o[10])
                .lens(o[11], o[12], o[13], o[14], o[15], o[16], o[17], T.dark ? 0x30FFFFFF : 0x17000000);
        glass.draw(c, getWidth(), getHeight(), 0, getTop() + getTranslationY(), host);
        int idle = T.dark ? 0xFFEDEDF2 : 0xFF2C2C2E;
        if (o[18] > 0.01f) {
            for (int i = 0; i < glyphs.length; i++) {
                float cx = o[21 + i * 3], s = o[22 + i * 3];
                int col = U.alpha(Ui.mix(idle, T.blue, o[23 + i * 3]), o[18]);
                c.save();
                c.scale(s, s, cx, o[1]);
                boolean still = o[18] == 1 && (o[23 + i * 3] == 0 || o[23 + i * 3] == 1);
                if (still) G.stamp(c, glyphs[i], cx, o[1] - 8 * d, 25 * d, col);
                else G.draw(c, glyphs[i], cx, o[1] - 8 * d, 25 * d, col);
                Ui.font(10.5f, U.semi, col, Paint.Align.CENTER);
                c.drawText(names[i], cx, o[1] + 19 * d, Ui.tp);
                c.restore();
            }
        }
        if (o[19] > 0.01f) G.draw(c, glyphs[sel], o[0], o[1], 23 * d, U.alpha(T.blue, o[19]));
        // The magnifier stays with the glass it began in, and ends up at the front of the field.
        float left = o[5] - o[7] + 23 * d, k = o[19] > 0 ? 1 : 1 - o[18] * o[18], x = o[5] + (left - o[5]) * k;
        G.draw(c, G.SEARCH, x, o[6], (24 - 5 * k) * d * o[30], idle);
        if (clear && o[19] > 0.5f) {
            float cx = o[5] + o[7] - 24 * d;
            Ui.fill.setColor(U.alpha(T.label2, o[19]));
            c.drawCircle(cx, o[6], 9 * d, Ui.fill);
            G.draw(c, G.CLOSE, cx, o[6], 11 * d, T.dark ? 0xFF1C1C1E : 0xFFFFFFFF);
        }
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
        return !searching;
    }

    private boolean pass;

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX(), y = e.getY();
        int act = e.getActionMasked(), r = 0;
        if (act == MotionEvent.ACTION_DOWN) {
            pass = Math.abs(y - o[1]) > o[3] + U.dp(6);
            if (pass) return false;
            if (clear && searching && x > getWidth() - U.dp(64)) {
                field.setText("");
                pass = true;
                return true;
            }
            r = Core.nativeDock(2, x, y, o);
        } else if (pass) {
            return true;
        } else if (act == MotionEvent.ACTION_MOVE) {
            r = Core.nativeDock(3, x, y, o);
        } else if (act == MotionEvent.ACTION_UP) {
            r = Core.nativeDock(4, x, y, o);
        } else if (act == MotionEvent.ACTION_CANCEL) {
            r = Core.nativeDock(5, x, y, o);
        } else {
            return true;
        }
        run();
        switch (r >> 8 & 255) {
            case Core.DOCK_TICK:
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                break;
            case Core.DOCK_TAB:
                sel = r >> 16;
                host.tab(sel);
                break;
            case Core.DOCK_SEARCH:
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                search(true, true);
                break;
            case Core.DOCK_BACK:
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                search(false, true);
                break;
            default:
                break;
        }
        return true;
    }
}

/**
 * The top of a page: the content fades out under the status bar, the title appears once the large one has
 * scrolled away, and glass buttons float at either side.
 */
final class Top extends View {
    static final class Btn {
        int g = G.NONE;
        String text;
        Runnable run;
        boolean off;
        /** A second glyph in the same pane, right of the first. */
        int g2 = G.NONE;
        Runnable run2;
        /** Filled with this, as the one that finishes something; 0: glass. */
        int fill;
        float cx, hw;
        final float[] press = Anim.make(0, 700, 0.5f), on = Anim.make(1, 460, 0.78f);

        /** How much of it is there. */
        float there() {
            return off && on[2] == 1 ? 0 : on[0];
        }
    }

    private final Liquid.Behind behind;
    private final Liquid glass = new Liquid(U.dp(4));
    Btn left, right, down;
    /** Further buttons at the right, from the edge inwards. */
    private final ArrayList<Btn> more = new ArrayList<>();
    String title = "", sub;
    /** What it fades to; 0: the theme's background. */
    int ground;
    /** 0 at the top of the page .. 1 once it has scrolled. */
    float scrolled;
    private float titleA;
    /** Over a picture of its own, that needs no fading out. */
    boolean clear;
    private int inset;
    private Shader fade;

    Top(Context c, Liquid.Behind behind) {
        super(c);
        this.behind = behind;
    }

    static int height(int inset) {
        return inset + U.dp(56);
    }

    Top left(int g, String text, Runnable run) {
        left = btn(g, text, run);
        return this;
    }

    Top right(int g, String text, Runnable run) {
        right = btn(g, text, run);
        return this;
    }

    /** One more at the right, next to those there are, with a second glyph in it unless that is NONE. */
    Btn add(int g, Runnable run, int g2, Runnable run2) {
        Btn b = btn(g, null, run);
        b.g2 = g2;
        b.run2 = run2;
        more.add(b);
        return b;
    }

    Btn more(int i) {
        return more.get(i);
    }

    /** Lets a button grow out of nothing, or shrink away, while its neighbours make room. */
    void show(Btn b, boolean on) {
        if (b.off != on) return;
        b.off = !on;
        Anim.to(this, b.on, on ? 1 : 0);
    }

    /** Not there from the start. */
    void hide(Btn b) {
        b.off = true;
        Anim.snap(b.on, 0);
    }

    /** Where a menu grows from: a button, or one half of a pair. */
    float[] spot(Btn b, boolean second) {
        float hh = 21 * U.d;
        return new float[] {b.g2 == G.NONE ? b.cx : b.cx + (second ? hh : -hh), cy(), b.g2 == G.NONE ? b.hw : hh, hh, hh};
    }

    private Btn btn(int g, String text, Runnable run) {
        Btn b = new Btn();
        b.g = g;
        b.text = text;
        b.run = run;
        requestLayout();
        return b;
    }

    void inset(int top) {
        if (top == inset) return;
        inset = top;
        requestLayout();
    }

    void place() {
        float d = U.d;
        for (int k = 0; k < 2; k++) {
            Btn b = k == 0 ? left : right;
            if (b == null) continue;
            b.hw = 21 * d;
            if (b.text != null) {
                Ui.font(16, U.medium, 0);
                b.hw = Math.max(b.hw, Ui.tp.measureText(b.text) / 2 + 15 * d);
            }
            b.cx = k == 0 ? 16 * d + b.hw : getWidth() - 16 * d - b.hw;
        }
        if (more.isEmpty()) return;
        float x = getWidth() - 16 * d - (right == null ? 0 : (2 * right.hw + 9 * d) * right.there());
        for (Btn b : more) {
            float t = b.there();
            b.hw = (b.g2 == G.NONE ? 21 : 43) * d;
            b.cx = x - b.hw * t;
            x -= (2 * b.hw + 9 * d) * t;
        }
    }

    float cy() {
        return inset + 25 * U.d;
    }

    @Override
    protected void onMeasure(int w, int h) {
        setMeasuredDimension(MeasureSpec.getSize(w), height(inset));
    }

    @Override
    protected void onLayout(boolean ch, int l, int t, int r, int b) {
        place();
        int g = ground != 0 ? ground : T.bg;
        fade = new LinearGradient(0, 0, 0, b - t, new int[] {g, U.alpha(g, 0.9f), U.alpha(g, 0.55f), U.alpha(g, 0)},
                new float[] {0, 0.5f, 0.76f, 1}, Shader.TileMode.CLAMP);
    }

    /** Follows a list: `from` is how far it scrolls before its large title is gone. */
    void follow(final ListV list, final float from) {
        list.onScroll = () -> {
            scrolled = U.clamp(list.scroll() / U.dp(14), 0, 1);
            titleA = U.clamp((list.scroll() - from) / U.dp(12), 0, 1);
            invalidate();
        };
    }

    private void pane(Canvas c, Btn b) {
        float on = b == null ? 0 : b.there();
        if (on < 0.02f) return;
        float g = (1 + 0.12f * b.press[0]) * on, hw = b.hw * g, hh = 21 * U.d * g;
        if (!T.dark) { // white on white: only its shadow tells it from the page
            Ui.fill.setColor(0xFFFFFFFF);
            Ui.fill.setShadowLayer(9 * U.d, 0, 2.5f * U.d, U.alpha(0xFF000000, 0.13f * U.clamp(on, 0, 1)));
            c.drawRoundRect(b.cx - hw, cy() - hh, b.cx + hw, cy() + hh, hh, hh, Ui.fill);
            Ui.fill.clearShadowLayer();
        }
        Liquid.plain(c, b.cx - hw, cy() - hh, b.cx + hw, cy() + hh, hh, b.fill != 0 ? b.fill : T.dark ? 0xD91F1F22 : 0xE6FFFFFF);
    }

    private void ink(Canvas c, Btn b, boolean dark) {
        float on = b == null ? 0 : b.there(), d = U.d, cy = cy();
        if (on < 0.02f) return;
        int ink = U.alpha(b.fill != 0 ? T.dark ? 0xFF000000 : 0xFFFFFFFF : dark ? 0xFFFFFFFF : 0xFF1C1C1E, U.clamp(on * 1.6f - 0.6f, 0, 1));
        float half = b.g2 == G.NONE ? 0 : 21 * d * on;
        if (b.g != G.NONE) G.draw(c, b.g, b.cx - half - (b.g == G.CHEV_L ? 1.5f * d : 0), cy, 21 * d * on, ink);
        if (b.g2 != G.NONE) G.draw(c, b.g2, b.cx + half, cy, 21 * d * on, ink);
        if (b.text != null) {
            Ui.font(16, U.medium, ink, Paint.Align.CENTER);
            c.drawText(b.text, b.cx, cy + 5.6f * d, Ui.tp);
        }
    }

    private void put(Btn b, boolean first) {
        if (b == null || b.off) {
            if (first) glass.a(-1000, -1000, 1, 1, 1); else glass.b(0, 0, 0, 0, 0, 0);
            return;
        }
        float g = 1 + 0.12f * b.press[0], hh = 21 * U.d * g;
        if (first) glass.a(b.cx, cy(), b.hw * g, hh, hh); else glass.b(b.cx, cy(), b.hw * g, hh, hh, 0);
    }

    @Override
    protected void onDraw(Canvas c) {
        float d = U.d, w = getWidth(), h = getHeight(), cy = cy();
        if (!clear && scrolled > 0) {
            Ui.fill.setColor(U.alpha(0xFFFFFFFF, scrolled));
            Ui.fill.setShader(fade);
            c.drawRect(0, 0, w, h, Ui.fill);
            Ui.fill.setShader(null);
        }
        if (titleA > 0.01f) {
            Ui.font(17, U.semi, U.alpha(clear ? 0xFFFFFFFF : T.label, titleA), Paint.Align.CENTER);
            float max = w - 2 * d * 76;
            String t = title;
            if (Ui.tp.measureText(t) > max) t = t.substring(0, Math.max(0, Ui.tp.breakText(t, true, max, null) - 1)) + "\u2026";
            c.drawText(t, w / 2, cy + (sub == null ? 6 : -1) * d, Ui.tp);
            if (sub != null) {
                Ui.font(12, U.regular, U.alpha(T.label2, 0.6f * titleA), Paint.Align.CENTER);
                c.drawText(sub, w / 2, cy + 14 * d, Ui.tp);
            }
        }
        if (!more.isEmpty()) place();
        if (left == null && right == null && more.isEmpty()) return;
        put(left, true);
        put(right, false);
        boolean dark = T.dark || clear;
        glass.tint(dark ? clear ? 0x4DFFFFFF : 0xA62A2A2E : 0xB8FFFFFF);
        if (clear) {
            glass.draw(c, getWidth(), getHeight(), getX(), getY(), behind);
        } else { // on the fading bar there is next to nothing to bend
            pane(c, left);
            pane(c, right);
            for (Btn b : more) pane(c, b);
        }
        ink(c, left, dark);
        ink(c, right, dark);
        for (Btn b : more) ink(c, b, dark);
    }

    private Btn hit(float x, float y) {
        if (Math.abs(y - cy()) > U.dp(30)) return null;
        for (int k = 0; k < 2; k++) {
            Btn b = k == 0 ? left : right;
            if (b != null && !b.off && Math.abs(x - b.cx) < b.hw + U.dp(more.isEmpty() ? 10 : 4)) return b;
        }
        for (Btn b : more) if (!b.off && Math.abs(x - b.cx) < b.hw + U.dp(4)) return b;
        return null;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                down = hit(e.getX(), e.getY());
                if (down == null) return false; // the list's
                down.press[3] = 1600;
                Anim.to(this, down.press, 1);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                Btn b = down;
                down = null;
                if (b == null) return true;
                b.press[3] = 420;
                Anim.to(this, b.press, 0);
                if (e.getActionMasked() == MotionEvent.ACTION_UP && hit(e.getX(), e.getY()) == b) {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    if (b.g2 != G.NONE && e.getX() > b.cx) b.run2.run();
                    else b.run.run();
                }
                return true;
            }
            default:
                return true;
        }
    }
}

/** A menu that grows out of what was touched, as one piece of glass, and goes back into it. */
final class Menu extends View {
    interface Pick {
        void on(int i);
    }

    private static final int ROW = 46, PAD = 7, WIDE = 236;
    private final AppAct a;
    private final Liquid glass = new Liquid(U.dp(9));
    private final Liquid.Behind behind;
    private final String[] items;
    private final int[] glyphs;
    private final int checked, red;
    private final Pick pick;
    /** The place it grows from, and the one it fills: {middle x, y, half width, half height, radius}. */
    private final float[] from, to = new float[5];
    private float p, headH;
    private String head;
    private int hot = -1;
    private boolean closing;
    private Runnable gone;

    private final U.Spring sp = new U.Spring() {
        @Override
        void on(float v, boolean done) {
            p = v;
            invalidate();
            if (done && closing) {
                a.root.removeView(Menu.this);
                if (gone != null) gone.run();
            }
        }
    };

    private Menu(AppAct a, float[] from, String head, String[] items, int[] glyphs, int checked, int red, Liquid.Behind behind, Pick pick) {
        super(a);
        this.a = a;
        this.from = from;
        this.head = head;
        this.items = items;
        this.glyphs = glyphs;
        this.checked = checked;
        this.red = red;
        this.behind = behind;
        this.pick = pick;
        glass.tint(T.dark ? 0xB3222226 : 0xBFFAFAFC).look(16, 16, 1.5f);
    }

    /** glyphs may be null; checked and red are items, or -1. from: see {@link #from}, in the window. */
    static void open(AppAct a, float[] from, String head, String[] items, int[] glyphs, int checked, int red, Liquid.Behind behind, Runnable gone, Pick pick) {
        Menu m = new Menu(a, from, head, items, glyphs, checked, red, behind, pick);
        m.gone = gone;
        a.root.addView(m, new FrameLayout.LayoutParams(-1, -1));
        m.setFocusableInTouchMode(true);
        m.requestFocus();
        m.sp.k = 330;
        m.sp.z = 0.74f;
        m.sp.snap(0);
        m.sp.to(1);
    }

    @Override
    public boolean onKeyUp(int code, android.view.KeyEvent e) {
        if (code != android.view.KeyEvent.KEYCODE_BACK) return super.onKeyUp(code, e);
        dismiss();
        return true;
    }

    @Override
    public boolean onKeyDown(int code, android.view.KeyEvent e) {
        return code == android.view.KeyEvent.KEYCODE_BACK || super.onKeyDown(code, e);
    }

    private void dismiss() {
        if (closing) return;
        closing = true;
        sp.k = 520;
        sp.z = 1;
        sp.eps = 0.01f;
        sp.to(0);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        float d = U.d, mw = WIDE * d;
        headH = head == null ? 0 : 34 * d;
        float mh = headH + (items.length * ROW + 2 * PAD) * d;
        float l = U.clamp(from[0] - mw / 2, 14 * d, w - 14 * d - mw);
        // Below what was touched if it fits there, else above it.
        float t = from[1] - from[3];
        if (t + mh > h - a.insetB - 14 * d) t = Math.max(a.insetT + 10 * d, from[1] + from[3] - mh);
        to[0] = l + mw / 2;
        to[1] = t + mh / 2;
        to[2] = mw / 2;
        to[3] = mh / 2;
        to[4] = 25 * d;
    }

    private float at(int i) {
        return from[i] + (to[i] - from[i]) * p;
    }

    @Override
    protected void onDraw(Canvas c) {
        float d = U.d, q = U.clamp(p, 0, 1);
        float cx = at(0), cy = at(1), hw = Math.max(1, at(2)), hh = Math.max(1, at(3)), r = Math.min(Math.min(hw, hh), at(4));
        float m = 26 * d;
        int bw = (int) (2 * to[2] + 2 * m), bh = (int) (2 * to[3] + 2 * m);
        float x = (int) (to[0] - bw / 2f), y = (int) (to[1] - bh / 2f);
        c.drawColor(U.alpha(0xFF000000, 0.16f * q));
        Ui.fill.setColor(T.dark ? 0xFF1C1C1E : 0xFFF4F4F6);
        Ui.fill.setShadowLayer(22 * d, 0, 8 * d, U.alpha(0xFF000000, 0.3f * q));
        c.drawRoundRect(cx - hw + d, cy - hh + d, cx + hw - d, cy + hh - d, r, r, Ui.fill);
        Ui.fill.clearShadowLayer();
        c.save();
        c.translate(x, y);
        glass.a(cx - x, cy - y, hw, hh, r);
        glass.draw(c, bw, bh, x, y, behind);
        c.restore();
        float al = U.clamp((p - 0.35f) / 0.5f, 0, 1);
        if (al <= 0) return;
        float s = Math.min(hw / to[2], hh / to[3]);
        c.save();
        c.translate(cx, cy);
        c.scale(s, s);
        c.translate(-to[2], -to[3]);
        float w = 2 * to[2], top = headH + PAD * d;
        if (head != null) {
            Ui.font(13, U.medium, U.alpha(T.label2, 0.6f * al), Paint.Align.LEFT);
            Ui.text(c, head, 20 * d, 27 * d, w - 40 * d);
        }
        for (int i = 0; i < items.length; i++) {
            float t = top + i * ROW * d, mid = t + ROW * d / 2;
            if (i == hot) {
                Ui.fill.setColor(T.fill);
                c.drawRoundRect(PAD * d, t, w - PAD * d, t + ROW * d, 18 * d, 18 * d, Ui.fill);
            }
            int col = U.alpha(i == red ? T.red : T.label, al);
            boolean mark = glyphs != null || checked >= 0;
            if (glyphs != null) G.draw(c, glyphs[i], 30 * d, mid, 20 * d, col);
            else if (i == checked) G.draw(c, G.CHECK, 29 * d, mid, 16 * d, col);
            Ui.font(16.5f, U.regular, col);
            Ui.text(c, items[i], (mark ? 52 : 20) * d, mid + 6 * d, w - (mark ? 70 : 38) * d);
        }
        c.restore();
    }

    private int hit(float x, float y) {
        float d = U.d, l = to[0] - to[2], t = to[1] - to[3];
        if (x < l || x > l + 2 * to[2] || y < t || y > t + 2 * to[3]) return -2;
        int i = (int) Math.floor((y - t - headH - PAD * d) / (ROW * d));
        return i < 0 || i >= items.length ? -1 : i;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (closing) return true;
        int k = hit(e.getX(), e.getY());
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_MOVE:
                if (k != hot) {
                    if (k >= 0) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    hot = k;
                    invalidate();
                }
                break;
            case MotionEvent.ACTION_UP:
                hot = -1;
                if (k != -1) dismiss();
                if (k >= 0) pick.on(k);
                break;
            default:
                hot = -1;
                invalidate();
                break;
        }
        return true;
    }
}
