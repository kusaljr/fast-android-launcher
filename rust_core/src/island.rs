//! Dynamic Island: the morph between the compact pill around the camera notch and the expanded
//! card, plus the live glyphs inside it (equalizer bars, call waveform, the music card's wavy
//! seek bar) and the colours that card takes from the album art.
//!
//! Two under-damped springs drive the progress of its height, p, and of its width, q (0 compact,
//! 1 expanded; they overshoot both ends, which is the liquid "settle"). The width is the quicker one,
//! so opening it stretches sideways and then drops open, and closing it is squeezed together before
//! it is drawn up. Everything drawn is a pure function of the two.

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
pub(crate) fn frame(g: &Geo, p: f32, q: f32) -> [f32; 8] {
    let pc = clampf(p, 0.0, 1.0);
    let ph = pc + (p - pc) * 0.6; // spring overshoot past either end
    let w = maxf(g.cw + (g.ew - g.cw) * q, g.ch);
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
        smooth((pc - 0.32) / 0.4),
        minf(w / maxf(g.ew, 1.0), 1.0), // squeezed along with the card, never cut off by its edge
    ]
}

/// The card is to become another one while it is open: carries `s` over from the geometry `a` to `b`, so
/// that the frame it stands for stays what it is, and the springs take it from there to its new size.
pub(crate) fn reshape(s: &mut [f32; 4], a: &Geo, b: &Geo) {
    let now = frame(a, s[0], s[2]);
    let carry = |x: f32, v: f32, from: f32, to: f32, soft: f32| {
        let q = x / maxf(to, 1.0);
        let q = if q > 1.0 { 1.0 + (q - 1.0) / soft } else { q };
        (q, v * from / maxf(to, 1.0))
    };
    let (q, qv) = carry(now[2] - now[0] - b.cw, s[3], a.ew - a.cw, b.ew - b.cw, 1.0);
    let (p, pv) = carry(now[3] - now[1] - b.ch, s[1], a.eh - a.ch, b.eh - b.ch, 0.6); // as frame() softens it
    *s = [p, pv, q, qv];
}

/// Steps `s = {p, velocity, q, velocity}` towards `target`. True while either moves.
pub(crate) fn morph(s: &mut [f32; 4], target: f32, dt: f32) -> bool {
    // {height, width}: rate and damping. Closing, the width swings a little past the pill: the squish.
    // On into the notch it only glides, so that the pill it has just become can be seen.
    let k = if target > 0.5 {
        [(23.0, 0.78), (29.0, 0.80)]
    } else if target > -0.1 {
        [(20.0, 0.84), (27.0, 0.66)]
    } else {
        [(12.0, 1.0), (12.0, 1.0)]
    };
    let mut moving = false;
    for (i, (om, zeta)) in k.iter().enumerate() {
        let mut sp = Sp { x: s[i * 2], v: s[i * 2 + 1], t: target };
        moving |= sp.step(dt, *om, *zeta, 0.0015);
        s[i * 2] = sp.x;
        s[i * 2 + 1] = sp.v;
    }
    moving
}

