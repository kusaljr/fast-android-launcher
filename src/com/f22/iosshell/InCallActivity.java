package com.f22.iosshell;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.telecom.Call;
import android.telecom.CallAudioState;
import android.telecom.PhoneAccountHandle;
import android.view.Choreographer;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.RoundedCorner;
import android.view.View;

import java.util.ArrayList;

/**
 * The full-screen call: whoever it is as a drop of liquid, or their picture over the whole screen, slide
 * (locked) or tap to answer, then the six round controls and the red button. It is only what the user sees
 * when the phone was locked or they tapped into the call; otherwise the Dynamic Island carries it.
 *
 * The two are one thing. The screen pours out of the Island, from exactly the shape it has at that moment,
 * and Back draws it in again (Island.lend and borrow); Home flies it there (Flight). For that its window
 * has nothing of its own behind the shape. Over the Lock Screen there is no Island: there it fills its window.
 */
public final class InCallActivity extends AppAct {
    static boolean visible;
    private static InCallActivity inst;
    private CallView view;
    private Call asked;
    private boolean solid;
    private final Runnable gone = () -> view.leave(this::finish);

    @Override
    boolean forceDark() {
        return true;
    }

    @Override
    boolean bleed() {
        return true;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        overridePendingTransition(0, 0);
        inst = this;
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        getWindow().setBackgroundDrawable(new ColorDrawable(0));
        view = new CallView(this);
        pushNow(view);
        if (CallService.current() == null) finish();
    }

    @Override
    protected void onStart() {
        super.onStart();
        boolean lock = locked();
        solid = lock;
        setTranslucent(!lock); // a swipe Home may have left it otherwise
        view.arrive(!lock);
        visible = true;
        CallService.listener = this::changed;
        CallRecorder.setListener(view::invalidate);
        changed();
        Island.sync();
    }

    @Override
    protected void onStop() {
        visible = false;
        CallService.listener = null;
        CallRecorder.setListener(null);
        ui.removeCallbacks(gone);
        view.rest();
        super.onStop();
        Island.sync();
        if (CallService.current() == null) finish();
    }

    @Override
    protected void onDestroy() {
        if (inst == this) inst = null;
        super.onDestroy();
    }

    @Override
    public void finish() {
        super.finish();
        overridePendingTransition(0, 0);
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
        else view.leave(() -> moveTaskToBack(true));
    }

    /** Something about the calls changed. With none left, "call ended" lingers a moment. */
    void changed() {
        Call c = CallService.current();
        ui.removeCallbacks(gone);
        if (c == null || CallService.state(c) == Call.STATE_DISCONNECTED && CallService.calls.size() <= 1) {
            if (sheet != null) sheet.dismiss();
            view.ended = true;
            ui.postDelayed(gone, c == null && view.name.isEmpty() ? 0 : 1000);
        } else {
            view.ended = false;
            if (CallService.state(c) == Call.STATE_SELECT_PHONE_ACCOUNT && asked != c) {
                asked = c;
                pickSim(c);
            }
        }
        view.sync();
    }

