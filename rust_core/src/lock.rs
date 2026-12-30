//! Lock screen: swipe choreography, the notification stack layout, list momentum, the wallpaper analysis and geometry of the adaptive glass clock, and the Bikram Sambat
//! calendar (which the Home Screen's calendar widget shares).

use crate::sys::*;
use core::ffi::{c_char, c_void};

/// `void nativeSwipeChoreography(float progress, float[] out)`
/// The swipe-up-to-unlock curves in one call:
/// [contentAlpha, contentScale, cardParallaxOffsetNorm, scrimFade, controlsAlpha].
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeSwipeChoreography(
    env: Env,
    _c: Obj,
    progress: f32,
    out: Obj,
) {
    let p = clampf(progress, 0.0, 1.0);
    let inv = 1.0 - p;
    let v = [inv * inv, 1.0 - 0.055 * p, p * 0.35, clampf(1.0 - p * 1.15, 0.0, 1.0), clampf(1.0 - p * 1.8, 0.0, 1.0)];
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &v);
}

/// How long the padlock shakes when a finger was not recognised, s.
const SHAKE: f32 = 0.38;

/// `float nativeShake(float t)`: its offset (-1..1) `t` seconds in, three dying swings; 2 once over.
#[no_mangle]
pub extern "C" fn Java_com_f22_iosshell_Core_nativeShake(_env: Env, _c: Obj, t: f32) -> f32 {
    shake(t).unwrap_or(2.0)
}

fn shake(t: f32) -> Option<f32> {
    if !(t < SHAKE) {
        return None;
    }
    let u = maxf(t, 0.0) / SHAKE;
    Some((1.0 - u) * (1.0 - u) * unsafe { sinf(2.0 * PI * 3.0 * u) })
}

const MAX_CARDS: usize = 24;

/// How many cards show in the resting deck: the newest, and the edges of two behind it.
const DECK: f32 = 3.0;

/// Height the edges tucked under the front card of a pile of `n` add to it.
fn behind(n: f32, peek: f32) -> f32 {
    clampf(n - 1.0, 0.0, DECK - 1.0) * peek
}

/// Metrics shared by the card functions, px.
struct Cards {
    /// The resting deck sits on this line.
    rest_bottom: f32,
    list_top: f32,
    h: f32,
    gap: f32,
    peek: f32,
    header: f32,
}

/// Lays out every notification card. At rest (`p` = 0) all of them are one deck; as Notification
/// Center opens (1) they part into one stack per app. `p` may overshoot 1, which moves the cards.
///
/// `apps`: per app, newest first: [card count, fan]; fan 0 = stacked, 1 = fanned out, may overshoot.
/// `out`: per card [y, scale, content alpha], then from MAX_CARDS*3 the top of each app's block.
/// Returns where the open list ends, before scrolling.
fn layout_cards(apps: &[f32], p: f32, scroll: f32, m: &Cards, out: &mut [f32; MAX_CARDS * 4]) -> f32 {
    let mut total = 0.0;
    for app in apps.chunks_exact(2) {
        total += app[0];
    }
    let deck = m.rest_bottom - m.h - behind(total, m.peek);
    let part = clampf(p, 0.0, 1.0);
    let ramp = clampf(p * 3.0, 0.0, 1.0);
    let mut open_y = m.list_top;
    let mut c = 0usize;
    for (g, app) in apps.chunks_exact(2).enumerate() {
        let (n, fan) = (app[0], app[1]);
        let top = open_y - scroll;
        out[MAX_CARDS * 3 + g] = deck + (top - deck) * p;
        let mut k = 0usize;
        while (k as f32) < n && c < MAX_CARDS {
            let (in_deck, in_app) = (minf(c as f32, DECK - 1.0), minf(k as f32, DECK - 1.0));
            let stacked = in_app * m.peek;
            let fanned = m.header + k as f32 * (m.h + m.gap);
            let open = top + stacked + (fanned - stacked) * fan;
            let rest = deck + in_deck * m.peek;
            out[c * 3] = rest + (open - rest) * p;
            let open_depth = maxf(in_app * (1.0 - fan), 0.0);
            out[c * 3 + 1] = 1.0 - 0.05 * (in_deck + (open_depth - in_deck) * part);
            let opened = if k == 0 { 1.0 } else { clampf(fan * 3.0, 0.0, 1.0) };
            out[c * 3 + 2] = if c == 0 { 1.0 } else { opened * ramp };
            k += 1;
            c += 1;
        }
        let folded = m.h + behind(n, m.peek);
        let full = m.header + n * (m.h + m.gap) - m.gap;
        open_y += folded + (full - folded) * fan + m.gap;
    }
    open_y
}

/// `float nativeLayoutCards(...)`: see [`layout_cards`]. Works in the caller's arrays: no allocation.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeLayoutCards(
    env: Env,
    _c: Obj,
    input: Obj,
    apps: i32,
    p: f32,
    scroll: f32,
    rest_bottom: f32,
    list_top: f32,
    card_h: f32,
    gap: f32,
    peek: f32,
    header: f32,
    out: Obj,
) -> f32 {
    let n = apps.clamp(0, MAX_CARDS as i32) as usize * 2;
    let mut inp = [0.0f32; MAX_CARDS * 2];
    let mut res = [0.0f32; MAX_CARDS * 4];
    get_region(env, input, GET_FLOAT_ARRAY_REGION, &mut inp[..n]);
    let m = Cards { rest_bottom, list_top, h: card_h, gap, peek, header };
    let end = layout_cards(&inp[..n], p, scroll, &m, &mut res);
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &res);
    end
}

/// `void nativeScrollStep(float[] state, float max, float dt)`
/// One frame of list momentum on `state = [position, velocity]`, in place: friction inside
/// 0..=max, a critically damped pull back outside it.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeScrollStep(env: Env, _c: Obj, state: Obj, max: f32, dt: f32) {
    let mut s = [0f32; 2];
    if get_region(env, state, GET_FLOAT_ARRAY_REGION, &mut s) < 2 {
        return;
    }
    let h = clampf(dt, 0.0, 0.05) * 0.25;
    for _ in 0..4 {
        let edge = clampf(s[0], 0.0, maxf(max, 0.0));
        // -2.0/s is UIScrollView's normal deceleration rate, 0.998 per millisecond.
        s[1] += if s[0] == edge { -2.0 * s[1] } else { -260.0 * (s[0] - edge) - 32.0 * s[1] } * h;
        s[0] += s[1] * h;
    }
    set_region(env, state, SET_FLOAT_ARRAY_REGION, &s);
}

// ───────────────────────── adaptive glass clock ─────────────────────────
//
// The Lock Screen clock is as tall as the wallpaper lets it be. One pass over a small copy of the
// wallpaper finds the skyline (where the backdrop at the top gives way to a subject), picks the
// height at which the digits tuck just behind it, and leaves an 8-bit mask of the subject that the
// view cuts out of the glass. Everything is in the pixels of that small copy.

const MAX_W: usize = 512;
/// Rows the clock can never reach, as a fraction of the height.
const CLOCK_LIMIT: f32 = 0.56;
/// Clock bottom when the wallpaper offers nothing to line up with.
const CLOCK_DEFAULT: f32 = 0.43;
/// Never shorter than this (as a clock bottom) just to keep the depth effect.
const CLOCK_SHORTEST: f32 = 0.33;
/// The depth effect may hide this much of the clock overall, and of any one column of it.
const HIDE_ALL: f32 = 0.10;
const HIDE_COLUMN: f32 = 0.21;

type Rgb = [f32; 3];

#[inline]
fn rgb(p: u32) -> Rgb {
    [((p >> 16) & 255) as f32, ((p >> 8) & 255) as f32, (p & 255) as f32]
}

#[inline]
fn luma(c: &Rgb) -> f32 {
    0.299 * c[0] + 0.587 * c[1] + 0.114 * c[2]
}

/// Perceptual-ish distance: brightness plus how far the colour itself has moved.
#[inline]
fn dist(a: &Rgb, b: &Rgb) -> f32 {
    let d = [a[0] - b[0], a[1] - b[1], a[2] - b[2]];
    let l = luma(&d);
    absf(l) + 0.35 * (absf(d[0] - l) + absf(d[2] - l))
}