/// The status bar's clock and its signal, Wi-Fi and battery, either side of the Island. They stand in
/// the middle of the room it leaves them, so its edge pushes them aside and draws them back in; under
/// the open card they are gone, and they come back out of it as it closes, a little behind its edge.
///
/// `s = {how far they are out (0..1), velocity}` steps towards `shown`. Per side, all measured from
/// that side of the screen: `room` is the Island's edge, `rest` where they stand without an Island,
/// `least` as far out as they go. Writes {left x, right x, alpha, scale}. True while they move by
/// themselves.
pub(crate) fn ears(s: &mut [f32; 2], shown: f32, dt: f32, room: [f32; 2], rest: [f32; 2], least: [f32; 2], out: &mut [f32; 4]) -> bool {
    let mut sp = Sp { x: s[0], v: s[1], t: shown };
    let moving = sp.step(dt, if shown > 0.5 { 15.0 } else { 30.0 }, 1.0, 0.002);
    *s = [sp.x, sp.v];
    for i in 0..2 {
        out[i] = minf(rest[i], maxf(room[i] * 0.5, least[i]));
    }
    let e = clampf(sp.x, 0.0, 1.0);
    out[2] = smooth(e);
    out[3] = 0.8 + 0.2 * e;
    moving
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

/// After this many seconds the seek bar's wave is back where it began: every rate in [`squiggle`]
/// is a whole number of turns in it, so the caller (SQUIGGLE_LOOP in Core.java) can wrap its clock here without a jump.
#[cfg(test)]
pub(crate) const SQUIGGLE_LOOP: f32 = 100.0;

/// The played part of the seek bar, from `x0` to the thumb at `x1`: heights (within +-`amp`) every
/// `step` pixels from `x0`, the last one at `x1` itself. Returns how many.
///
/// One sine would repeat itself all the way along. Here its crests are squeezed and stretched by a
/// slow warp, a finer ripple rides on it, and swells of two different lengths run through it from
/// the thumb backwards, each at its own pace, so that loud and quiet stretches keep changing
/// places. `seed` (0..1, the song's) sets the wavelength and where all of these start.
pub(crate) fn squiggle(x0: f32, x1: f32, step: f32, len: f32, amp: f32, t: f32, seed: f32, out: &mut [f32]) -> usize {
    let wave = |turns: f32| unsafe { sinf((turns - (turns as i32) as f32) * core::f32::consts::TAU) };
    let len = maxf(len * (0.85 + 0.4 * seed), 1.0);
    let (step, span) = (maxf(step, 0.5), maxf(x1 - x0, 0.0));
    let mut n = 0;
    while n < out.len() {
        let x = n as f32 * step;
        if x >= span || n + 1 == out.len() {
            out[n] = 0.0; // on the line, where the thumb is
            return n + 1;
        }
        let u = x / len;
        let warp = 0.20 * wave(u * 0.27 + t * 0.09 + seed * 7.0) + 0.09 * wave(u * 0.61 + t * 0.17 + seed * 3.0);
        let body = wave(u + t * 0.62 + warp + seed * 5.0);
        let ripple = wave(u * 1.83 + t * 1.07 + seed * 11.0);
        let swell = 0.5 + 0.30 * wave(u * 0.19 + t * 0.43 + seed * 13.0) + 0.20 * wave(u * 0.43 + t * 0.71 + seed * 17.0);
        // The quiet stretches are still plainly a wave.
        let loud = 0.32 + 0.68 * swell;
        out[n] = amp * loud * (0.86 * body + 0.14 * ripple) * smooth((span - x) / len);
        n += 1;
    }
    n
}

fn hsl(h: f32, s: f32, l: f32) -> u32 {
    let a = s * minf(l, 1.0 - l);
    let ch = |n: f32| {
        let mut k = n + h * 12.0;
        while k >= 12.0 {
            k -= 12.0;
        }
        let v = l - a * maxf(-1.0, minf(minf(k - 3.0, 9.0 - k), 1.0));
        (clampf(v, 0.0, 1.0) * 255.0 + 0.5) as u32
    };
    0xFF00_0000 | ch(0.0) << 16 | ch(8.0) << 8 | ch(4.0)
}

/// Album art to the card's three colours: a pastel accent, the ink on top of it, and the dark
/// shade laid over the art. The hue is the one with the most colour behind it; greyscale art
/// gives neutral ones.
pub(crate) fn palette(px: &[u32]) -> [u32; 3] {
    const BINS: usize = 12;
    let mut weight = [0f32; BINS];
    let mut hue = [0f32; BINS];
    let mut total = 0.0;
    for &c in px {
        let (r, g, b) = ((c >> 16 & 255) as f32 / 255.0, (c >> 8 & 255) as f32 / 255.0, (c & 255) as f32 / 255.0);
        let hi = maxf(r, maxf(g, b));
        let chroma = hi - minf(r, minf(g, b));
        if chroma < 0.06 {
            continue;
        }
        let h = if hi == r {
            (g - b) / chroma + if g < b { 6.0 } else { 0.0 }
        } else if hi == g {
            (b - r) / chroma + 2.0
        } else {
            (r - g) / chroma + 4.0
        } / 6.0;
        let i = ((h * BINS as f32) as usize).min(BINS - 1);
        let w = chroma * chroma;
        weight[i] += w;
        hue[i] += w * h;
        total += w;
    }
    let mut best = 0;
    for i in 1..BINS {
        if weight[i] > weight[best] {
            best = i;
        }
    }
    let strength = smooth(total / maxf(px.len() as f32, 1.0) / 0.02);
    let h = if weight[best] > 0.0 { hue[best] / weight[best] } else { 0.0 };
    [hsl(h, 0.78 * strength, 0.83), hsl(h, 0.55 * strength, 0.13), hsl(h, 0.42 * strength, 0.11)]
}

/// The two colours a cover is made of, for light: the one there is most of, then the most of another hue
/// (the first again, if it is alone). As vivid as they are on the cover, and lifted only as far as
/// light on a wallpaper needs. A grey cover gives white light.
fn cover_light(px: &[u32]) -> [u32; 2] {
    const BINS: usize = 24;
    // Per hue: weight, hue, saturation, lightness, each times the weight.
    let mut bin = [[0f32; 4]; BINS];
    let mut total = 0.0;
    for &c in px {
        let (r, g, b) = ((c >> 16 & 255) as f32 / 255.0, (c >> 8 & 255) as f32 / 255.0, (c & 255) as f32 / 255.0);
        let (hi, lo) = (maxf(r, maxf(g, b)), minf(r, minf(g, b)));
        let chroma = hi - lo;
        if chroma < 0.05 {
            continue;
        }
        let h = if hi == r {
            (g - b) / chroma + if g < b { 6.0 } else { 0.0 }
        } else if hi == g {
            (b - r) / chroma + 2.0
        } else {
            (r - g) / chroma + 4.0
        } / 6.0;
        let l = (hi + lo) * 0.5;
        let s = chroma / maxf(1.0 - absf(2.0 * l - 1.0), 0.05);
        // Skin and wood are on most covers and mean little: orange has to be vivid to count.
        let dull = if h > 0.01 && h < 0.13 { smooth((s - 0.35) / 0.4) * 0.85 + 0.15 } else { 1.0 };
        let w = chroma * chroma * dull;
        let b = &mut bin[((h * BINS as f32) as usize).min(BINS - 1)];
        for (sum, v) in b.iter_mut().zip([1.0, h, s, l]) {
            *sum += w * v;
        }
        total += w;
    }
    let grey = 1.0 - smooth(total / maxf(px.len() as f32, 1.0) / 0.012);
    let shine = |b: &[f32; 4]| {
        let n = maxf(b[0], 1e-6);
        let s = clampf(b[2] / n * 1.1, 0.0, 0.84) * (1.0 - grey); // light, not neon
        hsl(b[1] / n, s, clampf(b[3] / n + 0.2, 0.64, 0.78) + 0.14 * grey)
    };
    // A hue lies across two bins as often as not.
    let near = |i: usize| bin[i][0] + 0.5 * (bin[(i + 1) % BINS][0] + bin[(i + BINS - 1) % BINS][0]);
    let mut one = 0;
    for i in 1..BINS {
        if near(i) > near(one) {
            one = i;
        }
    }
    let mut two = one;
    for i in 0..BINS {
        let away = (i + BINS - one) % BINS;
        if away.min(BINS - away) >= 3 && near(i) > 0.08 * near(one) && (two == one || near(i) > near(two)) {
            two = i;
        }
    }
    [shine(&bin[one]), shine(&bin[two])]
}

/// Makes a cover (`w` wide) into glass for a line of text to be cut from: lifts it until even its
/// darkest parts read as letters, each colour keeping its hue, and returns the first of the `rows`
/// rows with the most going on in them. A face or a sleeve's lettering beats its plain margin.
fn cover_glass(px: &mut [u32], w: usize, rows: usize) -> usize {
    let h = if w == 0 { 0 } else { px.len() / w };
    if h == 0 || rows >= h {
        lift(px);
        return 0;
    }
    let detail = |y: usize| -> u32 {
        let row = &px[y * w..(y + 1) * w];
        // Across a few pixels: shapes count, not noise.
        row.iter().zip(row.iter().skip(4)).map(|(a, b)| (0..24).step_by(8).map(|s| (a >> s & 255).abs_diff(b >> s & 255)).sum::<u32>()).sum::<u32>() / w as u32
    };
    let mut sum: u32 = (0..rows).map(detail).sum();
    let (mut best, mut most) = (0, 0f32);
    for y in 0..=h - rows {
        if y > 0 {
            sum = sum + detail(y + rows - 1) - detail(y - 1);
        }
        // What a cover is about is rather in its middle than along its edge.
        let off = absf((y + rows / 2) as f32 / h as f32 - 0.5);
        let v = sum as f32 * (1.0 - 0.5 * off) + 0.001 * (1.0 - off);
        if v > most {
            (best, most) = (y, v);
        }
    }
    lift(&mut px[best * w..(best + rows) * w]);
    best
}

/// Spreads what light and dark there is over the bright half, so that any cover shines and still shows
/// its shapes, a murky one as well as a pale one, and makes its colours a little more of what they are.
fn lift(px: &mut [u32]) {
    let rgb = |p: u32| [(p >> 16 & 255) as f32, (p >> 8 & 255) as f32, (p & 255) as f32];
    let luma = |c: &[f32; 3]| 0.299 * c[0] + 0.587 * c[1] + 0.114 * c[2];
    let mut hist = [0usize; 256];
    for &p in px.iter() {
        hist[(luma(&rgb(p)) as usize).min(255)] += 1;
    }
    // The darkest and brightest few do not count.
    let few = px.len() / 25;
    let edge = |at: fn(usize) -> usize| {
        let mut n = 0;
        let i = (0..256).find(|&i| {
            n += hist[at(i)];
            n > few
        });
        at(i.unwrap_or(0)) as f32
    };
    let (lo, hi) = (edge(|i| i), edge(|i| 255 - i));
    // A plain cover stays plain: its noise is not blown up into a pattern.
    let span = maxf(hi - lo, 70.0);
    let base = 236.0 - 104.0 * minf((hi - lo) / 70.0, 1.0);
    for p in px {
        let c = rgb(*p);
        let l = luma(&c);
        let goal = base + (236.0 - base) * clampf((l - lo) / span, 0.0, 1.0);
        let gain = goal / maxf(l, 10.0);
        let v = c.map(|v| clampf(goal + (v * gain - goal) * 1.25, 0.0, 255.0));
        let rest = maxf(goal - luma(&v), 0.0); // what the colour cannot give, white does
        let v = v.map(|v| minf(v + rest, 255.0) as u32);
        *p = 0xFF00_0000 | v[0] << 16 | v[1] << 8 | v[2];
    }
}

/// `int nativeCoverGlass(int[] argb, int w, int rows)`: see [`cover_glass`]; in place.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeCoverGlass(env: Env, _c: Obj, argb: Obj, w: i32, rows: i32) -> i32 {
    let n = alen(env, argb);
    let p: *mut u32 = pin(env, argb);
    if p.is_null() {
        return 0;
    }
    let y = cover_glass(core::slice::from_raw_parts_mut(p, n), w.max(0) as usize, rows.max(0) as usize);
    unpin(env, argb, p);
    y as i32
}

