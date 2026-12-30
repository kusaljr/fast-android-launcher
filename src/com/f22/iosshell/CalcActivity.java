package com.f22.iosshell;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RenderNode;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Choreographer;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.widget.LinearLayout;

import java.util.ArrayList;

/**
 * Calculator. The keypad edits a token list, the Rust core (calc.rs) evaluates and formats it,
 * and this class only draws: on black, glass keys that swell under the finger, a drop of glass above them that
 * pours out into a tray of scientific ones (calcpad.rs), and a history sheet. It always opens folded in.
 */
public final class CalcActivity extends AppAct {
    private CalcView view;

    @Override
    boolean forceDark() {
        return true;
    }

    @Override
    boolean bleed() {
        return true;
    }

    @Override
    boolean onBack() {
        return stack.size() == 1 && view.fold();
    }

    @Override
    protected void onStop() {
        view.shut();
        super.onStop();
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        view = new CalcView(this);
        push(view, false);
    }

    @Override
    protected void onPause() {
        view.save();
        super.onPause();
    }
}

final class CalcView extends View implements Edge, Choreographer.FrameCallback {
    private static final int DIGIT = 0, UTIL = 1, OP = 2, SCI = 3;

    private static final String[] STD = {"AC", "\u00B1", "%", "\u00F7", "7", "8", "9", "\u00D7", "4", "5", "6", "\u2212",
            "1", "2", "3", "+", "mode", "0", ".", "="};
    private static final String[] SCI_KEYS = {"(", ")", "mc", "m+", "m-", "mr",
            "2nd", "x^2", "x^3", "x^y", "e^x", "10^x",
            "1/x", "\u221Ax", "^3|\u221Ax", "^y|\u221Ax", "ln", "log_10",
            "x!", "sin", "cos", "tan", "e", "EE",
            "Rand", "sinh", "cosh", "tanh", "\u03C0", "Rad"};

    private CalcActivity a;
    private final SharedPreferences prefs;
    private static final int TRAY = STD.length + SCI_KEYS.length;
    private final int[] ptr = new int[10];

    // the keys: see nativeCalcPad
    private final float[] o = new float[Core.CALC_HEAD + Core.CALC_KEYS * Core.CALC_PER];
    private int insetT, insetB;
    private boolean running;
    private long last;

    private final RenderNode panes = new RenderNode("panes");
    private float panesAt = -9;

    // The scientific keys at rest, in one picture: while the tray moves they only slide.
    private Bitmap sheet;
    private float sheetX, sheetY;
    private final Rect from = new Rect();
    private final RectF to = new RectF();
    private final Paint pic = new Paint(Paint.FILTER_BITMAP_FLAG);

    /** Size of the entry; how far a new digit still has to go; how far the answer has come to stand where the entry stood. */
    private final float[] fit = Anim.make(84, 420, 1), shift = Anim.make(0, 620, 0.9f), flip = Anim.make(1, 190, 0.86f),
            backP = Anim.make(0, 700, 0.5f);
    private String was = "", hint = "";
    private float wasSize;
    private final double[] out = new double[1];

    private final ArrayList<String> toks = new ArrayList<>();
    private boolean done, error, deg = true, second, hasMem;
    private double ans, mem;
    private String primary = "0", secondary = "";
    final ArrayList<String[]> history = new ArrayList<>();