#[derive(Clone, Copy, Debug)]
struct Scene {
    /// Where the clock ends when nothing else competes for the space.
    bottom: f32,
    /// Rows [mask_top, mask_end) of the mask are filled in; equal when there is no depth effect.
    mask_top: usize,
    mask_end: usize,
    /// Highest point of the subject under the clock; the height of the picture if there is none.
    peak: f32,
    tint: Rgb,
    /// Glass opacity at the top, the middle and the foot of the digits, then the rim and the shadow.
    glass: [f32; 5],
    /// How much of the legibility vignette this wallpaper needs, 0..=1.
    scrim: f32,
}

/// Skyline of one column: the first row where the backdrop ends for good, or `h`.
/// `sky` follows the backdrop down (gradients, haze) and is left at its colour at the boundary.
fn column_edge(px: &[u32], w: usize, h: usize, x: usize, y0: usize, limit: usize, thr: f32, sky: &mut Rgb) -> usize {
    let at = |y: usize| rgb(px[y.min(h - 1) * w + x]);
    let run = (h / 36).max(4);
    for y in y0..limit {
        let c = at(y);
        if dist(&c, sky) > thr {
            // A star or a bird ends within `run` rows; a cloud has no hard edge. A subject has both.
            let mut held = 0;
            for k in 0..run {
                held += (dist(&at(y + k), sky) > thr * 0.8) as usize;
            }
            let step = dist(&at(y + 2), &at(y.saturating_sub(2)));
            if held * 4 >= run * 3 {
                // Haze and cloud plumes brighten gently and stay smooth; rock, trees and skin either
                // start with a sharp step or have texture right below a softer one.
                if step > thr * 1.7 || (step > thr * 0.75 && texture(&at, y + 2, run) > thr * 0.45) {
                    return y;
                }
            } else {
                continue; // leave the backdrop colour alone
            }
        }
        for i in 0..3 {
            sky[i] += (c[i] - sky[i]) * 0.16;
        }
    }
    h
}

/// Mean curvature of the brightness down `n` rows from `y`: zero for any plain gradient.
fn texture(at: &impl Fn(usize) -> Rgb, y: usize, n: usize) -> f32 {
    let mut sum = 0f32;
    for k in y..y + n {
        sum += absf(luma(&at(k)) - 2.0 * luma(&at(k + 2)) + luma(&at(k + 4)));
    }
    sum / n as f32
}

fn median(v: &mut [u16]) -> u16 {
    for i in 1..v.len() {
        let mut j = i;
        while j > 0 && v[j - 1] > v[j] {
            v.swap(j - 1, j);
            j -= 1;
        }
    }
    v[v.len() / 2]
}

/// `px` is the picture, `soft` a lightly blurred copy (stars and grain gone), `mask` one byte per
/// pixel, zeroed. `top`, `left` and `right` bound the clock.
fn analyze(px: &[u32], soft: &[u32], w: usize, h: usize, top: f32, left: usize, right: usize, mask: &mut [u8]) -> Scene {
    let limit = (h as f32 * 0.72) as usize;
    let y0 = (h / 24).max(2);
    let strip = y0 + (h / 24).max(3);

    // Backdrop model: its colour per column at the top, and how rough it is across the clock.
    let mut sky = [[0f32; 3]; MAX_W];
    for x in 0..w {
        for y in y0..strip {
            let c = rgb(soft[y * w + x]);
            for i in 0..3 {
                sky[x][i] += c[i] / (strip - y0) as f32;
            }
        }
    }
    let (mut rough, mut n) = (0f32, 0f32);
    for y in y0..(top as usize + h / 10).min(h) {
        for x in 2..w {
            rough += dist(&rgb(soft[y * w + x]), &rgb(soft[y * w + x - 2]));
            n += 1.0;
        }
    }
    rough /= maxf(n, 1.0);
    let thr = clampf(9.0 + 4.0 * rough, 10.0, 34.0);

    let mut raw = [0u16; MAX_W];
    for x in 0..w {
        raw[x] = column_edge(soft, w, h, x, strip, limit, thr, &mut sky[x]) as u16;
    }
    // One silhouette: a column that disagrees with its whole neighbourhood is a stray.
    let mut edge = [0u16; MAX_W];
    let r = (w / 50).max(2);
    let far = (h / 24) as i32;
    for x in 0..w {
        let mut win = [0u16; 32];
        let (a, b) = (x.saturating_sub(r), (x + r + 1).min(w));
        let k = (b - a).min(32);
        win[..k].copy_from_slice(&raw[a..a + k]);
        let m = median(&mut win[..k]);
        edge[x] = if (raw[x] as i32 - m as i32).abs() > far { m } else { raw[x] };
    }

    // Close notches too narrow to be sky between two parts of the subject: they are missed edges,
    // and slivers of glass would show through them.
    let gap = w / 40;
    let mut low = [0u16; MAX_W];
    for x in 0..w {
        low[x] = *edge[x.saturating_sub(gap)..(x + gap + 1).min(w)].iter().min().unwrap_or(&0);
    }
    for x in 0..w {
        let closed = *low[x.saturating_sub(gap)..(x + gap + 1).min(w)].iter().max().unwrap_or(&0);
        if edge[x] as usize > closed as usize + h / 60 {
            edge[x] = closed;
        }
    }

    // What the clock floats on, for legibility and tint.
    let (mut mean, mut cnt) = ([0f32; 3], 0f32);
    let foot = (h as f32 * CLOCK_DEFAULT) as usize;
    for y in (top as usize).min(foot)..foot {
        for x in left..right {
            let c = rgb(soft[y * w + x]);
            for i in 0..3 {
                mean[i] += c[i];
            }
            cnt += 1.0;
        }
    }
    for i in 0..3 {
        mean[i] /= maxf(cnt, 1.0);
    }

    let mut s = Scene {
        bottom: h as f32 * CLOCK_DEFAULT,
        mask_top: 0,
        mask_end: 0,
        peak: h as f32,
        tint: [255.0; 3],
        glass: [0.0; 5],
        scrim: 0.0,
    };
    style(&mut s, &mean, rough);

    // Is it a skyline at all? Most columns must end in an edge, and neighbours must agree.
    let cols = (right - left) as f32;
    let (mut found, mut jumps) = (0f32, 0f32);
    for x in left..right {
        found += ((edge[x] as usize) < limit) as u32 as f32;
        if x > left {
            jumps += ((edge[x] as i32 - edge[x - 1] as i32).abs() > far) as u32 as f32;
        }
        s.peak = minf(s.peak, edge[x] as f32);
    }
    if rough > 9.0 || found < cols * 0.6 || jumps > cols * 0.06 {
        s.peak = h as f32;
        return s;
    }

    // The tallest clock that hides no more than it may.
    let mut b = (h as f32 * CLOCK_LIMIT) as i32;
    let least = maxf(h as f32 * CLOCK_SHORTEST, top + 8.0) as i32;
    loop {
        if b < least {
            s.peak = h as f32;
            return s; // the subject fills the space: a plain clock in front of it
        }
        let (mut sum, mut worst) = (0f32, 0f32);
        for x in left..right {
            let over = maxf(b as f32 - edge[x] as f32, 0.0);
            sum += over;
            worst = maxf(worst, over);
        }
        let tall = b as f32 - top;
        if sum <= HIDE_ALL * tall * cols && worst <= HIDE_COLUMN * tall {
            break;
        }
        b -= 1;
    }
    // What hides the clock must be a solid body, not a thin shape with the backdrop showing below it.
    let (mut solid, mut all) = (0f32, 0f32);
    for x in left..right {
        for y in edge[x] as usize + 4..(b as usize + h / 16).min(h) {
            solid += (dist(&rgb(soft[y * w + x]), &sky[x]) > thr * 0.6) as u32 as f32;
            all += 1.0;
        }
    }
    if solid < all * 0.88 {
        s.peak = h as f32;
        return s;
    }
    s.bottom = b as f32;
    let mut highest = h;
    for x in 0..w {
        highest = highest.min(edge[x] as usize);
    }
    let end = (b as usize + 3).min(h);
    if highest >= b as usize {
        return s; // the clock ends in open sky
    }
    s.mask_top = highest.saturating_sub(4);
    s.mask_end = end;

    // Matte: opaque inside, and across the boundary as opaque as the pixel is unlike the backdrop.
    for x in 0..w {
        let e = edge[x] as usize;
        if e >= end {
            continue;
        }
        let mut body = 0f32;
        for k in 2..7 {
            body += dist(&rgb(px[(e + k).min(h - 1) * w + x]), &sky[x]) / 5.0;
        }
        let body = maxf(body, thr);
        for y in e.saturating_sub(3)..end {
            let a = if y >= e + 3 {
                1.0
            } else {
                let like = clampf((dist(&rgb(px[y * w + x]), &sky[x]) / body - 0.2) / 0.55, 0.0, 1.0);
                let ramp = clampf((y as f32 - e as f32 + 3.0) / 5.0, 0.0, 1.0);
                minf(like, smooth(ramp * 1.6)).max(smooth(ramp * 1.25 - 0.25))
            };
            mask[y * w + x] = (a * 255.0) as u8;
        }
    }
    // Feather across columns, which the matte treats one by one: 1-2-1, in place.
    for y in s.mask_top..end {
        let row = &mut mask[y * w..(y + 1) * w];
        let mut prev = row[0] as u32;
        for x in 0..w {
            let next = row[(x + 1).min(w - 1)] as u32;
            let cur = row[x] as u32;
            row[x] = ((prev + 2 * cur + next + 2) / 4) as u8;
            prev = cur;
        }
    }
    s
}

