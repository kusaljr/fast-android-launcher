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
import android.text.style.RelativeSizeSpan;
import android.text.style.ReplacementSpan;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;

/** Notes: folders, a searchable list and a plain-text editor with interactive checklists. */
public final class NotesActivity extends AppAct {
    static final long ALL = -1, PINNED = -2, TRASH = -3;
    /** Checklist markers at the start of a line; exported as "[ ]" and "[x]". */
    static final char BOX = '\u2610', DONE = '\u2611';

    NoteStore store;
    SharedPreferences prefs;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("notes", 0);
        store = new NoteStore(this);
        store.load();
        pushNow(new FoldersPage(this));
        pushNow(new NotesPage(this, ALL));
        handle(getIntent());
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
        if (t instanceof NotesPage && ((NotesPage) t).bar.searching()) {
            ((NotesPage) t).bar.endSearch();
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

    /** Move sheet: the default folder plus the user's. */
    void move(final Note n, final Runnable then) {
        final ArrayList<Folder> fs = new ArrayList<>(store.folders);
        String[] names = new String[Math.min(8, fs.size()) + 1];
        names[0] = "Notes";
        int checked = n.folder == 0 ? 0 : -1;
        for (int k = 1; k < names.length; k++) {
            names[k] = fs.get(k - 1).name;
            if (fs.get(k - 1).id == n.folder) checked = k;
        }
        Sheet.actions(this, "Move to Folder", names, -1, checked, k -> {
            n.folder = k == 0 ? 0 : fs.get(k - 1).id;
            store.save(n);
            then.run();
        });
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
    final ArrayList<Note> notes = new ArrayList<>();
    final ArrayList<Folder> folders = new ArrayList<>();
    private final Handler io;

    NoteStore(Context c) {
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

/** Shared row drawing for the two list pages. */
final class NoteRows {
    static void title(Canvas c, String s, float x) {
        Ui.font(34, U.bold, T.label);
        c.drawText(s, x, 40 * U.d, Ui.tp);
    }

    static void search(Canvas c, float w, float h) {
        float d = U.d;
        Ui.fill.setColor(T.fill);
        c.drawRoundRect(0, 4 * d, w, 40 * d, 11 * d, 11 * d, Ui.fill);
        G.draw(c, G.SEARCH, 17 * d, 22 * d, 16 * d, T.label2);
        Ui.font(17, U.regular, T.label2);
        c.drawText("Search", 32 * d, 28 * d, Ui.tp);
    }

    static void empty(Canvas c, String s, float w, float h) {
        Ui.font(20, U.semi, T.label2, Paint.Align.CENTER);
        c.drawText(s, w / 2, h / 2, Ui.tp);
    }
}

/** Root page: the smart folders, the user's folders and Recently Deleted. */
final class FoldersPage extends LinearLayout implements Page {
    private final NotesActivity a;
    private final ArrayList<long[]> rows = new ArrayList<>(); // {kind: 0 title, 1 gap, 2 folder; folder id}
    private final ListV list;
    private final Bar bar, tool;

    FoldersPage(NotesActivity act) {
        super(act);
        a = act;
        setOrientation(VERTICAL);
        setBackgroundColor(T.group);
        bar = new Bar(a, T.yellow).title("Folders");
        bar.titleA = 0;
        list = new ListV(a, new Cells() {
            @Override
            int count() {
                return rows.size();
            }

            @Override
            int height(int i) {
                long k = rows.get(i)[0];
                return U.dp(k == 0 ? 56 : k == 1 ? 26 : 48);
            }

            @Override
            boolean card(int i) {
                return rows.get(i)[0] == 2;
            }

            @Override
            float sep(int i) {
                return rows.get(i)[0] == 2 ? U.dp(52) : -1;
            }

            @Override
            boolean pressable(int i) {
                return rows.get(i)[0] == 2;
            }

            @Override
            void draw(Canvas c, int i, float w, float h) {
                long[] r = rows.get(i);
                float d = U.d;
                if (r[0] == 0) NoteRows.title(c, "Folders", 20 * d);
                if (r[0] != 2) return;
                G.draw(c, r[1] == NotesActivity.TRASH ? G.TRASH : r[1] == NotesActivity.PINNED ? G.PIN : G.FOLDER, 28 * d, h / 2, 23 * d, T.yellow);
                Ui.font(17, U.regular, T.label2, Paint.Align.RIGHT);
                String n = String.valueOf(a.store.count(r[1]));
                c.drawText(n, w - 34 * d, h / 2 + 6 * d, Ui.tp);
                float nw = Ui.tp.measureText(n);
                G.draw(c, G.CHEV_R, w - 20 * d, h / 2, 13 * d, T.label3);
                Ui.font(17, U.regular, T.label);
                Ui.text(c, a.folderName(r[1]), 52 * d, h / 2 + 6 * d, w - 52 * d - 46 * d - nw);
            }

            @Override
            void tap(int i, float x, float y) {
                if (rows.get(i)[0] == 2) a.push(new NotesPage(a, rows.get(i)[1]), false);
            }

            @Override
            String[] actions(int i) {
                return rows.get(i)[0] == 2 && rows.get(i)[1] > 0 ? new String[] {"Rename", "Delete"} : null;
            }

            @Override
            int actionColor(int i, int k) {
                return k == 0 ? T.blue : T.red;
            }

            @Override
            void action(int i, int k) {
                edit(rows.get(i)[1], k == 1);
            }

            @Override
            boolean hold(int i, float x, float y) {
                final long id = rows.get(i)[1];
                if (rows.get(i)[0] != 2 || id <= 0) return false;
                Sheet.actions(a, a.folderName(id), new String[] {"Rename", "Delete"}, 1, -1, k -> edit(id, k == 1));
                return true;
            }
        });
        list.onScroll = () -> {
            float t = U.clamp((list.scroll() - U.dp(28)) / U.dp(12), 0, 1);
            if (t != bar.titleA) {
                bar.titleA = t;
                bar.invalidate();
            }
        };
        tool = new Bar(a, T.yellow);
        tool.tool = true;
        tool.left(G.FOLDER_PLUS, null, () -> Sheet.prompt(a, "New Folder", "Enter a name for this folder.", "Name", "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, s -> {
                    if (!s.isEmpty()) a.store.addFolder(s);
                    onShow();
                }));
        tool.add(G.COMPOSE, null, () -> a.push(new EditorPage(a, EditorPage.fresh(0, false)), false));
        addView(bar, new LayoutParams(-1, -2));
        addView(list, new LayoutParams(-1, 0, 1));
        addView(tool, new LayoutParams(-1, -2));
        onShow();
    }

    private void edit(long id, boolean delete) {
        Folder f = null;
        for (Folder x : a.store.folders) if (x.id == id) f = x;
        if (f == null) return;
        final Folder folder = f;
        if (delete) {
            Sheet.confirm(a, "Delete Folder?", "Its notes will be moved to Recently Deleted.", "Delete", true, () -> {
                a.store.removeFolder(folder);
                onShow();
            });
        } else {
            Sheet.prompt(a, "Rename Folder", null, "Name", f.name, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, s -> {
                if (!s.isEmpty()) a.store.rename(folder, s);
                onShow();
            });
        }
    }

    @Override
    public void onShow() {
        rows.clear();
        rows.add(new long[] {0, 0});
        rows.add(new long[] {2, NotesActivity.ALL});
        if (a.store.count(NotesActivity.PINNED) > 0) rows.add(new long[] {2, NotesActivity.PINNED});
        rows.add(new long[] {2, 0});
        if (!a.store.folders.isEmpty()) {
            rows.add(new long[] {1, 0});
            for (Folder f : a.store.folders) rows.add(new long[] {2, f.id});
        }
        rows.add(new long[] {1, 0});
        rows.add(new long[] {2, NotesActivity.TRASH});
        rows.add(new long[] {1, 0});
        int n = a.store.count(NotesActivity.ALL);
        tool.title(n == 1 ? "1 Note" : n + " Notes");
        list.reload();
    }
}

/** The notes of one folder (or All / Pinned / Recently Deleted), sectioned by date, searchable. */
final class NotesPage extends LinearLayout implements Page {
    private static final int TITLE = 0, SEARCH = 1, HEAD = 2, NOTE = 3, EMPTY = 4, GAP = 5;

    static final class Row {
        int k;
        Note n;
        String s;

        Row(int k, Note n, String s) {
            this.k = k;
            this.n = n;
            this.s = s;
        }
    }

    private final NotesActivity a;
    private final long kind;
    final Bar bar;
    private final Bar tool;
    private final ListV list;
    private final ArrayList<Row> rows = new ArrayList<>();
    private String query = "";

    NotesPage(NotesActivity act, long k) {
        super(act);
        a = act;
        kind = k;
        setOrientation(VERTICAL);
        setBackgroundColor(T.group);
        bar = new Bar(a, T.yellow).title(a.folderName(kind)).left(G.CHEV_L, "Folders", a::onBackPressed);
        bar.titleA = 0;
        bar.add(G.MORE, null, this::menu);
        list = new ListV(a, new Cells() {
            @Override
            int count() {
                return rows.size();
            }

            @Override
            int height(int i) {
                switch (rows.get(i).k) {
                    case TITLE: return U.dp(52);
                    case SEARCH: return U.dp(52);
                    case HEAD: return U.dp(44);
                    case NOTE: return U.dp(kind == NotesActivity.ALL || !query.isEmpty() ? 86 : 66);
                    case EMPTY: return U.dp(220);
                    default: return U.dp(18);
                }
            }

            @Override
            boolean card(int i) {
                int t = rows.get(i).k;
                return t == NOTE || t == SEARCH;
            }

            @Override
            float sep(int i) {
                return rows.get(i).k == NOTE ? U.dp(16) : -1;
            }

            @Override
            boolean pressable(int i) {
                return rows.get(i).k == NOTE;
            }

            @Override
            void draw(Canvas c, int i, float w, float h) {
                Row r = rows.get(i);
                float d = U.d;
                switch (r.k) {
                    case TITLE:
                        NoteRows.title(c, a.folderName(kind), 20 * d);
                        break;
                    case SEARCH:
                        // The card behind the search row is the page colour: only the field shows.
                        Ui.fill.setColor(T.group);
                        c.drawRect(-1, 0, w + 1, h, Ui.fill);
                        NoteRows.search(c, w, h);
                        break;
                    case HEAD:
                        Ui.font(20, U.bold, T.label);
                        c.drawText(r.s, 20 * d, 32 * d, Ui.tp);
                        break;
                    case EMPTY:
                        NoteRows.empty(c, r.s, w, h);
                        break;
                    case NOTE: {
                        Note n = r.n;
                        Ui.font(17, U.semi, T.label);
                        Ui.text(c, n.title, 16 * d, 27 * d, w - 32 * d);
                        Ui.font(15, U.regular, T.label);
                        String date = a.when(kind == NotesActivity.TRASH ? n.deleted : n.modified);
                        c.drawText(date, 16 * d, 49 * d, Ui.tp);
                        float dw = Ui.tp.measureText(date) + 8 * d;
                        Ui.tp.setColor(T.label2);
                        Ui.text(c, r.s != null ? r.s : snip(n), 16 * d + dw, 49 * d, w - 32 * d - dw);
                        if (h > 70 * d) {
                            G.draw(c, G.FOLDER, 24 * d, 67 * d, 15 * d, T.label2);
                            Ui.font(14, U.regular, T.label2);
                            Ui.text(c, a.folderName(n.deleted > 0 ? NotesActivity.TRASH : n.folder), 38 * d, 72 * d, w - 54 * d);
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
                if (r.k == SEARCH) {
                    bar.search("Search", q -> {
                        query = q.trim();
                        rebuild();
                    }, null);
                    rebuild();
                    list.toTop();
                } else if (r.k == NOTE) {
                    a.hideKeyboard();
                    a.push(new EditorPage(a, r.n), false);
                }
            }

            @Override
            String[] actions(int i) {
                Row r = rows.get(i);
                if (r.k != NOTE) return null;
                if (r.n.deleted > 0) return new String[] {"Restore", "Delete"};
                return new String[] {r.n.pinned ? "Unpin" : "Pin", "Move", "Delete"};
            }

            @Override
            int actionColor(int i, int k) {
                boolean trash = rows.get(i).n.deleted > 0;
                return k == 0 ? (trash ? T.blue : T.orange) : k == 1 && !trash ? 0xFF5E5CE6 : T.red;
            }

            @Override
            void action(int i, int k) {
                act(rows.get(i).n, actions(i)[k]);
            }

            @Override
            boolean hold(int i, float x, float y) {
                final Row r = rows.get(i);
                if (r.k != NOTE) return false;
                final String[] acts = r.n.deleted > 0 ? new String[] {"Restore", "Delete"}
                        : new String[] {r.n.pinned ? "Unpin" : "Pin", "Move", "Share", "Delete"};
                Sheet.actions(a, r.n.title, acts, acts.length - 1, -1, k -> act(r.n, acts[k]));
                return true;
            }
        });
        list.onScroll = () -> {
            float t = bar.searching() ? 1 : U.clamp((list.scroll() - U.dp(28)) / U.dp(12), 0, 1);
            if (t != bar.titleA) {
                bar.titleA = t;
                bar.invalidate();
            }
        };
        tool = new Bar(a, T.yellow);
        tool.tool = true;
        if (kind != NotesActivity.TRASH) {
            tool.add(G.COMPOSE, null, () -> a.push(new EditorPage(a, EditorPage.fresh(kind > 0 ? kind : 0, kind == NotesActivity.PINNED)), false));
        }
        addView(bar, new LayoutParams(-1, -2));
        addView(list, new LayoutParams(-1, 0, 1));
        addView(tool, new LayoutParams(-1, -2));
        rebuild();
    }

    private void act(final Note n, String what) {
        switch (what) {
            case "Pin":
            case "Unpin":
                n.pinned = !n.pinned;
                a.store.save(n);
                break;
            case "Move":
                a.move(n, this::rebuild);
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

    private void menu() {
        final int sort = a.prefs.getInt("sort", 0);
        if (kind == NotesActivity.TRASH) {
            Sheet.actions(a, "Notes are deleted permanently after 30 days.", new String[] {"Delete All"}, 0, -1, k -> {
                for (Note n : new ArrayList<>(a.store.notes)) if (n.deleted > 0) a.store.remove(n);
                rebuild();
            });
            return;
        }
        Sheet.actions(a, "Sort Notes By", new String[] {"Date Edited", "Date Created", "Title"}, -1, sort, k -> {
            a.prefs.edit().putInt("sort", k).apply();
            rebuild();
        });
    }

    private static String snip(Note n) {
        if (n.snip != null) return n.snip;
        String b = n.body;
        int i = b.indexOf(n.title);
        i = i < 0 ? 0 : b.indexOf('\n', i);
        String s = "";
        while (i >= 0 && i < b.length() && s.isEmpty()) {
            int e = b.indexOf('\n', i + 1);
            if (e < 0) e = b.length();
            s = b.substring(i + 1, e).replace(NotesActivity.BOX, ' ').replace(NotesActivity.DONE, ' ').trim();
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

    void rebuild() {
        rows.clear();
        final ArrayList<Note> in = new ArrayList<>();
        for (Note n : a.store.notes) if (NoteStore.in(n, kind)) in.add(n);
        boolean searching = bar.searching();
        if (!searching) {
            rows.add(new Row(TITLE, null, null));
            rows.add(new Row(SEARCH, null, null));
        }
        if (!query.isEmpty()) {
            // Ranked by the Rust core; the preview is the text around the first hit.
            String[] titles = new String[in.size()], bodies = new String[in.size()];
            for (int i = 0; i < titles.length; i++) {
                titles[i] = in.get(i).title;
                bodies[i] = in.get(i).body;
            }
            int[] hits = Core.nativeSearchNotes(titles, bodies, query);
            rows.add(new Row(GAP, null, null));
            for (int i = 0; i + 1 < hits.length; i += 2) {
                Note n = in.get(hits[i]);
                String s = null;
                if (hits[i + 1] >= 0) {
                    int from = Math.max(0, hits[i + 1] - 14), to = Math.min(n.body.length(), hits[i + 1] + 80);
                    s = (from > 0 ? "\u2026" : "") + n.body.substring(from, to).replace('\n', ' ')
                            .replace(NotesActivity.BOX, ' ').replace(NotesActivity.DONE, ' ').trim();
                }
                rows.add(new Row(NOTE, n, s));
            }
            if (hits.length == 0) rows.add(new Row(EMPTY, null, "No Results"));
        } else {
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
                    rows.add(s.isEmpty() ? new Row(GAP, null, null) : new Row(HEAD, null, s));
                }
                rows.add(new Row(NOTE, n, null));
            }
            if (in.isEmpty()) rows.add(new Row(EMPTY, null, searching ? "" : "No Notes"));
        }
        rows.add(new Row(GAP, null, null));
        tool.title(in.size() == 1 ? "1 Note" : in.size() + " Notes");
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
        super(1.38f);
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

/** Draws the checklist circle in place of the "☐ " / "☑ " that starts the line. */
final class CheckSpan extends ReplacementSpan implements Mark {
    private final boolean on;

    CheckSpan(boolean on) {
        this.on = on;
    }

    @Override
    public int getSize(Paint p, CharSequence t, int s, int e, Paint.FontMetricsInt fm) {
        return Math.round(17 * U.d * 1.7f);
    }

    @Override
    public void draw(Canvas c, CharSequence t, int s, int e, float x, int top, int y, int bottom, Paint p) {
        float r = 10.5f * U.d, cx = x + r + U.d, cy = y - 6 * U.d;
        if (on) {
            Ui.fill.setColor(T.yellow);
            c.drawCircle(cx, cy, r, Ui.fill);
            G.draw(c, G.CHECK, cx, cy, r * 1.25f, T.dark ? 0xFF000000 : 0xFFFFFFFF);
        } else {
            Ui.line.setColor(T.label3);
            Ui.line.setStrokeWidth(1.6f * U.d);
            c.drawCircle(cx, cy, r - U.d, Ui.line);
        }
    }
}

/** The editor's text field: a tap on a checklist circle toggles it instead of moving the caret. */
final class NoteEdit extends EditText {
    private int boxAt = -1;
    boolean locked;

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

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        int act = ev.getActionMasked();
        if (act == MotionEvent.ACTION_DOWN) {
            boxAt = boxUnder(ev.getX(), ev.getY());
            if (boxAt >= 0) return true;
        } else if (boxAt >= 0) {
            if (act == MotionEvent.ACTION_UP && boxAt < length() && isBox(getText().charAt(boxAt))) {
                boolean on = getText().charAt(boxAt) == NotesActivity.DONE;
                getText().replace(boxAt, boxAt + 1, String.valueOf(on ? NotesActivity.BOX : NotesActivity.DONE));
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            }
            if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) boxAt = -1;
            return true;
        }
        return super.onTouchEvent(ev);
    }
}

/** One note: first line is the title, "☐ " lines are checklist items; saved as you type. */
final class EditorPage extends LinearLayout {
    private final NotesActivity a;
    private final Note note;
    private final NoteEdit edit;
    private final Bar bar, tool;
    private final TextView date;
    private final Bar.Item done;
    private final int[] stats = new int[3];
    private boolean busy, dirty;
    private int enterAt = -1;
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
        setOrientation(VERTICAL);
        setBackgroundColor(T.dark ? 0xFF000000 : 0xFFFDFBF4); // warm paper by day
        bar = new Bar(a, T.yellow).left(G.CHEV_L, "Notes", a::onBackPressed);
        done = bar.add(G.NONE, "Done", a::hideKeyboard);
        done.bold = true;
        done.off = true;
        if (trashed) {
            done.text = "Restore";
            done.off = false;
            done.run = () -> {
                note.deleted = 0;
                a.store.save(note);
                a.onBackPressed();
            };
        } else {
            bar.add(G.MORE, null, this::menu);
            bar.add(G.SHARE, null, () -> {
                flush();
                if (note.id != 0) a.share(note);
            });
        }

        date = new TextView(a);
        date.setTextSize(TypedValue.COMPLEX_UNIT_PX, 13 * U.d);
        date.setTextColor(T.label2);
        date.setGravity(Gravity.CENTER);
        date.setPadding(0, U.dp(4), 0, U.dp(10));

        edit = new NoteEdit(a);
        edit.locked = trashed;
        edit.setBackground(null);
        edit.setTextSize(TypedValue.COMPLEX_UNIT_PX, 17 * U.d);
        edit.setTextColor(T.label);
        edit.setHighlightColor(U.alpha(T.yellow, 0.35f));
        edit.setLineSpacing(5 * U.d, 1f);
        edit.setGravity(Gravity.TOP | Gravity.START);
        edit.setPadding(U.dp(20), 0, U.dp(20), U.dp(40));
        edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        edit.setText(n.body);
        if (trashed) {
            edit.setFocusable(false);
            edit.setCursorVisible(false);
        }
        restyle(edit.getText());
        edit.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int st, int c, int af) {
            }

            @Override
            public void onTextChanged(CharSequence s, int st, int before, int count) {
                if (!busy && count == 1 && before == 0 && s.charAt(st) == '\n') enterAt = st;
            }

            @Override
            public void afterTextChanged(Editable e) {
                if (busy) return;
                busy = true;
                if (enterAt >= 0 && enterAt < e.length()) onEnter(e, enterAt);
                enterAt = -1;
                restyle(e);
                busy = false;
                dirty = true;
                count();
                removeCallbacks(saver);
                postDelayed(saver, 600);
            }
        });

        LinearLayout col = new LinearLayout(a);
        col.setOrientation(VERTICAL);
        col.addView(date, new LayoutParams(-1, -2));
        col.addView(edit, new LayoutParams(-1, 0, 1));
        ScrollView sv = new ScrollView(a);
        sv.setFillViewport(true);
        sv.setVerticalScrollBarEnabled(false);
        sv.addView(col, new ScrollView.LayoutParams(-1, -2));

        tool = new Bar(a, T.yellow);
        tool.tool = true;
        if (!trashed) {
            tool.left(G.CHECKLIST, null, this::checklist);
            tool.add(G.COMPOSE, null, () -> {
                flush();
                a.pop();
                a.push(new EditorPage(a, fresh(note.folder, false)), false);
            });
            tool.add(G.REDO, null, () -> edit.onTextContextMenuItem(android.R.id.redo));
            tool.add(G.UNDO, null, () -> edit.onTextContextMenuItem(android.R.id.undo));
        }
        addView(bar, new LayoutParams(-1, -2));
        addView(sv, new LayoutParams(-1, 0, 1));
        addView(tool, new LayoutParams(-1, -2));
        stamp();
        count();
        if (n.id == 0) a.showKeyboard(edit);
    }

    private void stamp() {
        long t = note.deleted > 0 ? note.deleted : note.modified;
        date.setText(DateFormat.format("MMMM d, yyyy", t) + " at " + DateFormat.getTimeFormat(a).format(new Date(t)));
    }

    private void count() {
        Core.nativeTextStats(edit.getText().toString(), stats);
        tool.title((stats[0] == 1 ? "1 word" : stats[0] + " words") + " \u00B7 " + (stats[1] == 1 ? "1 char" : stats[1] + " chars"));
    }

    void keyboard(boolean up) {
        if (note.deleted > 0) return;
        done.off = !up;
        bar.invalidate();
    }

    /** Return inside a checklist continues it; on an empty item it ends the list. */
    private void onEnter(Editable e, int at) {
        int ps = at;
        while (ps > 0 && e.charAt(ps - 1) != '\n') ps--;
        if (at - ps < 2 || !NoteEdit.isBox(e.charAt(ps)) || e.charAt(ps + 1) != ' ') return;
        if (at - ps == 2) e.delete(ps, at + 1);
        else e.insert(at + 1, NotesActivity.BOX + " ");
    }

    /** Toggles the line under the caret between plain text and a checklist item. */
    private void checklist() {
        Editable e = edit.getText();
        int at = Math.max(0, edit.getSelectionStart()), ls = at;
        while (ls > 0 && e.charAt(ls - 1) != '\n') ls--;
        if (ls < e.length() && NoteEdit.isBox(e.charAt(ls))) {
            e.delete(ls, Math.min(e.length(), ls + (ls + 1 < e.length() && e.charAt(ls + 1) == ' ' ? 2 : 1)));
        } else {
            e.insert(ls, NotesActivity.BOX + " ");
        }
        if (!edit.hasFocus()) a.showKeyboard(edit);
    }

    private void restyle(Editable e) {
        for (Mark m : e.getSpans(0, e.length(), Mark.class)) e.removeSpan(m);
        int n = e.length(), ls = 0;
        boolean first = true;
        while (ls < n) {
            int le = TextUtils.indexOf(e, '\n', ls);
            if (le < 0) le = n;
            if (le > ls) {
                boolean box = NoteEdit.isBox(e.charAt(ls));
                if (box && le > ls + 1 && e.charAt(ls + 1) == ' ') {
                    boolean on = e.charAt(ls) == NotesActivity.DONE;
                    e.setSpan(new CheckSpan(on), ls, ls + 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    if (on && le > ls + 2) e.setSpan(new Dim(T.label2), ls + 2, le, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                } else if (first) {
                    e.setSpan(new TitleSize(), ls, le, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    e.setSpan(new TitleBold(), ls, le, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                first = false;
            }
            ls = le + 1;
        }
    }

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

    private void menu() {
        flush();
        final String[] acts = {note.pinned ? "Unpin Note" : "Pin Note", "Move to Folder", "Copy", "Share", "Delete"};
        String info = (stats[0] == 1 ? "1 word" : stats[0] + " words") + " \u00B7 "
                + (stats[1] == 1 ? "1 character" : stats[1] + " characters") + " \u00B7 Created "
                + DateFormat.getDateFormat(a).format(new Date(note.created));
        Sheet.actions(a, info, acts, 4, -1, k -> {
            if (k == 2) {
                ClipboardManager cm = (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText(note.title, edit.getText().toString()));
                return;
            }
            if (note.id == 0) {
                if (k == 4) a.onBackPressed();
                return;
            }
            switch (k) {
                case 0:
                    note.pinned = !note.pinned;
                    a.store.save(note);
                    break;
                case 1:
                    a.move(note, () -> {
                    });
                    break;
                case 3:
                    a.share(note);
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
