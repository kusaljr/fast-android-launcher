package com.f22.iosshell;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Paint;
import android.os.BatteryManager;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;

import java.time.LocalDate;
import java.time.format.TextStyle;
import java.util.Calendar;
import java.util.Locale;

/** Rounded 22dp card that every home-screen widget lives in. */
final class WidgetCard extends FrameLayout {
    static final ViewOutlineProvider ROUND = new ViewOutlineProvider() {
        @Override
        public void getOutline(View v, Outline o) {
            o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), U.dp(22));
        }
    };

    WidgetCard(Context c, View content) {
        super(c);
        setOutlineProvider(ROUND);
        setClipToOutline(true);
        addView(content, new LayoutParams(-1, -1));
    }
}

/** Launcher-drawn widgets in the stock iOS style: Calendar, Clock and Batteries. */
final class Builtin extends View {
    static final int CALENDAR = 0, CLOCK = 1, BATTERY = 2;
    static final String[] NAMES = {"Calendar", "Clock", "Batteries"};
    static final String[] SUBS = {"Nepali date, tithi and month", "Analog clock", "Device battery level"};

    final int kind;
    private final BatteryManager bm;

    Builtin(Context c, int kind) {
        super(c);
        this.kind = kind;
        bm = (BatteryManager) c.getSystemService(Context.BATTERY_SERVICE);
    }