/// `void nativeCoverLight(int[] argb, int[] out)`: see [`cover_light`]. At most 1024 pixels count.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeCoverLight(env: Env, _c: Obj, argb: Obj, out: Obj) {
    let mut px = [0u32; 1024];
    let n = alen(env, argb).min(px.len());
    get_region(env, argb, GET_INT_ARRAY_REGION, &mut px[..n]);
    set_region(env, out, SET_INT_ARRAY_REGION, &cover_light(&px[..n]));
}

// ───────────────────────────── liquid edge ─────────────────────────────

/// Points of the surface, evenly spaced along the outline from the middle of the top, clockwise.
pub(crate) const SITES: usize = 64;
/// Offset and velocity of every site along its outward normal, then the half width and the bottom
/// of the frame before (0: there was none).
pub(crate) const LIQUID: usize = SITES * 2 + 2;
/// How far the surface reaches out of the rounded rectangle and into it, where the curve starts,
/// then two control points and an end point per site.
pub(crate) const OUTLINE: usize = 4 + SITES * 6;

/// The finger on the surface: where it went down, how far it has dragged since, 1 while it is there.
#[derive(Clone, Copy, Default)]
pub(crate) struct Touch {
    pub(crate) x: f32,
    pub(crate) y: f32,
    pub(crate) dx: f32,
    pub(crate) dy: f32,
    pub(crate) on: f32,
}

