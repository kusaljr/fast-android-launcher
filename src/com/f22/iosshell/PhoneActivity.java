package com.f22.iosshell;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.net.Uri;
import android.os.Bundle;
import android.provider.CallLog;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.provider.Settings;
import android.telecom.TelecomManager;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;

/** Phone: Favorites, Recents, Contacts and the Keypad behind a floating tab bar. */
public final class PhoneActivity extends AppAct {
    interface Reload {
        void reload();
    }

    ArrayList<Person> people = new ArrayList<>();
    ArrayList<Recent> recents = new ArrayList<>();
    SharedPreferences prefs;
    int tint;
    private final View[] pages = new View[4];
    private Tabs tabs;
    private int tab = -1;
    private boolean loading, again;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("phone", 0);
        tint = T.blue;
        FrameLayout host = new FrameLayout(this);
        host.setBackgroundColor(T.bg);
        pages[0] = new FavoritesPage(this);
        pages[1] = new RecentsPage(this);
        pages[2] = new ContactsPage(this, null);
        pages[3] = new KeypadPage(this);
        for (View p : pages) host.addView(p, new FrameLayout.LayoutParams(-1, -1));
        tabs = new Tabs(this, new int[] {G.STAR_FILL, G.CLOCK, G.PERSON, G.KEYPAD},
                new String[] {"Favorites", "Recents", "Contacts", "Keypad"}, tint, this::select);
        host.addView(tabs, new FrameLayout.LayoutParams(-1, Tabs.height(), Gravity.BOTTOM));
        pushNow(host);
        select(prefs.getInt("tab", 3));
        handle(getIntent());
        need(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS, Manifest.permission.READ_CALL_LOG,
                Manifest.permission.WRITE_CALL_LOG, Manifest.permission.CALL_PHONE, Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.ANSWER_PHONE_CALLS);
    }

    void select(int i) {
        if (i < 0 || i > 3) return;
        if (i != tab) {
            tab = i;
            for (int k = 0; k < 4; k++) pages[k].setVisibility(k == i ? View.VISIBLE : View.GONE);
            tabs.select(i);
            prefs.edit().putInt("tab", i).apply();
        }
        if (i == 1) seen();
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        handle(i);
    }

    private void handle(Intent i) {
        if (i == null) return;
        String act = i.getAction();
        Uri u = i.getData();
        if (i.hasExtra("tab")) {
            home();
            select(i.getIntExtra("tab", 3));
        } else if (u != null && ("tel".equals(u.getScheme()) || "voicemail".equals(u.getScheme()))) {
            home();
            select(3);
            ((KeypadPage) pages[3]).set(u.getSchemeSpecificPart());
        } else if (Intent.ACTION_DIAL.equals(act)) {
            home();
            select(3);
        } else if (Intent.ACTION_CALL_BUTTON.equals(act) || Intent.ACTION_VIEW.equals(act)) {
            home();
            select(1);
        }
        setIntent(new Intent());
    }

    /** Back to the tabs, whatever was pushed on top of them. */
    private void home() {
        if (sheet != null) sheet.dismiss();
        while (stack.size() > 2) root.removeView(stack.remove(stack.size() - 1));
        if (stack.size() > 1) pop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        load();
        if (tab == 1) seen();
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        load();
    }

    /** Re-reads contacts and the call log off the main thread, then refreshes whatever is showing. */
    void load() {
        if (loading) {
            again = true;
            return;
        }
        loading = true;
        final Context app = getApplicationContext();
        new Thread(() -> {
            final ArrayList<Person> p = Tel.contacts(app);
            final ArrayList<Recent> r = Tel.recents(app, p);
            ui.post(() -> {
                loading = false;
                if (isDestroyed()) return;
                people = p;
                recents = r;
                for (View v : pages) ((Reload) v).reload();
                for (View v : stack) if (v instanceof Reload) ((Reload) v).reload();
                if (again) {
                    again = false;
                    load();
                }
            });
        }, "phone-load").start();
    }

    /** Recents is on screen: the missed calls have been seen. */
    private void seen() {
        if (!has(this, Manifest.permission.WRITE_CALL_LOG)) return;
        final Context app = getApplicationContext();
        new Thread(() -> {
            try {
                ContentValues v = new ContentValues();
                v.put(CallLog.Calls.NEW, 0);
                v.put(CallLog.Calls.IS_READ, 1);
                app.getContentResolver().update(CallLog.Calls.CONTENT_URI, v, CallLog.Calls.NEW + "=1", null);
                app.getSystemService(TelecomManager.class).cancelMissedCallsNotification();
            } catch (RuntimeException ignored) {
            }
        }).start();
    }

    Person person(long id) {
        for (Person p : people) if (p.id == id) return p;
        return null;
    }

    Person byNumber(String number) {
        String k = Tel.key(number);
        if (k.length() < 7) return null;
        for (Person p : people) for (String n : p.numbers) if (Tel.key(n).equals(k)) return p;
        return null;
    }

    void copy(String s) {
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("number", s));
    }

    /** Calls a contact: straight away with one number, after asking which with several. */
    void call(final Person p) {
        if (p.numbers.size() == 1) {
            Tel.call(this, p.number());
        } else if (p.numbers.size() > 1) {
            String[] items = new String[p.numbers.size()];
            for (int i = 0; i < items.length; i++) items[i] = Tel.typeLabel(this, p.types.get(i)) + "  " + Tel.pretty(p.numbers.get(i));
            Sheet.actions(this, p.name, items, -1, -1, k -> Tel.call(this, p.numbers.get(k)));
        } else {
            push(new ContactPage(this, p, null, null), false);
        }
    }

    static void bigTitle(Canvas c, String s) {
        Ui.font(34, U.bold, T.label);
        c.drawText(s, 16 * U.d, 40 * U.d, Ui.tp);
    }

    static void empty(Canvas c, String s, float w, float h) {
        Ui.font(20, U.semi, T.label2, Paint.Align.CENTER);
        c.drawText(s, w / 2, h / 2, Ui.tp);
    }
}

// ───────────────────────────── Favorites ─────────────────────────────

