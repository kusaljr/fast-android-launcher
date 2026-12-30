package com.f22.iosshell;

import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RenderNode;
import android.os.Bundle;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Locale;

/**
 * Calendar: the Nepali patro, by Nepali (BS) or Gregorian (AD) months. A month that is swiped, what
 * the sky does on the chosen day, and the festivals of the year. Every date is computed in Rust (sky.rs), so it works offline and in any year
 * the month table covers.
 */
public final class CalendarActivity extends AppAct {
    static final DateTimeFormatter FULL = DateTimeFormatter.ofPattern("EEEE, d MMMM", Locale.ENGLISH),
            BRIEF = DateTimeFormatter.ofPattern("EEE, d MMM", Locale.ENGLISH),
            LONG = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH),
            SHORT = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH);

    private final View[] pages = new View[2];
    private Tabs tabs;
    MonthPage month;
    private FestivalPage festivals;
    private long today;
    /** Gregorian months, with the Nepali date as the small one, instead of the other way round. */
    boolean ad;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ad = getSharedPreferences("calendar", 0).getBoolean("ad", false);
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(T.group)); // behind the system bars too
        today = LocalDate.now().toEpochDay();
        FrameLayout host = new FrameLayout(this);
        host.setBackgroundColor(T.group);
        pages[0] = month = new MonthPage(this);
        pages[1] = festivals = new FestivalPage(this);
        for (View p : pages) host.addView(p, new FrameLayout.LayoutParams(-1, -1));
        pages[1].setVisibility(View.GONE);
        tabs = new Tabs(this, new int[] {G.CALENDAR, G.STAR}, new String[] {"Calendar", "Festivals"}, T.red, this::select);
        host.addView(tabs, new FrameLayout.LayoutParams(-1, Tabs.height(), Gravity.BOTTOM));
        pushNow(host);
    }

    void select(int i) {
        for (int k = 0; k < pages.length; k++) pages[k].setVisibility(k == i ? View.VISIBLE : View.GONE);
        tabs.select(i);
        if (i == 1) festivals.show();
    }

    /** Changes the calendar; the chosen day stays the same one. */
    void era(boolean gregorian) {
        if (gregorian == ad) return;
        long epoch = month.epoch();
        ad = gregorian;
        getSharedPreferences("calendar", 0).edit().putBoolean("ad", ad).apply();
        int[] to = Patro.on(ad, epoch);
        month.grid.show(to[0], to[1], to[2], false);
        month.appear();
        festivals.era();
    }

    /** "14 Push 2083" in Nepali, or nothing where the table does not reach. */
    static String nepali(long epoch, boolean year) {
        Bs b = Bs.of(epoch);
        return b == null ? "" : Bs.num(b.day) + " " + Bs.MONTHS[b.month] + (year ? " " + Bs.num(b.year) : "");
    }

    /** Opens a day of the month page, from wherever one is. */
    void go(int year, int m, int day) {
        select(0);
        month.grid.show(year, m, day, false);
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
    }

    @Override
    protected void onResume() {
        super.onResume();
        long now = LocalDate.now().toEpochDay();
        if (now == today) return;
        today = now; // left open past midnight
        month.grid.today();
        festivals.stale();
    }

    /** "Today", "Tomorrow", "in 5 days", "3 days ago". */
    static String away(long epoch) {
        long n = ChronoUnit.DAYS.between(LocalDate.now(), LocalDate.ofEpochDay(epoch));
        return n == 0 ? "Today" : n == 1 ? "Tomorrow" : n == -1 ? "Yesterday" : n > 0 ? "in " + n + " days" : -n + " days ago";
    }

    /** A small sun: whole when it rises, and only a ring when it sets. */
    static void sun(Canvas c, float cx, float cy, float r, boolean up) {
        Ui.fill.setColor(T.orange);
        Ui.line.setColor(T.orange);
        Ui.line.setStrokeWidth(r * 0.28f);
        if (up) c.drawCircle(cx, cy, r * 0.52f, Ui.fill); else c.drawCircle(cx, cy, r * 0.42f, Ui.line);
        for (int i = 0; i < 8; i++) {
            double a = Math.PI * i / 4;
            float x = (float) Math.cos(a), y = (float) Math.sin(a);
            c.drawLine(cx + x * r * 0.82f, cy + y * r * 0.82f, cx + x * r, cy + y * r, Ui.line);
        }
    }

    /** One festival: a coloured bar, its names, and what goes at the right. */
    static void event(Canvas c, int id, float x, float w, float h, String right) {
        float d = U.d;
        boolean off = Patro.holiday(id);
        int col = off ? T.red : T.blue;
        Ui.fill.setColor(col);
        c.drawRoundRect(x, 9 * d, x + 4 * d, h - 9 * d, 2 * d, 2 * d, Ui.fill);
        Ui.font(13, U.regular, T.label2, Paint.Align.RIGHT);
        c.drawText(right, w - 16 * d, h / 2 - 2.5f * d, Ui.tp);
        float max = w - 16 * d - x - 14 * d, side = right.isEmpty() ? 0 : Ui.tp.measureText(right) + 10 * d;
        Ui.font(16.5f, U.medium, T.label);
        Ui.text(c, Patro.event(id), x + 14 * d, h / 2 - 2.5f * d, max - side);
        Ui.font(13, U.regular, T.label2);
        Ui.text(c, off ? Patro.english(id) + " · Holiday" : Patro.english(id), x + 14 * d, h / 2 + 15.5f * d, max);
    }
}

