package com.f22.iosshell;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RenderNode;
import android.graphics.Rect;
import android.view.Choreographer;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;

import java.util.Collections;

/** What a {@link ListV} shows. Cells are drawn, not inflated: there is no view per row. */
abstract class Cells {
    abstract int count();

    int height(int i) {
        return U.dp(44);
    }

    /** Draws row i in a w x h box at the origin. */
    abstract void draw(Canvas c, int i, float w, float h);

    void tap(int i, float x, float y) {
    }

    boolean hold(int i, float x, float y) {
        return false;
    }

    /** Whether the row belongs to an inset rounded group. Adjacent grouped rows share one card. */
    boolean card(int i) {
        return false;
    }

    /** Left inset of the hairline under the row, or -1 for none. */
    float sep(int i) {
        return -1;
    }

    boolean pressable(int i) {
        return true;
    }

    /** Section header that stays pinned to the top while its section scrolls. Must draw opaque. */
    boolean sticky(int i) {
        return false;
    }

    /** Whether the row moves by itself, so that no picture of it can be kept (see ListV.still). */
    boolean live(int i) {
        return false;
    }

    /** Trailing swipe actions, left to right. A full swipe fires the last one. */
    String[] actions(int i) {
        return null;
    }

    int actionColor(int i, int k) {
        return T.red;
    }

    /** A glyph for a swipe action: such actions are round buttons beside the row, rather than blocks of colour. */
    int actionGlyph(int i, int k) {
        return G.NONE;
    }

    void action(int i, int k) {
    }
}

/**
 * A UITableView-like list: momentum and the rubber-band edges come from the Rust scroll
 * integrator, rows are drawn straight onto the canvas, and only the visible ones are touched.
 * Supports inset groups, sticky section headers, trailing swipe actions, long press and an A-Z
 * index rail.
 */
final class ListV extends View implements Choreographer.FrameCallback {
    private Cells rows;
    private int[] off = new int[1];
    /** Rows that pin to the top, ascending. */
    private int[] stick = new int[0];
    private int nStick;
    private int n, total;
    /** {scroll position, velocity} in pixels, stepped by Core.nativeScrollStep. */
    private final float[] st = new float[2];
    private boolean animating;
    private long last;
    int padTop, padBottom;
    /** Colours other than the theme's, for a list on glass; 0: the theme's. */
    int cardFill, sepFill, pressFill;
    /** Corner radius of a group, in dp. */
    float round = 20;
    /** Rows light up in a rounded pane when pressed, rather than from edge to edge. */
    boolean soft;
    Runnable onScroll;

    /** A-Z rail: letters and the row each one jumps to. */
    String index;
    int[] indexRow;
    private boolean scrubbing;
    private int scrubAt = -1;
    private float scrubY;

    private final int slop;
    private final float maxFling;
    private VelocityTracker vt;
    private float downX, downY, lastY, raw;
    private int downRow = -1, pressed = -1;
    private boolean dragging, moved, held;

    // Swipe actions.
    private int swRow = -1;
    private final float[] sw = Anim.make(0, 420, 1);
    private boolean swiping;
    private float swStart;
    private String[] swActs;
    /** The revealed button under the finger, or -1. */
    private int actDown = -1;
    private boolean fullArmed;
    /** This touch only stops a fling or closes an open row: it must not select anything. */
    private boolean swallow;
    /** Velocity of the fling this touch caught, so that repeated flicks build up speed. */
    private float carry;

    private final Runnable press = () -> {
        if (downRow >= 0 && !moved && rows.pressable(downRow)) {
            pressed = downRow;
            invalidate();
        }
    };

    private final Runnable longPress = () -> {
        if (downRow < 0 || moved) return;
        if (rows.hold(downRow, downX - left(downRow), downY - top(downRow))) {
            held = true;
            pressed = -1;
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            invalidate();
        }
    };

    ListV(Context c, Cells rows) {
        super(c);
        this.rows = rows;
        ViewConfiguration vc = ViewConfiguration.get(c);
        slop = vc.getScaledTouchSlop();
        maxFling = vc.getScaledMaximumFlingVelocity();
        reload();
    }

