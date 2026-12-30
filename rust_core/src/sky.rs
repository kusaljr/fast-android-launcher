//! The part of a Nepali patro that is read off the sky: tithi (lunar day), nakshatra, sunrise and
//! sunset, and the festivals that hang on them. All of it is computed, so there is no table to run out: the Moon from the largest terms of
//! its theory and the Sun from its elliptic orbit (Meeus, Astronomical Algorithms, ch. 25 and 47),
//! good to about 0.01 degrees, a minute or two in the time at which a tithi changes.
//!
//! A civil day carries the tithi that is running when the Sun rises over Kathmandu, as printed patros
//! have it. That is why one can be skipped, or stand on two days in a row.

use crate::lock::{bs_of, days_from_civil, month_start};
use crate::sys::{set_region, Env, Obj, SET_INT_ARRAY_REGION};

#[cfg_attr(target_os = "android", link(name = "m"))]
extern "C" {
    fn sin(x: f64) -> f64;
    fn cos(x: f64) -> f64;
    fn asin(x: f64) -> f64;
    fn acos(x: f64) -> f64;
    fn atan2(y: f64, x: f64) -> f64;
    fn floor(x: f64) -> f64;
}

const RAD: f64 = core::f64::consts::PI / 180.0;
/// Kathmandu, and Nepal's time zone (UTC+5:45) in days.
const LAT: f64 = 27.7172;
const LON: f64 = 85.3240;
const ZONE: f64 = 5.75 / 24.0;

fn sind(a: f64) -> f64 {
    unsafe { sin(a * RAD) }
}
fn cosd(a: f64) -> f64 {
    unsafe { cos(a * RAD) }
}
/// Into 0..360.
fn turn(a: f64) -> f64 {
    a - 360.0 * unsafe { floor(a / 360.0) }
}

/// Julian centuries since 2000 of a Julian day in UT; 70 s is what clocks have drifted from the sky's time.
fn centuries(jd: f64) -> f64 {
    (jd + 70.0 / 86400.0 - 2_451_545.0) / 36525.0
}

/// Longitude of the Sun, as seen (20" behind, for the time its light takes).
fn sun(t: f64) -> f64 {
    let m = 357.5291092 + 35999.0502909 * t;
    let c = (1.914602 - 0.004817 * t) * sind(m) + (0.019993 - 0.000101 * t) * sind(2.0 * m) + 0.000289 * sind(3.0 * m);
    turn(280.46646 + 36000.76983 * t + 0.0003032 * t * t + c - 0.00569)
}

/// Multiples of D, M, M', F and the coefficient in millionths of a degree.
const MOON: [(i8, i8, i8, i8, i32); 34] = [
    (0, 0, 1, 0, 6288774), (2, 0, -1, 0, 1274027), (2, 0, 0, 0, 658314), (0, 0, 2, 0, 213618),
    (0, 1, 0, 0, -185116), (0, 0, 0, 2, -114332), (2, 0, -2, 0, 58793), (2, -1, -1, 0, 57066),
    (2, 0, 1, 0, 53322), (2, -1, 0, 0, 45758), (0, 1, -1, 0, -40923), (1, 0, 0, 0, -34720),
    (0, 1, 1, 0, -30383), (2, 0, 0, -2, 15327), (0, 0, 1, 2, -12528), (0, 0, 1, -2, 10980),
    (4, 0, -1, 0, 10675), (0, 0, 3, 0, 10034), (4, 0, -2, 0, 8548), (2, 1, -1, 0, -7888),
    (2, 1, 0, 0, -6766), (1, 0, -1, 0, -5163), (1, 1, 0, 0, 4987), (2, -1, 1, 0, 4036),
    (2, 0, 2, 0, 3994), (4, 0, 0, 0, 3861), (2, 0, -3, 0, 3665), (0, 1, -2, 0, -2689),
    (2, 0, -1, 2, -2602), (2, -1, -2, 0, 2390), (1, 0, 1, 0, -2348), (2, -2, 0, 0, 2236),
    (0, 1, 2, 0, -2120), (0, 2, 0, 0, -2069),
];