final class FavoritesPage extends LinearLayout implements PhoneActivity.Reload {
    private final PhoneActivity a;
    private final ArrayList<Person> fav = new ArrayList<>();
    private final ListV list;

    FavoritesPage(PhoneActivity act) {
        super(act);
        a = act;
        setOrientation(VERTICAL);
        Bar bar = new Bar(a, a.tint).title("Favorites");
        bar.add(G.PLUS, null, () -> a.push(new ContactsPage(a, p -> {
            Tel.star(a, p, true);
            a.load();
        }), true));
        list = new ListV(a, new Cells() {
            @Override
            int count() {
                return 1 + Math.max(1, fav.size());
            }

            @Override
            int height(int i) {
                return U.dp(i == 0 ? 52 : fav.isEmpty() ? 260 : 64);
            }

            @Override
            float sep(int i) {
                return i == 0 || fav.isEmpty() ? -1 : U.dp(72);
            }

            @Override
            boolean pressable(int i) {
                return i > 0 && !fav.isEmpty();
            }

            @Override
            void draw(Canvas c, int i, float w, float h) {
                float d = U.d;
                if (i == 0) {
                    PhoneActivity.bigTitle(c, "Favorites");
                    return;
                }
                if (fav.isEmpty()) {
                    PhoneActivity.empty(c, "No Favorites", w, h);
                    return;
                }
                Person p = fav.get(i - 1);
                Ui.avatar(c, 38 * d, h / 2, 22 * d, p.initials, Tel.photo(a, p.photo));
                Ui.font(17, U.semi, T.label);
                Ui.text(c, p.name, 72 * d, h / 2 - 2 * d, w - 130 * d);
                Ui.font(14, U.regular, T.label2);
                G.draw(c, G.PHONE, 79 * d, h / 2 + 15 * d, 13 * d, T.label2);
                c.drawText(p.label, 90 * d, h / 2 + 20 * d, Ui.tp);
                G.draw(c, G.INFO, w - 30 * d, h / 2, 23 * d, a.tint);
            }

            @Override
            void tap(int i, float x, float y) {
                if (i == 0 || fav.isEmpty()) return;
                Person p = fav.get(i - 1);
                if (x > getWidth() - U.dp(60)) a.push(new ContactPage(a, p, null, null), false);
                else a.call(p);
            }

            @Override
            String[] actions(int i) {
                return i == 0 || fav.isEmpty() ? null : new String[] {"Remove"};
            }

            @Override
            void action(int i, int k) {
                Tel.star(a, fav.remove(i - 1), false);
                list.reload();
            }
        });
        list.padBottom = Tabs.height();
        ClockActivity.fade(bar, list);
        addView(bar, new LayoutParams(-1, -2));
        addView(list, new LayoutParams(-1, 0, 1));
    }

    @Override
    public void reload() {
        fav.clear();
        for (Person p : a.people) if (p.starred) fav.add(p);
        list.reload();
    }
}

// ───────────────────────────── Recents ─────────────────────────────

final class RecentsPage extends LinearLayout implements PhoneActivity.Reload {
    private final PhoneActivity a;
    private final ArrayList<Recent> shown = new ArrayList<>();
    private final ListV list;
    private boolean missedOnly;
    private final Runnable midnight;

    RecentsPage(PhoneActivity act) {
        super(act);
        a = act;
        setOrientation(VERTICAL);
        Bar bar = new Bar(a, a.tint).segments(new String[] {"All", "Missed"}, 0, k -> {
            missedOnly = k == 1;
            reload();
        });
        midnight = a::load;
        bar.add(G.NONE, "Clear", () -> {
            if (!a.recents.isEmpty()) {
                Sheet.confirm(a, "Clear All Recents?", null, "Clear", true, () -> {
                    Tel.deleteCalls(a, null);
                    a.load();
                });
            }
        });
        list = new ListV(a, new Cells() {
            @Override
            int count() {
                return 1 + Math.max(1, shown.size());
            }

            @Override
            int height(int i) {
                return U.dp(i == 0 ? 52 : shown.isEmpty() ? 260 : 60);
            }

            @Override
            float sep(int i) {
                return i == 0 || shown.isEmpty() ? -1 : U.dp(44);
            }

            @Override
            boolean pressable(int i) {
                return i > 0 && !shown.isEmpty();
            }

            @Override
            void draw(Canvas c, int i, float w, float h) {
                float d = U.d;
                if (i == 0) {
                    PhoneActivity.bigTitle(c, "Recents");
                    return;
                }
                if (shown.isEmpty()) {
                    PhoneActivity.empty(c, missedOnly ? "No Missed Calls" : "No Recents", w, h);
                    return;
                }
                Recent r = shown.get(i - 1);
                if (r.type == CallLog.Calls.OUTGOING_TYPE) G.draw(c, G.ARROW_OUT, 24 * d, h / 2 + 12 * d, 15 * d, T.label2);
                Ui.font(15, U.regular, T.label2, Paint.Align.RIGHT);
                c.drawText(r.when, w - 50 * d, h / 2 + 5 * d, Ui.tp);
                float max = w - 44 * d - 62 * d - Ui.tp.measureText(r.when);
                Ui.font(17, U.semi, r.missed() ? T.red : T.label);
                Ui.text(c, r.head, 44 * d, h / 2 - 3 * d, max);
                Ui.font(14, U.regular, T.label2);
                Ui.text(c, r.sub, 44 * d, h / 2 + 17 * d, max);
                G.draw(c, G.INFO, w - 28 * d, h / 2, 23 * d, a.tint);
            }

            @Override
            void tap(int i, float x, float y) {
                if (i == 0 || shown.isEmpty()) return;
                Recent r = shown.get(i - 1);
                if (x > getWidth() - U.dp(56) || r.number.isEmpty()) a.push(new ContactPage(a, r.person, r, r.number), false);
                else Tel.call(a, r.number);
            }

            @Override
            String[] actions(int i) {
                return i == 0 || shown.isEmpty() ? null : new String[] {"Delete"};
            }

            @Override
            void action(int i, int k) {
                Recent r = shown.remove(i - 1);
                a.recents.remove(r);
                Tel.deleteCalls(a, r.ids);
                list.reload();
            }

            @Override
            boolean hold(int i, float x, float y) {
                if (i == 0 || shown.isEmpty()) return false;
                final Recent r = shown.get(i - 1);
                if (r.number.isEmpty()) return false;
                final boolean known = r.person != null;
                Sheet.actions(a, r.title(), new String[] {"Call", "Message", "Copy Number",
                        known ? (r.person.starred ? "Remove from Favorites" : "Add to Favorites") : "Add to Contacts", "Delete"}, 4, -1, k -> {
                    if (k == 0) Tel.call(a, r.number);
                    else if (k == 1) Tel.sms(a, r.number);
                    else if (k == 2) a.copy(r.number);
                    else if (k == 3 && known) {
                        Tel.star(a, r.person, !r.person.starred);
                        a.load();
                    } else if (k == 3) a.push(new ContactEditor(a, null, r.number), true);
                    else {
                        Tel.deleteCalls(a, r.ids);
                        a.load();
                    }
                });
                return true;
            }
        });
        list.padBottom = Tabs.height();
        addView(bar, new LayoutParams(-1, -2));
        addView(list, new LayoutParams(-1, 0, 1));
    }

