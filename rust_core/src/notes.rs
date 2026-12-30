//! Notes: the glass at the bottom of its pages, and what a line of a note begins with.
//!
//! The bar is a capsule (the search field, or the editor's tools) and a round button beside it (compose, or a cross
//! that ends the search). When the keyboard takes the bar along, both drift apart to the margins and touch like two
//! drops on the way. Several pages with a bar can be on screen at once, so each keeps its own state, in Java's array.

use crate::apps::Chars;
use crate::sys::*;

const LEN: usize = 32;
// In: width, density, number of tools (0: a search field), whether there is a round button.
const W: usize = 0;
const D: usize = 1;
const TOOLS: usize = 2;
const ROUND: usize = 3;
/// Springs of three: out with the keyboard, capsule pressed, round button pressed, cross instead of the pen.
const OPEN: usize = 4;
const PRESS: usize = 7;
const CROSS: usize = 13;
/// Out: capsule {middle x, y, half width, half height, radius}, round button {the same}, how far they reach for each other.
const OUT: usize = 16;

pub(crate) const HALF: f32 = 24.0;
pub(crate) const STEP: f32 = 48.0;

type Bar = [f32; LEN];

fn sp(s: &Bar, i: usize) -> Sp {
    Sp { x: s[i], v: s[i + 1], t: s[i + 2] }
}

fn put(s: &mut Bar, i: usize, p: Sp) {
    s[i] = p.x;
    s[i + 1] = p.v;
    s[i + 2] = p.t;
}

fn lay(s: &mut Bar) {
    let (w, d, e) = (s[W], s[D], s[OPEN]);
    let (pa, pb) = (s[PRESS], s[PRESS + 3]);
    let m = (22.0 - 8.0 * e) * d;
    let r = HALF * d;
    let c = clampf(e, 0.0, 1.0);
    let near = if s[ROUND] > 0.5 { 4.0 * c * (1.0 - c) } else { 0.0 };
    let field = s[TOOLS] < 0.5;
    let wide = if !field {
        maxf(2.0 * HALF, s[TOOLS] * STEP) * d
    } else if s[ROUND] > 0.5 {
        w - 2.0 * m - 2.0 * r - 10.0 * d + 7.0 * d * near
    } else {
        w - 2.0 * m
    };
    let cy = 38.0 * d;
    let hh = r * (1.0 + 0.06 * pa);
    s[OUT..OUT + 5].copy_from_slice(&[m + wide * 0.5, cy, wide * 0.5 + 3.0 * d * pa, hh, hh]);
    let q = if s[ROUND] > 0.5 { r * (1.0 + 0.13 * pb - 0.10 * near) } else { 0.0 };
    s[OUT + 5..OUT + 10].copy_from_slice(&[w - m - r, cy, q, q, q]);
    s[OUT + 10] = if field { 15.0 * d * near } else { 0.0 };
}

/// Returns whether something moves.
fn bar(s: &mut Bar, op: i32, x: f32, y: f32) -> bool {
    let mut moving = true;
    match op {
        0 => {
            s[W] = x;
            s[D] = y;
            moving = false;
        }
        1 | 2 => {
            let i = if op == 1 { OPEN } else { CROSS };
            let mut p = sp(s, i);
            if y > 0.5 { p.snap(x) } else { p.t = x }
            put(s, i, p);
        }
        3 | 4 => {
            let i = PRESS + 3 * (x > 0.5) as usize;
            let mut p = sp(s, i);
            if op == 4 {
                p.x = maxf(p.x, 0.6); // however short the tap was, it is seen
            }
            p.t = (op == 3) as i32 as f32;
            put(s, i, p);
        }
        _ => {
            moving = false;
            for (i, om, z) in [(OPEN, 19.0, 0.82), (PRESS, 26.0, 0.5), (PRESS + 3, 26.0, 0.5), (CROSS, 21.0, 0.8)] {
                let mut p = sp(s, i);
                moving |= p.step(clampf(x, 0.0, 0.05), om, z, 0.002);
                put(s, i, p);
            }
        }
    }
    lay(s);
    moving
}

/// `int nativeNoteBar(int op, float x, float y, float[] s)`: see Core.java.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeNoteBar(env: Env, _c: Obj, op: i32, x: f32, y: f32, state: Obj) -> i32 {
    let mut s = [0f32; LEN];
    if alen(env, state) < LEN {
        return 0;
    }
    get_region(env, state, GET_FLOAT_ARRAY_REGION, &mut s);
    let r = bar(&mut s, op, x, y);
    set_region(env, state, SET_FLOAT_ARRAY_REGION, &s);
    r as i32
}

