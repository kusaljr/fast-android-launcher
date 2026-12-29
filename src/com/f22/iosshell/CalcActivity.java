package com.f22.iosshell;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;

import java.util.ArrayList;

/**
 * Calculator. The keypad edits a token list, the Rust core (calc.rs) evaluates and formats it,
 * and this class only draws: black background, round keys that spring under the finger, a
 * scientific pad that folds out, and a history sheet.
 */
public final class CalcActivity extends AppAct {
    private CalcView view;

    @Override
    boolean forceDark() {
        return true;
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

final class CalcView extends View {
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
    private final RectF[] rects = new RectF[STD.length + SCI_KEYS.length];
    private final float[][] hl = new float[rects.length][];
    private final int[] ptr = new int[10];
    private final float[] sciP = Anim.make(0, 300, 0.86f);
    private final double[] out = new double[1];

    private final ArrayList<String> toks = new ArrayList<>();
    private boolean done, error, sci, deg = true, second, hasMem;
    private double ans, mem;
    private String primary = "0", secondary = "";
    final ArrayList<String[]> history = new ArrayList<>();

    private float dispBottom, downX, downY;
    private boolean dispDown, swiped;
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
        for (int i = 0; i < rects.length; i++) {
            rects[i] = new RectF();
            hl[i] = Anim.make(0, 520, 0.62f);
        }
        java.util.Arrays.fill(ptr, -1);
        sci = prefs.getBoolean("sci", false);
        deg = prefs.getBoolean("deg", true);
        Anim.snap(sciP, sci ? 1 : 0);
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
        prefs.edit().putBoolean("sci", sci).putBoolean("deg", deg).putString("hist", h.toString())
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
        primary = toks.isEmpty() ? "0" : show();
        secondary = "";
        if (toks.size() > 1 && Core.nativeCalc(expr(), deg ? 1 : 0, out) == 0) secondary = "= " + fmt(out[0], 12);
        invalidate();
    }

    private void equals() {
        if (toks.isEmpty() || done) return;
        int r = Core.nativeCalc(expr(), deg ? 1 : 0, out);
        secondary = show();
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
                sci = !sci;
                Anim.to(this, sciP, sci ? 1 : 0);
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
            case "2nd": second = !second; invalidate(); break;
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
            case "Rad": deg = !deg; refresh(); break;
            default: break;
        }
    }

    // ───────────────────────── drawing ─────────────────────────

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

    private void layout() {
        float d = U.d, w = getWidth(), h = getHeight(), p = U.clamp(sciP[0], 0, 1.05f);
        float mx = 16 * d, gap = 12 * d, kw = (w - 2 * mx - 3 * gap) / 4;
        float kh = kw + (Math.min(kw, 58 * d) - kw) * p, g2 = gap + (9 * d - gap) * p;
        float bottom = h - 14 * d, top = bottom - 5 * kh - 4 * g2;
        for (int i = 0; i < STD.length; i++) {
            float l = mx + (i % 4) * (kw + gap), t = top + (i / 4) * (kh + g2);
            rects[i].set(l, t, l + kw, t + kh);
        }
        float sg = 8 * d, sw = (w - 2 * mx - 5 * sg) / 6, sh = 40 * d, st = top - (5 * sh + 4 * sg + 10 * d) * p;
        for (int i = 0; i < SCI_KEYS.length; i++) {
            float l = mx + (i % 6) * (sw + sg), t = st + (i / 6) * (sh + sg);
            rects[STD.length + i].set(l, t, l + sw, t + sh);
        }
        dispBottom = (p > 0.02f ? st : top) - 8 * d;
    }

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

