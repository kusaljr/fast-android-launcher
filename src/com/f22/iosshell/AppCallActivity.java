package com.f22.iosshell;

import android.app.PendingIntent;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Bundle;
import android.os.PowerManager;
import android.text.TextPaint;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

/**
 * A call from another app on the locked phone. Says which app, never who: that waits until the
 * phone is unlocked. Once answered, the app's own call screen takes over if it has one for the
 * keyguard; until then, and if not, this one stays with the time and a button to hang up.
 */
public final class AppCallActivity extends AppAct {
    static boolean visible;
    /** The newest one: a second call can come while the first one's screen is still being taken down. */
    private static AppCallActivity current;
    private boolean answered;
    private int returns;
    private AppCallView view;

    /** The app's own full-screen call, launched by the system alongside us, names the caller: stay in front of it. */
    private final Runnable back = () -> {
        if (!visible && !answered && AppCalls.ringing() != null && getSystemService(PowerManager.class).isInteractive()
                && ShellService.lockedDown(this)) AppCalls.show(this);
    };
    /** Answered, but no call came of it. */
    private final Runnable lost = () -> {
        if (call() == null) finishAndRemoveTask();
    };

    @Override
    boolean forceDark() {
        return true;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        getWindow().setBackgroundDrawable(null); // the page paints every pixel: no second layer under it
        root.setOnApplyWindowInsetsListener(null); // edge to edge
        view = new AppCallView(this);
        pushNow(view);
        current = this;
        AppCalls.listener = this::changed;
        changed();
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        ui.removeCallbacks(back);
        changed();
        Island.sync();
    }

    @Override
    protected void onStop() {
        if (current == this) visible = false;
        super.onStop();
        if (isFinishing()) return;
        if (answered) finishAndRemoveTask();
        else if (returns++ < 3) ui.postDelayed(back, 200);
        Island.sync();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        if (current == this) {
            current = null;
            AppCalls.listener = null;
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        // Locked it keeps ringing; leaving takes answering, declining or the power button, as on iOS.
        if (!view.hidden) finishAndRemoveTask();
    }

    /** The call this screen is about. */
    private AppCalls.C call() {
        AppCalls.C c = AppCalls.ringing();
        return c == null && answered ? AppCalls.ongoing() : c;
    }

    private void changed() {
        AppCalls.C c = call();
        if (c != null) {
            view.bind(c, AppCalls.locked(this), answered);
        } else if (!answered) {
            finishAndRemoveTask();
        } else { // between "ringing" going and "under way" coming there may be nothing
            ui.removeCallbacks(lost);
            ui.postDelayed(lost, view.live ? 0 : 3000);
        }
    }

    void answer() {
        AppCalls.C c = AppCalls.ringing();
        if (c == null) return;
        answered = true;
        view.bind(c, view.hidden, true);
        AppCalls.send(c, c.answer);
    }

    /** Decline, or hang up. */
    void end() {
        AppCalls.C c = call();
        PendingIntent pi = c == null ? null : c.ringing ? c.decline : c.end;
        if (pi != null) AppCalls.send(c, pi); // without such a button there is only leaving the screen
        finishAndRemoveTask();
    }
}

/** Every moving value comes from calls.rs, one call a frame; drawing allocates nothing while it rings. */
final class AppCallView extends View {
    private static final int RED = 0xFFFF3B30, GREEN = 0xFF34C759;
    private final AppCallActivity a;
    private final float d = U.d;
    private final float[] state = new float[7], f = new float[10];
    private final Paint pic = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG), ring = new Paint(Paint.ANTI_ALIAS_FLAG),
            fill = new Paint(Paint.ANTI_ALIAS_FLAG), wall = new Paint(Paint.FILTER_BITMAP_FLAG), scrim = new Paint();
    private final TextPaint small = text(18, 0xCCFFFFFF), big = text(34, 0xFFFFFFFF), note = text(15, 0x99FFFFFF),
            hint = text(21, 0xFFFFFFFF), label = text(16, 0xE6FFFFFF);
    private final Matrix m = new Matrix();
    private final RectF full = new RectF();
    private final LinearGradient shine;
    private Bitmap frost, shown;

    boolean hidden = true, live;
    private boolean taken, sliding, pressing;
    private float drag = -1, downX, left, right, kr, y0, avY, avR;
    private String title = "", kind = "", under = "";
    private AppCalls.C call;
    private long last, second = -1;

    AppCallView(AppCallActivity act) {
        super(act);
        a = act;
        // A band of light 90 dp wide, moved across the hint by its matrix.
        shine = new LinearGradient(-45 * d, 0, 45 * d, 0, new int[] {0x73FFFFFF, 0xFFFFFFFF, 0x73FFFFFF}, null, Shader.TileMode.CLAMP);
        hint.setShader(shine);
    }

    private static TextPaint text(float dp, int color) {
        TextPaint p = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        p.setTextSize(dp * U.d);
        p.setTypeface(U.regular);
        p.setColor(color);
        p.setTextAlign(Paint.Align.CENTER);
        return p;
    }