/// Longitude of the Moon.
fn moon(t: f64) -> f64 {
    let l = 218.3164477 + 481267.88123421 * t - 0.0015786 * t * t;
    let d = 297.8501921 + 445267.1114034 * t - 0.0018819 * t * t;
    let m = 357.5291092 + 35999.0502909 * t - 0.0001536 * t * t;
    let a = 134.9633964 + 477198.8675055 * t + 0.0087414 * t * t;
    let f = 93.2720950 + 483202.0175233 * t - 0.0036539 * t * t;
    let e = 1.0 - 0.002516 * t; // the Earth's orbit is getting rounder
    let mut s = 3958.0 * sind(119.75 + 131.849 * t) + 1962.0 * sind(l - f);
    for &(kd, km, ka, kf, c) in MOON.iter() {
        let k = match km {
            0 => 1.0,
            1 | -1 => e,
            _ => e * e,
        };
        s += k * c as f64 * sind(kd as f64 * d + km as f64 * m + ka as f64 * a + kf as f64 * f);
    }
    turn(l + s * 1e-6)
}

/// Julian day (UT) at which the upper edge of the Sun crosses the horizon of Kathmandu on a civil day.
fn horizon(epoch_day: i64, rising: bool) -> f64 {
    let side = if rising { -1.0 } else { 1.0 };
    let mut jd = 2_440_587.5 + epoch_day as f64 - ZONE + 0.5 + 0.25 * side;
    for _ in 0..4 {
        let t = centuries(jd);
        let (l, tilt) = (sun(t), 23.4393 - 0.0130 * t);
        let ra = unsafe { atan2(cosd(tilt) * sind(l), cosd(l)) } / RAD;
        let dec = unsafe { asin(sind(tilt) * sind(l)) } / RAD;
        // 50' below: refraction and half the width of the Sun
        let half = unsafe { acos((sind(-0.8333) - sind(LAT) * sind(dec)) / (cosd(LAT) * cosd(dec))) } / RAD;
        let now = 280.46061837 + 360.98564736629 * (jd - 2_451_545.0) + LON - ra;
        let mut off = turn(now - side * half);
        if off > 180.0 {
            off -= 360.0;
        }
        jd -= off / 360.98564736629;
    }
    jd
}

/// Tithis since the last new moon, 0..30, at a Julian day (UT).
fn age(jd: f64) -> f64 {
    let t = centuries(jd);
    turn(moon(t) - sun(t)) / 12.0
}

/// The stars' zodiac starts where Lahiri's does, 24 degrees and a little more each year from the equinox.
fn stars(t: f64) -> f64 {
    23.85306 + 1.39697 * t
}

/// (tithi 0..29 from the first of the bright half, nakshatra 0..26, sunrise, sunset in minutes)
fn patro(epoch_day: i64) -> [i32; 4] {
    let midnight = 2_440_587.5 + epoch_day as f64 - ZONE;
    let (up, down) = (horizon(epoch_day, true), horizon(epoch_day, false));
    let t = centuries(up);
    let min = |jd: f64| ((jd - midnight) * 1440.0 + 0.5) as i32;
    [age(up) as i32 % 30, (turn(moon(t) - stars(t)) * 27.0 / 360.0) as i32 % 27, min(up), min(down)]
}

/// The new moon nearest to a guess.
fn new_moon(mut jd: f64) -> f64 {
    for _ in 0..4 {
        let mut a = age(jd);
        if a > 15.0 {
            a -= 30.0;
        }
        jd -= a * 29.530589 / 30.0;
    }
    jd
}

/// The lunar month (new moon to new moon) that is running: 0 Chaitra .. 11 Phalguna, or None in a leap
/// month, which has the name of the next one but none of its festivals. A month is named after the sign
/// the Sun enters in it; one in which it enters none is the leap month.
fn lunar_month(jd: f64) -> Option<i32> {
    let sign = |jd: f64| {
        let t = centuries(jd);
        (turn(sun(t) - stars(t)) / 30.0) as i32 % 12
    };
    let start = new_moon(jd - age(jd) * 29.530589 / 30.0);
    let (a, b) = (sign(start), sign(new_moon(start + 29.53)));
    if a == b { None } else { Some((a + 1) % 12) }
}

// ───────────────────────── festivals ─────────────────────────
//
// Nearly every festival is a tithi of a lunar month. What differs is when in the day that tithi has to
// be running: lamps are lit for Laxmi at nightfall, Shiva's night is judged at midnight. The dates that
// come out are tested against two printed years. Not here: Eid, which waits for the Moon to be seen.

/// When in the day a tithi counts.
#[derive(Clone, Copy)]
enum At {
    Sunrise,
    Noon,
    Sunset,
    Midnight,
}
use At::*;

