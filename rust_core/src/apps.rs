//! Pure logic of the bundled apps: keypad (T9) matching for Phone, full-text search and
//! word counts for Notes, stopwatch / timer / alarm arithmetic for Clock.

use crate::home::{alnum, delete_local, elem, lower, Str};
use crate::sys::*;
use core::ffi::c_void;

// ───────────────────────────── ranking ─────────────────────────────

/// Collects (index, score, extra) for every index with a positive score and returns them best
/// first (stable on index). `pairs` appends `extra` after each index in the Java array.
struct Ranked {
    score: *mut i32,
    idx: *mut i32,
    extra: *mut i32,
    n: usize,
}

impl Ranked {
    unsafe fn new(cap: usize) -> Option<Ranked> {
        let bytes = cap.max(1) * 4;
        let r = Ranked {
            score: malloc(bytes) as *mut i32,
            idx: malloc(bytes) as *mut i32,
            extra: malloc(bytes) as *mut i32,
            n: 0,
        };
        if r.score.is_null() || r.idx.is_null() || r.extra.is_null() {
            r.free();
            return None;
        }
        Some(r)
    }

    unsafe fn push(&mut self, i: i32, s: i32, x: i32) {
        let mut j = self.n;
        while j > 0 && *self.score.add(j - 1) < s {
            *self.score.add(j) = *self.score.add(j - 1);
            *self.idx.add(j) = *self.idx.add(j - 1);
            *self.extra.add(j) = *self.extra.add(j - 1);
            j -= 1;
        }
        *self.score.add(j) = s;
        *self.idx.add(j) = i;
        *self.extra.add(j) = x;
        self.n += 1;
    }

    unsafe fn free(&self) {
        free(self.score as *mut c_void);
        free(self.idx as *mut c_void);
        free(self.extra as *mut c_void);
    }

    unsafe fn finish(self, env: Env, pairs: bool) -> Obj {
        if pairs {
            // Interleave in place into `score`, which is no longer needed.
            let out = malloc(self.n.max(1) * 8) as *mut i32;
            if out.is_null() {
                self.free();
                return new_array::<i32>(env, NEW_INT_ARRAY, SET_INT_ARRAY_REGION, &[]);
            }
            for k in 0..self.n {
                *out.add(k * 2) = *self.idx.add(k);
                *out.add(k * 2 + 1) = *self.extra.add(k);
            }
            let a = new_array(env, NEW_INT_ARRAY, SET_INT_ARRAY_REGION, core::slice::from_raw_parts(out, self.n * 2));
            free(out as *mut c_void);
            self.free();
            return a;
        }
        let a = new_array(env, NEW_INT_ARRAY, SET_INT_ARRAY_REGION, core::slice::from_raw_parts(self.idx, self.n));
        self.free();
        a
    }
}

// ───────────────────────────── Phone: T9 ─────────────────────────────

/// The keypad digit a (lower-cased) character sits on, or 0.
fn key_of(c: u16) -> u8 {
    match c {
        0x30..=0x39 => c as u8,
        0x61..=0x63 => b'2',
        0x64..=0x66 => b'3',
        0x67..=0x69 => b'4',
        0x6A..=0x6C => b'5',
        0x6D..=0x6F => b'6',
        0x70..=0x73 => b'7',
        0x74..=0x76 => b'8',
        0x77..=0x7A => b'9',
        // Latin-1 letters with accents fold onto their base letter's key.
        0xE0..=0xE5 | 0xE7 => b'2',
        0xE8..=0xEB => b'3',
        0xEC..=0xEF => b'4',
        0xF1..=0xF6 => b'6',
        0xF9..=0xFC => b'8',
        _ => 0,
    }
}