    /** The rows changed: re-measure, keep the scroll position where possible. */
    void reload() {
        forget();
        n = rows.count();
        if (off.length < n + 1) off = new int[n + 16];
        if (stick.length < n) stick = new int[n + 16];
        nStick = 0;
        int y = 0;
        for (int i = 0; i < n; i++) {
            off[i] = y;
            y += rows.height(i);
            if (rows.sticky(i)) stick[nStick++] = i;
        }
        off[n] = y;
        total = y;
        closeSwipe(false);
        pressed = -1;
        if (!dragging && !animating) st[0] = U.clamp(st[0], 0, max());
        invalidate();
    }

    /** What the rows show has changed, but not how many there are or how tall. */
    void redraw() {
        forget();
        invalidate();
    }

    /** Draws the rows between two heights once more, for the glass that stands over them. */
    void behind(Canvas c, float from, float to) {
        for (int i = Math.max(0, rowAt(Math.max(0, from))); i < n; i++) {
            float y = top(i), rh = off[i + 1] - off[i];
            if (y > to) break;
            if (y + rh < from) continue;
            boolean card = rows.card(i);
            float l = card ? 16 * U.d : 0, rw = getWidth() - 2 * l;
            c.save();
            c.translate(l, y);
            if (still && !rows.live(i) && rw >= 1 && rh >= 1) {
                kept(c, i, rw, rh, card, card && (i == 0 || !rows.card(i - 1)), card && (i == n - 1 || !rows.card(i + 1)));
            } else {
                if (card) {
                    Ui.fill.setColor(card());
                    c.drawRect(0, 0, rw, rh, Ui.fill);
                }
                rows.draw(c, i, rw, rh);
            }
            c.restore();
        }
    }

    private int card() {
        return cardFill != 0 ? cardFill : T.card;
    }

    private int line() {
        return sepFill != 0 ? sepFill : T.sep;
    }

    float scroll() {
        return st[0];
    }

    void scrollToRow(int i, boolean animate) {
        if (i < 0 || i >= n) return;
        float y = U.clamp(off[i], 0, max());
        st[0] = y;
        st[1] = 0;
        animating = false;
        invalidate();
        if (onScroll != null) onScroll.run();
    }

    void toTop() {
        st[0] = st[1] = 0;
        invalidate();
        if (onScroll != null) onScroll.run();
    }

    private float max() {
        return Math.max(0, total + padTop + padBottom - getHeight());
    }

    private float left(int i) {
        return rows.card(i) ? U.dp(16) : 0;
    }

    private float top(int i) {
        return off[i] + padTop - st[0];
    }

    /** Where row i is drawn, in this view. */
    float rowTop(int i) {
        return top(i);
    }

