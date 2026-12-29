//! Dynamic Island: the morph between the compact pill around the camera notch and the expanded
//! card, plus the live glyphs inside it (equalizer bars, call waveform).
//!
//! One under-damped spring drives a progress value p (0 compact, 1 expanded; it overshoots both
//! ends, which is the liquid "settle"). Everything drawn is a pure function of p, so the Java
//! side holds no animation state beyond the two spring floats.

use crate::sys::*;

/// The compact pill and the expanded card, in pixels. Both are centred on `cx`.
#[derive(Clone, Copy)]
pub(crate) struct Geo {
    pub(crate) cx: f32,
    pub(crate) cw: f32,
    pub(crate) ch: f32,
    pub(crate) ctop: f32,
    pub(crate) ew: f32,
    pub(crate) eh: f32,
    pub(crate) etop: f32,
    /// Corner radius of the expanded card.
    pub(crate) er: f32,
}

/// One frame: left, top, right, bottom, radius, compact content alpha, expanded content alpha,
/// expanded content scale.
pub(crate) fn frame(g: &Geo, p: f32) -> [f32; 8] {
    // Width leads and height follows, so the pill first stretches sideways and then drops open,
    // instead of scaling like a rectangle.
    let pc = clampf(p, 0.0, 1.0);
    let over = p - pc; // spring overshoot past either end
    let pw = 1.0 - (1.0 - pc) * (1.0 - pc) + over;
    let ph = pc * pc * (3.0 - 2.0 * pc) + over * 0.6;
    let w = maxf(g.cw + (g.ew - g.cw) * pw, g.ch);
    let h = maxf(g.ch + (g.eh - g.ch) * ph, g.ch * 0.86);
    let top = g.ctop + (g.etop - g.ctop) * pc;
    let r = minf(h * 0.5, g.ch * 0.5 + (g.er - g.ch * 0.5) * pc);
    [
        g.cx - w * 0.5,
        top,
        g.cx + w * 0.5,
        top + h,
        r,
        smooth(1.0 - pc * 3.2),
        smooth((pc - 0.42) / 0.5),
        0.9 + 0.1 * smooth((pc - 0.3) / 0.7),
    ]
}

/// Heights (0..1) of the equalizer / waveform bars at time `t` seconds. `energy` 1 is playing,
/// 0 is paused (a flat row of dots); in between the bars sink smoothly.
pub(crate) fn bars(t: f32, energy: f32, out: &mut [f32]) {
    let e = clampf(energy, 0.0, 1.0);
    let n = out.len();
    for (i, o) in out.iter_mut().enumerate() {
        let k = i as f32;
        // Two incommensurate sines per bar: lively, never visibly periodic, no RNG state.
        let a = unsafe { sinf(t * (5.3 + 1.9 * k) + k * 1.7) };
        let b = unsafe { sinf(t * (2.1 + 0.7 * k) + k * 4.1) };
        let centre = 1.0 - absf((k + 0.5) / n as f32 - 0.5) * 0.7; // middle bars reach higher
        let live = (0.5 + 0.5 * a) * (0.62 + 0.38 * b) * centre;
        *o = clampf(0.16 + e * (0.18 + 0.66 * live), 0.0, 1.0);
    }
}

// ───────────────────────────── JNI ─────────────────────────────

/// `int nativeIsland(float[] state, float target, float dt, float[] geo, float[] out)`
///
/// Steps the morph spring `state = {p, velocity}` towards `target` (0 or 1) and writes the frame
/// (see [`frame`]) for `geo = {cx, compactW, compactH, compactTop, expandedW, expandedH,
/// expandedTop, expandedRadius}`. Returns 1 while it is still moving.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeIsland(
    env: Env,
    _c: Obj,
    state: Obj,
    target: f32,
    dt: f32,
    geo: Obj,
    out: Obj,
) -> i32 {
    let mut s = [0f32; 2];
    let mut g = [0f32; 8];
    if get_region(env, state, GET_FLOAT_ARRAY_REGION, &mut s) < 2 || get_region(env, geo, GET_FLOAT_ARRAY_REGION, &mut g) < 8 {
        return 0;
    }
    let mut sp = Sp { x: s[0], v: s[1], t: target };
    // Opening is springy; closing is a little stiffer and better damped, like the real thing.
    let (om, zeta) = if target > 0.5 { (19.0, 0.70) } else { (22.0, 0.82) };
    let moving = sp.step(clampf(dt, 0.0, 0.05), om, zeta, 0.0015);
    s[0] = sp.x;
    s[1] = sp.v;
    set_region(env, state, SET_FLOAT_ARRAY_REGION, &s);
    let geo = Geo { cx: g[0], cw: g[1], ch: g[2], ctop: g[3], ew: g[4], eh: g[5], etop: g[6], er: g[7] };
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &frame(&geo, sp.x));
    moving as i32
}