// ───────────────────────────── Month ─────────────────────────────

final class MonthPage extends LinearLayout {
    private final CalendarActivity a;
    final MonthGrid grid;
    private final Bar bar;
    private final ListV list;
    private Patro.Month m;
    private int day;
    private final ArrayList<Integer> on = new ArrayList<>();

    MonthPage(CalendarActivity act) {
        super(act);
        a = act;
        setOrientation(VERTICAL);
        bar = new Bar(a, T.red);
        bar.left(G.CHEV_L, "", () -> a.push(new YearPage(a, m.year), false));
        grid = new MonthGrid(a, this::picked);
        bar.add(G.NONE, "Today", () -> grid.show(-1, 0, 0, true));
        bar.segments(new String[] {"BS", "AD"}, a.ad ? 1 : 0, k -> a.era(k == 1));
        list = new ListV(a, new Cells() {
            @Override
            int count() {
                return 3 + on.size();
            }

            @Override
            int height(int i) {
                return U.dp(i == 0 ? 10 : i == 1 ? 94 : i == 2 ? 46 : 58);
            }

            @Override
            boolean card(int i) {
                return i > 0;
            }

            @Override
            float sep(int i) {
                return i == 0 || i == count() - 1 ? -1 : U.dp(16);
            }

            @Override
            boolean pressable(int i) {
                return false;
            }

            @Override
            void draw(Canvas c, int i, float w, float h) {
                if (i == 1) sky(c, w, h);
                else if (i == 2) sun(c, w, h);
                else if (i > 2) CalendarActivity.event(c, on.get(i - 3), U.dp(16), w, h, "");
            }
        });
        list.padBottom = Tabs.height() + U.dp(8);
        addView(bar, new LayoutParams(-1, -2));
        addView(grid, new LayoutParams(-1, MonthGrid.height()));
        addView(list, new LayoutParams(-1, 0, 1));
        grid.today();
    }

    /** The chosen day, since 1970. */
    long epoch() {
        return m.first + day - 1;
    }

    /** The other calendar comes up out of the background. */
    void appear() {
        for (View v : new View[] {grid, list}) {
            v.animate().cancel();
            v.setAlpha(0);
            v.animate().alpha(1).setDuration(220).withLayer();
        }
    }

