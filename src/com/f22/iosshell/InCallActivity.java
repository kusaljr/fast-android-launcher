package com.f22.iosshell;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.telecom.Call;
import android.telecom.CallAudioState;
import android.telecom.PhoneAccountHandle;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;

/**
 * The full-screen call: slide (locked) or tap to answer, then the six round controls and the red
 * button. It is only what the user sees when the phone was locked or they tapped into the call;
 * otherwise the Dynamic Island carries it, and Back or Home hands the call back to the Island.
 */
public final class InCallActivity extends AppAct {
    static boolean visible;
    private static InCallActivity inst;
    private CallView view;
    private Call asked;
    private final Runnable gone = this::finish;

    @Override
    boolean forceDark() {
        return true;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        inst = this;
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        // The backdrop belongs to the window, so it also runs under the status and gesture bars.
        getWindow().setBackgroundDrawable(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[] {0xFF2A3848, 0xFF151B24, 0xFF07090C}));
        view = new CallView(this);
        pushNow(view);
        if (CallService.current() == null) finish();
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        CallService.listener = this::changed;
        changed();
        Island.sync();
    }

    @Override
    protected void onStop() {
        visible = false;
        CallService.listener = null;
        ui.removeCallbacks(gone);
        super.onStop();
        Island.sync();
        if (CallService.current() == null) finish();
    }

    @Override
    protected void onDestroy() {
        if (inst == this) inst = null;
        super.onDestroy();
    }

    /** The last call ended while the screen was in the background: nothing left to come back to. */
    static void close() {
        InCallActivity a = inst;
        if (a != null && !visible) a.finish();
    }

    @Override
    public void onBackPressed() {
        if (sheet != null) sheet.dismiss();
        else if (view.keypad) view.keypad(false);
        else moveTaskToBack(true);
    }

    /** Something about the calls changed. With none left, "call ended" lingers a moment. */
    void changed() {
        Call c = CallService.current();
        ui.removeCallbacks(gone);
        if (c == null || CallService.state(c) == Call.STATE_DISCONNECTED && CallService.calls.size() <= 1) {
            if (sheet != null) sheet.dismiss();
            view.ended = true;
            ui.postDelayed(gone, c == null && view.name.isEmpty() ? 0 : 1100);
        } else {
            view.ended = false;
            if (CallService.state(c) == Call.STATE_SELECT_PHONE_ACCOUNT && asked != c) {
                asked = c;
                pickSim(c);
            }
        }
        view.sync();
    }

    private void pickSim(final Call c) {
        final ArrayList<PhoneAccountHandle> accounts = CallService.accounts(c);
        if (accounts.isEmpty()) return;
        String[] names = new String[accounts.size()];
        for (int i = 0; i < names.length; i++) names[i] = CallService.accountLabel(this, accounts.get(i));
        Sheet.actions(this, "Call with", names, -1, -1, k -> c.phoneAccountSelected(accounts.get(k), false));
    }

    void audio() {
        final int routes = CallService.routes(), cur = CallService.route();
        if ((routes & CallAudioState.ROUTE_BLUETOOTH) == 0) {
            CallService.speaker();
            return;
        }
        final int[] r = {CallAudioState.ROUTE_WIRED_OR_EARPIECE, CallAudioState.ROUTE_SPEAKER, CallAudioState.ROUTE_BLUETOOTH};
        int on = cur == CallAudioState.ROUTE_SPEAKER ? 1 : cur == CallAudioState.ROUTE_BLUETOOTH ? 2 : 0;
        Sheet.actions(this, "Audio", new String[] {(routes & CallAudioState.ROUTE_WIRED_HEADSET) != 0 ? "Headphones" : "Phone", "Speaker", "Bluetooth"},
                -1, on, k -> CallService.route(r[k]));
    }

    void message() {
        final String[] t = {"Sorry, I can\u2019t talk right now.", "I\u2019m on my way.", "Can I call you later?"};
        Sheet.actions(this, "Respond with", t, -1, -1, k -> CallService.decline(t[k]));
    }

    void remind() {
        final Call c = CallService.ringing();
        if (c == null) return;
        final String number = CallService.number(c), name = CallService.name(this, c);
        final Context app = getApplicationContext();
        Sheet.actions(this, "Remind Me", new String[] {"In 10 minutes", "In 1 hour"}, -1, -1, k -> {
            if (!number.isEmpty()) CallService.remind(app, number, name, k == 0 ? 10 : 60);
            CallService.decline(null);
        });
    }

    void phone(int tab) {
        Tel.open(this, new Intent(this, PhoneActivity.class).putExtra("tab", tab));
    }

    boolean locked() {
        return getSystemService(KeyguardManager.class).isKeyguardLocked() || LockController.covering();
    }
}

