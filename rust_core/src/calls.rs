//! Calls inside other apps (Signal, WhatsApp, Messenger): telling from its notification whether a
//! call rings, is under way, or is no call at all and which button does what; and every moving
//! part of the locked phone's incoming call screen.

use crate::home::{alnum, delete_local, elem, find, Str};
use crate::sys::*;

/// Notification.CallStyle.CALL_TYPE_*; 0 for a notification without that style.
const INCOMING: i32 = 1;
const ONGOING: i32 = 2;
const SCREENING: i32 = 3;

const CATEGORY: i32 = 1;
const LIVE: i32 = 2;
const FULL_SCREEN: i32 = 4;
const HAS_ANSWER: i32 = 8;
const HAS_DECLINE: i32 = 16;
const HAS_END: i32 = 32;

#[derive(Clone, Copy, PartialEq, Debug)]
enum Role {
    Other,
    Answer,
    Decline,
    End,
}

/// UTF-16 of an ASCII word, zero padded.
const fn w(s: &str) -> [u16; 10] {
    let b = s.as_bytes();
    let mut out = [0u16; 10];
    let mut i = 0;
    while i < b.len() {
        out[i] = b[i] as u16;
        i += 1;
    }
    out
}

/// Word beginnings, tried in this order: "Decline and answer by message" declines.
const WORDS: [([u16; 10], Role); 20] = [
    (w("declin"), Role::Decline),
    (w("reject"), Role::Decline),
    (w("ignore"), Role::Decline),
    (w("dismiss"), Role::Decline),
    (w("deny"), Role::Decline),
    ([0x905, 0x938, 0x94D, 0x935, 0x940, 0x915, 0x93E, 0x930, 0, 0], Role::Decline), // अस्वीकार
    ([0x915, 0x93E, 0x91F, 0, 0, 0, 0, 0, 0, 0], Role::Decline),                     // काट
    (w("answer"), Role::Answer),
    (w("accept"), Role::Answer),
    (w("join"), Role::Answer),
    ([0x909, 0x920, 0x93E, 0, 0, 0, 0, 0, 0, 0], Role::Answer), // उठा
    ([0x938, 0x94D, 0x935, 0x940, 0x915, 0x93E, 0x930, 0, 0, 0], Role::Answer), // स्वीकार
    (w("hang up"), Role::End),
    (w("hangup"), Role::End),
    (w("end"), Role::End),
    (w("leave"), Role::End),
    (w("cancel"), Role::End),
    (w("disconnect"), Role::End),
    ([0x938, 0x92E, 0x93E, 0x92A, 0x94D, 0x924, 0, 0, 0, 0], Role::End), // समाप्त
    ([0x915, 0x91F, 0, 0, 0, 0, 0, 0, 0, 0], Role::End),                 // कट
];

/// What a button with this lower-cased title does.
fn role(title: &[u16]) -> Role {
    for (word, r) in WORDS.iter() {
        let n = word.iter().position(|&c| c == 0).unwrap_or(word.len());
        let mut from = 0;
        while let Some(at) = find(&title[from..], &word[..n]) {
            let at = from + at;
            if at == 0 || !alnum(title[at - 1]) {
                return *r;
            }
            from = at + 1;
        }
    }
    Role::Other
}

/// 0 for no live call, else 1 ringing / 2 under way, with the 1-based index of the button that
/// answers in bits 4.., declines in bits 8.., hangs up in bits 12.. (0: none).
fn classify(style: i32, flags: i32, roles: &[Role]) -> i32 {
    let has = |bit: i32| flags & bit != 0;
    let at = |r: Role| roles.iter().position(|&x| x == r).map_or(0, |i| i as i32 + 1);
    let (mut answer, mut decline, mut end) = (at(Role::Answer), at(Role::Decline), at(Role::End));
    let (can_answer, can_decline) = (answer > 0 || has(HAS_ANSWER), decline > 0 || has(HAS_DECLINE));

    let call = style != 0 || has(CATEGORY) || has(FULL_SCREEN) && can_answer && can_decline;
    // A missed call is filed under the same category, but nothing holds it in place.
    if !call || !has(LIVE) && !has(FULL_SCREEN) {
        return 0;
    }
    let mut ringing = style == INCOMING || style == SCREENING || style != ONGOING && can_answer;
    // In a language not read here, two buttons and a full screen are "decline, answer", in that order.
    if style == 0 && roles.len() == 2 && has(FULL_SCREEN) && roles.iter().all(|&r| r == Role::Other) {
        decline = 1;
        answer = 2;
        ringing = true;
    }
    if !ringing {
        // "Looking for new calls" and the like: nothing to press, nothing to show.
        if style == 0 && roles.is_empty() {
            return 0;
        }
        if end == 0 && !has(HAS_END) {
            end = decline;
        }
    }
    (if ringing { 1 } else { 2 }) | answer << 4 | decline << 8 | end << 12
}

