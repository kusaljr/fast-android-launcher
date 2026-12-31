package com.f22.iosshell;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.CornerPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.util.LruCache;

/**
 * Line and solid glyphs for the bundled apps and the Dynamic Island, in the spirit of SF Symbols.
 * Everything is drawn from primitives at the size asked for, so there is one crisp shape per
 * glyph at any density and nothing to decode. Main thread only.
 */
final class G {
    static final int NONE = -1, STAR = 0, CLOCK = 1, PERSON = 2, KEYPAD = 3, GLOBE = 4, ALARM = 5,
            STOPWATCH = 6, TIMER = 7, PLUS = 8, CHEV_R = 9, CHEV_L = 10, SEARCH = 11, TRASH = 12,
            INFO = 13, CLOSE = 14, CHECK = 15, PIN = 16, SHARE = 17, COMPOSE = 18, CHECKLIST = 19,
            UNDO = 20, REDO = 21, FOLDER = 22, MORE = 23, BUBBLE = 24, MIC_OFF = 25, SPEAKER = 26,
            BT = 27, PAUSE = 28, PLAY = 29, NEXT = 30, PREV = 31, MERGE = 32, SWAP = 33,
            BACKSPACE = 34, PHONE = 35, PHONE_DOWN = 36, BELL = 37, LIST = 38, FOLDER_PLUS = 39,
            STAR_FILL = 40, VOICEMAIL = 41, ARROW_IN = 42, ARROW_OUT = 43, COPY = 44, MUSIC = 45,
            CHEV_D = 46, SORT = 47, CALC = 48, STOP = 49, FLAG = 50, EAR = 51, CALENDAR = 52, DOTS = 53;

    private static final Paint s = new Paint(Paint.ANTI_ALIAS_FLAG), f = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Path p = new Path();
    private static final RectF r = new RectF();
    private static final int[] cornerKey = new int[8];
    private static final CornerPathEffect[] cornerVal = new CornerPathEffect[8];
    private static int cornerNext;
    private static Drawable phone;

    static {
        s.setStyle(Paint.Style.STROKE);
        s.setStrokeCap(Paint.Cap.ROUND);
        s.setStrokeJoin(Paint.Join.ROUND);
    }

    static void init(Context c) {
        if (phone == null) phone = c.getApplicationContext().getDrawable(R.drawable.g_phone).mutate();
    }

    private static void arc(Canvas c, float cx, float cy, float rad, float start, float sweep) {
        r.set(cx - rad, cy - rad, cx + rad, cy + rad);
        c.drawArc(r, start, sweep, false, s);
    }

    private static CornerPathEffect corner(float rad) {
        int key = Math.max(1, Math.round(rad * 4));
        for (int i = 0; i < cornerKey.length; i++) {
            if (cornerKey[i] == key) return cornerVal[i];
        }
        CornerPathEffect e = new CornerPathEffect(key * 0.25f);
        cornerKey[cornerNext] = key;
        cornerVal[cornerNext] = e;
        cornerNext = (cornerNext + 1) % cornerKey.length;
        return e;
    }

    private static void poly(Canvas c, Paint paint, boolean close, float x0, float y0, float x1, float y1, float x2, float y2) {
        p.rewind();
        p.moveTo(x0, y0);
        p.lineTo(x1, y1);
        p.lineTo(x2, y2);
        if (close) p.close();
        c.drawPath(p, paint);
    }

    private static void poly(Canvas c, Paint paint, boolean close, float... xy) {
        p.rewind();
        p.moveTo(xy[0], xy[1]);
        for (int i = 2; i < xy.length; i += 2) p.lineTo(xy[i], xy[i + 1]);
        if (close) p.close();
        c.drawPath(p, paint);
    }

    /** The same with round corners, as SF Symbols have them. */
    private static void bend(Canvas c, boolean close, float rad, float... xy) {
        s.setPathEffect(corner(rad));
        poly(c, s, close, xy);
        s.setPathEffect(null);
    }

