package com.f22.iosshell;

import android.appwidget.AppWidgetProviderInfo;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.AbsListView;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** A full-screen layer above the home screen whose entrance is a Rust spring from 0 to 1. */
abstract class Overlay extends FrameLayout {
    final HomeActivity a;
    float p;
    /**
     * Home-layer alpha is 1 - p * homeFade (values above 1 make it vanish before the
     * overlay has fully arrived); dim is how dark the backdrop gets at p = 1.
     */
    float homeFade = 1.8f, dim = 0.4f;
    boolean closing;
    /** The entrance spring; below 1, damp lets it overshoot (see p). */
    float stiff = 340, damp = 1;

    private final U.Spring sp = new U.Spring() {
        @Override
        void on(float v, boolean done) {
            p = v;
            onP(U.clamp(v, 0, 1));
            if (done && closing) remove();
            else a.overlayProgress();
        }
    };

    Overlay(HomeActivity a) {
        super(a);
        this.a = a;
        setWillNotDraw(false);
    }

    void show() {
        a.host.addView(this, new LayoutParams(-1, -1));
        sp.k = stiff;
        sp.z = damp;
        sp.snap(0);
        onP(0);
        // Spend this frame on set-up (building these views, flattening the home layer);
        // start moving on the next one so the motion itself never carries that cost.
        a.overlayOpening();
        Choreographer.getInstance().postFrameCallback(t -> {
            if (!closing) sp.to(1);
        });
    }

    void dismiss() {
        if (closing) return;
        closing = true;
        onClosing();
        sp.k = 560;
        sp.z = 1;
        sp.to(0);
    }

    void dismissNow() {
        closing = true;
        onClosing();
        sp.stop();
        remove();
    }

    private void remove() {
        p = 0;
        onGone();
        a.host.removeView(this);
        a.overlayProgress();
    }

    void back() {
        dismiss();
    }

    void onClosing() {}

    void onGone() {}

    abstract void onP(float p);

    /** Fades apply per draw call instead of through an off-screen buffer. */
    @Override
    public boolean hasOverlappingRendering() {
        return false;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_UP) dismiss();
        return true;
    }
}

/** iOS context menu: the pressed icon lifts, a frosted card of actions springs out of it. */
final class MenuOverlay extends Overlay {
    static final class Entry {
        final String label;
        final int glyph;
        final Runnable run;
        int color = 0xFF000000;
        boolean check;

        Entry(String label, int glyph, Runnable run) {
            this.label = label;
            this.glyph = glyph;
            this.run = run;
        }
    }

    private final RectF anchor, card = new RectF();
    private final App app;
    private final ArrayList<Entry> entries;
    private final float rowH = U.dp(46);
    private final Path clip = new Path();
    private boolean above;
    private int hot = -1;

    MenuOverlay(HomeActivity a, RectF anchor, App app, ArrayList<Entry> entries) {
        super(a);
        this.anchor = anchor;
        this.app = app;
        this.entries = entries;
        homeFade = 0.42f;
        dim = 0.34f;
        float w = U.dp(270), h = entries.size() * rowH, m = U.dp(12);
        float x = anchor.left;
        if (x + w > a.W - m) x = anchor.right - w;
        x = U.clamp(x, m, a.W - m - w);
        float y = anchor.bottom + U.dp(12);
        if (y + h > a.H - a.botInset - m) {
            y = anchor.top - U.dp(12) - h;
            above = true;
        }
        y = U.clamp(y, a.topInset + m, a.H - a.botInset - m - h);
        card.set(x, y, x + w, y + h);
        clip.addRoundRect(card, U.dp(14), U.dp(14), Path.Direction.CW);
    }

    @Override
    void onP(float p) {
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        float q = U.clamp(p, 0, 1.2f);
        if (app != null) {
            a.drawApp(c, app, anchor.left, anchor.top, anchor.width(), 1 + 0.07f * q, 0, false, false, false);
        }
        float s = 0.35f + 0.65f * q;
        c.saveLayerAlpha(card.left - 4, card.top - 4, card.right + 4, card.bottom + 4, Math.round(255 * U.clamp(q * 1.3f, 0, 1)));
        c.scale(s, s, U.clamp(anchor.centerX(), card.left, card.right), above ? card.bottom : card.top);
        U.glass(c, this, card, U.dp(14), 0xE0F4F4F8, null);
        c.clipPath(clip);
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            float t = card.top + i * rowH;
            if (i == hot) {
                U.fill.setColor(0x1F000000);
                c.drawRect(card.left, t, card.right, t + rowH, U.fill);
            }
            U.text.setTypeface(U.regular);
            U.text.setTextSize(U.dp(16.5f));
            U.text.setColor(e.color);
            U.text.setTextAlign(Paint.Align.LEFT);
            c.drawText(e.label, card.left + U.dp(16), t + rowH / 2 + U.dp(6), U.text);
            float gx = card.right - U.dp(27), gy = t + rowH / 2;
            U.glyph(c, e.glyph, gx, gy, U.dp(19), e.color);
            if (e.check) U.glyph(c, U.G_CHECK, gx - U.dp(30), gy, U.dp(15), U.BLUE);
            if (i > 0) {
                U.fill.setColor(0x2E3C3C43);
                c.drawRect(card.left, t, card.right, t + Math.max(1f, U.d * 0.5f), U.fill);
            }
        }
        c.restore();
    }

    private int row(MotionEvent e) {
        if (!card.contains(e.getX(), e.getY())) return -1;
        return Math.min(entries.size() - 1, (int) ((e.getY() - card.top) / rowH));
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_MOVE:
                int r = row(e);
                if (r != hot) {
                    hot = r;
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_UP:
                int sel = row(e);
                hot = -1;
                dismiss();
                if (sel >= 0) {
                    performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                    entries.get(sel).run.run();
                }
                return true;
            default:
                hot = -1;
                invalidate();
                return true;
        }
    }
}