/// Point and outward normal at distance `s` along the outline of `b = {left, top, right, bottom, radius}`,
/// whose length is `len`.
fn site(b: &[f32], len: f32, s: f32) -> [f32; 4] {
    let (cx, hw, h) = ((b[0] + b[2]) * 0.5, (b[2] - b[0]) * 0.5, b[3] - b[1]);
    let r = maxf(b[4], 0.01);
    let (flat, wall, arc) = (hw - r, h - 2.0 * r, r * core::f32::consts::FRAC_PI_2);
    // The left half is the right one in the mirror.
    let (mut s, side) = if s > len * 0.5 { (len - s, -1.0) } else { (s, 1.0) };
    if s < flat {
        return [cx + side * s, b[1], 0.0, -1.0];
    }
    s -= flat;
    if s < arc {
        let (sn, cs) = unsafe { (sinf(s / r), cosf(s / r)) };
        return [cx + side * (flat + r * sn), b[1] + r - r * cs, side * sn, -cs];
    }
    s -= arc;
    if s < wall {
        return [cx + side * hw, b[1] + r + s, side, 0.0];
    }
    s -= wall;
    if s < arc {
        let (sn, cs) = unsafe { (sinf(s / r), cosf(s / r)) };
        return [cx + side * (flat + r * cs), b[3] - r + r * sn, side * cs, sn];
    }
    s -= arc;
    [cx + side * maxf(flat - s, 0.0), b[3], 0.0, 1.0]
}

/// One frame of the Island's surface around the frame `b` (see [`frame`]). `d` is the density and
/// `lim` about how far, in pixels, the surface may stray. True until it is at rest, when the outline is
/// the plain rounded rectangle again.
///
/// Every site hangs on a spring at the edge of the rectangle and pulls on its neighbours (surface
/// tension), all of it quick and well damped: it swells while the Island moves, not after it, and
/// does not ripple on. What moves it: the
/// edge pouring outwards runs ahead in the middle and is held back at the corners (drawing in, it does
/// the opposite, by half), and a finger draws the surface after it. The top hangs from the notch and
/// stays put.
pub(crate) fn liquid(st: &mut [f32; LIQUID], b: &[f32], touch: &Touch, lim: f32, d: f32, dt: f32, out: &mut [f32; OUTLINE]) -> bool {
    const STIFF: f32 = 3600.0;
    const DRAG: f32 = 78.0;
    const TENSION: f32 = 12000.0;
    const VISCOUS: f32 = 14.0;
    /// Seconds the middle of an edge runs ahead of the edge.
    const LEAD: f32 = 0.022;
    const STEPS: usize = 6;
    let dt = clampf(dt, 0.0, 1.0 / 30.0);
    let (cx, hw, h) = ((b[0] + b[2]) * 0.5, maxf((b[2] - b[0]) * 0.5, 1.0), maxf(b[3] - b[1], 1.0));
    let r = maxf(b[4], 0.01);
    let len = 4.0 * (hw - r) + 2.0 * (h - 2.0 * r) + 4.0 * r * core::f32::consts::FRAC_PI_2;
    let lim = minf(lim, h * 0.3);
    let (mut vw, mut vh) = (0.0, 0.0);
    if dt > 0.0 && st[SITES * 2] > 0.0 {
        vw = (hw - st[SITES * 2]) / dt;
        vh = (b[3] - st[SITES * 2 + 1]) / dt;
    }
    st[SITES * 2] = hw;
    st[SITES * 2 + 1] = b[3];

    let mut at = [[0f32; 4]; SITES];
    let mut goal = [0f32; SITES];
    let mut free = [0f32; SITES];
    let mut moving = false;
    for i in 0..SITES {
        let p = site(b, len, (i as f32 + 0.5) * len / SITES as f32);
        let (qx, qy) = ((p[0] - cx) / hw, (p[1] - b[1]) / h * 2.0 - 1.0);
        let pi = core::f32::consts::PI;
        let (down, out) = unsafe { (0.35 + 0.65 * cosf(pi * qx), cosf(0.5 * pi * qy)) };
        let mut g = LEAD * (vh * maxf(p[3], 0.0) * down + 0.6 * vw * absf(p[2]) * out);
        if vh < 0.0 {
            g *= 0.5;
        }
        if touch.on > 0.0 {
            let (x, y) = ((p[0] - touch.x) / (50.0 * d), (p[1] - touch.y) / (50.0 * d));
            g += (4.0 * d + touch.dx * p[2] + touch.dy * p[3]) * unsafe { expf(-0.5 * (x * x + y * y)) };
        }
        free[i] = smooth((qy + 1.0) / 0.9);
        goal[i] = free[i] * g / (1.0 + absf(g) / maxf(lim, 0.01));
        moving |= absf(goal[i]) > 0.2;
        at[i] = p;
    }

    let (u, rest) = st.split_at_mut(SITES);
    let v = &mut rest[..SITES];
    let step = dt / STEPS as f32;
    for _ in 0..STEPS {
        let mut push = [0f32; SITES];
        for i in 0..SITES {
            let (a, c) = ((i + SITES - 1) % SITES, (i + 1) % SITES);
            push[i] = STIFF * (goal[i] - u[i]) - DRAG * v[i]
                + TENSION * (u[a] - 2.0 * u[i] + u[c])
                + VISCOUS * (v[a] - 2.0 * v[i] + v[c]);
        }
        for i in 0..SITES {
            v[i] += push[i] * step;
            u[i] += v[i] * step;
        }
    }
    for i in 0..SITES {
        moving |= absf(u[i]) > 0.25 || absf(v[i]) > 8.0;
    }
    if !moving {
        u.fill(0.0);
        v.fill(0.0);
    }

    let (mut hi, mut lo) = (0.0, 0.0);
    for i in 0..SITES {
        let o = clampf(u[i], -1.4 * lim, 1.4 * lim) * free[i];
        hi = maxf(hi, o);
        lo = maxf(lo, -o);
        at[i][0] += at[i][2] * o;
        at[i][1] += at[i][3] * o;
    }
    out[..4].copy_from_slice(&[hi, lo, at[0][0], at[0][1]]);
    // A Catmull-Rom curve through the sites.
    for i in 0..SITES {
        let (p, a, b, n) = (at[(i + SITES - 1) % SITES], at[i], at[(i + 1) % SITES], at[(i + 2) % SITES]);
        for k in 0..2 {
            out[4 + i * 6 + k] = a[k] + (b[k] - p[k]) / 6.0;
            out[6 + i * 6 + k] = b[k] - (n[k] - a[k]) / 6.0;
            out[8 + i * 6 + k] = b[k];
        }
    }
    moving
}