/// How well a contact matches what was typed on the keypad. 0 = no match; higher is better.
/// `name` is lower-cased, `number` is as stored, `q` is the typed digits.
pub(crate) fn t9_score(name: &[u16], number: &[u16], q: &[u8]) -> i32 {
    let mut qd = [0u8; 32];
    let mut qn = 0;
    for c in q {
        if c.is_ascii_digit() && qn < qd.len() {
            qd[qn] = *c;
            qn += 1;
        }
    }
    if qn == 0 {
        return 0;
    }
    let qd = &qd[..qn];
    let mut best = 0;

    // The number itself: from its first digit, or anywhere (country code / trunk zero skipped).
    let mut nd = [0u8; 32];
    let mut nn = 0;
    for c in number {
        if (0x30..=0x39).contains(c) && nn < nd.len() {
            nd[nn] = *c as u8;
            nn += 1;
        }
    }
    if nn >= qn {
        for at in 0..=(nn - qn) {
            if nd[at..at + qn] == *qd {
                best = if at == 0 { 9000 - nn as i32 } else { 6000 - at as i32 * 40 };
                break;
            }
        }
    }

    // The name spelt on the keys.
    let mut keys = [0u8; 64]; // 0 marks a word break
    let mut kn = 0;
    for c in name {
        if kn == keys.len() {
            break;
        }
        let k = key_of(*c);
        if k != 0 {
            keys[kn] = k;
            kn += 1;
        } else if kn > 0 && keys[kn - 1] != 0 {
            keys[kn] = 0;
            kn += 1;
        }
    }
    let keys = &keys[..kn];
    let mut word = 0;
    let mut initials = [0u8; 16];
    let mut ini = 0;
    let mut i = 0;
    while i < kn {
        if keys[i] == 0 {
            i += 1;
            continue;
        }
        if ini < initials.len() {
            initials[ini] = keys[i];
            ini += 1;
        }
        // Prefix starting at this word, running on into the following words.
        let (mut a, mut b) = (i, 0);
        while a < kn && b < qn {
            if keys[a] == 0 {
                a += 1;
                continue;
            }
            if keys[a] != qd[b] {
                break;
            }
            a += 1;
            b += 1;
        }
        if b == qn {
            best = best.max(8000 - word * 150 - kn as i32);
        }
        while i < kn && keys[i] != 0 {
            i += 1;
        }
        word += 1;
    }
    if qn >= 2 && ini >= qn && initials[..qn] == *qd {
        best = best.max(7400 - kn as i32);
    }
    if best == 0 && qn >= 3 {
        // Anywhere inside a word.
        let mut at = 0;
        while at + qn <= kn {
            if keys[at..at + qn] == *qd {
                best = 2500 - at as i32 * 10;
                break;
            }
            at += 1;
        }
    }
    best
}

/// `int[] nativeT9(String[] names, String[] numbers, String digits)`: indices, best first.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeT9(env: Env, _c: Obj, names: Obj, numbers: Obj, digits: Obj) -> Obj {
    let q = Str::from(env, digits);
    let mut qb = [0u8; 32];
    let mut qn = 0;
    for c in q.s() {
        if *c < 128 && qn < qb.len() {
            qb[qn] = *c as u8;
            qn += 1;
        }
    }
    let n = alen(env, names);
    let mut r = match Ranked::new(n) {
        Some(r) => r,
        None => return new_array::<i32>(env, NEW_INT_ARRAY, SET_INT_ARRAY_REGION, &[]),
    };
    for i in 0..n {
        let (jn, jp) = (elem(env, names, i as i32), elem(env, numbers, i as i32));
        let (a, b) = (Str::from(env, jn), Str::from(env, jp));
        delete_local(env, jn);
        delete_local(env, jp);
        let s = t9_score(a.s(), b.s(), &qb[..qn]);
        if s > 0 {
            r.push(i as i32, s, 0);
        }
    }
    r.finish(env, false)
}

// ───────────────────────────── Notes: search ─────────────────────────────

fn find_ci(hay: &[u16], needle: &[u16]) -> Option<usize> {
    let n = needle.len();
    if n == 0 {
        return Some(0);
    }
    if n > hay.len() {
        return None;
    }
    let first = needle[0];
    let mut i = 0;
    while i + n <= hay.len() {
        if lower(hay[i]) == first {
            let mut k = 1;
            while k < n && lower(hay[i + k]) == needle[k] {
                k += 1;
            }
            if k == n {
                return Some(i);
            }
        }
        i += 1;
    }
    None
}

#[inline]
fn word_start(hay: &[u16], at: usize) -> bool {
    at == 0 || !alnum(lower(hay[at - 1]))
}