enum On {
    /// Lunar month, tithi 1..30, when, days after
    Moon(i32, i32, At, i64),
    /// Month 0..11 and day of the Nepali year
    Bs(i32, i32),
    /// Month 1..12 and day of the Gregorian one
    Ad(i32, i32),
}
use On::*;

/// In the order of `Patro.EVENTS` in Java, which has the names.
const EVENTS: [On; 53] = [
    Bs(0, 1), Moon(0, 30, Sunrise, 0), Moon(1, 3, Sunrise, 0), Moon(1, 15, Sunrise, 0), Ad(5, 1), Bs(1, 15),
    Bs(2, 15), Moon(3, 11, Sunrise, 0), Moon(3, 15, Sunrise, 0), Moon(4, 5, Sunrise, 0), Moon(4, 15, Sunrise, 0), Moon(4, 16, Sunrise, 0),
    Moon(4, 23, Sunrise, 0), Moon(4, 30, Sunrise, 0), Moon(5, 3, Sunrise, 0), Moon(5, 5, Sunrise, 0), Bs(4, 29), Moon(5, 14, Sunrise, 0),
    Bs(5, 3), Moon(6, 1, Sunrise, 0), Moon(6, 7, Noon, 0), Moon(6, 8, Noon, 0), Moon(6, 9, Sunrise, 0), Moon(6, 10, Sunrise, 0),
    Moon(6, 15, Midnight, 0), Moon(6, 28, Sunrise, 0), Moon(6, 29, Sunrise, 0), Moon(6, 30, Sunset, 0), Moon(7, 1, Sunrise, 0), Moon(7, 2, Sunrise, 0),
    Moon(7, 6, Sunset, 0), Moon(7, 11, Sunrise, 0), Moon(7, 15, Sunrise, 0), Bs(6, 25), Moon(8, 15, Sunrise, 0), Ad(12, 25),
    Bs(8, 15), Bs(8, 27), Bs(9, 1), Moon(9, 15, Sunrise, 0), Bs(9, 16), Moon(10, 1, Sunrise, 0),
    Moon(10, 5, Sunrise, 0), Bs(10, 7), Moon(10, 29, Midnight, 0), Ad(3, 8), Moon(11, 1, Sunrise, 0), Moon(11, 15, Sunset, 0),
    Moon(11, 15, Sunset, 1), Moon(11, 30, Sunset, 0), Moon(0, 1, Sunrise, 0), Moon(0, 8, Sunrise, 0), Moon(0, 9, Sunrise, 0),
];

fn moment(day: i64, at: At) -> f64 {
    match at {
        Sunrise => horizon(day, true),
        Noon => 2_440_587.5 + day as f64 - ZONE + 0.5,
        Sunset => horizon(day, false),
        Midnight => 2_440_588.5 + day as f64 - ZONE,
    }
}

/// Whether tithi `k` of lunar month `m` is kept on a day: the first of two that have it at that hour,
/// or, should it come and go between two such hours, the one it begins on.
fn kept(day: i64, m: i32, k: i32, at: At) -> bool {
    let tithi = |d: i64| age(moment(d, at)) as i32 % 30 + 1;
    let (before, after) = ((k + 28) % 30 + 1, k % 30 + 1);
    let now = tithi(day);
    let month_of = if now == k {
        if tithi(day - 1) == k {
            return false;
        }
        day
    } else if now == before && tithi(day + 1) == after {
        if k == 1 { day + 1 } else { day }
    } else {
        return false;
    };
    lunar_month(moment(month_of, at)) == Some(m)
}

const HEAD: usize = 35;
const MONTH: usize = HEAD + 40;

/// Gregorian years the calendar opens. The Moon would allow more; Nepal's clocks stood elsewhere before 1986.
const AD_YEARS: core::ops::RangeInclusive<i32> = 2000..=2099;

/// First day and length of a month 0..=11, Gregorian or Nepali.
fn span(ad: bool, year: i32, month: i32) -> Option<(i64, i32)> {
    if !ad {
        let first = month_start(year, month)?;
        return Some((first, bs_of(first)?.3));
    }
    if !(0..12).contains(&month) || !AD_YEARS.contains(&year) {
        return None;
    }
    let first = days_from_civil(year, month + 1, 1);
    let next = if month == 11 { days_from_civil(year + 1, 1, 1) } else { days_from_civil(year, month + 2, 1) };
    Some((first, (next - first) as i32))
}

