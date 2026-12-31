package com.f22.iosshell;

import android.app.AlarmManager;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.telecom.Call;
import android.telecom.CallAudioState;
import android.telecom.InCallService;
import android.telecom.TelecomManager;
import android.telecom.VideoProfile;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * The default dialer's half of Telecom: every call on the phone is handed to this service, which
 * keeps the list, the audio route and the notification, and decides what shows the call. Unlocked,
 * that is the Dynamic Island; locked, or once the user taps in, the full-screen InCallActivity.
 * Telecom itself rings and vibrates for incoming calls.
 */
public final class CallService extends InCallService {
    static final String ANSWER = "com.f22.iosshell.CALL_ANSWER", DECLINE = "com.f22.iosshell.CALL_DECLINE",
            END = "com.f22.iosshell.CALL_END", REMIND = "com.f22.iosshell.CALL_REMIND";
    private static final int NOTE = 51;
    private static final Person NOBODY = new Person();

    static CallService inst;
    static final ArrayList<Call> calls = new ArrayList<>();
    /** The in-call screen, when it is up. */
    static Runnable listener;
    private static final HashMap<Call, Person> who = new HashMap<>();
    private static final HashMap<Call, Boolean> dirIn = new HashMap<>();
    private static final Handler main = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock prox;
    private String noteKey = "";

    private final Call.Callback cb = new Call.Callback() {
        @Override
        public void onStateChanged(Call call, int state) {
            sync();
        }

        @Override
        public void onDetailsChanged(Call call, Call.Details details) {
            sync();
        }

        @Override
        public void onConferenceableCallsChanged(Call call, List<Call> conferenceable) {
            sync();
        }

        @Override
        public void onChildrenChanged(Call call, List<Call> children) {
            sync();
        }

        @Override
        public void onParentChanged(Call call, Call parent) {
            sync();
        }
    };

    // ───────────────────────── state ─────────────────────────

    static int state(Call c) {
        return c.getDetails().getState();
    }

    /** Calls the user thinks of as calls: conference legs are folded into their parent. */
    private static Call first(int... states) {
        for (Call c : calls) {
            if (c.getParent() != null) continue;
            int s = state(c);
            for (int want : states) if (s == want) return c;
        }
        return null;
    }

    static Call ringing() {
        return first(Call.STATE_RINGING);
    }

    static Call active() {
        return first(Call.STATE_ACTIVE, Call.STATE_DIALING, Call.STATE_CONNECTING, Call.STATE_PULLING_CALL,
                Call.STATE_SELECT_PHONE_ACCOUNT, Call.STATE_NEW);
    }

    static Call held() {
        return first(Call.STATE_HOLDING);
    }

    /** The call the screen is about. */
    static Call current() {
        Call c = ringing();
        if (c == null) c = active();
        if (c == null) c = held();
        if (c == null) c = first(Call.STATE_DISCONNECTING, Call.STATE_DISCONNECTED);
        return c;
    }

    /** A call is connected or being placed (not merely ringing in). */
    static boolean ongoing() {
        return active() != null || held() != null;
    }

    static String number(Call c) {
        Uri h = c.getDetails().getHandle();
        return h == null ? "" : h.getSchemeSpecificPart();
    }

    static Person person(Context ctx, Call c) {
        Person p = who.get(c);
        if (p == null) {
            p = TestCalls.who(ctx, number(c));
            if (p == null) p = Tel.find(ctx, number(c));
            who.put(c, p == null ? NOBODY : p);
        }
        return p == NOBODY ? null : p;
    }

    static String name(Context ctx, Call c) {
        if (c.getDetails().hasProperty(Call.Details.PROPERTY_CONFERENCE)) return "Conference Call";
        Person p = person(ctx, c);
        if (p != null && !p.name.isEmpty()) return p.name;
        String n = number(c);
        if (!n.isEmpty()) return Tel.pretty(n);
        String cn = c.getDetails().getCallerDisplayName();
        return cn != null && !cn.isEmpty() ? cn : "No Caller ID";
    }

    static boolean isIncoming(Call c) {
        return c != null && Boolean.TRUE.equals(dirIn.get(c));
    }

    /** Nanoseconds since the call connected, or -1 before it has. */
    static long elapsed(Call c) {
        long t = c.getDetails().getConnectTimeMillis();
        return t <= 0 || state(c) == Call.STATE_DIALING || state(c) == Call.STATE_CONNECTING ? -1
                : Math.max(0, System.currentTimeMillis() - t) * 1000000L;
    }

    static boolean muted() {
        CallAudioState a = inst == null ? null : inst.getCallAudioState();
        return a != null && a.isMuted();
    }