    private float downX, downY;
    private boolean dispDown, swiped, dragging, onTray, onList;
    private VelocityTracker speed;
    private final Runnable clearAll = () -> {
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        allClear();
    };
    private final Runnable copyMenu = () -> {
        dispDown = false;
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        Sheet.actions(a, primary, new String[] {"Copy", "Paste"}, -1, -1, i -> {
            ClipboardManager cm = (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
            if (i == 0) {
                cm.setPrimaryClip(ClipData.newPlainText("Calculator", primary.replace(",", "")));
            } else if (cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0) {
                paste(String.valueOf(cm.getPrimaryClip().getItemAt(0).coerceToText(a)));
            }
        });
    };

    CalcView(CalcActivity a) {
        super(a);
        this.a = a;
        prefs = a.getSharedPreferences("calc", 0);
        java.util.Arrays.fill(ptr, -1);
        deg = prefs.getBoolean("deg", true);
        for (String l : prefs.getString("hist", "").split("\n")) {
            String[] f = l.split("\t");
            if (f.length == 3) history.add(f);
        }
        String t = prefs.getString("toks", "");
        if (!t.isEmpty()) toks.addAll(java.util.Arrays.asList(t.split("\t")));
        refresh();
    }

    void save() {
        StringBuilder h = new StringBuilder();
        for (String[] f : history) h.append(f[0]).append('\t').append(f[1]).append('\t').append(f[2]).append('\n');
        prefs.edit().remove("sci").putBoolean("deg", deg).putString("hist", h.toString())
                .putString("toks", done ? "" : TextUtils.join("\t", toks)).apply();
    }

    // ───────────────────────── expression model ─────────────────────────

    private static boolean isNum(String t) {
        char ch = t.charAt(0);
        return ch >= '0' && ch <= '9' || ch == '.';
    }

    private String last() {
        return toks.isEmpty() ? "" : toks.get(toks.size() - 1);
    }

    /** True when the expression so far ends in something that has a value. */
    private boolean valueEnd() {
        String l = last();
        return !l.isEmpty() && (isNum(l) || l.equals(")") || l.equals("!") || l.equals("%") || l.equals("pi") || l.equals("e"));
    }

    private static boolean isOp(String t) {
        return t.length() == 1 && "+-*/^".indexOf(t.charAt(0)) >= 0;
    }

    private String expr() {
        StringBuilder b = new StringBuilder();
        for (String t : toks) b.append(t);
        return b.toString();
    }

    private static final boolean SUP = Ui.tp.hasGlyph("\u207B");

    private static String group(String num) {
        int e = num.indexOf('E'), dot = num.indexOf('.');
        int end = dot >= 0 ? dot : e >= 0 ? e : num.length();
        if (end <= 3) return num;
        StringBuilder b = new StringBuilder(num);
        for (int i = end - 3; i > 0; i -= 3) b.insert(i, ',');
        return b.toString();
    }

    private String show() {
        StringBuilder b = new StringBuilder();
        for (String t : toks) {
            if (isNum(t)) {
                b.append(group(t));
                continue;
            }
            switch (t) {
                case "*": b.append('\u00D7'); break;
                case "/": b.append('\u00F7'); break;
                case "-": b.append('\u2212'); break;
                case "pi": b.append('\u03C0'); break;
                case "sqrt(": b.append("\u221A("); break;
                case "cbrt(": b.append("\u00B3\u221A("); break;
                case "lb(": b.append("log\u2082("); break;
                case "log(": b.append("log("); break;
                default:
                    if (t.length() > 4 && t.charAt(0) == 'a' && SUP) b.append(t, 1, t.length() - 1).append("\u207B\u00B9(");
                    else b.append(t);
            }
        }
        return b.toString();
    }

    private String fmt(double v, int sig) {
        return Core.nativeCalcFmt(v, sig, 1);
    }

    private void setValue(double v) {
        toks.clear();
        if (v < 0) toks.add("-");
        toks.add(Core.nativeCalcFmt(Math.abs(v), 15, 0));
    }

    /** Continue from the last answer when a result is on screen; a fresh start after an error. */
    private void resume(boolean keep) {
        if (!done) return;
        done = false;
        if (keep && !error) setValue(ans); else toks.clear();
        error = false;
    }

    private void refresh() {
        if (done) {
            invalidate();
            return;
        }
        String before = primary;
        primary = toks.isEmpty() ? "0" : show();
        secondary = "";
        if (toks.size() > 1 && Core.nativeCalc(expr(), deg ? 1 : 0, out) == 0) secondary = "= " + fmt(out[0], 12);
        Anim.snap(flip, 1);
        // What is typed comes in from the right and pushes the rest along; what is taken back goes there.
        if (getWidth() > 0 && !before.equals(primary)) {
            Ui.font(fit[0], Ui.light, 0);
            float by = Ui.tp.measureText(primary) - Ui.tp.measureText(before);
            Anim.snap(shift, U.clamp(shift[0] + by, -U.dp(60), U.dp(60)));
            Anim.to(this, shift, 0);
        }
        invalidate();
    }

    private void equals() {
        if (toks.isEmpty() || done) return;
        int r = Core.nativeCalc(expr(), deg ? 1 : 0, out);
        hint = secondary;
        wasSize = fit[0];
        was = "";
        secondary = show();
        Anim.snap(shift, 0);
        Anim.snap(flip, 0);
        Anim.to(this, flip, 1);
        done = true;
        error = r != 0;
        if (error) {
            primary = r == 2 ? "Undefined" : "Error";
        } else {
            ans = out[0];
            primary = fmt(ans, 12);
            history.add(0, new String[] {secondary, primary, Core.nativeCalcFmt(ans, 15, 0)});
            while (history.size() > 100) history.remove(history.size() - 1);
        }
        invalidate();
    }

    private void allClear() {
        toks.clear();
        done = error = false;
        refresh();
    }

    private void backspace() {
        if (done) {
            allClear();
            return;
        }
        if (toks.isEmpty()) return;
        String l = last();
        toks.remove(toks.size() - 1);
        if (isNum(l) && l.length() > 1) toks.add(l.substring(0, l.length() - 1));
        refresh();
    }

    private void digit(char ch) {
        resume(false);
        String l = last();
        if (!toks.isEmpty() && isNum(l)) {
            int digits = 0;
            for (int i = 0; i < l.length(); i++) if (Character.isDigit(l.charAt(i))) digits++;
            boolean exp = l.indexOf('E') >= 0;
            if (ch == '.') {
                if (l.indexOf('.') >= 0 || exp) return;
            } else if (digits >= 15) {
                return;
            }
            toks.set(toks.size() - 1, l.equals("0") && ch != '.' ? String.valueOf(ch) : l + ch);
        } else {
            toks.add(ch == '.' ? "0." : String.valueOf(ch));
        }
        refresh();
    }

    private void operator(String op) {
        resume(true);
        String l = last();
        if (toks.isEmpty()) {
            if (!op.equals("-")) toks.add("0");
            toks.add(op);
        } else if (isOp(l)) {
            boolean unary = toks.size() > 1 && isOp(toks.get(toks.size() - 2)) || toks.size() == 1;
            if (op.equals("-") && !l.equals("-") && !l.equals("+")) {
                toks.add(op); // 5 × −3
            } else if (unary && l.equals("-")) {
                if (!op.equals("-")) {
                    toks.remove(toks.size() - 1);
                    if (!toks.isEmpty()) toks.set(toks.size() - 1, op);
                }
            } else {
                toks.set(toks.size() - 1, op);
            }
        } else if (l.endsWith("(")) {
            if (op.equals("-")) toks.add(op);
        } else {
            toks.add(op);
        }
        refresh();
    }

    private void append(String... t) {
        resume(true);
        java.util.Collections.addAll(toks, t);
        refresh();
    }

    /** A function key: wraps the answer on screen and evaluates, or opens the call while typing. */
    private void function(String f) {
        if (done && !error) {
            double v = ans;
            done = false;
            toks.clear();
            toks.add(f);
            if (v < 0) toks.add("-");
            toks.add(Core.nativeCalcFmt(Math.abs(v), 15, 0));
            toks.add(")");
            refresh();
            equals();
            return;
        }
        resume(false);
        toks.add(f);
        refresh();
    }

    private void negate() {
        if (done) {
            if (error) return;
            double v = -ans;
            done = false;
            setValue(v);
            refresh();
            return;
        }
        String l = last();
        if (!toks.isEmpty() && isNum(l)) {
            int e = l.indexOf('E');
            if (e >= 0) {
                String m = l.substring(0, e + 1), x = l.substring(e + 1);
                toks.set(toks.size() - 1, m + (x.startsWith("-") ? x.substring(1) : "-" + x));
            } else {
                int at = toks.size() - 1;
                boolean neg = at > 0 && toks.get(at - 1).equals("-")
                        && (at == 1 || isOp(toks.get(at - 2)) || toks.get(at - 2).endsWith("("));
                if (neg) toks.remove(at - 1); else toks.add(at, "-");
            }
        } else if (l.equals("-") && (toks.size() == 1 || isOp(toks.get(toks.size() - 2)) || toks.get(toks.size() - 2).endsWith("("))) {
            toks.remove(toks.size() - 1);
        } else if (!valueEnd()) {
            toks.add("-");
        }
        refresh();
    }

    private double current() {
        if (done) return error ? 0 : ans;
        return !toks.isEmpty() && Core.nativeCalc(expr(), deg ? 1 : 0, out) == 0 ? out[0] : 0;
    }

    private void number(double v) {
        resume(false);
        if (valueEnd()) toks.add("*");
        if (v < 0) toks.add("-");
        toks.add(Core.nativeCalcFmt(Math.abs(v), 15, 0));
        refresh();
    }

    private void paste(String s) {
        s = s.trim().replace(",", "").replace('\u2212', '-');
        try {
            number(Double.parseDouble(s));
        } catch (NumberFormatException ignored) {
        }
    }

    /** Loads a history entry: its result becomes the current value. */
    void recall(String[] h) {
        try {
            ans = Double.parseDouble(h[2].replace("E", "e"));
        } catch (NumberFormatException e) {
            return;
        }
        done = true;
        error = false;
        secondary = h[0];
        primary = h[1];
        invalidate();
    }

    private void key(String k) {
        if (k.length() == 1 && (Character.isDigit(k.charAt(0)) || k.charAt(0) == '.')) {
            digit(k.charAt(0));
            return;
        }
        String inv = second ? "a" : "";
        switch (k) {
            case "AC": if (done || toks.isEmpty()) allClear(); else backspace(); break;
            case "\u00B1": negate(); break;
            case "%": if (done || valueEnd()) append("%"); break;
            case "\u00F7": operator("/"); break;
            case "\u00D7": operator("*"); break;
            case "\u2212": operator("-"); break;
            case "+": operator("+"); break;
            case "=": equals(); break;
            case "mode":
                fold(o[5] < 0.5f);
                break;
            case "(": resume(false); toks.add("("); refresh(); break;
            case ")": {
                int open = 0;
                for (String t : toks) open += t.endsWith("(") ? 1 : t.equals(")") ? -1 : 0;
                if (!done && open > 0 && valueEnd()) append(")");
                break;
            }
            case "mc": hasMem = false; mem = 0; invalidate(); break;
            case "m+": mem += current(); hasMem = true; invalidate(); break;
            case "m-": mem -= current(); hasMem = true; invalidate(); break;
            case "mr": if (hasMem) number(mem); break;
            case "2nd": second = !second; sheet = null; invalidate(); break;
            case "x^2": if (done || valueEnd()) append("^", "2"); break;
            case "x^3": if (done || valueEnd()) append("^", "3"); break;
            case "x^y": if (done || valueEnd()) append("^"); break;
            case "e^x": resume(false); if (valueEnd()) toks.add("*"); append(second ? "2" : "e", "^", "("); break;
            case "10^x": resume(false); if (valueEnd()) toks.add("*"); append("10", "^", "("); break;
            case "1/x":
                if (done && !error) {
                    double v = ans;
                    done = false;
                    toks.clear();
                    java.util.Collections.addAll(toks, "1", "/", "(");
                    if (v < 0) toks.add("-");
                    toks.add(Core.nativeCalcFmt(Math.abs(v), 15, 0));
                    toks.add(")");
                    refresh();
                    equals();
                } else if (valueEnd()) {
                    append("^", "(", "-", "1", ")");
                }
                break;
            case "\u221Ax": function("sqrt("); break;
            case "^3|\u221Ax": function("cbrt("); break;
            case "^y|\u221Ax": if (done || valueEnd()) append("^", "(", "1", "/"); break;
            case "ln": function(second ? "lb(" : "ln("); break;
            case "log_10": function("log("); break;
            case "x!": if (done || valueEnd()) append("!"); break;
            case "sin": case "cos": case "tan": case "sinh": case "cosh": case "tanh":
                function(inv + k + "(");
                break;
            case "e": resume(false); toks.add("e"); refresh(); break;
            case "\u03C0": resume(false); toks.add("pi"); refresh(); break;
            case "EE": {
                String l = last();
                if (!done && !toks.isEmpty() && isNum(l) && l.indexOf('E') < 0 && !l.endsWith(".")) {
                    toks.set(toks.size() - 1, l + "E");
                    refresh();
                }
                break;
            }
            case "Rand": number(Math.round(Math.random() * 1e12) / 1e12); break;
            case "Rad": deg = !deg; sheet = null; refresh(); break;
            default: break;
        }
    }

    private String label(int i) {
        if (i < STD.length) {
            if (i == 0) return done || toks.isEmpty() ? "AC" : "\u232B";
            return STD[i];
        }
        String k = SCI_KEYS[i - STD.length];
        if (k.equals("Rad")) return deg ? "Rad" : "Deg";
        if (second) {
            switch (k) {
                case "sin": case "cos": case "tan": case "sinh": case "cosh": case "tanh": return k + "^-1";
                case "e^x": return "2^x";
                case "ln": return "log_2";
                default: break;
            }
        }
        return k;
    }

    private int kind(int i) {
        if (i >= STD.length) return SCI;
        if (i % 4 == 3) return OP;
        return i < 3 ? UTIL : DIGIT;
    }

    // ───────────────────────── the tray ─────────────────────────

    @Override
    public void edges(int top, int bottom, int ime) {
        insetT = top;
        insetB = bottom;
        lay();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        lay();
    }

    private void lay() {
        if (getWidth() == 0) return;
        o[0] = insetT + U.dp(130);
        pad(0, getWidth(), getHeight() - insetB - U.dp(14));
        panesAt = -9;
        sheet = null;
        invalidate();
    }

    private int pad(int op, float x, float y) {
        int r = Core.nativeCalcPad(op, x, y, U.d, o);
        if (op != 0 && op != 7) run();
        return r;
    }

    private void fold(boolean out) {
        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
        pad(6, out ? 1 : 0, 0);
    }

    /** Back: folds the tray in, if it is out. */
    boolean fold() {
        if (o[5] < 0.5f) return false;
        fold(false);
        return true;
    }

    /** Out of sight: next time it begins with the plain keys. */
    void shut() {
        Core.nativeCalcPad(6, 0, 1, U.d, o);
        invalidate();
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
        running = Core.nativeCalcPad(5, dt, 0, U.d, o) != 0;
        invalidate();
        if (running) Choreographer.getInstance().postFrameCallback(this);
    }

    // ───────────────────────── drawing ─────────────────────────

    /** Draws a key label; `^` raises and `_` lowers what follows, `|` returns to the baseline. */
    private void keyText(Canvas c, String s, float cx, float cy, float size, int color) {
        if (s.indexOf('^') < 0 && s.indexOf('_') < 0) {
            Ui.font(size, U.regular, color, Paint.Align.CENTER);
            c.drawText(s, cx, cy + size * U.d * 0.35f, Ui.tp);
            return;
        }
        float small = size * 0.62f, total = 0;
        for (int pass = 0; pass < 2; pass++) {
            float x = cx - total / 2;
            int mode = 0, from = 0;
            for (int i = 0; i <= s.length(); i++) {
                char ch = i < s.length() ? s.charAt(i) : '|';
                if (ch != '^' && ch != '_' && ch != '|') continue;
                if (i > from) {
                    Ui.font(mode == 0 ? size : small, U.regular, color);
                    float tw = Ui.tp.measureText(s, from, i);
                    if (pass == 1) {
                        float y = cy + size * U.d * 0.35f + (mode == 1 ? -size * 0.42f : mode == 2 ? size * 0.16f : 0) * U.d;
                        c.drawText(s, from, i, x, y, Ui.tp);
                    }
                    x += tw;
                    if (pass == 0) total += tw;
                }
                mode = ch == '^' ? 1 : ch == '_' ? 2 : 0;
                from = i + 1;
            }
        }
    }

    private static int at(int key) {
        return Core.CALC_HEAD + key * Core.CALC_PER;
    }

    private static int fill(int kind) {
        return kind == OP ? 0xFFFF9F0A : kind == UTIL ? 0xFF5C5C61 : 0xFF2A2A2D;
    }

    /** A key: Apple's greys and orange, with light along its edge; pressed, it is lit from inside. */
    private static void glass(Canvas c, float cx, float cy, float hw, float hh, float r, int fill, float light) {
        Liquid.plain(c, cx - hw, cy - hh, cx + hw, cy + hh, r, Ui.mix(fill, 0xFFFFFFFF, 0.30f * light), 0.42f + 0.4f * light);
    }

    private void pane(Canvas c, int i, float light) {
        int k = at(i);
        glass(c, o[k], o[k + 1], o[k + 2], o[k + 3], Math.min(o[k + 2], o[k + 3]), fill(kind(i)), light);
    }

    private void tray(Canvas c) {
        glass(c, (o[0] + o[2]) / 2, (o[1] + o[3]) / 2, (o[2] - o[0]) / 2, (o[3] - o[1]) / 2, o[4], 0xFF19191B, 0);
    }

    /** One scientific key, flat on the tray's glass. */
    private void sci(Canvas c, int i, float cx, float cy, float hw, float hh, float light, float al) {
        String lab = label(i);
        boolean lit = lab.equals("2nd") && second;
        Ui.fill.setColor(U.alpha(0xFFFFFFFF, al * (lit ? 0.88f : 0.11f + 0.28f * light)));
        c.drawRoundRect(cx - hw, cy - hh, cx + hw, cy + hh, hh, hh, Ui.fill);
        keyText(c, lab, cx, cy, 16.5f * (1 + 0.1f * light), U.alpha(lit ? 0xFF1C1C1E : 0xFFFFFFFF, al));
    }

    /** All of them, from the picture where nobody is touching them. */
    private void sciKeys(Canvas c) {
        int a = at(STD.length), z = at(TRAY - 1);
        if (o[z + 5] < 0.02f && o[at(TRAY - 3) + 5] < 0.02f) return;
        float d = U.d;
        // Sizes at rest do not depend on how far out the tray is, only on how much of a key is there.
        float hw = 0, hh = 0;
        for (int i = STD.length; i < TRAY; i++) {
            int k = at(i);
            if (o[k + 5] > 0.99f && o[k + 4] < 0.01f) {
                hw = o[k + 2];
                hh = o[k + 3];
                break;
            }
        }
        if (sheet == null && hw > 0) {
            sheetX = o[a] - hw;
            sheetY = o[a + 1] - hh;
            sheet = Bitmap.createBitmap((int) Math.ceil(o[z] + hw - sheetX) + 1, (int) Math.ceil(o[z + 1] + hh - sheetY) + 1, Bitmap.Config.ARGB_8888);
            Canvas s = new Canvas(sheet);
            for (int i = STD.length; i < TRAY; i++) sci(s, i, o[at(i)] - sheetX, o[at(i) + 1] - sheetY, hw, hh, 0, 1);
            sheet.prepareToDraw();
        }
        for (int i = STD.length; i < TRAY; i++) {
            int k = at(i);
            float cx = o[k], cy = o[k + 1], w = o[k + 2], h = o[k + 3], al = o[k + 5];
            if (al < 0.02f) continue;
            if (sheet == null || o[k + 4] > 0.01f) {
                sci(c, i, cx, cy, w, h, o[k + 4], al);
                continue;
            }
            float px = cx - o[a], py = cy - o[a + 1], gx = (o[at(STD.length + 1)] - o[a]) / 2, gy = (o[at(STD.length + 6) + 1] - o[a + 1]) / 2;
            // Its cell in the picture, edges halfway to the next key, so that nothing of a neighbour comes along.
            float mx = o[a] - sheetX + px, my = (sheet.getHeight() - 1) / 2f + py - 4 * gy, s = 0.5f + 0.5f * al;
            from.set(Math.max(0, Math.round(mx - gx)), Math.max(0, Math.round(my - gy)),
                    Math.min(sheet.getWidth(), Math.round(mx + gx)), Math.min(sheet.getHeight(), Math.round(my + gy)));
            to.set(cx + (from.left - mx) * s, cy + (from.top - my) * s, cx + (from.right - mx) * s, cy + (from.bottom - my) * s);
            pic.setAlpha(Math.round(255 * al));
            c.drawBitmap(sheet, from, to, pic);
        }
    }

    /** The glass of everything, kept as it is while nothing changes its shape. */
    private void panes(Canvas c) {
        boolean keep = c.isHardwareAccelerated();
        if (keep && panesAt == o[5] && panes.hasDisplayList()) {
            c.drawRenderNode(panes);
            return;
        }
        boolean still = keep && !running;
        Canvas k = c;
        if (still) {
            panes.setPosition(0, 0, getWidth(), getHeight());
            k = panes.beginRecording();
        }
        tray(k);
        for (int i = 0; i < STD.length; i++) pane(k, i, 0);
        if (still) {
            panes.endRecording();
            panesAt = o[5];
            c.drawRenderNode(panes);
        } else {
            panesAt = -9;
        }
    }

    /** One line of the display on its way from one place, size and shade to another. */
    private void line(Canvas c, String s, float right, float y0, float y1, float s0, float s1, float a0, float a1, float t, boolean big) {
        if (s.isEmpty()) return;
        Ui.font(s0 + (s1 - s0) * t, big ? Ui.light : U.regular, U.alpha(0xFFFFFFFF, U.clamp(a0 + (a1 - a0) * t, 0, 1)), Paint.Align.RIGHT);
        c.drawText(s, right, y0 + (y1 - y0) * t, Ui.tp);
    }

    private float fitted(String s, float size, float least, android.graphics.Typeface f, float max) {
        Ui.font(size, f, 0);
        float tw = Ui.tp.measureText(s);
        return tw > max ? Math.max(least, size * max / tw) : size;
    }

    @Override
    protected void onDraw(Canvas c) {
        final float d = U.d, w = getWidth(), e = U.clamp(o[5], 0, 1);
        c.drawColor(0xFF000000);
        if (o[2] <= o[0]) return;

        // Display: the running result / last expression above, the entry or answer below.
        float right = w - 24 * d, max = w - 48 * d, floor = o[6] - 8 * d;
        float big = fitted(primary, 88 - 24 * e, 30, Ui.light, max), small = fitted(secondary, 24, 13, U.regular, max);
        if (fit[2] != big) {
            if (was.isEmpty() || running && o[5] != Math.round(o[5])) Anim.snap(fit, big);
            else Anim.to(this, fit, big);
        }
        was = primary;
        float up = floor - (fit[0] + 14) * d, t = flip[0];
        c.save();
        c.clipRect(24 * d, 0, w, o[6] + 6 * d);
        if (t < 0.999f) {
            // "=": what was typed goes up to where the hint was, and the answer rises from below into its place.
            line(c, hint, right, up, up, small, small, 0.55f, -1.6f, t, false);
            line(c, secondary, right, floor, up, wasSize, small, 1, 0.55f, U.clamp(t * 1.25f, 0, 1), t < 0.5f);
            line(c, primary, right, floor + 74 * d, floor, fit[0] * 0.7f, fit[0], -0.5f, 1, t, true);
        } else {
            line(c, secondary, right, floor, up, big, small, 1, 0.55f, 1, false);
            line(c, primary, right + shift[0], up, floor, small, fit[0], 0.55f, 1, 1, true);
        }
        c.restore();

        float hx = 37 * d, hy = insetT + 25 * d, hr = 21 * d * (1 + 0.12f * backP[0]);
        glass(c, hx, hy, hr, hr, hr, 0xFF2A2A2D, backP[0]);
        G.draw(c, G.LIST, hx, hy, 21 * d, 0xFFFFFFFF);
        if (e > 0.5f || hasMem) {
            Ui.font(14, U.semi, U.alpha(0xFFFFFFFF, 0.6f * Math.max(hasMem ? 1 : 0, (e - 0.5f) * 2)));
            String s = e > 0.5f ? (deg ? "Deg" : "Rad") + (hasMem ? "  \u00B7  M" : "") : "M";
            c.drawText(s, 68 * d, hy + 5 * d, Ui.tp);
        }

        panes(c);
        // The mark on the drop, and the grip it turns into.
        float mid = w / 2, mark = 1 - U.clamp(e * 5, 0, 1), grip = U.clamp(e * 2 - 0.4f, 0, 1);
        if (mark > 0) {
            Ui.font(13, U.semi, U.alpha(0xFFFFFFFF, 0.9f * mark), Paint.Align.CENTER);
            c.drawText("f(x)", mid, (o[1] + o[3]) / 2 + 4.6f * d, Ui.tp);
        }
        if (grip > 0) {
            Ui.fill.setColor(U.alpha(0xFFFFFFFF, 0.42f * grip));
            c.drawRoundRect(mid - 18 * d, o[1] + 7 * d, mid + 18 * d, o[1] + 11 * d, 2 * d, 2 * d, Ui.fill);
        }
        sciKeys(c);
        for (int i = 0; i < STD.length; i++) {
            int k = at(i), kind = kind(i);
            float cx = o[k], cy = o[k + 1], light = o[k + 4], s = 1 + 0.07f * light;
            if (light > 0.01f) pane(c, i, light);
            String lab = label(i);
            if (i == 16) G.draw(c, G.CALC, cx, cy, 28 * d * s, e > 0.5f ? 0xFFFF9F0A : 0xFFFFFFFF);
            else if (lab.equals("\u232B")) G.draw(c, G.BACKSPACE, cx, cy, 30 * d * s, 0xFFFFFFFF);
            else keyText(c, lab, cx, cy, (kind == DIGIT ? 36 : kind == OP ? 40 : 30) * s, 0xFFFFFFFF);
        }
    }

    // ───────────────────────── touch ─────────────────────────

    private int hit(float x, float y) {
        return Core.nativeCalcPad(7, x, y, U.d, o) - 1;
    }

    private void release(int id, boolean fire, float x, float y) {
        if (id < 0 || id >= ptr.length || ptr[id] < 0) return;
        int k = ptr[id];
        ptr[id] = -1;
        pad(2, k, 0);
        if (k == 0) removeCallbacks(clearAll);
        if (fire && hit(x, y) == k) key(k < STD.length ? STD[k] : SCI_KEYS[k - STD.length]);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int act = e.getActionMasked(), idx = e.getActionIndex(), id = e.getPointerId(idx);
        float x = e.getX(idx), y = e.getY(idx);
        if (speed != null) speed.addMovement(e);
        switch (act) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                if (dragging) return true;
                int k = hit(x, y);
                if (act == MotionEvent.ACTION_DOWN) {
                    downX = x;
                    downY = y;
                    swiped = false;
                    onTray = k >= STD.length; // the tray, or a key on it: may turn out to be a pull
                    onList = k < 0 && y < insetT + U.dp(54) && x < U.dp(68);
                    dispDown = k < 0 && !onList && y < o[1];
                    if (speed == null) speed = VelocityTracker.obtain(); else speed.clear();
                    speed.addMovement(e);
                    if (onList) Anim.to(this, backP, 1);
                    if (dispDown) postDelayed(copyMenu, 480);
                }
                if (k >= 0 && k < TRAY && id < ptr.length) {
                    ptr[id] = k;
                    pad(1, k, 0);
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    if (k == 0 && !done && !toks.isEmpty()) postDelayed(clearAll, 520);
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                float dx = e.getX() - downX, dy = e.getY() - downY;
                if (dragging) {
                    pad(3, 0, dy);
                } else if ((onTray || dispDown) && !swiped && Math.abs(dy) > U.dp(9) && Math.abs(dy) > Math.abs(dx) * 1.3f) {
                    // Pulled: whatever key was under the finger is not meant.
                    dragging = true;
                    dispDown = false;
                    removeCallbacks(copyMenu);
                    for (int i = 0; i < ptr.length; i++) release(i, false, 0, 0);
                    downY = e.getY();
                    pad(3, 0, 0);
                } else if (dispDown && !swiped && Math.abs(dx) > U.dp(36)) {
                    // A sideways swipe over the display deletes the last digit.
                    swiped = true;
                    removeCallbacks(copyMenu);
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    backspace();
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP:
                release(id, true, x, y);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                boolean up = act == MotionEvent.ACTION_UP;
                removeCallbacks(copyMenu);
                if (dragging) {
                    speed.computeCurrentVelocity(1000);
                    pad(4, 0, up ? speed.getYVelocity() : 0);
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                } else if (up && onTray && hit(x, y) == TRAY && hit(downX, downY) == TRAY) {
                    fold(o[5] < 0.5f);
                }
                if (up) release(id, true, x, y);
                for (int i = 0; i < ptr.length; i++) release(i, false, 0, 0);
                if (onList) {
                    Anim.to(this, backP, 0);
                    if (up && Math.abs(x - downX) < U.dp(30) && Math.abs(y - downY) < U.dp(30)) a.push(new CalcHistory(a, this), true);
                }
                dispDown = dragging = onTray = onList = false;
                return true;
            }
            default:
                return true;
        }
    }
}

/** The history sheet: every "=" with its expression; tap to reuse the result. */
final class CalcHistory extends LinearLayout {
    CalcHistory(final CalcActivity a, final CalcView calc) {
        super(a);
        setOrientation(VERTICAL);
        setBackgroundColor(0xFF1C1C1E);
        final Bar bar = new Bar(a, 0xFFFF9F0A).title("History");
        final ListV[] list = new ListV[1];
        final Cells rows = new Cells() {
            @Override
            int count() {
                return Math.max(1, calc.history.size());
            }

            @Override
            int height(int i) {
                return calc.history.isEmpty() ? U.dp(200) : U.dp(70);
            }

            @Override
            float sep(int i) {
                return U.dp(20);
            }

            @Override
            boolean pressable(int i) {
                return !calc.history.isEmpty();
            }

            @Override
            void draw(Canvas c, int i, float w, float h) {
                if (calc.history.isEmpty()) {
                    Ui.font(20, U.semi, T.label2, Paint.Align.CENTER);
                    c.drawText("No History", w / 2, h / 2, Ui.tp);
                    return;
                }
                String[] e = calc.history.get(i);
                Ui.font(15, U.regular, T.label2);
                Ui.text(c, e[0], 20 * U.d, 27 * U.d, w - 40 * U.d);
                Ui.font(24, U.regular, T.label);
                Ui.text(c, e[1], 20 * U.d, 56 * U.d, w - 40 * U.d);
            }

            @Override
            void tap(int i, float x, float y) {
                if (calc.history.isEmpty()) return;
                calc.recall(calc.history.get(i));
                a.pop();
            }

            @Override
            String[] actions(int i) {
                return calc.history.isEmpty() ? null : new String[] {"Delete"};
            }

            @Override
            void action(int i, int k) {
                calc.history.remove(i);
                list[0].reload();
            }
        };
        list[0] = new ListV(a, rows);
        bar.left(G.NONE, "Clear", () -> {
            if (calc.history.isEmpty()) return;
            Sheet.actions(a, "All calculations will be removed.", new String[] {"Clear History"}, 0, -1, i -> {
                calc.history.clear();
                list[0].reload();
            });
        });
        bar.add(G.NONE, "Done", a::pop).bold = true;
        addView(bar, new LayoutParams(-1, -2));
        addView(list[0], new LayoutParams(-1, 0, 1));
    }
}