/// Rows a ridge may be looked for in; a taller picture has none.
const RIDGE_ROWS: usize = 1280;
/// How steeply it may run: rows per column.
const RIDGE_STEEP: usize = 4;
/// Rows of land that must look like land.
const RIDGE_BODY: usize = 9;

/// The line where the land meets the sky, for the song to travel along: of all lines from the left
/// edge to the right one, the one with the most contrast across it, smooth above and grainy below.
///
/// This is not `analyze`'s edge: that is wherever the sky first gives way, clouds included, and
/// never lower than the clock. Grain is what tells rock from cloud, however dark the rock. `from` is
/// where to start looking. Leaves the row of each column in `out`; false if the picture has no such
/// line. `back` is working memory, one word per pixel.
fn ridge(px: &[u32], soft: &[u32], w: usize, h: usize, from: usize, back: &mut [u32], out: &mut [f32]) -> bool {
    let (y0, y1) = (from.max(RIDGE_BODY + 1), (h as f32 * 0.68) as usize);
    if y1 <= y0 + 16 || y1 - y0 > RIDGE_ROWS || w > MAX_W || out.len() < w {
        return false;
    }
    let rows = y1 - y0;
    let l = |x: usize, y: usize| luma(&rgb(px[y * w + x]));
    // Relative to the brightness there, as the eye sees it: a night's rock is as grainy as a day's.
    let grain = |x: usize, y: usize| {
        let here = l(x, y);
        let d = absf(here - l(x.max(1) - 1, y)) + absf(here - l(x, y - 1));
        minf(d / (5.0 + 0.12 * luma(&rgb(soft[y * w + x]))), 3.0) / 7.0
    };
    // Per row of the band, with RIDGE_BODY more on either side: grain around the column, and its sum.
    const PAD: usize = RIDGE_ROWS + 2 * RIDGE_BODY + 2;
    let (mut rough, mut sum) = ([0f32; PAD], [0f32; PAD]);
    let base = y0 - RIDGE_BODY;
    let band = rows + 2 * RIDGE_BODY + 1;
    let (mut best, mut next) = ([0f32; RIDGE_ROWS], [0f32; RIDGE_ROWS]);
    for x in 0..w {
        let col = |c: i32| c.clamp(0, w as i32 - 1) as usize;
        for i in 0..band {
            let y = base + i;
            if x == 0 {
                rough[i] = (-3..=3).map(|c| grain(col(c), y)).sum();
            } else {
                rough[i] += grain(col(x as i32 + 3), y) - grain(col(x as i32 - 4), y);
            }
            sum[i + 1] = sum[i] + rough[i];
        }
        let mut seen = 0f32; // grain above: past the ridge it is no longer sky
        for r in 0..rows {
            let (y, i) = (y0 + r, r + RIDGE_BODY);
            let mean = |a: usize| {
                let (p, q, t) = (rgb(soft[a * w + x]), rgb(soft[(a + 1) * w + x]), rgb(soft[(a + 2) * w + x]));
                [(p[0] + q[0] + t[0]) / 3.0, (p[1] + q[1] + t[1]) / 3.0, (p[2] + q[2] + t[2]) / 3.0]
            };
            let (above, below) = (mean(y - 3), mean(y + 1));
            let (la, lb) = (luma(&above), luma(&below));
            let mut edge = minf(dist(&above, &below) / (14.0 + 0.22 * maxf(la, lb)), 1.6);
            if la > 60.0 && lb > la {
                edge *= 0.2; // by day land is darker than the sky; what is brighter is a cloud
            }
            let body = (sum[i + 1 + RIDGE_BODY] - sum[i + 1] - sum[i] + sum[i - RIDGE_BODY]) / RIDGE_BODY as f32;
            if r >= 4 {
                seen += maxf(rough[i - 4] - 0.6, 0.0);
            }
            let (mut top, mut via) = (if x == 0 { 0.0 } else { -1e9f32 }, r);
            if x > 0 {
                for k in r.saturating_sub(RIDGE_STEEP)..(r + RIDGE_STEEP + 1).min(rows) {
                    let v = best[k] - 0.2 * absf(k as f32 - r as f32);
                    if v > top {
                        (top, via) = (v, k);
                    }
                }
            }
            next[r] = top + edge + 0.5 * clampf(body, -1.5, 1.5) - minf(0.12 * seen, 4.0);
            // The way back, and what the line would show for itself here: contrast, and grain above it.
            back[x * rows + r] = via as u32 | ((edge * 150.0) as u32) << 16 | (minf(seen * 25.0, 255.0) as u32) << 24;
        }
        best[..rows].copy_from_slice(&next[..rows]);
    }
    let mut r = 0;
    for k in 1..rows {
        if best[k] > best[r] {
            r = k;
        }
    }
    let (mut edge, mut busy, mut sky) = // averages along the line
         (0f32, 0f32, 0f32);
    for x in (0..w).rev() {
        let b = back[x * rows + r];
        edge += (b >> 16 & 255) as f32 / 150.0 / w as f32;
        busy += (b >> 24) as f32 / 25.0 / w as f32;
        sky += r as f32 / w as f32;
        out[x] = (y0 + r) as f32 + 0.5;
        r = (b & 0xFFFF) as usize;
    }
    // 1-2-1 takes the staircase out and leaves the summits.
    for _ in 0..3 {
        let mut prev = out[0];
        for x in 0..w {
            let (cur, n) = (out[x], out[(x + 1).min(w - 1)]);
            out[x] = (prev + 2.0 * cur + n) / 4.0;
            prev = cur;
        }
    }
    // Plain to see, under a calm sky, and mostly below where even the shortest clock ends.
    edge > 0.22 && busy < 2.5 && y0 as f32 + sky > h as f32 * (CLOCK_SHORTEST - 0.03)
}

/// The light on the ridge at `at` (0..=1) of the song: [row of its head, how bright the line behind
/// it glows, how large the head is]. It breathes while the music plays (`energy` 1) and rests at 1.
fn light(ridge: &[f32], at: f32, t: f32, energy: f32) -> [f32; 3] {
    if ridge.is_empty() {
        return [0.0; 3];
    }
    let u = maxf(clampf(at, 0.0, 1.0) * ridge.len() as f32 - 0.5, 0.0);
    let i = (u as usize).min(ridge.len() - 1);
    let (a, b) = (ridge[i], ridge[(i + 1).min(ridge.len() - 1)]);
    let wave = |hz: f32| unsafe { sinf((t * hz - ((t * hz) as i32) as f32) * core::f32::consts::TAU) };
    let beat = energy * (0.6 * wave(0.55) + 0.4 * wave(0.85));
    [a + (b - a) * (u - i as f32), 1.0 - 0.14 * energy + 0.14 * beat, 1.0 + 0.12 * beat]
}

/// `void nativeLight(float[] ridge, float at, float t, float energy, float[] out)`: see [`light`].
/// `t` may start over every 20 s unnoticed.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeLight(
    env: Env,
    _c: Obj,
    line: Obj,
    at: f32,
    t: f32,
    energy: f32,
    out: Obj,
) {
    let mut buf = [0f32; MAX_W];
    let n = alen(env, line).min(MAX_W);
    get_region(env, line, GET_FLOAT_ARRAY_REGION, &mut buf[..n]);
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &light(&buf[..n], at, t, energy));
}