/** Icons + labels on a 4-column grid; used by Spotlight suggestions and category folders. */
final class AppGrid extends View {
    private final HomeActivity a;
    private final Overlay owner;
    private List<App> apps = Collections.emptyList();
    private final RectF rc = new RectF();
    /** No card of its own: the owner draws one. */
    boolean bare;
    final float side = U.dp(14), rowH = U.icon + U.dp(36), padTop = U.dp(20);
    private final int slop;
    private float sx, sy;
    private boolean moved, longFired;
    private int max = Integer.MAX_VALUE;

    private final Runnable longPress = this::fireLongPress;

    private void fireLongPress() {
        int i = index(sx, sy);
        if (i < 0) return;
        longFired = true;
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        int[] o = new int[2];
        getLocationInWindow(o);
        final App app = apps.get(i);
        final float l = o[0] + left(i), t = o[1] + top(i);
        owner.dismiss();
        a.ui.postDelayed(() -> a.showAppMenu(app, l, t, U.icon, HomeActivity.SRC_LIB), 220);
    }

    AppGrid(HomeActivity a, Overlay owner) {
        super(a);
        this.a = a;
        this.owner = owner;
        slop = ViewConfiguration.get(a).getScaledTouchSlop();
    }

    void set(List<App> list, int max) {
        apps = list;
        this.max = max;
        requestLayout();
        invalidate();
    }

    int height() {
        return Math.round(padTop + (n() + 3) / 4 * rowH + U.dp(2));
    }

    private int n() {
        return Math.min(apps.size(), max);
    }

    private float cell() {
        return (getWidth() - 2 * side) / 4f;
    }

    private float left(int i) {
        return side + (i % 4) * cell() + (cell() - U.icon) / 2;
    }

    private float top(int i) {
        return padTop + (i / 4) * rowH;
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        setMeasuredDimension(MeasureSpec.getSize(wSpec), height());
    }

    @Override
    protected void onDraw(Canvas c) {
        if (!bare) {
            rc.set(side, 0, getWidth() - side, getHeight());
            U.fill.setColor(0x33FFFFFF);
            c.drawRoundRect(rc, U.dp(30), U.dp(30), U.fill);
            U.stroke.setColor(0x24FFFFFF);
            U.stroke.setStrokeWidth(Math.max(1f, U.d * 0.7f));
            c.drawRoundRect(rc, U.dp(30), U.dp(30), U.stroke);
        }
        for (int i = 0; i < n(); i++) {
            a.drawApp(c, apps.get(i), left(i), top(i), U.icon, 1, 0, true, false, false);
        }
    }

    private int index(float x, float y) {
        if (x < side || x >= getWidth() - side || y < padTop - U.dp(8)) return -1;
        int i = (int) ((y - padTop + U.dp(8)) / rowH) * 4 + (int) ((x - side) / cell());
        return i >= 0 && i < n() ? i : -1;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                sx = e.getX();
                sy = e.getY();
                moved = longFired = false;
                postDelayed(longPress, 430);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (!moved && Math.hypot(e.getX() - sx, e.getY() - sy) > slop) {
                    moved = true;
                    removeCallbacks(longPress);
                }
                return true;
            case MotionEvent.ACTION_UP:
                removeCallbacks(longPress);
                int i = index(sx, sy);
                if (!moved && !longFired && i >= 0) a.launch(apps.get(i), this, left(i), top(i), U.icon);
                return true;
            default:
                removeCallbacks(longPress);
                return true;
        }
    }
}

/** One line in a Spotlight / widget-picker list, drawn as a segment of a grouped glass card. */
final class Row extends View {
    static final int HEADER = 0, APP = 1, WIDGET = 2;

    static final class Data {
        int type;
        String title, sub;
        App app;
        boolean first, last, top;
        AppWidgetProviderInfo info;
        int builtin = -1;
        List<App> grid;
    }

    private final HomeActivity a;
    Data d;
    private final Path seg = new Path();
    private final RectF rc = new RectF();
    private final float[] radii = new float[8];

    Row(HomeActivity a) {
        super(a);
        this.a = a;
    }