    private int rowAt(float y) {
        float cy = y + st[0] - padTop;
        if (cy < 0 || cy >= total) return -1;
        int lo = 0, hi = n - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (off[mid] <= cy) lo = mid; else hi = mid - 1;
        }
        return lo;
    }

    /** Index into {@link #stick} of the header pinned right now, or -1. */
    private int pinned() {
        int lo = 0, hi = nStick - 1, found = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (top(stick[mid]) < padTop) {
                found = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return found;
    }

    /** Where pinned header p is drawn: at the top, pushed up by the next one as it arrives. */
    private float pinY(int p) {
        int i = stick[p];
        float h = off[i + 1] - off[i];
        return p + 1 < nStick ? Math.min(padTop, top(stick[p + 1]) - h) : padTop;
    }

    /** The row a touch at y lands on: the pinned header covers whatever is under it. */
    private int hitRow(float y) {
        int p = pinned();
        if (p >= 0) {
            int i = stick[p];
            float t = pinY(p);
            if (y >= t && y < t + off[i + 1] - off[i]) return i;
        }
        return rowAt(y);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        if (!dragging) st[0] = U.clamp(st[0], 0, max());
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        // Keep the system's edge-back gesture off the index rail (it honours at most 200dp).
        int w = r - l, h = b - t, half = Math.min(U.dp(100), h / 2);
        setSystemGestureExclusionRects(index == null ? Collections.<Rect>emptyList()
                : Collections.singletonList(new Rect(w - U.dp(30), h / 2 - half, w, h / 2 + half)));
    }

    @Override
    protected void onDraw(Canvas c) {
        final float d = U.d, w = getWidth(), h = getHeight(), hair = Math.max(1, d / 2);
        if (swRow >= 0 && !swiping && sw[0] == 0 && sw[2] == 0) {
            swRow = -1;
            swActs = null;
        }
        int first = Math.max(0, rowAt(Math.max(0, padTop - st[0])));
        if (st[0] < 0) first = 0;
        for (int i = first; i < n; i++) {
            float y = top(i), rh = off[i + 1] - off[i];
            if (y > h) break;
            if (y + rh < 0) continue;
            boolean card = rows.card(i);
            float l = card ? 16 * d : 0, rw = w - 2 * l;
            boolean head = card && (i == 0 || !rows.card(i - 1)), tail = card && (i == n - 1 || !rows.card(i + 1));
            float sx = i == swRow ? sw[0] : 0;
            c.save();
            c.translate(l, y);
            if (still && i != pressed && i != swRow && !rows.live(i) && c.isHardwareAccelerated() && rw >= 1 && rh >= 1) {
                kept(c, i, rw, rh, card, head, tail);
                c.restore();
                continue;
            }
            if (card) {
                Ui.fill.setColor(i == pressed ? pressFill != 0 ? pressFill : T.press : card());
                c.drawPath(Ui.group(0, 0, rw, rh, round * d, head, tail), Ui.fill);
            } else if (i == pressed && soft) {
                Ui.fill.setColor(T.fill);
                c.drawRoundRect(6 * d, d, rw - 6 * d, rh - d, 22 * d, 22 * d, Ui.fill);
            } else if (i == pressed) {
                Ui.fill.setColor(T.dark ? 0xFF1C1C1E : 0xFFE5E5EA);
                c.drawRect(0, 0, rw, rh, Ui.fill);
            }
            if (sx != 0 && swActs != null && rows.actionGlyph(i, 0) != G.NONE) {
                // The row comes loose from its group, and the buttons stand on the page beside it.
                if (card) {
                    Ui.fill.setColor(T.group);
                    c.drawRect(0, 0, rw, rh, Ui.fill);
                }
                buttons(c, i, rw, rh, -sx);
                c.translate(sx, 0);
                if (card) {
                    float rad = Math.min(round * d, rh / 2) * U.clamp(-sx / (14 * d), 0, 1);
                    Ui.fill.setColor(card());
                    c.drawRoundRect(0, 0, rw, rh, rad, rad, Ui.fill);
                }
            } else if (sx != 0) {
                if (card) c.clipPath(Ui.group(0, 0, rw, rh, round * d, head, tail));
                else c.clipRect(0, 0, rw, rh);
                actions(c, i, rw, rh, -sx);
                c.translate(sx, 0);
                if (card) {
                    Ui.fill.setColor(T.card);
                    c.drawRect(0, 0, rw, rh, Ui.fill);
                }
            }
            rows.draw(c, i, rw, rh);
            float si = rows.sep(i);
            if (si >= 0 && !tail && i < n - 1) {
                Ui.fill.setColor(line());
                c.drawRect(si, rh - hair, rw, rh, Ui.fill);
            }
            c.restore();
        }
        int p = pinned();
        if (p >= 0) {
            int i = stick[p];
            c.save();
            c.translate(0, pinY(p));
            rows.draw(c, i, w, off[i + 1] - off[i]);
            c.restore();
        }
        if (index != null) {
            int len = index.length();
            float ch = railStep(), y0 = railTop(ch);
            Ui.font(Math.min(11f, ch / d * 0.8f), U.semi, T.blue, Paint.Align.CENTER);
            for (int i = 0; i < len; i++) c.drawText(index, i, i + 1, w - 9 * d, y0 + ch * (i + 0.78f), Ui.tp);
            if (scrubbing && scrubAt >= 0 && scrubAt < len) {
                float cy = U.clamp(scrubY, y0, y0 + ch * len), r = 28 * d, cx = w - 64 * d;
                Ui.fill.setColor(T.dark ? 0xF03A3A3C : 0xF0FFFFFF);
                Ui.fill.setShadowLayer(10 * d, 0, 3 * d, 0x40000000);
                c.drawRoundRect(cx - r, cy - r, cx + r, cy + r, 14 * d, 14 * d, Ui.fill);
                Ui.fill.clearShadowLayer();
                Ui.font(30, U.semi, T.blue, Paint.Align.CENTER);
                c.drawText(index, scrubAt, scrubAt + 1, cx, cy + 11 * d, Ui.tp);
            }
        }
    }

    /**
     * Set for a list whose rows only change with reload(): each row on screen is then one texture, and
     * scrolling moves pictures instead of laying out every line of text again in every frame.
     */
    boolean still;
    /** Kept as drawing commands instead: for rows of little text, which a texture would only make heavier. */
    boolean light;
    private static final int KEEP = 24;
    private RenderNode[] kept;
    private int[] keptRow;

    private void kept(Canvas c, int i, float w, float h, boolean card, boolean head, boolean tail) {
        if (kept == null) {
            kept = new RenderNode[KEEP];
            keptRow = new int[KEEP];
            forget();
        }
        int k = i % KEEP;
        if (kept[k] == null) {
            kept[k] = new RenderNode("row");
            kept[k].setUseCompositingLayer(!light, null);
        }
        RenderNode r = kept[k];
        if (keptRow[k] != i || !r.hasDisplayList() || r.getWidth() != (int) w || r.getHeight() != (int) h) {
            r.setPosition(0, 0, (int) w, (int) h);
            Canvas rc = r.beginRecording();
            if (card) {
                Ui.fill.setColor(card());
                rc.drawPath(Ui.group(0, 0, w, h, round * U.d, head, tail), Ui.fill);
            }
            rows.draw(rc, i, w, h);
            float si = rows.sep(i);
            if (si >= 0 && !tail && i < n - 1) {
                Ui.fill.setColor(line());
                rc.drawRect(si, h - Math.max(1, U.d / 2), w, h, Ui.fill);
            }
            r.endRecording();
            keptRow[k] = i;
        }
        c.drawRenderNode(r);
    }

    private void forget() {
        if (keptRow != null) java.util.Arrays.fill(keptRow, -1);
    }

    private float railStep() {
        return Math.min(15 * U.d, (getHeight() - padTop - padBottom - 16 * U.d) / index.length());
    }

    private float railTop(float step) {
        return padTop + (getHeight() - padTop - padBottom - step * index.length()) / 2;
    }

    private boolean onRail(float x, float y) {
        if (index == null || x <= getWidth() - U.dp(30)) return false;
        float ch = railStep(), y0 = railTop(ch);
        return y >= y0 - U.dp(16) && y <= y0 + ch * index.length() + U.dp(16);
    }

    /** Share of the row that has to be uncovered before letting go fires the last action. */
    private static final float FULL = 0.75f;

    private float actW(float rw) {
        // The open tray must stay well short of the full-swipe threshold.
        return Math.min(U.dp(76), rw * FULL * 0.85f / Math.max(1, swActs.length));
    }

    private void actions(Canvas c, int row, float rw, float rh, float reveal) {
        if (swActs == null) return;
        int k = swActs.length;
        boolean full = reveal > rw * FULL;
        float each = reveal / k;
        for (int j = 0; j < k; j++) {
            float l = rw - reveal + j * each, r = l + each + 1;
            if (full && j == k - 1) l = rw - reveal;
            if (full && j < k - 1) continue;
            Ui.fill.setColor(rows.actionColor(row, j));
            c.drawRect(l, 0, r, rh, Ui.fill);
            Ui.font(15, U.medium, 0xFFFFFFFF, Paint.Align.CENTER);
            c.save();
            c.clipRect(l, 0, r, rh);
            c.drawText(swActs[j], full ? l + Math.max(each, actW(rw)) / 2 : (l + r) / 2, rh / 2 + 5.4f * U.d, Ui.tp);
            c.restore();
        }
    }

    private void buttons(Canvas c, int row, float rw, float rh, float reveal) {
        float d = U.d, each = reveal / swActs.length, hh = Math.min(rh / 2 - 5 * d, 25 * d);
        boolean full = reveal > rw * FULL;
        for (int j = full ? swActs.length - 1 : 0; j < swActs.length; j++) {
            float l = rw - reveal + (full ? 0 : j * each) + 8 * d, r = rw - reveal + (j + 1) * each, hw = (r - l) / 2, grown = U.clamp(hw / hh, 0, 1);
            if (hw < 2 * d) continue;
            float cx = (l + r) / 2, h = hh * (0.4f + 0.6f * grown), rad = Math.min(hw, h);
            Ui.fill.setColor(U.alpha(rows.actionColor(row, j), Math.min(1, 1.6f * grown)));
            c.drawRoundRect(l, rh / 2 - h, r, rh / 2 + h, rad, rad, Ui.fill);
            float ink = U.clamp(grown * 2 - 0.8f, 0, 1);
            if (ink > 0) G.draw(c, rows.actionGlyph(row, j), full ? l + 26 * d : cx, rh / 2, 22 * d * (0.6f + 0.4f * grown), U.alpha(0xFFFFFFFF, ink));
        }
    }

    private void closeSwipe(boolean animate) {
        if (swRow < 0) return;
        if (animate) {
            Anim.to(this, sw, 0);
        } else {
            Anim.snap(sw, 0);
            swRow = -1;
            swActs = null;
        }
    }

    private boolean scrub(float y) {
        int len = index.length();
        float ch = railStep();
        int k = (int) U.clamp((y - railTop(ch)) / ch, 0, len - 1);
        scrubY = y;
        if (k != scrubAt) {
            scrubAt = k;
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            if (indexRow != null && k < indexRow.length && indexRow[k] >= 0) scrollToRow(indexRow[k], false);
        }
        invalidate();
        return true;
    }

    /** Which revealed button of the open row is at (x, y), or -1. */
    private int actionAt(float x, float y) {
        if (swRow < 0 || swActs == null || hitRow(y) != swRow) return -1;
        float rw = getWidth() - 2 * left(swRow), reveal = -sw[0], lx = x - left(swRow);
        if (reveal <= 0 || lx < rw - reveal || lx > rw) return -1;
        return Math.min(swActs.length - 1, (int) ((lx - (rw - reveal)) * swActs.length / reveal));
    }

    /** Finger travel that produces the rubber-banded overshoot `over`, so a caught list stays put. */
    private float unrubber(float over) {
        float h = Math.max(1, getHeight());
        return over >= h * 0.95f ? over : over * h / (0.55f * (h - over));
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        final float x = e.getX(), y = e.getY();
        if (vt == null) vt = VelocityTracker.obtain();
        vt.addMovement(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                getParent().requestDisallowInterceptTouchEvent(true);
                carry = animating ? st[1] : 0;
                animating = false;
                st[1] = 0;
                downX = x;
                downY = lastY = y;
                float m = max();
                raw = st[0] < 0 ? -unrubber(-st[0]) : st[0] > m ? m + unrubber(st[0] - m) : st[0];
                moved = dragging = swiping = held = false;
                swallow = Math.abs(carry) > 80 * U.d;
                actDown = -1;
                scrubbing = onRail(x, y);
                if (scrubbing) {
                    scrubAt = -1;
                    downRow = -1;
                    closeSwipe(true);
                    return scrub(y);
                }
                downRow = hitRow(y);
                if (swRow >= 0 && sw[2] != 0) {
                    // A row is swiped open: its buttons take the tap, anything else closes it.
                    swallow = true;
                    actDown = actionAt(x, y);
                    if (downRow != swRow) closeSwipe(true);
                }
                if (downRow >= 0 && !swallow) {
                    postDelayed(press, 70);
                    postDelayed(longPress, 430);
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (scrubbing) return scrub(y);
                if (held) return true;
                float dx = x - downX, dy = y - downY;
                if (!moved && (Math.abs(dx) > slop || Math.abs(dy) > slop)) {
                    moved = true;
                    removeCallbacks(press);
                    removeCallbacks(longPress);
                    pressed = -1;
                    actDown = -1;
                    boolean sideways = Math.abs(dx) > Math.abs(dy) * 1.2f;
                    boolean open = swRow >= 0 && sw[2] != 0 && downRow == swRow;
                    String[] acts = !open && sideways && dx < 0 && downRow >= 0 ? rows.actions(downRow) : null;
                    if (open && sideways) {
                        // Grab the open row where it is and keep dragging it.
                        swiping = true;
                        swStart = x - sw[0];
                        Anim.snap(sw, sw[0]);
                    } else if (acts != null && acts.length > 0) {
                        swiping = true;
                        swRow = downRow;
                        swActs = acts;
                        swStart = x;
                        Anim.snap(sw, 0);
                    } else {
                        closeSwipe(true);
                        dragging = true;
                        lastY = y;
                    }
                    fullArmed = false;
                    invalidate();
                }
                if (swiping) {
                    float rw = getWidth() - 2 * left(swRow);
                    float v = Math.max(-rw, Math.min(0, x - swStart));
                    Anim.snap(sw, v);
                    if (-v > rw * FULL != fullArmed) {
                        fullArmed = !fullArmed;
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    }
                    invalidate();
                } else if (dragging) {
                    raw -= y - lastY;
                    lastY = y;
                    float m = max();
                    st[0] = raw < 0 ? Core.nativeRubber(raw, getHeight()) : raw > m ? m + Core.nativeRubber(raw - m, getHeight()) : raw;
                    invalidate();
                    if (onScroll != null) onScroll.run();
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                removeCallbacks(press);
                removeCallbacks(longPress);
                boolean up = e.getActionMasked() == MotionEvent.ACTION_UP;
                vt.computeCurrentVelocity(1000, maxFling);
                float vx = vt.getXVelocity(), vy = vt.getYVelocity();
                vt.recycle();
                vt = null;
                if (scrubbing) {
                    scrubbing = false;
                    invalidate();
                    return true;
                }
                if (swiping) {
                    swiping = false;
                    float rw = getWidth() - 2 * left(swRow), reveal = -sw[0], open = actW(rw) * swActs.length;
                    if (up && reveal > rw * FULL) {
                        int row = swRow, k = swActs.length - 1;
                        closeSwipe(false);
                        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                        rows.action(row, k);
                    } else if (up && vx < 600 && (vx < -600 || reveal > Math.min(open * 0.4f, rw * 0.14f))) {
                        Anim.to(this, sw, -open);
                    } else {
                        closeSwipe(true);
                    }
                } else if (dragging) {
                    dragging = false;
                    float v = -vy;
                    if (carry * v > 0 && Math.abs(v) > 250 * U.d) v = U.clamp(v + carry, -2 * maxFling, 2 * maxFling);
                    st[1] = v;
                    start();
                    return true;
                } else if (up && !moved && actDown >= 0 && actionAt(x, y) == actDown) {
                    int row = swRow, k = actDown;
                    closeSwipe(true);
                    rows.action(row, k);
                } else if (up && !moved && !held && !swallow && downRow >= 0) {
                    final int row = downRow;
                    if (rows.pressable(row)) {
                        pressed = row;
                        invalidate();
                        postDelayed(() -> {
                            if (pressed == row) {
                                pressed = -1;
                                invalidate();
                            }
                        }, 120);
                    }
                    rows.tap(row, x - left(row), y - top(row));
                } else {
                    if (up && !moved && swallow) closeSwipe(true);
                    pressed = -1;
                    invalidate();
                }
                // A touch that caught the list outside its bounds must still let it spring back.
                if (st[0] < 0 || st[0] > max()) start();
                downRow = -1;
                return true;
            }
            default:
                return true;
        }
    }

    private void start() {
        if (animating) return;
        animating = true;
        last = 0;
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    public void doFrame(long t) {
        if (!animating) return;
        float dt = last == 0 ? 1 / 90f : Math.min((t - last) * 1e-9f, 1 / 30f);
        last = t;
        float m = max();
        Core.nativeScrollStep(st, m, dt);
        boolean inside = st[0] >= -0.5f && st[0] <= m + 0.5f;
        if (inside && Math.abs(st[1]) < 12) {
            st[0] = U.clamp(st[0], 0, m);
            st[1] = 0;
            animating = false;
        } else {
            Choreographer.getInstance().postFrameCallback(this);
        }
        invalidate();
        if (onScroll != null) onScroll.run();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        animating = false;
    }
}

/**
 * One column of a UIPickerView: values on a drum that coasts, then springs onto the nearest
 * detent with a tick. `loop` makes it endless, as the hour and minute drums are.
 */
final class Wheel extends View implements Choreographer.FrameCallback {
    interface Label {
        String of(int i);
    }

    private final int count;
    private final boolean loop;
    private final Label label;
    Runnable onChange;
    /** {position in items, velocity in items/s, target, stiffness, zeta} */
    private final float[] s = Anim.make(0, 150, 1);
    private boolean dragging, running;
    private long last;
    private float lastY;
    private int lastTick;
    private VelocityTracker vt;
    float textSize = 23;
    Paint.Align align = Paint.Align.CENTER;
    /** Distance of right-aligned numbers from the right edge (room for a unit label). */
    float padRight = 8 * U.d;

    Wheel(Context c, int count, boolean loop, Label label) {
        super(c);
        this.count = count;
        this.loop = loop;
        this.label = label;
    }

    static int itemH() {
        return U.dp(36);
    }

    int value() {
        int v = Math.round(s[0]);
        return loop ? ((v % count) + count) % count : Math.max(0, Math.min(count - 1, v));
    }

    void set(int v) {
        Anim.snap(s, v);
        lastTick = v;
        invalidate();
    }

    @Override
    protected void onMeasure(int w, int h) {
        super.onMeasure(w, MeasureSpec.makeMeasureSpec(itemH() * 5, MeasureSpec.EXACTLY));
    }

    @Override
    protected void onDraw(Canvas c) {
        float ih = itemH(), cy = getHeight() / 2f, w = getWidth();
        int centre = Math.round(s[0]);
        for (int k = centre - 3; k <= centre + 3; k++) {
            if (!loop && (k < 0 || k >= count)) continue;
            float dist = k - s[0], a = Math.abs(dist);
            // The drum curves away: rows compress and fade towards the top and bottom.
            float y = cy + (float) Math.sin(Math.max(-1.5f, Math.min(1.5f, dist * 0.42f))) * ih * 2.25f;
            float sc = (float) Math.cos(Math.min(1.5f, a * 0.42f));
            Ui.font(textSize, U.regular, U.alpha(T.label, a < 0.5f ? 1 : Math.max(0, 0.62f - (a - 0.5f) * 0.2f)), align);
            c.save();
            c.scale(1, Math.max(0.2f, sc), 0, y);
            float x = align == Paint.Align.CENTER ? w / 2 : align == Paint.Align.RIGHT ? w - padRight : 8 * U.d;
            c.drawText(label.of(((k % count) + count) % count), x, y + textSize * U.d * 0.35f, Ui.tp);
            c.restore();
        }
    }

    private void tick() {
        int v = Math.round(s[0]);
        if (v != lastTick) {
            lastTick = v;
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            if (onChange != null) onChange.run();
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (vt == null) vt = VelocityTracker.obtain();
        vt.addMovement(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                getParent().requestDisallowInterceptTouchEvent(true);
                dragging = true;
                running = false;
                lastY = e.getY();
                return true;
            case MotionEvent.ACTION_MOVE: {
                float p = s[0] - (e.getY() - lastY) / itemH();
                lastY = e.getY();
                if (!loop) {
                    if (p < 0) p = Math.max(p, -0.6f);
                    if (p > count - 1) p = Math.min(p, count - 0.4f);
                }
                s[0] = p;
                tick();
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                dragging = false;
                vt.computeCurrentVelocity(1000);
                float v = -vt.getYVelocity() / itemH();
                vt.recycle();
                vt = null;
                // Where the drum would coast to, rounded to a detent; the spring lands it there.
                float target = Math.round(s[0] + U.clamp(v, -60, 60) * 0.22f);
                if (!loop) target = U.clamp(target, 0, count - 1);
                s[1] = v;
                s[2] = target;
                s[3] = Math.abs(v) > 6 ? 46 : 150;
                if (!running) {
                    running = true;
                    last = 0;
                    Choreographer.getInstance().postFrameCallback(this);
                }
                return true;
            }
            default:
                return true;
        }
    }

    @Override
    public void doFrame(long t) {
        if (!running || dragging) {
            running = false;
            return;
        }
        float dt = last == 0 ? 1 / 90f : Math.min((t - last) * 1e-9f, 1 / 30f);
        last = t;
        running = Core.nativeSpring(s, s[2], (float) Math.sqrt(s[3]), 1f, dt, 0.004f) != 0;
        tick();
        invalidate();
        if (running) {
            Choreographer.getInstance().postFrameCallback(this);
        } else if (loop) {
            Anim.snap(s, value()); // keep the position small on an endless drum
            lastTick = value();
        }
    }
}