/// Glass for a backdrop: over a dark one more opaque and touched with its hue, over a bright one
/// clearer at the top, with a stronger rim, shadow and vignette to hold the shape.
fn style(s: &mut Scene, mean: &Rgb, rough: f32) {
    let l = luma(mean) / 255.0;
    let bright = smooth((l - 0.12) / 0.5);
    let glare = smooth((l - 0.62) / 0.3);
    let busy = smooth((rough - 3.0) / 9.0);
    let hi = maxf(maxf(mean[0], mean[1]), maxf(mean[2], 1.0));
    // A near-black backdrop has no reliable hue, only noise.
    let hue = 0.24 * clampf(hi / 40.0, 0.6, 1.0);
    for i in 0..3 {
        s.tint[i] = 255.0 * (1.0 - hue + hue * mean[i] / hi);
    }
    s.glass = [
        0.70 - 0.14 * bright + 0.14 * busy + 0.22 * glare,
        0.84 - 0.02 * bright + 0.04 * busy + 0.08 * glare,
        0.95 + 0.02 * bright,
        0.80 + 0.15 * bright,
        0.08 + 0.03 * bright + 0.14 * glare,
    ];
    s.scrim = clampf(0.22 + 0.45 * bright + 0.33 * glare + 0.2 * busy, 0.0, 1.0);
}

/// `int nativeWallpaper(int[] argb, int w, int h, float top, float left, float right, float[] out, byte[] mask, float[] ridge)`
///
/// Runs once per wallpaper, off the UI thread. `top`, `left`, `right` are the clock's bounds as
/// fractions; so are the lengths in `out`: [bottom, maskTop, maskEnd, peak, tintR, tintG, tintB
/// (0..255), glass alpha at top, middle, foot, rim, shadow, scrim]. Rows maskTop..maskEnd of the
/// picture's subject are packed into the start of `mask`. Returns the number of rows, 0 for none.
/// `ridge` gets the height of the skyline in each column; its first is negative if there is none.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeWallpaper(
    env: Env,
    _c: Obj,
    argb: Obj,
    w: i32,
    h: i32,
    top: f32,
    left: f32,
    right: f32,
    out: Obj,
    mask: Obj,
    skyline: Obj,
) -> i32 {
    if !(32..=MAX_W as i32).contains(&w) || !(64..=4096).contains(&h) {
        return 0;
    }
    let (w, h) = (w as usize, h as usize);
    let n = w * h;
    if alen(env, argb) < n || alen(env, mask) < n {
        return 0;
    }
    let work = malloc(n * 8) as *mut u32;
    if work.is_null() {
        return 0;
    }
    let p: *mut u32 = pin(env, argb);
    let m: *mut u8 = pin(env, mask);
    let mut res = [0f32; 13];
    let mut line = [-1f32; MAX_W];
    let mut rows = 0;
    if !p.is_null() && !m.is_null() {
        let px = core::slice::from_raw_parts(p, n);
        let soft = core::slice::from_raw_parts_mut(work, n);
        let tmp = core::slice::from_raw_parts_mut(work.add(n), n);
        let m = core::slice::from_raw_parts_mut(m, n);
        box_pass(px, tmp, w, 1, h, w, 1);
        box_pass(tmp, soft, h, w, w, 1, 1);
        m.fill(0);
        let l = (clampf(left, 0.0, 0.45) * w as f32) as usize;
        let r = (clampf(right, 0.55, 1.0) * w as f32) as usize;
        let hf = h as f32;
        let s = analyze(px, soft, w, h, clampf(top, 0.0, 0.3) * hf, l, r, m);
        rows = s.mask_end - s.mask_top;
        m.copy_within(s.mask_top * w..s.mask_end * w, 0);
        // `tmp` has done its work: the ridge finds its way back in there.
        if !ridge(px, soft, w, h, (clampf(top, 0.0, 0.3) * hf) as usize, tmp, &mut line) {
            line[0] = -hf;
        }
        for v in &mut line[..w] {
            *v /= hf;
        }
        res = [
            s.bottom / hf, s.mask_top as f32 / hf, s.mask_end as f32 / hf, s.peak / hf,
            s.tint[0], s.tint[1], s.tint[2],
            s.glass[0], s.glass[1], s.glass[2], s.glass[3], s.glass[4], s.scrim,
        ];
    }
    if !m.is_null() {
        unpin(env, mask, m);
    }
    if !p.is_null() {
        unpin(env, argb, p);
    }
    free(work as *mut c_void);
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &res);
    set_region(env, skyline, SET_FLOAT_ARRAY_REGION, &line[..w]);
    rows as i32
}

/// Clock bottom with a resting deck of `cards` notifications below it, and `nc` of the way (0..=1)
/// to the compact clock that Notification Center leaves room for.
fn clock_bottom(cards: f32, full: f32, compact: f32, rest_bottom: f32, card_h: f32, gap: f32, peek: f32, nc: f32) -> f32 {
    let deck = rest_bottom - card_h - behind(cards, peek);
    let rest = if cards < 1.0 { full } else { maxf(minf(full, deck - 1.6 * gap), compact) };
    rest + (compact - rest) * clampf(nc, 0.0, 1.0)
}

/// `float nativeClockBottom(...)`: see [`clock_bottom`].
#[no_mangle]
pub extern "C" fn Java_com_f22_iosshell_Core_nativeClockBottom(
    _env: Env,
    _c: Obj,
    cards: i32,
    full: f32,
    compact: f32,
    rest_bottom: f32,
    card_h: f32,
    gap: f32,
    peek: f32,
    nc: f32,
) -> f32 {
    clock_bottom(cards as f32, full, compact, rest_bottom, card_h, gap, peek, nc)
}

// Digits are drawn, not stretched: stems lengthen with the clock while curves and stroke weight
// stay put, which no scaled font can do.

/// Float command stream: 0 move x y, 1 line x y, 2 cubic (6), 3 close, 4 circle cx cy r,
/// 5 = what follows (up to the next 5 or 6) is a stroked centreline, 6 = it is a filled outline.
struct Pen<'a> {
    out: &'a mut [f32],
    n: usize,
    x: f32,
}

impl Pen<'_> {
    fn put(&mut self, op: f32, xy: &[f32]) {
        if self.n + 1 + xy.len() > self.out.len() {
            return;
        }
        self.out[self.n] = op;
        for (i, v) in xy.iter().enumerate() {
            self.out[self.n + 1 + i] = if i % 2 == 0 { v + self.x } else { *v };
        }
        self.n += 1 + xy.len();
    }
    fn stroke(&mut self) {
        self.put(5.0, &[]);
    }
    fn mv(&mut self, x: f32, y: f32) {
        self.put(0.0, &[x, y]);
    }
    fn ln(&mut self, x: f32, y: f32) {
        self.put(1.0, &[x, y]);
    }
    /// Quarter turn from (x0, y0) to (x1, y1), slightly squarer than an ellipse. `up`: leaves vertically.
    fn turn(&mut self, x0: f32, y0: f32, x1: f32, y1: f32, up: bool) {
        const K: f32 = 0.60;
        let (dx, dy) = ((x1 - x0) * K, (y1 - y0) * K);
        if up {
            self.put(2.0, &[x0, y0 + dy, x1 - dx, y1, x1, y1]);
        } else {
            self.put(2.0, &[x0 + dx, y0, x1, y1 - dy, x1, y1]);
        }
    }
    fn poly(&mut self, p: &[(f32, f32)]) {
        self.put(6.0, &[]);
        for (i, q) in p.iter().enumerate() {
            self.put(if i == 0 { 0.0 } else { 1.0 }, &[q.0, q.1]);
        }
        self.put(3.0, &[]);
    }
}

/// Smallest opening between a terminal and the stroke it faces, in stroke weights.
const APERTURE: f32 = 0.42;

/// Advance width in units of a round digit's width.
fn digit_width(d: u32) -> f32 {
    match d {
        1 => 0.64,
        4 => 1.12,
        7 => 0.94,
        _ => 1.0,
    }
}