/// Scores one note against a lower-cased query. Every space-separated term has to occur in the
/// title or the body. Returns (score, offset of the first body hit or -1); score 0 = no match.
pub(crate) fn note_score(title: &[u16], body: &[u16], q: &[u16]) -> (i32, i32) {
    let mut score = 0;
    let mut first = -1i32;
    let mut terms = 0;
    for term in q.split(|c| *c == 0x20) {
        if term.is_empty() {
            continue;
        }
        terms += 1;
        let mut s = 0;
        if let Some(at) = find_ci(title, term) {
            s = if at == 0 { 400 } else if word_start(title, at) { 300 } else { 200 };
        }
        if let Some(at) = find_ci(body, term) {
            s += if word_start(body, at) { 120 } else { 80 };
            if first < 0 {
                first = at as i32;
            }
        }
        if s == 0 {
            return (0, -1);
        }
        score += s;
    }
    if terms == 0 {
        return (1, -1);
    }
    if terms > 1 {
        // The words in order, as typed, beat the same words scattered about.
        if find_ci(title, q).is_some() {
            score += 500;
        }
        if let Some(at) = find_ci(body, q) {
            score += 150;
            first = at as i32;
        }
    }
    (score, first)
}

pub(crate) struct Chars {
    env: Env,
    s: Obj,
    p: *const u16,
    n: usize,
}

impl Chars {
    pub(crate) unsafe fn get(env: Env, s: Obj) -> Chars {
        if s.is_null() {
            return Chars { env, s, p: core::ptr::null(), n: 0 };
        }
        let len: unsafe extern "C" fn(Env, Obj) -> i32 = vt(env, GET_STRING_LENGTH);
        let chars: unsafe extern "C" fn(Env, Obj, *mut u8) -> *const u16 = vt(env, GET_STRING_CHARS);
        let p = chars(env, s, core::ptr::null_mut());
        Chars { env, s, p, n: if p.is_null() { 0 } else { len(env, s).max(0) as usize } }
    }

    pub(crate) unsafe fn s(&self) -> &[u16] {
        if self.n == 0 { &[] } else { core::slice::from_raw_parts(self.p, self.n) }
    }

    /// Unpins the characters; the Java reference itself stays valid.
    pub(crate) unsafe fn release(&self) {
        if !self.p.is_null() {
            let rel: unsafe extern "C" fn(Env, Obj, *const u16) = vt(self.env, RELEASE_STRING_CHARS);
            rel(self.env, self.s, self.p);
        }
    }

    /// For an array element: unpin and drop the local reference, so a long loop cannot
    /// overflow the local reference table.
    pub(crate) unsafe fn done(self) {
        self.release();
        delete_local(self.env, self.s);
    }
}

fn trimmed(mut s: &[u16]) -> &[u16] {
    while let [0x20, rest @ ..] = s {
        s = rest;
    }
    while let [rest @ .., 0x20] = s {
        s = rest;
    }
    s
}

/// `int[] nativeSearchNotes(String[] titles, String[] bodies, String query)`
/// Pairs of (note index, offset of the first hit in its body or -1), best match first.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeSearchNotes(env: Env, _c: Obj, titles: Obj, bodies: Obj, query: Obj) -> Obj {
    let q = Str::from(env, query);
    let qs = trimmed(q.s());
    let n = alen(env, titles);
    let mut r = match Ranked::new(n) {
        Some(r) => r,
        None => return new_array::<i32>(env, NEW_INT_ARRAY, SET_INT_ARRAY_REGION, &[]),
    };
    for i in 0..n {
        let t = Chars::get(env, elem(env, titles, i as i32));
        let b = Chars::get(env, elem(env, bodies, i as i32));
        let (s, at) = note_score(t.s(), b.s(), qs);
        t.done();
        b.done();
        if s > 0 {
            r.push(i as i32, s, at);
        }
    }
    r.finish(env, true)
}

/// (words, characters without line breaks, lines) of a note. Checklist boxes are not words.
pub(crate) fn text_stats(s: &[u16]) -> (i32, i32, i32) {
    let (mut words, mut chars, mut lines) = (0, 0, if s.is_empty() { 0 } else { 1 });
    let mut inside = false;
    for c in s {
        let c = *c;
        let space = matches!(c, 0x20 | 0x09 | 0x0A | 0x0D | 0xA0 | 0x2610 | 0x2611);
        if c == 0x0A {
            lines += 1;
        }
        if !matches!(c, 0x0A | 0x0D | 0x2610 | 0x2611) && !(0xDC00..=0xDFFF).contains(&c) {
            chars += 1; // a surrogate pair counts once
        }
        if space {
            inside = false;
        } else if !inside {
            inside = true;
            words += 1;
        }
    }
    (words, chars, lines)
}