    void bind(Data d) {
        this.d = d;
        requestLayout();
        invalidate();
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        int h = d == null ? 0 : d.type == HEADER ? U.dp(44) : d.top ? U.dp(70) : U.dp(58);
        setMeasuredDimension(MeasureSpec.getSize(wSpec), h);
    }

    @Override
    protected void drawableStateChanged() {
        super.drawableStateChanged();
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        if (d == null) return;
        float w = getWidth(), h = getHeight(), side = U.dp(16);
        if (d.type == HEADER) {
            U.text.setTypeface(U.semi);
            U.text.setTextSize(U.dp(14));
            U.text.setColor(0xA6FFFFFF);
            U.text.setTextAlign(Paint.Align.LEFT);
            c.drawText(d.title, side + U.dp(6), h - U.dp(9), U.text);
            return;
        }
        float r = U.dp(16);
        java.util.Arrays.fill(radii, 0);
        if (d.first) radii[0] = radii[1] = radii[2] = radii[3] = r;
        if (d.last) radii[4] = radii[5] = radii[6] = radii[7] = r;
        rc.set(side, 0, w - side, h);
        seg.rewind();
        seg.addRoundRect(rc, radii, Path.Direction.CW);
        U.fill.setColor(isPressed() ? 0x57FFFFFF : 0x2BFFFFFF);
        c.drawPath(seg, U.fill);

        float is = d.top ? U.dp(46) : U.dp(38), il = side + U.dp(12), it = (h - is) / 2;
        if (d.builtin >= 0) {
            float full = U.dp(168), k = is / full;
            c.save();
            c.translate(il, it);
            c.scale(k, k);
            U.path.rewind();
            U.path.addRoundRect(0, 0, full, full, U.dp(34), U.dp(34), Path.Direction.CW);
            c.clipPath(U.path);
            Builtin.draw(c, d.builtin, full, full, night(), 82, false);
            c.restore();
        } else if (d.app != null) {
            a.drawApp(c, d.app, il, it, is, 1, 0, false, false, false);
        } else {
            c.save();
            c.translate(il, it);
            c.scale(is / U.icon, is / U.icon);
            U.fill.setColor(0x40FFFFFF);
            c.drawPath(U.squircle, U.fill);
            c.restore();
        }
        float tx = il + is + U.dp(12), right = w - side - U.dp(d.type == WIDGET ? 34 : 14);
        U.text.setTextAlign(Paint.Align.LEFT);
        U.text.setTypeface(d.top ? U.semi : U.regular);
        U.text.setTextSize(U.dp(17));
        U.text.setColor(0xFFFFFFFF);
        CharSequence title = TextUtils.ellipsize(d.title, U.text, right - tx, TextUtils.TruncateAt.END);
        boolean two = d.sub != null;
        c.drawText(title, 0, title.length(), tx, h / 2 + (two ? -U.dp(2) : U.dp(6)), U.text);
        if (two) {
            U.text.setTypeface(U.regular);
            U.text.setTextSize(U.dp(13));
            U.text.setColor(0x99EBEBF5);
            CharSequence sub = TextUtils.ellipsize(d.sub, U.text, right - tx, TextUtils.TruncateAt.END);
            c.drawText(sub, 0, sub.length(), tx, h / 2 + U.dp(16), U.text);
        }
        if (d.type == WIDGET) U.glyph(c, U.G_NEXT, w - side - U.dp(18), h / 2, U.dp(14), 0x80EBEBF5);
        if (!d.last) {
            U.fill.setColor(0x26FFFFFF);
            c.drawRect(tx, h - Math.max(1f, U.d * 0.5f), w - side, h, U.fill);
        }
    }

    boolean night() {
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }
}

/** Adapter over {@link Row.Data}; a row whose {@code grid} is set becomes an {@link AppGrid}. */
final class Rows extends BaseAdapter {
    private final HomeActivity a;
    private final Overlay owner;
    final ArrayList<Row.Data> data = new ArrayList<>();

    Rows(HomeActivity a, Overlay owner) {
        this.a = a;
        this.owner = owner;
    }

    Row.Data add(int type, String title, String sub, App app) {
        Row.Data d = new Row.Data();
        d.type = type;
        d.title = title;
        d.sub = sub;
        d.app = app;
        data.add(d);
        return d;
    }

    /** Marks the first/last row of each run so groups get rounded ends. */
    void group() {
        for (int i = 0; i < data.size(); i++) {
            Row.Data d = data.get(i);
            if (d.type == Row.HEADER || d.grid != null) continue;
            Row.Data prev = i > 0 ? data.get(i - 1) : null, next = i + 1 < data.size() ? data.get(i + 1) : null;
            d.first = prev == null || prev.type == Row.HEADER || prev.grid != null;
            d.last = next == null || next.type == Row.HEADER || next.grid != null;
        }
        notifyDataSetChanged();
    }

    @Override
    public int getCount() {
        return data.size();
    }

    @Override
    public Row.Data getItem(int i) {
        return data.get(i);
    }

    @Override
    public long getItemId(int i) {
        return i;
    }

    @Override
    public int getViewTypeCount() {
        return 2;
    }

    @Override
    public int getItemViewType(int i) {
        return data.get(i).grid != null ? 1 : 0;
    }