    void bind(AppCalls.C c, boolean locked, boolean answered) {
        call = c;
        hidden = locked;
        taken = answered;
        live = answered && !c.ringing;
        title = hidden ? c.app : c.name;
        String what = c.video ? "video call" : "call";
        kind = answered ? live ? "" : "Connecting\u2026" : hidden ? "Incoming " + what : c.app + " " + what;
        under = hidden ? "Caller hidden while locked" : "";
        second = -1;
        Bitmap b = hidden || c.face == null ? c.icon : c.face;
        if (b != shown) {
            shown = b;
            pic.setShader(b == null ? null : new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
        }
        fit();
        invalidate();
    }

    private void fit() {
        big.setTextSize(34 * d);
        float w = big.measureText(title), max = getWidth() - 48 * d;
        if (max > 0 && w > max) big.setTextSize(Math.max(18 * d, 34 * d * max / w));
        if (shown != null) {
            m.setScale(2 * avR / shown.getWidth(), 2 * avR / shown.getHeight());
            m.postTranslate(-avR, -avR); // drawn around the origin
            pic.getShader().setLocalMatrix(m);
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        full.set(0, 0, w, h);
        left = 30 * d;
        right = w - left;
        kr = 34 * d;
        y0 = h - 150 * d;
        avR = 58 * d;
        avY = h * 0.4f;
        frost = LockWall.frost();
        scrim.setShader(frost != null
                ? new LinearGradient(0, 0, 0, h, new int[] {0x73000000, 0x59000000, 0x99000000}, null, Shader.TileMode.CLAMP)
                : new LinearGradient(0, 0, 0, h, new int[] {0xFF2A3848, 0xFF151B24, 0xFF07090C}, null, Shader.TileMode.CLAMP));
        fit();
    }

    @Override
    protected void onDraw(Canvas c) {
        long now = getDrawingTime();
        float dt = last == 0 ? 0 : (now - last) * 1e-3f;
        last = now;
        boolean moving = Core.nativeCallFrame(state, drag, taken ? 1 : 0, dt, f) != 0;
        final float w = getWidth(), cx = w / 2, in = f[7], rise = f[8] * 26 * d, on = f[9], top = 96 * d + rise;

        if (frost != null) c.drawBitmap(frost, null, full, wall);
        c.drawRect(full, scrim);

        if (live && call.since != 0) {
            long s = (System.currentTimeMillis() - call.since) / 1000;
            if (s != second) {
                second = s;
                kind = AppCalls.elapsed(call);
            }
        }
        draw(c, kind, cx, top, small, 0xCC, in);
        draw(c, title, cx, top + 44 * d, big, 0xFF, in);
        draw(c, under, cx, top + 72 * d, note, 0x99, in);

        c.save();
        c.translate(cx, avY + rise);
        for (int i = 3; i <= 5; i += 2) {
            if (f[i + 1] <= 0.002f) continue;
            ring.setColor(U.alpha(0xFFFFFFFF, f[i + 1] * in));
            c.drawCircle(0, 0, avR * f[i], ring);
        }
        if (shown != null) {
            pic.setAlpha(Math.round(255 * in));
            c.drawCircle(0, 0, avR, pic);
        }
        c.restore();

        float show = in * (1 - on);
        if (show > 0.002f) { // slide to answer, as for a SIM call on the locked phone
            float bar = kr + 4 * d, kx = left + bar + (right - left - 2 * bar) * f[0];
            fill.setColor(U.alpha(0xFFFFFFFF, 0.2f * show));
            c.drawRoundRect(left, y0 - bar, right, y0 + bar, bar, bar, fill);
            if (f[1] > 0.002f) {
                m.setTranslate(left + (right - left) * f[2], 0);
                shine.setLocalMatrix(m);
                hint.setAlpha(Math.round(255 * f[1] * in));
                c.drawText("slide to answer", cx + kr * 0.6f, y0 + 7 * d, hint);
            }
            G.disc(c, G.PHONE, kx, y0, kr, U.alpha(0xFFFFFFFF, show), U.alpha(GREEN, show));
            draw(c, "Decline", cx, y0 + 82 * d, label, pressing ? 0x80 : 0xE6, show);
        }
        if (on > 0.002f) {
            G.disc(c, G.PHONE_DOWN, cx, y0, kr * (0.8f + 0.2f * on), U.alpha(RED, on * (pressing ? 0.6f : 1)), U.alpha(0xFFFFFFFF, on));
            draw(c, "End", cx, y0 + 62 * d, label, 0xE6, on);
        }

        // Ringing, light and rings never rest. On the call only the seconds change.
        if (moving || !taken) postInvalidateOnAnimation();
        else if (live) postInvalidateDelayed(250);
    }

    private static void draw(Canvas c, String s, float x, float y, TextPaint p, int alpha, float k) {
        if (s.isEmpty()) return;
        p.setAlpha(Math.round(alpha * k));
        c.drawText(s, x, y, p);
    }

    private boolean onButton(MotionEvent e) {
        float dx = Math.abs(e.getX() - getWidth() / 2f), dy = e.getY() - y0;
        return taken ? dx < kr * 1.2f && Math.abs(dy) < kr * 1.2f : dx < 80 * d && Math.abs(dy - 77 * d) < 30 * d;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        boolean up = false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = e.getX() - f[0] * (right - left - 2 * kr - 8 * d); // may catch it on its way back
                sliding = !taken && Math.abs(e.getY() - y0) < 44 * d && Math.abs(e.getX() - left - kr - (e.getX() - downX)) < 52 * d;
                pressing = !sliding && onButton(e);
                break;
            case MotionEvent.ACTION_MOVE:
                pressing &= onButton(e);
                break;
            case MotionEvent.ACTION_UP:
                up = true;
            default:
                break;
        }
        if (sliding) drag = U.clamp((e.getX() - downX) / (right - left - 2 * kr - 8 * d), 0, 1);
        if (up || e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            if (sliding && up && Core.nativeCallRelease(drag, state[1]) != 0) {
                performHapticFeedback(HapticFeedbackConstants.CONFIRM);
                a.answer();
            } else if (pressing && up) {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                a.end();
            }
            sliding = pressing = false;
            drag = -1;
        }
        invalidate();
        return true;
    }
}