/// One digit in the box (0, 0)..(u * width, h) with stroke weight `t`.
fn digit(p: &mut Pen, d: u32, u: f32, h: f32, t: f32) {
    let w = u * digit_width(d);
    let (l, r, a, b) = (t * 0.5, w - t * 0.5, t * 0.5, h - t * 0.5);
    let c = w * 0.5;
    let q = minf((r - l) * 0.56, h * 0.20); // vertical radius of the curves
    // 9 is 6 upside down.
    let (fx, fy) = (|x: f32| if d == 9 { w - x } else { x }, |y: f32| if d == 9 { h - y } else { y });
    // A closed stadium between two centreline heights.
    let ring = |p: &mut Pen, l: f32, r: f32, y0: f32, y1: f32| {
        let q = minf(q, (y1 - y0) * 0.5);
        p.stroke();
        p.mv(l, y0 + q);
        p.turn(l, y0 + q, c, y0, true);
        p.turn(c, y0, r, y0 + q, false);
        p.ln(r, y1 - q);
        p.turn(r, y1 - q, c, y1, true);
        p.turn(c, y1, l, y1 - q, false);
        p.put(3.0, &[]);
    };
    match d {
        0 => ring(p, l, r, a, b),
        1 => {
            let s = (w - t) * 0.74;
            p.poly(&[(w - t * 0.92, 0.0), (w, 0.0), (w, h), (w - t, h), (w - t, t * 1.2), (0.0, t * 1.2 + s), (0.0, s)]);
        }
        2 => {
            p.stroke();
            p.mv(l, a + q + h * 0.07);
            p.ln(l, a + q);
            p.turn(l, a + q, c, a, true);
            p.turn(c, a, r, a + q, false);
            p.ln(r, h * 0.36);
            p.put(2.0, &[r, h * 0.56, l, h * 0.58, l, h * 0.80]);
            p.ln(l, b);
            p.ln(w - t * 0.08, b);
        }
        3 => {
            let m = h * 0.46;
            let k = minf(q, (m - a) * 0.5);
            p.stroke();
            p.mv(l, a + q + h * 0.06);
            p.ln(l, a + q);
            p.turn(l, a + q, c, a, true);
            p.turn(c, a, r, a + q, false);
            p.ln(r, m - k);
            p.turn(r, m - k, c, m, true);
            p.ln(c - t * 0.45, m);
            p.stroke();
            p.mv(c - t * 0.45, m);
            p.ln(c, m);
            p.turn(c, m, r, m + k, false);
            p.ln(r, b - q);
            p.turn(r, b - q, c, b, true);
            p.turn(c, b, l, b - q, false);
            p.ln(l, b - q - h * 0.06);
        }
        4 => {
            let s = w - t - u * 0.15;
            let y = h * 0.74;
            p.poly(&[(s, 0.0), (s + t, 0.0), (s + t, h), (s, h)]);
            p.poly(&[(0.0, y - t), (w, y - t), (w, y), (0.0, y)]);
            p.poly(&[(s, 0.0), (s + t * 0.9, 0.0), (t * 0.98, y - t), (0.0, y - t)]);
        }
        5 => {
            let y = h * 0.33;
            p.stroke();
            p.mv(w - t * 0.10, a);
            p.ln(l, a);
            p.ln(l, minf(h * 0.60, b - q - h * 0.06 - APERTURE * t));
            p.stroke();
            p.mv(l, y + q);
            p.turn(l, y + q, c, y, true);
            p.turn(c, y, r, y + q, false);
            p.ln(r, b - q);
            p.turn(r, b - q, c, b, true);
            p.turn(c, b, l, b - q, false);
            p.ln(l, b - q - h * 0.06);
        }
        7 => {
            let x = w * 0.20;
            p.poly(&[(0.0, 0.0), (w, 0.0), (w, t), (0.0, t)]);
            p.poly(&[(w - t * 1.04, t * 0.6), (w, 0.0), (w, t), (x + t, h), (x, h), (w - t * 1.04, t)]);
        }
        8 => {
            let m = h * 0.46;
            ring(p, l + u * 0.03, r - u * 0.03, a, m);
            ring(p, l, r, m, b);
        }
        _ => {
            let y = h * 0.37;
            // Where the open end stops: short of the loop, tightening its curve if it has to.
            let end = minf(a + q + h * 0.06, y - (0.5 + APERTURE) * t);
            let k = minf(q, maxf(end - a, 0.0));
            // Open top and left stem, then the loop, all through the flip that turns 6 into 9.
            p.stroke();
            p.mv(fx(r), fy(end));
            p.ln(fx(r), fy(a + k));
            p.turn(fx(r), fy(a + k), fx(c), fy(a), true);
            p.turn(fx(c), fy(a), fx(l), fy(a + q), false);
            p.ln(fx(l), fy(b - q));
            p.turn(fx(l), fy(b - q), fx(c), fy(b), true);
            p.turn(fx(c), fy(b), fx(r), fy(b - q), false);
            p.ln(fx(r), fy(y + q));
            p.turn(fx(r), fy(y + q), fx(c), fy(y), true);
            p.turn(fx(c), fy(y), fx(l), fy(y + q), false);
        }
    }
}

/// Lays "h:mm" out around x = 0, from y = 0 to `h`, in at most `max_w`. Returns (length, half
/// width). The first float is the stroke weight.
fn clock(hour: u32, minute: u32, pad: bool, max_w: f32, h: f32, out: &mut [f32]) -> (usize, f32) {
    let ds = [hour / 10 % 10, hour % 10, minute / 10 % 10, minute % 10];
    let from = (ds[0] == 0 && !pad) as usize;
    const T: f32 = 0.295;
    const GAP: f32 = 0.165;
    const COLON: f32 = 0.35;
    let mut units = COLON + GAP * (4 - from) as f32;
    for d in &ds[from..] {
        units += digit_width(*d);
    }
    // Narrow times ("1:11") grow a little, but not into another typeface.
    let u = minf(max_w / units, max_w * 0.208);
    let t = u * T;
    let half = units * u * 0.5;
    let mut p = Pen { out, n: 0, x: -half };
    p.put(t, &[]);
    for (i, d) in ds.iter().enumerate().skip(from) {
        digit(&mut p, *d, u, h, t);
        p.x += (digit_width(*d) + GAP) * u;
        if i == 1 {
            let r = COLON * u * 0.5;
            p.put(6.0, &[]);
            for y in [0.31, 0.655] {
                // [cx, cy, r]: r sits at an even index, where put() adds the pen's x.
                let r_raw = r - p.x;
                p.put(4.0, &[r, h * y, r_raw]);
            }
            p.x += (COLON + GAP) * u;
        }
    }
    (p.n, half)
}

/// `int nativeClock(int hour, int minute, int pad, float maxW, float h, float[] out)`
/// The clock's outlines as a command stream (see [`Pen`]), led by the stroke weight.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeClock(
    env: Env,
    _c: Obj,
    hour: i32,
    minute: i32,
    pad: i32,
    max_w: f32,
    h: f32,
    out: Obj,
) -> i32 {
    let mut buf = [0f32; 512];
    let (n, _) = clock(hour.clamp(0, 23) as u32, minute.clamp(0, 59) as u32, pad != 0, max_w, h, &mut buf);
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &buf[..n]);
    n as i32
}

// ───────────────────────── Bikram Sambat ─────────────────────────
//
// BS months have no formula; their lengths are published year by year, so conversion is a
// table walk from a known anchor: 1 Baisakh 2080 = 14 April 2023. The table covers BS
// 2080-2099 (py-nepali, cross-checked against medic/bikram-sambat through 2083). Later
// years are projections (the official patro is only issued a year ahead), so a month
// boundary there may be off by a day until the table is refreshed.

const BS_FIRST_YEAR: i32 = 2080;
/// Days from 1970-01-01 to 2023-04-14 (1 Baisakh 2080).
const BS_ANCHOR: i64 = 19461;
/// One word per year: 2 bits per month holding (length - 29), Baisakh in the low bits.
const BS_YEARS: [u32; 20] = [
    0x5056EE, 0x8456EE, 0x511ABA, 0x511ABA, 0x9056EE, 0x8456ED, 0x511ABA, 0x5116FA, 0x9056EE, 0x8456ED,
    0x511ABA, 0x5116FA, 0x9056EE, 0x814AEA, 0x511ABA, 0x5116FA, 0x9056EE, 0x514AEA, 0x511ABA, 0x5116FA,
];