    @Override
    public void reload() {
        shown.clear();
        for (Recent r : a.recents) if (!missedOnly || r.missed()) shown.add(r);
        list.reload();
        removeCallbacks(midnight);
        postDelayed(midnight, nextDay());
    }

    /** The rows' "Yesterday" and weekdays are written when the log is read: read it again as the day turns. */
    private static long nextDay() {
        java.util.Calendar c = java.util.Calendar.getInstance();
        long now = c.getTimeInMillis();
        c.add(java.util.Calendar.DAY_OF_MONTH, 1);
        c.set(java.util.Calendar.HOUR_OF_DAY, 0);
        c.set(java.util.Calendar.MINUTE, 0);
        c.set(java.util.Calendar.SECOND, 1);
        return c.getTimeInMillis() - now;
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        removeCallbacks(midnight);
    }
}

// ───────────────────────────── Contacts ─────────────────────────────

/** The A-Z contact list with search. With a Pick it is the modal "choose a contact" sheet. */
final class ContactsPage extends LinearLayout implements PhoneActivity.Reload {
    interface Pick {
        void on(Person p);
    }

    private final PhoneActivity a;
    private final Pick pick;
    private final Bar bar;
    private final ListV list;
    /** Section letters (String) and people, in list order. */
    private final ArrayList<Object> rows = new ArrayList<>();
    private String[] names, nums;
    private int[] found;
    private String query = "";

    ContactsPage(PhoneActivity act, Pick onPick) {
        super(act);
        a = act;
        pick = onPick;
        setOrientation(VERTICAL);
        setBackgroundColor(T.bg);
        bar = new Bar(a, a.tint).title("Contacts");
        if (pick != null) bar.left(G.NONE, "Cancel", a::pop);
        else bar.add(G.PLUS, null, () -> a.push(new ContactEditor(a, null, null), true));
        list = new ListV(a, new Cells() {
            @Override
            int count() {
                if (found != null) return Math.max(1, found.length);
                return 2 + Math.max(1, rows.size());
            }

            private Object at(int i) {
                if (found != null) return found.length == 0 ? null : a.people.get(found[i]);
                return i < 2 || rows.isEmpty() ? null : rows.get(i - 2);
            }

            @Override
            int height(int i) {
                if (found != null) return U.dp(found.length == 0 ? 200 : 46);
                if (i == 0) return U.dp(pick != null ? 6 : 52);
                if (i == 1) return U.dp(48);
                if (rows.isEmpty()) return U.dp(220);
                return U.dp(rows.get(i - 2) instanceof String ? 28 : 46);
            }

            @Override
            float sep(int i) {
                return at(i) instanceof Person ? U.dp(16) : -1;
            }

            @Override
            boolean sticky(int i) {
                return at(i) instanceof String;
            }

            @Override
            boolean pressable(int i) {
                return at(i) instanceof Person;
            }

            @Override
            void draw(Canvas c, int i, float w, float h) {
                float d = U.d;
                Object o = at(i);
                if (o instanceof Person) {
                    // Last word in semibold, as the iOS list sorts and reads by family name.
                    String n = ((Person) o).shown;
                    int sp = n.lastIndexOf(' ');
                    float x = 16 * d, max = w - 52 * d;
                    if (sp > 0) {
                        Ui.font(17, U.regular, T.label);
                        float fw = Ui.tp.measureText(n, 0, sp + 1);
                        if (fw < max - 30 * d) {
                            c.drawText(n, 0, sp + 1, x, h / 2 + 6 * d, Ui.tp);
                            x += fw;
                            max -= fw;
                        } else {
                            sp = -1;
                        }
                    }
                    Ui.font(17, U.semi, T.label);
                    // Drawn as a range so scrolling allocates nothing; only a long name is cut down.
                    int from = sp > 0 ? sp + 1 : 0;
                    if (Ui.tp.measureText(n, from, n.length()) <= max) c.drawText(n, from, n.length(), x, h / 2 + 6 * d, Ui.tp);
                    else Ui.text(c, n.substring(from), x, h / 2 + 6 * d, max);
                } else if (o instanceof String) {
                    Ui.fill.setColor(T.dark ? 0xFF1C1C1E : 0xFFF2F2F7);
                    c.drawRect(0, 0, w, h, Ui.fill);
                    Ui.font(15, U.semi, T.label2);
                    c.drawText((String) o, 16 * d, h / 2 + 5.4f * d, Ui.tp);
                } else if (found != null) {
                    PhoneActivity.empty(c, "No Results", w, h);
                } else if (i == 0) {
                    if (pick == null) PhoneActivity.bigTitle(c, "Contacts");
                } else if (i == 1) {
                    Ui.fill.setColor(T.fill);
                    c.drawRoundRect(16 * d, 4 * d, w - 16 * d, 40 * d, 11 * d, 11 * d, Ui.fill);
                    G.draw(c, G.SEARCH, 34 * d, 22 * d, 16 * d, T.label2);
                    Ui.font(17, U.regular, T.label2);
                    c.drawText("Search", 48 * d, 28 * d, Ui.tp);
                } else {
                    PhoneActivity.empty(c, AppAct.has(a, Manifest.permission.READ_CONTACTS) ? "No Contacts" : "No Access to Contacts", w, h);
                }
            }

            @Override
            void tap(int i, float x, float y) {
                Object o = at(i);
                if (o instanceof Person) {
                    Person p = (Person) o;
                    if (pick != null) {
                        a.hideKeyboard();
                        a.pop();
                        pick.on(p);
                    } else {
                        a.hideKeyboard();
                        a.push(new ContactPage(a, p, null, null), false);
                    }
                } else if (found == null && i == 1) {
                    search();
                }
            }
        });
        if (pick == null) {
            list.padBottom = Tabs.height();
            ClockActivity.fade(bar, list);
        }
        addView(bar, new LayoutParams(-1, -2));
        addView(list, new LayoutParams(-1, 0, 1));
        if (pick != null) reload();
    }