    private void picked(Patro.Month month, int d) {
        m = month;
        day = d;
        bar.left.text = Patro.num(m.ad, m.year);
        bar.invalidate();
        on.clear();
        for (int e : m.events) if (e >> 8 == d) on.add(e & 255);
        list.reload();
        list.toTop();
    }

    private void sky(Canvas c, float w, float h) {
        float d = U.d, x = 76 * d;
        Patro.Day s = Patro.day(m.first + day - 1);
        Patro.moon(c, 40 * d, h / 2, 22 * d, s.tithi);
        Ui.font(13, U.regular, T.label2, Paint.Align.RIGHT);
        String away = CalendarActivity.away(s.epoch);
        c.drawText(away, w - 16 * d, 29 * d, Ui.tp);
        float max = w - 26 * d - Ui.tp.measureText(away) - x;
        Ui.font(18, U.semi, T.label);
        String name;
        if (m.ad) {
            name = CalendarActivity.FULL.format(m.date(day));
            if (Ui.tp.measureText(name) > max) name = CalendarActivity.BRIEF.format(m.date(day));
        } else {
            name = Bs.DAYS[(m.lead + day - 1) % 7] + ", " + Bs.num(day) + " " + Bs.MONTHS[m.month];
        }
        Ui.text(c, name, x, 30 * d, max);
        Ui.font(14.5f, U.regular, T.label2);
        c.drawText(m.ad ? CalendarActivity.nepali(s.epoch, true) : CalendarActivity.LONG.format(m.date(day)), x, 51 * d, Ui.tp);
        Ui.font(15.5f, U.medium, T.label);
        String t = Patro.tithi(s.tithi);
        c.drawText(t, x, 74 * d, Ui.tp);
        float tw = Ui.tp.measureText(t);
        Ui.font(15.5f, U.regular, T.label2);
        Ui.text(c, "  ·  " + Patro.NAKSHATRA[s.nakshatra], x + tw, 74 * d, w - 16 * d - x - tw);
    }

    private void sun(Canvas c, float w, float h) {
        float d = U.d, cy = h / 2;
        Patro.Day s = Patro.day(m.first + day - 1);
        for (int k = 0; k < 2; k++) {
            float x = (k == 0 ? 16 * d : w / 2 + 6 * d);
            CalendarActivity.sun(c, x + 9 * d, cy, 9 * d, k == 0);
            Ui.font(15, U.regular, T.label2);
            String n = m.ad ? k == 0 ? "Sunrise" : "Sunset" : k == 0 ? "सूर्योदय" : "सूर्यास्त";
            c.drawText(n, x + 26 * d, cy + 5 * d, Ui.tp);
            float nw = Ui.tp.measureText(n);
            Ui.font(15.5f, U.medium, T.label);
            c.drawText(Patro.time(m.ad, k == 0 ? s.rise : s.set), x + 34 * d + nw, cy + 5 * d, Ui.tp);
        }
    }
}

/**
 * The month, swiped sideways. A month is some ninety small texts, too many for the GPU to lay out
 * twice in every frame, so each is one texture (a RenderNode with its own layer). The neighbours are
 * made while the month stands still, so a swipe only moves finished pictures. The chosen day is
 * drawn on top: choosing another one leaves the texture as it is.
 */
final class MonthGrid extends View {
    interface Pick {
        void on(Patro.Month m, int day);
    }

    private static final int TITLE = 48, HEAD = 24, ROWS = 324;
    private final CalendarActivity a;
    private final Pick pick;
    private final RenderNode[] nodes = {new RenderNode("month"), new RenderNode("month"), new RenderNode("month")};
    private final int[] held = {-1, -1, -1};
    private int cur, day;
    private float off;
    private VelocityTracker vt;
    private float downX, downY, base;
    private boolean drag, dead;
    private final int slop;

    private final U.Spring slide = new U.Spring() {
        @Override
        void on(float v, boolean done) {
            off = v;
            invalidate();
            if (done) ready();
        }
    };

