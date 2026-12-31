package com.f22.iosshell;

import android.graphics.Canvas;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.WindowInsets;
import android.view.WindowInsetsAnimation;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;

import java.util.List;

/**
 * The floating glass at the bottom of Notes: a search field, or the editor's tools, and a round button beside it.
 * It rides on the keyboard. Shapes and motion are Rust's (nativeNoteBar); this paints them.
 */
final class NoteDock extends FrameLayout implements Choreographer.FrameCallback {
    interface Host extends Liquid.Behind {
        void search(boolean on);

        void query(String q);

        /** The round button, while it is the pen. */
        void compose();

        void tool(int i);
    }

    private static final int O = Core.NOTE_OUT;
    private final AppAct a;
    private final Host host;
    /** What the capsule offers; null: a search field. */
    private final int[] tools;
    private final Liquid glass = new Liquid(U.dp(5));
    private final float[] s = new float[Core.NOTE_BAR];
    private EditText field;
    boolean searching;
    private boolean running, clear, riding, behindDirty = true;
    private int insetB, hot = -1, down = -1;
    private long last;

    NoteDock(AppAct act, int[] tools, boolean round, Host host) {
        super(act);
        a = act;
        this.tools = tools;
        this.host = host;
        setWillNotDraw(false);
        glass.tint(T.dark ? 0x8C26262A : 0x9EFFFFFF).look(14, 17, T.dark ? 1.5f : 1.3f);
        s[2] = tools == null ? 0 : tools.length;
        s[3] = round ? 1 : 0;
        if (tools == null) {
            field = Ui.field(act, 17, "Search", T.yellow);
            field.setHintTextColor(T.label2);
            field.setSingleLine(true);
            field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            field.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            field.setGravity(Gravity.CENTER_VERTICAL);
            field.setVisibility(INVISIBLE);
            field.setOnEditorActionListener((v, id, e) -> {
                a.hideKeyboard();
                return true;
            });
            field.addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence t, int st, int c, int af) {
                }

                @Override
                public void onTextChanged(CharSequence t, int st, int b, int c) {
                }

                @Override
                public void afterTextChanged(Editable t) {
                    clear = t.length() > 0;
                    invalidate();
                    if (searching) NoteDock.this.host.query(t.toString());
                }
            });
            addView(field, new LayoutParams(-1, -1));
        }
        setWindowInsetsAnimationCallback(new WindowInsetsAnimation.Callback(WindowInsetsAnimation.Callback.DISPATCH_MODE_STOP) {
            @Override
            public void onPrepare(WindowInsetsAnimation an) {
                if ((an.getTypeMask() & WindowInsets.Type.ime()) != 0) riding = true;
            }

            @Override
            public WindowInsets onProgress(WindowInsets in, List<WindowInsetsAnimation> all) {
                if (riding) lift(in.getInsets(WindowInsets.Type.ime()).bottom);
                return in;
            }

            @Override
            public void onEnd(WindowInsetsAnimation an) {
                if ((an.getTypeMask() & WindowInsets.Type.ime()) == 0) return;
                riding = false;
                lift(a.insetIme);
            }
        });
    }

    static int height() {
        return U.dp(76);
    }

    /** From its page's {@link Edge#edges}. */
    void edges(int bottom, int ime) {
        insetB = bottom;
        LayoutParams lp = (LayoutParams) getLayoutParams();
        if (lp.bottomMargin != bottom - U.dp(4)) {
            lp.bottomMargin = bottom - U.dp(4);
            requestLayout();
        }
        Core.nativeNoteBar(1, ime > 0 ? 1 : 0, 0, s);
        run();
        if (!riding) lift(ime);
    }

    private void lift(int ime) {
        setTranslationY(ime > insetB ? -(ime - insetB + U.dp(4)) : 0);
        invalidate();
    }

    @Override
    protected void onMeasure(int w, int h) {
        if (field != null) {
            // Where it comes to rest, once the keyboard is up.
            LayoutParams lp = (LayoutParams) field.getLayoutParams();
            lp.leftMargin = U.dp(14 + 44);
            lp.rightMargin = U.dp(14 + (s[3] > 0 ? 58 : 0) + 40);
        }
        super.onMeasure(w, MeasureSpec.makeMeasureSpec(height(), MeasureSpec.EXACTLY));
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        Core.nativeNoteBar(0, w, U.d, s);
    }

    void search(boolean on) {
        if (on == searching) return;
        searching = on;
        if (on) {
            field.setText("");
            field.setVisibility(VISIBLE);
            a.showKeyboard(field);
        } else {
            a.hideKeyboard();
            field.setVisibility(INVISIBLE);
            clear = false;
        }
        Core.nativeNoteBar(2, on ? 1 : 0, 0, s);
        host.search(on);
        run();
    }

    private void run() {
        invalidate();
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
        running = Core.nativeNoteBar(5, dt, 0, s) != 0 && isAttachedToWindow();
        if (field != null) field.setTranslationX(s[O] - s[O + 2] - U.dp(14));
        super.invalidate();
        if (running) Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        running = false;
        Choreographer.getInstance().removeFrameCallback(this);
    }

    private float toolX(int i) {
        return s[O] + (i - (tools.length - 1) / 2f) * 48 * U.d;
    }

    @Override
    public void invalidate() {
        behindDirty = true;
        super.invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        float d = U.d, cx = s[O], cy = s[O + 1], hw = s[O + 2], hh = s[O + 3], bx = s[O + 5], br = s[O + 7];
        if (!T.dark) {
            Ui.shadow(c, cx - hw + d, cy - hh + d, cx + hw - d, cy + hh - d, hh, 4 * d, 4.5f * d, 0.14f);
            if (br > 0) Ui.shadow(c, bx - br + d, cy - br + d, bx + br - d, cy + br - d, br, 4 * d, 4.5f * d, 0.14f);
        }
        glass.a(cx, cy, hw, hh, s[O + 4]).b(bx, cy, br, br, br, s[O + 10]);
        boolean dirty = behindDirty;
        behindDirty = false;
        glass.draw(c, getWidth(), getHeight(), 0, getTop() + getTranslationY(), host, dirty, false);
        int ink = T.dark ? 0xFFF2F2F7 : 0xFF1C1C1E;
        if (tools == null) {
            float l = cx - hw;
            G.draw(c, G.SEARCH, l + 25 * d, cy, 18 * d, ink);
            if (!searching) {
                Ui.font(17, U.regular, T.label2);
                c.drawText("Search", l + 44 * d, cy + 6 * d, Ui.tp);
            } else if (clear) {
                float x = cx + hw - 24 * d;
                Ui.fill.setColor(T.label2);
                c.drawCircle(x, cy, 9 * d, Ui.fill);
                G.draw(c, G.CLOSE, x, cy, 11 * d, T.dark ? 0xFF1C1C1E : 0xFFFFFFFF);
            }
        } else {
            for (int i = 0; i < tools.length; i++) G.draw(c, tools[i], toolX(i), cy, 23 * d, i == hot ? U.alpha(ink, 0.45f) : ink);
        }
        if (br <= 0) return;
        // The pen turns away and the cross turns in.
        float x = s[Core.NOTE_CROSS], pen = U.clamp(1 - 2 * x, 0, 1), cross = U.clamp(2 * x - 1, 0, 1);
        c.save();
        c.rotate(-90 * (pen > 0 ? -x : 1 - x), bx, cy);
        if (pen > 0) G.draw(c, G.COMPOSE, bx, cy, 22 * d * (0.6f + 0.4f * pen), U.alpha(ink, pen));
        if (cross > 0) G.draw(c, G.CLOSE, bx, cy, 21 * d * (0.6f + 0.4f * cross), U.alpha(ink, cross));
        c.restore();
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
        return !searching;
    }

    /** 0 the capsule, 1 the round button, -1 neither. */
    private int hit(float x, float y) {
        if (Math.abs(y - s[O + 1]) > s[O + 3] + U.dp(5)) return -1;
        if (s[O + 7] > 0 && Math.abs(x - s[O + 5]) < s[O + 7] + U.dp(5)) return 1;
        return Math.abs(x - s[O]) < s[O + 2] + U.dp(4) ? 0 : -1;
    }

    private int toolAt(float x) {
        return tools == null ? -1 : (int) U.clamp(Math.round((x - toolX(0)) / (48 * U.d)), 0, tools.length - 1);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                down = hit(x, y);
                if (down < 0) return false; // the page's
                hot = down == 0 ? toolAt(x) : -1;
                Core.nativeNoteBar(3, down, 0, s);
                run();
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (down < 0) return true;
                int k = down, tool = hot;
                down = hot = -1;
                Core.nativeNoteBar(4, k, 0, s);
                run();
                if (e.getActionMasked() != MotionEvent.ACTION_UP || hit(x, y) != k) return true;
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                if (k == 1 && searching) search(false);
                else if (k == 1) host.compose();
                else if (tools != null) host.tool(tool);
                else if (!searching) search(true);
                else if (clear && x > s[O] + s[O + 2] - U.dp(46)) field.setText("");
                else a.showKeyboard(field);
                return true;
            }
            default:
                return true;
        }
    }
}