    private void search() {
        found = new int[0];
        apply("");
        bar.search("Search", this::apply, () -> {
            found = null;
            query = "";
            index();
            list.reload();
            list.toTop();
        });
    }

    private void apply(String q) {
        if (!bar.searching() && found == null) return;
        query = q.trim();
        if (query.isEmpty()) {
            found = new int[a.people.size()];
            for (int i = 0; i < found.length; i++) found[i] = i;
        } else {
            found = Core.nativeSearchApps(names, nums, query);
        }
        list.index = null;
        list.reload();
        list.toTop();
    }

    private static final String LETTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ#";

    /** The full A-Z # rail; a letter with no section jumps to the next one that has people. */
    private void index() {
        int[] at = new int[LETTERS.length()];
        java.util.Arrays.fill(at, -1);
        int last = -1;
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i) instanceof String) {
                last = i + 2;
                at[LETTERS.indexOf((String) rows.get(i))] = last;
            }
        }
        for (int i = at.length - 1, next = last; i >= 0; i--) {
            if (at[i] < 0) at[i] = next; else next = at[i];
        }
        list.index = last < 0 ? null : LETTERS;
        list.indexRow = at;
        list.requestLayout();
    }

    @Override
    public void reload() {
        rows.clear();
        int n = a.people.size();
        names = new String[n];
        nums = new String[n];
        char last = 0;
        ArrayList<Person> other = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Person p = a.people.get(i);
            names[i] = p.name;
            nums[i] = p.joined();
            char ch = p.name.isEmpty() ? '#' : Character.toUpperCase(p.name.charAt(0));
            if (ch < 'A' || ch > 'Z') {
                other.add(p);
                continue;
            }
            if (ch != last) {
                rows.add(String.valueOf(ch));
                last = ch;
            }
            rows.add(p);
        }
        if (!other.isEmpty()) {
            rows.add("#");
            rows.addAll(other);
        }
        if (found != null) {
            apply(query);
        } else {
            index();
            list.reload();
        }
    }
}

// ───────────────────────────── Contact card ─────────────────────────────

/** A contact, or an unknown number from Recents, with its quick actions and call history. */
final class ContactPage extends LinearLayout implements PhoneActivity.Reload {
    private static final int HEAD = 0, ACTIONS = 1, GAP = 2, FIELD = 3, BUTTON = 4, LINE = 5;

    private static final class Item {
        int kind, color;
        String a, b;
        Runnable run;
    }

    private final PhoneActivity a;
    private Person p;
    private final Recent recent;
    private final String number;
    private final ArrayList<Item> items = new ArrayList<>();
    private final ListV list;
    private final Bar bar;
    private Bar.Item edit;