// ───────────────────────────── JNI ─────────────────────────────

/// `int nativeLiquid(float[] state, float[] frame, float[] touch, float lim, float d, float dt, float[] out)`:
/// see [`liquid`]; `touch = {x, y, dx, dy, on}`. Returns 1 while the surface moves.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeLiquid(
    env: Env,
    _c: Obj,
    state: Obj,
    frame: Obj,
    touch: Obj,
    lim: f32,
    d: f32,
    dt: f32,
    out: Obj,
) -> i32 {
    let mut st = [0f32; LIQUID];
    let mut b = [0f32; 5];
    let mut t = [0f32; 5];
    let mut o = [0f32; OUTLINE];
    if get_region(env, state, GET_FLOAT_ARRAY_REGION, &mut st) < LIQUID
        || get_region(env, frame, GET_FLOAT_ARRAY_REGION, &mut b) < 5
        || get_region(env, touch, GET_FLOAT_ARRAY_REGION, &mut t) < 5
    {
        return 0;
    }
    let moving = liquid(&mut st, &b, &Touch { x: t[0], y: t[1], dx: t[2], dy: t[3], on: t[4] }, lim, d, dt, &mut o);
    set_region(env, state, SET_FLOAT_ARRAY_REGION, &st);
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &o);
    moving as i32
}

/// `int nativeIsland(float[] state, float target, float dt, float[] geo, float[] out)`
///
/// Steps the morph springs `state = {p, velocity, q, velocity}` towards `target` (0 or 1) and writes the frame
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
    let mut s = [0f32; 4];
    let mut g = [0f32; 8];
    if get_region(env, state, GET_FLOAT_ARRAY_REGION, &mut s) < 4 || get_region(env, geo, GET_FLOAT_ARRAY_REGION, &mut g) < 8 {
        return 0;
    }
    let moving = morph(&mut s, target, clampf(dt, 0.0, 0.05));
    set_region(env, state, SET_FLOAT_ARRAY_REGION, &s);
    let geo = Geo { cx: g[0], cw: g[1], ch: g[2], ctop: g[3], ew: g[4], eh: g[5], etop: g[6], er: g[7] };
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &frame(&geo, s[0], s[2]));
    moving as i32
}

/// `void nativeBars(float t, float energy, float[] out)`: one height per element of `out`.
fn geo(g: &[f32; 8]) -> Geo {
    Geo { cx: g[0], cw: g[1], ch: g[2], ctop: g[3], ew: g[4], eh: g[5], etop: g[6], er: g[7] }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeReshape(env: Env, _c: Obj, state: Obj, from: Obj, to: Obj) {
    let (mut s, mut a, mut b) = ([0f32; 4], [0f32; 8], [0f32; 8]);
    if get_region(env, state, GET_FLOAT_ARRAY_REGION, &mut s) == 4
        && get_region(env, from, GET_FLOAT_ARRAY_REGION, &mut a) == 8
        && get_region(env, to, GET_FLOAT_ARRAY_REGION, &mut b) == 8
    {
        reshape(&mut s, &geo(&a), &geo(&b));
        set_region(env, state, SET_FLOAT_ARRAY_REGION, &s);
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeEars(env: Env, _c: Obj, state: Obj, shown: f32, dt: f32, geo: Obj, out: Obj) -> u8 {
    let (mut s, mut g, mut o) = ([0f32; 2], [0f32; 6], [0f32; 4]);
    if get_region(env, state, GET_FLOAT_ARRAY_REGION, &mut s) < 2 || get_region(env, geo, GET_FLOAT_ARRAY_REGION, &mut g) < 6 || alen(env, out) < 4 {
        return 0;
    }
    let moving = ears(&mut s, shown, dt, [g[0], g[1]], [g[2], g[3]], [g[4], g[5]], &mut o);
    set_region(env, state, SET_FLOAT_ARRAY_REGION, &s);
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &o);
    moving as u8
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeBars(env: Env, _c: Obj, t: f32, energy: f32, out: Obj) {
    let mut buf = [0f32; 16];
    let n = alen(env, out).min(buf.len());
    bars(t, energy, &mut buf[..n]);
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &buf[..n]);
}

/// `int nativeSquiggle(float x0, float x1, float step, float len, float amp, float t, float seed,
/// float[] out)`: see [`squiggle`].
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeSquiggle(
    env: Env,
    _c: Obj,
    x0: f32,
    x1: f32,
    step: f32,
    len: f32,
    amp: f32,
    t: f32,
    seed: f32,
    out: Obj,
) -> i32 {
    let mut buf = [0f32; 256];
    let n = alen(env, out).min(buf.len());
    let k = squiggle(x0, x1, step, len, amp, t, seed, &mut buf[..n]);
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &buf[..k]);
    k as i32
}

/// `void nativePalette(int[] argb, int[] out)`: accent, ink on the accent, shade. At most 1024 pixels count.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativePalette(env: Env, _c: Obj, argb: Obj, out: Obj) {
    let mut px = [0u32; 1024];
    let n = alen(env, argb).min(px.len());
    get_region(env, argb, GET_INT_ARRAY_REGION, &mut px[..n]);
    set_region(env, out, SET_INT_ARRAY_REGION, &palette(&px[..n]));
}

#[cfg(test)]
mod tests {
    use super::*;

    const G: Geo = Geo { cx: 360.0, cw: 280.0, ch: 56.0, ctop: 4.0, ew: 680.0, eh: 300.0, etop: 16.0, er: 72.0 };