    static int route() {
        CallAudioState a = inst == null ? null : inst.getCallAudioState();
        return a == null ? CallAudioState.ROUTE_EARPIECE : a.getRoute();
    }

    static int routes() {
        CallAudioState a = inst == null ? null : inst.getCallAudioState();
        return a == null ? 0 : a.getSupportedRouteMask();
    }

    // ───────────────────────── actions ─────────────────────────

    static void answer() {
        Call c = ringing();
        if (c != null) c.answer(VideoProfile.STATE_AUDIO_ONLY);
    }

    static void decline(String message) {
        Call c = ringing();
        if (c != null) c.reject(message != null, message);
    }

    /** Ends the call on screen: declines a ringing one, hangs up otherwise. */
    static void end() {
        Call c = current();
        if (c == null) return;
        if (state(c) == Call.STATE_RINGING) c.reject(false, null);
        else c.disconnect();
    }

    static void mute(boolean on) {
        if (inst != null) inst.setMuted(on);
    }

    static void route(int r) {
        if (inst != null) inst.setAudioRoute(r);
    }

    static void speaker() {
        route(route() == CallAudioState.ROUTE_SPEAKER ? CallAudioState.ROUTE_WIRED_OR_EARPIECE : CallAudioState.ROUTE_SPEAKER);
    }

    static void hold() {
        Call a = active(), h = held();
        if (a != null && state(a) == Call.STATE_ACTIVE) a.hold();
        else if (h != null) h.unhold();
    }

    /** Swap: Telecom parks the active call when the held one is resumed. */
    static void swap() {
        Call h = held();
        if (h != null) h.unhold();
    }

    static boolean canMerge() {
        Call a = active(), h = held();
        if (a == null || h == null) return false;
        return a.getConferenceableCalls().contains(h) || a.getDetails().can(Call.Details.CAPABILITY_MERGE_CONFERENCE);
    }

    static void merge() {
        Call a = active(), h = held();
        if (a == null || h == null) return;
        if (a.getConferenceableCalls().contains(h)) a.conference(h);
        else if (a.getDetails().can(Call.Details.CAPABILITY_MERGE_CONFERENCE)) a.mergeConference();
    }

    static void dtmf(char ch) {
        final Call c = active();
        if (c == null) return;
        c.playDtmfTone(ch);
        main.postDelayed(c::stopDtmfTone, 160);
    }

    static void show(Context c) {
        try {
            c.startActivity(new Intent(c, InCallActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_USER_ACTION));
        } catch (RuntimeException ignored) {
        }
    }

    /** "Remind Me": a notification that calls back, some minutes after a declined call. */
    static void remind(Context c, String number, String name, int minutes) {
        Intent i = new Intent(c, CallReceiver.class).setAction(REMIND).putExtra("number", number).putExtra("name", name);
        PendingIntent pi = PendingIntent.getBroadcast(c, number.hashCode(), i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        c.getSystemService(AlarmManager.class).setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + minutes * 60000L, pi);
    }

    // ───────────────────────── Telecom ─────────────────────────

    @Override
    public void onCreate() {
        super.onCreate();
        inst = this;
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel in = new NotificationChannel("call_in", "Incoming calls", NotificationManager.IMPORTANCE_HIGH);
        in.setSound(null, null);
        in.enableVibration(false);
        nm.createNotificationChannel(in);
        nm.createNotificationChannel(new NotificationChannel("call_on", "Ongoing calls", NotificationManager.IMPORTANCE_LOW));
    }

    @Override
    public void onDestroy() {
        if (inst == this) inst = null;
        CallRecorder.stop();
        calls.clear();
        who.clear();
        dirIn.clear();
        proximity(false);
        getSystemService(NotificationManager.class).cancel(NOTE);
        notifyAll(this);
        super.onDestroy();
    }

    private boolean lockedNow() {
        return !getSystemService(PowerManager.class).isInteractive() || getSystemService(KeyguardManager.class).isKeyguardLocked()
                || LockController.covering();
    }

    @Override
    public void onCallAdded(Call call) {
        calls.add(call);
        dirIn.put(call, state(call) == Call.STATE_RINGING);
        call.registerCallback(cb, main);
        U.ensure(this);
        Faces.call(this, person(this, call), name(this, call), null);
        // The full screen takes outgoing calls at once, and incoming ones when the phone is locked
        // or nothing else can announce them. Unlocked, a ringing call is the Island's.
        if (state(call) != Call.STATE_RINGING || lockedNow() || !Island.available()) show(this);
        sync();
    }