const NONE: i32 = 0;
const BOX: i32 = 1;
const DONE: i32 = 2;
const DOT: i32 = 3;
const DASH: i32 = 4;
const NUMBER: i32 = 5;

/// What a line starts with: {how many characters of it are the mark, its kind, the number of a numbered one}.
fn mark(s: &[u16]) -> [i32; 3] {
    let gap = |i: usize| i < s.len() && s[i] == b' ' as u16;
    if s.is_empty() {
        return [0, NONE, 0];
    }
    let kind = match s[0] {
        0x2610 => BOX,
        0x2611 => DONE,
        0x2022 => DOT,
        0x2D | 0x2013 => DASH,
        _ => NONE,
    };
    if kind != NONE {
        return if gap(1) { [2, kind, 0] } else { [0, NONE, 0] };
    }
    let (mut i, mut n) = (0, 0i32);
    while i < s.len() && i < 4 && (0x30..0x3A).contains(&s[i]) {
        n = n * 10 + (s[i] - 0x30) as i32;
        i += 1;
    }
    if i > 0 && i < s.len() && s[i] == b'.' as u16 && gap(i + 1) { [i as i32 + 2, NUMBER, n] } else { [0, NONE, 0] }
}

/// `void nativeNoteMark(String line, int[] out)`: see [`mark`].
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeNoteMark(env: Env, _c: Obj, line: Obj, out: Obj) {
    let t = Chars::get(env, line);
    let m = mark(t.s());
    t.release();
    set_region(env, out, SET_INT_ARRAY_REGION, &m);
}

#[cfg(test)]
mod tests {
    use super::*;

    fn made(tools: f32, round: f32) -> Bar {
        let mut s = [0.0; LEN];
        s[TOOLS] = tools;
        s[ROUND] = round;
        bar(&mut s, 0, 720.0, 2.0);
        s
    }

    fn rest(s: &mut Bar) {
        let mut n = 0;
        while bar(s, 5, 1.0 / 90.0, 0.0) {
            n += 1;
            assert!(n < 120, "it has to come to rest");
        }
    }

    #[test]
    fn the_field_and_the_button_share_the_width() {
        let mut s = made(0.0, 1.0);
        for _ in 0..2 {
            let (l, r) = (s[OUT] - s[OUT + 2], s[OUT] + s[OUT + 2]);
            let (bl, br) = (s[OUT + 5] - s[OUT + 7], s[OUT + 5] + s[OUT + 7]);
            assert!(absf(l - (720.0 - br)) < 0.1, "same margins");
            assert!(absf(bl - r - 20.0) < 0.1, "the gap between them: {}", bl - r);
            bar(&mut s, 1, 1.0, 0.0);
            rest(&mut s);
        }
    }

    #[test]
    fn they_only_reach_for_each_other_on_the_way() {
        let mut s = made(0.0, 1.0);
        bar(&mut s, 1, 1.0, 0.0);
        let mut most = 0f32;
        while bar(&mut s, 5, 1.0 / 90.0, 0.0) {
            most = maxf(most, s[OUT + 10]);
        }
        assert!(most > 25.0 && s[OUT + 10] == 0.0);
    }

    #[test]
    fn tools_make_the_capsule_as_long_as_they_need() {
        let one = made(1.0, 1.0);
        assert_eq!(one[OUT + 2], one[OUT + 3], "one tool is a round button");
        assert_eq!(made(3.0, 1.0)[OUT + 2], 1.5 * STEP * 2.0);
        assert_eq!(made(2.0, 0.0)[OUT + 7], 0.0);
    }

    #[test]
    fn a_tap_is_seen_and_forgotten() {
        let mut s = made(0.0, 1.0);
        let r = s[OUT + 7];
        bar(&mut s, 3, 1.0, 0.0);
        bar(&mut s, 4, 1.0, 0.0);
        assert!(s[OUT + 7] > r * 1.05);
        rest(&mut s);
        assert!(absf(s[OUT + 7] - r) < 0.01);
    }

    #[test]
    fn marks() {
        let m = |s: &str| {
            let v: std::vec::Vec<u16> = s.encode_utf16().collect();
            mark(&v)
        };
        assert_eq!(m("\u{2610} milk"), [2, BOX, 0]);
        assert_eq!(m("\u{2611} "), [2, DONE, 0]);
        assert_eq!(m("\u{2022} a"), [2, DOT, 0]);
        assert_eq!(m("- a"), [2, DASH, 0]);
        assert_eq!(m("12. a"), [4, NUMBER, 12]);
        for s in ["", "-", "-5", "\u{2610}", "3.14", "12", "2.", ". a", "12345. a", "a - b"] {
            assert_eq!(m(s), [0, NONE, 0], "{s:?}");
        }
    }
}