    /** The day a month opens on: today, or its first. */
    private static int opens(Patro.Month m) {
        long n = LocalDate.now().toEpochDay() - m.first;
        return n >= 0 && n < m.days ? (int) n + 1 : 1;
    }

    private final Runnable next = this::ready;

    /** Records the months at either side, one a frame; their dates are worked out beside the main thread. */
    private void ready() {
        removeCallbacks(next);
        if (getWidth() == 0 || drag || slide.running) return;
        for (int i = cur + 1; i >= cur - 1; i -= 2) {
            if (i < 0 || i > last() || held(i)) continue;
            if (!Patro.known(a.ad, Patro.first(a.ad) + i / 12, i % 12)) {
                final int k = i;
                new Thread(() -> {
                    at(k);
                    post(next);
                }, "month").start();
                return;
            }
            record(i);
            invalidate();
            postOnAnimation(next);
            return;
        }
    }

    private boolean held(int i) {
        return held[i % 3] == i && nodes[i % 3].hasDisplayList();
    }

    private void record(int i) {
        RenderNode n = nodes[i % 3];
        n.setUseCompositingLayer(true, null);
        n.setPosition(0, 0, getWidth(), getHeight());
        paint(n.beginRecording(), i);
        n.endRecording();
        held[i % 3] = i;
    }

    static int height() {
        return U.dp(TITLE + HEAD + ROWS);
    }

    MonthGrid(CalendarActivity a, Pick pick) {
        super(a);
        this.a = a;
        this.pick = pick;
        slop = ViewConfiguration.get(a).getScaledTouchSlop();
        slide.k = 260;
        slide.eps = 0.4f;
    }

    private int last() {
        return (Patro.last(a.ad) - Patro.first(a.ad) + 1) * 12 - 1;
    }

    private Patro.Month at(int i) {
        return Patro.month(a.ad, Patro.first(a.ad) + i / 12, i % 12);
    }

    void today() {
        show(-1, 0, 0, false);
    }

    /** Year -1 is today. */
    void show(int year, int month, int d, boolean animate) {
        if (year < 0) {
            int[] now = Patro.on(a.ad, LocalDate.now().toEpochDay());
            year = now[0];
            month = now[1];
            d = now[2];
        }
        int to = (int) U.clamp((year - Patro.first(a.ad)) * 12 + month, 0, last()), was = cur;
        slide.stop();
        cur = to;
        day = d;
        off = 0;
        java.util.Arrays.fill(held, -1);
        if (animate && to != was && getWidth() > 0) {
            slide.snap(Integer.signum(to - was) * getWidth());
            off = slide.s[0];
            slide.to(0);
        }
        pick.on(at(cur), day);
        invalidate();
        postDelayed(next, 60);
    }