    @Override
    protected void onDraw(Canvas c) {
        boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        int level = kind == BATTERY ? bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) : 0;
        draw(c, kind, getWidth(), getHeight(), night, level, bm.isCharging());
        if (kind == CLOCK) postInvalidateDelayed(HomeActivity.nextSecond());
        else postInvalidateDelayed(60000 - System.currentTimeMillis() % 60000);
    }

    static void draw(Canvas c, int kind, float w, float h, boolean night, int level, boolean charging) {
        switch (kind) {
            case CALENDAR:
                calendar(c, w, h, night);
                break;
            case CLOCK:
                clock(c, w, h);
                break;
            default:
                battery(c, w, h, night, level, charging);
                break;
        }
    }

    private static void t(float size, android.graphics.Typeface f, int color, Paint.Align al) {
        U.text.setTextSize(size);
        U.text.setTypeface(f);
        U.text.setColor(color);
        U.text.setTextAlign(al);
    }

    private static final String[] EN_HEAD = {"S", "M", "T", "W", "T", "F", "S"};

    private static void calendar(Canvas c, float w, float h, boolean night) {
        int bg = night ? 0xFF1C1C1E : 0xFFFFFFFF, fg = night ? 0xFFFFFFFF : 0xFF000000;
        int grey = night ? 0x99EBEBF5 : 0x993C3C43, red = night ? 0xFFFF453A : 0xFFFF3B30;
        c.drawColor(bg);
        float u = U.d, m = 16 * u;
        boolean wide = w > h * 1.4f, tall = !wide && h > 260 * u;

        // Bikram Sambat when the date is inside the embedded table, Gregorian otherwise.
        LocalDate today = LocalDate.now();
        int dow = today.getDayOfWeek().getValue() % 7; // 0 = Sunday
        Bs bs = Bs.of(today.toEpochDay());
        String weekday, big, line1, line2, monthName, title;
        String[] head;
        int day, days;
        if (bs != null) {
            weekday = Bs.DAYS[dow];
            big = Bs.num(bs.day);
            monthName = Bs.MONTHS[bs.month];
            title = monthName + " " + Bs.num(bs.year);
            line1 = title;
            line2 = today.getMonth().getDisplayName(TextStyle.SHORT, Locale.ENGLISH) + " " + today.getDayOfMonth()
                    + ", " + today.getYear();
            head = Bs.HEAD;
            day = bs.day;
            days = bs.length;
        } else {
            weekday = today.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.ENGLISH).toUpperCase(Locale.ENGLISH);
            big = String.valueOf(today.getDayOfMonth());
            monthName = today.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH);
            title = monthName + " " + today.getYear();
            line1 = title;
            line2 = null;
            head = EN_HEAD;
            day = today.getDayOfMonth();
            days = today.lengthOfMonth();
        }

        Patro.Day sky = bs != null ? Patro.day(today.toEpochDay()) : null;
        if (!tall) {
            float right = Math.min(w, 2 * m + 118 * u);
            t(13 * u, U.semi, red, Paint.Align.LEFT);
            c.drawText(weekday, m, m + 12 * u, U.text);
            t(50 * u, U.regular, fg, Paint.Align.LEFT);
            c.drawText(big, m - 2 * u, m + 62 * u, U.text);
            if (sky != null) Patro.moon(c, right - m - 26 * u, m + 45 * u, 13 * u, sky.tithi);
            // the rest of the date stands on the bottom margin
            float y = h - m - (sky != null ? 53 : 19) * u;
            t(14.5f * u, U.medium, fg, Paint.Align.LEFT);
            c.drawText(line1, m, y, U.text);
            if (sky != null) {
                t(13 * u, U.medium, fg, Paint.Align.LEFT);
                c.drawText(Patro.tithi(sky.tithi), m, y + 19 * u, U.text);
            }
            t(12 * u, U.regular, grey, Paint.Align.LEFT);
            if (line2 != null) c.drawText(line2, m, y + 36 * u, U.text);
            if (sky != null) {
                U.fill.setColor(0xFFFF9500);
                c.drawCircle(m + 4 * u, y + 49 * u, 3.5f * u, U.fill);
                c.drawText(Patro.time(sky.rise) + " \u2013 " + Patro.time(sky.set), m + 13 * u, y + 53 * u, U.text);
            }
            if (!wide) return;
        }

        // Month grid, Sunday first. Saturdays and public holidays are red.
        float gx = tall ? m : w * 0.41f, gw = w - gx - m, top;
        if (tall) {
            t(22 * u, U.bold, red, Paint.Align.LEFT);
            c.drawText(title, m, m + 22 * u, U.text);
            if (line2 != null) {
                t(13 * u, U.regular, grey, Paint.Align.RIGHT);
                c.drawText(line2, w - m, m + 21 * u, U.text);
            }
            top = m + 34 * u;
        } else {
            top = m * 0.7f; // the date beside it names the month
        }
        Patro.Month mo = bs != null ? Patro.month(bs.year, bs.month) : null;
        int lead = ((dow - (day - 1)) % 7 + 7) % 7;
        int rows = (lead + days + 6) / 7;
        float cw = gw / 7, foot = tall && sky != null ? 36 * u : 0,
                chh = (h - top - foot - m * (tall ? 0.55f : 0.7f)) / (rows + 1);
        float ts = Math.min(tall ? 17 * u : 14 * u, chh * 0.62f);
        for (int i = 0; i < 7; i++) {
            t(ts * 0.84f, U.semi, i == 6 && bs != null ? U.alpha(red, 0.8f) : grey, Paint.Align.CENTER);
            c.drawText(head[i], gx + cw * (i + 0.5f), top + chh * 0.5f + ts * 0.34f, U.text);
        }
        for (int dnum = 1; dnum <= days; dnum++) {
            int cell = lead + dnum - 1;
            float x = gx + cw * (cell % 7 + 0.5f), y = top + chh * (cell / 7 + 1.5f);
            boolean now = dnum == day;
            if (now) {
                U.fill.setColor(red);
                c.drawCircle(x, y, Math.min(cw, chh) * 0.47f, U.fill);
            }
            int col = now ? 0xFFFFFFFF : mo != null && mo.off[dnum] ? red : fg;
            t(ts, now ? U.semi : U.medium, col, Paint.Align.CENTER);
            c.drawText(bs != null ? Bs.num(dnum) : String.valueOf(dnum), x, y + ts * 0.36f, U.text);
        }
        if (foot == 0) return;
        float y = h - m - 8 * u;
        Patro.moon(c, m + 10 * u, y, 10 * u, sky.tithi);
        t(15 * u, U.medium, fg, Paint.Align.LEFT);
        c.drawText(Patro.tithi(sky.tithi), m + 28 * u, y + 5 * u, U.text);
        t(14 * u, U.regular, grey, Paint.Align.RIGHT);
        String sun = Patro.time(sky.rise) + " \u2013 " + Patro.time(sky.set);
        c.drawText(sun, w - m, y + 5 * u, U.text);
        U.fill.setColor(0xFFFF9500);
        c.drawCircle(w - m - U.text.measureText(sun) - 11 * u, y, 4.5f * u, U.fill);
    }

    private static void clock(Canvas c, float w, float h) {
        c.drawColor(0xFF1C1C1E);
        Calendar now = Calendar.getInstance();
        int hr = now.get(Calendar.HOUR_OF_DAY);
        boolean day = hr >= 6 && hr < 18;
        int face = day ? 0xFFFFFFFF : 0xFF2C2C2E, ink = day ? 0xFF000000 : 0xFFFFFFFF;
        float cx = w / 2, cy = h / 2, r = Math.min(w, h) / 2 - 11 * U.d;
        U.fill.setColor(face);
        c.drawCircle(cx, cy, r, U.fill);
        t(r * 0.19f, U.semi, ink, Paint.Align.CENTER);
        for (int i = 1; i <= 12; i++) {
            double an = Math.toRadians(i * 30 - 90);
            c.drawText(String.valueOf(i), cx + (float) Math.cos(an) * r * 0.80f,
                    cy + (float) Math.sin(an) * r * 0.80f + r * 0.068f, U.text);
        }
        Paint p = U.stroke;
        p.setColor(U.alpha(ink, 0.45f));
        p.setStrokeWidth(Math.max(1f, r * 0.012f));
        for (int i = 0; i < 60; i++) {
            if (i % 5 == 0) continue;
            double an = Math.toRadians(i * 6);
            float sx = (float) Math.cos(an), sy = (float) Math.sin(an);
            c.drawLine(cx + sx * r * 0.955f, cy + sy * r * 0.955f, cx + sx * r * 0.985f, cy + sy * r * 0.985f, p);
        }
        float sec = now.get(Calendar.SECOND), min = now.get(Calendar.MINUTE) + sec / 60f;
        float hour = (hr % 12) + min / 60f;
        hand(c, cx, cy, hour * 30, r * 0.50f, r * 0.070f, ink);
        hand(c, cx, cy, min * 6, r * 0.78f, r * 0.050f, ink);
        p.setColor(0xFFFF9500);
        p.setStrokeWidth(Math.max(1.5f, r * 0.018f));
        double an = Math.toRadians(sec * 6 - 90);
        float sx = (float) Math.cos(an), sy = (float) Math.sin(an);
        c.drawLine(cx - sx * r * 0.14f, cy - sy * r * 0.14f, cx + sx * r * 0.84f, cy + sy * r * 0.84f, p);
        U.fill.setColor(0xFFFF9500);
        c.drawCircle(cx, cy, r * 0.045f, U.fill);
        U.fill.setColor(face);
        c.drawCircle(cx, cy, r * 0.018f, U.fill);
    }

    private static void hand(Canvas c, float cx, float cy, float deg, float len, float width, int color) {
        double an = Math.toRadians(deg - 90);
        float sx = (float) Math.cos(an), sy = (float) Math.sin(an);
        Paint p = U.stroke;
        p.setColor(color);
        p.setStrokeWidth(width * 0.42f);
        c.drawLine(cx, cy, cx + sx * len * 0.3f, cy + sy * len * 0.3f, p);
        p.setStrokeWidth(width);
        c.drawLine(cx + sx * len * 0.22f, cy + sy * len * 0.22f, cx + sx * len, cy + sy * len, p);
    }

    private static void battery(Canvas c, float w, float h, boolean night, int level, boolean charging) {
        int bg = night ? 0xFF1C1C1E : 0xFFFFFFFF, fg = night ? 0xFFFFFFFF : 0xFF000000;
        c.drawColor(bg);
        float u = U.d, m = 16 * u;
        float r = Math.min(Math.min(w, h) * 0.2f, 34 * u), cx = m + r, cy = m + r;
        Paint p = U.stroke;
        p.setStrokeWidth(r * 0.2f);
        p.setColor(night ? 0x33FFFFFF : 0x1F000000);
        c.drawCircle(cx, cy, r * 0.9f, p);
        p.setColor(level <= 20 && !charging ? 0xFFFF3B30 : 0xFF34C759);
        U.r.set(cx - r * 0.9f, cy - r * 0.9f, cx + r * 0.9f, cy + r * 0.9f);
        c.drawArc(U.r, -90, 3.6f * U.clamp(level, 0, 100), false, p);
        U.glyph(c, U.G_PHONE, cx, cy, r * 0.82f, fg);
        t(Math.min(34 * u, h * 0.22f), U.medium, fg, Paint.Align.LEFT);
        c.drawText(level + "%", m - u, h - m, U.text);
        if (charging) {
            t(12.5f * u, U.medium, 0xFF34C759, Paint.Align.RIGHT);
            c.drawText("Charging", w - m, m + 12 * u, U.text);
        }
    }
}