    #[test]
    fn ends_are_exactly_the_pill_and_the_card() {
        let a = frame(&G, 0.0, 0.0);
        assert_eq!(&a[..5], &[220.0, 4.0, 500.0, 60.0, 28.0]);
        assert_eq!((a[5], a[6]), (1.0, 0.0));
        let b = frame(&G, 1.0, 1.0);
        assert_eq!(&b[..5], &[20.0, 16.0, 700.0, 316.0, 72.0]);
        assert_eq!((b[5], b[6], b[7]), (0.0, 1.0, 1.0));
    }

    #[test]
    fn stays_a_centred_capsule_all_the_way() {
        let mut last_w = 0.0;
        for i in -20..=130 {
            let f = frame(&G, i as f32 / 100.0, i as f32 / 100.0);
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
        assert!(frame(&G, 1.06, 1.06)[3] > frame(&G, 1.0, 1.0)[3]);
        assert!(frame(&G, -0.06, -0.06)[2] - frame(&G, -0.06, -0.06)[0] < 280.0);
    }

    #[test]
    fn slips_from_the_pill_into_the_notch_without_a_stop() {
        let mut s = [1.0, 0.0, 1.0, 0.0];
        while s[0] > 0.08 {
            morph(&mut s, 0.0, 1.0 / 90.0);
        }
        let (mut last, mut n) = (s[0], 0);
        while morph(&mut s, -0.6, 1.0 / 90.0) {
            assert!(s[0] <= last && s[0] > -0.62, "only ever onwards");
            assert!(n > 20 || last - s[0] > 0.004, "and never hesitates");
            last = s[0];
            n += 1;
        }
        assert!(n < 80);
    }

    #[test]
    fn springs_settle_on_both_targets_width_first() {
        for target in [1.0f32, 0.0] {
            let mut s = [1.0 - target, 0.0, 1.0 - target, 0.0];
            let (mut frames, mut past) = (0, [0.0f32; 2]);
            while morph(&mut s, target, 1.0 / 90.0) {
                let way = [absf(s[0] - (1.0 - target)), absf(s[2] - (1.0 - target))];
                assert!(way[0] >= 0.97 || way[1] >= way[0], "the width leads");
                past = [maxf(past[0], way[0]), maxf(past[1], way[1])];
                frames += 1;
                assert!(frames < 90, "must come to rest");
            }
            assert_eq!(s, [target, 0.0, target, 0.0]);
            assert!(past.iter().all(|p| *p > 1.0 && *p < 1.08), "a small visible overshoot, got {past:?}");
        }
    }

    #[test]
    fn another_card_starts_from_the_size_of_this_one() {
        let small = Geo { cx: 360.0, cw: 280.0, ch: 56.0, ctop: 4.0, ew: 400.0, eh: 172.0, etop: 4.0, er: 75.0 };
        let large = Geo { ew: 690.0, eh: 236.0, ..small };
        for (a, b) in [(small, large), (large, small)] {
            for x in [0.3, 1.0, 1.04] {
                let mut s = [x, 0.0, x, 0.0];
                let was = frame(&a, s[0], s[2]);
                reshape(&mut s, &a, &b);
                let is = frame(&b, s[0], s[2]);
                for i in 0..4 {
                    assert!(absf(is[i] - was[i]) < 0.5, "{i} at {x}: {} {}", is[i], was[i]);
                }
            }
        }
    }

    /// The F22's: 720 wide, notch 320..400, a pill 220..500 and a card 15..705.
    const REST: [f32; 2] = [160.0, 160.0];
    const LEAST: [f32; 2] = [49.0, 71.0];

    #[test]
    fn ears_rest_where_they_always_stand() {
        let mut o = [0f32; 4];
        assert!(!ears(&mut [1.0, 0.0], 1.0, 0.011, [320.0, 320.0], REST, LEAST, &mut o));
        assert_eq!(o, [160.0, 160.0, 1.0, 1.0]);
        assert!(!ears(&mut [1.0, 0.0], 1.0, 0.011, [220.0, 220.0], REST, LEAST, &mut o));
        assert_eq!(o, [110.0, 110.0, 1.0, 1.0]);
    }

    #[test]
    fn ears_never_blink() {
        // Opened, closed, and on into the notch: no step of alpha or place that the eye could catch.
        let g = Geo { cx: 360.0, cw: 280.0, ch: 60.0, ctop: 4.0, ew: 690.0, eh: 190.0, etop: 4.0, er: 68.0 };
        let (mut m, mut s, mut o) = ([0f32; 4], [1f32, 0.0], [0f32; 4]);
        ears(&mut s, 1.0, 0.0, [220.0, 220.0], REST, LEAST, &mut o);
        let mut last = o;
        for (target, most) in [(1.0, 0.24), (0.0, 0.10), (-1.0, 0.02)] {
            let shown = if target > 0.5 { 0.0 } else { 1.0 };
            for f in 0..200 {
                let mut more = morph(&mut m, target, 1.0 / 90.0);
                let r = frame(&g, m[0], m[2]);
                more |= ears(&mut s, shown, 1.0 / 90.0, [r[0], 720.0 - r[2]], REST, LEAST, &mut o);
                assert!(absf(o[2] - last[2]) < most, "alpha {} -> {} at {f}, to {target}", last[2], o[2]);
                if o[2] > 0.3 {
                    assert!(absf(o[0] - last[0]) < 16.0, "x {} -> {} at {f}, to {target}", last[0], o[0]);
                }
                last = o;
                if !more {
                    break;
                }
                assert!(f < 150, "never settles at {target}");
            }
            assert_eq!(o[2], shown);
        }
        assert_eq!(o, [160.0, 160.0, 1.0, 1.0]);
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

    #[test]
    fn squiggle_stays_in_bounds_and_lands_on_the_thumb() {
        let mut o = [0f32; 128];
        for i in 0..400 {
            let (t, seed) = (i as f32 * 0.25, (i % 11) as f32 / 11.0);
            let n = squiggle(100.0, 400.0, 5.0, 40.0, 8.0, t, seed, &mut o);
            assert_eq!(n, 61);
            assert_eq!(o[n - 1], 0.0, "flat at the thumb");
            assert!(o[..n].iter().all(|y| absf(*y) <= 8.0));
        }
        // Nothing played yet, and a bar longer than the buffer, both stay in bounds.
        assert_eq!(squiggle(100.0, 100.0, 5.0, 40.0, 8.0, 7.0, 0.3, &mut o), 1);
        assert_eq!(squiggle(0.0, 1e6, 5.0, 40.0, 8.0, 7.0, 0.3, &mut o), 128);
        assert_eq!(squiggle(0.0, 1e6, 5.0, 40.0, 8.0, 7.0, 0.3, &mut []), 0);
    }

    #[test]
    fn squiggle_moves_without_jumps_even_where_the_clock_wraps() {
        let (mut a, mut b) = ([0f32; 128], [0f32; 128]);
        for i in 0..9000 {
            let t = i as f32 / 90.0;
            let n = squiggle(0.0, 400.0, 5.0, 40.0, 8.0, t, 0.4, &mut a);
            squiggle(0.0, 400.0, 5.0, 40.0, 8.0, (t + 1.0 / 90.0) % SQUIGGLE_LOOP, 0.4, &mut b);
            for k in 0..n {
                assert!(absf(a[k] - b[k]) < 0.9, "{} at {t}", a[k] - b[k]);
            }
        }
    }

    #[test]
    fn squiggle_is_not_the_same_wave_over_and_over() {
        let mut o = [0f32; 256];
        for i in 0..100 {
            let n = squiggle(0.0, 450.0, 2.0, 37.0, 1.0, i as f32, 0.37, &mut o);
            let (mut lo, mut hi) = (1.0f32, 0.0f32);
            for w in o[..n - 20].windows(3) {
                if absf(w[1]) >= absf(w[0]) && absf(w[1]) > absf(w[2]) {
                    lo = minf(lo, absf(w[1]));
                    hi = maxf(hi, absf(w[1]));
                }
            }
            assert!(hi > lo * 1.6, "crests of clearly different heights at {i}: {lo}..{hi}");
        }
        let mut p = [0f32; 256];
        squiggle(0.0, 450.0, 2.0, 37.0, 1.0, 3.0, 0.1, &mut o);
        squiggle(0.0, 450.0, 2.0, 37.0, 1.0, 3.0, 0.8, &mut p);
        assert_ne!(o, p, "songs differ");
    }

    #[test]
    fn palette_follows_the_art() {
        let rgb = |c: u32| ((c >> 16 & 255) as i32, (c >> 8 & 255) as i32, (c & 255) as i32);
        // Mostly white with some blue: blue wins, light on dark.
        let mut px = [0xFFFFFFFFu32; 100];
        px[..30].fill(0xFF1040E0);
        let [accent, ink, shade] = palette(&px);
        let (r, g, b) = rgb(accent);
        assert!(b > r && b > g && r > 150, "{accent:x}");
        assert!(rgb(ink).2 < 80 && rgb(shade).2 < 80);
        // Greyscale and empty art stay neutral.
        for c in palette(&[0xFF808080; 64]).iter().chain(palette(&[]).iter()) {
            let (r, g, b) = rgb(*c);
            assert!(r == g && g == b, "{c:x}");
        }
        let (r, g, b) = rgb(palette(&[0xFFE01010; 64])[0]);
        assert!(r > g && r > b);
    }

    #[test]
    fn the_glass_shows_what_the_cover_is_about_and_stays_readable() {
        let (w, h) = (60usize, 60usize);
        // Black, but for a red and blue pattern around row 40.
        let mut px: Vec<u32> = (0..w * h)
            .map(|i| if (34..46).contains(&(i / w)) { if i % w / 6 % 2 == 0 { 0xFF901010 } else { 0xFF102090 } } else { 0xFF000000 })
            .collect();
        let y = cover_glass(&mut px, w, 10);
        assert!((34..=36).contains(&y), "{y}");
        let mut hues = [false; 2];
        for p in &px[y * w..(y + 10) * w] {
            let (r, g, b) = ((p >> 16 & 255) as f32, (p >> 8 & 255) as f32, (p & 255) as f32);
            assert!(0.299 * r + 0.587 * g + 0.114 * b > 112.0, "{p:x} is too dark to read");
            hues[(b > r) as usize] = true;
        }
        assert_eq!(hues, [true; 2], "the colours are gone");
        // Odd shapes: taller than the cover, nothing at all.
        assert_eq!(cover_glass(&mut px, w, 500), 0);
        assert_eq!(cover_glass(&mut [], 0, 5), 0);
        assert_eq!(cover_glass(&mut [], 5, 5), 0);
        assert!(cover_glass(&mut [0xFF000000; 100], 10, 4) <= 6);
    }

    #[test]
    fn the_light_has_the_colours_of_the_cover() {
        let rgb = |c: u32| [(c >> 16 & 255) as i32, (c >> 8 & 255) as i32, (c & 255) as i32];
        // A blue cover with a green corner on black: blue light turning green.
        let mut px = [0xFF050505u32; 200];
        px[..90].fill(0xFF1838C0);
        px[90..130].fill(0xFF20A050);
        let [a, b] = cover_light(&px).map(rgb);
        assert!(a[2] > a[0] + 40 && a[2] > a[1] + 40, "{a:?}");
        assert!(b[1] > b[0] + 40 && b[1] > b[2] + 20, "{b:?}");
        // More skin than anything, but the dress is what one remembers.
        let mut px = [0xFFC09880u32; 100];
        px[..25].fill(0xFF7A20C0);
        let [a, _] = cover_light(&px).map(rgb);
        assert!(a[2] > a[1] + 40, "{a:?}");
        // One colour stays one colour; none is white light; all of it bright enough to be light.
        let [a, b] = cover_light(&[0xFF601010; 64]);
        assert_eq!(a, b);
        for px in [&[0xFF808080u32; 64][..], &[], &[0xFF000000; 9]] {
            for c in cover_light(px).map(rgb) {
                assert!(c[0] == c[1] && c[1] == c[2] && c[0] > 190, "{c:?}");
            }
        }
        for hue in 0..36 {
            let [a, _] = cover_light(&[hsl(hue as f32 / 36.0, 0.9, 0.2); 16]).map(rgb);
            assert!(*a.iter().max().unwrap() > 200, "{hue}: {a:?}");
        }
    }

    const D: f32 = 1.875;
    const LIM: f32 = 10.0 * D;

    /// Morphs from one end to the other, calling `each` with every frame's surface. Frames until it is calm.
    fn pour(target: f32, dt: f32, mut each: impl FnMut(&[f32; 8], &[f32; LIQUID], &[f32; OUTLINE])) -> usize {
        let mut sp = [1.0 - target, 0.0, 1.0 - target, 0.0];
        let (mut st, mut o) = ([0f32; LIQUID], [0f32; OUTLINE]);
        liquid(&mut st, &frame(&G, sp[0], sp[2]), &Touch::default(), LIM, D, dt, &mut o);
        for n in 1..600 {
            let a = morph(&mut sp, target, dt);
            let f = frame(&G, sp[0], sp[2]);
            let b = liquid(&mut st, &f, &Touch::default(), LIM, D, dt, &mut o);
            each(&f, &st, &o);
            if !a && !b {
                return n;
            }
        }
        panic!("never comes to rest");
    }

    #[test]
    fn liquid_at_rest_is_the_rounded_rectangle() {
        for p in [0.0, 0.4, 1.0] {
            let f = frame(&G, p, p);
            let (mut st, mut o) = ([0f32; LIQUID], [0f32; OUTLINE]);
            assert!(!liquid(&mut st, &f, &Touch::default(), LIM, D, 1.0 / 90.0, &mut o));
            assert_eq!((o[0], o[1]), (0.0, 0.0));
            for i in 0..SITES {
                // The middle of every piece of the curve: its distance from the true outline.
                let q = |k: usize| if i == 0 { o[2 + k] } else { o[2 + i * 6 + k] };
                let m = |k: usize| (q(k) + 3.0 * o[4 + i * 6 + k] + 3.0 * o[6 + i * 6 + k] + o[8 + i * 6 + k]) / 8.0;
                let (hw, hh) = ((f[2] - f[0]) * 0.5 - f[4], (f[3] - f[1]) * 0.5 - f[4]);
                let (x, y) = (absf(m(0) - 360.0) - hw, absf(m(1) - (f[1] + f[3]) * 0.5) - hh);
                let off = sqrt(maxf(x, 0.0) * maxf(x, 0.0) + maxf(y, 0.0) * maxf(y, 0.0)) - f[4];
                assert!(absf(off) < 0.6, "p {p} site {i}: {off}");
            }
        }
    }

    #[test]
    fn liquid_swells_once_in_the_middle_and_settles() {
        for dt in [1.0 / 90.0, 1.0 / 60.0, 1.0 / 30.0] {
            let (mut most, mut least, mut crest) = (0.0f32, 0.0f32, 0.0f32);
            let n = pour(1.0, dt, |f, st, o| {
                let mid = st[SITES / 2];
                if mid > most {
                    crest = (f[3] - f[1] - G.ch) / (G.eh - G.ch);
                }
                most = maxf(most, mid);
                least = minf(least, mid);
                assert!(o.iter().all(|v| v.is_finite()));
                assert!(o[0] <= 1.4 * LIM && o[1] <= 1.4 * LIM);
                for i in 0..SITES {
                    assert!(absf(st[i] - st[SITES - 1 - i]) < 0.05, "both sides alike");
                }
            });
            assert!(most > 2.5 * D, "bulges {most}");
            assert!(least > -1.2 * D, "one soft swell, no slosh: {least}");
            assert!(crest < 0.75, "it swells on the way, not once there: {crest}");
            assert!((n as f32) * dt < 0.7, "calm after {} s", n as f32 * dt);
        }
    }

    #[test]
    fn liquid_hangs_from_the_top() {
        for target in [0.0, 1.0] {
            pour(target, 1.0 / 90.0, |f, _, o| {
                for i in 0..SITES {
                    assert!(o[9 + i * 6] >= f[1] - 0.01, "never above the top edge");
                }
                assert!(absf(o[3] - f[1]) < 0.01);
            });
        }
    }

    #[test]
    fn liquid_follows_the_finger_and_lets_go() {
        let f = frame(&G, 1.0, 1.0);
        let (mut st, mut o) = ([0f32; LIQUID], [0f32; OUTLINE]);
        let t = Touch { x: 500.0, y: 290.0, dx: 0.0, dy: 60.0 * D, on: 1.0 };
        for _ in 0..90 {
            assert!(liquid(&mut st, &f, &t, LIM, D, 1.0 / 90.0, &mut o), "held");
        }
        let near = (0..SITES).max_by(|a, b| st[*a].total_cmp(&st[*b])).unwrap();
        let end = 8 + (near + SITES - 1) % SITES * 6;
        assert!(absf(o[end] - 500.0) < 40.0, "the peak is under the finger, not at {}", o[end]);
        assert!(o[0] > 4.0 * D && absf(st[SITES * 3 / 4]) < 1.0 * D, "a local bulge");
        let mut n = 0;
        while liquid(&mut st, &f, &Touch::default(), LIM, D, 1.0 / 90.0, &mut o) {
            n += 1;
            assert!(n < 60);
        }
    }
}