    private void turn(int by, float v) {
        int to = cur + by;
        if (to < 0 || to > last()) by = 0;
        slide.snap(off + by * getWidth());
        slide.s[1] = v;
        off = slide.s[0];
        if (by != 0) {
            Patro.Month m = at(to);
            cur = to;
            day = opens(m);
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            pick.on(m, day);
        }
        slide.to(0);
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        java.util.Arrays.fill(held, -1);
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), d = U.d, cw = (w - 16 * d) / 7;
        month(c, cur, off);
        // Drawn even while they are out of sight, once they are ready: that is what makes their textures.
        if (cur > 0 && (off > 0.5f || held(cur - 1))) month(c, cur - 1, off - w);
        if (cur < last() && (off < -0.5f || held(cur + 1))) month(c, cur + 1, off + w);
        for (int i = 0; i < 7; i++) {
            Ui.font(12.5f, U.semi, i == 6 ? U.alpha(T.red, 0.85f) : T.label2, Paint.Align.CENTER);
            c.drawText((a.ad ? Builtin.EN_HEAD : Bs.HEAD)[i], 8 * d + cw * (i + 0.5f), (TITLE + 15) * d, Ui.tp);
        }
        Ui.fill.setColor(T.sep);
        c.drawRect(0, (TITLE + HEAD) * d - 1, w, (TITLE + HEAD) * d, Ui.fill);
    }

    private void month(Canvas c, int i, float x) {
        int k = i % 3;
        c.save();
        c.translate(x, 0);
        if (c.isHardwareAccelerated()) {
            if (!held(i)) record(i);
            c.drawRenderNode(nodes[k]);
        } else {
            paint(c, i);
        }
        chosen(c, i);
        c.restore();
    }

    /** Where the number stands in its cell. A month of six weeks has lower ones, and closer lines. */
    private static float base(int rows, float ch) {
        return ch / 2 - (rows > 5 ? 4 : 6) * U.d;
    }

    private void chosen(Canvas c, int i) {
        Patro.Month m = at(i);
        if (m == null) return;
        int n = i == cur ? day : opens(m), cell = m.lead + n - 1;
        float d = U.d, cw = (getWidth() - 16 * d) / 7, ch;
        int rows = (m.lead + m.days + 6) / 7;
        ch = ROWS * d / rows;
        float cx = 8 * d + cw * (cell % 7 + 0.5f), by = (TITLE + HEAD) * d + ch * (cell / 7) + base(rows, ch);
        boolean today = m.first + n - 1 == LocalDate.now().toEpochDay();
        Ui.fill.setColor(today ? T.red : T.label);
        c.drawCircle(cx, by - 6.5f * d, (rows > 5 ? 14 : 15) * d, Ui.fill);
        Ui.font(19, U.semi, today ? 0xFFFFFFFF : T.dark ? 0xFF000000 : 0xFFFFFFFF, Paint.Align.CENTER);
        c.drawText(Patro.num(m.ad, n), cx, by, Ui.tp);
    }

    /** The months of the other calendar that this one lies across. */
    private static String across(Patro.Month m) {
        if (m.ad) {
            Bs from = Bs.of(m.first), to = Bs.of(m.first + m.days - 1);
            return from == null || to == null ? "" : Bs.MONTHS[from.month] + " \u2013 " + Bs.MONTHS[to.month] + " " + Bs.num(to.year);
        }
        LocalDate from = m.date(1), to = m.date(m.days);
        return CalendarActivity.SHORT.format(from) + " \u2013 " + CalendarActivity.SHORT.format(to) + " " + to.getYear();
    }

    private void paint(Canvas c, int i) {
        float w = getWidth(), d = U.d, cw = (w - 16 * d) / 7;
        Patro.Month m = at(i);
        if (m == null) return;
        Ui.font(32, U.bold, T.label);
        c.drawText(Patro.monthName(m.ad, m.month), 16 * d, 33 * d, Ui.tp);
        Ui.font(15, U.regular, T.label2, Paint.Align.RIGHT);
        c.drawText(across(m), w - 16 * d, 32 * d, Ui.tp);

        long now = LocalDate.now().toEpochDay();
        int rows = (m.lead + m.days + 6) / 7;
        float ch = ROWS * d / rows, top = (TITLE + HEAD) * d;
        for (int n = 1; n <= m.days; n++) {
            int cell = m.lead + n - 1;
            float cx = 8 * d + cw * (cell % 7 + 0.5f), y = top + ch * (cell / 7);
            if (cell % 7 == 0 && cell > 0) {
                Ui.fill.setColor(T.sep);
                c.drawRect(0, y, w, y + Math.max(1, 0.5f * d), Ui.fill);
            }
            float by = y + base(rows, ch); // the three lines sit in the middle of the cell
            boolean today = m.first + n - 1 == now;
            Ui.font(19, today ? U.semi : U.regular, today || m.off[n] ? T.red : T.label, Paint.Align.CENTER);
            c.drawText(Patro.num(m.ad, n), cx, by, Ui.tp);
            if (m.busy[n]) {
                Ui.fill.setColor(m.off[n] ? T.red : T.blue);
                c.drawCircle(cx + 17 * d, by - 14 * d, 2 * d, Ui.fill);
            }
            Ui.font(9.5f, U.regular, T.label2, Paint.Align.CENTER);
            Ui.tp.setColor(m.tithi[n] == 14 || m.tithi[n] == 29 ? T.label : T.label2);
            c.drawText(Patro.tithiShort(m.tithi[n]), cx, by + (rows > 5 ? 17 : 19.5f) * d, Ui.tp);
            Ui.font(10, U.regular, T.label2, Paint.Align.CENTER);
            Bs bs = m.ad ? Bs.of(m.first + n - 1) : null;
            c.drawText(!m.ad ? String.valueOf(m.date(n).getDayOfMonth()) : bs == null ? "" : Bs.num(bs.day), cx, by + (rows > 5 ? 27.5f : 31.5f) * d, Ui.tp);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                vt = VelocityTracker.obtain();
                vt.addMovement(e);
                downX = x;
                downY = y;
                drag = slide.running && Math.abs(off) > slop; // caught in flight
                dead = false;
                slide.stop();
                base = off;
                return true;
            case MotionEvent.ACTION_MOVE:
                if (vt == null) return true;
                vt.addMovement(e);
                if (!drag && !dead) {
                    float dx = Math.abs(x - downX), dy = Math.abs(y - downY);
                    if (dx > slop && dx > dy) {
                        drag = true;
                        base = off - (x - downX);
                    } else if (dy > slop) {
                        dead = true;
                    }
                }
                if (drag) {
                    off = base + x - downX;
                    boolean end = off > 0 ? cur == 0 : cur == last();
                    if (end) off = Math.signum(off) * Core.nativeRubber(Math.abs(off), getWidth());
                    off = U.clamp(off, -getWidth(), getWidth());
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (vt == null) return true;
                vt.addMovement(e);
                vt.computeCurrentVelocity(1000);
                float v = vt.getXVelocity();
                vt.recycle();
                vt = null;
                boolean swiped = drag;
                drag = false;
                if (swiped) {
                    float fling = 350 * U.d, half = getWidth() * 0.4f;
                    boolean up = e.getActionMasked() == MotionEvent.ACTION_UP;
                    int by = !up ? 0 : v < -fling && off < 0 || off < -half && v < fling ? 1
                            : v > fling && off > 0 || off > half && v > -fling ? -1 : 0;
                    turn(by, v);
                } else {
                    if (off != 0) turn(0, 0);
                    if (!dead && e.getActionMasked() == MotionEvent.ACTION_UP) tap(x, y);
                }
                return true;
            }
            default:
                return true;
        }
    }

    private void tap(float x, float y) {
        float d = U.d, top = (TITLE + HEAD) * d;
        Patro.Month m = at(cur);
        if (y < top || m == null) return;
        int rows = (m.lead + m.days + 6) / 7;
        int col = (int) U.clamp((x - 8 * d) / ((getWidth() - 16 * d) / 7), 0, 6), row = (int) ((y - top) / (ROWS * d / rows));
        int n = row * 7 + col - m.lead + 1;
        if (n < 1 || n > m.days || n == day) return;
        day = n;
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        pick.on(m, day);
        invalidate();
    }
}