    ContactPage(PhoneActivity act, Person person, Recent r, String num) {
        super(act);
        a = act;
        p = person;
        recent = r;
        number = num != null ? num : person != null ? person.number() : "";
        setOrientation(VERTICAL);
        setBackgroundColor(T.group);
        bar = new Bar(a, a.tint).left(G.CHEV_L, r != null ? "Recents" : "Back", a::pop);
        edit = bar.add(G.NONE, "Edit", () -> {
            if (p != null) a.push(new ContactEditor(a, p, null), true);
        });
        list = new ListV(a, new Cells() {
            @Override
            int count() {
                return items.size();
            }

            @Override
            int height(int i) {
                switch (items.get(i).kind) {
                    case HEAD: return U.dp(176);
                    case ACTIONS: return U.dp(74);
                    case GAP: return U.dp(18);
                    case FIELD: return U.dp(62);
                    case LINE: return U.dp(38);
                    default: return U.dp(46);
                }
            }

            @Override
            boolean card(int i) {
                return items.get(i).kind >= FIELD;
            }

            @Override
            float sep(int i) {
                return items.get(i).kind >= FIELD ? U.dp(16) : -1;
            }

            @Override
            boolean pressable(int i) {
                return items.get(i).run != null && items.get(i).kind >= FIELD;
            }

            @Override
            void draw(Canvas c, int i, float w, float h) {
                float d = U.d;
                Item it = items.get(i);
                switch (it.kind) {
                    case HEAD:
                        Ui.avatar(c, w / 2, 62 * d, 50 * d, p != null ? Ui.initials(p.name) : "", p != null ? Tel.photo(a, p.photo) : null);
                        Ui.font(28, U.semi, T.label, Paint.Align.CENTER);
                        float tw = Ui.tp.measureText(it.a);
                        if (tw > w - 40 * d) Ui.tp.setTextSize(28 * d * (w - 40 * d) / tw);
                        c.drawText(it.a, w / 2, 152 * d, Ui.tp);
                        break;
                    case ACTIONS: {
                        String[] names = {"message", "call", "WhatsApp", p == null ? "add" : "favorite"};
                        int[] glyphs = {G.BUBBLE, G.PHONE, G.BUBBLE, p == null ? G.PLUS : p.starred ? G.STAR_FILL : G.STAR};
                        float cw = (w - 32 * d - 24 * d) / 4;
                        for (int k = 0; k < 4; k++) {
                            float l = 16 * d + k * (cw + 8 * d);
                            Ui.fill.setColor(T.card);
                            c.drawRoundRect(l, 4 * d, l + cw, 62 * d, 14 * d, 14 * d, Ui.fill);
                            int col = number.isEmpty() && k < 3 ? T.label3 : k == 2 ? T.green : a.tint;
                            G.draw(c, glyphs[k], l + cw / 2, 25 * d, 22 * d, col);
                            Ui.font(11, U.medium, col, Paint.Align.CENTER);
                            c.drawText(names[k], l + cw / 2, 52 * d, Ui.tp);
                        }
                        break;
                    }
                    case FIELD:
                        Ui.font(14, U.regular, T.label);
                        c.drawText(it.a, 16 * d, 24 * d, Ui.tp);
                        Ui.font(17, U.regular, it.color);
                        Ui.text(c, it.b, 16 * d, 47 * d, w - 32 * d);
                        break;
                    case BUTTON:
                        Ui.font(17, U.regular, it.color);
                        c.drawText(it.a, 16 * d, h / 2 + 6 * d, Ui.tp);
                        break;
                    case LINE:
                        Ui.font(14, U.regular, T.label2);
                        c.drawText(it.a, 16 * d, h / 2 + 5 * d, Ui.tp);
                        Ui.font(14, U.regular, T.label2, Paint.Align.RIGHT);
                        c.drawText(it.b, w - 16 * d, h / 2 + 5 * d, Ui.tp);
                        break;
                    default:
                        break;
                }
            }

            @Override
            void tap(int i, float x, float y) {
                Item it = items.get(i);
                if (it.kind == ACTIONS) {
                    int k = (int) U.clamp((x - U.dp(16)) * 4 / (getWidth() - U.dp(32)), 0, 3);
                    if (k == 3) {
                        if (p == null) {
                            a.push(new ContactEditor(a, null, number), true);
                        } else {
                            Tel.star(a, p, !p.starred);
                            list.invalidate();
                            a.load();
                        }
                    } else if (!number.isEmpty()) {
                        final int what = k;
                        if (p != null && p.numbers.size() > 1) {
                            String[] opts = new String[p.numbers.size()];
                            for (int j = 0; j < opts.length; j++) opts[j] = Tel.typeLabel(a, p.types.get(j)) + "  " + Tel.pretty(p.numbers.get(j));
                            Sheet.actions(a, null, opts, -1, -1, j -> act(what, p.numbers.get(j)));
                        } else {
                            act(what, number);
                        }
                    }
                } else if (it.run != null) {
                    it.run.run();
                }
            }

            @Override
            boolean hold(int i, float x, float y) {
                final Item it = items.get(i);
                if (it.kind != FIELD) return false;
                Sheet.actions(a, null, new String[] {"Copy"}, -1, -1, k -> a.copy(it.b));
                return true;
            }
        });
        addView(bar, new LayoutParams(-1, -2));
        addView(list, new LayoutParams(-1, 0, 1));
        build();
    }

    private void act(int what, String n) {
        if (what == 0) Tel.sms(a, n);
        else if (what == 1) Tel.call(a, n);
        else Tel.whatsapp(a, n);
    }

    private Item add(int kind, String s, String t, int color, Runnable run) {
        Item it = new Item();
        it.kind = kind;
        it.a = s;
        it.b = t;
        it.color = color;
        it.run = run;
        items.add(it);
        return it;
    }

    private void build() {
        items.clear();
        edit.off = p == null;
        edit.text = p == null ? "" : "Edit";
        bar.invalidate();
        add(HEAD, p != null ? (p.name.isEmpty() ? "No Name" : p.name) : number.isEmpty() ? "No Caller ID" : Tel.pretty(number), null, 0, null);
        add(ACTIONS, null, null, 0, null);
        if (p != null) {
            for (int i = 0; i < p.numbers.size(); i++) {
                final String n = p.numbers.get(i);
                add(FIELD, Tel.typeLabel(a, p.types.get(i)), Tel.pretty(n), a.tint, () -> Tel.call(a, n));
            }
        } else if (!number.isEmpty()) {
            add(FIELD, "phone", Tel.pretty(number), a.tint, () -> Tel.call(a, number));
        }
        if (recent != null) {
            add(GAP, null, null, 0, null);
            for (long[] call : recent.calls) {
                int type = (int) call[0];
                String kind = type == CallLog.Calls.OUTGOING_TYPE ? "Outgoing Call" : type == CallLog.Calls.MISSED_TYPE ? "Missed Call"
                        : type == CallLog.Calls.REJECTED_TYPE ? "Declined Call" : type == CallLog.Calls.BLOCKED_TYPE ? "Blocked Call" : "Incoming Call";
                String dur = Tel.duration(call[2]);
                String day = Tel.when(a, call[1]);
                String time = android.text.format.DateFormat.getTimeFormat(a).format(new java.util.Date(call[1]));
                add(LINE, (day.equals(time) ? "Today" : day) + "  " + time, kind + (dur.isEmpty() ? "" : "  " + dur), 0, null);
            }
        }
        add(GAP, null, null, 0, null);
        if (!number.isEmpty()) add(BUTTON, "Send Message", null, a.tint, () -> Tel.sms(a, number));
        if (p == null && !number.isEmpty()) {
            add(BUTTON, "Create New Contact", null, a.tint, () -> a.push(new ContactEditor(a, null, number), true));
            add(BUTTON, "Copy Number", null, a.tint, () -> a.copy(number));
        }
        if (p != null) {
            add(BUTTON, "Share Contact", null, a.tint, () -> {
                StringBuilder b = new StringBuilder(p.name);
                for (String n : p.numbers) b.append('\n').append(n);
                Tel.open(a, Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, b.toString()), null));
            });
            add(BUTTON, p.starred ? "Remove from Favorites" : "Add to Favorites", null, a.tint, () -> {
                Tel.star(a, p, !p.starred);
                build();
                a.load();
            });
            add(GAP, null, null, 0, null);
            add(BUTTON, "Delete Contact", null, T.red, () -> Sheet.confirm(a, "Delete Contact?", p.name, "Delete", true, () -> {
                Tel.delete(a, p);
                a.pop();
                a.load();
            }));
        }
        add(GAP, null, null, 0, null);
        list.reload();
    }

    @Override
    public void reload() {
        if (p != null) {
            Person now = a.person(p.id);
            if (now == null) {
                if (a.top() == this) a.pop();
                return;
            }
            p = now;
        } else {
            p = a.byNumber(number);
        }
        build();
    }
}

