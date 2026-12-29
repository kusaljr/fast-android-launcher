package com.f22.iosshell;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.AlarmClock;
import android.text.InputType;
import android.text.format.DateFormat;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.TimeZone;

/** Clock: World Clock, Alarms, Stopwatch and Timers behind a floating tab bar. Always dark, as on iOS. */
public final class ClockActivity extends AppAct {
    static final int ORANGE = 0xFFFF9F0A;
    /** On screen: the Dynamic Island leaves the timer and stopwatch to the app itself. */
    static boolean visible;

    interface Tab {
        void active(boolean on);
    }

    ArrayList<Alarm> alarms;
    SharedPreferences prefs;
    private final View[] pages = new View[4];
    private Tabs tabs;
    private int tab;
    Alarm picking;

    @Override
    boolean forceDark() {
        return true;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Chrono.load(this);
        prefs = getSharedPreferences("clock", 0);
        alarms = Alarms.load(this);
        for (Alarm a : alarms) a.p = Anim.make(a.on ? 1 : 0);
        FrameLayout host = new FrameLayout(this);
        host.setBackgroundColor(0xFF000000);
        pages[0] = new WorldPage(this);
        pages[1] = new AlarmPage(this);
        pages[2] = new StopwatchPage(this);
        pages[3] = new TimerPage(this);
        for (View p : pages) host.addView(p, new FrameLayout.LayoutParams(-1, -1));
        tabs = new Tabs(this, new int[] {G.GLOBE, G.ALARM, G.STOPWATCH, G.TIMER},
                new String[] {"World Clock", "Alarms", "Stopwatch", "Timers"}, ORANGE, this::select);
        host.addView(tabs, new FrameLayout.LayoutParams(-1, Tabs.height(), Gravity.BOTTOM));
        pushNow(host);
        tab = -1;
        select(prefs.getInt("tab", 0));
        handle(getIntent());
    }

    private void select(int i) {
        if (i == tab || i < 0 || i > 3) return;
        if (tab >= 0 && visible) ((Tab) pages[tab]).active(false);
        tab = i;
        for (int k = 0; k < 4; k++) pages[k].setVisibility(k == i ? View.VISIBLE : View.GONE);
        tabs.select(i);
        prefs.edit().putInt("tab", i).apply();
        if (visible) ((Tab) pages[i]).active(true);
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        handle(i);
    }

    private void handle(Intent i) {
        if (i == null) return;
        String act = i.getAction();
        if (i.hasExtra("tab")) {
            select(i.getIntExtra("tab", 0));
        } else if (AlarmClock.ACTION_SHOW_ALARMS.equals(act)) {
            select(1);
        } else if (AlarmClock.ACTION_SHOW_TIMERS.equals(act)) {
            select(3);
        } else if (AlarmClock.ACTION_SET_ALARM.equals(act)) {
            select(1);
            if (i.hasExtra(AlarmClock.EXTRA_HOUR)) {
                Alarm a = new Alarm();
                a.hour = Math.max(0, Math.min(23, i.getIntExtra(AlarmClock.EXTRA_HOUR, 7)));
                a.min = Math.max(0, Math.min(59, i.getIntExtra(AlarmClock.EXTRA_MINUTES, 0)));
                String m = i.getStringExtra(AlarmClock.EXTRA_MESSAGE);
                if (m != null && !m.isEmpty()) a.label = m;
                put(a);
            }
        } else if (AlarmClock.ACTION_SET_TIMER.equals(act)) {
            select(3);
            int len = i.getIntExtra(AlarmClock.EXTRA_LENGTH, 0);
            if (len > 0) Chrono.tmStart(this, len * 1000L);
        }
        setIntent(new Intent());
    }

    /** Adds a new alarm or stores an edited one, then re-arms. */
    void put(Alarm a) {
        if (a.id == 0) {
            int id = 1;
            for (Alarm x : alarms) id = Math.max(id, x.id + 1);
            a.id = id;
            a.p = Anim.make(a.on ? 1 : 0);
            alarms.add(a);
        }
        alarms.sort((x, y) -> (x.hour * 60 + x.min) - (y.hour * 60 + y.min));
        Alarms.save(this, alarms);
        ((AlarmPage) pages[1]).reload();
    }

    void delete(Alarm a) {
        Alarms.cancel(this, a);
        alarms.remove(a);
        Alarms.save(this, alarms);
        ((AlarmPage) pages[1]).reload();
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        Chrono.notice(this, false);
        Chrono.listener = () -> {
            for (View p : pages) p.invalidate();
            ((TimerPage) pages[3]).sync();
            ((StopwatchPage) pages[2]).sync();
        };
        Chrono.listener.run();
        ((Tab) pages[tab]).active(true);
        Island.sync();
    }