    @Override
    public boolean isEnabled(int i) {
        Row.Data d = data.get(i);
        return d.type != Row.HEADER && d.grid == null;
    }

    @Override
    public boolean areAllItemsEnabled() {
        return false;
    }

    @Override
    public View getView(int i, View v, ViewGroup parent) {
        Row.Data d = data.get(i);
        if (d.grid != null) {
            AppGrid g = v instanceof AppGrid ? (AppGrid) v : new AppGrid(a, owner);
            g.set(d.grid, 8);
            return g;
        }
        Row r = v instanceof Row ? (Row) v : new Row(a);
        r.bind(d);
        return r;
    }

    static ListView list(HomeActivity a, Rows rows) {
        ListView lv = new ListView(a);
        lv.setDivider(null);
        lv.setDividerHeight(0);
        lv.setSelector(new ColorDrawable(0));
        lv.setVerticalScrollBarEnabled(false);
        lv.setClipToPadding(false);
        lv.setCacheColorHint(0);
        lv.setAdapter(rows);
        return lv;
    }
}

/**
 * Spotlight: every keystroke goes through the Rust fuzzy scorer; Enter opens the top hit.
 * In A-Z mode (opened from the App Library) an empty query lists every app alphabetically.
 */
final class Spotlight extends Overlay {
    private final boolean az;
    private final EditText et;
    private final ListView lv;
    private final Rows rows;
    private final FrameLayout bar;
    private App topHit;
    private float sx, sy;
    private boolean tap, scrolling;

    Spotlight(final HomeActivity a, boolean az) {
        super(a);
        this.az = az;
        dim = 0.46f;

        bar = new FrameLayout(a);
        et = new EditText(a);
        GradientDrawable field = new GradientDrawable();
        field.setColor(0x38FFFFFF);
        field.setCornerRadius(U.dp(12));
        et.setBackground(field);
        et.setTextColor(0xFFFFFFFF);
        et.setHintTextColor(0x99EBEBF5);
        et.setHint(az ? "App Library" : "Search");
        et.setTextSize(TypedValue.COMPLEX_UNIT_PX, U.dp(17));
        et.setTypeface(U.regular);
        et.setSingleLine(true);
        et.setGravity(Gravity.CENTER_VERTICAL);
        et.setPadding(U.dp(36), 0, U.dp(12), 0);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        et.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        et.setOnEditorActionListener((v, action, ev) -> {
            if (topHit != null) a.launch(topHit, et, 0, 0, et.getHeight());
            return true;
        });
        et.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int st, int c, int af) {}

            @Override
            public void onTextChanged(CharSequence s, int st, int b, int c) {}

