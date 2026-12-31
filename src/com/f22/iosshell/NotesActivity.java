package com.f22.iosshell;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.text.Editable;
import android.text.InputType;
import android.text.Layout;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.format.DateFormat;
import android.text.style.ForegroundColorSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.ReplacementSpan;
import android.text.style.StyleSpan;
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
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;

/** Notes: folders, a searchable list and a plain-text editor with checklists and bullets. */
public final class NotesActivity extends AppAct {
    static final long ALL = -1, PINNED = -2, TRASH = -3, FOLDERS = -4;
    /** Checklist markers at the start of a line; exported as "[ ]" and "[x]". */
    static final char BOX = '\u2610', DONE = '\u2611', DOT = '\u2022';

    NoteStore store;
    SharedPreferences prefs;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("notes", 0);
        store = NoteStore.of(this);
        store.load();
        pushNow(new NotesPage(this, FOLDERS));
        pushNow(new NotesPage(this, ALL));
        handle(getIntent());
    }

    @Override
    boolean bleed() {
        return true;
    }

    @Override
    boolean flat() {
        return true;
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        handle(i);
    }

    /** Text shared from another app becomes a new note. */
    private void handle(Intent i) {
        if (i == null || !Intent.ACTION_SEND.equals(i.getAction())) return;
        CharSequence t = i.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (t == null || t.length() == 0) return;
        String subject = i.getStringExtra(Intent.EXTRA_SUBJECT);
        Note n = new Note();
        n.created = n.modified = System.currentTimeMillis();
        n.body = (subject != null && !subject.isEmpty() ? subject + "\n" : "") + t;
        n.title = NoteStore.titleOf(n.body);
        store.save(n);
        setIntent(new Intent());
        if (top() instanceof EditorPage) onBack();
        push(new EditorPage(this, n), false);
    }

    @Override
    boolean onBack() {
        View t = top();
        if (t instanceof NotesPage && ((NotesPage) t).dock.searching) {
            ((NotesPage) t).dock.search(false);
            return true;
        }
        if (t instanceof EditorPage) ((EditorPage) t).flush();
        return false;
    }

    @Override
    void onKeyboard(boolean up) {
        if (top() instanceof EditorPage) ((EditorPage) top()).keyboard(up);
    }

    @Override
    protected void onPause() {
        if (top() instanceof EditorPage) ((EditorPage) top()).flush();
        super.onPause();
    }

    String folderName(long id) {
        if (id == FOLDERS) return "Folders";
        if (id == ALL) return "All Notes";
        if (id == PINNED) return "Pinned";
        if (id == TRASH) return "Recently Deleted";
        if (id == 0) return "Notes";
        for (Folder f : store.folders) if (f.id == id) return f.name;
        return "Notes";
    }

    /** "10:42 AM" today, "Yesterday", a weekday within the week, otherwise the short date. */
    String when(long t) {
        long day0 = NoteStore.dayStart(System.currentTimeMillis());
        if (t >= day0) return DateFormat.getTimeFormat(this).format(new Date(t));
        if (t >= day0 - 86400000L) return "Yesterday";
        if (t >= day0 - 6 * 86400000L) return DateFormat.format("EEEE", t).toString();
        return DateFormat.getDateFormat(this).format(new Date(t));
    }

    void share(Note n) {
        String text = n.body.replace(BOX + " ", "[ ] ").replace(DONE + " ", "[x] ");
        Intent i = new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, n.title).putExtra(Intent.EXTRA_TEXT, text);
        startActivity(Intent.createChooser(i, null));
    }

    /** Which folder: the default one or one of the user's. */
    void move(final Note n, float[] from, Liquid.Behind behind, final Runnable then) {
        final ArrayList<Folder> fs = new ArrayList<>(store.folders);
        String[] names = new String[Math.min(11, fs.size()) + 1];
        names[0] = "Notes";
        int checked = n.folder == 0 ? 0 : -1;
        for (int k = 1; k < names.length; k++) {
            names[k] = fs.get(k - 1).name;
            if (fs.get(k - 1).id == n.folder) checked = k;
        }
        Menu.open(this, from, "Move to Folder", names, null, checked, -1, behind, null, k -> {
            n.folder = k == 0 ? 0 : fs.get(k - 1).id;
            store.save(n);
            then.run();
        });
    }

    static String count(int n, String one) {
        return n + " " + one + (n == 1 ? "" : "s");
    }
}

final class Note {
    long id, folder, created, modified, deleted;
    boolean pinned;
    String title = "", body = "";
    /** List preview, built on demand. */
    String snip;
}

final class Folder {
    long id;
    String name;
}

/**
 * Notes live in one SQLite database in app-private storage and are mirrored in memory. Inserts
 * are synchronous (the row id is needed at once); every later write goes to a background thread
 * so typing never waits on fsync.
 */
final class NoteStore extends SQLiteOpenHelper {
    private static NoteStore shared;
    final ArrayList<Note> notes = new ArrayList<>();
    final ArrayList<Folder> folders = new ArrayList<>();
    private final Handler io;

    static NoteStore of(Context c) {
        if (shared == null) shared = new NoteStore(c);
        return shared;
    }

