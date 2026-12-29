//! Lock screen: swipe choreography, the notification stack layout, list momentum, the card
//! squircle, and the Bikram Sambat calendar (which the Home Screen's calendar widget shares).

use crate::sys::*;
use core::ffi::c_char;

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

const MAX_CARDS: usize = 24;

/// Lays out every notification card, stacked per app. Works in the caller's arrays: no allocation.
///
/// `input`: per app, newest first: [card count, fan]; fan 0 = stacked, 1 = fanned out, may overshoot.
/// `out`: per card [y, scale, content alpha], then from MAX_CARDS*3 the top of each app's block.
/// `p` is how far Notification Center is pulled down: 0 = at most `rest` stacks sitting on
/// `rest_bottom`, 1 = the full list from `list_top`. Unclamped above 1, so overshoot moves the cards.
/// Returns where the open list ends, before scrolling.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeLayoutCards(
    env: Env,
    _c: Obj,
    input: Obj,
    apps: i32,
    rest: i32,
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
    let apps = apps.clamp(0, MAX_CARDS as i32) as usize;
    let rest = rest.max(1) as usize;
    let mut inp = [0.0f32; MAX_CARDS * 2];
    let mut res = [0.0f32; MAX_CARDS * 4];
    get_region(env, input, GET_FLOAT_ARRAY_REGION, &mut inp[..apps * 2]);

    let shown = if apps < rest { apps } else { rest };
    let behind = |n: f32| clampf(n - 1.0, 0.0, 2.0) * peek;
    let mut rest_y = rest_bottom + gap;
    for g in 0..shown {
        rest_y -= card_h + behind(inp[g * 2]) + gap;
    }

    let tuck = 1.0 - clampf(p * 3.0, 0.0, 1.0);
    let mut open_y = list_top;
    let mut c = 0usize;
    for g in 0..apps {
        let (n, fan) = (inp[g * 2], inp[g * 2 + 1]);
        let tucked = g >= shown;
        let from = if tucked { rest_bottom - card_h + peek } else { rest_y };
        let top = from + (open_y - scroll - from) * p;
        res[MAX_CARDS * 3 + g] = top;

        let mut k = 0usize;
        while (k as f32) < n && c < MAX_CARDS {
            let depth = if k < 2 { k as f32 } else { 2.0 };
            let stacked = depth * peek;
            let fanned = header + k as f32 * (card_h + gap);
            res[c * 3] = top + stacked + (fanned - stacked) * fan;
            res[c * 3 + 1] = 1.0 - maxf(0.05 * depth * (1.0 - fan), 0.0) - if tucked { 0.06 * tuck } else { 0.0 };
            res[c * 3 + 2] = (if k == 0 { 1.0 } else { clampf(fan * 3.0, 0.0, 1.0) }) * (if tucked { 1.0 - tuck } else { 1.0 });
            k += 1;
            c += 1;
        }

        let folded = card_h + behind(n);
        let full = header + n * (card_h + gap) - gap;
        open_y += folded + (full - folded) * fan + gap;
        if !tucked {
            rest_y += folded + gap;
        }
    }
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &res);
    open_y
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

/// `float[] nativeRoundSquircle(l, t, r, b, radius, exponent, samplesPerCorner)`
/// A rectangle with superellipse corners as packed [x0, y0, x1, y1, ...], clockwise.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeRoundSquircle(
    env: Env,
    _c: Obj,
    left: f32,
    top: f32,
    right: f32,
    bottom: f32,
    radius: f32,
    exponent: f32,
    samples_per_corner: i32,
) -> Obj {
    let w = maxf(right - left, 0.0);
    let h = maxf(bottom - top, 0.0);
    let r = clampf(radius, 0.0, minf(w, h) * 0.5);
    let e = 2.0 / clampf(exponent, 2.0, 8.0);
    let steps = samples_per_corner.clamp(3, 16) as usize;

    // At most 4 * (16 + 1) * 2 = 136 floats: stack only.
    let mut pts = [0.0f32; 136];
    let mut idx = 0usize;
    let half_pi = core::f32::consts::FRAC_PI_2;
    let corners: [(f32, f32, f32); 4] = [
        (right - r, top + r, -half_pi),
        (right - r, bottom - r, 0.0),
        (left + r, bottom - r, half_pi),
        (left + r, top + r, core::f32::consts::PI),
    ];
    for &(cx, cy, start) in &corners {
        for i in 0..=steps {
            let (x, y) = superellipse(start + half_pi * i as f32 / steps as f32, e);
            pts[idx] = cx + x * r;
            pts[idx + 1] = cy + y * r;
            idx += 2;
        }
    }
    new_array(env, NEW_FLOAT_ARRAY, SET_FLOAT_ARRAY_REGION, &pts[..idx])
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
}