/// `void nativeBars(float t, float energy, float[] out)`: one height per element of `out`.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeBars(env: Env, _c: Obj, t: f32, energy: f32, out: Obj) {
    let mut buf = [0f32; 16];
    let n = alen(env, out).min(buf.len());
    bars(t, energy, &mut buf[..n]);
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &buf[..n]);
}

#[cfg(test)]
mod tests {
    use super::*;

    const G: Geo = Geo { cx: 360.0, cw: 280.0, ch: 56.0, ctop: 4.0, ew: 680.0, eh: 300.0, etop: 16.0, er: 72.0 };

    #[test]
    fn ends_are_exactly_the_pill_and_the_card() {
        let a = frame(&G, 0.0);
        assert_eq!(&a[..5], &[220.0, 4.0, 500.0, 60.0, 28.0]);
        assert_eq!((a[5], a[6]), (1.0, 0.0));
        let b = frame(&G, 1.0);
        assert_eq!(&b[..5], &[20.0, 16.0, 700.0, 316.0, 72.0]);
        assert_eq!((b[5], b[6], b[7]), (0.0, 1.0, 1.0));
    }

    #[test]
    fn stays_a_centred_capsule_all_the_way() {
        let mut last_w = 0.0;
        for i in -20..=130 {
            let f = frame(&G, i as f32 / 100.0);
            let (w, h) = (f[2] - f[0], f[3] - f[1]);
            assert!((f[0] + f[2] - 720.0).abs() < 1e-3, "centred");
            assert!(w >= h, "never taller than wide");
            assert!(f[4] <= h * 0.5 + 1e-3 && f[4] > 0.0, "radius fits");
            assert!(f[5] >= 0.0 && f[5] <= 1.0 && f[6] >= 0.0 && f[6] <= 1.0);
            assert!(f[5] == 0.0 || f[6] == 0.0, "the two layouts never show together");
            assert!(w >= last_w, "width grows with progress");
            last_w = w;
        }
    }

    #[test]
    fn overshoot_bounces_the_size() {
        assert!(frame(&G, 1.06)[3] > frame(&G, 1.0)[3]);
        assert!(frame(&G, -0.06)[2] - frame(&G, -0.06)[0] < 280.0);
    }

    #[test]
    fn spring_settles_on_both_targets() {
        for target in [1.0f32, 0.0] {
            let mut sp = Sp { x: 1.0 - target, v: 0.0, t: target };
            let (om, zeta) = if target > 0.5 { (19.0, 0.70) } else { (22.0, 0.82) };
            let mut frames = 0;
            let mut peak = 0.0f32;
            while sp.step(1.0 / 90.0, om, zeta, 0.0015) {
                peak = maxf(peak, absf(sp.x - (1.0 - target)));
                frames += 1;
                assert!(frames < 200, "must come to rest");
            }
            assert_eq!(sp.x, target);
            assert!(peak > 1.0 && peak < 1.12, "a small visible overshoot, got {peak}");
        }
    }

    #[test]
    fn bars_are_bounded_and_rest_flat() {
        let mut b = [0f32; 5];
        for i in 0..500 {
            bars(i as f32 * 0.037, 1.0, &mut b);
            for v in b {
                assert!((0.16..=1.0).contains(&v));
            }
        }
        bars(3.3, 0.0, &mut b);
        assert_eq!(b, [0.16; 5]);
        let mut c = [0f32; 5];
        bars(1.0, 1.0, &mut b);
        bars(1.2, 1.0, &mut c);
        assert_ne!(b, c);
    }
}