/** Everything on the call screen, drawn on one canvas. */
final class CallView extends View {
    private static final int MUTE = 1, KEYS = 2, AUDIO = 3, ADD = 4, HOLD = 5, CONTACTS = 6, END = 7, ACCEPT = 8,
            DECLINE = 9, REMIND = 10, MESSAGE = 11, HIDE = 12, DTMF = 100;
    private static final String PAD = "123456789*0#";

    private final InCallActivity a;
    String name = "";
    private String status = "", sub = "";
    private Person person;
    boolean ended, keypad;
    private final StringBuilder typed = new StringBuilder();
    // hit regions of the current frame
    private final float[] hx = new float[24], hy = new float[24], hr = new float[24];
    private final int[] hid = new int[24];
    private int hn, pressed;
    // slide to answer
    private final float[] slide = Anim.make(0, 300, 1);
    private boolean sliding, slider;
    private float slideL, slideR, slideY, slideDown;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            invalidate();
            postDelayed(this, 500);
        }
    };

    CallView(InCallActivity act) {
        super(act);
        a = act;
    }

    void keypad(boolean on) {
        keypad = on;
        invalidate();
    }

    void sync() {
        invalidate();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        tick.run();
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(tick);
        super.onDetachedFromWindow();
    }

    private void btn(Canvas c, int id, int g, String label, float cx, float cy, float rad, int fill, int ink, boolean enabled) {
        float al = !enabled ? 0.35f : pressed == id ? 0.6f : 1;
        G.disc(c, g, cx, cy, rad, U.alpha(fill, (fill >>> 24) / 255f * al), U.alpha(ink, al));
        if (label != null) {
            Ui.font(13, U.regular, U.alpha(0xFFFFFFFF, enabled ? 1 : 0.4f), Paint.Align.CENTER);
            c.drawText(label, cx, cy + rad + 20 * U.d, Ui.tp);
        }
        if (enabled && hn < hid.length) {
            hx[hn] = cx;
            hy[hn] = cy;
            hr[hn] = rad + 10 * U.d;
            hid[hn++] = id;
        }
    }

    private void toggle(Canvas c, int id, int g, String label, float cx, float cy, float rad, boolean on, boolean enabled) {
        btn(c, id, g, label, cx, cy, rad, on ? 0xFFFFFFFF : 0x38FFFFFF, on ? 0xFF000000 : 0xFFFFFFFF, enabled);
    }

    @Override
    protected void onDraw(Canvas c) {
        final float d = U.d, w = getWidth(), h = getHeight();
        hn = 0;
        slider = false;

        Call ring = CallService.ringing(), cur = CallService.current(), act = CallService.active(), held = CallService.held();
        int st = cur == null ? Call.STATE_DISCONNECTED : CallService.state(cur);
        if (cur != null) {
            name = CallService.name(a, cur);
            person = CallService.person(a, cur);
            String num = CallService.number(cur);
            sub = person != null && !person.name.isEmpty() ? Tel.pretty(num) : "";
            switch (st) {
                case Call.STATE_RINGING: status = act != null || held != null ? "call waiting" : "incoming call"; break;
                case Call.STATE_ACTIVE: status = Core.time(Math.max(0, CallService.elapsed(cur)), Core.FMT_CALL); break;
                case Call.STATE_HOLDING: status = "on hold"; break;
                case Call.STATE_DISCONNECTING:
                case Call.STATE_DISCONNECTED: status = "call ended"; break;
                case Call.STATE_SELECT_PHONE_ACCOUNT: status = "choose a SIM"; break;
                default: status = "calling\u2026"; break;
            }
        }
        if (ended) status = "call ended";

        // who
        float top = 64 * d;
        if (act != null && held != null && ring == null) {
            Ui.font(14, U.medium, 0x99FFFFFF, Paint.Align.CENTER);
            c.drawText("ON HOLD  \u00B7  " + CallService.name(a, held), w / 2, 40 * d, Ui.tp);
        }
        boolean pad = keypad && ring == null && !ended;
        Ui.font(18, U.regular, 0xB3FFFFFF, Paint.Align.CENTER);
        c.drawText(pad && typed.length() > 0 ? name : status, w / 2, top + 14 * d, Ui.tp);
        String big = pad && typed.length() > 0 ? typed.toString() : name;
        Ui.font(34, U.regular, 0xFFFFFFFF, Paint.Align.CENTER);
        float tw = Ui.tp.measureText(big), max = w - 48 * d;
        if (tw > max) {
            if (pad) big = big.substring(Math.max(0, big.length() - Ui.tp.breakText(big, false, max, null)));
            else Ui.tp.setTextSize(Math.max(20 * d, 34 * d * max / tw));
        }
        c.drawText(big, w / 2, top + 58 * d, Ui.tp);
        if (!pad && !sub.isEmpty()) {
            Ui.font(16, U.regular, 0x99FFFFFF, Paint.Align.CENTER);
            c.drawText(sub, w / 2, top + 86 * d, Ui.tp);
        }

        float endY = h - 104 * d, R = 38 * d;
        if (ring != null && !ended) {
            // ── incoming ──
            Ui.avatar(c, w / 2, top + 190 * d, 58 * d, person != null ? Ui.initials(person.name) : "", person != null ? Tel.photo(a, person.photo) : null);
            float my = endY - 128 * d;
            mini(c, REMIND, G.ALARM, "Remind Me", w * 0.25f, my);
            mini(c, MESSAGE, G.BUBBLE, "Message", w * 0.75f, my);
            if (a.locked()) {
                slider = true;
                slideL = 30 * d;
                slideR = w - 30 * d;
                slideY = endY;
                float kr = 34 * d, travel = slideR - slideL - 2 * kr - 8 * d, kx = slideL + 4 * d + kr + travel * U.clamp(slide[0], 0, 1);
                Ui.fill.setColor(0x33FFFFFF);
                c.drawRoundRect(slideL, endY - kr - 4 * d, slideR, endY + kr + 4 * d, kr + 4 * d, kr + 4 * d, Ui.fill);
                // The hint sweeps like the iOS shimmer: brightness travels along the text.
                float ph = (android.os.SystemClock.uptimeMillis() % 2200) / 2200f;
                Ui.font(20, U.regular, U.alpha(0xFFFFFFFF, (0.45f + 0.35f * (float) Math.sin(ph * 6.2832f)) * (1 - U.clamp(slide[0] * 3, 0, 1))), Paint.Align.CENTER);
                c.drawText("slide to answer", (slideL + slideR) / 2 + kr * 0.6f, endY + 7 * d, Ui.tp);
                G.disc(c, G.PHONE, kx, endY, kr, 0xFFFFFFFF, 0xFF34C759);
                Ui.font(16, U.regular, U.alpha(0xFFFFFFFF, pressed == DECLINE ? 0.5f : 0.9f), Paint.Align.CENTER);
                c.drawText("Decline", w / 2, endY + 76 * d, Ui.tp);
                hx[hn] = w / 2;
                hy[hn] = endY + 70 * d;
                hr[hn] = 34 * d;
                hid[hn++] = DECLINE;
                postInvalidateDelayed(48);
            } else {
                btn(c, DECLINE, G.PHONE_DOWN, "Decline", w * 0.25f, endY, R, 0xFFFF3B30, 0xFFFFFFFF, true);
                btn(c, ACCEPT, G.PHONE, "Accept", w * 0.75f, endY, R, 0xFF34C759, 0xFFFFFFFF, true);
            }
            return;
        }

        boolean live = !ended && cur != null && st != Call.STATE_DISCONNECTED && st != Call.STATE_DISCONNECTING;
        float gx = Math.min(104 * d, (w - 48 * d) / 3), cx0 = w / 2 - gx;
        if (pad) {
            // ── DTMF pad ──
            float r = 34 * d, gy = 82 * d, y0 = endY - 4 * gy - 14 * d;
            for (int i = 0; i < 12; i++) {
                float cx = cx0 + (i % 3) * gx, cy = y0 + (i / 3) * gy;
                Ui.fill.setColor(pressed == DTMF + i ? 0x77FFFFFF : 0x38FFFFFF);
                c.drawCircle(cx, cy, r, Ui.fill);
                char ch = PAD.charAt(i);
                Ui.font(ch == '*' ? 40 : 30, U.regular, 0xFFFFFFFF, Paint.Align.CENTER);
                c.drawText(PAD, i, i + 1, cx, cy + (ch == '*' ? 21 : 11) * d, Ui.tp);
                hx[hn] = cx;
                hy[hn] = cy;
                hr[hn] = r + 6 * d;
                hid[hn++] = DTMF + i;
            }
            Ui.font(17, U.regular, U.alpha(0xFFFFFFFF, pressed == HIDE ? 0.5f : 1), Paint.Align.CENTER);
            c.drawText("Hide", cx0 + 2 * gx, endY + 6 * d, Ui.tp);
            hx[hn] = cx0 + 2 * gx;
            hy[hn] = endY;
            hr[hn] = 36 * d;
            hid[hn++] = HIDE;
        } else {
            // ── the six controls ──
            float gy = 118 * d, y0 = endY - 2 * gy - 28 * d;
            int route = CallService.route();
            boolean bt = (CallService.routes() & CallAudioState.ROUTE_BLUETOOTH) != 0;
            boolean two = act != null && held != null;
            boolean canHold = cur != null && (st == Call.STATE_HOLDING || cur.getDetails().can(Call.Details.CAPABILITY_HOLD));
            toggle(c, MUTE, G.MIC_OFF, "Mute", cx0, y0, R, CallService.muted(), live);
            toggle(c, KEYS, G.KEYPAD, "Keypad", cx0 + gx, y0, R, false, live && st == Call.STATE_ACTIVE);
            toggle(c, AUDIO, route == CallAudioState.ROUTE_BLUETOOTH ? G.BT : G.SPEAKER, bt ? "Audio" : "Speaker", cx0 + 2 * gx, y0, R,
                    route == CallAudioState.ROUTE_SPEAKER || route == CallAudioState.ROUTE_BLUETOOTH, live);
            if (two && CallService.canMerge()) toggle(c, ADD, G.MERGE, "Merge Calls", cx0, y0 + gy, R, false, live);
            else toggle(c, ADD, G.PLUS, "Add Call", cx0, y0 + gy, R, false, live && st == Call.STATE_ACTIVE && !two);
            if (two) toggle(c, HOLD, G.SWAP, "Swap", cx0 + gx, y0 + gy, R, false, live);
            else toggle(c, HOLD, G.PAUSE, "Hold", cx0 + gx, y0 + gy, R, st == Call.STATE_HOLDING, live && canHold && (st == Call.STATE_ACTIVE || st == Call.STATE_HOLDING));
            toggle(c, CONTACTS, G.PERSON, "Contacts", cx0 + 2 * gx, y0 + gy, R, false, live);
        }
        btn(c, END, G.PHONE_DOWN, null, w / 2, endY, R, 0xFFFF3B30, 0xFFFFFFFF, live);
    }

    private void mini(Canvas c, int id, int g, String label, float cx, float cy) {
        float al = pressed == id ? 0.5f : 1;
        G.draw(c, g, cx, cy, 24 * U.d, U.alpha(0xFFFFFFFF, al));
        Ui.font(13, U.regular, U.alpha(0xFFFFFFFF, al), Paint.Align.CENTER);
        c.drawText(label, cx, cy + 30 * U.d, Ui.tp);
        hx[hn] = cx;
        hy[hn] = cy + 8 * U.d;
        hr[hn] = 40 * U.d;
        hid[hn++] = id;
    }

    private int hit(float x, float y) {
        for (int i = 0; i < hn; i++) {
            float dx = x - hx[i], dy = y - hy[i];
            if (dx * dx + dy * dy <= hr[i] * hr[i]) return hid[i];
        }
        return 0;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (slider && Math.abs(y - slideY) < U.dp(44) && x < slideL + (slideR - slideL) * 0.4f) {
                    sliding = true;
                    slideDown = x;
                    return true;
                }
                pressed = hit(x, y);
                if (pressed >= DTMF) {
                    char ch = PAD.charAt(pressed - DTMF);
                    typed.append(ch);
                    CallService.dtmf(ch);
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                }
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (sliding) {
                    Anim.snap(slide, U.clamp((x - slideDown) / (slideR - slideL - U.dp(76)), 0, 1));
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (sliding) {
                    sliding = false;
                    if (slide[0] > 0.82f && e.getActionMasked() == MotionEvent.ACTION_UP) {
                        performHapticFeedback(HapticFeedbackConstants.CONFIRM);
                        CallService.answer();
                        Anim.snap(slide, 0);
                    } else {
                        Anim.to(this, slide, 0);
                    }
                    return true;
                }
                int id = pressed;
                pressed = 0;
                invalidate();
                if (id == 0 || id >= DTMF || e.getActionMasked() != MotionEvent.ACTION_UP || hit(x, y) != id) return true;
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                switch (id) {
                    case MUTE: CallService.mute(!CallService.muted()); break;
                    case KEYS: keypad(true); break;
                    case HIDE: keypad(false); break;
                    case AUDIO: a.audio(); break;
                    case ADD:
                        if (CallService.held() != null && CallService.canMerge()) CallService.merge();
                        else a.phone(3);
                        break;
                    case HOLD:
                        if (CallService.active() != null && CallService.held() != null) CallService.swap();
                        else CallService.hold();
                        break;
                    case CONTACTS: a.phone(2); break;
                    case END: CallService.end(); break;
                    case ACCEPT: CallService.answer(); break;
                    case DECLINE: CallService.decline(null); break;
                    case REMIND: a.remind(); break;
                    case MESSAGE: a.message(); break;
                    default: break;
                }
                return true;
            }
            default:
                return true;
        }
    }
}