    @Override
    protected void onStop() {
        visible = false;
        ((Tab) pages[tab]).active(false);
        Chrono.listener = null;
        Chrono.notice(this, true);
        super.onStop();
        Island.sync();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == 5 && res == RESULT_OK && picking != null && data != null) {
            Uri u = data.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI);
            picking.sound = u == null ? "" : u.toString();
            if (top() instanceof AlarmEditor) ((AlarmEditor) top()).refresh();
        }
        picking = null;
    }

    void pickSound(Alarm a) {
        picking = a;
        Intent i = new Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
                .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALARM)
                .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
                .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
                .putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, a.sound.isEmpty() ? null : Uri.parse(a.sound));
        try {
            startActivityForResult(i, 5);
        } catch (RuntimeException ignored) {
        }
    }

    String soundName(Alarm a) {
        if (a.sound.isEmpty()) return "Default";
        try {
            Ringtone r = RingtoneManager.getRingtone(this, Uri.parse(a.sound));
            return r == null ? "Default" : r.getTitle(this);
        } catch (RuntimeException e) {
            return "Default";
        }
    }

    static void bigTitle(Canvas c, String s) {
        Ui.font(34, U.bold, 0xFFFFFFFF);
        c.drawText(s, 16 * U.d, 40 * U.d, Ui.tp);
    }

    /** A page's bar whose small title fades in once the large one has scrolled away. */
    static void fade(final Bar bar, final ListV list) {
        bar.titleA = 0;
        list.onScroll = () -> {
            float t = U.clamp((list.scroll() - U.dp(28)) / U.dp(12), 0, 1);
            if (t != bar.titleA) {
                bar.titleA = t;
                bar.invalidate();
            }
        };
    }
}

// ───────────────────────────── World Clock ─────────────────────────────

final class WorldPage extends LinearLayout implements ClockActivity.Tab {
    private final ClockActivity a;
    private final ArrayList<String> ids = new ArrayList<>();
    private final ListV list;
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            list.invalidate();
            postDelayed(this, 60000 - System.currentTimeMillis() % 60000 + 30);
        }
    };

    static String city(String id) {
        return id.substring(id.lastIndexOf('/') + 1).replace('_', ' ');
    }

    WorldPage(ClockActivity act) {
        super(act);
        a = act;
        setOrientation(VERTICAL);
        String saved = a.prefs.getString("cities", null);
        if (saved == null) saved = TimeZone.getDefault().getID() + "\nEurope/London\nAmerica/New_York\nAsia/Tokyo";
        for (String s : saved.split("\n")) if (!s.isEmpty() && !ids.contains(s)) ids.add(s);
        final Bar bar = new Bar(a, ClockActivity.ORANGE).title("World Clock");
        bar.add(G.PLUS, null, () -> a.push(new CityPicker(a, this), true));
        list = new ListV(a, new Cells() {
            @Override
            int count() {
                return ids.size() + 1 + (ids.isEmpty() ? 1 : 0);
            }

            @Override
            int height(int i) {
                return U.dp(i == 0 ? 52 : ids.isEmpty() ? 240 : 90);
            }

            @Override
            float sep(int i) {
                return i == 0 ? -1 : U.dp(16);
            }

            @Override
            boolean pressable(int i) {
                return false;
            }

            @Override
            void draw(Canvas c, int i, float w, float h) {
                float d = U.d;
                if (i == 0) {
                    ClockActivity.bigTitle(c, "World Clock");
                    return;
                }
                if (ids.isEmpty()) {
                    Ui.font(20, U.semi, T.label2, Paint.Align.CENTER);
                    c.drawText("No World Clocks", w / 2, h / 2, Ui.tp);
                    return;
                }
                String id = ids.get(i - 1);
                TimeZone z = TimeZone.getTimeZone(id), here = TimeZone.getDefault();
                long now = System.currentTimeMillis();
                int diff = (z.getOffset(now) - here.getOffset(now)) / 60000, ad = Math.abs(diff);
                Calendar there = Calendar.getInstance(z), local = Calendar.getInstance(here);
                int dd = (there.get(Calendar.YEAR) - local.get(Calendar.YEAR)) * 400 + there.get(Calendar.DAY_OF_YEAR) - local.get(Calendar.DAY_OF_YEAR);
                String rel = (dd == 0 ? "Today" : dd > 0 ? "Tomorrow" : "Yesterday") + ", " + (diff >= 0 ? "+" : "\u2212") + ad / 60
                        + (ad % 60 != 0 ? ":" + (ad % 60 < 10 ? "0" : "") + ad % 60 : "") + (ad == 60 ? "HR" : "HRS");
                Ui.font(15, U.regular, T.label2);
                c.drawText(rel, 16 * d, 32 * d, Ui.tp);
                String ap = Alarms.ampm(a, there.get(Calendar.HOUR_OF_DAY));
                float x = w - 16 * d;
                if (!ap.isEmpty()) {
                    Ui.font(24, Ui.light, T.label, Paint.Align.RIGHT);
                    c.drawText(ap, x, 64 * d, Ui.tp);
                    x -= Ui.tp.measureText(ap) + 2 * d;
                }
                Ui.font(54, Ui.light, T.label, Paint.Align.RIGHT);
                String t = Alarms.time(a, there.get(Calendar.HOUR_OF_DAY), there.get(Calendar.MINUTE));
                c.drawText(t, x, 64 * d, Ui.tp);
                x -= Ui.tp.measureText(t) + 10 * d;
                Ui.font(26, U.regular, T.label);
                Ui.text(c, city(id), 16 * d, 64 * d, x - 16 * d);
            }

            @Override
            String[] actions(int i) {
                return i == 0 || ids.isEmpty() ? null : new String[] {"Delete"};
            }

            @Override
            void action(int i, int k) {
                ids.remove(i - 1);
                store();
            }

            @Override
            boolean hold(int i, float x, float y) {
                if (i == 0 || ids.isEmpty()) return false;
                final int at = i - 1;
                Sheet.actions(a, city(ids.get(at)), new String[] {"Move to Top", "Delete"}, 1, -1, k -> {
                    String id = ids.remove(at);
                    if (k == 0) ids.add(0, id);
                    store();
                });
                return true;
            }
        });
        list.padBottom = Tabs.height();
        ClockActivity.fade(bar, list);
        addView(bar, new LayoutParams(-1, -2));
        addView(list, new LayoutParams(-1, 0, 1));
    }

    void add(String id) {
        if (!ids.contains(id)) ids.add(id);
        store();
    }

    private void store() {
        a.prefs.edit().putString("cities", String.join("\n", ids)).apply();
        list.reload();
    }

    @Override
    public void active(boolean on) {
        removeCallbacks(tick);
        if (on) tick.run();
    }
}