/// (year, month 0..=11, day 1.., month length) for a day counted from 1970-01-01.
pub(crate) fn bs_of(epoch_day: i64) -> Option<(i32, usize, i32, i32)> {
    let mut n = epoch_day - BS_ANCHOR;
    if n < 0 {
        return None;
    }
    for (y, bits) in BS_YEARS.iter().enumerate() {
        for m in 0..12 {
            let len = 29 + ((bits >> (2 * m)) & 3) as i64;
            if n < len {
                return Some((BS_FIRST_YEAR + y as i32, m, n as i32 + 1, len as i32));
            }
            n -= len;
        }
    }
    None
}

/// The first day of a month (0..=11), counted from 1970-01-01.
pub(crate) fn month_start(year: i32, month: i32) -> Option<i64> {
    if !(0..12).contains(&month) || !(BS_FIRST_YEAR..BS_FIRST_YEAR + BS_YEARS.len() as i32).contains(&year) {
        return None;
    }
    let mut day = BS_ANCHOR;
    for k in 0..(year - BS_FIRST_YEAR) * 12 + month {
        day += 29 + ((BS_YEARS[(k / 12) as usize] >> (2 * (k % 12))) & 3) as i64;
    }
    Some(day)
}

/// Howard Hinnant's civil-to-days algorithm (days since 1970-01-01).
pub(crate) fn days_from_civil(y: i32, m: i32, d: i32) -> i64 {
    let y = y - if m <= 2 { 1 } else { 0 };
    let era = y.div_euclid(400);
    let yoe = y - era * 400;
    let mp = m + if m > 2 { -3 } else { 9 };
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    (era * 146097 + doe - 719468) as i64
}

/// `int nativeBs(long epochDay, int[] out)`: out = [year, month 0..11, day, month length].
/// Returns 0 when the day falls outside the table.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeBs(env: Env, _c: Obj, epoch_day: i64, out: Obj) -> i32 {
    match bs_of(epoch_day) {
        Some((y, m, d, len)) => {
            set_region(env, out, SET_INT_ARRAY_REGION, &[y, m as i32, d, len]);
            1
        }
        None => 0,
    }
}

const BS_MONTH_NAMES: [&str; 12] =
    ["बैशाख", "जेठ", "असार", "साउन", "भदौ", "असोज", "कार्तिक", "मंसिर", "पुष", "माघ", "फागुन", "चैत"];
const AD_WEEKDAYS: [&str; 7] = ["Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"];
const AD_MONTHS_SHORT: [&str; 12] =
    ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

/// NUL-terminated UTF-8 builder over a stack buffer; silently truncates.
struct Text {
    buf: [u8; 128],
    pos: usize,
}

impl Text {
    fn push(&mut self, s: &str) {
        let src = s.as_bytes();
        let avail = self.buf.len() - 1 - self.pos;
        let n = if src.len() < avail { src.len() } else { avail };
        self.buf[self.pos..self.pos + n].copy_from_slice(&src[..n]);
        self.pos += n;
    }

    /// `deva`: Devanagari numerals (U+0966..) instead of ASCII.
    fn num(&mut self, mut val: i32, deva: bool) {
        let mut digits = [0u8; 10];
        let mut count = 0usize;
        loop {
            digits[count] = (val % 10) as u8;
            val /= 10;
            count += 1;
            if val <= 0 || count == digits.len() {
                break;
            }
        }
        while count > 0 {
            count -= 1;
            let d = digits[count];
            if deva {
                self.push(core::str::from_utf8(&[0xE0, 0xA5, 0xA6 + d]).unwrap_or(""));
            } else {
                self.push(core::str::from_utf8(&[b'0' + d]).unwrap_or(""));
            }
        }
    }
}

fn format_date(year: i32, month: i32, day: i32, day_of_week: i32, t: &mut Text) {
    let d = day.clamp(1, 31);
    t.push(AD_WEEKDAYS[day_of_week.clamp(0, 6) as usize]);
    t.push(", ");
    t.push(AD_MONTHS_SHORT[(month - 1).clamp(0, 11) as usize]);
    t.push(" ");
    t.num(d, false);
    if let Some((_, bs_m, bs_d, _)) = bs_of(days_from_civil(year, month, d)) {
        t.push(" · ");
        t.num(bs_d, true);
        t.push(" ");
        t.push(BS_MONTH_NAMES[bs_m]);
    }
}