    private NoteStore(Context c) {
        super(c.getApplicationContext(), "notes.db", null, 1);
        HandlerThread t = new HandlerThread("notes-io");
        t.start();
        io = new Handler(t.getLooper());
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE notes(id INTEGER PRIMARY KEY AUTOINCREMENT, folder INTEGER NOT NULL DEFAULT 0,"
                + " title TEXT, body TEXT, created INTEGER, modified INTEGER, pinned INTEGER NOT NULL DEFAULT 0,"
                + " deleted INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE folders(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int from, int to) {
    }

    static long dayStart(long t) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(t);
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    /** First line with any text, without a checklist box. */
    static String titleOf(String body) {
        int n = body.length(), i = 0;
        while (i < n) {
            int e = body.indexOf('\n', i);
            if (e < 0) e = n;
            String line = body.substring(i, e).trim();
            if (!line.isEmpty() && (line.charAt(0) == NotesActivity.BOX || line.charAt(0) == NotesActivity.DONE)) line = line.substring(1).trim();
            if (!line.isEmpty()) return line.length() > 120 ? line.substring(0, 120) : line;
            i = e + 1;
        }
        return "New Note";
    }

    void load() {
        SQLiteDatabase db = getWritableDatabase();
        // Recently Deleted keeps a note for 30 days.
        db.delete("notes", "deleted > 0 AND deleted < ?", new String[] {String.valueOf(System.currentTimeMillis() - 30L * 86400000L)});
        notes.clear();
        folders.clear();
        try (Cursor c = db.rawQuery("SELECT id, folder, title, body, created, modified, pinned, deleted FROM notes", null)) {
            while (c.moveToNext()) {
                Note n = new Note();
                n.id = c.getLong(0);
                n.folder = c.getLong(1);
                n.title = c.getString(2);
                n.body = c.getString(3);
                n.created = c.getLong(4);
                n.modified = c.getLong(5);
                n.pinned = c.getInt(6) != 0;
                n.deleted = c.getLong(7);
                if (n.title == null) n.title = "";
                if (n.body == null) n.body = "";
                notes.add(n);
            }
        }
        try (Cursor c = db.rawQuery("SELECT id, name FROM folders ORDER BY name COLLATE NOCASE", null)) {
            while (c.moveToNext()) {
                Folder f = new Folder();
                f.id = c.getLong(0);
                f.name = c.getString(1);
                folders.add(f);
            }
        }
    }

    void save(Note n) {
        n.snip = null;
        final ContentValues v = new ContentValues();
        v.put("folder", n.folder);
        v.put("title", n.title);
        v.put("body", n.body);
        v.put("created", n.created);
        v.put("modified", n.modified);
        v.put("pinned", n.pinned ? 1 : 0);
        v.put("deleted", n.deleted);
        if (n.id == 0) {
            n.id = getWritableDatabase().insert("notes", null, v);
            notes.add(n);
        } else {
            final long id = n.id;
            io.post(() -> getWritableDatabase().update("notes", v, "id=" + id, null));
        }
    }

    /** Permanently. */
    void remove(Note n) {
        notes.remove(n);
        final long id = n.id;
        if (id != 0) io.post(() -> getWritableDatabase().delete("notes", "id=" + id, null));
    }

    void trash(Note n) {
        n.deleted = System.currentTimeMillis();
        n.pinned = false;
        save(n);
    }

    Folder addFolder(String name) {
        ContentValues v = new ContentValues();
        v.put("name", name);
        Folder f = new Folder();
        f.name = name;
        f.id = getWritableDatabase().insert("folders", null, v);
        folders.add(f);
        Collections.sort(folders, (x, y) -> x.name.compareToIgnoreCase(y.name));
        return f;
    }

    void rename(Folder f, String name) {
        f.name = name;
        final ContentValues v = new ContentValues();
        v.put("name", name);
        final long id = f.id;
        io.post(() -> getWritableDatabase().update("folders", v, "id=" + id, null));
        Collections.sort(folders, (x, y) -> x.name.compareToIgnoreCase(y.name));
    }

    /** Its notes go to Recently Deleted, as on iOS. */
    void removeFolder(Folder f) {
        for (Note n : notes) {
            if (n.folder == f.id) {
                n.folder = 0;
                if (n.deleted == 0) trash(n); else save(n);
            }
        }
        folders.remove(f);
        final long id = f.id;
        io.post(() -> getWritableDatabase().delete("folders", "id=" + id, null));
    }

    static boolean in(Note n, long kind) {
        if (kind == NotesActivity.TRASH) return n.deleted > 0;
        if (n.deleted > 0) return false;
        return kind == NotesActivity.ALL || (kind == NotesActivity.PINNED ? n.pinned : n.folder == kind);
    }

    int count(long kind) {
        int k = 0;
        for (Note n : notes) if (in(n, kind)) k++;
        return k;
    }
}

/**
 * A list on the page: the folders, or the notes of one of them (or All / Recently Deleted) by date. Its search field
 * floats at the bottom.
 */
final class NotesPage extends FrameLayout implements Page, Edge, NoteDock.Host {
    private static final int TITLE = 0, HEAD = 2, NOTE = 3, EMPTY = 4, GAP = 5, FOLDER = 6;

    static final class Row {
        int k;
        Note n;
        String s;
        long id;

        Row(int k, Note n, String s) {
            this.k = k;
            this.n = n;
            this.s = s;
        }
    }

    private final NotesActivity a;
    private final long kind;
    private final boolean folders;
    private final Top top;
    final NoteDock dock;
    private final ListV list;
    private final ArrayList<Row> rows = new ArrayList<>();
    private String query = "", total = "";
    private int insetT;