/// The incoming call screen between frames.
#[derive(Clone, Copy, Default)]
struct Motion {
    /// The slider's knob, 0 at rest .. 1 answered.
    knob: f32,
    knob_v: f32,
    /// Seconds, wrapped to whole periods of everything periodic.
    t: f32,
    enter: f32,
    enter_v: f32,
    /// 0 ringing .. 1 the call is taken.
    taken: f32,
    taken_v: f32,
}

const SHIMMER_S: f32 = 2.4;
const RING_S: f32 = 2.0;
const WRAP_S: f32 = 12.0; // 5 shimmers, 6 rings

fn spring(x: &mut f32, v: &mut f32, target: f32, dt: f32, om: f32, zeta: f32) -> bool {
    let mut s = Sp { x: *x, v: *v, t: target };
    let moving = s.step(dt, om, zeta, 0.001);
    *x = s.x;
    *v = s.v;
    moving
}

fn fract(x: f32) -> f32 {
    x - (x as i32) as f32
}

/// Steps one frame. `drag` is where the finger holds the knob, negative when it does not.
/// Returns whether a spring still moves; the frame is [knob, hint alpha, shimmer centre,
/// ring 1 scale, ring 1 alpha, ring 2 scale, ring 2 alpha, content alpha, content rise 1..0, taken].
fn step(m: &mut Motion, drag: f32, taken: bool, dt: f32) -> (bool, [f32; 10]) {
    let dt = clampf(dt, 0.0, 0.05);
    m.t += dt;
    if m.t >= WRAP_S {
        m.t -= WRAP_S;
    }
    let mut moving = spring(&mut m.enter, &mut m.enter_v, 1.0, dt, 15.0, 0.9);
    if taken {
        moving |= spring(&mut m.knob, &mut m.knob_v, 1.0, dt, 26.0, 1.0);
    } else if drag >= 0.0 {
        // Under the finger exactly; the speed is smoothed over a few frames for the release.
        if dt > 0.0 {
            let k = minf(dt * 30.0, 1.0);
            m.knob_v += ((drag - m.knob) / dt - m.knob_v) * k;
        }
        m.knob = drag;
        moving = true;
    } else {
        moving |= spring(&mut m.knob, &mut m.knob_v, 0.0, dt, 20.0, 0.82);
    }
    moving |= spring(&mut m.taken, &mut m.taken_v, taken as i32 as f32, dt, 14.0, 1.0);

    let live = 1.0 - clampf(m.taken, 0.0, 1.0);
    let ring = |phase: f32| {
        let p = fract(m.t / RING_S + phase);
        let ease = 1.0 - (1.0 - p) * (1.0 - p);
        // Fades in as well, so that a new ring never pops up at the picture's edge.
        (1.0 + 0.62 * ease, 0.20 * smooth(p * 5.0) * (1.0 - p) * live)
    };
    let (a, b) = (ring(0.0), ring(0.5));
    let e = clampf(m.enter, 0.0, 1.0);
    let out = [
        clampf(m.knob, 0.0, 1.0),
        clampf(1.0 - m.knob * 2.6, 0.0, 1.0) * live,
        -0.35 + 1.7 * fract(m.t / SHIMMER_S),
        a.0,
        a.1,
        b.0,
        b.1,
        smooth(e),
        1.0 - m.enter,
        1.0 - live,
    ];
    (moving, out)
}

/// Whether letting go here answers: far enough, or thrown there. Never from a flick near the start.
fn commits(knob: f32, v: f32) -> bool {
    knob > 0.35 && knob + v * 0.12 > 0.78
}

// ───────────────────────────── JNI ─────────────────────────────

/// `int nativeCallNote(int style, int flags, String[] buttons)`, see [`classify`].
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeCallNote(env: Env, _c: Obj, style: i32, flags: i32, buttons: Obj) -> i32 {
    let mut roles = [Role::Other; 8];
    let n = alen(env, buttons).min(roles.len());
    for (i, r) in roles[..n].iter_mut().enumerate() {
        let s = elem(env, buttons, i as i32);
        *r = role(Str::from(env, s).s());
        delete_local(env, s);
    }
    classify(style, flags, &roles[..n])
}

/// `int nativeCallFrame(float[] state, float drag, int taken, float dt, float[] out)`, see [`step`].
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeCallFrame(
    env: Env,
    _c: Obj,
    state: Obj,
    drag: f32,
    taken: i32,
    dt: f32,
    out: Obj,
) -> i32 {
    let mut s = [0f32; 7];
    if get_region(env, state, GET_FLOAT_ARRAY_REGION, &mut s) < 7 {
        return 0;
    }
    let mut m = Motion { knob: s[0], knob_v: s[1], t: s[2], enter: s[3], enter_v: s[4], taken: s[5], taken_v: s[6] };
    let (moving, frame) = step(&mut m, drag, taken != 0, dt);
    set_region(env, state, SET_FLOAT_ARRAY_REGION, &[m.knob, m.knob_v, m.t, m.enter, m.enter_v, m.taken, m.taken_v]);
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &frame);
    moving as i32
}