// ───────────────────────────── Contact editor ─────────────────────────────

/** New Contact / Edit: plain fields on grouped cards, saved through the contacts provider. */
final class ContactEditor extends LinearLayout {
    private static final int[] TYPES = {Phone.TYPE_MOBILE, Phone.TYPE_HOME, Phone.TYPE_WORK, Phone.TYPE_OTHER};
    private final PhoneActivity a;
    private final LinearLayout phones;
    private final ArrayList<EditText> numberFields = new ArrayList<>();
    private final ArrayList<int[]> numberTypes = new ArrayList<>();

    /** A white (or dark) rounded group, hairlines between its rows. */
    private static final class Card extends LinearLayout {
        Card(Context c) {
            super(c);
            setOrientation(VERTICAL);
            setWillNotDraw(false);
        }

        @Override
        protected void onDraw(Canvas c) {
            float d = U.d;
            Ui.fill.setColor(T.card);
            c.drawRoundRect(0, 0, getWidth(), getHeight(), 20 * d, 20 * d, Ui.fill);
            Ui.fill.setColor(T.sep);
            for (int i = 1; i < getChildCount(); i++) {
                float y = getChildAt(i).getTop();
                c.drawRect(16 * d, y, getWidth(), y + Math.max(1, d / 2), Ui.fill);
            }
        }
    }

    ContactEditor(PhoneActivity act, final Person existing, String number) {
        super(act);
        a = act;
        setOrientation(VERTICAL);
        setBackgroundColor(T.dark ? 0xFF1C1C1E : T.group);
        final Person p = existing != null ? existing : new Person();
        if (existing != null) Tel.details(a, p);
        final EditText first = field("First name", p.first, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PERSON_NAME | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        final EditText last = field("Last name", p.last, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PERSON_NAME | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        final EditText email = field("Email", p.email, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);

        Bar bar = new Bar(a, a.tint).title(existing == null ? "New Contact" : "Edit Contact").left(G.NONE, "Cancel", a::pop);
        bar.add(G.NONE, "Done", () -> {
            ArrayList<String> nums = new ArrayList<>();
            ArrayList<Integer> types = new ArrayList<>();
            for (int i = 0; i < numberFields.size(); i++) {
                String n = numberFields.get(i).getText().toString().trim();
                if (n.isEmpty()) continue;
                nums.add(n);
                types.add(TYPES[numberTypes.get(i)[0]]);
            }
            String f = first.getText().toString().trim(), l = last.getText().toString().trim(), e = email.getText().toString().trim();
            if (f.isEmpty() && l.isEmpty() && nums.isEmpty() && e.isEmpty()) {
                a.pop();
                return;
            }
            if (!AppAct.has(a, Manifest.permission.WRITE_CONTACTS)) {
                a.need(Manifest.permission.WRITE_CONTACTS);
                return;
            }
            if (Tel.save(a, p, f, l, nums, types, e)) {
                a.pop();
                a.load();
            } else {
                Sheet.confirm(a, "Could Not Save", "The contact could not be written.", "OK", false, null);
            }
        }).bold = true;

        LinearLayout body = new LinearLayout(a);
        body.setOrientation(VERTICAL);
        int m = U.dp(16);
        body.setPadding(m, U.dp(12), m, U.dp(40));
        Card name = new Card(a);
        name.addView(row(first));
        name.addView(row(last));
        body.addView(name, new LayoutParams(-1, -2));
        phones = new Card(a);
        LayoutParams gap = new LayoutParams(-1, -2);
        gap.topMargin = U.dp(24);
        body.addView(phones, gap);
        TextView more = new TextView(a);
        more.setText("Add Phone");
        more.setTextColor(a.tint);
        more.setTextSize(TypedValue.COMPLEX_UNIT_PX, 17 * U.d);
        more.setGravity(Gravity.CENTER_VERTICAL);
        more.setPadding(m, 0, m, 0);
        more.setOnClickListener(v -> a.showKeyboard(phone("", Phone.TYPE_MOBILE)));
        phones.addView(more, new LayoutParams(-1, U.dp(46)));
        for (int i = 0; i < p.numbers.size(); i++) phone(p.numbers.get(i), p.types.get(i));
        if (number != null && !number.isEmpty()) phone(number, Phone.TYPE_MOBILE);
        if (numberFields.isEmpty()) phone("", Phone.TYPE_MOBILE);
        Card mail = new Card(a);
        mail.addView(row(email));
        gap = new LayoutParams(-1, -2);
        gap.topMargin = U.dp(24);
        body.addView(mail, gap);

        ScrollView scroll = new ScrollView(a);
        scroll.setOverScrollMode(OVER_SCROLL_NEVER);
        scroll.addView(body);
        addView(bar, new LayoutParams(-1, -2));
        addView(scroll, new LayoutParams(-1, 0, 1));
        if (existing == null) a.showKeyboard(first);
    }

    private EditText field(String hint, String text, int type) {
        EditText e = Ui.field(a, 17, hint, a.tint);
        e.setSingleLine(true);
        e.setInputType(type);
        e.setText(text);
        e.setGravity(Gravity.CENTER_VERTICAL);
        return e;
    }

    private View row(EditText e) {
        FrameLayout f = new FrameLayout(a);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, U.dp(46));
        lp.leftMargin = lp.rightMargin = U.dp(16);
        f.addView(e, lp);
        return f;
    }

    /** One number row: remove button, type (tap to change), the number itself. */
    private EditText phone(String number, int type) {
        final int[] t = {0};
        for (int i = 0; i < TYPES.length; i++) if (TYPES[i] == type) t[0] = i;
        final LinearLayout row = new LinearLayout(a);
        row.setGravity(Gravity.CENTER_VERTICAL);
        final EditText e = field("Phone", number, InputType.TYPE_CLASS_PHONE);
        View del = new View(a) {
            @Override
            protected void onDraw(Canvas c) {
                float d = U.d, cx = getWidth() / 2f, cy = getHeight() / 2f;
                Ui.fill.setColor(T.red);
                c.drawCircle(cx, cy, 11 * d, Ui.fill);
                Ui.fill.setColor(0xFFFFFFFF);
                c.drawRoundRect(cx - 6 * d, cy - 1.2f * d, cx + 6 * d, cy + 1.2f * d, d, d, Ui.fill);
            }
        };
        final TextView label = new TextView(a);
        label.setText(Tel.typeLabel(a, TYPES[t[0]]));
        label.setTextColor(a.tint);
        label.setTextSize(TypedValue.COMPLEX_UNIT_PX, 16 * U.d);
        label.setOnClickListener(v -> {
            String[] names = new String[TYPES.length];
            for (int i = 0; i < names.length; i++) names[i] = Tel.typeLabel(a, TYPES[i]);
            Sheet.actions(a, null, names, -1, t[0], k -> {
                t[0] = k;
                label.setText(names[k]);
            });
        });
        del.setOnClickListener(v -> {
            int at = numberFields.indexOf(e);
            if (at >= 0) {
                numberFields.remove(at);
                numberTypes.remove(at);
            }
            phones.removeView(row);
        });
        row.addView(del, new LayoutParams(U.dp(50), U.dp(46)));
        row.addView(label, new LayoutParams(U.dp(72), -2));
        row.addView(e, new LayoutParams(0, U.dp(46), 1));
        phones.addView(row, phones.getChildCount() - 1, new LayoutParams(-1, -2));
        numberFields.add(e);
        numberTypes.add(t);
        return e;
    }
}

// ───────────────────────────── Keypad ─────────────────────────────

/** The dial pad: round keys with DTMF tones, T9 matches from Contacts above them, the green call button below. */
final class KeypadPage extends View implements PhoneActivity.Reload {
    private static final String KEYS = "123456789*0#";
    private static final String[] SUB = {"", "A B C", "D E F", "G H I", "J K L", "M N O", "P Q R S", "T U V", "W X Y Z", "", "+", ""};
    private static final int CALL = 12, BACK = 13, HEADER = 14;