    NotesPage(NotesActivity act, long k) {
        super(act);
        a = act;
        kind = k;
        folders = k == NotesActivity.FOLDERS;
        setBackgroundColor(T.group);
        list = new ListV(a, new Cells() {
            @Override
            int count() {
                return rows.size();
            }

            @Override
            int height(int i) {
                switch (rows.get(i).k) {
                    case TITLE: return U.dp(folders ? 58 : 80);
                    case HEAD: return U.dp(i == 0 ? 40 : 50);
                    case NOTE: return U.dp(placed() ? 88 : 68);
                    case FOLDER: return U.dp(52);
                    case EMPTY: return U.dp(300);
                    default: return U.dp(20);
                }
            }

            @Override
            boolean card(int i) {
                return rows.get(i).k == NOTE || rows.get(i).k == FOLDER;
            }

            @Override
            float sep(int i) {
                return rows.get(i).k == NOTE ? U.dp(20) : rows.get(i).k == FOLDER ? U.dp(58) : -1;
            }

            @Override
            boolean pressable(int i) {
                return card(i);
            }

            @Override
            void draw(Canvas c, int i, float w, float h) {
                Row r = rows.get(i);
                float d = U.d;
                switch (r.k) {
                    case TITLE:
                        Ui.font(34, U.bold, T.label);
                        Ui.text(c, a.folderName(kind), 20 * d, 38 * d, w - 40 * d);
                        if (folders) break;
                        Ui.font(15, U.regular, T.label2);
                        c.drawText(total, 20 * d, 62 * d, Ui.tp);
                        break;
                    case HEAD:
                        Ui.font(20, U.bold, T.label);
                        c.drawText(r.s, 20 * d, h - 12 * d, Ui.tp);
                        if (query.isEmpty()) break;
                        Ui.font(15, U.regular, T.label2, Paint.Align.RIGHT);
                        c.drawText(total, w - 20 * d, h - 12 * d, Ui.tp);
                        break;
                    case EMPTY:
                        G.draw(c, query.isEmpty() ? G.COMPOSE : G.SEARCH, w / 2, h / 2 - 28 * d, 42 * d, T.label3);
                        Ui.font(20, U.semi, T.label2, Paint.Align.CENTER);
                        c.drawText(r.s, w / 2, h / 2 + 24 * d, Ui.tp);
                        break;
                    case FOLDER:
                        G.draw(c, r.id == NotesActivity.TRASH ? G.TRASH : G.FOLDER, 31 * d, h / 2, 23 * d, T.yellow);
                        G.draw(c, G.CHEV_R, w - 20 * d, h / 2, 13 * d, T.label3);
                        Ui.font(17, U.regular, T.label2, Paint.Align.RIGHT);
                        c.drawText(r.s, w - 34 * d, h / 2 + 6 * d, Ui.tp);
                        float nw = Ui.tp.measureText(r.s);
                        Ui.font(17, U.regular, T.label);
                        Ui.text(c, a.folderName(r.id), 58 * d, h / 2 + 6 * d, w - 104 * d - nw);
                        break;
                    case NOTE: {
                        Note n = r.n;
                        Ui.font(17, U.semi, T.label);
                        Ui.text(c, n.title, 20 * d, 28 * d, w - 40 * d);
                        Ui.font(15, U.regular, T.label);
                        String date = a.when(kind == NotesActivity.TRASH ? n.deleted : n.modified);
                        c.drawText(date, 20 * d, 50 * d, Ui.tp);
                        float dw = Ui.tp.measureText(date) + 8 * d;
                        Ui.tp.setColor(T.label2);
                        Ui.text(c, r.s != null ? r.s : snip(n), 20 * d + dw, 50 * d, w - 40 * d - dw);
                        if (placed()) {
                            G.draw(c, G.FOLDER, 27 * d, 68 * d, 14 * d, T.label2);
                            Ui.font(14, U.regular, T.label2);
                            Ui.text(c, a.folderName(n.deleted > 0 ? NotesActivity.TRASH : n.folder), 40 * d, 73 * d, w - 60 * d);
                        }
                        break;
                    }
                    default:
                        break;
                }
            }

            @Override
            void tap(int i, float x, float y) {
                Row r = rows.get(i);
                if (r.k == FOLDER) {
                    a.push(new NotesPage(a, r.id), false);
                } else if (r.k == NOTE) {
                    a.hideKeyboard();
                    a.push(new EditorPage(a, r.n), false);
                }
            }

            @Override
            String[] actions(int i) {
                Row r = rows.get(i);
                if (r.k == FOLDER) return r.id > 0 ? new String[] {"Rename", "Delete"} : null;
                if (r.k != NOTE) return null;
                if (r.n.deleted > 0) return new String[] {"Restore", "Delete"};
                return new String[] {r.n.pinned ? "Unpin" : "Pin", "Move", "Delete"};
            }

            @Override
            int actionColor(int i, int k) {
                return color(actions(i)[k]);
            }

            @Override
            int actionGlyph(int i, int k) {
                return glyph(actions(i)[k]);
            }

            @Override
            void action(int i, int k) {
                float[] from = PhoneActivity.spot(getWidth() - U.dp(120), list.rowTop(i) + height(i) / 2f);
                act(rows.get(i), actions(i)[k], from);
            }

            @Override
            boolean hold(int i, float x, float y) {
                final Row r = rows.get(i);
                final String[] acts = r.k == NOTE && r.n.deleted == 0 ? new String[] {r.n.pinned ? "Unpin" : "Pin", "Move", "Share", "Delete"} : actions(i);
                if (acts == null) return false;
                int[] glyphs = new int[acts.length];
                for (int k = 0; k < acts.length; k++) glyphs[k] = glyph(acts[k]);
                final float[] from = PhoneActivity.spot(x + U.dp(16), list.rowTop(i) + y);
                Menu.open(a, from, r.k == NOTE ? r.n.title : a.folderName(r.id), acts, glyphs, -1, acts.length - 1, NotesPage.this, null, k -> act(r, acts[k], from));
                return true;
            }
        });
        list.round = 26;
        list.still = list.light = true;
        top = new Top(a, this);
        top.ground = T.group;
        top.title = a.folderName(kind);
        if (folders) {
            top.right(G.FOLDER_PLUS, null, () -> Sheet.prompt(a, "New Folder", null, "Name", "",
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, s -> {
                        if (!s.isEmpty()) a.store.addFolder(s);
                        rebuild();
                    }));
        } else {
            top.left(G.CHEV_L, null, a::onBackPressed);
            top.right(G.DOTS, null, this::menu);
        }
        top.follow(list, U.dp(34));
        dock = new NoteDock(a, null, kind != NotesActivity.TRASH, this);
        final Runnable follow = list.onScroll;
        list.onScroll = () -> {
            follow.run();
            dock.invalidate();
        };
        addView(list, new LayoutParams(-1, -1));
        addView(top, new LayoutParams(-1, -2));
        addView(dock, new LayoutParams(-1, -2, Gravity.BOTTOM));
        rebuild();
    }