/** "Choose a City": every Region/City zone the platform knows, searchable. */
final class CityPicker extends LinearLayout {
    private static String[] ids, names, regions;
    private int[] shown;

    CityPicker(final ClockActivity a, final WorldPage world) {
        super(a);
        setOrientation(VERTICAL);
        setBackgroundColor(0xFF1C1C1E);
        if (ids == null) {
            ArrayList<String> l = new ArrayList<>();
            for (String id : TimeZone.getAvailableIDs()) {
                int s = id.indexOf('/');
                if (s <= 0 || id.startsWith("Etc/") || id.startsWith("SystemV/") || id.startsWith("US/") || id.startsWith("Brazil/")
                        || id.startsWith("Canada/") || id.startsWith("Chile/") || id.startsWith("Mexico/")) continue;
                l.add(id);
            }
            l.sort((x, y) -> WorldPage.city(x).compareToIgnoreCase(WorldPage.city(y)));
            ids = l.toArray(new String[0]);
            names = new String[ids.length];
            regions = new String[ids.length];
            for (int i = 0; i < ids.length; i++) {
                names[i] = WorldPage.city(ids[i]);
                regions[i] = ids[i].substring(0, ids[i].indexOf('/')).replace('_', ' ');
            }
        }
        final ListV[] list = new ListV[1];
        list[0] = new ListV(a, new Cells() {
            @Override
            int count() {
                return shown == null ? ids.length : shown.length;
            }

            @Override
            float sep(int i) {
                return U.dp(20);
            }

            @Override
            void draw(Canvas c, int i, float w, float h) {
                int k = shown == null ? i : shown[i];
                Ui.font(17, U.regular, T.label);
                Ui.text(c, names[k] + ", " + regions[k], 20 * U.d, h / 2 + 6 * U.d, w - 60 * U.d);
            }

            @Override
            void tap(int i, float x, float y) {
                world.add(ids[shown == null ? i : shown[i]]);
                a.hideKeyboard();
                a.pop();
            }
        });
        // A-Z strip over the full list.
        StringBuilder letters = new StringBuilder();
        int[] rows = new int[26];
        int n = 0;
        for (int i = 0; i < names.length; i++) {
            char ch = Character.toUpperCase(names[i].charAt(0));
            if (ch >= 'A' && ch <= 'Z' && (letters.length() == 0 || letters.charAt(letters.length() - 1) != ch) && n < 26) {
                letters.append(ch);
                rows[n++] = i;
            }
        }
        final String index = letters.toString();
        final int[] indexRow = Arrays.copyOf(rows, n);
        list[0].index = index;
        list[0].indexRow = indexRow;
        Bar bar = new Bar(a, ClockActivity.ORANGE);
        addView(bar, new LayoutParams(-1, -2));
        addView(list[0], new LayoutParams(-1, 0, 1));
        bar.search("Search", q -> {
            q = q.trim();
            shown = q.isEmpty() ? null : Core.nativeSearchApps(names, regions, q);
            list[0].index = shown == null ? index : null;
            list[0].reload();
            list[0].toTop();
        }, () -> {
            if (a.top() == CityPicker.this) a.pop();
        });
    }
}