            @Override
            public void afterTextChanged(Editable s) {
                query(s.toString());
            }
        });
        FrameLayout.LayoutParams fl = new FrameLayout.LayoutParams(-1, -1);
        fl.leftMargin = U.dp(16);
        fl.rightMargin = U.dp(86);
        bar.addView(et, fl);
        TextView cancel = new TextView(a);
        cancel.setText("Cancel");
        cancel.setTextColor(U.BLUE);
        cancel.setTextSize(TypedValue.COMPLEX_UNIT_PX, U.dp(17));
        cancel.setTypeface(U.regular);
        cancel.setGravity(Gravity.CENTER);
        cancel.setOnClickListener(v -> dismiss());
        bar.addView(cancel, new FrameLayout.LayoutParams(U.dp(86), -1, Gravity.RIGHT));

        rows = new Rows(a, this);
        lv = Rows.list(a, rows);
        lv.setOnItemClickListener((p, v, i, id) -> {
            Row.Data d = rows.getItem(i);
            if (d.app != null) a.launch(d.app, v, U.dp(28), (v.getHeight() - U.dp(38)) / 2f, U.dp(38));
        });
        lv.setOnItemLongClickListener((p, v, i, id) -> {
            final Row.Data d = rows.getItem(i);
            if (d.app == null) return false;
            int[] o = new int[2];
            v.getLocationInWindow(o);
            final float l = o[0] + U.dp(28), t = o[1] + (v.getHeight() - U.dp(38)) / 2f;
            dismiss();
            a.ui.postDelayed(() -> a.showAppMenu(d.app, l, t, U.dp(38), HomeActivity.SRC_LIB), 220);
            return true;
        });

        lv.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(AbsListView v, int state) {
                scrolling = state != SCROLL_STATE_IDLE;
            }

            @Override
            public void onScroll(AbsListView v, int first, int visible, int total) {}
        });

        FrameLayout.LayoutParams bl = new FrameLayout.LayoutParams(-1, U.dp(38), Gravity.TOP);
        bl.topMargin = a.topInset + U.dp(10);
        addView(bar, bl);
        FrameLayout.LayoutParams ll = new FrameLayout.LayoutParams(-1, -1);
        ll.topMargin = a.topInset + U.dp(56);
        addView(lv, ll);
        lv.setPadding(0, 0, 0, a.botInset + U.dp(16));
        query("");
    }

    @Override
    void show() {
        super.show();
        et.requestFocus();
        et.post(() -> {
            WindowInsetsController ic = et.getWindowInsetsController();
            if (ic != null && !closing) ic.show(WindowInsets.Type.ime());
        });
    }

    /**
     * A tap on blank space closes Spotlight, as on iOS. Watched here because the list swallows
     * touches over its whole area; drags and the touch that stops a fling don't count.
     */
    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                sx = e.getX();
                sy = e.getY();
                tap = !scrolling && blank(sx, sy);
                break;
            case MotionEvent.ACTION_MOVE:
                if (Math.hypot(e.getX() - sx, e.getY() - sy) > ViewConfiguration.get(a).getScaledTouchSlop()) tap = false;
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                tap = false;
                break;
            case MotionEvent.ACTION_UP:
                if (tap) {
                    // Cancel rather than release, so a row's side margin doesn't launch its app.
                    e.setAction(MotionEvent.ACTION_CANCEL);
                    super.dispatchTouchEvent(e);
                    dismiss();
                    return true;
                }
                break;
        }
        return super.dispatchTouchEvent(e);
    }

    /** Outside the search field, Cancel, the result rows and the suggestions card. */
    private boolean blank(float x, float y) {
        for (int i = 0; i < bar.getChildCount(); i++) {
            View v = bar.getChildAt(i);
            float vx = x - bar.getLeft() - v.getLeft(), vy = y - bar.getTop() - v.getTop();
            if (vx >= 0 && vx < v.getWidth() && vy >= 0 && vy < v.getHeight()) return false;
        }
        int i = y < lv.getTop() ? -1 : lv.pointToPosition((int) x, (int) y - lv.getTop());
        if (i < 0) return true;
        Row.Data d = rows.getItem(i);
        // The single-letter A-Z headings are part of the list, not blank space.
        if (d.type == Row.HEADER) return d.title.length() > 1;
        float side = U.dp(d.grid != null ? 14 : 16);
        return x < side || x >= getWidth() - side;
    }

    /** dispatchTouchEvent decides; this overrides Overlay's dismiss on any release. */
    @Override
    public boolean onTouchEvent(MotionEvent e) {
        return true;
    }

    @Override
    void onClosing() {
        WindowInsetsController ic = getWindowInsetsController();
        if (ic != null) ic.hide(WindowInsets.Type.ime());
        et.clearFocus();
    }

    @Override
    public WindowInsets onApplyWindowInsets(WindowInsets in) {
        int ime = in.getInsets(WindowInsets.Type.ime()).bottom;
        lv.setPadding(0, 0, 0, Math.max(ime, a.botInset) + U.dp(16));
        return in;
    }

    @Override
    void onP(float p) {
        setAlpha(p);
        setTranslationY(Math.round((1 - p) * U.dp(14)));
    }

    @Override
    protected void dispatchDraw(Canvas c) {
        super.dispatchDraw(c);
        U.glyph(c, U.G_SEARCH, U.dp(16 + 19), bar.getTop() + bar.getHeight() / 2f, U.dp(15), 0x99EBEBF5);
    }

    private void query(String q) {
        rows.data.clear();
        topHit = null;
        q = q.trim();
        if (q.isEmpty()) {
            if (az) {
                char letter = 0;
                for (App app : a.apps) {
                    char ch = app.label.isEmpty() ? '#' : Character.toUpperCase(app.label.charAt(0));
                    if (!Character.isLetter(ch)) ch = '#';
                    if (ch != letter) {
                        letter = ch;
                        rows.add(Row.HEADER, String.valueOf(ch), null, null);
                    }
                    rows.add(Row.APP, app.label, null, app);
                }
            } else if (!a.apps.isEmpty()) {
                rows.add(Row.HEADER, "Suggestions", null, null);
                Row.Data g = rows.add(Row.APP, null, null, null);
                g.grid = a.ranked(a.apps);
            }
        } else {
            int[] hits = Core.nativeSearchApps(a.labels, a.pkgs, q);
            if (hits.length == 0) {
                rows.add(Row.HEADER, "No Results for \u201C" + q + "\u201D", null, null);
            } else {
                topHit = a.apps.get(hits[0]);
                rows.add(Row.HEADER, "Top Hit", null, null);
                rows.add(Row.APP, topHit.label, HomeActivity.CATS[topHit.cat], topHit).top = true;
                if (hits.length > 1) rows.add(Row.HEADER, "Applications", null, null);
                for (int i = 1; i < hits.length && i < 40; i++) {
                    App app = a.apps.get(hits[i]);
                    rows.add(Row.APP, app.label, null, app);
                }
            }
        }
        rows.group();
        lv.setSelection(0);
    }
}

/**
 * An App Library category opened up. Its card lifts off the wall and grows into a panel in the
 * middle of the screen while its icons fly out to their places in the grid; closing puts it all
 * back. Every frame of that is home.rs's folder(); at rest the icons are a plain scrolling grid.
 */
final class FolderOverlay extends Overlay {
    private final LibraryView.Cat cat;
    private final ScrollView sv;
    private final AppGrid grid;
    private final float[] geo = new float[17], f;
    private final int n;