// ───────────────────────────── Year ─────────────────────────────

/** Twelve small months; a tap opens one. */
final class YearPage extends LinearLayout {
    private final boolean ad;
    private int year;

    YearPage(CalendarActivity a, int y) {
        super(a);
        year = y;
        ad = a.ad;
        setOrientation(VERTICAL);
        setBackgroundColor(T.group);
        final Bar bar = new Bar(a, T.red).left(G.CHEV_L, "Back", a::pop).title(Patro.num(ad, year));
        final View v = new View(a) {
            private float downX, downY;

            @Override
            protected void onDraw(Canvas c) {
                float d = U.d, w = getWidth() - 20 * d, h = getHeight() - 12 * d;
                for (int i = 0; i < 12; i++) small(c, i, 10 * d + w / 3 * (i % 3), 6 * d + h / 4 * (i / 3), w / 3, h / 4);
            }

            @Override
            public boolean onTouchEvent(MotionEvent e) {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    downX = e.getX();
                    downY = e.getY();
                } else if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                    float dx = e.getX() - downX;
                    if (Math.abs(dx) < U.dp(12) && Math.abs(e.getY() - downY) < U.dp(12)) {
                        int i = (int) U.clamp(downX * 3 / getWidth(), 0, 2) + 3 * (int) U.clamp(downY * 4 / getHeight(), 0, 3);
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        int[] now = Patro.on(ad, LocalDate.now().toEpochDay());
                        a.go(year, i, now[0] == year && now[1] == i ? now[2] : 1);
                        a.pop();
                    } else if (Math.abs(dx) > U.dp(50)) {
                        turn(bar, this, dx < 0 ? 1 : -1);
                    }
                }
                return true;
            }
        };
        bar.add(G.CHEV_R, null, () -> turn(bar, v, 1));
        bar.add(G.CHEV_L, null, () -> turn(bar, v, -1));
        addView(bar, new LayoutParams(-1, -2));
        addView(v, new LayoutParams(-1, 0, 1));
    }

    private void turn(Bar bar, View v, int by) {
        int to = (int) U.clamp(year + by, Patro.first(ad), Patro.last(ad));
        if (to == year) return;
        year = to;
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        bar.title(Patro.num(ad, year));
        v.invalidate();
    }

    private void small(Canvas c, int i, float l, float t, float w, float h) {
        float d = U.d, in = 6 * d, cw = (w - 2 * in) / 7, ch = Math.min(18 * d, (h - 34 * d) / 6);
        Patro.Month m = Patro.month(ad, year, i);
        if (m == null) return;
        long now = LocalDate.now().toEpochDay();
        boolean here = now >= m.first && now < m.first + m.days;
        Ui.font(18, U.semi, here ? T.red : T.label);
        c.drawText(Patro.monthName(ad, i), l + in + 2 * d, t + 20 * d, Ui.tp);
        for (int n = 1; n <= m.days; n++) {
            int cell = m.lead + n - 1;
            float x = l + in + cw * (cell % 7 + 0.5f), y = t + 38 * d + ch * (cell / 7);
            boolean today = m.first + n - 1 == now;
            if (today) {
                Ui.fill.setColor(T.red);
                c.drawCircle(x, y - 3.4f * d, 7.6f * d, Ui.fill);
            }
            Ui.font(9.5f, U.medium, today ? 0xFFFFFFFF : m.off[n] ? T.red : T.label, Paint.Align.CENTER);
            c.drawText(Patro.num(ad, n), x, y, Ui.tp);
        }
    }
}

