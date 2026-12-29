package com.f22.iosshell;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.ScrollView;

import java.util.ArrayList;

/** The App Library: a search field and a 2-column wall of frosted category cards. */
final class LibraryView extends ScrollView {
    static final class Cat {
        String name;
        final ArrayList<App> apps = new ArrayList<>();
    }

    final HomeActivity a;
    final ArrayList<Cat> cats = new ArrayList<>();
    private final Grid grid;
    /** This category is open: its card has left the wall. */
    private Cat out;

    LibraryView(HomeActivity a) {
        super(a);
        this.a = a;
        setVerticalScrollBarEnabled(false);
        setFillViewport(true);
        setClipToPadding(false);
        grid = new Grid();
        addView(grid, new LayoutParams(-1, -2));
    }

    void changed() {
        grid.requestLayout();
        grid.invalidate();
    }

    void lift(Cat cat) {
        if (out == cat) return;
        out = cat;
        grid.invalidate();
    }

    private final class Grid extends View {
        private final RectF rc = new RectF();
        private final int slop = ViewConfiguration.get(a).getScaledTouchSlop();
        private float sx, sy;
        private boolean moved, longFired;
        private float side, card, gap, top, pitch, big, inner;
        private float hitL, hitT;

        private final Runnable longPress = () -> {
            App app = appAt(sx, sy);
            if (app == null) return;
            longFired = true;
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            int[] o = new int[2];
            getLocationInWindow(o);
            a.showAppMenu(app, o[0] + hitL, o[1] + hitT, big, HomeActivity.SRC_LIB);
        };

        Grid() {
            super(a);
        }

        private void metrics(int w) {
            side = U.dp(22);
            gap = U.dp(20);
            card = (w - 2 * side - gap) / 2f;
            inner = U.dp(15);
            big = (card - 2 * inner - U.dp(13)) / 2f;
            top = a.topInset + U.dp(10) + U.dp(38) + U.dp(22);
            pitch = card + U.dp(40);
        }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            int w = MeasureSpec.getSize(wSpec);
            metrics(w);
            int rows = (cats.size() + 1) / 2;
            setMeasuredDimension(w, Math.max(MeasureSpec.getSize(hSpec),
                    Math.round(top + rows * pitch + a.botInset + U.dp(24))));
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth();
            metrics(w);
            // Search field.
            float fy = a.topInset + U.dp(10);
            rc.set(side, fy, w - side, fy + U.dp(38));
            U.fill.setColor(0x33FFFFFF);
            c.drawRoundRect(rc, U.dp(12), U.dp(12), U.fill);
            U.text.setTypeface(U.regular);
            U.text.setTextSize(U.dp(17));
            U.text.setColor(0xD9FFFFFF);
            U.text.setTextAlign(Paint.Align.LEFT);
            float tw = U.text.measureText("App Library"), g = U.dp(15);
            float x = w / 2f - (tw + g + U.dp(7)) / 2;
            U.glyph(c, U.G_SEARCH, x + g / 2, rc.centerY(), g, 0xD9FFFFFF);
            c.drawText("App Library", x + g + U.dp(7), rc.centerY() + U.dp(6), U.text);

            for (int i = 0; i < cats.size(); i++) {
                Cat cat = cats.get(i);
                float l = side + (i % 2) * (card + gap), t = top + (i / 2) * pitch;
                if (cat != out) card(c, cat, l, t);
                U.text.setTypeface(U.regular);
                U.text.setTextSize(U.dp(13));
                U.text.setColor(0xFFFFFFFF);
                U.text.setTextAlign(Paint.Align.CENTER);
                U.text.setShadowLayer(2 * U.d, 0, U.d * 0.6f, 0x40000000);
                c.drawText(cat.name, l + card / 2, t + card + U.dp(20), U.text);
                U.text.clearShadowLayer();
            }
        }

        private void card(Canvas c, Cat cat, float l, float t) {
            rc.set(l, t, l + card, t + card);
            U.fill.setColor(0x3DFFFFFF);
            c.drawRoundRect(rc, U.dp(30), U.dp(30), U.fill);
            U.stroke.setColor(0x26FFFFFF);
            U.stroke.setStrokeWidth(Math.max(1f, U.d * 0.7f));
            c.drawRoundRect(rc, U.dp(30), U.dp(30), U.stroke);
            int n = cat.apps.size();
            for (int s = 0; s < 4; s++) {
                float il = l + inner + (s % 2) * (big + U.dp(13)), it = t + inner + (s / 2) * (big + U.dp(13));
                if (s == 3 && n > 4) {
                    float mini = (big - U.dp(5)) / 2f;
                    for (int k = 0; k < 4 && 3 + k < n; k++) {
                        a.drawApp(c, cat.apps.get(3 + k), il + (k % 2) * (mini + U.dp(5)),
                                it + (k / 2) * (mini + U.dp(5)), mini, 1, 0, false, false, false);
                    }
                } else if (s < n) {
                    a.drawApp(c, cat.apps.get(s), il, it, big, 1, 0, false, false, false);
                }
            }
        }

        /** Card index and slot (0..3) under a point, or -1. */
        private int slot(float x, float y, int[] outCard) {
            for (int i = 0; i < cats.size(); i++) {
                float l = side + (i % 2) * (card + gap), t = top + (i / 2) * pitch;
                if (x < l || x >= l + card || y < t || y >= t + card + U.dp(26)) continue;
                outCard[0] = i;
                int col = x < l + card / 2 ? 0 : 1, row = y < t + card / 2 ? 0 : 1;
                if (y >= t + card) return -1;
                hitL = l + inner + col * (big + U.dp(13));
                hitT = t + inner + row * (big + U.dp(13));
                return row * 2 + col;
            }
            outCard[0] = -1;
            return -1;
        }

        private App appAt(float x, float y) {
            int[] ci = new int[1];
            int s = slot(x, y, ci);
            if (ci[0] < 0 || s < 0) return null;
            Cat cat = cats.get(ci[0]);
            if (s == 3 && cat.apps.size() > 4) return null;
            return s < cat.apps.size() ? cat.apps.get(s) : null;
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    sx = e.getX();
                    sy = e.getY();
                    moved = longFired = false;
                    postDelayed(longPress, 430);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (!moved && Math.hypot(e.getX() - sx, e.getY() - sy) > slop) {
                        moved = true;
                        removeCallbacks(longPress);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    removeCallbacks(longPress);
                    if (!moved && !longFired) tap();
                    return true;
                default:
                    removeCallbacks(longPress);
                    return true;
            }
        }

        private void tap() {
            if (sy < a.topInset + U.dp(56)) {
                a.openSpotlight(true);
                return;
            }
            int[] ci = new int[1];
            int s = slot(sx, sy, ci);
            if (ci[0] < 0) return;
            Cat cat = cats.get(ci[0]);
            App app = appAt(sx, sy);
            if (app != null) {
                a.launch(app, this, hitL, hitT, big);
            } else if (!cat.apps.isEmpty()) {
                float l = side + (ci[0] % 2) * (card + gap), t = top + (ci[0] / 2) * pitch;
                int[] o = new int[2];
                getLocationInWindow(o);
                a.openFolder(cat, new float[]{o[0] + l, o[1] + t, card, U.dp(30), inner, U.dp(13), U.dp(5)});
            }
        }
    }
}