/// `String nativeFormatDate(int year, int month, int day, int dayOfWeek)`
/// The lock screen's date line, Gregorian + Bikram Sambat, e.g. "Monday, Dec 28 · १३ पुष".
/// `month` is 1..=12, `day_of_week` is 0 = Sunday ..= 6 = Saturday.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeFormatDate(
    env: Env,
    _c: Obj,
    year: i32,
    month: i32,
    day: i32,
    day_of_week: i32,
) -> Obj {
    let mut t = Text { buf: [0; 128], pos: 0 };
    format_date(year, month, day, day_of_week, &mut t);
    // Devanagari is three-byte UTF-8 with no NUL or supplementary characters, so it is valid
    // "modified UTF-8" as NewStringUTF wants it.
    let new: unsafe extern "C" fn(Env, *const c_char) -> Obj = vt(env, NEW_STRING_UTF);
    new(env, t.buf.as_ptr() as *const c_char)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bs_anchor_and_today() {
        assert_eq!(days_from_civil(2023, 4, 14), BS_ANCHOR);
        assert_eq!(bs_of(BS_ANCHOR), Some((2080, 0, 1, 31)));
        assert_eq!(bs_of(BS_ANCHOR - 1), None);
        // New Year 2081 / 2082 / 2083 fell on 13 Apr 2024, 14 Apr 2025, 14 Apr 2026.
        assert_eq!(bs_of(days_from_civil(2024, 4, 13)).map(|b| (b.0, b.1, b.2)), Some((2081, 0, 1)));
        assert_eq!(bs_of(days_from_civil(2025, 4, 14)).map(|b| (b.0, b.1, b.2)), Some((2082, 0, 1)));
        assert_eq!(bs_of(days_from_civil(2026, 4, 14)).map(|b| (b.0, b.1, b.2)), Some((2083, 0, 1)));
        // Fagu Purnima 2081 was 29 Falgun = 13 March 2025; 15 Asar 2081 was 29 June 2024.
        assert_eq!(bs_of(days_from_civil(2025, 3, 13)).map(|b| (b.0, b.1, b.2)), Some((2081, 10, 29)));
        assert_eq!(bs_of(days_from_civil(2024, 6, 29)).map(|b| (b.0, b.1, b.2)), Some((2081, 2, 15)));
        assert_eq!(bs_of(days_from_civil(2026, 12, 28)).map(|b| (b.0, b.1, b.2)), Some((2083, 8, 13)));
    }

    #[test]
    fn date_line() {
        let mut t = Text { buf: [0; 128], pos: 0 };
        format_date(2026, 12, 28, 1, &mut t);
        assert_eq!(core::str::from_utf8(&t.buf[..t.pos]).unwrap(), "Monday, Dec 28 · १३ पुष");
    }

    #[test]
    fn every_year_is_365_or_366_days() {
        for bits in BS_YEARS {
            let days: u32 = (0..12).map(|m| 29 + ((bits >> (2 * m)) & 3)).sum();
            assert!(days == 365 || days == 366, "{days}");
        }
    }

    // ───── wallpaper ─────

    const W: usize = 180;
    const H: usize = 400;
    const TOP: f32 = 46.0;

    fn argb(r: f32, g: f32, b: f32) -> u32 {
        let c = |v: f32| clampf(v, 0.0, 255.0) as u32;
        0xFF00_0000 | (c(r) << 16) | (c(g) << 8) | c(b)
    }

    /// Repeatable noise in -1..=1.
    fn grain(x: usize, y: usize) -> f32 {
        let mut n = (x as u32).wrapping_mul(0x9E37_79B1).wrapping_add((y as u32).wrapping_mul(0x85EB_CA77));
        n = (n ^ (n >> 15)).wrapping_mul(0x2C1B_3C6D);
        n = (n ^ (n >> 12)).wrapping_mul(0x297A_2D39);
        n ^= n >> 15;
        ((n >> 16) & 255) as f32 / 127.5 - 1.0
    }

    fn run(f: impl Fn(usize, usize) -> u32) -> (Scene, Vec<u8>) {
        let px: Vec<u32> = (0..W * H).map(|i| f(i % W, i / W)).collect();
        let (mut tmp, mut soft) = (vec![0u32; W * H], vec![0u32; W * H]);
        box_pass(&px, &mut tmp, W, 1, H, W, 1);
        box_pass(&tmp, &mut soft, H, W, W, 1, 1);
        let mut mask = vec![0u8; W * H];
        let s = analyze(&px, &soft, W, H, TOP, 11, 169, &mut mask);
        (s, mask)
    }

    /// Night sky with a gradient and stars over a snow peak at `peak`, `slope` rows per column.
    fn night(peak: f32, slope: f32) -> impl Fn(usize, usize) -> u32 {
        move |x, y| {
            let ridge = peak + absf(x as f32 - 90.0) * slope;
            if y as f32 >= ridge {
                let v = 130.0 + 70.0 * grain(x / 2, y / 2);
                argb(v, v, v + 8.0)
            } else if grain(x, y) > 0.992 {
                argb(150.0, 150.0, 160.0)
            } else {
                let t = y as f32 / H as f32;
                argb(2.0 + 40.0 * t, 4.0 + 80.0 * t, 10.0 + 120.0 * t)
            }
        }
    }

    #[test]
    fn clock_tucks_behind_a_snow_peak_at_night() {
        let (s, mask) = run(night(174.0, 0.8));
        assert!(absf(s.peak - 174.0) <= 3.0, "{s:?}");
        assert!(s.bottom > s.peak + 8.0 && s.bottom < H as f32 * CLOCK_LIMIT, "{s:?}");
        assert!(s.mask_end > s.mask_top);
        let at = |x: usize, y: usize| mask[y * W + x];
        assert_eq!(at(90, 185), 255, "inside the summit");
        assert_eq!(at(90, 160), 0, "sky above it");
        assert_eq!(at(20, 185), 0, "sky beside it");
        let hidden: f32 = (11..169).map(|x| maxf(s.bottom - 174.0 - absf(x as f32 - 90.0) * 0.8, 0.0)).sum();
        assert!(hidden / (158.0 * (s.bottom - TOP)) <= HIDE_ALL + 0.02);
    }

    #[test]
    fn clock_height_follows_the_horizon() {
        let high = run(night(150.0, 0.8)).0;
        let low = run(night(190.0, 0.8)).0;
        assert!(high.mask_end > 0 && low.mask_end > 0);
        assert!(low.bottom > high.bottom + 20.0, "{high:?} {low:?}");
        // Out of reach: as tall as it gets, nothing hidden.
        let deep = run(night(260.0, 0.3)).0;
        assert_eq!(deep.mask_end, deep.mask_top);
        assert_eq!(deep.bottom, (H as f32 * CLOCK_LIMIT).floor());
    }

    #[test]
    fn bright_sky_over_a_dark_horizon() {
        let (s, mask) = run(|x, y| {
            let line = 205.0 + 5.0 * grain(x / 9, 3);
            if y as f32 >= line {
                argb(60.0 + 25.0 * grain(x, y), 66.0 + 25.0 * grain(x, y), 40.0)
            } else {
                let t = y as f32 / 205.0;
                argb(110.0 + 120.0 * t, 150.0 + 70.0 * t, 215.0 - 10.0 * t)
            }
        });
        assert!(absf(s.peak - 203.0) <= 6.0, "{s:?}");
        assert!(s.bottom >= 205.0 && s.bottom <= H as f32 * CLOCK_LIMIT, "{s:?}");
        assert!((11..169).all(|x| mask[190 * W + x] == 0));
        // Brighter backdrop: clearer glass at the top, stronger rim, shadow and vignette.
        let dark = run(night(174.0, 0.8)).0;
        assert!(s.glass[0] < dark.glass[0] && s.glass[3] > dark.glass[3] && s.glass[4] > dark.glass[4]);
        assert!(s.scrim > dark.scrim);
    }

    #[test]
    fn wallpapers_without_a_skyline_get_a_plain_clock() {
        let plain: [(&str, Box<dyn Fn(usize, usize) -> u32>); 5] = [
            ("uniform", Box::new(|_, _| argb(40.0, 90.0, 160.0))),
            ("gradient", Box::new(|x, y| argb(y as f32 * 0.6, x as f32, 200.0 - y as f32 * 0.4))),
            ("noise", Box::new(|x, y| argb(128.0 + 120.0 * grain(x, y), 128.0 + 120.0 * grain(y, x), 90.0))),
            ("blocks", Box::new(|x, y| argb(128.0 + 120.0 * grain(x / 11, y / 13), 90.0, 128.0 + 90.0 * grain(y / 13, x / 11)))),
            // A portrait whose subject starts right under the date.
            ("close-up", Box::new(|_, y| if y > 60 { argb(180.0, 140.0, 120.0) } else { argb(30.0, 40.0, 50.0) })),
        ];
        for (name, f) in plain {
            let (s, mask) = run(f);
            assert_eq!(s.mask_end, s.mask_top, "{name}: {s:?}");
            assert!(mask.iter().all(|&m| m == 0), "{name}");
            let b = s.bottom / H as f32;
            assert!(b == CLOCK_DEFAULT || absf(b - CLOCK_LIMIT) < 0.01, "{name}: {s:?}");
        }
    }

    #[test]
    fn mask_is_feathered_and_solid() {
        let (s, mask) = run(night(174.0, 0.8));
        for x in 12..168 {
            let col: Vec<u8> = (s.mask_top..s.mask_end).map(|y| mask[y * W + x]).collect();
            let soft = col.iter().filter(|&&v| v > 0 && v < 255).count();
            assert!(soft <= 9, "column {x}: {soft} rows of edge");
            if col.last() == Some(&255) {
                assert!(soft >= 1, "column {x} has a hard edge");
                // Once inside the subject it stays solid: no holes for the clock to show through.
                let first = col.iter().position(|&v| v == 255).unwrap();
                assert!(col[first + 4.min(col.len() - first - 1)..].iter().all(|&v| v > 200), "column {x}: {col:?}");
            }
        }
        // Rows outside the band are never touched.
        assert!(mask[..s.mask_top * W].iter().all(|&m| m == 0) && mask[s.mask_end * W..].iter().all(|&m| m == 0));
    }

    fn skyline(f: impl Fn(usize, usize) -> u32) -> Option<Vec<f32>> {
        let px: Vec<u32> = (0..W * H).map(|i| f(i % W, i / W)).collect();
        let (mut tmp, mut soft) = (vec![0u32; W * H], vec![0u32; W * H]);
        box_pass(&px, &mut tmp, W, 1, H, W, 1);
        box_pass(&tmp, &mut soft, H, W, W, 1, 1);
        let mut out = vec![0f32; W];
        ridge(&px, &soft, W, H, TOP as usize, &mut tmp, &mut out).then_some(out)
    }

    #[test]
    fn the_ridge_follows_a_peak_by_night() {
        let r = skyline(night(150.0, 0.8)).expect("a ridge");
        for (x, y) in r.iter().enumerate() {
            let real = 150.0 + absf(x as f32 - 90.0) * 0.8;
            assert!((y - real).abs() < 3.0, "column {x}: {y} is not {real}");
        }
    }

    #[test]
    fn the_ridge_is_neither_the_cloud_above_it_nor_the_shore_below() {
        let r = skyline(|x, y| {
            let ridge = 190.0 + 14.0 * unsafe { sinf(x as f32 / 23.0) };
            let g = 9.0 * grain(x, y);
            if y as f32 >= 290.0 {
                argb(40.0 + g, 90.0 + g, 150.0 + g) // a lake
            } else if y as f32 >= ridge {
                argb(70.0 + g, 85.0 + g, 95.0 + g)
            } else if y as f32 >= 150.0 - 0.1 * x as f32 {
                argb(214.0, 206.0, 190.0) // a bank of cloud
            } else {
                argb(84.0, 126.0, 170.0)
            }
        })
        .expect("a ridge");
        for (x, y) in r.iter().enumerate() {
            let real = 190.0 + 14.0 * unsafe { sinf(x as f32 / 23.0) };
            assert!((y - real).abs() < 3.0, "column {x}: {y} is not {real}");
        }
    }

    #[test]
    fn no_ridge_where_there_is_none() {
        assert!(skyline(|_, _| argb(20.0, 30.0, 40.0)).is_none(), "plain");
        assert!(skyline(|_, y| argb(y as f32 * 0.6, 80.0, 200.0 - y as f32 * 0.3)).is_none(), "gradient");
        assert!(skyline(|x, y| { let g = 90.0 + 60.0 * grain(x, y); argb(g, g, g) }).is_none(), "noise");
        assert!(skyline(|x, y| { let g = 120.0 + 70.0 * grain(x / 9, y / 9); argb(g, g * 0.8, g * 0.6) }).is_none(), "pattern");
    }

    #[test]
    fn the_light_keeps_to_the_ridge() {
        let line = [0.5, 0.4, 0.3, 0.6];
        assert_eq!(light(&line, 0.0, 0.0, 0.0), [0.5, 1.0, 1.0]);
        assert_eq!(light(&line, 1.0, 3.0, 0.0)[0], 0.6);
        for i in 0..=200 {
            let l = light(&line, i as f32 / 200.0, i as f32 * 0.1, 1.0);
            assert!((0.3..=0.6).contains(&l[0]) && (0.7..=1.0).contains(&l[1]) && (0.85..=1.15).contains(&l[2]), "{l:?}");
        }
        assert_eq!(light(&[], 0.5, 1.0, 1.0), [0.0; 3]);
        let (a, b) = (light(&line, 0.5, 0.0, 1.0), light(&line, 0.5, 20.0, 1.0));
        assert!(a.iter().zip(b).all(|(a, b)| (a - b).abs() < 1e-3), "the loop shows");
    }

    #[test]
    fn the_deck_leaves_the_clock_alone_and_notification_center_shrinks_it() {
        let f = |n, full, nc| clock_bottom(n, full, 380.0, 1240.0, 127.0, 17.0, 13.0, nc);
        for n in [0.0, 1.0, 3.0, 24.0] {
            assert_eq!(f(n, 840.0, 0.0), 840.0);
            assert_eq!(f(n, 840.0, 1.0), 380.0);
        }
        assert!(f(0.0, 840.0, 0.5) < 840.0 && f(0.0, 840.0, 0.5) > 380.0);
        // A wallpaper that asks for a clock down to the widgets still gets it clear of the deck.
        assert!(f(24.0, 1200.0, 0.0) < 1240.0 - 127.0 - 26.0);
        assert_eq!(f(3.0, 1200.0, 0.0), f(24.0, 1200.0, 0.0));
    }

    const CARDS: Cards = Cards { rest_bottom: 1200.0, list_top: 420.0, h: 127.0, gap: 17.0, peek: 13.0, header: 56.0 };

    fn cards(apps: &[f32], p: f32) -> (Vec<[f32; 3]>, Vec<f32>, f32) {
        let mut out = [0.0; MAX_CARDS * 4];
        let end = layout_cards(apps, p, 0.0, &CARDS, &mut out);
        let n = apps.chunks(2).map(|a| a[0] as usize).sum::<usize>().min(MAX_CARDS);
        ((0..n).map(|c| [out[c * 3], out[c * 3 + 1], out[c * 3 + 2]]).collect(), out[MAX_CARDS * 3..].to_vec(), end)
    }

    #[test]
    fn at_rest_everything_is_one_deck() {
        let (one, _, _) = cards(&[1.0, 0.0], 0.0);
        assert_eq!(one[0], [1200.0 - 127.0, 1.0, 1.0]);
        // Two apps, one app, many apps: the same three-card deck, standing on the same line.
        for apps in [&[1.0, 0.0, 2.0, 0.0][..], &[3.0, 0.0], &[2.0, 0.0, 1.0, 0.0, 5.0, 0.0, 9.0, 0.0]] {
            let (c, _, _) = cards(apps, 0.0);
            assert_eq!(c[0], [1200.0 - 127.0 - 26.0, 1.0, 1.0]);
            for (i, c) in c.iter().enumerate().skip(1) {
                let d = i.min(2) as f32;
                assert_eq!(c[0], 1200.0 - 127.0 - 26.0 + 13.0 * d);
                assert!((c[1] - (1.0 - 0.05 * d)).abs() < 1e-6 && c[2] == 0.0, "{i}: {c:?}");
            }
        }
    }

    #[test]
    fn opened_there_is_a_stack_per_app() {
        let (c, tops, end) = cards(&[1.0, 0.0, 3.0, 0.0, 2.0, 1.0], 1.0);
        assert_eq!(tops[..3], [420.0, 564.0, 734.0]);
        assert_eq!(c[0], [420.0, 1.0, 1.0]);
        assert_eq!(c[1], [564.0, 1.0, 1.0]);
        assert_eq!((c[2][0], c[2][2], c[3][0], c[3][2]), (577.0, 0.0, 590.0, 0.0)); // tucked behind
        assert_eq!((c[4], c[5]), ([790.0, 1.0, 1.0], [934.0, 1.0, 1.0])); // fanned out below its header
        assert_eq!(end, 934.0 + 127.0 + 17.0);
    }

    #[test]
    fn cards_never_cross_while_the_deck_opens() {
        for step in 0..=20 {
            let (c, _, _) = cards(&[2.0, 0.0, 1.0, 0.0, 4.0, 1.0, 1.0, 0.0], step as f32 / 20.0);
            assert!(c.windows(2).all(|w| w[0][0] <= w[1][0] + 0.01), "{step}: {c:?}");
            assert!(c.iter().all(|c| (0.89..=1.0).contains(&c[1]) && (0.0..=1.0).contains(&c[2])));
        }
        assert_eq!(cards(&[40.0, 0.0], 0.5).0.len(), MAX_CARDS); // more than fit: no overrun
    }

    /// Every point of the stream: (x, y).
    fn points(s: &[f32]) -> Vec<(f32, f32)> {
        let (mut i, mut v) = (1, vec![]);
        while i < s.len() {
            let n = match s[i] as i32 { 0 | 1 => 2, 2 => 6, 3 | 5 | 6 => 0, 4 => 3, op => panic!("op {op}") };
            v.extend(s[i + 1..i + 1 + n].chunks_exact(2).map(|p| (p[0], p[1])));
            i += 1 + n;
        }
        assert_eq!(i, s.len());
        v
    }

    #[test]
    fn every_time_fits_its_box_at_every_height() {
        for h in [170.0f32, 300.0, 650.0] {
            for m in 0..24 * 60 {
                let mut buf = [0f32; 512];
                let (n, half) = clock(m / 60, m % 60, m % 2 == 0, 632.0, h, &mut buf);
                assert!(n > 20 && n < 500, "{n}");
                assert!(half <= 316.01);
                for (x, y) in points(&buf[..n]) {
                    assert!(absf(x) <= half + 0.01 && y >= -0.01 && y <= h + 0.01, "{m} at {h}: {x},{y}");
                }
            }
        }
    }

    #[test]
    fn short_digits_keep_their_openings() {
        for h in [200.0f32, 225.0, 300.0, 650.0] {
            let mut buf = [0f32; 128];
            let mut p = Pen { out: &mut buf, n: 0, x: 0.0 };
            p.put(36.0, &[]);
            digit(&mut p, 6, 120.0, h, 36.0);
            let n = p.n;
            // First point: the open end. The loop's top is the highest point after the left stem.
            let end = points(&buf[..n])[0].1;
            assert!(end + 36.0 * APERTURE <= h * 0.37 - 18.0 + 0.01 && end >= 18.0, "{h}: {end}");
        }
    }

    #[test]
    fn stretching_the_clock_keeps_its_weight_and_width() {
        let (mut a, mut b) = ([0f32; 512], [0f32; 512]);
        let (na, wa) = clock(9, 41, true, 632.0, 300.0, &mut a);
        let (nb, wb) = clock(9, 41, true, 632.0, 650.0, &mut b);
        assert_eq!((na, wa, a[0]), (nb, wb, b[0]));
        assert!(clock(9, 41, false, 632.0, 300.0, &mut a).0 < na, "12-hour time drops the leading zero");
    }

    #[test]
    fn the_padlock_shakes_three_times_and_rests() {
        let s: Vec<f32> = (0..).map_while(|i| shake(i as f32 / 90.0)).collect();
        assert!((28..=36).contains(&s.len()) && s[0] == 0.0);
        assert_eq!(s.windows(2).filter(|w| w[0] * w[1] < 0.0).count(), 5, "three swings each way");
        assert!(s.iter().all(|x| absf(*x) <= 1.0) && s.iter().any(|x| *x > 0.7) && s.iter().any(|x| *x < -0.4));
        assert!(absf(shake(SHAKE - 1e-4).unwrap()) < 0.01 && shake(9.0).is_none() && shake(f32::NAN).is_none());
    }
}