// ───────────────────────────── Alarms ─────────────────────────────

final class AlarmPage extends LinearLayout implements ClockActivity.Tab {
    private final ClockActivity a;
    private final ListV list;

    AlarmPage(ClockActivity act) {
        super(act);
        a = act;
        setOrientation(VERTICAL);
        Bar bar = new Bar(a, ClockActivity.ORANGE).title("Alarms");
        bar.add(G.PLUS, null, () -> a.push(new AlarmEditor(a, null), true));
        list = new ListV(a, new Cells() {
            @Override
            int count() {
                return a.alarms.size() + 1 + (a.alarms.isEmpty() ? 1 : 0);
            }

            @Override
            int height(int i) {
                return U.dp(i == 0 ? 52 : a.alarms.isEmpty() ? 240 : 96);
            }

            @Override
            float sep(int i) {
                return i == 0 ? -1 : U.dp(16);
            }

            @Override
            boolean pressable(int i) {
                return false;
            }

            @Override
            void draw(Canvas c, int i, float w, float h) {
                float d = U.d;
                if (i == 0) {
                    ClockActivity.bigTitle(c, "Alarms");
                    return;
                }
                if (a.alarms.isEmpty()) {
                    Ui.font(20, U.semi, T.label2, Paint.Align.CENTER);
                    c.drawText("No Alarms", w / 2, h / 2, Ui.tp);
                    return;
                }
                Alarm al = a.alarms.get(i - 1);
                int ink = Ui.mix(0xFF8E8E93, 0xFFFFFFFF, al.p[0]);
                Ui.font(56, Ui.light, ink);
                String t = Alarms.time(a, al.hour, al.min);
                c.drawText(t, 16 * d, 56 * d, Ui.tp);
                float tw = Ui.tp.measureText(t);
                Ui.font(26, Ui.light, ink);
                c.drawText(Alarms.ampm(a, al.hour), 18 * d + tw, 56 * d, Ui.tp);
                Ui.font(15, U.regular, ink);
                Ui.text(c, al.label + (al.mask != 0 ? ", " + Alarms.repeat(al.mask).toLowerCase() : ""), 16 * d, 80 * d, w - 100 * d);
                Ui.toggle(c, w - 16 * d, h / 2, al.p[0]);
            }

            @Override
            void tap(int i, float x, float y) {
                if (i == 0 || a.alarms.isEmpty()) return;
                Alarm al = a.alarms.get(i - 1);
                if (x > getWidth() - U.dp(86)) {
                    al.on = !al.on;
                    Anim.to(list, al.p, al.on ? 1 : 0);
                    list.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    if (!al.on) Alarms.cancel(a, al);
                    Alarms.save(a, a.alarms);
                } else {
                    a.push(new AlarmEditor(a, al), true);
                }
            }

            @Override
            String[] actions(int i) {
                return i == 0 || a.alarms.isEmpty() ? null : new String[] {"Delete"};
            }

            @Override
            void action(int i, int k) {
                a.delete(a.alarms.get(i - 1));
            }
        });
        list.padBottom = Tabs.height();
        ClockActivity.fade(bar, list);
        addView(bar, new LayoutParams(-1, -2));
        addView(list, new LayoutParams(-1, 0, 1));
    }

    void reload() {
        list.reload();
    }

    @Override
    public void active(boolean on) {
        if (on) list.invalidate();
    }
}

/** Wheels in a row behind one selection band, as UIDatePicker draws them. */
final class WheelRow extends LinearLayout {
    WheelRow(Context c) {
        super(c);
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER);
        setWillNotDraw(false);
    }

    @Override
    protected void onDraw(Canvas c) {
        float h = Wheel.itemH(), cy = getHeight() / 2f;
        Ui.fill.setColor(T.fill);
        c.drawRoundRect(U.dp(16), cy - h / 2, getWidth() - U.dp(16), cy + h / 2, U.dp(9), U.dp(9), Ui.fill);
    }
}

final class AlarmEditor extends LinearLayout {
    private static final String DAY = "SMTWTFS";
    private final ClockActivity a;
    private final Alarm al;
    private final ListV list;
    private final float[] pSnooze, pVib;