    private PhoneActivity a;
    private final StringBuilder num = new StringBuilder();
    private final float[][] hi = new float[14][];
    private String[] names, nums;
    private int[] match;
    private Person exact;
    private int down = -1;
    private boolean held;
    private float D, gx, gy, gridL, gridT, matchY;
    private ToneGenerator tone;

    private final Runnable hold = () -> {
        if (down < 0) return;
        held = true;
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        if (down == 10 && num.length() > 0) {
            num.setCharAt(num.length() - 1, '+');
        } else if (down == 0 && num.length() == 1) {
            num.setLength(0);
            Tel.open(a, new Intent(Intent.ACTION_CALL, Uri.fromParts("voicemail", "", null)));
        } else if (down == BACK) {
            num.setLength(0);
        } else if (down == HEADER) {
            final ClipboardManager cm = a.getSystemService(ClipboardManager.class);
            Sheet.actions(a, null, num.length() > 0 ? new String[] {"Paste", "Copy"} : new String[] {"Paste"}, -1, -1, k -> {
                if (k == 1) {
                    a.copy(num.toString());
                    return;
                }
                ClipData cd = cm.getPrimaryClip();
                if (cd != null && cd.getItemCount() > 0) set(String.valueOf(cd.getItemAt(0).coerceToText(a)));
            });
        }
        changed();
    };

    KeypadPage(PhoneActivity act) {
        super(act);
        a = act;
        for (int i = 0; i < hi.length; i++) hi[i] = Anim.make(0, 520, 1);
    }

    /** Fills in a number handed over by a tel: link or a paste, keeping only what can be dialled. */
    void set(String s) {
        num.setLength(0);
        if (s != null) {
            for (int i = 0; i < s.length() && num.length() < 40; i++) {
                char ch = s.charAt(i);
                if (ch >= '0' && ch <= '9' || ch == '*' || ch == '#' || ch == '+' && num.length() == 0 || ch == ',' || ch == ';') num.append(ch);
            }
        }
        changed();
    }

    private void changed() {
        match = null;
        exact = null;
        if (num.length() > 0 && names != null) {
            String s = num.toString();
            exact = a.byNumber(s);
            if (exact == null && num.length() >= 2) match = Core.nativeT9(names, nums, s);
        }
        invalidate();
    }

    @Override
    public void reload() {
        int n = a.people.size();
        names = new String[n];
        nums = new String[n];
        for (int i = 0; i < n; i++) {
            names[i] = a.people.get(i).name;
            nums[i] = a.people.get(i).joined();
        }
        changed();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        float d = U.d, avail = h - Tabs.height();
        gy = 14 * d;
        D = Math.min(78 * d, (avail - 128 * d - 4 * gy) / 5);
        gx = Math.min(26 * d, (w - 3 * D) / 4);
        gridL = (w - 3 * D - 2 * gx) / 2;
        gridT = avail - 10 * d - 5 * D - 4 * gy;
    }

    private float kx(int col) {
        return gridL + D / 2 + col * (D + gx);
    }

    private float ky(int row) {
        return gridT + D / 2 + row * (D + gy);
    }

