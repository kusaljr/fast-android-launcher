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
import android.graphics.RenderNode;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.net.Uri;
import android.os.Bundle;
import android.provider.CallLog;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.provider.Settings;
import android.telecom.TelecomManager;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsAnimation;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Phone: Calls (with the favorites on top), Contacts and the Keypad, under floating Liquid Glass. */
public final class PhoneActivity extends AppAct {
    interface Reload {
        void reload();
    }

    static final int CALLS = 0, CONTACTS = 1, KEYPAD = 2;

    ArrayList<Person> people = new ArrayList<>();
    ArrayList<Recent> recents = new ArrayList<>();
    SharedPreferences prefs;
    int tint;
    private Front front;
    private boolean loading, again;

    @Override
    boolean bleed() {
        return true;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("phone", 0);
        tint = T.blue;
        front = new Front(this);
        pushNow(front);
        front.select(prefs.contains("page") ? prefs.getInt("page", KEYPAD) : page(prefs.getInt("tab", 3)), false);
        handle(getIntent());
        need(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS, Manifest.permission.READ_CALL_LOG,
                Manifest.permission.WRITE_CALL_LOG, Manifest.permission.CALL_PHONE, Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.ANSWER_PHONE_CALLS);
    }

    /** The "tab" of an intent: 0 Favorites, 1 Recents, 2 Contacts, 3 Keypad. */
    private static int page(int tab) {
        return tab <= 1 ? CALLS : tab == 2 ? CONTACTS : KEYPAD;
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
            front.select(page(i.getIntExtra("tab", 3)), false);
        } else if (u != null && ("tel".equals(u.getScheme()) || "voicemail".equals(u.getScheme()))) {
            home();
            front.select(KEYPAD, false);
            front.keypad.set(u.getSchemeSpecificPart());
        } else if (Intent.ACTION_DIAL.equals(act)) {
            home();
            front.select(KEYPAD, false);
        } else if (Intent.ACTION_CALL_BUTTON.equals(act) || Intent.ACTION_VIEW.equals(act)) {
            home();
            front.select(CALLS, false);
        }
        setIntent(new Intent());
    }

    /** Back to the tabs, whatever was pushed on top of them. */
    private void home() {
        if (sheet != null) sheet.dismiss();
        front.dock.search(false, false);
        while (stack.size() > 2) root.removeView(stack.remove(stack.size() - 1));
        if (stack.size() > 1) pop();
    }

    @Override
    boolean onBack() {
        if (stack.size() > 1 || !front.dock.searching) return false;
        front.dock.search(false, true);
        return true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        load();
        front.resumed();
        // A contact card is dark in both appearances.
        if (top() instanceof ContactPage) ShellService.appBar(0);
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
                front.reload();
                for (View v : stack) if (v != front && v instanceof Reload) ((Reload) v).reload();
                if (again) {
                    again = false;
                    load();
                }
            });
        }, "phone-load").start();
    }

    /** Calls is on screen: the missed ones have been seen. */
    void seen() {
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

    /** Contacts by name or number, best match first. */
    ArrayList<Person> find(String q) {
        String[] names = new String[people.size()], nums = new String[people.size()];
        for (int i = 0; i < names.length; i++) {
            names[i] = people.get(i).name;
            nums[i] = people.get(i).joined();
        }
        ArrayList<Person> out = new ArrayList<>();
        for (int i : Core.nativeSearchApps(names, nums, q)) out.add(people.get(i));
        return out;
    }

    void copy(String s) {
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("number", s));
    }

    /** Where a finger is, for a menu to grow from. */
    static float[] spot(float x, float y) {
        return new float[] {x, y, 18 * U.d, 18 * U.d, 18 * U.d};
    }

    /** Every number of a contact, worded for a menu. */
    String[] numbers(Person p) {
        String[] items = new String[p.numbers.size()];
        for (int i = 0; i < items.length; i++) items[i] = Tel.typeLabel(this, p.types.get(i)) + "  " + Tel.pretty(p.numbers.get(i));
        return items;
    }

    /** Calls a contact: straight away with one number, after asking which with several. */
    void call(final Person p, float x, float y, Liquid.Behind behind) {
        if (p.numbers.size() == 1) {
            Tel.call(this, p.number());
        } else if (p.numbers.size() > 1) {
            Menu.open(this, spot(x, y), p.name, numbers(p), null, -1, -1, behind, null, k -> Tel.call(this, p.numbers.get(k)));
        } else {
            push(new ContactPage(this, p, null, null), false);
        }
    }

    static void empty(Canvas c, int glyph, String s, float w, float h) {
        G.draw(c, glyph, w / 2, h / 2 - 26 * U.d, 44 * U.d, T.label3);
        Ui.font(19, U.semi, T.label2, Paint.Align.CENTER);
        c.drawText(s, w / 2, h / 2 + 24 * U.d, Ui.tp);
    }
}

// ───────────────────────────── the front ─────────────────────────────

/** A page of the front: a list, or whatever it draws, that its glass can look through to. */
abstract class Leaf extends FrameLayout implements PhoneActivity.Reload, Liquid.Behind {
    final PhoneActivity a;
    ListV list;
    Top top;

    Leaf(PhoneActivity a) {
        super(a);
        this.a = a;
    }

    void edges(int t, int b) {
        if (top != null) top.inset(t);
    }

    @Override
    public void draw(Canvas c, float from, float to) {
        c.drawColor(T.bg);
        list.behind(c, from, to);
    }

    /** The list, with everything that follows it when it scrolls. */
    void moved(Runnable also) {
        final Runnable first = list.onScroll;
        list.onScroll = () -> {
            if (first != null) first.run();
            also.run();
        };
    }
}

/** The three tabs and the search, one on top of the other, and the dock over all of them. */
final class Front extends FrameLayout implements Edge, PhoneActivity.Reload, Dock.Host {
    private final PhoneActivity a;
    private final Leaf[] pages = new Leaf[3];
    private final FindPage find;
    final KeypadPage keypad;
    final Dock dock;
    private int at = -1, insetT, insetB;
    /** The keyboard is on its way, and moves the dock itself. */
    private boolean riding;