// ───────────────────────────── Festivals ─────────────────────────────

final class FestivalPage extends LinearLayout {
    private final CalendarActivity a;
    private final Bar bar;
    private final ListV list;
    private int year;
    private boolean ready;
    /** A month heading as -1 - month, or month << 16 | day << 8 | event. */
    private int[] rows = new int[0];

    FestivalPage(CalendarActivity act) {
        super(act);
        a = act;
        setOrientation(VERTICAL);
        year = Patro.on(a.ad, LocalDate.now().toEpochDay())[0];
        bar = new Bar(a, T.red).left(G.CHEV_L, null, () -> turn(-1));
        bar.add(G.CHEV_R, null, () -> turn(1));
        list = new ListV(a, new Cells() {
            @Override
            int count() {
                return rows.length + 1;
            }

            @Override
            int height(int i) {
                return U.dp(i == 0 ? 50 : rows[i - 1] < 0 ? 40 : 60);
            }

            @Override
            boolean card(int i) {
                return i > 0 && rows[i - 1] >= 0;
            }

            @Override
            float sep(int i) {
                return i > 0 && i < rows.length && rows[i - 1] >= 0 && rows[i] >= 0 ? U.dp(66) : -1;
            }

            @Override
            boolean pressable(int i) {
                return card(i);
            }

            @Override
            void tap(int i, float x, float y) {
                if (card(i)) a.go(year, rows[i - 1] >> 16, rows[i - 1] >> 8 & 255);
            }

            @Override
            void draw(Canvas c, int i, float w, float h) {
                float d = U.d;
                if (i == 0) {
                    Ui.font(32, U.bold, T.label);
                    c.drawText(a.ad ? "Festivals" : "चाडपर्व", 16 * d, 36 * d, Ui.tp);
                    return;
                }
                int r = rows[i - 1];
                if (r < 0) {
                    Ui.font(16, U.semi, T.label2);
                    c.drawText(Patro.monthName(a.ad, -1 - r), 20 * d, h - 10 * d, Ui.tp);
                    return;
                }
                Patro.Month m = Patro.month(a.ad, year, r >> 16);
                int n = r >> 8 & 255;
                boolean today = m.first + n - 1 == LocalDate.now().toEpochDay();
                Ui.font(22, U.medium, today || m.off[n] ? T.red : T.label, Paint.Align.CENTER);
                c.drawText(Patro.num(m.ad, n), 34 * d, 30 * d, Ui.tp);
                Ui.font(11, U.regular, T.label2, Paint.Align.CENTER);
                c.drawText(m.ad ? CalendarActivity.nepali(m.first + n - 1, false) : CalendarActivity.SHORT.format(m.date(n)), 34 * d, 47 * d, Ui.tp);
                CalendarActivity.event(c, r & 255, 66 * d, w, h, CalendarActivity.away(m.first + n - 1));
            }
        });
        list.padBottom = Tabs.height() + U.dp(8);
        list.still = true;
        addView(bar, new LayoutParams(-1, -2));
        addView(list, new LayoutParams(-1, 0, 1));
        bar.title(Patro.num(a.ad, year));
    }