    @Override
    protected void onDraw(Canvas c) {
        float d = U.d, w = getWidth();
        // number
        if (num.length() > 0) {
            String s = Tel.pretty(num.toString());
            Ui.font(38, U.regular, T.label, Paint.Align.CENTER);
            float tw = Ui.tp.measureText(s), max = w - 56 * d;
            if (tw > max) Ui.tp.setTextSize(Math.max(20 * d, 38 * d * max / tw));
            float ny = gridT - 62 * d;
            c.drawText(s, w / 2, ny, Ui.tp);
            matchY = ny + 30 * d;
            String line;
            int col = T.label2;
            if (exact != null) {
                line = exact.name;
            } else if (match != null && match.length > 0) {
                Person p = a.people.get(match[0]);
                line = p.name + "  " + Tel.pretty(p.number()) + (match.length > 1 ? "  +" + (match.length - 1) : "");
                col = a.tint;
            } else {
                line = "Add Number";
                col = a.tint;
            }
            Ui.font(16, U.regular, col, Paint.Align.CENTER);
            float lw = Ui.tp.measureText(line);
            if (lw > w - 40 * d) {
                Ui.tp.setTextAlign(Paint.Align.LEFT);
                Ui.text(c, line, 20 * d, matchY, w - 40 * d);
            } else {
                c.drawText(line, w / 2, matchY, Ui.tp);
            }
        }
        // keys
        int base = T.dark ? 0xFF333333 : 0xFFE5E5EA, lit = T.dark ? 0xFF737373 : 0xFFC7C7CC;
        for (int i = 0; i < 12; i++) {
            float cx = kx(i % 3), cy = ky(i / 3);
            Ui.fill.setColor(Ui.mix(base, lit, hi[i][0]));
            c.drawCircle(cx, cy, D / 2, Ui.fill);
            boolean sub = !SUB[i].isEmpty();
            char ch = KEYS.charAt(i);
            Ui.font(ch == '*' ? 44 : 35, U.regular, T.label, Paint.Align.CENTER);
            Ui.tp.setTextSize(Ui.tp.getTextSize() * D / (78 * d));
            c.drawText(KEYS, i, i + 1, cx, cy + (ch == '*' ? 22 : sub || i == 0 ? 7 : 12) * d * D / (78 * d), Ui.tp);
            if (sub) {
                Ui.font(i == 10 ? 15 : 10, U.semi, T.label, Paint.Align.CENTER);
                Ui.tp.setLetterSpacing(i == 10 ? 0 : 0.08f);
                c.drawText(SUB[i], cx, cy + 23 * d * D / (78 * d), Ui.tp);
                Ui.tp.setLetterSpacing(0);
            }
        }
        float cy = ky(4);
        G.disc(c, G.PHONE, kx(1), cy, D / 2, Ui.mix(T.green, 0xFF1E8E3E, hi[CALL][0]), 0xFFFFFFFF);
        if (num.length() > 0) G.draw(c, G.BACKSPACE, kx(2), cy, 30 * d, U.alpha(T.label2, 1 - 0.5f * hi[BACK][0]));
    }

    private int hit(float x, float y) {
        if (y < gridT - gy) return num.length() > 0 || y < gridT - 30 * U.d ? HEADER : -1;
        int col = (int) Math.floor((x - gridL + gx / 2) / (D + gx)), row = (int) Math.floor((y - gridT + gy / 2) / (D + gy));
        if (col < 0 || col > 2 || row < 0 || row > 4) return -1;
        if (row < 4) return row * 3 + col;
        return col == 1 ? CALL : col == 2 && num.length() > 0 ? BACK : -1;
    }

    private void beep(int key) {
        try {
            if (Settings.System.getInt(a.getContentResolver(), Settings.System.DTMF_TONE_WHEN_DIALING, 1) == 0) return;
            AudioManager am = a.getSystemService(AudioManager.class);
            if (am.getRingerMode() != AudioManager.RINGER_MODE_NORMAL) return;
            if (tone == null) tone = new ToneGenerator(AudioManager.STREAM_DTMF, 70);
            int t = key < 9 ? ToneGenerator.TONE_DTMF_1 + key : key == 9 ? ToneGenerator.TONE_DTMF_S : key == 10 ? ToneGenerator.TONE_DTMF_0 : ToneGenerator.TONE_DTMF_P;
            tone.startTone(t, 130);
        } catch (RuntimeException ignored) {
            tone = null;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                down = hit(e.getX(), e.getY());
                held = false;
                if (down < 0) return true;
                if (down < 12) {
                    if (num.length() < 40) num.append(KEYS.charAt(down));
                    beep(down);
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    changed();
                }
                if (down < HEADER) {
                    Anim.snap(hi[down], 1);
                    invalidate();
                }
                removeCallbacks(hold);
                if (down == 0 || down == 10 || down == BACK || down == HEADER) postDelayed(hold, 480);
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                removeCallbacks(hold);
                int k = down;
                down = -1;
                if (k < 0) return true;
                if (k < HEADER) Anim.to(this, hi[k], 0);
                if (held || e.getActionMasked() == MotionEvent.ACTION_CANCEL || hit(e.getX(), e.getY()) != k) return true;
                if (k == BACK) {
                    if (num.length() > 0) num.setLength(num.length() - 1);
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    changed();
                } else if (k == CALL) {
                    if (num.length() == 0) {
                        // As on iOS: the call button on an empty pad brings back the last number dialled.
                        for (Recent r : a.recents) {
                            if (r.type == CallLog.Calls.OUTGOING_TYPE && !r.number.isEmpty()) {
                                set(r.number);
                                break;
                            }
                        }
                    } else {
                        String n = num.toString();
                        num.setLength(0);
                        changed();
                        Tel.call(a, n);
                    }
                } else if (k == HEADER && num.length() > 0 && e.getY() > matchY - U.dp(22)) {
                    if (exact != null) a.push(new ContactPage(a, exact, null, null), false);
                    else if (match != null && match.length > 0) pickMatch();
                    else a.push(new ContactEditor(a, null, num.toString()), true);
                }
                return true;
            }
            default:
                return true;
        }
    }

    private void pickMatch() {
        final int n = Math.min(6, match.length);
        if (n == 1) {
            set(a.people.get(match[0]).number());
            return;
        }
        String[] items = new String[n];
        for (int i = 0; i < n; i++) {
            Person p = a.people.get(match[i]);
            items[i] = p.name;
        }
        final int[] m = match;
        Sheet.actions(a, null, items, -1, -1, k -> set(a.people.get(m[k]).number()));
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (tone != null) tone.release();
        tone = null;
    }
}