    FolderOverlay(HomeActivity a, LibraryView.Cat cat, float[] card) {
        super(a);
        this.cat = cat;
        dim = 0.28f;
        stiff = 300;
        damp = 0.8f;
        n = Math.min(cat.apps.size(), Core.FOLDER_MAX);
        f = new float[Core.FOLDER_HEAD + 3 * n];
        grid = new AppGrid(a, this);
        grid.bare = true;
        grid.set(cat.apps, Integer.MAX_VALUE);
        int w = a.host.getWidth(), h = a.host.getHeight(), side = Math.round(grid.side);
        // Centred, but the title above it must stay clear of the status bar.
        int top = a.topInset + Math.round(U.dp(84)), room = h - top - a.botInset - Math.round(U.dp(36));
        int tall = Math.min(grid.height(), room), y = Math.max(top, (h - tall) / 2);
        System.arraycopy(card, 0, geo, 0, 7);
        geo[7] = side;
        geo[8] = y;
        geo[9] = w - side;
        geo[10] = y + tall;
        geo[11] = U.dp(30);
        geo[12] = (w - 2 * grid.side) / 4f;
        geo[13] = U.icon;
        geo[14] = grid.padTop;
        geo[15] = grid.rowH;

        sv = new ScrollView(a);
        sv.setVerticalScrollBarEnabled(false);
        sv.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View v, Outline o) {
                o.setRoundRect(side, 0, v.getWidth() - side, v.getHeight(), U.dp(30));
            }
        });
        sv.setClipToOutline(true);
        sv.addView(grid, new ScrollView.LayoutParams(-1, -2));
        LayoutParams lp = new LayoutParams(-1, tall, Gravity.TOP);
        lp.topMargin = y;
        addView(sv, lp);
    }

    @Override
    void show() {
        super.show();
        a.ws.lib.lift(cat);
    }

    @Override
    void onGone() {
        a.ws.lib.lift(null);
    }

    private boolean resting() {
        return p == 1 && !closing;
    }

    @Override
    void onP(float clamped) {
        // Transparent rather than gone: a quick finger may tap an app before everything has settled.
        sv.setAlpha(resting() ? 1 : 0);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        geo[16] = sv.getScrollY();
        int m = Core.nativeFolder(p, n, geo, f);
        U.r.set(f[0], f[1], f[2], f[3]);
        U.fill.setColor(0x3DFFFFFF);
        c.drawRoundRect(U.r, f[4], f[4], U.fill);
        U.stroke.setColor(0x26FFFFFF);
        U.stroke.setStrokeWidth(Math.max(1f, U.d * 0.7f));
        c.drawRoundRect(U.r, f[4], f[4], U.stroke);
        if (f[5] > 0.01f) {
            U.text.setTypeface(U.bold);
            U.text.setTextSize(U.dp(30));
            U.text.setColor(U.alpha(0xFFFFFFFF, f[5]));
            U.text.setTextAlign(Paint.Align.CENTER);
            c.drawText(cat.name, getWidth() / 2f, f[1] - U.dp(20) + f[6] * U.dp(18), U.text);
        }
        if (resting()) return;
        c.save();
        if (grid.height() > geo[10] - geo[8] + 1) c.clipRect(0, f[1], getWidth(), f[3]); // more than fits
        int ink = U.label.getColor();
        for (int i = m - 1; i >= 0; i--) { // the first ones, which come out of the card, on top
            int k = Core.FOLDER_HEAD + 3 * i;
            float x = f[k], y = f[k + 1], s = f[k + 2];
            if (s < 1 || y > getHeight() || y + s < 0) continue;
            App app = cat.apps.get(i);
            a.drawApp(c, app, x, y, s, 1, 0, false, false, false);
            if (f[7] > 0.01f) {
                U.label.setColor(U.alpha(ink, f[7]));
                a.drawLabel(c, app, x + s / 2, y + s + U.dp(17.5f));
            }
        }
        U.label.setColor(ink);
        c.restore();
    }
}

/**
 * Widget gallery sheet. Lists the launcher's own iOS widgets and every AppWidget provider
 * installed on the phone; picking one shows a preview with a Small / Medium / Large choice.
 */
final class WidgetSheet extends Overlay {
    private final Panel panel;
    private final ListView lv;
    private final Rows rows;
    private final Detail detail;
    private final int topGap;

