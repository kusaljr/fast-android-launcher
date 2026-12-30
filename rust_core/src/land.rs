//! One of our own apps going home: its picture shrinks from the full screen into its icon while the
//! Home Screen comes forward behind it.
//!
//! Width, shape and place are three springs. The shape leads, so that the picture is all but square by
//! the time the icon shows through it and neither is seen stretched; the place sets off upwards, as the
//! finger that let go of it did, and so describes an arc and not a line. Like the reveal it is a pure
//! function of the time since the start.

use crate::sys::*;

/// Natural frequencies (1/s): critically damped, so nothing gets smaller than the icon it turns into.
const SIZE: f32 = 16.0;
const SHAPE: f32 = 21.0;
const PLACE: f32 = 15.0;
/// The throw, in screen heights per second.
const THROW: f32 = 1.6;
/// By now everything is within half a pixel, and is put exactly where it belongs.
pub(crate) const END: f32 = 0.66;

pub(crate) const GEO: usize = 9;
pub(crate) const OUT: usize = 8;

/// What is left of 1 on the way to 0, having set off at `v` per second.
fn left(w: f32, t: f32, x: f32, v: f32) -> f32 {
    unsafe { (x + (v + w * x) * t) * expf(-w * t) }
}

/// `t` seconds in. geo = {screen width, height, its corner radius, middle x and y of the icon, its side,
/// its corner radius, 1 if there is an icon there, its height to its side: 1, but for the Island}. out = {left, top, right, bottom, corner radius,
/// picture alpha, icon alpha, how far back Home still is (1..0)}. False once it is down.
pub(crate) fn land(t: f32, geo: &[f32; GEO], out: &mut [f32; OUT]) -> bool {
    let [sw, sh, sr, ix, iy, side, ir, icon, flat] = *geo;
    if t >= END || sw <= 0.0 {
        let (h, v) = (side / 2.0, side * flat / 2.0);
        *out = [ix - h, iy - v, ix + h, iy + v, ir, 0.0, icon, 0.0];
        return false;
    }
    let t = maxf(t, 0.0);
    let (size, shape) = (left(SIZE, t, 1.0, 0.0), left(SHAPE, t, 1.0, 0.0));
    let w = side + (sw - side) * size;
    let h = w * (flat + (sh / sw - flat) * shape);
    let x = ix + left(PLACE, t, sw / 2.0 - ix, 0.0);
    let y = iy + left(PLACE, t, sh / 2.0 - iy, -THROW * sh);
    let done = 1.0 - size;
    let (pic, ico) = if icon > 0.0 {
        // The picture goes only from behind an icon that already hides it.
        (1.0 - smooth((done - 0.9) / 0.07), smooth((done - 0.5) / 0.38))
    } else {
        (1.0 - smooth((done - 0.5) / 0.42), 0.0)
    };
    *out = [x - w / 2.0, y - h / 2.0, x + w / 2.0, y + h / 2.0, ir + (sr - ir) * size, pic, ico, shape];
    true
}

/// `boolean nativeLand(float t, float[] geo, float[] out)`: see [`land`].
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeLand(env: Env, _c: Obj, t: f32, geo: Obj, out: Obj) -> u8 {
    let (mut g, mut o) = ([0f32; GEO], [0f32; OUT]);
    if alen(env, out) < OUT || get_region(env, geo, GET_FLOAT_ARRAY_REGION, &mut g) < GEO {
        return 0;
    }
    let moving = land(t, &g, &mut o);
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &o);
    moving as u8
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The F22: an icon in the grid, one in the dock, and none.
    const GRID: [f32; GEO] = [720.0, 1600.0, 60.0, 108.0, 544.0, 113.0, 26.0, 1.0, 1.0];
    const DOCK: [f32; GEO] = [720.0, 1600.0, 60.0, 612.0, 1476.0, 113.0, 26.0, 1.0, 1.0];
    const NONE: [f32; GEO] = [720.0, 1600.0, 60.0, 360.0, 800.0, 113.0, 26.0, 0.0, 1.0];

    fn at(t: f32, g: &[f32; GEO]) -> ([f32; OUT], bool) {
        let mut o = [0f32; OUT];
        let m = land(t, g, &mut o);
        (o, m)
    }

    #[test]
    fn begins_as_the_whole_screen_and_ends_as_the_icon() {
        for g in [&GRID, &DOCK, &NONE] {
            let (o, moving) = at(0.0, g);
            assert!(moving);
            for (v, want) in o.iter().zip([0.0, 0.0, 720.0, 1600.0, 60.0, 1.0, 0.0, 1.0]) {
                assert!(absf(v - want) < 1e-3, "{v} {want}");
            }
            let (o, moving) = at(END, g);
            assert!(!moving);
            assert_eq!(o, [g[3] - 56.5, g[4] - 56.5, g[3] + 56.5, g[4] + 56.5, 26.0, 0.0, g[7], 0.0]);
        }
    }

    #[test]
    fn the_last_step_cannot_be_seen() {
        for g in [&GRID, &DOCK, &NONE] {
            let (a, b) = (at(END - 1e-4, g).0, at(END, g).0);
            for i in 0..4 {
                assert!(absf(a[i] - b[i]) < 0.7, "{i}: {} {}", a[i], b[i]);
            }
            assert!(absf(a[5] - b[5]) < 0.01 && absf(a[6] - b[6]) < 0.01 && a[7] < 0.001);
        }
    }

    #[test]
    fn only_ever_shrinks_and_never_shows_a_hole() {
        for g in [&GRID, &DOCK, &NONE] {
            let mut last = at(0.0, g).0;
            for f in 1..60 {
                let (o, _) = at(f as f32 / 90.0, g);
                let (w, h) = (o[2] - o[0], o[3] - o[1]);
                assert!(w <= last[2] - last[0] + 0.01 && h <= last[3] - last[1] + 0.01, "grows at {f}");
                assert!(w >= 112.99 && h >= w - 0.01, "smaller than the icon, or lying down, at {f}");
                assert!(o[7] <= last[7], "Home falls back at {f}");
                if g[7] > 0.0 {
                    assert!(o[5] == 1.0 || o[6] > 0.999, "see-through at {f}");
                    assert!(o[6] < 0.02 || h / w < 1.35, "icon stretched {} at {f}", h / w);
                }
                last = o;
            }
        }
    }

    #[test]
    fn is_thrown_upwards_first() {
        let mid = |o: [f32; OUT]| (o[1] + o[3]) / 2.0;
        assert!(mid(at(0.012, &DOCK).0) < 792.0 && mid(at(0.3, &DOCK).0) > 1300.0);
    }
}