    private static int glyph(String act) {
        switch (act) {
            case "Pin":
            case "Unpin": return G.PIN;
            case "Move": return G.FOLDER;
            case "Share": return G.SHARE;
            case "Restore": return G.UNDO;
            case "Rename": return G.COMPOSE;
            default: return G.TRASH;
        }
    }

    private static int color(String act) {
        switch (act) {
            case "Pin":
            case "Unpin": return T.orange;
            case "Move": return 0xFF5E5CE6;
            case "Restore":
            case "Rename": return T.blue;
            default: return T.red;
        }
    }

    /** Whether the rows say which folder a note is in. */
    private boolean placed() {
        return folders || kind == NotesActivity.ALL || dock.searching;
    }

    @Override
    public void edges(int t, int b, int ime) {
        insetT = t;
        top.inset(t);
        dock.edges(b, ime);
        list.padBottom = Math.max(b, ime) + NoteDock.height();
        pad();
        list.reload();
    }

    private void pad() {
        list.padTop = insetT + U.dp(dock.searching ? 8 : 52);
    }

    @Override
    public void draw(Canvas c, float from, float to) {
        c.drawColor(T.group);
        list.behind(c, from, to);
    }

    private void act(final Row r, String what, float[] from) {
        final Note n = r.n;
        if (r.k == FOLDER) {
            edit(r.id, what.equals("Delete"));
            return;
        }
        switch (what) {
            case "Pin":
            case "Unpin":
                n.pinned = !n.pinned;
                a.store.save(n);
                break;
            case "Move":
                a.move(n, from, this, this::rebuild);
                return;
            case "Share":
                a.share(n);
                return;
            case "Restore":
                n.deleted = 0;
                a.store.save(n);
                break;
            default:
                if (n.deleted > 0) a.store.remove(n); else a.store.trash(n);
                break;
        }
        rebuild();
    }

    private void edit(long id, boolean delete) {
        Folder f = null;
        for (Folder x : a.store.folders) if (x.id == id) f = x;
        if (f == null) return;
        final Folder folder = f;
        if (delete) {
            Sheet.confirm(a, "Delete Folder?", "Its notes will be moved to Recently Deleted.", "Delete", true, () -> {
                a.store.removeFolder(folder);
                rebuild();
            });
        } else {
            Sheet.prompt(a, "Rename Folder", null, "Name", f.name, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, s -> {
                if (!s.isEmpty()) a.store.rename(folder, s);
                rebuild();
            });
        }
    }

    private void menu() {
        float[] from = top.spot(top.right, false);
        if (kind == NotesActivity.TRASH) {
            Menu.open(a, from, "Kept for 30 days", new String[] {"Delete All"}, new int[] {G.TRASH}, -1, 0, this, null, i ->
                    Sheet.confirm(a, "Delete All Notes?", "They will be deleted permanently. This can\u2019t be undone.", "Delete", true, () -> {
                        for (Note n : new ArrayList<>(a.store.notes)) if (n.deleted > 0) a.store.remove(n);
                        rebuild();
                    }));
            return;
        }
        Menu.open(a, from, "Sort Notes By", new String[] {"Date Edited", "Date Created", "Title"}, null, a.prefs.getInt("sort", 0), -1, this, null, k -> {
            a.prefs.edit().putInt("sort", k).apply();
            rebuild();
        });
    }

    // ───────────────────────── search ─────────────────────────

    @Override
    public void search(boolean on) {
        query = "";
        top.animate().cancel();
        if (on) {
            top.animate().alpha(0).setDuration(120).withEndAction(() -> top.setVisibility(INVISIBLE));
        } else {
            top.setVisibility(VISIBLE);
            top.animate().alpha(1).setDuration(180).withEndAction(null);
        }
        pad();
        rebuild();
        list.toTop();
        list.setAlpha(0);
        list.animate().alpha(1).setDuration(180).withLayer();
    }

    @Override
    public void query(String q) {
        query = q.trim();
        rebuild();
        list.toTop();
    }

    @Override
    public void compose() {
        a.push(new EditorPage(a, EditorPage.fresh(kind > 0 ? kind : 0, false)), false);
    }

    @Override
    public void tool(int i) {
    }

    // ───────────────────────── rows ─────────────────────────

    private static String snip(Note n) {
        if (n.snip != null) return n.snip;
        String b = n.body;
        int i = b.indexOf(n.title);
        i = i < 0 ? 0 : b.indexOf('\n', i);
        String s = "";
        while (i >= 0 && i < b.length() && s.isEmpty()) {
            int e = b.indexOf('\n', i + 1);
            if (e < 0) e = b.length();
            s = b.substring(i + 1, e).replace(NotesActivity.BOX, ' ').replace(NotesActivity.DONE, ' ').replace(NotesActivity.DOT, ' ').trim();
            i = e < b.length() ? e : -1;
        }
        if (s.length() > 90) s = s.substring(0, 90);
        return n.snip = s.isEmpty() ? "No additional text" : s;
    }