    WidgetSheet(final HomeActivity a) {
        super(a);
        homeFade = 0.5f;
        dim = 0.5f;
        topGap = a.topInset + U.dp(44);
        panel = new Panel();
        rows = new Rows(a, this);
        rows.add(Row.HEADER, "Built-in Widgets", null, null);
        for (int k = 0; k < Builtin.NAMES.length; k++) {
            rows.add(Row.WIDGET, Builtin.NAMES[k], Builtin.SUBS[k], null).builtin = k;
        }
        ArrayList<Row.Data> real = new ArrayList<>();
        try {
            for (AppWidgetProviderInfo info : a.widgets.getInstalledProviders()) {
                Row.Data d = new Row.Data();
                d.type = Row.WIDGET;
                d.info = info;
                String pkg = info.provider.getPackageName();
                for (App app : a.apps) {
                    if (app.pkg.equals(pkg)) {
                        d.app = app;
                        break;
                    }
                }
                String label = info.loadLabel(a.getPackageManager());
                d.title = label == null ? pkg : label;
                d.sub = (d.app != null ? d.app.label + " \u00B7 " : "") + HomeActivity.SIZE_NAMES[guess(info)];
                real.add(d);
            }
        } catch (RuntimeException ignored) {
        }
        Collections.sort(real, (x, y) -> {
            int c = (x.app == null ? "~" : x.app.label).compareToIgnoreCase(y.app == null ? "~" : y.app.label);
            return c != 0 ? c : x.title.compareToIgnoreCase(y.title);
        });
        if (!real.isEmpty()) rows.add(Row.HEADER, "From Your Apps", null, null);
        rows.data.addAll(real);
        rows.group();

        lv = Rows.list(a, rows);
        lv.setPadding(0, 0, 0, a.botInset + U.dp(24));
        lv.setOnItemClickListener((p, v, i, id) -> open(rows.getItem(i)));
        detail = new Detail();
        detail.setVisibility(GONE);
        LayoutParams body = new LayoutParams(-1, -1);
        body.topMargin = U.dp(64);
        panel.addView(lv, body);
        panel.addView(detail, new LayoutParams(body));
        LayoutParams pl = new LayoutParams(-1, -1);
        pl.topMargin = topGap;
        addView(panel, pl);
    }

    /** Best-fit size for a provider from its declared cell span or minimum dp size. */
    private int guess(AppWidgetProviderInfo info) {
        float cw = a.cellW / U.d, ch = a.rowH / U.d;
        int cx = info.targetCellWidth > 0 ? info.targetCellWidth : (int) Math.ceil(info.minWidth / U.d / cw);
        int cy = info.targetCellHeight > 0 ? info.targetCellHeight : (int) Math.ceil(info.minHeight / U.d / ch);
        return cx <= 2 && cy <= 2 ? 0 : cy <= 2 ? 1 : 2;
    }

    private void open(Row.Data d) {
        if (d == null || d.type != Row.WIDGET) return;
        detail.d = d;
        detail.size = d.info != null ? guess(d.info) : 0;
        detail.preview = null;
        if (d.info != null) {
            try {
                detail.preview = d.info.loadPreviewImage(a, 0);
            } catch (RuntimeException ignored) {
            }
        }
        lv.setVisibility(GONE);
        detail.setVisibility(VISIBLE);
        detail.setAlpha(0);
        detail.animate().alpha(1).setDuration(160).start();
        panel.invalidate();
    }

    @Override
    void back() {
        if (detail.getVisibility() == VISIBLE && !closing) {
            detail.setVisibility(GONE);
            lv.setVisibility(VISIBLE);
            panel.invalidate();
        } else {
            dismiss();
        }
    }

    @Override
    void onP(float p) {
        panel.setTranslationY((1 - p) * (a.H - topGap));
    }

    private final class Panel extends FrameLayout {
        private final RectF rc = new RectF();

        Panel() {
            super(a);
            setWillNotDraw(false);
        }

