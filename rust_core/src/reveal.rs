//! The Home Screen arriving after an unlock: everything on the page falls away from the viewer into
//! its place, the middle first and the corners last, while the dock comes up from below.
//!
//! Each block is a point some way in front of the glass, seen in perspective from the middle of the
//! screen, whose depth is an under-damped spring. A block's size and its distance from the middle are
//! then the same number, which is what makes the page read as one thing with depth and not as many
//! things growing. All of it is a pure function of the time since the start: nothing is integrated,
//! so a late frame can neither pile up nor leave two icons out of step.

use crate::sys::*;

/// Natural frequency (1/s) and damping of the fall. It passes its place by about 1 %, once.
const OMEGA: f32 = 12.5;
const ZETA: f32 = 0.82;
/// How near a block starts: it is seen at 1 / (1 - DEPTH), 1.9 times its size.
const DEPTH: f32 = 0.47;
/// How long after the middle the corners set off, and the dock after the start.
const LAG: f32 = 0.085;
const DOCK_LAG: f32 = 0.03;
/// By now the last block is within a quarter of a pixel, and is put exactly where it belongs.
pub(crate) const END: f32 = LAG + 0.72;

/// Per block: x and y offset, scale, alpha. The dock's offset and alpha come after the last one.
pub(crate) const BLOCK: usize = 4;

/// The step response of the spring, 0 -> 1.
fn settle(t: f32) -> f32 {
    if t <= 0.0 {
        return 0.0;
    }
    let damp = sqrt(1.0 - ZETA * ZETA);
    let (a, w) = (ZETA * OMEGA * t, OMEGA * damp * t);
    unsafe { 1.0 - expf(-a) * (cosf(w) + ZETA / damp * sinf(w)) }
}

/// One frame, `t` seconds in. `geo` is the middle of the screen (x, y), the distance to its corners
/// and how far down the dock starts, then the middle of each block. False once all is at rest.
pub(crate) fn reveal(t: f32, geo: &[f32], out: &mut [f32]) -> bool {
    if geo.len() < 4 || out.len() < 2 {
        return false;
    }
    let (head, blocks) = geo.split_at(4);
    let n = (blocks.len() / 2).min((out.len() - 2) / BLOCK);
    let rest = t >= END;
    for i in 0..n {
        let (dx, dy) = (blocks[i * 2] - head[0], blocks[i * 2 + 1] - head[1]);
        let far = minf(sqrt(dx * dx + dy * dy) / maxf(head[2], 1.0), 1.0);
        let p = if rest { 1.0 } else { settle(t - LAG * far) };
        let s = 1.0 / (1.0 - DEPTH * (1.0 - p));
        out[i * BLOCK..][..BLOCK].copy_from_slice(&[dx * (s - 1.0), dy * (s - 1.0), s, smooth(p / 0.62)]);
    }
    let p = if rest { 1.0 } else { settle(t - DOCK_LAG) };
    out[n * BLOCK] = head[3] * (1.0 - p);
    out[n * BLOCK + 1] = smooth(p / 0.5);
    !rest
}

/// The most blocks one page can hold: 4 x 6.
const MAX: usize = 24;

/// `boolean nativeReveal(float t, int n, float[] geo, float[] out)`: see [`reveal`]; `n` blocks.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeReveal(env: Env, _c: Obj, t: f32, n: i32, geo: Obj, out: Obj) -> u8 {
    let n = (n.max(0) as usize).min(MAX);
    let (mut g, mut o) = ([0f32; 4 + 2 * MAX], [0f32; BLOCK * MAX + 2]);
    let (gl, ol) = (4 + 2 * n, BLOCK * n + 2);
    if alen(env, out) < ol || get_region(env, geo, GET_FLOAT_ARRAY_REGION, &mut g[..gl]) < gl {
        return 0;
    }
    let moving = reveal(t, &g[..gl], &mut o[..ol]);
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &o[..ol]);
    moving as u8
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The F22's screen: a block in the middle, one half-way out, one in the corner.
    const G: [f32; 10] = [360.0, 800.0, 877.0, 230.0, 360.0, 800.0, 360.0, 400.0, 0.0, 0.0];

    fn at(t: f32) -> ([f32; 14], bool) {
        let mut o = [0f32; 14];
        let m = reveal(t, &G, &mut o);
        (o, m)
    }

    #[test]
    fn starts_unseen_and_in_front_and_ends_exactly_in_place() {
        let (o, moving) = at(0.0);
        assert!(moving);
        for b in o[..12].chunks(4) {
            assert!(b[3] == 0.0 && b[2] > 1.8 && b[2] < 2.0);
        }
        assert!(o[0] == 0.0 && o[1] == 0.0, "the middle has nowhere to go");
        assert!(o[5] < -300.0 && o[8] < -300.0, "the others start further out");
        assert_eq!((o[12], o[13]), (230.0, 0.0));
        let (o, moving) = at(END);
        assert!(!moving);
        for b in o[..12].chunks(4) {
            assert_eq!(b, [0.0, 0.0, 1.0, 1.0]);
        }
        assert_eq!((o[12], o[13]), (0.0, 1.0));
    }

    #[test]
    fn the_last_step_onto_the_grid_cannot_be_seen() {
        let (o, moving) = at(END - 1e-4);
        assert!(moving);
        for i in [0, 1, 4, 5, 8, 9, 12] {
            assert!(absf(o[i]) < 0.25, "{i}: {}", o[i]);
        }
    }

    #[test]
    fn the_middle_leads_and_no_frame_jumps() {
        let (mut last, _) = at(0.0);
        for f in 1..=80 {
            let (o, _) = at(f as f32 / 90.0);
            if f < 18 {
                assert!(o[2] < o[6] && o[6] <= o[10], "frame {f}"); // the corner has yet to leave at first
            }
            for k in 0..3 {
                let b = k * 4;
                assert!(o[b + 2] > 0.985, "sinks too far at {f}");
                assert!(absf(o[b + 2] - last[b + 2]) < 0.11, "block {k} jumps at {f}");
                assert!(o[b + 3] >= last[b + 3] - 1e-4, "block {k} fades at {f}");
            }
            last = o;
        }
    }

    #[test]
    fn short_arrays_are_left_alone() {
        assert!(!reveal(0.1, &G[..3], &mut [0f32; 14]));
        assert!(!reveal(0.1, &G, &mut [0f32; 1]));
        let mut o = [7f32; 6]; // room for one block and the dock
        assert!(reveal(0.1, &G, &mut o));
        assert!(o.iter().all(|v| *v != 7.0));
    }
}