/// `void nativeTextStats(String text, int[] out)`: out = {words, characters, lines}.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeTextStats(env: Env, _c: Obj, text: Obj, out: Obj) {
    let t = Chars::get(env, text);
    let (w, c, l) = text_stats(t.s());
    t.release();
    set_region(env, out, SET_INT_ARRAY_REGION, &[w, c, l]);
}

// ───────────────────────────── Clock ─────────────────────────────

pub(crate) const FMT_STOPWATCH: i32 = 0;
pub(crate) const FMT_COUNTDOWN: i32 = 1;
#[allow(dead_code)]
pub(crate) const FMT_CALL: i32 = 2;
pub(crate) const FMT_TENTHS: i32 = 3;

/// Writes a duration given in nanoseconds; returns the length.
///   0 stopwatch  `MM:SS.cc`, `H:MM:SS.cc` past the hour (truncated, never rounded up)
///   1 countdown  `M:SS` / `H:MM:SS`, rounded up so it reads 0:01 until it really is over
///   2 call       `MM:SS` / `H:MM:SS`
///   3 compact    `M:SS.d` / `H:MM:SS` (Dynamic Island stopwatch)
pub(crate) fn fmt_elapsed(ns: i64, mode: i32, out: &mut [u16]) -> usize {
    let ns = if ns < 0 { 0 } else { ns };
    let mut n = 0usize;
    let mut put = |c: u8| {
        if n < out.len() {
            out[n] = c as u16;
            n += 1;
        }
    };
    let secs = if mode == FMT_COUNTDOWN { (ns + 999_999_999) / 1_000_000_000 } else { ns / 1_000_000_000 };
    let (h, m, s) = (secs / 3600, (secs / 60) % 60, secs % 60);
    let two = |put: &mut dyn FnMut(u8), v: i64| {
        put(b'0' + (v / 10 % 10) as u8);
        put(b'0' + (v % 10) as u8);
    };
    if h > 0 {
        let mut t = [0u8; 8];
        let mut k = 0;
        let mut a = h;
        while a > 0 && k < t.len() {
            t[k] = b'0' + (a % 10) as u8;
            a /= 10;
            k += 1;
        }
        while k > 0 {
            k -= 1;
            put(t[k]);
        }
        put(b':');
        two(&mut put, m);
    } else if mode == FMT_COUNTDOWN || mode == FMT_TENTHS {
        if m >= 10 {
            put(b'0' + (m / 10) as u8);
        }
        put(b'0' + (m % 10) as u8);
    } else {
        two(&mut put, m);
    }
    put(b':');
    two(&mut put, s);
    if mode == FMT_STOPWATCH {
        put(b'.');
        two(&mut put, (ns / 10_000_000) % 100);
    } else if mode == FMT_TENTHS && h == 0 {
        put(b'.');
        put(b'0' + ((ns / 100_000_000) % 10) as u8);
    }
    n
}

/// `int nativeFmtTime(long nanos, int mode, char[] out)`: allocation-free, for per-frame use.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeFmtTime(env: Env, _c: Obj, ns: i64, mode: i32, out: Obj) -> i32 {
    let mut buf = [0u16; 24];
    let n = fmt_elapsed(ns, mode, &mut buf).min(alen(env, out));
    set_region(env, out, SET_CHAR_ARRAY_REGION, &buf[..n]);
    n as i32
}

/// Fastest and slowest lap (green and red in the list), or None while there is nothing to
/// compare: fewer than two laps, or all equal.
pub(crate) fn lap_extremes(laps: &[i64]) -> Option<(usize, usize)> {
    if laps.len() < 2 {
        return None;
    }
    let (mut lo, mut hi) = (0, 0);
    for i in 1..laps.len() {
        if laps[i] < laps[lo] {
            lo = i;
        }
        if laps[i] > laps[hi] {
            hi = i;
        }
    }
    if laps[lo] == laps[hi] { None } else { Some((lo, hi)) }
}