        @Override
        protected void onDraw(Canvas c) {
            rc.set(0, 0, getWidth(), getHeight() + U.dp(60));
            U.fill.setColor(0xF51C1C1E);
            c.drawRoundRect(rc, U.dp(30), U.dp(30), U.fill);
            U.fill.setColor(0x5CEBEBF5);
            c.drawRoundRect(getWidth() / 2f - U.dp(18), U.dp(6), getWidth() / 2f + U.dp(18), U.dp(11), U.dp(3), U.dp(3), U.fill);
            if (detail.getVisibility() != VISIBLE) {
                U.text.setTypeface(U.bold);
                U.text.setTextSize(U.dp(22));
                U.text.setColor(0xFFFFFFFF);
                U.text.setTextAlign(Paint.Align.LEFT);
                c.drawText("Widgets", U.dp(22), U.dp(46), U.text);
            } else {
                U.glyph(c, U.G_BACK, U.dp(24), U.dp(38), U.dp(18), U.BLUE);
                U.text.setTypeface(U.regular);
                U.text.setTextSize(U.dp(17));
                U.text.setColor(U.BLUE);
                U.text.setTextAlign(Paint.Align.LEFT);
                c.drawText("Widgets", U.dp(34), U.dp(44), U.text);
            }
            float bx = getWidth() - U.dp(36), by = U.dp(38);
            U.fill.setColor(0x3D787880);
            c.drawCircle(bx, by, U.dp(15), U.fill);
            U.glyph(c, U.G_CLOSE, bx, by, U.dp(13), 0xB3EBEBF5);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_UP && e.getY() < U.dp(64)) {
                if (e.getX() > getWidth() - U.dp(64)) dismiss();
                else if (e.getX() < U.dp(120)) back();
            }
            return true;
        }
    }

    private final class Detail extends View {
        Row.Data d;
        int size;
        Drawable preview;
        private final RectF seg = new RectF(), add = new RectF(), box = new RectF();

        Detail() {
            super(a);
        }

        @Override
        protected void onDraw(Canvas c) {
            if (d == null) return;
            float w = getWidth(), h = getHeight();
            add.set(w / 2 - U.dp(120), h - a.botInset - U.dp(26) - U.dp(50), w / 2 + U.dp(120), h - a.botInset - U.dp(26));
            seg.set(U.dp(32), add.top - U.dp(26) - U.dp(36), w - U.dp(32), add.top - U.dp(26));
            float textTop = seg.top - U.dp(84);

            // Preview, laid out at the real proportions of the chosen size.
            float bw = a.blockW(HomeActivity.SIZES[size][0]), bh = a.blockH(HomeActivity.SIZES[size][1]);
            float k = Math.min(1f, Math.min((w - U.dp(56)) / bw, (textTop - U.dp(20)) / bh));
            float pw = bw * k, ph = bh * k, px = (w - pw) / 2, py = Math.max(U.dp(6), (textTop - ph) / 2);
            box.set(px, py, px + pw, py + ph);
            c.save();
            U.path.rewind();
            U.path.addRoundRect(box, U.dp(22) * k, U.dp(22) * k, Path.Direction.CW);
            c.clipPath(U.path);
            if (d.builtin >= 0) {
                c.translate(px, py);
                c.scale(k, k);
                boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
                Builtin.draw(c, d.builtin, bw, bh, night, 82, false);
            } else {
                c.drawColor(0x2EFFFFFF);
                if (preview != null && preview.getIntrinsicWidth() > 0) {
                    float iw = preview.getIntrinsicWidth(), ih = preview.getIntrinsicHeight();
                    float s = Math.min(pw * 0.92f / iw, ph * 0.92f / ih);
                    preview.setBounds(Math.round(box.centerX() - iw * s / 2), Math.round(box.centerY() - ih * s / 2),
                            Math.round(box.centerX() + iw * s / 2), Math.round(box.centerY() + ih * s / 2));
                    preview.draw(c);
                } else if (d.app != null) {
                    a.drawApp(c, d.app, box.centerX() - U.icon / 2f, box.centerY() - U.icon / 2f, U.icon, 1, 0, false, false, false);
                }
            }
            c.restore();

            U.text.setTextAlign(Paint.Align.CENTER);
            U.text.setTypeface(U.bold);
            U.text.setTextSize(U.dp(22));
            U.text.setColor(0xFFFFFFFF);
            CharSequence title = TextUtils.ellipsize(d.title, U.text, w - U.dp(48), TextUtils.TruncateAt.END);
            c.drawText(title, 0, title.length(), w / 2, textTop + U.dp(32), U.text);
            U.text.setTypeface(U.regular);
            U.text.setTextSize(U.dp(15));
            U.text.setColor(0x99EBEBF5);
            String sub = d.builtin >= 0 ? Builtin.SUBS[d.builtin] : d.app != null ? d.app.label : "";
            c.drawText(sub, w / 2, textTop + U.dp(56), U.text);

            U.fill.setColor(0x3D767680);
            c.drawRoundRect(seg, U.dp(9), U.dp(9), U.fill);
            float sw = seg.width() / 3;
            for (int i = 0; i < 3; i++) {
                if (i == size) {
                    U.fill.setColor(0xFF636366);
                    c.drawRoundRect(seg.left + i * sw + U.dp(2), seg.top + U.dp(2), seg.left + (i + 1) * sw - U.dp(2),
                            seg.bottom - U.dp(2), U.dp(7), U.dp(7), U.fill);
                }
                U.text.setTypeface(i == size ? U.semi : U.regular);
                U.text.setTextSize(U.dp(14));
                U.text.setColor(0xFFFFFFFF);
                c.drawText(HomeActivity.SIZE_NAMES[i], seg.left + (i + 0.5f) * sw, seg.centerY() + U.dp(5), U.text);
            }
            U.fill.setColor(U.BLUE);
            c.drawRoundRect(add, add.height() / 2, add.height() / 2, U.fill);
            U.text.setTypeface(U.semi);
            U.text.setTextSize(U.dp(17));
            float tw = U.text.measureText("Add Widget");
            U.glyph(c, U.G_PLUS, w / 2 - tw / 2 - U.dp(6), add.centerY(), U.dp(13), 0xFFFFFFFF);
            c.drawText("Add Widget", w / 2 + U.dp(8), add.centerY() + U.dp(6), U.text);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (e.getActionMasked() != MotionEvent.ACTION_UP || d == null) return true;
            float x = e.getX(), y = e.getY();
            if (seg.contains(x, y)) {
                size = Math.min(2, (int) ((x - seg.left) / (seg.width() / 3)));
                invalidate();
            } else if (add.contains(x, y)) {
                final Row.Data pick = d;
                final int s = size;
                dismiss();
                if (pick.builtin >= 0) a.addBuiltin(pick.builtin, s);
                else a.addWidget(pick.info, s);
            }
            return true;
        }
    }
}