    @Override
    public void onCallRemoved(Call call) {
        call.unregisterCallback(cb);
        calls.remove(call);
        who.remove(call);
        dirIn.remove(call);
        if (active() == null && held() == null) CallRecorder.stop();
        if (calls.isEmpty()) Faces.over();
        sync();
    }

    @Override
    public void onCallAudioStateChanged(CallAudioState s) {
        sync();
    }

    @Override
    public void onBringToForeground(boolean showDialpad) {
        show(this);
    }

    private static void notifyAll(Context c) {
        if (listener != null) listener.run();
        Island.sync();
    }

    /** Anything about the calls changed: screen, island, notification and the proximity lock follow. */
    private void sync() {
        notifyAll(this);
        Call c = current();
        Call live = active();
        if (live != null && state(live) == Call.STATE_ACTIVE && live.getDetails().getConnectTimeMillis() > 0) {
            CallRecorder.onCallActive(this, live, name(this, live), number(live), isIncoming(live));
        } else if (live == null && held() == null) {
            CallRecorder.stop();
        }
        boolean ear = route() == CallAudioState.ROUTE_EARPIECE;
        proximity(live != null && ear && ringing() == null && state(live) != Call.STATE_SELECT_PHONE_ACCOUNT);
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (c == null || state(c) == Call.STATE_DISCONNECTED) {
            nm.cancel(NOTE);
            noteKey = "";
            if (c == null) InCallActivity.close();
            return;
        }
        boolean ring = state(c) == Call.STATE_RINGING;
        boolean loud = ring && (lockedNow() || !Island.available()) && !InCallActivity.visible;
        String name = name(this, c);
        long connect = c.getDetails().getConnectTimeMillis();
        String key = name + state(c) + loud + connect;
        if (key.equals(noteKey)) return;
        noteKey = key;
        PendingIntent open = PendingIntent.getActivity(this, 2, new Intent(this, InCallActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, loud ? "call_in" : "call_on")
                .setSmallIcon(android.R.drawable.stat_sys_phone_call).setContentTitle(name).setOngoing(true)
                .setCategory(Notification.CATEGORY_CALL).setContentIntent(open).setColor(0xFF34C759).setOnlyAlertOnce(!loud);
        if (ring) {
            b.setContentText("Incoming call");
            b.addAction(new Notification.Action.Builder(null, "Decline", action(DECLINE)).build());
            b.addAction(new Notification.Action.Builder(null, "Answer", action(ANSWER)).build());
            if (loud) b.setFullScreenIntent(open, true);
        } else {
            boolean talking = state(c) == Call.STATE_ACTIVE && connect > 0;
            b.setContentText(talking ? "Ongoing call" : state(c) == Call.STATE_HOLDING ? "On hold" : "Calling\u2026");
            if (talking) b.setUsesChronometer(true).setWhen(connect);
            else b.setShowWhen(false);
            b.addAction(new Notification.Action.Builder(null, "End", action(END)).build());
        }
        try {
            nm.notify(NOTE, b.build());
        } catch (RuntimeException ignored) {
        }
    }

    private PendingIntent action(String act) {
        return PendingIntent.getBroadcast(this, 0, new Intent(this, CallReceiver.class).setAction(act),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Screen off against the ear: held only while a call is up on the earpiece. */
    private void proximity(boolean on) {
        try {
            if (on) {
                if (prox == null) {
                    PowerManager pm = getSystemService(PowerManager.class);
                    if (!pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) return;
                    prox = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "iosshell:call");
                    prox.setReferenceCounted(false);
                }
                if (!prox.isHeld()) prox.acquire();
            } else if (prox != null && prox.isHeld()) {
                prox.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY);
            }
        } catch (RuntimeException ignored) {
        }
    }

    /** The SIMs a call can go out on, when Telecom asks which. */
    static ArrayList<android.telecom.PhoneAccountHandle> accounts(Call c) {
        ArrayList<android.telecom.PhoneAccountHandle> l = null;
        android.os.Bundle x = c.getDetails().getIntentExtras();
        if (x != null) l = x.getParcelableArrayList(Call.AVAILABLE_PHONE_ACCOUNTS);
        return l == null ? new ArrayList<>() : l;
    }

    static String accountLabel(Context ctx, android.telecom.PhoneAccountHandle h) {
        try {
            android.telecom.PhoneAccount a = ctx.getSystemService(TelecomManager.class).getPhoneAccount(h);
            if (a != null && a.getLabel() != null) return a.getLabel().toString();
        } catch (RuntimeException ignored) {
        }
        return "SIM";
    }
}