/// `int nativeLapStats(long[] laps, int n)`: best | worst << 16, or -1.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeLapStats(env: Env, _c: Obj, laps: Obj, n: i32) -> i32 {
    let n = (n.max(0) as usize).min(alen(env, laps));
    if n == 0 {
        return -1;
    }
    let buf = malloc(n * 8) as *mut i64;
    if buf.is_null() {
        return -1;
    }
    let s = core::slice::from_raw_parts_mut(buf, n);
    get_region(env, laps, GET_LONG_ARRAY_REGION, s);
    let r = match lap_extremes(s) {
        Some((lo, hi)) => (lo | (hi << 16)) as i32,
        None => -1,
    };
    free(buf as *mut c_void);
    r
}

/// Days from today until an alarm set for `alarm_min` (minutes after midnight) next rings.
/// `dow` is today, 0 = Sunday; bit d of `mask` repeats it on day d; mask 0 rings once.
pub(crate) fn next_alarm_days(dow: i32, now_min: i32, alarm_min: i32, mask: i32) -> i32 {
    let later_today = alarm_min > now_min;
    let mask = mask & 0x7F;
    if mask == 0 {
        return if later_today { 0 } else { 1 };
    }
    for d in 0..8 {
        if mask & (1 << ((dow + d).rem_euclid(7))) != 0 && (d > 0 || later_today) {
            return d;
        }
    }
    7
}