    AlarmEditor(ClockActivity act, final Alarm existing) {
        super(act);
        a = act;
        setOrientation(VERTICAL);
        setBackgroundColor(0xFF1C1C1E);
        al = new Alarm();
        final boolean h24 = DateFormat.is24HourFormat(a);
        if (existing != null) {
            al.id = existing.id;
            al.hour = existing.hour;
            al.min = existing.min;
            al.mask = existing.mask;
            al.snooze = existing.snooze;
            al.vibrate = existing.vibrate;
            al.label = existing.label;
            al.sound = existing.sound;
        } else {
            Calendar c = Calendar.getInstance();
            al.hour = c.get(Calendar.HOUR_OF_DAY);
            al.min = c.get(Calendar.MINUTE);
        }
        pSnooze = Anim.make(al.snooze ? 1 : 0);
        pVib = Anim.make(al.vibrate ? 1 : 0);

        final Wheel wh = new Wheel(a, h24 ? 24 : 12, true, i -> h24 ? (i < 10 ? "0" : "") + i : String.valueOf(i == 0 ? 12 : i));
        final Wheel wm = new Wheel(a, 60, true, i -> (i < 10 ? "0" : "") + i);
        final Wheel wa = new Wheel(a, 2, false, i -> i == 0 ? "AM" : "PM");
        wh.set(h24 ? al.hour : al.hour % 12);
        wm.set(al.min);
        wa.set(al.hour < 12 ? 0 : 1);
        WheelRow row = new WheelRow(a);
        row.addView(wh, new LayoutParams(U.dp(76), -2));
        row.addView(wm, new LayoutParams(U.dp(76), -2));
        if (!h24) row.addView(wa, new LayoutParams(U.dp(76), -2));

        Bar bar = new Bar(a, ClockActivity.ORANGE).title(existing == null ? "Add Alarm" : "Edit Alarm").left(G.NONE, "Cancel", a::pop);
        bar.add(G.NONE, "Save", () -> {
            Alarm t = existing != null ? existing : new Alarm();
            t.hour = h24 ? wh.value() : wh.value() % 12 + (wa.value() == 1 ? 12 : 0);
            t.min = wm.value();
            t.mask = al.mask;
            t.snooze = al.snooze;
            t.vibrate = al.vibrate;
            t.label = al.label;
            t.sound = al.sound;
            t.on = true;
            if (t.p != null) Anim.snap(t.p, 1);
            a.put(t);
            a.pop();
        }).bold = true;

        list = new ListV(a, new Cells() {
            @Override
            int count() {
                return existing != null ? 9 : 7;
            }

            @Override
            int height(int i) {
                return U.dp(i == 0 || i == 7 ? 20 : i == 2 ? 58 : 46);
            }

            @Override
            boolean card(int i) {
                return i != 0 && i != 7;
            }

            @Override
            float sep(int i) {
                return i == 1 ? -1 : U.dp(16);
            }

            @Override
            boolean pressable(int i) {
                return i == 3 || i == 4 || i == 8;
            }

            @Override
            void draw(Canvas c, int i, float w, float h) {
                float d = U.d, by = h / 2 + 6 * d;
                String name = null, value = null;
                switch (i) {
                    case 1: name = "Repeat"; value = Alarms.repeat(al.mask); break;
                    case 2:
                        for (int k = 0; k < 7; k++) {
                            float cx = w * (k + 0.5f) / 7, cy = h / 2 - 3 * d;
                            boolean on = (al.mask & (1 << k)) != 0;
                            Ui.fill.setColor(on ? ClockActivity.ORANGE : T.fill);
                            c.drawCircle(cx, cy, 18 * d, Ui.fill);
                            Ui.font(15, U.semi, on ? 0xFF000000 : T.label, Paint.Align.CENTER);
                            c.drawText(DAY, k, k + 1, cx, cy + 5.4f * d, Ui.tp);
                        }
                        return;
                    case 3: name = "Label"; value = al.label; break;
                    case 4: name = "Sound"; value = a.soundName(al); break;
                    case 5: name = "Snooze"; Ui.toggle(c, w - 16 * d, h / 2, pSnooze[0]); break;
                    case 6: name = "Vibrate"; Ui.toggle(c, w - 16 * d, h / 2, pVib[0]); break;
                    case 8:
                        Ui.font(17, U.regular, T.red, Paint.Align.CENTER);
                        c.drawText("Delete Alarm", w / 2, by, Ui.tp);
                        return;
                    default: return;
                }
                Ui.font(17, U.regular, T.label);
                c.drawText(name, 16 * d, by, Ui.tp);
                if (value != null) {
                    float nw = Ui.tp.measureText(name) + 28 * d, max = w - nw - 36 * d;
                    Ui.font(17, U.regular, T.label2);
                    float vw = Math.min(max, Ui.tp.measureText(value));
                    Ui.text(c, value, w - (i == 1 ? 16 : 34) * d - vw, by, max);
                    if (i != 1) G.draw(c, G.CHEV_R, w - 20 * d, h / 2, 13 * d, T.label3);
                }
            }

            @Override
            void tap(int i, float x, float y) {
                switch (i) {
                    case 2: {
                        int k = (int) U.clamp(x * 7 / (getWidth() - U.dp(32)), 0, 6);
                        al.mask ^= 1 << k;
                        list.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        list.invalidate();
                        break;
                    }
                    case 3:
                        Sheet.prompt(a, "Label", null, "Alarm", al.label, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, s -> {
                            al.label = s.isEmpty() ? "Alarm" : s;
                            list.invalidate();
                        });
                        break;
                    case 4:
                        a.pickSound(al);
                        break;
                    case 5:
                        al.snooze = !al.snooze;
                        Anim.to(list, pSnooze, al.snooze ? 1 : 0);
                        break;
                    case 6:
                        al.vibrate = !al.vibrate;
                        Anim.to(list, pVib, al.vibrate ? 1 : 0);
                        break;
                    case 8:
                        a.delete(existing);
                        a.pop();
                        break;
                    default:
                        break;
                }
            }
        });
        addView(bar, new LayoutParams(-1, -2));
        addView(row, new LayoutParams(-1, -2));
        addView(list, new LayoutParams(-1, 0, 1));
    }