    /** The other calendar was chosen: this year, in that one. */
    void era() {
        year = Patro.on(a.ad, LocalDate.now().toEpochDay())[0];
        rows = new int[0];
        list.reload();
        bar.title(Patro.num(a.ad, year));
        stale();
    }

    void stale() {
        ready = false;
        if (getVisibility() == VISIBLE) show();
    }

    private void turn(int by) {
        int to = (int) U.clamp(year + by, Patro.firstFest(a.ad), Patro.lastFest(a.ad));
        if (to == year) return;
        year = to;
        ready = false;
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        bar.title(Patro.num(a.ad, year));
        show();
    }

    /** A year is a few thousand positions of the Moon: worked out beside the main thread, then kept. */
    void show() {
        if (ready) return;
        ready = true;
        final int y = year;
        final boolean ad = a.ad;
        new Thread(() -> {
            final ArrayList<Integer> r = new ArrayList<>();
            int next = -1;
            long now = LocalDate.now().toEpochDay();
            for (int i = 0; i < 12; i++) {
                Patro.Month m = Patro.month(ad, y, i);
                if (m == null || m.nEvents == 0) continue;
                r.add(-1 - i);
                for (int e : m.events) {
                    if (next < 0 && m.first + (e >> 8) - 1 >= now) next = r.size();
                    r.add(i << 16 | e);
                }
            }
            final int at = next;
            a.ui.post(() -> {
                if (y != year || ad != a.ad) return;
                rows = new int[r.size()];
                for (int i = 0; i < rows.length; i++) rows[i] = r.get(i);
                list.reload();
                if (at > 1) list.scrollToRow(rows[at - 1] < 0 ? at : at + 1, false); else list.toTop();
            });
        }, "festivals").start();
    }
}