/// `int nativeNextAlarm(int dow, int nowMin, int alarmMin, int mask)`
#[no_mangle]
pub extern "C" fn Java_com_f22_iosshell_Core_nativeNextAlarm(_env: Env, _c: Obj, dow: i32, now: i32, alarm: i32, mask: i32) -> i32 {
    next_alarm_days(dow, now, alarm, mask)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn u(s: &str) -> Vec<u16> {
        s.to_lowercase().encode_utf16().collect()
    }

    fn raw(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }

    fn t9(name: &str, number: &str, q: &str) -> i32 {
        t9_score(&u(name), &raw(number), q.as_bytes())
    }

    #[test]
    fn t9_matches_names_numbers_and_initials() {
        assert!(t9("Kusal Lamsal", "9800000000", "58725") > 0); // KUSAL
        assert!(t9("Kusal Lamsal", "9800000000", "526") > 0); // LAM, second word
        assert!(t9("Kusal Lamsal", "9800000000", "55") > 0); // initials K L
        assert!(t9("Kusal Lamsal", "9800000000", "5872552") > 0); // runs on across the space
        assert!(t9("Kusal Lamsal", "9800000000", "980") > 0);
        assert_eq!(t9("Kusal Lamsal", "9800000000", "777"), 0);
        assert_eq!(t9("Kusal", "123", ""), 0);
        assert_eq!(t9("Kusal", "123", "*#"), 0);
    }

    #[test]
    fn t9_ranks_number_prefix_over_name_over_infix() {
        let prefix = t9("Zed", "98123 45678", "981");
        let name = t9("Wu1", "5550000", "98"); // W=9 U=8
        let inner = t9("Zed", "+977 98123 45678", "981");
        assert!(prefix > name && name > inner && inner > 0, "{prefix} {name} {inner}");
        // First word beats a later word.
        assert!(t9("Sam Roy", "1", "726") > t9("Roy Sam", "1", "726"));
        // Formatting in the stored number is ignored.
        assert!(t9("", "(981) 234-5678", "9812345") > 0);
    }

    #[test]
    fn notes_search_needs_every_term() {
        let s = |t: &str, b: &str, q: &str| note_score(&raw(t), &raw(b), &u(q));
        assert!(s("Shopping list", "Milk\nEggs", "milk").0 > 0);
        assert_eq!(s("Shopping list", "Milk\nEggs", "milk").1, 0);
        assert_eq!(s("Shopping list", "Buy Milk", "MILK").1, 4);
        assert_eq!(s("Shopping list", "Milk\nEggs", "milk bread").0, 0);
        assert!(s("Shopping list", "Milk\nEggs", "eggs shop").0 > 0);
        assert_eq!(s("Shopping", "", "").0, 1);
        assert_eq!(s("Shopping", "", "   ").0, 1);
    }

    #[test]
    fn notes_search_ranks_title_and_phrases_first() {
        let s = |t: &str, b: &str, q: &str| note_score(&raw(t), &raw(b), &u(q)).0;
        assert!(s("Milk run", "", "milk") > s("Buy milk", "", "milk"));
        assert!(s("Buy milk", "", "milk") > s("Buttermilk", "", "milk"));
        assert!(s("Buttermilk", "", "milk") > s("Recipe", "add milk", "milk"));
        assert!(s("x", "call the bank today", "the bank") > s("x", "bank on the corner", "the bank"));
    }

    #[test]
    fn word_and_character_counts() {
        assert_eq!(text_stats(&raw("")), (0, 0, 0));
        assert_eq!(text_stats(&raw("Hello world")), (2, 11, 1));
        assert_eq!(text_stats(&raw("  one\ttwo\n\nthree ")), (3, 15, 3));
        assert_eq!(text_stats(&raw("\u{2610} Milk\n\u{2611} Eggs")), (2, 10, 2));
        assert_eq!(text_stats(&raw("a\u{1F600}b")), (1, 3, 1));
    }

    fn fmt(ns: i64, mode: i32) -> String {
        let mut b = [0u16; 24];
        let n = fmt_elapsed(ns, mode, &mut b);
        String::from_utf16(&b[..n]).unwrap()
    }

    const S: i64 = 1_000_000_000;

    #[test]
    fn stopwatch_format_truncates() {
        assert_eq!(fmt(0, FMT_STOPWATCH), "00:00.00");
        assert_eq!(fmt(1_239_999_999, FMT_STOPWATCH), "00:01.23");
        assert_eq!(fmt(59 * S + 999_999_999, FMT_STOPWATCH), "00:59.99");
        assert_eq!(fmt(75 * S + 50_000_000, FMT_STOPWATCH), "01:15.05");
        assert_eq!(fmt(3600 * S, FMT_STOPWATCH), "1:00:00.00");
        assert_eq!(fmt(-5, FMT_STOPWATCH), "00:00.00");
        assert_eq!(fmt(65 * S + 480_000_000, FMT_TENTHS), "1:05.4");
        assert_eq!(fmt(3700 * S, FMT_TENTHS), "1:01:40");
    }

    #[test]
    fn countdown_rounds_up_and_calls_round_down() {
        assert_eq!(fmt(1, FMT_COUNTDOWN), "0:01");
        assert_eq!(fmt(0, FMT_COUNTDOWN), "0:00");
        assert_eq!(fmt(299 * S + 1, FMT_COUNTDOWN), "5:00");
        assert_eq!(fmt(600 * S, FMT_COUNTDOWN), "10:00");
        assert_eq!(fmt(3661 * S, FMT_COUNTDOWN), "1:01:01");
        assert_eq!(fmt(59 * S + 999_999_999, FMT_CALL), "00:59");
        assert_eq!(fmt(125 * S, FMT_CALL), "02:05");
        assert_eq!(fmt(36_000 * S, FMT_CALL), "10:00:00");
    }

    #[test]
    fn lap_extremes_need_a_difference() {
        assert_eq!(lap_extremes(&[]), None);
        assert_eq!(lap_extremes(&[5]), None);
        assert_eq!(lap_extremes(&[5, 5, 5]), None);
        assert_eq!(lap_extremes(&[5, 3, 9, 4]), Some((1, 2)));
        assert_eq!(lap_extremes(&[3, 3, 9, 9]), Some((0, 2)));
    }

    #[test]
    fn next_alarm_day() {
        // One-shot: today if still ahead, otherwise tomorrow.
        assert_eq!(next_alarm_days(2, 600, 601, 0), 0);
        assert_eq!(next_alarm_days(2, 600, 600, 0), 1);
        // Weekdays (Mon..Fri = bits 1..5): Friday evening -> Monday.
        let weekdays = 0b0111110;
        assert_eq!(next_alarm_days(5, 20 * 60, 7 * 60, weekdays), 3);
        assert_eq!(next_alarm_days(5, 6 * 60, 7 * 60, weekdays), 0);
        assert_eq!(next_alarm_days(6, 6 * 60, 7 * 60, weekdays), 2);
        // Only today's weekday, already past: a week from now.
        assert_eq!(next_alarm_days(3, 800, 700, 1 << 3), 7);
        assert_eq!(next_alarm_days(0, 800, 700, 0x7F), 1);
    }
}