    private String section(long t, long day0, int year) {
        if (t >= day0) return "Today";
        if (t >= day0 - 86400000L) return "Yesterday";
        if (t >= day0 - 7 * 86400000L) return "Previous 7 Days";
        if (t >= day0 - 30 * 86400000L) return "Previous 30 Days";
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(t);
        return DateFormat.format(c.get(Calendar.YEAR) == year ? "MMMM" : "yyyy", t).toString();
    }

    private void folder(long id) {
        Row r = new Row(FOLDER, null, String.valueOf(a.store.count(id)));
        r.id = id;
        rows.add(r);
    }

    private void found(ArrayList<Note> in) {
        // Ranked by the Rust core; the preview is the text around the first hit.
        String[] titles = new String[in.size()], bodies = new String[in.size()];
        for (int i = 0; i < titles.length; i++) {
            titles[i] = in.get(i).title;
            bodies[i] = in.get(i).body;
        }
        int[] hits = Core.nativeSearchNotes(titles, bodies, query);
        if (hits.length == 0) {
            rows.add(new Row(EMPTY, null, "No Results"));
            return;
        }
        total = hits.length / 2 + " Found";
        rows.add(new Row(HEAD, null, "Notes"));
        for (int i = 0; i + 1 < hits.length; i += 2) {
            Note n = in.get(hits[i]);
            String s = null;
            if (hits[i + 1] >= 0) {
                int from = Math.max(0, hits[i + 1] - 14), to = Math.min(n.body.length(), hits[i + 1] + 80);
                s = (from > 0 ? "\u2026" : "") + n.body.substring(from, to).replace('\n', ' ').replace(NotesActivity.BOX, ' ')
                        .replace(NotesActivity.DONE, ' ').replace(NotesActivity.DOT, ' ').trim();
            }
            rows.add(new Row(NOTE, n, s));
        }
    }

    void rebuild() {
        rows.clear();
        final ArrayList<Note> in = new ArrayList<>();
        for (Note n : a.store.notes) if (NoteStore.in(n, folders ? NotesActivity.ALL : kind)) in.add(n);
        if (!query.isEmpty()) {
            found(in);
        } else if (dock.searching) {
            // Nothing typed yet: what was worked on last.
            Collections.sort(in, (x, y) -> Long.compare(y.modified, x.modified));
            if (in.isEmpty()) rows.add(new Row(EMPTY, null, "No Notes"));
            else rows.add(new Row(HEAD, null, "Recents"));
            for (int i = 0; i < Math.min(6, in.size()); i++) rows.add(new Row(NOTE, in.get(i), null));
        } else if (folders) {
            rows.add(new Row(TITLE, null, null));
            folder(NotesActivity.ALL);
            folder(0);
            for (Folder f : a.store.folders) folder(f.id);
            folder(NotesActivity.TRASH);
        } else {
            total = NotesActivity.count(in.size(), "Note");
            top.sub = total;
            rows.add(new Row(TITLE, null, null));
            final int sort = kind == NotesActivity.TRASH ? 0 : a.prefs.getInt("sort", 0);
            Collections.sort(in, (x, y) -> {
                if (x.pinned != y.pinned) return x.pinned ? -1 : 1;
                if (sort == 2) return x.title.compareToIgnoreCase(y.title);
                long p = sort == 1 ? x.created : kind == NotesActivity.TRASH ? x.deleted : x.modified;
                long q = sort == 1 ? y.created : kind == NotesActivity.TRASH ? y.deleted : y.modified;
                return Long.compare(q, p);
            });
            long day0 = NoteStore.dayStart(System.currentTimeMillis());
            int year = Calendar.getInstance().get(Calendar.YEAR);
            String sec = null;
            for (Note n : in) {
                String s = n.pinned ? "Pinned" : sort == 2 ? "Notes" : section(sort == 1 ? n.created : n.modified, day0, year);
                if (kind == NotesActivity.TRASH) s = "";
                if (!s.equals(sec)) {
                    sec = s;
                    if (!s.isEmpty()) rows.add(new Row(HEAD, null, s));
                }
                rows.add(new Row(NOTE, n, null));
            }
            if (in.isEmpty()) rows.add(new Row(EMPTY, null, "No Notes"));
        }
        rows.add(new Row(GAP, null, null));
        list.reload();
        list.onScroll.run();
    }

    @Override
    public void onShow() {
        rebuild();
    }
}

/** Marks the spans the editor owns, so restyling can drop exactly those. */
interface Mark {
}

final class TitleSize extends RelativeSizeSpan implements Mark {
    TitleSize() {
        super(28 / 17f); // the Title style: 28 on 17
    }
}

final class TitleBold extends StyleSpan implements Mark {
    TitleBold() {
        super(Typeface.BOLD);
    }
}

final class Dim extends ForegroundColorSpan implements Mark {
    Dim(int c) {
        super(c);
    }
}

/** Lines a paragraph's further lines up under its first word, past the mark it starts with. */
final class Hang extends LeadingMarginSpan.Standard implements Mark {
    Hang(int rest) {
        super(0, rest);
    }
}

/** Draws the checklist circle, or a bullet, in place of the two characters that start the line. */
final class CheckSpan extends ReplacementSpan implements Mark {
    private final int kind;