    void refresh() {
        list.invalidate();
    }
}

// ───────────────────────────── Stopwatch ─────────────────────────────

/** Round two-tone button of the stopwatch and timer faces. */
final class RoundKey {
    static void draw(Canvas c, float cx, float cy, String text, int bg, int ink, boolean hot) {
        float r = 42 * U.d;
        Ui.fill.setColor(hot ? Ui.mix(bg, 0xFF000000, 0.35f) : bg);
        c.drawCircle(cx, cy, r, Ui.fill);
        Ui.line.setColor(0xFF000000);
        Ui.line.setStrokeWidth(2 * U.d);
        c.drawCircle(cx, cy, r - 4 * U.d, Ui.line);
        Ui.font(16.5f, U.regular, hot ? U.alpha(ink, 0.6f) : ink, Paint.Align.CENTER);
        c.drawText(text, cx, cy + 6 * U.d, Ui.tp);
    }
}

final class StopwatchPage extends LinearLayout implements ClockActivity.Tab, Choreographer.FrameCallback {
    private final ClockActivity a;
    private final View face;
    private final ListV laps;
    private final char[] buf = new char[24];
    private long[] durations = new long[0];
    private int stats = -1, statN = -1;
    private boolean on;
    private int hot;

    StopwatchPage(ClockActivity act) {
        super(act);
        a = act;
        setOrientation(VERTICAL);
        face = new View(a) {
            @Override
            protected void onDraw(Canvas c) {
                float d = U.d, w = getWidth(), h = getHeight(), by = h - 56 * d;
                int n = Core.nativeFmtTime(Chrono.swElapsed(), Core.FMT_STOPWATCH, buf);
                Ui.font(n > 8 ? 70 : 88, Ui.thin, 0xFFFFFFFF, Paint.Align.CENTER);
                Ui.tp.setFontFeatureSettings("tnum");
                c.drawText(buf, 0, n, w / 2, (by - 50 * d) / 2 + 30 * d, Ui.tp);
                Ui.tp.setFontFeatureSettings(null);
                boolean run = Chrono.swRunning, act = Chrono.swActive();
                RoundKey.draw(c, 58 * d, by, run || !act ? "Lap" : "Reset", act ? 0xFF333333 : 0xFF1C1C1E, act ? 0xFFFFFFFF : 0xFF8E8E93, hot == 1);
                RoundKey.draw(c, w - 58 * d, by, run ? "Stop" : "Start", run ? 0xFF330E0C : 0xFF0A2A12, run ? 0xFFFF453A : 0xFF30D158, hot == 2);
            }

            @Override
            public boolean onTouchEvent(MotionEvent e) {
                float d = U.d, by = getHeight() - 56 * d;
                int k = Math.abs(e.getY() - by) > 50 * d ? 0 : e.getX() < 108 * d ? 1 : e.getX() > getWidth() - 108 * d ? 2 : 0;
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        hot = k;
                        if (k != 0) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        break;
                    case MotionEvent.ACTION_UP:
                        if (k != 0 && k == hot) {
                            if (k == 2) Chrono.swToggle(a);
                            else if (Chrono.swActive()) Chrono.swLapOrReset(a);
                        }
                        hot = 0;
                        break;
                    case MotionEvent.ACTION_CANCEL:
                        hot = 0;
                        break;
                    default:
                        break;
                }
                invalidate();
                return true;
            }
        };
        laps = new ListV(a, new Cells() {
            @Override
            int count() {
                return Chrono.swActive() ? Chrono.lapN + 1 : 0;
            }

            @Override
            float sep(int i) {
                return U.dp(16);
            }

            @Override
            boolean pressable(int i) {
                return false;
            }

            @Override
            void draw(Canvas c, int i, float w, float h) {
                int lap = Chrono.lapN - i; // 0-based; lapN is the one still running
                long from = lap > 0 ? Chrono.laps[lap - 1] : 0;
                long dur = (lap == Chrono.lapN ? Chrono.swElapsed() : Chrono.laps[lap]) - from;
                int ink = 0xFFFFFFFF;
                if (stats >= 0 && lap < Chrono.lapN) {
                    if (lap == (stats & 0xFFFF)) ink = 0xFF30D158; // fastest
                    else if (lap == (stats >>> 16)) ink = 0xFFFF453A; // slowest
                }
                float d = U.d, by = h / 2 + 6 * d;
                Ui.font(17, U.regular, ink);
                c.drawText("Lap " + (lap + 1), 16 * d, by, Ui.tp);
                int n = Core.nativeFmtTime(dur, Core.FMT_STOPWATCH, buf);
                Ui.tp.setTextAlign(Paint.Align.RIGHT);
                Ui.tp.setFontFeatureSettings("tnum");
                c.drawText(buf, 0, n, w - 16 * d, by, Ui.tp);
                Ui.tp.setFontFeatureSettings(null);
            }
        });
        laps.padBottom = Tabs.height();
        addView(new Bar(a, ClockActivity.ORANGE), new LayoutParams(-1, -2));
        addView(face, new LayoutParams(-1, 0, 1.05f));
        addView(laps, new LayoutParams(-1, 0, 1));
    }

    /** The lap list or the running state changed. */
    void sync() {
        if (statN != Chrono.lapN) {
            statN = Chrono.lapN;
            if (durations.length < statN) durations = new long[statN + 16];
            for (int i = 0; i < statN; i++) durations[i] = Chrono.laps[i] - (i > 0 ? Chrono.laps[i - 1] : 0);
            stats = statN >= 2 ? Core.nativeLapStats(durations, statN) : -1;
            laps.reload();
        }
        face.invalidate();
        if (on && Chrono.swRunning) {
            Choreographer.getInstance().removeFrameCallback(this);
            Choreographer.getInstance().postFrameCallback(this);
        }
    }

    @Override
    public void active(boolean on) {
        this.on = on;
        Choreographer.getInstance().removeFrameCallback(this);
        if (on) sync();
    }

    @Override
    public void doFrame(long t) {
        if (!on || !Chrono.swRunning) return;
        face.invalidate();
        laps.invalidate();
        Choreographer.getInstance().postFrameCallback(this);
    }
}