/// `int nativeCallRelease(float knob, float velocity)`, see [`commits`].
#[no_mangle]
pub extern "C" fn Java_com_f22_iosshell_Core_nativeCallRelease(_env: Env, _c: Obj, knob: f32, v: f32) -> i32 {
    commits(knob, v) as i32
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::home::lower;

    fn roles(titles: &[&str]) -> Vec<Role> {
        titles.iter().map(|t| role(&t.encode_utf16().map(lower).collect::<Vec<_>>())).collect()
    }

    fn read(style: i32, flags: i32, titles: &[&str]) -> i32 {
        classify(style, flags, &roles(titles))
    }

    #[test]
    fn buttons_are_understood() {
        use Role::*;
        assert_eq!(roles(&["Decline", "ANSWER", "Hang up", "End call", "Join video", "Reject", "Leave"]),
            [Decline, Answer, End, End, Answer, Decline, End]);
        assert_eq!(roles(&["Decline and answer by message", "Send message", "Calendar", "", "Mute"]),
            [Decline, Other, Other, Other, Other]);
        assert_eq!(roles(&["अस्वीकार गर्नुहोस्", "स्वीकार गर्नुहोस्", "उठाउनुहोस्"]), [Decline, Answer, Answer]);
    }

    #[test]
    fn a_plain_category_call_rings_and_then_runs() {
        // What Signal posts.
        assert_eq!(read(0, CATEGORY | LIVE | FULL_SCREEN, &["Decline", "Answer"]), 1 | 2 << 4 | 1 << 8);
        assert_eq!(read(0, CATEGORY | LIVE, &["Hang up"]), 2 | 1 << 12);
        // Without the category, a full screen that can be answered and declined is one too.
        assert_eq!(read(0, FULL_SCREEN, &["Accept", "Reject"]) & 15, 1);
    }

    #[test]
    fn call_style_says_it_itself() {
        assert_eq!(read(INCOMING, LIVE | HAS_ANSWER | HAS_DECLINE, &[]), 1);
        assert_eq!(read(SCREENING, LIVE | HAS_ANSWER | HAS_END, &[]), 1);
        assert_eq!(read(ONGOING, LIVE | HAS_END, &[]), 2);
    }

    #[test]
    fn other_notifications_are_not_calls() {
        assert_eq!(read(0, CATEGORY, &["Call back", "Message"]), 0, "missed call");
        assert_eq!(read(0, CATEGORY | LIVE, &[]), 0, "checking for calls");
        assert_eq!(read(0, LIVE, &["Answer", "Decline"]), 0, "an ongoing quiz");
        assert_eq!(read(0, LIVE | FULL_SCREEN, &["Dismiss", "Snooze"]), 0, "alarm");
    }

    #[test]
    fn unknown_language_goes_by_position() {
        assert_eq!(read(0, CATEGORY | LIVE | FULL_SCREEN, &["Ablehnen", "Annehmen"]), 1 | 2 << 4 | 1 << 8);
        assert_eq!(read(0, CATEGORY | LIVE, &["Auflegen"]), 2, "under way, but no guess at hanging up");
    }

    #[test]
    fn the_knob_follows_the_finger_and_springs_back() {
        let mut m = Motion::default();
        for i in 0..20 {
            let (_, f) = step(&mut m, i as f32 * 0.02, false, 1.0 / 90.0);
            assert_eq!(f[0], i as f32 * 0.02);
        }
        assert!((m.knob_v - 1.8).abs() < 0.1, "finger speed, got {}", m.knob_v);
        let mut n = 0;
        while step(&mut m, -1.0, false, 1.0 / 90.0).0 {
            n += 1;
            assert!(n < 200, "comes to rest");
        }
        assert_eq!(m.knob, 0.0);
    }

    #[test]
    fn answering_takes_a_real_slide() {
        assert!(commits(0.9, 0.0) && commits(0.5, 4.0));
        assert!(!commits(0.5, 0.0) && !commits(0.1, 20.0) && !commits(0.85, -3.0));
    }

    #[test]
    fn frames_stay_in_range_without_jumps() {
        let mut m = Motion::default();
        let mut last = step(&mut m, -1.0, false, 0.0).1;
        for i in 0..3000 {
            // Rings, is slid across in half a second, and is answered there.
            let drag = if (2455..=2500).contains(&i) { (i - 2455) as f32 / 45.0 } else { -1.0 };
            let f = step(&mut m, drag, i > 2500, 1.0 / 90.0).1;
            for k in [0, 1, 4, 6, 7, 9] {
                assert!((0.0..=1.0).contains(&f[k]));
                assert!(absf(f[k] - last[k]) < 0.12, "value {k} jumped at {i}");
            }
            last = f;
        }
        assert_eq!((last[0], last[1], last[4], last[9]), (1.0, 0.0, 0.0, 1.0));
    }
}