    CheckSpan(int kind) {
        this.kind = kind;
    }

    int width() {
        return U.dp(kind == Core.MARK_DOT ? 22 : 32);
    }

    @Override
    public int getSize(Paint p, CharSequence t, int s, int e, Paint.FontMetricsInt fm) {
        if (fm != null) {
            p.getFontMetricsInt(fm);
            if (kind != Core.MARK_DOT) { // room around the circle, to see and to hit
                fm.ascent = fm.top = fm.ascent - U.dp(4);
                fm.descent = fm.bottom = fm.descent + U.dp(3);
            }
        }
        return width();
    }

    static void circle(Canvas c, boolean on, float cx, float cy, float r) {
        if (on) {
            Ui.fill.setColor(T.yellow);
            c.drawCircle(cx, cy, r, Ui.fill);
            G.draw(c, G.CHECK, cx, cy, r * 1.2f, T.dark ? 0xFF000000 : 0xFFFFFFFF);
        } else {
            Ui.line.setColor(T.label3);
            Ui.line.setStrokeWidth(1.5f * U.d);
            c.drawCircle(cx, cy, r - 0.75f * U.d, Ui.line);
        }
    }

    @Override
    public void draw(Canvas c, CharSequence t, int s, int e, float x, int top, int y, int bottom, Paint p) {
        if (kind == Core.MARK_DOT) {
            Ui.fill.setColor(T.label);
            c.drawCircle(x + 8 * U.d, y - 6 * U.d, 2.8f * U.d, Ui.fill);
        } else {
            circle(c, kind == Core.MARK_DONE, x + NoteEdit.R * U.d, y - 6 * U.d, NoteEdit.R * U.d);
        }
    }
}

/** The editor's text field: a tap on a checklist circle toggles it instead of moving the caret. */
final class NoteEdit extends EditText {
    /** Radius of a checklist circle, in dp. */
    static final float R = 11;
    private int boxAt = -1, popAt = -1;
    /** The circle that was just toggled: it overshoots a little. */
    private final float[] pop = Anim.make(1, 620, 0.42f);
    boolean locked;
    /** How much of the field's own height the bars above and below cover. */
    int over, under;

    NoteEdit(Context c) {
        super(c);
    }

    static boolean isBox(char ch) {
        return ch == NotesActivity.BOX || ch == NotesActivity.DONE;
    }

    private int boxUnder(float x, float y) {
        Layout l = getLayout();
        if (l == null || locked) return -1;
        int line = l.getLineForVertical(Math.round(y - getTotalPaddingTop() + getScrollY()));
        int ls = l.getLineStart(line);
        Editable e = getText();
        boolean first = ls == 0 || e.charAt(ls - 1) == '\n';
        return first && ls < e.length() && isBox(e.charAt(ls)) && x < getTotalPaddingLeft() + 34 * U.d ? ls : -1;
    }

    /** The line with the caret is to be seen between the bars, not under them. */
    @Override
    public boolean requestRectangleOnScreen(Rect r, boolean at) {
        return super.requestRectangleOnScreen(new Rect(r.left, r.top - over, r.right, r.bottom + under), at);
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        if (pop[0] == 1 && pop[2] == 1 || popAt < 0 || popAt >= length() || !isBox(getText().charAt(popAt)) || getLayout() == null) return;
        Layout l = getLayout();
        float r = R * U.d, cx = getTotalPaddingLeft() + r, cy = getTotalPaddingTop() + l.getLineBaseline(l.getLineForOffset(popAt)) - 6 * U.d;
        Ui.fill.setColor(T.bg);
        c.drawCircle(cx, cy, r + 1.5f * U.d, Ui.fill);
        CheckSpan.circle(c, getText().charAt(popAt) == NotesActivity.DONE, cx, cy, r * pop[0]);
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        int act = ev.getActionMasked();
        if (act == MotionEvent.ACTION_DOWN) {
            boxAt = boxUnder(ev.getX(), ev.getY());
            if (boxAt >= 0) return true;
        } else if (boxAt >= 0) {
            if (act == MotionEvent.ACTION_UP && boxAt < length() && isBox(getText().charAt(boxAt))) {
                boolean on = getText().charAt(boxAt) == NotesActivity.DONE;
                popAt = boxAt;
                Anim.snap(pop, 0.55f);
                Anim.to(this, pop, 1);
                getText().replace(boxAt, boxAt + 1, String.valueOf(on ? NotesActivity.BOX : NotesActivity.DONE));
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            }
            if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) boxAt = -1;
            return true;
        }
        if (act != MotionEvent.ACTION_UP || locked) return super.onTouchEvent(ev);
        // A tap only places the caret, without Android's drop under it: that is a window of its own, which holds
        // up the keyboard. A long press still offers to paste.
        setCursorVisible(false);
        boolean r = super.onTouchEvent(ev);
        setCursorVisible(true);
        return r;
    }
}

/** One note: first line is the title, "☐ " lines are checklist items; saved as you type. */
final class EditorPage extends FrameLayout implements Edge, NoteDock.Host {
    private final NotesActivity a;
    private final Note note;
    private final NoteEdit edit;
    private final Top top;
    private final NoteDock dock;
    private final LinearLayout col;
    private final ScrollView sv;
    private final TextView date;
    private Top.Btn undo;
    private final int[] mark = new int[3];
    private boolean busy, dirty, made;
    private int enterAt = -1, cutAt = -1;
    private final Runnable saver = this::flush;

    static Note fresh(long folder, boolean pinned) {
        Note n = new Note();
        n.folder = folder;
        n.pinned = pinned;
        n.created = n.modified = System.currentTimeMillis();
        return n;
    }