// ───────────────────────────── Timer ─────────────────────────────

final class TimerPage extends FrameLayout implements ClockActivity.Tab {
    private static final int[] PRESETS = {1, 3, 5, 10, 15, 30};
    private static final String[] UNITS = {"hours", "min", "sec"};
    private final ClockActivity a;
    private final WheelRow wheels;
    private final Wheel wh, wm, ws;
    private final char[] buf = new char[24];
    private boolean on;
    private int hot;
    private final Runnable tick = this::invalidate;

    TimerPage(ClockActivity act) {
        super(act);
        a = act;
        setWillNotDraw(false);
        wh = new Wheel(a, 24, false, String::valueOf);
        wm = new Wheel(a, 60, true, String::valueOf);
        ws = new Wheel(a, 60, true, String::valueOf);
        wheels = new WheelRow(a);
        for (Wheel w : new Wheel[] {wh, wm, ws}) {
            w.align = Paint.Align.RIGHT;
            w.padRight = U.dp(62);
            wheels.addView(w, new LinearLayout.LayoutParams(U.dp(108), -2));
        }
        // Numbers sit in the left third of each column; the unit is drawn beside them.
        wm.set(a.prefs.getInt("tmMin", 5));
        ws.set(a.prefs.getInt("tmSec", 0));
        wh.set(a.prefs.getInt("tmHour", 0));
        LayoutParams lp = new LayoutParams(-1, -2, Gravity.TOP);
        lp.topMargin = U.dp(44 + 56);
        addView(wheels, lp);
        addView(new Bar(a, ClockActivity.ORANGE), new LayoutParams(-1, -2, Gravity.TOP));
        sync();
    }

    void sync() {
        wheels.setVisibility(Chrono.tmState == Chrono.IDLE ? VISIBLE : INVISIBLE);
        invalidate();
    }

    private float centreY() {
        return U.dp(44 + 56) + Wheel.itemH() * 2.5f;
    }

    private float buttonsY() {
        return centreY() + U.dp(214);
    }