    /** Home is about to come: not from behind this window, where it can be seen already, but after its first frame. */
    void solid(boolean on) {
        if (solid || view.leaving()) return;
        setTranslucent(!on);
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

/** Everything on the call screen, drawn on one canvas. What moves is worked out in Rust (phone.rs). */
final class CallView extends View implements Edge, Choreographer.FrameCallback {
    private static final int MUTE = 1, KEYS = 2, AUDIO = 3, ADD = 4, HOLD = 5, CONTACTS = 6, END = 7, ACCEPT = 8,
            DECLINE = 9, REMIND = 10, MESSAGE = 11, HIDE = 12, REC = 13, DTMF = 100;
    private static final String PAD = "123456789*0#";
    private static final String[] LETTERS = {"", "A B C", "D E F", "G H I", "J K L", "M N O", "P Q R S", "T U V", "W X Y Z", "", "+", ""};
    private static final int WHITE = 0xFFFFFFFF, BLACK = 0xFF000000, CLEAR = 0x2EFFFFFF, RED = 0xF2FF3B30, GREEN = 0xF530D158;
    /** What there is to press, besides the red button. */
    private static final int NOTHING = 0, RINGING = 1, CONTROLS = 2, DIGITS = 3;

    /** f = the shape {left, top, right, bottom}; g = {radius, black, shade behind, light on the edge}; m = {lower edge, sides, 1 dp}. */
    private static final String SKIN =
            "uniform shader back; uniform float4 f; uniform float4 g; uniform float3 m;"
            + "half4 main(float2 p) {"
            + "  float2 c = (f.xy + f.zw) * 0.5, h = (f.zw - f.xy) * 0.5, q = (p - c) / h;"
            + "  float2 e = abs(p - c) - h + g.x;"
            + "  float d = length(max(e, 0.0)) + min(max(e.x, e.y), 0.0) - g.x;"
            + "  float2 s = clamp(q, -1.0, 1.0);"
            + "  float low = max(s.y, 0.0);"
            + "  d -= m.x * low * low * (0.35 + 0.65 * cos(3.14159 * s.x)) + m.y * s.x * s.x * cos(1.5708 * s.y);"
            + "  float v = clamp(0.5 - d, 0.0, 1.0);"
            + "  if (v <= 0.0) return half4(0.0, 0.0, 0.0, g.z);"
            + "  float3 k = float3(back.eval(p).rgb) * (1.0 - g.y);"
            + "  k += float3(0.55, 0.85, 0.65) * g.w * smoothstep(-1.8 * m.z, -0.4 * m.z, d);"
            + "  return half4(float4(k * v, v + g.z * (1.0 - v))); }";

    private final InCallActivity a;
    String name = "";
    private String status = "", sub = "";
    private Person person;
    boolean ended, keypad;
    private final StringBuilder typed = new StringBuilder();
    private int insetT, insetB;
    // hit regions of the current frame
    private final float[] hx = new float[24], hy = new float[24], hr = new float[24];
    private final int[] hid = new int[24];
    private int hn, pressed;
    /** How far each button is pressed in and, for those that stay so, switched on. Digits follow from KEY0. */
    private static final int KEY0 = 16;
    private final float[][] press = new float[KEY0 + 12][], lit = new float[KEY0][];
    // slide to answer
    private final float[] slide = Anim.make(0, 300, 1);
    private boolean sliding, slider;
    private float slideL, slideR, slideY, slideDown;
    private Shader shine;

    // who it is
    private final Liquid glass = new Liquid(0).look(12, 14, 1.3f);
    private final Faces.Drop drop = new Faces.Drop();
    private Faces.Backdrop back, before;
    /** How far the backdrop has come up over what was there, 0..1. */
    private float seen = 1;
    private final Faces.Made made = this::backdrop;
    private Shader plain, shade;
    private int plainOf;
    private final Paint fill = new Paint(Paint.FILTER_BITMAP_FLAG), flat = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Matrix m = new Matrix();
    /** The drop: middle, radius; 1 while it rings, which is where the red and the green button part. */
    private final float[] dropY = Anim.make(0, 150, 0.74f), dropR = Anim.make(0, 170, 0.62f), apart = Anim.make(0, 210, 0.76f);
    private boolean placed;
    private float amp, time;

    // the buttons that are there, and those before them, on their way out
    private int set = NOTHING, old = NOTHING;
    private float popT = 9;
    /** The red button was not there before: it springs up like the others. */
    private boolean redNew;
    private final float[] pops = new float[13], none = new float[13];
    /** How much of the screen's own contents is there: 0 while its shape is still the Island's. */
    private float here = 1;

    // out of the Island and back
    private final float[] pour = new float[4], geo = new float[8], out = new float[13], nest = new float[Island.NEST];
    private boolean pouring, framing, told;
    /** The shape as one small GPU program: as a path that changes with every frame it cost more than all the rest. */
    private final RuntimeShader skin = Liquid.ON ? new RuntimeShader(SKIN) : null;
    private final Paint pane = new Paint();
    private boolean dressed;
    private float target = 1;
    private Runnable then;
    private long last;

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
        for (int i = 0; i < press.length; i++) press[i] = Anim.make(0, 620, 0.5f);
        for (int i = 0; i < lit.length; i++) lit[i] = Anim.make(0, 420, 1);
    }

    @Override
    public void edges(int top, int bottom, int ime) {
        insetT = top;
        insetB = bottom;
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

    // ───────────────────────── coming and going ─────────────────────────

    /** The window is about to show: out of the Island, if there is one. */
    void arrive(boolean free) {
        pouring = free && Island.lend(nest);
        told = !pouring;
        target = 1;
        then = null;
        java.util.Arrays.fill(pour, 0);
        here = pouring ? 0 : 1;
        placed = false;
        old = set = NOTHING;
        frames();
    }

    /** Back into the Island, then run `done`. */
    void leave(Runnable done) {
        if (then != null) return;
        if (a.locked() || getWidth() == 0 || !Island.borrow(nest)) {
            done.run();
            return;
        }
        then = done;
        if (!pouring) {
            pour[0] = pour[2] = 1;
            pour[1] = pour[3] = 0;
        }
        pouring = true;
        target = 0;
        pressed = 0;
        frames();
    }

    boolean leaving() {
        return then != null;
    }

    /** Not on show any more. */
    void rest() {
        Choreographer.getInstance().removeFrameCallback(this);
        framing = false;
        then = null;
        pouring = false;
    }

    private void frames() {
        if (framing) return;
        framing = true;
        last = 0;
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    public void doFrame(long now) {
        framing = false;
        float dt = last == 0 ? 1 / 90f : Math.min((now - last) * 1e-9f, 1 / 55f);
        last = now;
        boolean more = false;
        if (pouring && getWidth() > 0) {
            // It keeps still until it has been seen as what the Island was, and that has gone.
            more = !told || step(dt);
        }
        boolean ring = CallService.ringing() != null && !ended;
        float goal = ring ? 1 : 0;
        if (amp != goal) {
            amp += (goal - amp) * (1 - (float) Math.exp((goal > amp ? -6 : -1.7f) * dt));
            if (Math.abs(goal - amp) < 0.012f) amp = goal;
        }
        time = amp == 0 ? 0 : time + dt;
        if (popT < 2 && here > 0.3f) popT += dt;
        if (seen < 1) {
            seen = Math.min(1, seen + dt / 0.35f);
            if (seen == 1) before = null;
        }
        more |= amp > 0 || popT < 2 || seen < 1 || slider;
        invalidate();
        if (more) {
            framing = true;
            Choreographer.getInstance().postFrameCallback(this);
        }
    }

    /** The shape. True while it is on its way. */
    private boolean step(float dt) {
        shape(dt);
        here = out[7];
        if (target == 0) Island.bow(1 - pour[0] * 5);
        if (target == 1) {
            if (moving) return true;
            pouring = false;
            here = 1;
        } else if (!moving && then != null) {
            // The Island comes up under the same picture; then this one can go.
            InCallActivity.visible = false;
            Island.landed();
            final Runnable done = then;
            postDelayed(() -> {
                if (then == done) done.run();
            }, 70);
            then = done;
            return false;
        }
        return moving;
    }

    private boolean moving;

    private void shape(float dt) {
        System.arraycopy(nest, 0, geo, 0, 5);
        geo[5] = getWidth();
        geo[6] = getHeight();
        RoundedCorner rc = getDisplay() == null ? null : getDisplay().getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT);
        geo[7] = rc == null ? 0 : rc.getRadius();
        moving = Core.nativePour(pour, target, dt, geo, out);
    }

    // ───────────────────────── what there is to show ─────────────────────────

    void keypad(boolean on) {
        keypad = on;
        sync();
    }

    private void backdrop(Faces.Backdrop b) {
        if (b == null || b == back) return;
        before = back;
        back = b;
        seen = 0;
        shade = null;
        glass.over(b.bmp, b.scale);
        dressed = false;
        frames();
    }

    /** The calls, as they are now. */
    void sync() {
        Call ring = CallService.ringing(), cur = CallService.current();
        if (cur != null) {
            name = CallService.name(a, cur);
            person = CallService.person(a, cur);
            Faces.Backdrop b = Faces.call(a, person, name, made);
            boolean first = back == null;
            backdrop(b);
            if (first && b != null) {
                seen = 1; // it was ready
                before = null;
            }
        }
        int now = ended || cur == null ? NOTHING : ring != null ? RINGING : keypad ? DIGITS : CONTROLS;
        if (now != set) {
            redNew = set == NOTHING || slider;
            old = set;
            set = now;
            popT = 0;
        }
        place();
        frames();
        invalidate();
    }

    private float button() {
        return 38 * U.d;
    }

    private float endY() {
        return getHeight() - insetB - (slider ? 100 : 84) * U.d;
    }

    /** Where the drop belongs, and where the red button. */
    private void place() {
        if (getHeight() == 0) return;
        float d = U.d, from = insetT + 146 * d, to, most;
        slider = set == RINGING && a.locked();
        if (set == RINGING) {
            to = endY() - 176 * d;
            most = 84;
        } else {
            to = endY() - 2 * 118 * d - 28 * d - button() - 14 * d;
            most = 62;
        }
        float r = back != null && back.poster || set == DIGITS ? 0 : Math.max(0, Math.min(most * d, (to - from) / 2.3f));
        float y = (from + to) / 2;
        if (set == DIGITS) y = from;
        if (placed) {
            go(dropY, y);
            go(dropR, r);
            go(apart, set == RINGING && !slider ? 1 : 0);
        } else {
            placed = true;
            Anim.snap(dropY, y);
            Anim.snap(dropR, pouring ? r : 0);
            go(dropR, r);
            Anim.snap(apart, set == RINGING && !slider ? 1 : 0);
        }
    }

    private void go(float[] s, float to) {
        if (s[2] != to) Anim.to(this, s, to);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        placed = false;
        shade = plain = null;
        dressed = false;
        place();
    }

    // ───────────────────────── drawing ─────────────────────────

    /** The backdrop until the real one is there: made of the same two colours. */
    private Shader plain() {
        int[] t = Faces.tone(name);
        if (plain == null || plainOf != t[0]) {
            plainOf = t[0];
            plain = new LinearGradient(0, 0, getWidth() * 0.5f, getHeight(), new int[] {Ui.mix(t[0], BLACK, 0.35f), Ui.mix(t[1], BLACK, 0.35f),
                    Ui.mix(t[1], 0xFF101420, 0.7f)}, null, Shader.TileMode.CLAMP);
        }
        return plain;
    }

    private Shader picture(Faces.Backdrop b) {
        BitmapShader s = new BitmapShader(b.bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        s.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
        m.setScale(b.scale, b.scale);
        s.setLocalMatrix(m);
        return s;
    }

    private void under(Canvas c, Faces.Backdrop b, float al) {
        if (b == null) {
            fill.setShader(plain());
            fill.setAlpha(255);
            c.drawRect(0, 0, getWidth(), getHeight(), fill);
            fill.setShader(null);
            return;
        }
        fill.setAlpha(Math.round(255 * al));
        c.save();
        c.scale(b.scale, b.scale);
        c.drawBitmap(b.bmp, 0, 0, fill);
        c.restore();
    }

    @Override
    protected void onDraw(Canvas c) {
        final float d = U.d, w = getWidth(), h = getHeight();
        hn = 0;
        if (!pouring) {
            if (seen < 1 || back == null) under(c, before, 1);
            if (back != null) under(c, back, seen);
            contents(c, 1);
            return;
        }

        if (!told) shape(0);
        float black = out[5], glow = 1 - U.clamp((pour[0] - 0.6f) / 0.35f, 0, 1);
        if (skin != null) {
            if (!dressed) skin.setInputShader("back", back != null ? picture(back) : plain());
            dressed = true;
            skin.setFloatUniform("f", out[0], out[1], out[2], out[3]);
            skin.setFloatUniform("g", out[4], black, out[10], 0.45f * glow); // light on its edge, as on the Island's
            skin.setFloatUniform("m", out[11], out[12], d);
            pane.setShader(skin);
            c.drawRect(0, 0, w, h, pane);
        } else {
            c.drawColor(U.alpha(BLACK, out[10]));
            if (!dressed) flat.setShader(back != null ? picture(back) : plain());
            dressed = true;
            c.drawRoundRect(out[0], out[1], out[2], out[3], out[4], out[4], flat);
            Ui.fill.setColor(U.alpha(BLACK, black));
            c.drawRoundRect(out[0], out[1], out[2], out[3], out[4], out[4], Ui.fill);
        }
        c.save();
        c.clipRect(out[0] - 14 * d, 0, out[2] + 14 * d, out[3] + 14 * d);
        boolean poster = back != null && back.poster;
        Island.ghost(c, out[6], poster || nest[5] == 0);
        contents(c, here);
        c.restore();

        if (!told) {
            told = true;
            getViewTreeObserver().registerFrameCommitCallback(() -> post(Island::handed));
        }
    }

    private static int al(int color, float al) {
        return U.alpha(color, (color >>> 24) / 255f * al);
    }

    private void hit(int id, float x, float y, float r) {
        if (hn >= hid.length || here < 0.6f) return;
        hx[hn] = x;
        hy[hn] = y;
        hr[hn] = r;
        hid[hn++] = id;
    }

    private void btn(Canvas c, int id, int g, String label, float cx, float cy, float rad, int tint, int ink, float k, boolean on) {
        if (k < 0.02f) return;
        float p = press[id][0], r = rad * k * (1 + 0.1f * p), dim = on ? 1 : 0.4f;
        glass.face(c, cx, cy, r, r, r, al(tint, on ? 1 : 0.5f), p);
        G.draw(c, g, cx, cy, rad * 1.04f * k * (1 + 0.1f * p), al(ink, dim));
        if (label != null) {
            Ui.font(13, U.medium, U.alpha(WHITE, U.clamp(k, 0, 1) * (on ? 0.92f : 0.4f)), Paint.Align.CENTER);
            c.drawText(label, cx, cy + rad + 20 * U.d, Ui.tp);
        }
        if (on) hit(id, cx, cy, rad + 10 * U.d);
    }

    private void toggle(Canvas c, int id, int g, String label, float cx, float cy, boolean on, boolean enabled, float k) {
        go(lit[id], on ? 1 : 0);
        float t = U.clamp(lit[id][0], 0, 1);
        btn(c, id, g, label, cx, cy, button(), Ui.mix(CLEAR, 0xF5FFFFFF, t), Ui.mix(WHITE, BLACK, t), k, enabled);
    }

    /** All that stands in front of the backdrop; al 0..1 is how much of it has arrived. */
    private void contents(Canvas c, float al) {
        final float d = U.d, w = getWidth(), h = getHeight();
        Call ring = CallService.ringing(), cur = CallService.current(), act = CallService.active(), held = CallService.held();
        int st = cur == null ? Call.STATE_DISCONNECTED : CallService.state(cur);
        if (cur != null) {
            sub = person != null && !person.name.isEmpty() ? Tel.pretty(CallService.number(cur)) : "";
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
        boolean poster = back != null && back.poster;

        if (poster && al > 0.02f) { // for the name to stand on
            if (shade == null) shade = new LinearGradient(0, 0, 0, insetT + 190 * d, 0x8C000000, 0, Shader.TileMode.CLAMP);
            fill.setShader(shade);
            fill.setAlpha(Math.round(255 * al));
            c.drawRect(0, 0, w, insetT + 190 * d, fill);
            fill.setShader(null);
        }

        // who
        float grown = pouring ? out[9] : 1;
        float rad = dropR[0], x = w / 2, y = dropY[0];
        if (pouring) {
            boolean face = nest[5] != 0;
            float fx = face ? nest[5] : (nest[0] + nest[2]) / 2, fy = face ? nest[6] : (nest[1] + nest[3]) / 2, r0 = face ? 22 * d : 0;
            x = fx + (x - fx) * out[8];
            y = fy + (y - fy) * grown;
            rad = poster ? 0 : r0 + (rad - r0) * grown;
        }
        if (rad > 2 * d) drop.draw(c, name, back == null ? null : back.face, x, y, rad, time, amp * U.clamp(grown, 0, 1));

        float top = insetT + 40 * d;
        if (al > 0.02f && !ended && cur != null && st == Call.STATE_ACTIVE && cur.getDetails().getConnectTimeMillis() > 0) {
            boolean rec = CallRecorder.isRecording();
            String recTxt = rec ? Core.time(CallRecorder.elapsedNanos(), Core.FMT_CALL) : "Rec";
            Ui.font(13, U.semi, U.alpha(WHITE, 0.94f * al), Paint.Align.LEFT);
            float tw = Ui.tp.measureText(recTxt);
            float ph = 30 * d, pw = tw + 34 * d, rx = 16 * d, ry = insetT + 10 * d;
            float psc = 1 + 0.06f * press[REC][0];
            float rcx = rx + pw / 2, rcy = ry + ph / 2;
            glass.face(c, rcx, rcy, pw / 2 * psc, ph / 2 * psc, ph / 2 * psc,
                    al(rec ? 0x66FF3B30 : CLEAR, al), press[REC][0]);
            float pulse = rec ? 0.55f + 0.45f * (float) Math.sin((System.currentTimeMillis() % 1200) * Math.PI * 2 / 1200.0) : 0.7f;
            Ui.fill.setColor(U.alpha(0xFFFF3B30, pulse * al));
            c.drawCircle(rx + 14 * d, rcy, 4.5f * d, Ui.fill);
            c.drawText(recTxt, rx + 25 * d, rcy + 4.5f * d, Ui.tp);
            hit(REC, rcx, rcy, Math.max(pw / 2, ph / 2) + 8 * d);
        }
        if (act != null && held != null && ring == null) {
            Ui.font(14, U.medium, U.alpha(WHITE, 0.6f * al), Paint.Align.CENTER);
            c.drawText("ON HOLD  \u00B7  " + CallService.name(a, held), w / 2, insetT + 20 * d, Ui.tp);
        }
        if (al > 0.02f) {
            boolean dial = set == DIGITS && typed.length() > 0;
            float rise = (1 - al) * 14 * d;
            Ui.font(18, U.regular, U.alpha(WHITE, 0.78f * al), Paint.Align.CENTER);
            c.drawText(dial ? name : status, w / 2, top + 14 * d + rise, Ui.tp);
            String big = dial ? typed.toString() : name;
            Ui.font(36, dial ? U.regular : U.bold, U.alpha(WHITE, al), Paint.Align.CENTER);
            float tw = Ui.tp.measureText(big), max = w - 48 * d;
            if (tw > max) {
                if (dial) big = big.substring(Math.max(0, big.length() - Ui.tp.breakText(big, false, max, null)));
                else Ui.tp.setTextSize(Math.max(20 * d, 36 * d * max / tw));
            }
            c.drawText(big, w / 2, top + 58 * d + rise, Ui.tp);
            if (!dial && !sub.isEmpty()) {
                Ui.font(16, U.regular, U.alpha(WHITE, 0.66f * al), Paint.Align.CENTER);
                c.drawText(sub, w / 2, top + 86 * d + rise, Ui.tp);
            }
        }

        // what to press: the ones before shrink away while the new ones spring up
        if (popT < 0.16f && old != NOTHING) {
            float k = 1 - popT / 0.16f;
            java.util.Arrays.fill(none, k * k * al);
            int n = hn;
            buttons(c, old, none, cur, st, act, held);
            hn = n; // not to be pressed any more
        }
        Core.nativePop(popT - 0.06f, pops);
        for (int i = 0; i < pops.length; i++) pops[i] *= al;
        buttons(c, set, pops, cur, st, act, held);

        // The red button: Decline while it rings, then it glides into the middle, and swallows the green one.
        float open = apart[0], up = U.clamp(open, 0, 1), by = endY(), R = button();
        if (set == RINGING && slider) return;
        float k = set == NOTHING ? (old == NOTHING ? 0 : U.clamp(1 - popT / 0.2f, 0, 1) * al)
                : redNew ? pops[0] : al;
        if (up > 0.02f) {
            int n = hn;
            btn(c, ACCEPT, G.PHONE, null, w * (0.5f + 0.25f * open), by, R, GREEN, WHITE, k * Math.min(1, up * 1.2f), true);
            if (set != RINGING) hn = n; // it only drowns
            Ui.font(13, U.medium, U.alpha(WHITE, 0.92f * up * U.clamp(k, 0, 1)), Paint.Align.CENTER);
            c.drawText("Accept", w * (0.5f + 0.25f * open), by + R + 20 * d, Ui.tp);
            c.drawText("Decline", w * (0.5f - 0.25f * open), by + R + 20 * d, Ui.tp);
        }
        btn(c, set == RINGING ? DECLINE : END, G.PHONE_DOWN, null, w * (0.5f - 0.25f * open), by, R, RED, WHITE, k,
                set == RINGING || st != Call.STATE_DISCONNECTED && st != Call.STATE_DISCONNECTING);
    }

    private void buttons(Canvas c, int which, float[] k, Call cur, int st, Call act, Call held) {
        final float d = U.d, w = getWidth(), endY = endY();
        float gx = Math.min(104 * d, (w - 48 * d) / 3), cx0 = w / 2 - gx;
        switch (which) {
            case RINGING: {
                float my = endY - 134 * d;
                btn(c, REMIND, G.ALARM, "Remind Me", w * 0.25f, my, 25 * d, CLEAR, WHITE, k[1], true);
                btn(c, MESSAGE, G.BUBBLE, "Message", w * 0.75f, my, 25 * d, CLEAR, WHITE, k[2], true);
                if (slider) slideBar(c, k[0]);
                break;
            }
            case DIGITS: {
                float r = 35 * d, gy = 84 * d, y0 = endY - 4 * gy - 10 * d;
                for (int i = 0; i < 12; i++) {
                    float cx = cx0 + (i % 3) * gx, cy = y0 + (i / 3) * gy, p = press[KEY0 + i][0], s = k[i] * (1 + 0.1f * p);
                    if (s < 0.02f) continue;
                    glass.face(c, cx, cy, r * s, r * s, r * s, CLEAR, p * 1.6f);
                    char ch = PAD.charAt(i);
                    boolean two = !LETTERS[i].isEmpty();
                    float a = U.clamp(k[i], 0, 1);
                    Ui.font(ch == '*' ? 40 : 31, U.regular, U.alpha(WHITE, a), Paint.Align.CENTER);
                    c.drawText(PAD, i, i + 1, cx, cy + (ch == '*' ? 21 : two ? 7 : 11) * d, Ui.tp);
                    if (two) {
                        Ui.font(9.5f, U.semi, U.alpha(WHITE, 0.8f * a), Paint.Align.CENTER);
                        c.drawText(LETTERS[i], cx, cy + 21 * d, Ui.tp);
                    }
                    hit(DTMF + i, cx, cy, r + 6 * d);
                }
                Ui.font(17, U.medium, U.alpha(WHITE, U.clamp(k[12], 0, 1) * (pressed == HIDE ? 0.5f : 1)), Paint.Align.CENTER);
                c.drawText("Hide", cx0 + 2 * gx, endY + 6 * d, Ui.tp);
                hit(HIDE, cx0 + 2 * gx, endY, 36 * d);
                break;
            }
            case CONTROLS: {
                boolean live = !ended && cur != null && st != Call.STATE_DISCONNECTED && st != Call.STATE_DISCONNECTING;
                float gy = 118 * d, y0 = endY - 2 * gy - 28 * d;
                int route = CallService.route();
                boolean bt = (CallService.routes() & CallAudioState.ROUTE_BLUETOOTH) != 0;
                boolean two = act != null && held != null;
                boolean canHold = cur != null && (st == Call.STATE_HOLDING || cur.getDetails().can(Call.Details.CAPABILITY_HOLD));
                toggle(c, MUTE, G.MIC_OFF, "Mute", cx0, y0, CallService.muted(), live, k[1]);
                toggle(c, KEYS, G.KEYPAD, "Keypad", cx0 + gx, y0, false, live && st == Call.STATE_ACTIVE, k[2]);
                toggle(c, AUDIO, route == CallAudioState.ROUTE_BLUETOOTH ? G.BT : G.SPEAKER, bt ? "Audio" : "Speaker", cx0 + 2 * gx, y0,
                        route == CallAudioState.ROUTE_SPEAKER || route == CallAudioState.ROUTE_BLUETOOTH, live, k[3]);
                if (two && CallService.canMerge()) toggle(c, ADD, G.MERGE, "Merge Calls", cx0, y0 + gy, false, live, k[4]);
                else toggle(c, ADD, G.PLUS, "Add Call", cx0, y0 + gy, false, live && st == Call.STATE_ACTIVE && !two, k[4]);
                if (two) toggle(c, HOLD, G.SWAP, "Swap", cx0 + gx, y0 + gy, false, live, k[5]);
                else toggle(c, HOLD, G.PAUSE, "Hold", cx0 + gx, y0 + gy, st == Call.STATE_HOLDING, live && canHold && (st == Call.STATE_ACTIVE || st == Call.STATE_HOLDING), k[5]);
                toggle(c, CONTACTS, G.PERSON, "Contacts", cx0 + 2 * gx, y0 + gy, false, live, k[6]);
                break;
            }
            default:
                break;
        }
    }

    /** Over the Lock Screen: a glass track that fills with green behind the knob. */
    private void slideBar(Canvas c, float k) {
        final float d = U.d, w = getWidth(), endY = endY();
        if (k < 0.02f) return;
        slideL = 30 * d;
        slideR = w - 30 * d;
        slideY = endY;
        float kr = 34 * d, hh = kr + 4 * d, half = (slideR - slideL) / 2 * k, t = U.clamp(slide[0], 0, 1);
        glass.face(c, w / 2, endY, half, hh * Math.min(k, 1), hh * Math.min(k, 1), Ui.mix(CLEAR, 0xB334C759, t), 0);
        float kx = slideL + 4 * d + kr + (slideR - slideL - 2 * kr - 8 * d) * t, words = 1 - U.clamp(t * 3, 0, 1);
        if (words > 0 && k > 0.8f) {
            // Light travels along the words.
            if (shine == null) shine = new LinearGradient(0, 0, 90 * d, 0, new int[] {0x80FFFFFF, WHITE, 0x80FFFFFF}, null, Shader.TileMode.CLAMP);
            float at = (time / 2.3f) % 1;
            m.setTranslate(-90 * d + (w + 90 * d) * at, 0);
            shine.setLocalMatrix(m);
            Ui.font(20, U.regular, U.alpha(WHITE, words), Paint.Align.CENTER);
            Ui.tp.setShader(shine);
            c.drawText("slide to answer", (slideL + slideR) / 2 + kr * 0.6f, endY + 7 * d, Ui.tp);
            Ui.tp.setShader(null);
        }
        G.disc(c, G.PHONE, w / 2 + (kx - w / 2) * Math.min(k, 1), endY, kr * k, WHITE, 0xFF34C759);
        Ui.font(16, U.medium, U.alpha(WHITE, U.clamp(k, 0, 1) * (pressed == DECLINE ? 0.5f : 0.9f)), Paint.Align.CENTER);
        c.drawText("Decline", w / 2, endY + 76 * d, Ui.tp);
        hit(DECLINE, w / 2, endY + 70 * d, 34 * d);
    }

    private float[] sprung(int id) {
        return press[id >= DTMF ? KEY0 + id - DTMF : id];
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
                pressed = then != null ? 0 : hit(x, y);
                if (pressed != 0) Anim.to(this, sprung(pressed), 1);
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
                if (id != 0) Anim.to(this, sprung(id), 0);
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
                    case REC: {
                        Call cur = CallService.current();
                        if (cur != null) CallRecorder.toggle(a, cur, name, CallService.number(cur), CallService.isIncoming(cur));
                        break;
                    }
                    default: break;
                }
                return true;
            }
            default:
                return true;
        }
    }
}