    Front(PhoneActivity act) {
        super(act);
        a = act;
        setBackgroundColor(T.bg);
        pages[0] = new CallsPage(a);
        pages[1] = new ContactsPage(a, null);
        pages[2] = keypad = new KeypadPage(a);
        find = new FindPage(a);
        dock = new Dock(a, new int[] {G.PHONE, G.PERSON, G.KEYPAD}, new String[] {"Calls", "Contacts", "Keypad"}, this);
        for (Leaf p : pages) {
            p.setVisibility(GONE);
            addView(p, new LayoutParams(-1, -1));
            if (p.list != null) p.moved(dock::invalidate);
        }
        find.setVisibility(GONE);
        find.moved(dock::invalidate);
        addView(find, new LayoutParams(-1, -1));
        addView(dock, new LayoutParams(-1, Dock.height(), Gravity.BOTTOM));
        setWindowInsetsAnimationCallback(new WindowInsetsAnimation.Callback(WindowInsetsAnimation.Callback.DISPATCH_MODE_STOP) {
            @Override
            public void onPrepare(WindowInsetsAnimation an) {
                if ((an.getTypeMask() & WindowInsets.Type.ime()) != 0) riding = true;
            }

            @Override
            public WindowInsets onProgress(WindowInsets in, List<WindowInsetsAnimation> running) {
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

    private void lift(int ime) {
        dock.setTranslationY(-Math.max(0, ime - insetB + U.dp(4)) * (ime > insetB ? 1 : 0));
        dock.invalidate();
    }

    @Override
    public void edges(int top, int bottom, int ime) {
        insetT = top;
        insetB = bottom;
        LayoutParams lp = (LayoutParams) dock.getLayoutParams();
        if (lp.bottomMargin != bottom - U.dp(4)) {
            lp.bottomMargin = bottom - U.dp(4);
            dock.requestLayout();
        }
        for (Leaf p : pages) p.edges(top, bottom + Dock.height());
        find.edges(top, Math.max(bottom, ime) + Dock.height());
        if (!riding) lift(ime);
    }

    private Leaf shown() {
        return dock.searching ? find : pages[Math.max(0, at)];
    }

    void select(int i, boolean glide) {
        if (i != at) {
            at = i;
            for (int k = 0; k < pages.length; k++) pages[k].setVisibility(k == i ? VISIBLE : GONE);
            a.prefs.edit().putInt("page", i).apply();
        } else if (glide && pages[i].list != null) {
            pages[i].list.toTop(); // chosen again
        }
        if (!glide) dock.select(i, false);
        dock.invalidate();
        if (i == PhoneActivity.CALLS) a.seen();
    }

    void resumed() {
        if (at == PhoneActivity.CALLS) a.seen();
        keypad.wall();
    }

    @Override
    public void reload() {
        for (Leaf p : pages) p.reload();
        find.reload();
        dock.invalidate();
    }

    @Override
    public void tab(int i) {
        select(i, true);
    }

    @Override
    public void search(boolean on) {
        find.animate().cancel();
        if (on) {
            find.apply("");
            find.list.toTop();
            find.setAlpha(0);
            find.setVisibility(VISIBLE);
            find.animate().alpha(1).setDuration(160).withLayer().withEndAction(() -> pages[at].setVisibility(INVISIBLE));
        } else {
            pages[at].setVisibility(VISIBLE);
            find.animate().alpha(0).setDuration(160).withLayer().withEndAction(() -> find.setVisibility(GONE));
        }
    }

    @Override
    public void query(String q) {
        find.apply(q);
        dock.invalidate();
    }

    @Override
    public void enter() {
        find.first();
    }

    @Override
    public void draw(Canvas c, float from, float to) {
        shown().draw(c, from, to);
    }
}

// ───────────────────────────── Calls ─────────────────────────────

/** The favorites as a row of faces, and under them everyone who called or was called. */
final class CallsPage extends Leaf {
    private static final int TITLE = 0, FAV = 1, HEAD = 2;
    private static final int ACROSS = 4;
    private final ArrayList<Person> fav = new ArrayList<>();
    private final ArrayList<Recent> shown = new ArrayList<>();
    private boolean missedOnly;
    private final Runnable midnight, faces;

    CallsPage(PhoneActivity act) {
        super(act);
        midnight = a::load;
        faces = () -> {
            list.redraw();
            a.top().invalidate();
        };
        list = new ListV(a, new Cells() {
            @Override
            int count() {
                return 3 + Math.max(1, shown.size());
            }

            @Override
            int height(int i) {
                if (i == TITLE) return U.dp(50);
                if (i == FAV) return U.dp(8 + 98 * ((fav.size() + ACROSS) / ACROSS));
                if (i == HEAD) return U.dp(42);
                return U.dp(shown.isEmpty() ? 240 : 66);
            }

            @Override
            float sep(int i) {
                return i <= HEAD || shown.isEmpty() ? -1 : U.dp(76);
            }

            @Override
            boolean pressable(int i) {
                return i > HEAD && !shown.isEmpty();
            }

            @Override
            void draw(Canvas c, int i, float w, float h) {
                float d = U.d;
                if (i == TITLE) {
                    Ui.font(34, U.bold, T.label);
                    c.drawText("Calls", 16 * d, 36 * d, Ui.tp);
                } else if (i == FAV) {
                    favorites(c, w);
                } else if (i == HEAD) {
                    Ui.font(20, U.bold, T.label);
                    c.drawText(missedOnly ? "Missed" : "Recents", 16 * d, 27 * d, Ui.tp);
                } else if (shown.isEmpty()) {
                    PhoneActivity.empty(c, G.PHONE, missedOnly ? "No Missed Calls" : "No Recents", w, h);
                } else {
                    row(c, shown.get(i - HEAD - 1), w, h);
                }
            }

            @Override
            void tap(int i, float x, float y) {
                if (i == FAV) {
                    int k = face(x, y);
                    if (k == fav.size()) a.push(new ContactsPage(a, p -> {
                        Tel.star(a, p, true);
                        a.load();
                    }), true);
                    else if (k >= 0) a.call(fav.get(k), x, list.rowTop(i) + y, CallsPage.this);
                } else if (i > HEAD && !shown.isEmpty()) {
                    Recent r = shown.get(i - HEAD - 1);
                    if (x > getWidth() - U.dp(56) || r.number.isEmpty()) a.push(new ContactPage(a, r.person, r, r.number), false);
                    else Tel.call(a, r.number);
                }
            }

            @Override
            String[] actions(int i) {
                return i <= HEAD || shown.isEmpty() ? null : new String[] {"Delete"};
            }

            @Override
            void action(int i, int k) {
                Recent r = shown.remove(i - HEAD - 1);
                a.recents.remove(r);
                Tel.deleteCalls(a, r.ids);
                list.reload();
            }

            @Override
            boolean hold(int i, float x, float y) {
                float at = list.rowTop(i) + y;
                if (i == FAV) {
                    int k = face(x, y);
                    if (k < 0 || k >= fav.size()) return false;
                    about(fav.get(k), x, at);
                    return true;
                }
                if (i <= HEAD || shown.isEmpty() || shown.get(i - HEAD - 1).number.isEmpty()) return false;
                about(shown.get(i - HEAD - 1), x, at);
                return true;
            }
        });
        list.still = list.light = list.soft = true;
        top = new Top(a, this);
        top.title = "Calls";
        top.right(G.SORT, null, this::filter);
        top.follow(list, U.dp(30));
        addView(list, new LayoutParams(-1, -1));
        addView(top, new LayoutParams(-1, -2));
    }

    @Override
    void edges(int t, int b) {
        super.edges(t, b);
        list.padTop = t + U.dp(48);
        list.padBottom = b;
        list.reload();
    }

    private void favorites(Canvas c, float w) {
        float d = U.d, cw = (w - 16 * d) / ACROSS;
        for (int k = 0; k <= fav.size(); k++) {
            float cx = 8 * d + cw * (k % ACROSS + 0.5f), cy = (38 + 98 * (k / ACROSS)) * d;
            if (k == fav.size()) {
                Liquid.plain(c, cx - 32 * d, cy - 32 * d, cx + 32 * d, cy + 32 * d, 32 * d, T.dark ? 0x24FFFFFF : 0x12000000);
                G.draw(c, G.PLUS, cx, cy, 25 * d, T.label2);
            } else {
                Person p = fav.get(k);
                Faces.draw(c, a, p.name, p.photo, cx, cy, 32 * d, faces);
            }
            Ui.font(12.5f, U.medium, k == fav.size() ? T.label2 : T.label, Paint.Align.CENTER);
            String n = k == fav.size() ? "Add" : fav.get(k).name;
            int sp = n.indexOf(' ');
            if (sp > 0) n = n.substring(0, sp); // the given name is enough under a face
            int fits = Ui.tp.breakText(n, true, cw - 6 * d, null);
            c.drawText(fits < n.length() ? n.substring(0, Math.max(1, fits - 1)) + "\u2026" : n, cx, cy + 49 * d, Ui.tp);
        }
    }

    /** The favorite at a place in the row, the button after the last of them, or -1. */
    private int face(float x, float y) {
        int k = (int) (y / U.dp(98)) * ACROSS + (int) U.clamp((x - U.dp(8)) * ACROSS / (getWidth() - U.dp(16)), 0, ACROSS - 1);
        return k > fav.size() ? -1 : k;
    }

    private void row(Canvas c, Recent r, float w, float h) {
        float d = U.d, mid = h / 2;
        Faces.draw(c, a, r.person != null ? r.person.name : r.name == null ? "" : r.name, r.person != null ? r.person.photo : null, 39 * d, mid, 22 * d, faces);
        Ui.font(14.5f, U.regular, T.label2, Paint.Align.RIGHT);
        c.drawText(r.when, w - 52 * d, mid + 5 * d, Ui.tp);
        float max = w - 76 * d - 62 * d - Ui.tp.measureText(r.when), x = 76 * d;
        Ui.font(17, U.semi, r.missed() ? T.red : T.label);
        Ui.text(c, r.head, x, mid - 3 * d, max);
        if (r.type == CallLog.Calls.OUTGOING_TYPE || r.missed() || r.type == CallLog.Calls.INCOMING_TYPE) {
            boolean out = r.type == CallLog.Calls.OUTGOING_TYPE;
            G.stamp(c, out ? G.ARROW_OUT : G.ARROW_IN, x + 6 * d, mid + 13 * d, 11 * d, r.missed() ? T.red : T.label2);
            x += 17 * d;
            max -= 17 * d;
        }
        Ui.font(14, U.regular, T.label2);
        Ui.text(c, r.sub, x, mid + 17.5f * d, max);
        G.stamp(c, G.INFO, w - 29 * d, mid, 22 * d, a.tint);
    }

    private void filter() {
        final Top.Btn b = top.right;
        b.off = true;
        top.invalidate();
        Menu.open(a, new float[] {b.cx, top.cy(), 21 * U.d, 21 * U.d, 21 * U.d}, null,
                new String[] {"All Calls", "Missed", "Call Recordings", "Clear Recents"},
                new int[] {missedOnly ? G.NONE : G.CHECK, missedOnly ? G.CHECK : G.NONE, G.VOICEMAIL, G.TRASH},
                -1, 3, this, () -> {
                    b.off = false;
                    top.invalidate();
                }, k -> {
                    if (k < 2) {
                        missedOnly = k == 1;
                        reload();
                        list.toTop();
                    } else if (k == 2) {
                        a.push(new RecordingsPage(a), false);
                    } else if (!a.recents.isEmpty()) {
                        Sheet.confirm(a, "Clear All Recents?", null, "Clear", true, () -> {
                            Tel.deleteCalls(a, null);
                            a.load();
                        });
                    }
                });
    }

    private void about(final Person p, float x, float y) {
        Menu.open(a, PhoneActivity.spot(x, y), p.name, new String[] {"Call", "Message", "Contact Card", "Remove from Favorites"},
                new int[] {G.PHONE, G.BUBBLE, G.PERSON, G.STAR}, -1, 3, this, null, k -> {
                    if (k == 0) a.call(p, x, y, this);
                    else if (k == 1) Tel.sms(a, p.number());
                    else if (k == 2) a.push(new ContactPage(a, p, null, null), false);
                    else {
                        Tel.star(a, p, false);
                        a.load();
                    }
                });
    }

    private void about(final Recent r, float x, float y) {
        final boolean known = r.person != null;
        Menu.open(a, PhoneActivity.spot(x, y), r.title(), new String[] {"Call", "Message", "Copy Number",
                        known ? r.person.starred ? "Remove from Favorites" : "Add to Favorites" : "Add to Contacts", "Delete"},
                new int[] {G.PHONE, G.BUBBLE, G.COPY, known ? r.person.starred ? G.STAR : G.STAR_FILL : G.PLUS, G.TRASH}, -1, 4, this, null, k -> {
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
    }

    @Override
    public void reload() {
        fav.clear();
        for (Person p : a.people) if (p.starred) fav.add(p);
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

/** One person in a list: the face, the name with its last word in bold, and what the caller adds. */
final class PersonRow {
    static void draw(Canvas c, PhoneActivity a, Person p, float w, float h, float right, String sub, Runnable faces) {
        float d = U.d, x = 68 * d, max = w - x - right, y = h / 2 + (sub == null ? 6 : -2.5f) * d;
        Faces.draw(c, a, p.name, p.photo, 36 * d, h / 2, 19 * d, faces);
        String n = p.shown;
        int sp = n.lastIndexOf(' ');
        if (sp > 0) {
            Ui.font(17, U.regular, T.label);
            float fw = Ui.tp.measureText(n, 0, sp + 1);
            if (fw < max - 30 * d) {
                c.drawText(n, 0, sp + 1, x, y, Ui.tp);
                x += fw;
                max -= fw;
            } else {
                sp = -1;
            }
        }
        Ui.font(17, U.semi, T.label);
        Ui.text(c, sp > 0 ? n.substring(sp + 1) : n, x, y, max);
        if (sub == null) return;
        Ui.font(14, U.regular, T.label2);
        Ui.text(c, sub, 68 * d, h / 2 + 17 * d, w - 68 * d - right);
    }
}

/** The A-Z contact list. With a Pick it is the modal "choose a contact" page, which has its own search. */
final class ContactsPage extends Leaf implements Edge {
    interface Pick {
        void on(Person p);
    }

    private static final String LETTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ#";
    private final Pick pick;
    /** Section letters (String) and people, in list order. */
    private final ArrayList<Object> rows = new ArrayList<>();
    private EditText field;
    private final Runnable faces;

    ContactsPage(PhoneActivity act, Pick onPick) {
        super(act);
        pick = onPick;
        setBackgroundColor(T.bg);
        faces = () -> {
            list.redraw();
            if (a.top() != null) a.top().invalidate();
        };
        list = new ListV(a, new Cells() {
            @Override
            int count() {
                return 1 + Math.max(1, rows.size());
            }

            private Object at(int i) {
                return i < 1 || rows.isEmpty() ? null : rows.get(i - 1);
            }

            @Override
            int height(int i) {
                if (i == 0) return U.dp(pick != null ? 4 : 54);
                if (rows.isEmpty()) return U.dp(260);
                return U.dp(at(i) instanceof String ? 32 : 56);
            }

            @Override
            float sep(int i) {
                return at(i) instanceof Person && i < rows.size() && at(i + 1) instanceof Person ? U.dp(68) : -1;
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
                    PersonRow.draw(c, a, (Person) o, w, h, 34 * d, null, faces);
                } else if (o instanceof String) {
                    Ui.font(15, U.bold, T.label2);
                    c.drawText((String) o, 18 * d, h - 8 * d, Ui.tp);
                } else if (i == 0) {
                    if (pick != null) return;
                    Ui.font(34, U.bold, T.label);
                    c.drawText("Contacts", 16 * d, 36 * d, Ui.tp);
                } else {
                    PhoneActivity.empty(c, G.PERSON, !AppAct.has(a, Manifest.permission.READ_CONTACTS) ? "No Access to Contacts"
                            : field != null && field.length() > 0 ? "No Results" : "No Contacts", w, h);
                }
            }

            @Override
            void tap(int i, float x, float y) {
                Object o = at(i);
                if (!(o instanceof Person)) return;
                if (pick == null) {
                    a.push(new ContactPage(a, (Person) o, null, null), false);
                    return;
                }
                a.hideKeyboard();
                a.pop();
                pick.on((Person) o);
            }

            @Override
            boolean hold(int i, float x, float y) {
                Object o = at(i);
                if (pick != null || !(o instanceof Person) || ((Person) o).numbers.isEmpty()) return false;
                final Person p = (Person) o;
                final float at = list.rowTop(i) + y;
                Menu.open(a, PhoneActivity.spot(x, at), p.name, new String[] {"Call", "Message", "Copy Number",
                                p.starred ? "Remove from Favorites" : "Add to Favorites"},
                        new int[] {G.PHONE, G.BUBBLE, G.COPY, p.starred ? G.STAR : G.STAR_FILL}, -1, -1, ContactsPage.this, null, k -> {
                            if (k == 0) a.call(p, x, at, ContactsPage.this);
                            else if (k == 1) Tel.sms(a, p.number());
                            else if (k == 2) a.copy(p.number());
                            else {
                                Tel.star(a, p, !p.starred);
                                a.load();
                            }
                        });
                return true;
            }
        });
        list.still = list.light = list.soft = true;
        addView(list, new LayoutParams(-1, -1));
        top = new Top(a, this);
        if (pick == null) {
            top.title = "Contacts";
            top.right(G.PLUS, null, () -> a.push(new ContactEditor(a, null, null), true));
            top.follow(list, U.dp(30));
        } else {
            top.title = "Add Favorite";
            top.left(G.CLOSE, null, a::pop);
            top.follow(list, -U.dp(30));
            field = Ui.field(a, 17, "Search", a.tint);
            field.setSingleLine(true);
            field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            field.setGravity(Gravity.CENTER_VERTICAL);
            field.addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int st, int c, int af) {
                }

                @Override
                public void onTextChanged(CharSequence s, int st, int b, int c) {
                }

                @Override
                public void afterTextChanged(Editable s) {
                    reload();
                    list.toTop();
                }
            });
        }
        addView(top, new LayoutParams(-1, -2));
        if (pick != null) {
            View pill = new View(a) {
                @Override
                protected void onDraw(Canvas c) {
                    float d = U.d, h = getHeight();
                    c.drawColor(T.bg);
                    Ui.fill.setColor(T.fill);
                    c.drawRoundRect(16 * d, 3 * d, getWidth() - 16 * d, h - 7 * d, (h - 10 * d) / 2, (h - 10 * d) / 2, Ui.fill);
                    G.draw(c, G.SEARCH, 36 * d, h / 2 - 2 * d, 17 * d, T.label2);
                }
            };
            FrameLayout box = new FrameLayout(a);
            box.addView(pill, new LayoutParams(-1, -1));
            LayoutParams lp = new LayoutParams(-1, -1);
            lp.leftMargin = U.dp(54);
            lp.rightMargin = U.dp(32);
            lp.bottomMargin = U.dp(4);
            box.addView(field, lp);
            addView(box, new LayoutParams(-1, U.dp(52)));
            reload();
        }
    }

    /** As a page of its own, when choosing somebody. */
    @Override
    public void edges(int t, int b, int ime) {
        top.inset(t);
        ((LayoutParams) getChildAt(2).getLayoutParams()).topMargin = Top.height(t);
        getChildAt(2).requestLayout();
        list.padTop = Top.height(t) + U.dp(52);
        list.padBottom = Math.max(b, ime) + U.dp(12);
        list.reload();
    }

    @Override
    void edges(int t, int b) {
        super.edges(t, b);
        list.padTop = t + U.dp(48);
        list.padBottom = b;
        list.reload();
    }

    /** The full A-Z # rail; a letter with no section jumps to the next one that has people. */
    private void index() {
        int[] at = new int[LETTERS.length()];
        java.util.Arrays.fill(at, -1);
        int last = -1;
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i) instanceof String) {
                last = i + 1;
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
        String q = field == null ? "" : field.getText().toString().trim();
        if (!q.isEmpty()) {
            for (Person p : a.find(q)) rows.add(p);
            list.index = null;
            list.reload();
            return;
        }
        char last = 0;
        ArrayList<Person> other = new ArrayList<>();
        for (Person p : a.people) {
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
        index();
        list.reload();
    }
}

// ───────────────────────────── Search ─────────────────────────────

/** What the dock's search finds. With nothing typed yet: the people called most, a tap away. */
final class FindPage extends Leaf {
    private final ArrayList<Person> found = new ArrayList<>();
    private String query = "";
    private final Runnable faces;

    FindPage(PhoneActivity act) {
        super(act);
        setBackgroundColor(T.bg);
        setClickable(true);
        faces = () -> {
            list.redraw();
            a.top().invalidate();
        };
        list = new ListV(a, new Cells() {
            @Override
            int count() {
                return 1 + Math.max(1, found.size());
            }

            @Override
            int height(int i) {
                return U.dp(i == 0 ? 46 : found.isEmpty() ? 220 : 60);
            }

            @Override
            float sep(int i) {
                return i == 0 || found.isEmpty() ? -1 : U.dp(68);
            }

            @Override
            boolean pressable(int i) {
                return i > 0 && !found.isEmpty();
            }

            @Override
            void draw(Canvas c, int i, float w, float h) {
                float d = U.d;
                if (i == 0) {
                    Ui.font(20, U.bold, T.label);
                    c.drawText(query.isEmpty() ? "Suggestions" : "Contacts", 16 * d, 29 * d, Ui.tp);
                } else if (found.isEmpty()) {
                    PhoneActivity.empty(c, G.SEARCH, query.isEmpty() ? "Search Contacts" : "No Results", w, h);
                } else {
                    Person p = found.get(i - 1);
                    PersonRow.draw(c, a, p, w, h, 64 * d, p.numbers.isEmpty() ? null : Tel.pretty(p.number()), faces);
                    if (p.numbers.isEmpty()) return;
                    Ui.fill.setColor(T.fill);
                    c.drawCircle(w - 34 * d, h / 2, 18 * d, Ui.fill);
                    G.stamp(c, G.PHONE, w - 34 * d, h / 2, 19 * d, T.green);
                }
            }

            @Override
            void tap(int i, float x, float y) {
                if (i == 0 || found.isEmpty()) return;
                a.hideKeyboard();
                Person p = found.get(i - 1);
                if (x > getWidth() - U.dp(62) && !p.numbers.isEmpty()) a.call(p, x, list.rowTop(i) + y, FindPage.this);
                else a.push(new ContactPage(a, p, null, null), false);
            }
        });
        list.still = list.light = list.soft = true;
        addView(list, new LayoutParams(-1, -1));
    }

    @Override
    void edges(int t, int b) {
        list.padTop = t + U.dp(6);
        list.padBottom = b;
        list.reload();
    }

    void first() {
        a.hideKeyboard();
        if (!query.isEmpty() && !found.isEmpty()) a.push(new ContactPage(a, found.get(0), null, null), false);
    }

    void apply(String q) {
        query = q.trim();
        found.clear();
        if (query.isEmpty()) {
            final HashMap<Person, Integer> times = new HashMap<>();
            for (Recent r : a.recents) if (r.person != null) times.merge(r.person, r.calls.size(), Integer::sum);
            found.addAll(times.keySet());
            found.sort((x, y) -> times.get(y) - times.get(x));
            while (found.size() > 8) found.remove(found.size() - 1);
        } else {
            found.addAll(a.find(query));
        }
        list.reload();
        list.toTop();
    }

    @Override
    public void reload() {
        apply(query);
    }
}

// ───────────────────────────── Contact card ─────────────────────────────

/**
 * A contact, or an unknown number from Calls, on a backdrop made of the person's own picture: the picture
 * itself where it is large enough, else its colours and a drop that settles as the card opens.
 */
final class ContactPage extends FrameLayout implements PhoneActivity.Reload, Liquid.Behind, Edge {
    private static final int HEAD = 0, ACTIONS = 1, GAP = 2, FIELD = 3, BUTTON = 4, LINE = 5;
    private static final int INK = 0xFFFFFFFF, INK2 = 0xB3FFFFFF;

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
    private final Top top;
    private final Faces.Drop drop = new Faces.Drop();
    private Faces.Backdrop back;
    private String madeOf;
    private long born;
    private int insetT;
    private int hot = -1;
    private final float[] press = Anim.make(0, 700, 0.5f);

    ContactPage(PhoneActivity act, Person person, Recent r, String num) {
        super(act);
        a = act;
        p = person;
        recent = r;
        number = num != null ? num : person != null ? person.number() : "";
        setWillNotDraw(false);
        setClickable(true);
        list = new ListV(a, new Cells() {
            @Override
            int count() {
                return items.size();
            }

            @Override
            int height(int i) {
                switch (items.get(i).kind) {
                    case HEAD: return back != null && back.poster ? Math.round(a.root.getHeight() * 0.47f) - insetT : U.dp(262);
                    case ACTIONS: return U.dp(98);
                    case GAP: return U.dp(16);
                    case FIELD: return U.dp(62);
                    case LINE: return U.dp(40);
                    default: return U.dp(48);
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
                    case HEAD: {
                        if (back != null && !back.poster) {
                            float t = (android.os.SystemClock.uptimeMillis() - born) / 1000f, amp = 1.5f * (float) Math.exp(-1.9f * t);
                            drop.draw(c, who(), back.face, w / 2, 124 * d, 66 * d, t * 3, amp < 0.02f ? 0 : amp);
                            if (amp >= 0.02f) ContactPage.this.list.postInvalidateOnAnimation();
                        }
                        Ui.font(32, U.bold, INK, Paint.Align.CENTER);
                        float tw = Ui.tp.measureText(it.a);
                        if (tw > w - 40 * d) Ui.tp.setTextSize(Math.max(18 * d, 32 * d * (w - 40 * d) / tw));
                        c.drawText(it.a, w / 2, h - 18 * d, Ui.tp);
                        break;
                    }
                    case ACTIONS: {
                        String[] names = {"message", "call", "WhatsApp", p == null ? "add" : "favorite"};
                        int[] glyphs = {G.BUBBLE, G.PHONE, G.BUBBLE, p == null ? G.PLUS : p.starred ? G.STAR_FILL : G.STAR};
                        float cw = (w - 32 * d) / 4;
                        for (int k = 0; k < 4; k++) {
                            float cx = 16 * d + (k + 0.5f) * cw, cy = 38 * d, r = 28 * d * (k == hot ? 1 + 0.1f * press[0] : 1);
                            boolean dead = number.isEmpty() && k < 3;
                            Liquid.plain(c, cx - r, cy - r, cx + r, cy + r, r, k == 1 ? 0xD934C759 : dead ? 0x14FFFFFF : 0x38FFFFFF);
                            int ink = dead ? 0x4DFFFFFF : INK;
                            G.draw(c, glyphs[k], cx, cy, 24 * d, ink);
                            Ui.font(12, U.medium, dead ? ink : INK2, Paint.Align.CENTER);
                            c.drawText(names[k], cx, 84 * d, Ui.tp);
                        }
                        break;
                    }
                    case FIELD:
                        Ui.font(14, U.regular, INK2);
                        c.drawText(it.a, 16 * d, 24 * d, Ui.tp);
                        Ui.font(17, U.medium, it.color);
                        Ui.text(c, it.b, 16 * d, 47 * d, w - 32 * d);
                        break;
                    case BUTTON:
                        Ui.font(17, U.regular, it.color);
                        c.drawText(it.a, 16 * d, h / 2 + 6 * d, Ui.tp);
                        break;
                    case LINE:
                        Ui.font(14, U.regular, INK2);
                        c.drawText(it.a, 16 * d, h / 2 + 5 * d, Ui.tp);
                        Ui.font(14, U.regular, INK, Paint.Align.RIGHT);
                        c.drawText(it.b, w - 16 * d, h / 2 + 5 * d, Ui.tp);
                        break;
                    default:
                        break;
                }
            }

            @Override
            void tap(int i, float x, float y) {
                Item it = items.get(i);
                if (it.kind != ACTIONS) {
                    if (it.run != null) it.run.run();
                    return;
                }
                final int k = (int) U.clamp((x - U.dp(16)) * 4 / (getWidth() - U.dp(32)), 0, 3);
                hot = k;
                Anim.snap(press, 1);
                Anim.to(ContactPage.this.list, press, 0);
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                if (k == 3 && p == null) {
                    a.push(new ContactEditor(a, null, number), true);
                } else if (k == 3) {
                    Tel.star(a, p, !p.starred);
                    build();
                    a.load();
                } else if (!number.isEmpty()) {
                    if (p != null && p.numbers.size() > 1) {
                        Menu.open(a, PhoneActivity.spot(x, list().rowTop(i) + y), null, a.numbers(p), null, -1, -1, ContactPage.this, null,
                                j -> act(k, p.numbers.get(j)));
                    } else {
                        act(k, number);
                    }
                }
            }

            @Override
            boolean hold(int i, float x, float y) {
                final Item it = items.get(i);
                if (it.kind != FIELD) return false;
                Menu.open(a, PhoneActivity.spot(x, list().rowTop(i) + y), null, new String[] {"Copy"}, new int[] {G.COPY}, -1, -1, ContactPage.this,
                        null, k -> a.copy(it.b));
                return true;
            }
        });
        list.cardFill = 0x26FFFFFF;
        list.sepFill = 0x2EFFFFFF;
        list.pressFill = 0x47FFFFFF;
        top = new Top(a, this).left(G.CHEV_L, null, a::pop);
        top.right(G.NONE, "Edit", () -> {
            if (p != null) a.push(new ContactEditor(a, p, null), true);
        });
        top.clear = true;
        addView(list, new LayoutParams(-1, -1));
        addView(top, new LayoutParams(-1, -2));
        build();
    }

    private ListV list() {
        return list;
    }

    private String who() {
        return p != null ? p.name : recent != null && recent.name != null ? recent.name : "";
    }

    @Override
    public void edges(int t, int b, int ime) {
        insetT = t;
        top.inset(t);
        top.follow(list, U.dp(230));
        final Runnable first = list.onScroll;
        list.onScroll = () -> {
            first.run();
            invalidate();
        };
        list.padTop = t;
        list.padBottom = b + U.dp(16);
        list.reload();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        paint();
    }

    /** The backdrop, once there is a size for it and again when the picture is another. */
    private void paint() {
        final String key = p == null ? "" : p.id + p.name + p.photo;
        if (getWidth() == 0 || key.equals(madeOf)) return;
        madeOf = key;
        Faces.backdrop(a, p, who(), getWidth(), getHeight(), b -> {
            if (back == null) born = android.os.SystemClock.uptimeMillis();
            back = b;
            list.reload();
            invalidate();
            top.invalidate();
        });
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!T.dark) ShellService.appBar(0);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (!T.dark) ShellService.appBar(1);
    }

    private void ground(Canvas c) {
        if (back == null) {
            c.drawColor(Ui.mix(Faces.tone(who())[1], 0xFF000000, 0.5f));
            return;
        }
        back.draw(c);
        // A poster is sharp at the top: what scrolls up over it has to stay readable.
        if (back.poster && list.scroll() > 0) c.drawColor(U.alpha(0xFF000000, 0.55f * U.clamp(list.scroll() / U.dp(260), 0, 1)));
    }

    @Override
    protected void onDraw(Canvas c) {
        ground(c);
    }

    @Override
    public void draw(Canvas c, float from, float to) {
        ground(c);
        list.behind(c, from, to);
    }

    private void act(int what, String n) {
        if (what == 0) Tel.sms(a, n);
        else if (what == 1) Tel.call(a, n);
        else Tel.whatsapp(a, n);
    }

    private void add(int kind, String s, String t, int color, Runnable run) {
        Item it = new Item();
        it.kind = kind;
        it.a = s;
        it.b = t;
        it.color = color;
        it.run = run;
        items.add(it);
    }

    private void build() {
        items.clear();
        top.right.off = p == null;
        top.title = p != null ? p.name.isEmpty() ? "No Name" : p.name : number.isEmpty() ? "No Caller ID" : Tel.pretty(number);
        add(HEAD, top.title, null, 0, null);
        add(ACTIONS, null, null, 0, null);
        if (p != null) {
            for (int i = 0; i < p.numbers.size(); i++) {
                final String n = p.numbers.get(i);
                add(FIELD, Tel.typeLabel(a, p.types.get(i)), Tel.pretty(n), INK, () -> Tel.call(a, n));
            }
        } else if (!number.isEmpty()) {
            add(FIELD, "phone", Tel.pretty(number), INK, () -> Tel.call(a, number));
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
        if (!number.isEmpty()) add(BUTTON, "Send Message", null, INK, () -> Tel.sms(a, number));
        if (p == null && !number.isEmpty()) {
            add(BUTTON, "Create New Contact", null, INK, () -> a.push(new ContactEditor(a, null, number), true));
            add(BUTTON, "Copy Number", null, INK, () -> a.copy(number));
        }
        if (p != null) {
            add(BUTTON, "Share Contact", null, INK, () -> {
                StringBuilder b = new StringBuilder(p.name);
                for (String n : p.numbers) b.append('\n').append(n);
                Tel.open(a, Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, b.toString()), null));
            });
            add(BUTTON, p.starred ? "Remove from Favorites" : "Add to Favorites", null, INK, () -> {
                Tel.star(a, p, !p.starred);
                build();
                a.load();
            });
            add(GAP, null, null, 0, null);
            add(BUTTON, "Delete Contact", null, 0xFFFF6961, () -> Sheet.confirm(a, "Delete Contact?", p.name, "Delete", true, () -> {
                Tel.delete(a, p);
                a.pop();
                a.load();
            }));
        }
        add(GAP, null, null, 0, null);
        list.reload();
        top.requestLayout();
        top.invalidate();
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
        paint();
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

/**
 * The dial pad: glass keys that bend the wallpaper's colours, swell under the finger and light their
 * neighbours (nativePad), and a number whose digits make room for each other (nativeDigits). The keys at
 * rest are one texture; in a frame only those that move are drawn.
 */
final class KeypadPage extends Leaf implements Choreographer.FrameCallback {
    private static final String KEYS = "123456789*0#";
    private static final String[] SUB = {"", "A B C", "D E F", "G H I", "J K L", "M N O", "P Q R S", "T U V", "W X Y Z", "", "+", ""};
    private static final int CALL = 12, BACK = 13, HEADER = 14, MATCH = 15;
    private static final int SLOTS = 96;

    private final StringBuilder num = new StringBuilder();
    private String[] names, nums;
    private int[] match;
    private Person exact;
    private int down = -1, pressedRow = -1;
    private boolean held, running;
    private long last;
    private final float[] o = new float[Core.PAD_OUT], dig = new float[1 + SLOTS * 2], xs = new float[SLOTS];
    private final int[] slots = new int[SLOTS];
    private String shown = "";
    /** 1 while there are people to suggest: the number moves up for them. */
    private final float[] room = Anim.make(0, 330, 0.86f), some = Anim.make(0, 420, 1);
    private final Liquid glass = new Liquid(0).look(15, 26, 1.25f);
    private final RenderNode keys = new RenderNode("keys");
    private Faces.Backdrop wall;
    private Object wallOf;
    private int insetT, insetB;
    private ToneGenerator tone;
    private final ExecutorService sound = Executors.newSingleThreadExecutor(r -> new Thread(r, "dtmf"));
    private final Runnable faces = this::invalidate;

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
            final boolean both = num.length() > 0;
            Menu.open(a, PhoneActivity.spot(getWidth() / 2f, insetT + U.dp(120)), null, both ? new String[] {"Paste", "Copy"} : new String[] {"Paste"},
                    both ? new int[] {G.COMPOSE, G.COPY} : new int[] {G.COMPOSE}, -1, -1, this, null, k -> {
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
        setWillNotDraw(false);
        keys.setUseCompositingLayer(true, null);
    }

    @Override
    void edges(int t, int b) {
        insetT = t;
        insetB = b;
        lay();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        lay();
        wall();
    }

    private void lay() {
        if (getWidth() == 0) return;
        Core.nativePad(0, getWidth(), getHeight() - insetB + U.dp(2), U.d, o);
        keys.discardDisplayList();
        place();
        invalidate();
    }

    /** What the keys stand in front of: made anew when Home has another wallpaper. */
    void wall() {
        if (getWidth() == 0 || wall != null && wallOf == U.blur) return;
        wallOf = U.blur;
        Faces.wall(getWidth(), getHeight(), T.dark, b -> {
            wall = b;
            glass.over(b.bmp, b.scale);
            keys.discardDisplayList();
            invalidate();
            a.top().invalidate();
        });
    }

    @Override
    public void draw(Canvas c, float from, float to) {
        if (wall == null) c.drawColor(T.bg); else wall.draw(c);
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
        Anim.to(this, room, match != null && match.length > 0 ? 1 : 0);
        Anim.to(this, some, num.length() > 0 ? 1 : 0);
        place();
        run();
        invalidate();
    }

    /** Tells Rust where every character of the number belongs now. */
    private void place() {
        if (getWidth() == 0) return;
        shown = Tel.pretty(num.toString());
        if (shown.length() > SLOTS) shown = shown.substring(0, SLOTS);
        float d = U.d, size = 40 * d, max = getWidth() - 56 * d;
        Ui.font(40, U.regular, 0);
        float tw = Ui.tp.measureText(shown);
        if (tw > max) size = Math.max(20 * d, size * max / tw);
        Ui.tp.setTextSize(size);
        float x = (getWidth() - Ui.tp.measureText(shown)) / 2;
        int digit = 0;
        for (int i = 0; i < shown.length(); i++) {
            char ch = shown.charAt(i);
            float w = Ui.tp.measureText(shown, i, i + 1);
            xs[i] = x + w / 2;
            x += w;
            boolean typed = ch >= '0' && ch <= '9' || ch == '*' || ch == '#' || ch == '+' || ch == ',' || ch == ';';
            slots[i] = typed ? digit++ : 48 + digit;
        }
        Core.nativeDigits(slots, xs, shown.length(), size);
        Core.nativeDigitsStep(0, dig);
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

    // ───────────────────────── motion ─────────────────────────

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
        boolean m = (Core.nativePad(5, dt, 0, U.d, o) & 1) != 0;
        m |= Core.nativeDigitsStep(dt, dig);
        running = m && isShown();
        invalidate();
        if (running) Choreographer.getInstance().postFrameCallback(this);
    }

    private float kx(int k) {
        return o[1] + o[3] * (k < 12 ? k % 3 : k - 11);
    }

    private float ky(int k) {
        return o[2] + o[4] * (k < 12 ? k / 3 : 4);
    }

    // ───────────────────────── drawing ─────────────────────────

    private void key(Canvas c, int k, float s, float light) {
        float d = U.d, cx = kx(k), cy = ky(k), r = o[0] / 2, f = r / (39 * d);
        // The glass is scaled by its shape, not by the canvas: what it bends has to stay where it is.
        int tint = k == CALL ? 0xDB2FC454 : T.dark ? 0x24FFFFFF : 0x80FFFFFF;
        glass.face(c, cx, cy, r * s, r * s, r * s, tint, light);
        c.save();
        c.scale(s, s, cx, cy);
        if (k == CALL) {
            G.draw(c, G.PHONE, cx, cy, r * 1.02f, 0xFFFFFFFF);
        } else {
            boolean sub = !SUB[k].isEmpty();
            char ch = KEYS.charAt(k);
            Ui.font((ch == '*' ? 45 : 36) * f, U.regular, T.label, Paint.Align.CENTER);
            c.drawText(KEYS, k, k + 1, cx, cy + (ch == '*' ? 23 : sub || k == 0 ? 7 : 12.5f) * d * f, Ui.tp);
            if (sub) {
                Ui.font((k == 10 ? 15 : 10) * f, U.semi, T.label, Paint.Align.CENTER);
                Ui.tp.setLetterSpacing(k == 10 ? 0 : 0.08f);
                c.drawText(SUB[k], cx, cy + 23.5f * d * f, Ui.tp);
                Ui.tp.setLetterSpacing(0);
            }
        }
        c.restore();
    }

    @Override
    protected void onDraw(Canvas c) {
        float d = U.d, w = getWidth(), r = o[0] / 2;
        draw(c, 0, getHeight());
        if (r < 1) return;
        if (c.isHardwareAccelerated()) {
            if (!keys.hasDisplayList()) {
                keys.setPosition(0, 0, getWidth(), getHeight() - insetB + U.dp(10));
                Canvas k = keys.beginRecording();
                for (int i = 0; i <= CALL; i++) key(k, i, 1, 0);
                keys.endRecording();
            }
            c.drawRenderNode(keys);
        } else {
            for (int i = 0; i <= CALL; i++) key(c, i, 1, 0);
        }
        for (int i = 0; i <= CALL; i++) {
            float s = o[5 + i * 2], light = o[6 + i * 2];
            if (Math.abs(s - 1) > 0.002f) {
                key(c, i, Math.max(1, s), light);
            } else if (light > 0.01f && i < CALL) {
                Ui.fill.setColor(U.alpha(0xFFFFFFFF, light * 0.2f));
                c.drawCircle(kx(i), ky(i), r, Ui.fill);
            }
        }
        if (some[0] > 0.01f) {
            float s = (0.6f + 0.4f * some[0]) * (2 - o[5 + BACK * 2]);
            G.draw(c, G.BACKSPACE, kx(BACK), ky(BACK), 31 * d * s, U.alpha(T.label2, some[0]));
        }
        number(c, w, d);
    }

    private float padTop() {
        return o[2] - o[0] / 2;
    }

    private float numberY() {
        float low = padTop() - 62 * U.d;
        return low + (Math.min(low, insetT + 62 * U.d) - low) * room[0];
    }

    private void number(Canvas c, float w, float d) {
        if (num.length() == 0) return;
        float y = numberY();
        Ui.font(40, U.regular, T.label, Paint.Align.CENTER);
        for (int i = 0; i < shown.length(); i++) {
            float p = dig[2 + i * 2];
            if (p < 0.01f) continue;
            Ui.tp.setTextSize(dig[0] * (0.72f + 0.28f * p));
            Ui.tp.setColor(U.alpha(T.label, p));
            c.drawText(shown, i, i + 1, dig[1 + i * 2], y + (1 - p) * 9 * d, Ui.tp);
        }
        float a1 = 1 - U.clamp(room[0] * 2, 0, 1);
        if (a1 > 0 && exact != null) {
            Ui.font(16, U.medium, U.alpha(T.label2, a1), Paint.Align.CENTER);
            c.drawText(exact.name, w / 2, y + 30 * d, Ui.tp);
        } else if (a1 > 0 && num.length() > 2) {
            Ui.font(16, U.medium, U.alpha(a.tint, a1), Paint.Align.CENTER);
            c.drawText("Add Number", w / 2, y + 30 * d, Ui.tp);
        }
        if (match == null || match.length == 0 || room[0] < 0.3f) return;
        // The people whose names or numbers these keys spell.
        float al = U.clamp((room[0] - 0.3f) / 0.6f, 0, 1), l = 20 * d, t = rowsTop(), rh = 50 * d;
        int n = Math.min(2, match.length);
        if (t + n * rh > padTop() - 6 * d) n = 1;
        Liquid.plain(c, l, t, w - l, t + n * rh, 25 * d, U.alpha(T.dark ? 0xFFFFFFFF : 0xFFFFFFFF, (T.dark ? 0.12f : 0.55f) * al));
        for (int i = 0; i < n; i++) {
            Person p = a.people.get(match[i]);
            float mid = t + (i + 0.5f) * rh;
            if (i == pressedRow) {
                Ui.fill.setColor(T.fill);
                c.drawRoundRect(l + 4 * d, mid - rh / 2 + 4 * d, w - l - 4 * d, mid + rh / 2 - 4 * d, 21 * d, 21 * d, Ui.fill);
            }
            Faces.draw(c, a, p.name, p.photo, l + 27 * d, mid, 17 * d, faces);
            boolean more = i == n - 1 && match.length > n;
            String tail = more ? "+" + (match.length - n) : "";
            Ui.font(15, U.semi, U.alpha(a.tint, al), Paint.Align.RIGHT);
            c.drawText(tail, w - l - 18 * d, mid + 5.5f * d, Ui.tp);
            float max = w - 2 * l - 74 * d - Ui.tp.measureText(tail);
            Ui.font(16, U.semi, U.alpha(T.label, al));
            Ui.text(c, p.name, l + 54 * d, mid - 1.5f * d, max);
            Ui.font(13, U.regular, U.alpha(T.label2, 0.75f * al));
            Ui.text(c, Tel.pretty(p.number()), l + 54 * d, mid + 15 * d, max);
        }
    }

    private float rowsTop() {
        return insetT + 82 * U.d;
    }

    // ───────────────────────── touch ─────────────────────────

    private int row(float x, float y) {
        if (match == null || match.length == 0) return -1;
        int i = (int) Math.floor((y - rowsTop()) / (50 * U.d));
        return i < 0 || i >= Math.min(2, match.length) || y > padTop() - 4 * U.d ? -1 : i;
    }

    private void beep(final int key) {
        final AudioManager am = a.getSystemService(AudioManager.class);
        // Beside the main thread: opening the tone generator can take longer than a frame.
        sound.execute(() -> {
            try {
                if (Settings.System.getInt(a.getContentResolver(), Settings.System.DTMF_TONE_WHEN_DIALING, 1) == 0) return;
                if (am.getRingerMode() != AudioManager.RINGER_MODE_NORMAL) return;
                if (tone == null) tone = new ToneGenerator(AudioManager.STREAM_DTMF, 70);
                int t = key < 9 ? ToneGenerator.TONE_DTMF_1 + key : key == 9 ? ToneGenerator.TONE_DTMF_S : key == 10 ? ToneGenerator.TONE_DTMF_0 : ToneGenerator.TONE_DTMF_P;
                tone.startTone(t, 130);
            } catch (RuntimeException ignored) {
                tone = null;
            }
        });
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                held = false;
                pressedRow = row(x, y);
                down = pressedRow >= 0 ? MATCH : y < padTop() ? HEADER : (Core.nativePad(1, x, y, U.d, o) >> 8 & 255) - 1;
                if (down == BACK && num.length() == 0) {
                    Core.nativePad(4, x, y, U.d, o);
                    down = -1;
                }
                if (down < 0) return true;
                if (down < 12) {
                    if (num.length() < 40) num.append(KEYS.charAt(down));
                    beep(down);
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    changed();
                }
                run();
                invalidate();
                removeCallbacks(hold);
                if (down == 0 || down == 10 || down == BACK || down == HEADER) postDelayed(hold, 480);
                return true;
            }
            case MotionEvent.ACTION_MOVE:
                if (down >= 0 && down < HEADER) {
                    Core.nativePad(2, x, y, U.d, o);
                    run();
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                removeCallbacks(hold);
                boolean up = e.getActionMasked() == MotionEvent.ACTION_UP;
                int k = down, was = pressedRow;
                down = pressedRow = -1;
                boolean same = k == HEADER ? y < padTop() : k == MATCH ? row(x, y) == was
                        : k >= 0 && (Core.nativePad(up ? 3 : 4, x, y, U.d, o) >> 8 & 255) == k + 1;
                run();
                invalidate();
                if (k < 0 || held || !up || !same) return true;
                if (k == BACK) {
                    if (num.length() > 0) num.setLength(num.length() - 1);
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    changed();
                } else if (k == CALL) {
                    dial();
                } else if (k == MATCH) {
                    if (match.length > 2 && was == 1 && x > getWidth() - U.dp(84)) others(x, y);
                    else set(a.people.get(match[was]).number());
                } else if (k == HEADER && num.length() > 0 && y > numberY() + U.dp(8)) {
                    if (exact != null) a.push(new ContactPage(a, exact, null, null), false);
                    else if (match == null || match.length == 0) a.push(new ContactEditor(a, null, num.toString()), true);
                }
                return true;
            }
            default:
                return true;
        }
    }

    private void dial() {
        if (num.length() > 0) {
            String n = num.toString();
            num.setLength(0);
            changed();
            Tel.call(a, n);
            return;
        }
        // As on iOS: the call button on an empty pad brings back the last number dialled.
        for (Recent r : a.recents) {
            if (r.type == CallLog.Calls.OUTGOING_TYPE && !r.number.isEmpty()) {
                set(r.number);
                return;
            }
        }
    }

    private void others(float x, float y) {
        final int[] m = match;
        String[] items = new String[Math.min(6, m.length)];
        for (int i = 0; i < items.length; i++) items[i] = a.people.get(m[i]).name;
        Menu.open(a, PhoneActivity.spot(x, y), null, items, null, -1, -1, this, null, k -> set(a.people.get(m[k]).number()));
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        running = false;
        sound.execute(() -> {
            if (tone != null) tone.release();
            tone = null;
        });
        sound.shutdown();
    }
}