/**
 * Bikram Sambat (Nepali patro) date for a Gregorian day. The month table and the conversion
 * live in the Rust core (lock.rs), shared with the Lock Screen's date line.
 */
final class Bs {
    static final String[] MONTHS = {"\u092C\u0948\u0936\u093E\u0916", "\u091C\u0947\u0920", "\u0905\u0938\u093E\u0930",
            "\u0938\u093E\u0909\u0928", "\u092D\u0926\u094C", "\u0905\u0938\u094B\u091C", "\u0915\u093E\u0924\u094D\u0924\u093F\u0915",
            "\u092E\u0902\u0938\u093F\u0930", "\u092A\u0941\u0937", "\u092E\u093E\u0918", "\u092B\u093E\u0917\u0941\u0928", "\u091A\u0948\u0924"};
    static final String[] DAYS = {"\u0906\u0907\u0924\u092C\u093E\u0930", "\u0938\u094B\u092E\u092C\u093E\u0930", "\u092E\u0902\u0917\u0932\u092C\u093E\u0930",
            "\u092C\u0941\u0927\u092C\u093E\u0930", "\u092C\u093F\u0939\u093F\u092C\u093E\u0930", "\u0936\u0941\u0915\u094D\u0930\u092C\u093E\u0930", "\u0936\u0928\u093F\u092C\u093E\u0930"};
    static final String[] HEAD = {"\u0906", "\u0938\u094B", "\u092E\u0902", "\u092C\u0941", "\u092C\u093F", "\u0936\u0941", "\u0936"};

    int year, month, day, length;

    /** Null when the day falls outside the table. */
    static Bs of(long epochDay) {
        int[] tmp = new int[4];
        if (Core.nativeBs(epochDay, tmp) == 0) return null;
        Bs b = new Bs();
        b.year = tmp[0];
        b.month = tmp[1];
        b.day = tmp[2];
        b.length = tmp[3];
        return b;
    }

    /** Devanagari numerals. */
    static String num(int v) {
        char[] s = String.valueOf(v).toCharArray();
        for (int i = 0; i < s.length; i++) s[i] = (char) (s[i] - '0' + 0x0966);
        return new String(s);
    }
}