    @Override
    protected void onDraw(Canvas c) {
        final float d = U.d, w = getWidth(), p = U.clamp(sciP[0], 0, 1);
        layout();
        c.drawColor(0xFF000000);

        // Display: the running result / last expression above, the entry or answer below.
        float right = w - 22 * d, maxW = w - 44 * d;
        float size = 84;
        Ui.font(size, Ui.light, 0xFFFFFFFF, Paint.Align.RIGHT);
        float tw = Ui.tp.measureText(primary);
        if (tw > maxW) {
            size = Math.max(30, size * maxW / tw);
            Ui.tp.setTextSize(size * d);
        }
        float base = dispBottom - 10 * d;
        c.save();
        c.clipRect(22 * d, 0, w, dispBottom);
        c.drawText(primary, right, base, Ui.tp);
        Ui.font(24, U.regular, 0xFF8E8E93, Paint.Align.RIGHT);
        tw = Ui.tp.measureText(secondary);
        if (tw > maxW) Ui.tp.setTextSize(Math.max(13, 24 * maxW / tw) * d);
        c.drawText(secondary, right, base - (size + 16) * d, Ui.tp);
        c.restore();
        G.draw(c, G.LIST, 34 * d, 30 * d, 24 * d, 0xFFFF9F0A);
        if (p > 0.5f) {
            Ui.font(14, U.medium, U.alpha(0xFF8E8E93, (p - 0.5f) * 2));
            c.drawText(deg ? "Deg" : "Rad", 22 * d, dispBottom - 6 * d, Ui.tp);
            if (hasMem) c.drawText("M", 62 * d, dispBottom - 6 * d, Ui.tp);
        }

        for (int i = 0; i < rects.length; i++) {
            int kind = kind(i);
            if (kind == SCI && p < 0.02f) break;
            RectF r = rects[i];
            float a = hl[i][0], press = U.clamp(a, 0, 1), sc = 1 - 0.07f * a;
            String lab = label(i);
            boolean lit = kind == SCI && (lab.equals("2nd") && second);
            int bg, fg = 0xFFFFFFFF;
            switch (kind) {
                case UTIL: bg = Ui.mix(0xFFA5A5A5, 0xFFD9D9D9, press); fg = 0xFF000000; break;
                case OP: bg = Ui.mix(0xFFFF9F0A, 0xFFFCC78D, press); break;
                case SCI: bg = Ui.mix(lit ? 0xFF7F7F7F : 0xFF212121, 0xFF4D4D4D, press); break;
                default: bg = Ui.mix(0xFF333333, 0xFF737373, press); break;
            }
            float alpha = kind == SCI ? p : 1;
            c.save();
            c.scale(sc, sc, r.centerX(), r.centerY());
            Ui.fill.setColor(U.alpha(bg, alpha));
            float rad = Math.min(r.width(), r.height()) / 2;
            c.drawRoundRect(r, rad, rad, Ui.fill);
            fg = U.alpha(fg, alpha);
            float cx = r.centerX(), cy = r.centerY();
            if (lab.equals("mode")) G.draw(c, G.CALC, cx, cy, 30 * d, fg);
            else if (lab.equals("\u232B")) G.draw(c, G.BACKSPACE, cx, cy, 30 * d, fg);
            else keyText(c, lab, cx, cy, kind == SCI ? 17 : kind == DIGIT ? 36 : kind == OP ? 40 : 30, fg);
            c.restore();
        }
    }

    // ───────────────────────── touch ─────────────────────────

    private int hit(float x, float y) {
        int n = sciP[0] > 0.5f ? rects.length : STD.length;
        for (int i = 0; i < n; i++) {
            RectF r = rects[i];
            if (x >= r.left - 5 * U.d && x <= r.right + 5 * U.d && y >= r.top - 4 * U.d && y <= r.bottom + 4 * U.d) return i;
        }
        return -1;
    }

    private void release(int id, boolean fire, float x, float y) {
        if (id < 0 || id >= ptr.length || ptr[id] < 0) return;
        int k = ptr[id];
        ptr[id] = -1;
        Anim.to(this, hl[k], 0);
        if (k == 0) removeCallbacks(clearAll);
        if (fire && hit(x, y) == k) key(k < STD.length ? STD[k] : SCI_KEYS[k - STD.length]);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int act = e.getActionMasked(), idx = e.getActionIndex(), id = e.getPointerId(idx);
        float x = e.getX(idx), y = e.getY(idx);
        switch (act) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int k = hit(x, y);
                if (k >= 0 && id < ptr.length) {
                    ptr[id] = k;
                    hl[k][0] = Math.max(hl[k][0], 0.55f); // lights at once, then settles on the spring
                    Anim.to(this, hl[k], 1);
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    if (k == 0 && !done && !toks.isEmpty()) postDelayed(clearAll, 520);
                } else if (act == MotionEvent.ACTION_DOWN && y < dispBottom) {
                    dispDown = true;
                    swiped = false;
                    downX = x;
                    downY = y;
                    if (y > U.dp(60)) postDelayed(copyMenu, 480);
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE:
                if (dispDown && !swiped && Math.abs(e.getX() - downX) > U.dp(36)) {
                    // A sideways swipe over the display deletes the last digit.
                    swiped = true;
                    removeCallbacks(copyMenu);
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    backspace();
                }
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                release(id, true, x, y);
                return true;
            case MotionEvent.ACTION_UP:
                release(id, true, x, y);
                removeCallbacks(copyMenu);
                if (dispDown && !swiped && downY < U.dp(60) && downX < U.dp(70)) a.push(new CalcHistory(a, this), true);
                dispDown = false;
                return true;
            case MotionEvent.ACTION_CANCEL:
                for (int i = 0; i < ptr.length; i++) release(i, false, 0, 0);
                removeCallbacks(copyMenu);
                dispDown = false;
                return true;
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