/// One month of either calendar: [first day since 1970, days, number of events, a tithi 0..29 for
/// each of up to 32 days, then day << 8 | event for each event]. Days the Nepali table does not reach
/// have no events at all, rather than only the ones that can be told without it.
fn month(ad: bool, year: i32, month: i32) -> Option<[i32; MONTH]> {
    let (first, len) = span(ad, year, month)?;
    let mut out = [0; MONTH];
    out[0] = first as i32;
    out[1] = len;
    let mut n = 0;
    for d in 0..len {
        let day = first + d as i64;
        let tithi = age(horizon(day, true)) as i32 % 30;
        out[3 + d as usize] = tithi;
        let Some((by, bm, bd, _)) = bs_of(day) else { continue };
        for (id, e) in EVENTS.iter().enumerate() {
            let hit = match *e {
                Bs(m, dd) => m == bm as i32 && dd == bd,
                Ad(m, dd) => [by - 57, by - 56].into_iter().any(|y| days_from_civil(y, m, dd) == day),
                Moon(m, k, at, after) => {
                    // The tithi of the hour is within one of that of the sunrise: most days are out at once.
                    let near = (tithi + 1 - after as i32 - k + 60) % 30;
                    (near <= 1 || near >= 28) && kept(day - after, m, k, at)
                }
            };
            if hit && HEAD + n < MONTH {
                out[HEAD + n] = (d + 1) << 8 | id as i32;
                n += 1;
            }
        }
    }
    out[2] = n as i32;
    Some(out)
}

/// `void nativePatro(long epochDay, int[] out)`: out = [tithi 0..29, nakshatra 0..26, sunrise, sunset].
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativePatro(env: Env, _c: Obj, epoch_day: i64, out: Obj) {
    set_region(env, out, SET_INT_ARRAY_REGION, &patro(epoch_day));
}