    EditorPage(NotesActivity act, Note n) {
        super(act);
        a = act;
        note = n;
        final boolean trashed = n.deleted > 0;
        setBackgroundColor(T.bg);
        top = new Top(a, this).left(G.CHEV_L, null, a::onBackPressed);
        if (trashed) {
            top.right(G.NONE, "Restore", () -> {
                note.deleted = 0;
                a.store.save(note);
                a.onBackPressed();
            });
        } else {
            top.right(G.CHECK, null, a::hideKeyboard);
            top.right.fill = T.yellow;
            top.hide(top.right);
            top.add(G.SHARE, () -> {
                flush();
                if (note.id != 0) a.share(note);
            }, G.DOTS, this::menu);
        }

        date = new TextView(a);
        date.setTextSize(TypedValue.COMPLEX_UNIT_PX, 13 * U.d);
        date.setTextColor(T.label2);
        date.setGravity(Gravity.CENTER);
        date.setPadding(0, U.dp(2), 0, U.dp(12));
        date.setOnClickListener(v -> {
            made = !made; // as on iOS: when it was edited, or when it was created
            stamp();
        });

        edit = new NoteEdit(a);
        edit.locked = trashed;
        edit.setBackground(null);
        edit.setTextSize(TypedValue.COMPLEX_UNIT_PX, 17 * U.d);
        edit.setTextColor(T.label);
        edit.setHighlightColor(U.alpha(T.yellow, 0.35f));
        edit.setLineSpacing(3.5f * U.d, 1f);
        edit.setGravity(Gravity.TOP | Gravity.START);
        edit.setPadding(U.dp(20), 0, U.dp(20), U.dp(24));
        edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        edit.setText(n.body);
        if (trashed) {
            edit.setFocusable(false);
            edit.setCursorVisible(false);
        } else {
            undo = top.add(G.UNDO, () -> edit.onTextContextMenuItem(android.R.id.undo), G.REDO, () -> edit.onTextContextMenuItem(android.R.id.redo));
            top.hide(undo);
        }
        restyle(edit.getText());

        col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        col.addView(date, new LinearLayout.LayoutParams(-1, -2));
        col.addView(edit, new LinearLayout.LayoutParams(-1, 0, 1));
        sv = new ScrollView(a);
        sv.setFillViewport(true);
        sv.setVerticalScrollBarEnabled(false);
        sv.addView(col, new ScrollView.LayoutParams(-1, -2));

        dock = new NoteDock(a, new int[] {G.CHECKLIST, G.LIST}, true, this);
        if (trashed) dock.setVisibility(GONE);
        sv.setOnScrollChangeListener((v, x, y, ox, oy) -> {
            top.scrolled = U.clamp(y / U.dp(14), 0, 1);
            top.invalidate();
            dock.invalidate();
        });
        edit.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int st, int c, int af) {
            }

            @Override
            public void onTextChanged(CharSequence s, int st, int before, int count) {
                if (busy) return;
                if (count == 1 && before == 0 && s.charAt(st) == '\n') enterAt = st;
                if (count == 0 && before == 1) cutAt = st;
            }