    @Override
    protected void onDraw(Canvas c) {
        float d = U.d, w = getWidth(), cy = centreY(), by = buttonsY();
        int st = Chrono.tmState;
        if (st != Chrono.IDLE) {
            long left = Chrono.tmRemaining();
            float rad = Math.min(w * 0.42f, 158 * d), frac = Chrono.tmTotal > 0 ? left / (float) Chrono.tmTotal : 0;
            Ui.line.setStrokeWidth(7 * d);
            Ui.line.setColor(0xFF2C2C2E);
            c.drawCircle(w / 2, cy, rad, Ui.line);
            Ui.line.setColor(st == Chrono.PAUSED ? 0xFF7F4F05 : ClockActivity.ORANGE);
            Ui.r.set(w / 2 - rad, cy - rad, w / 2 + rad, cy + rad);
            c.drawArc(Ui.r, -90, 360 * frac, false, Ui.line);
            int n = Core.nativeFmtTime(left * 1000000L, Core.FMT_COUNTDOWN, buf);
            Ui.font(n > 5 ? 62 : 80, Ui.thin, 0xFFFFFFFF, Paint.Align.CENTER);
            Ui.tp.setFontFeatureSettings("tnum");
            c.drawText(buf, 0, n, w / 2, cy + 26 * d, Ui.tp);
            Ui.tp.setFontFeatureSettings(null);
            if (st == Chrono.RUNNING) {
                String end = android.text.format.DateFormat.getTimeFormat(a).format(new Date(Chrono.tmEnd));
                Ui.font(17, U.regular, 0xFF8E8E93, Paint.Align.CENTER);
                float tw = Ui.tp.measureText(end);
                c.drawText(end, w / 2 + 10 * d, cy + 70 * d, Ui.tp);
                G.draw(c, G.BELL, w / 2 - tw / 2 - 4 * d, cy + 64 * d, 15 * d, 0xFF8E8E93);
                // Redraw just often enough for the ring to creep smoothly.
                long step = (long) U.clamp(Chrono.tmTotal / (6.28f * rad), 16, 250);
                if (on) {
                    removeCallbacks(tick);
                    postDelayed(tick, step);
                }
            }
        } else {
            float col = 108 * d, x0 = w / 2 - col * 1.5f;
            Ui.font(17, U.semi, 0xFFFFFFFF);
            for (int i = 0; i < 3; i++) c.drawText(UNITS[i], x0 + col * i + col - 56 * d, cy + 6 * d, Ui.tp);
            for (int i = 0; i < PRESETS.length; i++) {
                float cx = w * (i + 0.5f) / PRESETS.length, py = by + 104 * d;
                Ui.fill.setColor(hot == 10 + i ? 0xFF48484A : 0xFF1C1C1E);
                c.drawCircle(cx, py, 27 * d, Ui.fill);
                Ui.font(19, U.regular, 0xFFFFFFFF, Paint.Align.CENTER);
                c.drawText(String.valueOf(PRESETS[i]), cx, py + 2 * d, Ui.tp);
                Ui.font(10.5f, U.regular, 0xFF8E8E93, Paint.Align.CENTER);
                c.drawText("min", cx, py + 15 * d, Ui.tp);
            }
        }
        boolean idle = st == Chrono.IDLE;
        RoundKey.draw(c, 58 * d, by, "Cancel", idle ? 0xFF1C1C1E : 0xFF333333, idle ? 0xFF8E8E93 : 0xFFFFFFFF, hot == 1);
        if (st == Chrono.RUNNING) RoundKey.draw(c, w - 58 * d, by, "Pause", 0xFF331F00, ClockActivity.ORANGE, hot == 2);
        else RoundKey.draw(c, w - 58 * d, by, idle ? "Start" : "Resume", 0xFF0A2A12, 0xFF30D158, hot == 2);
    }

    private int hit(float x, float y) {
        float d = U.d, by = buttonsY();
        if (Math.abs(y - by) < 50 * d) return x < 108 * d ? 1 : x > getWidth() - 108 * d ? 2 : 0;
        if (Chrono.tmState == Chrono.IDLE && Math.abs(y - by - 104 * d) < 34 * d) {
            return 10 + (int) U.clamp(x * PRESETS.length / getWidth(), 0, PRESETS.length - 1);
        }
        return 0;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int k = hit(e.getX(), e.getY());
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                hot = k;
                if (k != 0) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                break;
            case MotionEvent.ACTION_UP:
                if (k != 0 && k == hot) press(k);
                hot = 0;
                break;
            case MotionEvent.ACTION_CANCEL:
                hot = 0;
                break;
            default:
                break;
        }
        invalidate();
        return true;
    }

    private void press(int k) {
        if (k >= 10) {
            Chrono.tmStart(a, PRESETS[k - 10] * 60000L);
        } else if (k == 1) {
            if (Chrono.tmState != Chrono.IDLE) Chrono.tmCancel(a);
        } else if (Chrono.tmState == Chrono.IDLE) {
            long ms = (wh.value() * 3600L + wm.value() * 60L + ws.value()) * 1000L;
            a.prefs.edit().putInt("tmHour", wh.value()).putInt("tmMin", wm.value()).putInt("tmSec", ws.value()).apply();
            Chrono.tmStart(a, ms);
        } else {
            Chrono.tmPauseResume(a);
        }
    }

    @Override
    public void active(boolean on) {
        this.on = on;
        removeCallbacks(tick);
        sync();
    }
}