    private static void star(Canvas c, float cx, float cy, float rad, Paint paint) {
        p.rewind();
        for (int i = 0; i < 10; i++) {
            double a = Math.PI * (i * 36 - 90) / 180;
            float q = i % 2 == 0 ? rad : rad * 0.42f;
            float x = cx + (float) Math.cos(a) * q, y = cy + (float) Math.sin(a) * q;
            if (i == 0) p.moveTo(x, y); else p.lineTo(x, y);
        }
        p.close();
        c.drawPath(p, paint);
    }

    /** Draws glyph g in a size x size box centred on (cx, cy). */
    static void draw(Canvas c, int g, float cx, float cy, float size, int color) {
        final float h = size / 2, w = size * 0.085f;
        s.setColor(color);
        s.setStrokeWidth(w);
        f.setColor(color);
        switch (g) {
            case STAR:
                star(c, cx, cy + h * 0.06f, h * 0.92f, s);
                break;
            case STAR_FILL:
                star(c, cx, cy + h * 0.06f, h * 0.96f, f);
                break;
            case CLOCK:
                c.drawCircle(cx, cy, h * 0.86f, s);
                poly(c, s, false, cx, cy - h * 0.5f, cx, cy, cx + h * 0.36f, cy + h * 0.2f);
                break;
            case PERSON:
                c.drawCircle(cx, cy, h * 0.88f, s);
                c.drawCircle(cx, cy - h * 0.26f, h * 0.27f, f);
                c.save();
                p.rewind();
                p.addCircle(cx, cy, h * 0.80f, Path.Direction.CW);
                c.clipPath(p);
                c.drawCircle(cx, cy + h * 0.82f, h * 0.56f, f);
                c.restore();
                break;
            case KEYPAD:
                for (int i = 0; i < 10; i++) {
                    float x = i == 9 ? cx : cx + (i % 3 - 1) * h * 0.58f;
                    c.drawCircle(x, cy + (i / 3 - 1.5f) * h * 0.56f, h * 0.17f, f);
                }
                break;
            case GLOBE:
                c.drawCircle(cx, cy, h * 0.86f, s);
                r.set(cx - h * 0.38f, cy - h * 0.86f, cx + h * 0.38f, cy + h * 0.86f);
                c.drawOval(r, s);
                c.drawLine(cx - h * 0.86f, cy, cx + h * 0.86f, cy, s);
                arc(c, cx, cy - h * 1.25f, h * 0.95f, 52, 76);
                arc(c, cx, cy + h * 1.25f, h * 0.95f, 232, 76);
                break;
            case ALARM:
                c.drawCircle(cx, cy + h * 0.1f, h * 0.7f, s);
                poly(c, s, false, cx, cy - h * 0.28f, cx, cy + h * 0.12f, cx + h * 0.26f, cy + h * 0.3f);
                arc(c, cx - h * 0.62f, cy - h * 0.62f, h * 0.22f, 135, 180);
                arc(c, cx + h * 0.62f, cy - h * 0.62f, h * 0.22f, 225, 180);
                break;
            case STOPWATCH:
                c.drawCircle(cx, cy + h * 0.14f, h * 0.72f, s);
                c.drawLine(cx, cy + h * 0.14f, cx, cy - h * 0.3f, s);
                c.drawLine(cx - h * 0.2f, cy - h * 0.9f, cx + h * 0.2f, cy - h * 0.9f, s);
                c.drawLine(cx, cy - h * 0.9f, cx, cy - h * 0.6f, s);
                break;
            case TIMER:
                c.drawCircle(cx, cy, h * 0.86f, s);
                r.set(cx - h * 0.56f, cy - h * 0.56f, cx + h * 0.56f, cy + h * 0.56f);
                c.drawArc(r, -90, 250, true, f);
                break;
            case PLUS:
                c.drawLine(cx - h * 0.72f, cy, cx + h * 0.72f, cy, s);
                c.drawLine(cx, cy - h * 0.72f, cx, cy + h * 0.72f, s);
                break;
            case CHEV_R:
            case CHEV_L: {
                float k = g == CHEV_R ? 1 : -1;
                s.setStrokeWidth(w * 1.25f);
                poly(c, s, false, cx - k * h * 0.28f, cy - h * 0.62f, cx + k * h * 0.3f, cy, cx - k * h * 0.28f, cy + h * 0.62f);
                break;
            }
            case CHEV_D:
                s.setStrokeWidth(w * 1.25f);
                poly(c, s, false, cx - h * 0.62f, cy - h * 0.26f, cx, cy + h * 0.3f, cx + h * 0.62f, cy - h * 0.26f);
                break;
            case SEARCH:
                c.drawCircle(cx - h * 0.14f, cy - h * 0.14f, h * 0.6f, s);
                c.drawLine(cx + h * 0.32f, cy + h * 0.32f, cx + h * 0.82f, cy + h * 0.82f, s);
                break;
            case TRASH:
                c.drawLine(cx - h * 0.8f, cy - h * 0.55f, cx + h * 0.8f, cy - h * 0.55f, s);
                c.drawLine(cx - h * 0.25f, cy - h * 0.86f, cx + h * 0.25f, cy - h * 0.86f, s);
                bend(c, false, h * 0.24f, cx - h * 0.6f, cy - h * 0.55f, cx - h * 0.5f, cy + h * 0.86f,
                        cx + h * 0.5f, cy + h * 0.86f, cx + h * 0.6f, cy - h * 0.55f);
                c.drawLine(cx - h * 0.2f, cy - h * 0.24f, cx - h * 0.16f, cy + h * 0.52f, s);
                c.drawLine(cx + h * 0.2f, cy - h * 0.24f, cx + h * 0.16f, cy + h * 0.52f, s);
                break;
            case INFO:
                c.drawCircle(cx, cy, h * 0.86f, s);
                c.drawLine(cx, cy - h * 0.06f, cx, cy + h * 0.42f, s);
                c.drawCircle(cx, cy - h * 0.4f, w * 0.75f, f);
                break;
            case CLOSE:
                c.drawLine(cx - h * 0.56f, cy - h * 0.56f, cx + h * 0.56f, cy + h * 0.56f, s);
                c.drawLine(cx + h * 0.56f, cy - h * 0.56f, cx - h * 0.56f, cy + h * 0.56f, s);
                break;
            case CHECK:
                s.setStrokeWidth(w * 1.3f);
                poly(c, s, false, cx - h * 0.62f, cy + h * 0.05f, cx - h * 0.18f, cy + h * 0.5f, cx + h * 0.66f, cy - h * 0.5f);
                break;
            case PIN:
                c.save();
                c.rotate(40, cx, cy);
                poly(c, f, true, cx - h * 0.3f, cy - h * 0.86f, cx + h * 0.3f, cy - h * 0.86f, cx + h * 0.22f, cy - h * 0.2f,
                        cx + h * 0.56f, cy + h * 0.18f, cx - h * 0.56f, cy + h * 0.18f, cx - h * 0.22f, cy - h * 0.2f);
                c.drawLine(cx, cy + h * 0.18f, cx, cy + h * 0.9f, s);
                c.restore();
                break;
            case SHARE:
                bend(c, false, h * 0.26f, cx - h * 0.3f, cy - h * 0.2f, cx - h * 0.62f, cy - h * 0.2f, cx - h * 0.62f, cy + h * 0.86f,
                        cx + h * 0.62f, cy + h * 0.86f, cx + h * 0.62f, cy - h * 0.2f, cx + h * 0.3f, cy - h * 0.2f);
                c.drawLine(cx, cy + h * 0.3f, cx, cy - h * 0.9f, s);
                poly(c, s, false, cx - h * 0.3f, cy - h * 0.6f, cx, cy - h * 0.92f, cx + h * 0.3f, cy - h * 0.6f);
                break;
            case COMPOSE:
                bend(c, false, h * 0.36f, cx + h * 0.1f, cy - h * 0.7f, cx - h * 0.78f, cy - h * 0.7f, cx - h * 0.78f, cy + h * 0.8f,
                        cx + h * 0.7f, cy + h * 0.8f, cx + h * 0.7f, cy - h * 0.05f);
                poly(c, s, false, cx + h * 0.86f, cy - h * 0.9f, cx - h * 0.08f, cy + h * 0.04f, cx - h * 0.2f, cy + h * 0.24f,
                        cx, cy + h * 0.12f, cx + h * 0.94f, cy - h * 0.82f);
                break;
            case CHECKLIST:
                for (int i = -1; i <= 1; i += 2) {
                    float y = cy + i * h * 0.46f;
                    c.drawCircle(cx - h * 0.54f, y, h * 0.32f, i == -1 ? f : s);
                    c.drawLine(cx + h * 0.08f, y, cx + h * 0.9f, y, s);
                }
                break;
            case UNDO:
            case REDO: {
                // arrow.uturn.backward / .forward: head, top shaft, half circle, lower tail.
                float k = g == UNDO ? 1 : -1, top = cy - h * 0.3f, bottom = cy + h * 0.66f;
                float rad = (bottom - top) / 2, bend = cx + k * h * 0.3f, tip = cx - k * h * 0.76f, barb = h * 0.38f;
                s.setStrokeWidth(w * 1.15f);
                p.rewind();
                p.moveTo(tip, top);
                p.lineTo(bend, top);
                r.set(bend - rad, top, bend + rad, bottom);
                p.arcTo(r, -90, 180 * k, false);
                p.lineTo(cx - k * h * 0.3f, bottom);
                c.drawPath(p, s);
                poly(c, s, false, tip + k * barb, top - barb, tip, top, tip + k * barb, top + barb);
                break;
            }
            case FOLDER:
            case FOLDER_PLUS:
                bend(c, true, h * 0.24f, cx - h * 0.86f, cy - h * 0.62f, cx - h * 0.26f, cy - h * 0.62f, cx - h * 0.06f, cy - h * 0.38f,
                        cx + h * 0.86f, cy - h * 0.38f, cx + h * 0.86f, cy + h * 0.68f, cx - h * 0.86f, cy + h * 0.68f);
                if (g == FOLDER_PLUS) {
                    c.drawLine(cx - h * 0.26f, cy + h * 0.15f, cx + h * 0.26f, cy + h * 0.15f, s);
                    c.drawLine(cx, cy - h * 0.11f, cx, cy + h * 0.41f, s);
                } else {
                    c.drawLine(cx - h * 0.84f, cy - h * 0.06f, cx + h * 0.84f, cy - h * 0.06f, s);
                }
                break;
            case DOTS:
                for (int i = -1; i <= 1; i++) c.drawCircle(cx + i * h * 0.62f, cy, w * 1.15f, f);
                break;
            case MORE:
                c.drawCircle(cx, cy, h * 0.86f, s);
                for (int i = -1; i <= 1; i++) c.drawCircle(cx + i * h * 0.36f, cy, w * 0.85f, f);
                break;
            case BUBBLE:
                p.rewind();
                r.set(cx - h * 0.86f, cy - h * 0.76f, cx + h * 0.86f, cy + h * 0.5f);
                p.addRoundRect(r, h * 0.5f, h * 0.5f, Path.Direction.CW);
                p.moveTo(cx - h * 0.5f, cy + h * 0.36f);
                p.lineTo(cx - h * 0.62f, cy + h * 0.9f);
                p.lineTo(cx - h * 0.02f, cy + h * 0.46f);
                p.close();
                c.drawPath(p, f);
                break;
            case MIC_OFF:
                r.set(cx - h * 0.26f, cy - h * 0.86f, cx + h * 0.26f, cy + h * 0.16f);
                c.drawRoundRect(r, h * 0.26f, h * 0.26f, f);
                arc(c, cx, cy - h * 0.06f, h * 0.52f, 10, 160);
                c.drawLine(cx, cy + h * 0.46f, cx, cy + h * 0.86f, s);
                c.drawLine(cx - h * 0.8f, cy - h * 0.8f, cx + h * 0.8f, cy + h * 0.8f, s);
                break;
            case SPEAKER:
                poly(c, f, true, cx - h * 0.86f, cy - h * 0.28f, cx - h * 0.46f, cy - h * 0.28f, cx - h * 0.02f, cy - h * 0.72f,
                        cx - h * 0.02f, cy + h * 0.72f, cx - h * 0.46f, cy + h * 0.28f, cx - h * 0.86f, cy + h * 0.28f);
                arc(c, cx - h * 0.02f, cy, h * 0.42f, -48, 96);
                arc(c, cx - h * 0.02f, cy, h * 0.78f, -48, 96);
                break;
            case BT:
                poly(c, s, false, cx - h * 0.42f, cy - h * 0.42f, cx + h * 0.42f, cy + h * 0.42f, cx, cy + h * 0.86f,
                        cx, cy - h * 0.86f, cx + h * 0.42f, cy - h * 0.42f, cx - h * 0.42f, cy + h * 0.42f);
                break;
            case PAUSE:
                c.drawRoundRect(cx - h * 0.56f, cy - h * 0.7f, cx - h * 0.16f, cy + h * 0.7f, w, w, f);
                c.drawRoundRect(cx + h * 0.16f, cy - h * 0.7f, cx + h * 0.56f, cy + h * 0.7f, w, w, f);
                break;
            case STOP:
                c.drawRoundRect(cx - h * 0.56f, cy - h * 0.56f, cx + h * 0.56f, cy + h * 0.56f, w * 1.6f, w * 1.6f, f);
                break;
            case PLAY:
                poly(c, f, true, cx - h * 0.5f, cy - h * 0.72f, cx + h * 0.72f, cy, cx - h * 0.5f, cy + h * 0.72f);
                break;
            case NEXT:
            case PREV: {
                float k = g == NEXT ? 1 : -1;
                poly(c, f, true, cx - k * h * 0.9f, cy - h * 0.52f, cx - k * h * 0.06f, cy, cx - k * h * 0.9f, cy + h * 0.52f);
                poly(c, f, true, cx - k * h * 0.06f, cy - h * 0.52f, cx + k * h * 0.8f, cy, cx - k * h * 0.06f, cy + h * 0.52f);
                break;
            }
            case MERGE:
                poly(c, s, false, cx - h * 0.6f, cy + h * 0.8f, cx - h * 0.6f, cy + h * 0.3f, cx, cy - h * 0.2f, cx, cy - h * 0.8f);
                poly(c, s, false, cx + h * 0.6f, cy + h * 0.8f, cx + h * 0.6f, cy + h * 0.3f, cx, cy - h * 0.2f);
                poly(c, s, false, cx - h * 0.3f, cy - h * 0.5f, cx, cy - h * 0.84f, cx + h * 0.3f, cy - h * 0.5f);
                break;
            case SWAP:
            case SORT:
                c.drawLine(cx - h * 0.4f, cy - h * 0.76f, cx - h * 0.4f, cy + h * 0.76f, s);
                poly(c, s, false, cx - h * 0.74f, cy - h * 0.42f, cx - h * 0.4f, cy - h * 0.78f, cx - h * 0.06f, cy - h * 0.42f);
                c.drawLine(cx + h * 0.4f, cy - h * 0.76f, cx + h * 0.4f, cy + h * 0.76f, s);
                poly(c, s, false, cx + h * 0.06f, cy + h * 0.42f, cx + h * 0.4f, cy + h * 0.78f, cx + h * 0.74f, cy + h * 0.42f);
                break;
            case BACKSPACE:
                poly(c, s, true, cx - h * 0.96f, cy, cx - h * 0.36f, cy - h * 0.62f, cx + h * 0.9f, cy - h * 0.62f,
                        cx + h * 0.9f, cy + h * 0.62f, cx - h * 0.36f, cy + h * 0.62f);
                c.drawLine(cx - h * 0.02f, cy - h * 0.26f, cx + h * 0.5f, cy + h * 0.26f, s);
                c.drawLine(cx + h * 0.5f, cy - h * 0.26f, cx - h * 0.02f, cy + h * 0.26f, s);
                break;
            case PHONE:
            case PHONE_DOWN:
                if (phone == null) break;
                c.save();
                if (g == PHONE_DOWN) c.rotate(135, cx, cy);
                phone.setTint(color);
                phone.setBounds(Math.round(cx - h), Math.round(cy - h), Math.round(cx + h), Math.round(cy + h));
                phone.draw(c);
                c.restore();
                break;
            case BELL:
                p.rewind();
                p.moveTo(cx - h * 0.72f, cy + h * 0.46f);
                p.cubicTo(cx - h * 0.4f, cy + h * 0.1f, cx - h * 0.62f, cy - h * 0.82f, cx, cy - h * 0.82f);
                p.cubicTo(cx + h * 0.62f, cy - h * 0.82f, cx + h * 0.4f, cy + h * 0.1f, cx + h * 0.72f, cy + h * 0.46f);
                p.close();
                c.drawPath(p, f);
                c.drawCircle(cx, cy + h * 0.7f, h * 0.17f, f);
                break;
            case LIST:
                for (int i = -1; i <= 1; i++) {
                    float y = cy + i * h * 0.54f;
                    c.drawCircle(cx - h * 0.72f, y, w * 0.8f, f);
                    c.drawLine(cx - h * 0.34f, y, cx + h * 0.8f, y, s);
                }
                break;
            case VOICEMAIL:
                c.drawCircle(cx - h * 0.5f, cy, h * 0.36f, s);
                c.drawCircle(cx + h * 0.5f, cy, h * 0.36f, s);
                c.drawLine(cx - h * 0.5f, cy + h * 0.36f, cx + h * 0.5f, cy + h * 0.36f, s);
                break;
            case ARROW_IN:
            case ARROW_OUT: {
                float k = g == ARROW_OUT ? 1 : -1;
                s.setStrokeWidth(w * 1.2f);
                c.drawLine(cx - h * 0.5f, cy + h * 0.5f, cx + h * 0.5f, cy - h * 0.5f, s);
                poly(c, s, false, cx + k * h * 0.5f - k * h * 0.62f, cy - k * h * 0.5f, cx + k * h * 0.5f, cy - k * h * 0.5f,
                        cx + k * h * 0.5f, cy - k * h * 0.5f + k * h * 0.62f);
                break;
            }
            case COPY:
                c.drawRoundRect(cx - h * 0.3f, cy - h * 0.3f, cx + h * 0.8f, cy + h * 0.84f, w * 2, w * 2, s);
                poly(c, s, false, cx - h * 0.56f, cy + h * 0.4f, cx - h * 0.8f, cy + h * 0.4f, cx - h * 0.8f, cy - h * 0.84f,
                        cx + h * 0.4f, cy - h * 0.84f, cx + h * 0.4f, cy - h * 0.56f);
                break;
            case MUSIC:
                c.drawCircle(cx - h * 0.44f, cy + h * 0.56f, h * 0.26f, f);
                c.drawCircle(cx + h * 0.5f, cy + h * 0.36f, h * 0.26f, f);
                poly(c, s, false, cx - h * 0.2f, cy + h * 0.56f, cx - h * 0.2f, cy - h * 0.6f, cx + h * 0.74f, cy - h * 0.8f, cx + h * 0.74f, cy + h * 0.36f);
                break;
            case CALC:
                c.drawRoundRect(cx - h * 0.6f, cy - h * 0.86f, cx + h * 0.6f, cy + h * 0.86f, w * 2.4f, w * 2.4f, s);
                c.drawLine(cx - h * 0.28f, cy - h * 0.48f, cx + h * 0.28f, cy - h * 0.48f, s);
                for (int i = 0; i < 4; i++) c.drawCircle(cx + (i % 2 == 0 ? -1 : 1) * h * 0.24f, cy + (i / 2 == 0 ? 0.02f : 0.46f) * h, w * 0.8f, f);
                break;
            case FLAG:
                c.drawLine(cx - h * 0.56f, cy - h * 0.84f, cx - h * 0.56f, cy + h * 0.86f, s);
                poly(c, f, true, cx - h * 0.56f, cy - h * 0.78f, cx + h * 0.7f, cy - h * 0.78f, cx + h * 0.4f, cy - h * 0.34f,
                        cx + h * 0.7f, cy + h * 0.1f, cx - h * 0.56f, cy + h * 0.1f);
                break;
            case CALENDAR:
                c.drawRoundRect(cx - h * 0.8f, cy - h * 0.68f, cx + h * 0.8f, cy + h * 0.8f, w * 2.4f, w * 2.4f, s);
                c.drawLine(cx - h * 0.8f, cy - h * 0.24f, cx + h * 0.8f, cy - h * 0.24f, s);
                c.drawLine(cx - h * 0.4f, cy - h * 0.92f, cx - h * 0.4f, cy - h * 0.56f, s);
                c.drawLine(cx + h * 0.4f, cy - h * 0.92f, cx + h * 0.4f, cy - h * 0.56f, s);
                for (int i = 0; i < 6; i++) c.drawCircle(cx + (i % 3 - 1) * h * 0.4f, cy + (i / 3 == 0 ? 0.1f : 0.46f) * h, w * 0.8f, f);
                break;
            case EAR:
                r.set(cx - h * 0.5f, cy - h * 0.86f, cx + h * 0.5f, cy + h * 0.86f);
                c.drawRoundRect(r, h * 0.3f, h * 0.3f, s);
                c.drawLine(cx - h * 0.16f, cy - h * 0.56f, cx + h * 0.16f, cy - h * 0.56f, s);
                break;
            default:
                break;
        }
    }

    private static final LruCache<Long, Bitmap> stamps = new LruCache<>(48);

    /**
     * The same glyph from a picture that is made once: for what is drawn again in every frame of a scroll,
     * where strokes, circles and clips each cost the GPU's thread more than a whole row of text.
     * Only for sizes and colours that stay as they are.
     */
    static void stamp(Canvas c, int g, float cx, float cy, float size, int color) {
        int px = (int) Math.ceil(size * 1.2f) + 2;
        long key = (long) color << 32 | (long) g << 20 | Math.round(size * 8) & 0xFFFFF;
        Bitmap b = stamps.get(key);
        if (b == null) {
            b = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
            draw(new Canvas(b), g, px / 2f, px / 2f, size, color);
            b.prepareToDraw();
            stamps.put(key, b);
        }
        c.drawBitmap(b, Math.round(cx - px / 2f), Math.round(cy - px / 2f), U.bmp);
    }

    /** A round button face with a glyph, the building block of the in-call and island controls. */
    static void disc(Canvas c, int g, float cx, float cy, float rad, int fill, int ink) {
        f.setColor(fill);
        c.drawCircle(cx, cy, rad, f);
        draw(c, g, cx, cy, rad * 1.04f, ink);
    }

    private G() {}
}