            @Override
            public void afterTextChanged(Editable e) {
                if (busy) return;
                busy = true;
                if (enterAt >= 0 && enterAt < e.length()) onEnter(e, enterAt);
                if (cutAt > 0 && cutAt <= e.length()) onCut(e, cutAt - 1);
                enterAt = cutAt = -1;
                restyle(e);
                busy = false;
                dirty = true;
                dock.invalidate();
                removeCallbacks(saver);
                postDelayed(saver, 600);
            }
        });
        addView(sv, new LayoutParams(-1, -1));
        addView(top, new LayoutParams(-1, -2));
        addView(dock, new LayoutParams(-1, -2, Gravity.BOTTOM));
        stamp();
        if (n.id == 0) a.showKeyboard(edit);
    }

    @Override
    public void edges(int t, int b, int ime) {
        top.inset(t);
        dock.edges(b, ime);
        int below = Math.max(b, ime) + NoteDock.height();
        edit.over = Top.height(t);
        edit.under = below;
        if (col.getPaddingTop() != Top.height(t) || col.getPaddingBottom() != below) col.setPadding(0, Top.height(t), 0, below);
        if (ime > 0 && edit.hasFocus()) edit.postDelayed(() -> edit.bringPointIntoView(Math.max(0, edit.getSelectionEnd())), 60);
    }

    @Override
    public void draw(Canvas c, float from, float to) {
        c.drawColor(T.bg);
        c.translate(0, -sv.getScrollY());
        col.draw(c);
        c.translate(0, sv.getScrollY());
    }

    private void stamp() {
        long t = note.deleted > 0 ? note.deleted : made ? note.created : note.modified;
        date.setText((note.deleted > 0 ? "Deleted " : made ? "Created " : "") + DateFormat.format("d MMMM yyyy", t) + " at " + DateFormat.getTimeFormat(a).format(new Date(t)));
    }

    void keyboard(boolean up) {
        if (note.deleted > 0) return;
        top.show(top.right, up);
        top.show(undo, up);
    }

    // ───────────────────────── lists ─────────────────────────

    /** What the line that begins at ls starts with, into {@link #mark}. */
    private int markAt(CharSequence e, int ls) {
        int to = ls;
        while (to < e.length() && to < ls + 7 && e.charAt(to) != '\n') to++;
        Core.nativeNoteMark(TextUtils.substring(e, ls, to), mark);
        return mark[1];
    }

    private static int lineStart(CharSequence e, int at) {
        while (at > 0 && e.charAt(at - 1) != '\n') at--;
        return at;
    }

    /** Return inside a list continues it; on an empty item it ends the list. */
    private void onEnter(Editable e, int at) {
        int ps = lineStart(e, at), kind = markAt(e, ps), len = mark[0];
        if (kind == 0 || at - ps < len) return;
        if (at - ps == len) {
            e.delete(ps, at + 1);
            return;
        }
        String next = kind == Core.MARK_NUMBER ? (mark[2] + 1) + ". " : kind == Core.MARK_DONE ? NotesActivity.BOX + " " : TextUtils.substring(e, ps, ps + len);
        e.insert(at + 1, next);
    }

    /** Backspace at the start of an item takes its whole circle or bullet, not just the gap behind it. */
    private void onCut(Editable e, int at) {
        char ch = e.charAt(at);
        if ((NoteEdit.isBox(ch) || ch == NotesActivity.DOT) && (at == 0 || e.charAt(at - 1) == '\n')
                && (at + 1 >= e.length() || e.charAt(at + 1) != ' ')) e.delete(at, at + 1);
    }

    /** Checklist or bullets on the selected lines, or off if they all have them already. */
    @Override
    public void tool(int i) {
        Editable e = edit.getText();
        char ch = i == 0 ? NotesActivity.BOX : NotesActivity.DOT;
        int from = lineStart(e, Math.max(0, Math.min(edit.getSelectionStart(), edit.getSelectionEnd())));
        int to = lineStart(e, Math.max(0, Math.max(edit.getSelectionStart(), edit.getSelectionEnd())));
        boolean all = true;
        for (int ls = to; ; ls = lineStart(e, ls - 1)) {
            int k = markAt(e, ls);
            all &= i == 0 ? k == Core.MARK_BOX || k == Core.MARK_DONE : k == Core.MARK_DOT;
            if (ls <= from) break;
        }
        for (int ls = to; ; ls = lineStart(e, ls - 1)) {
            markAt(e, ls);
            e.replace(ls, ls + mark[0], all ? "" : ch + " ");
            if (ls <= from) break;
        }
        if (!edit.hasFocus()) {
            edit.setSelection(edit.length());
            a.showKeyboard(edit);
        }
    }

    private static void span(Editable e, Object o, int from, int to) {
        e.setSpan(o, from, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private void restyle(Editable e) {
        for (Mark m : e.getSpans(0, e.length(), Mark.class)) e.removeSpan(m);
        int n = e.length(), ls = 0;
        boolean first = true;
        // An empty note waits for its title, with a caret to match.
        float size = (n == 0 ? 28 : 17) * U.d;
        if (edit.getTextSize() != size) edit.setTextSize(TypedValue.COMPLEX_UNIT_PX, size);
        while (ls < n) {
            int le = TextUtils.indexOf(e, '\n', ls);
            if (le < 0) le = n;
            if (le > ls) {
                int kind = markAt(e, ls), len = mark[0], end = Math.min(n, le + 1);
                if (kind == Core.MARK_BOX || kind == Core.MARK_DONE || kind == Core.MARK_DOT) {
                    CheckSpan s = new CheckSpan(kind);
                    span(e, s, ls, ls + len);
                    span(e, new Hang(s.width()), ls, end);
                    if (kind == Core.MARK_DONE && le > ls + len) span(e, new Dim(T.label2), ls + len, le);
                } else if (kind != 0) {
                    span(e, new Hang(Math.round(edit.getPaint().measureText(e, ls, ls + len))), ls, end);
                } else if (first) {
                    span(e, new TitleSize(), ls, le);
                    span(e, new TitleBold(), ls, le);
                }
                first = false;
            }
            ls = le + 1;
        }
    }

    // ───────────────────────── the note ─────────────────────────

    /** Writes the note if it changed. An emptied note is deleted, a never-typed one never saved. */
    void flush() {
        removeCallbacks(saver);
        if (!dirty || note.deleted > 0) return;
        dirty = false;
        String text = edit.getText().toString();
        if (text.trim().isEmpty()) {
            if (note.id != 0) {
                a.store.remove(note);
                note.id = 0;
            }
            return;
        }
        note.body = text;
        note.title = NoteStore.titleOf(text);
        note.modified = System.currentTimeMillis();
        a.store.save(note);
        stamp();
    }

    @Override
    public void compose() {
        flush();
        a.pop();
        a.push(new EditorPage(a, fresh(note.folder, false)), false);
    }

    @Override
    public void search(boolean on) {
    }

    @Override
    public void query(String q) {
    }

    private void menu() {
        flush();
        final String[] acts = {note.pinned ? "Unpin Note" : "Pin Note", "Move to Folder", "Copy", "Delete"};
        final int[] stats = new int[3];
        Core.nativeTextStats(edit.getText().toString(), stats);
        String info = NotesActivity.count(stats[0], "word") + " \u00B7 " + NotesActivity.count(stats[1], "character");
        final float[] from = top.spot(top.more(0), true);
        Menu.open(a, from, info, acts, new int[] {G.PIN, G.FOLDER, G.COPY, G.TRASH}, -1, 3, this, null, k -> {
            if (k == 2) {
                ClipboardManager cm = (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText(note.title, edit.getText().toString()));
                return;
            }
            if (note.id == 0) {
                if (k == 3) a.onBackPressed();
                return;
            }
            switch (k) {
                case 0:
                    note.pinned = !note.pinned;
                    a.store.save(note);
                    break;
                case 1:
                    a.move(note, from, this, () -> {
                    });
                    break;
                default:
                    a.store.trash(note);
                    dirty = false;
                    a.onBackPressed();
                    break;
            }
        });
    }
}