/// `boolean nativePatroMonth(boolean ad, int year, int month, int[] out)`, see [`month`]. False outside the table.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativePatroMonth(env: Env, _c: Obj, ad: u8, y: i32, m: i32, out: Obj) -> u8 {
    match month(ad != 0, y, m) {
        Some(o) => {
            set_region(env, out, SET_INT_ARRAY_REGION, &o);
            1
        }
        None => 0,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 29 December 2026
    const DAY: i64 = 20816;

    #[test]
    fn longitudes_match_the_worked_examples() {
        // Meeus 47.a (12 April 1992) and 25.a (13 October 1992), both given in the sky's own time
        let m = moon(-0.077221081451);
        assert!((m - 133.162655).abs() < 0.01, "moon {m}");
        let s = sun(-0.072183436);
        assert!((s - (199.90987 - 0.00569)).abs() < 0.001, "sun {s}");
    }

    #[test]
    fn tithis_match_a_printed_patro() {
        // From 24 December 2026, where the Moon is full 21 minutes after sunrise, to 15 January 2027.
        let known = [(-5, 15), (0, 21), (1, 22), (2, 23), (3, 24), (5, 26), (7, 28), (9, 30), (10, 1), (13, 3), (15, 5), (17, 7)];
        for (d, want) in known {
            assert_eq!(patro(DAY + d)[0] + 1, want, "day {d}");
        }
    }

    #[test]
    fn sun_rises_and_sets_with_kathmandu() {
        let [_, _, up, down] = patro(DAY);
        assert!((up - (6 * 60 + 53)).abs() <= 1 && (down - (17 * 60 + 17)).abs() <= 1, "{up} {down}");
        for d in 0..366 {
            let [t, n, up, down] = patro(DAY + d);
            assert!((0..30).contains(&t) && (0..27).contains(&n));
            assert!((300..=420).contains(&up) && (1020..=1150).contains(&down), "day {d}: {up} {down}");
        }
    }

    #[test]
    fn tithis_run_on_without_a_jump() {
        let mut last = patro(DAY - 4000)[0];
        for d in -3999..8000 {
            let t = patro(DAY + d)[0];
            let step = (t - last + 30) % 30;
            assert!(step <= 2, "day {d}: {last} to {t}");
            last = t;
        }
    }

    /// Festivals of one Nepali year as (month, day, event), in the order they come.
    fn year(y: i32) -> std::vec::Vec<(i32, i32, i32)> {
        let mut v = std::vec::Vec::new();
        for m in 0..12 {
            let o = month(false, y, m).unwrap();
            for k in 0..o[2] as usize {
                v.push((m + 1, o[HEAD + k] >> 8, o[HEAD + k] & 255));
            }
        }
        v
    }

    #[test]
    fn festivals_match_two_printed_years() {
        let y82 = [
            (1, 1, 0), (1, 29, 3), (2, 15, 5), (4, 24, 10), (4, 25, 11), (4, 31, 12), (5, 10, 14), (5, 21, 17), (6, 3, 18),
            (6, 6, 19), (6, 13, 20), (6, 14, 21), (6, 15, 22), (6, 16, 23), (7, 3, 26), (7, 3, 27), (7, 6, 29), (7, 10, 30),
            (7, 19, 32), (7, 25, 33), (8, 18, 34), (9, 10, 35), (9, 15, 36), (9, 27, 37), (10, 1, 38), (10, 5, 41), (10, 9, 42),
            (10, 16, 40), (11, 3, 44), (11, 6, 46), (11, 7, 43), (11, 18, 47), (11, 19, 48), (11, 24, 45), (12, 4, 49),
            (12, 12, 51), (12, 13, 52),
        ];
        let y83 = [
            (1, 1, 0), (1, 18, 3), (2, 15, 5), (5, 12, 10), (5, 13, 11), (5, 19, 12), (5, 29, 14), (5, 29, 16), (6, 3, 18),
            (6, 9, 17), (6, 25, 19), (6, 31, 20), (7, 1, 21), (7, 3, 22), (7, 4, 23), (7, 22, 26), (7, 22, 27), (7, 24, 28),
            (7, 25, 29), (7, 29, 30), (8, 8, 32), (9, 9, 34), (9, 10, 35), (10, 24, 41), (10, 28, 42), (11, 22, 44),
            (11, 25, 46), (12, 7, 47), (12, 8, 48), (12, 23, 49),
        ];
        for (y, want) in [(2082, &y82[..]), (2083, &y83[..])] {
            let got = year(y);
            for w in want {
                let ours: std::vec::Vec<_> = got.iter().filter(|g| g.2 == w.2).collect();
                assert!(got.contains(w), "{y}: event {} is on {}/{}, ours {ours:?}", w.2, w.0, w.1);
            }
        }
    }

    #[test]
    fn every_festival_comes_once_a_year() {
        // A lunar one moves by up to a month and so can miss a Nepali year, or come twice in one.
        for y in 2080..2100 {
            let got = year(y);
            for (id, e) in EVENTS.iter().enumerate() {
                let n = got.iter().filter(|g| g.2 == id as i32).count();
                match e {
                    Moon(m, ..) if *m == 0 || *m == 11 => assert!(n <= 2, "{y} {id}: {n}"),
                    _ => assert_eq!(n, 1, "{y} {id}"),
                }
            }
        }
        assert!(month(false, 2100, 0).is_none() && month(false, 2079, 11).is_none());
    }

    /// Every (day since 1970, event) in a range of years of one calendar.
    fn days(ad: bool, years: core::ops::Range<i32>) -> std::vec::Vec<(i32, i32)> {
        let mut v = std::vec::Vec::new();
        for i in years.start * 12..years.end * 12 {
            let o = month(ad, i / 12, i % 12).unwrap();
            v.extend((0..o[2] as usize).map(|k| (o[0] + (o[HEAD + k] >> 8) - 1, o[HEAD + k] & 255)));
        }
        v
    }

    #[test]
    fn both_calendars_keep_the_same_festivals() {
        // The Nepali table runs from April 2023 to April 2043: neither calendar may have one the other lacks.
        assert_eq!(days(true, 2023..2044), days(false, 2080..2100));
    }

    #[test]
    fn gregorian_months_follow_each_other() {
        let mut next = days_from_civil(2000, 1, 1) as i32;
        for i in 2000 * 12..2100 * 12 {
            let o = month(true, i / 12, i % 12).unwrap();
            assert_eq!(o[0], next, "{}/{}", i / 12, i % 12 + 1);
            next += o[1];
        }
        assert_eq!(next as i64, days_from_civil(2100, 1, 1));
        assert_eq!(month(true, 2028, 1).unwrap()[1], 29);
        assert!(month(true, 1999, 11).is_none() && month(true, 2100, 0).is_none() && month(true, 2026, 12).is_none());
        // Christmas 2026, and nothing where the Nepali date is not known
        assert!(days(true, 2026..2027).contains(&(DAY as i32 - 4, 35)));
        assert!(days(true, 2010..2011).is_empty());
    }
}
