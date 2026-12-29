//! Home screen: Spotlight's fuzzy search, App Library categories, the icon squircle and the
//! wallpaper frost.

use crate::sys::*;
use core::ffi::c_void;

pub(crate) unsafe fn elem(env: Env, a: Obj, i: i32) -> Obj {
    let g: unsafe extern "C" fn(Env, Obj, i32) -> Obj = vt(env, GET_OBJECT_ARRAY_ELEMENT);
    g(env, a, i)
}

pub(crate) unsafe fn delete_local(env: Env, o: Obj) {
    if !o.is_null() {
        let g: unsafe extern "C" fn(Env, Obj) = vt(env, DELETE_LOCAL_REF);
        g(env, o)
    }
}

pub(crate) const MAX_STR: usize = 96;

/// A Java string copied into a fixed stack buffer as lower-cased UTF-16.
pub(crate) struct Str {
    pub(crate) buf: [u16; MAX_STR],
    pub(crate) len: usize,
}

impl Str {
    pub(crate) unsafe fn from(env: Env, s: Obj) -> Str {
        let mut out = Str { buf: [0; MAX_STR], len: 0 };
        if s.is_null() {
            return out;
        }
        let get_len: unsafe extern "C" fn(Env, Obj) -> i32 = vt(env, GET_STRING_LENGTH);
        let get_reg: unsafe extern "C" fn(Env, Obj, i32, i32, *mut u16) =
            vt(env, GET_STRING_REGION);
        let n = get_len(env, s);
        let n = if n < 0 { 0 } else if n as usize > MAX_STR { MAX_STR } else { n as usize };
        if n > 0 {
            get_reg(env, s, 0, n as i32, out.buf.as_mut_ptr());
        }
        out.len = n;
        for c in out.buf[..n].iter_mut() {
            *c = lower(*c);
        }
        out
    }

    #[inline]
    pub(crate) fn s(&self) -> &[u16] {
        &self.buf[..self.len]
    }
}

/// ASCII + Latin-1 + basic Cyrillic/Greek case folding — enough for app labels.
#[inline]
pub(crate) fn lower(c: u16) -> u16 {
    match c {
        0x41..=0x5A => c + 32,
        0xC0..=0xDE if c != 0xD7 => c + 32,
        0x391..=0x3A9 => c + 32,
        0x410..=0x42F => c + 32,
        _ => c,
    }
}

#[inline]
pub(crate) fn alnum(c: u16) -> bool {
    matches!(c, 0x30..=0x39 | 0x61..=0x7A) || c >= 0xC0
}

pub(crate) fn find(hay: &[u16], needle: &[u16]) -> Option<usize> {
    if needle.is_empty() {
        return Some(0);
    }
    if needle.len() > hay.len() {
        return None;
    }
    let last = hay.len() - needle.len();
    let mut i = 0;
    while i <= last {
        if hay[i..i + needle.len()] == *needle {
            return Some(i);
        }
        i += 1;
    }
    None
}

fn has(hay: &[u16], needle: &[u8]) -> bool {
    let n = needle.len();
    if n == 0 || n > hay.len() {
        return false;
    }
    let mut i = 0;
    while i + n <= hay.len() {
        let mut k = 0;
        while k < n && hay[i + k] == needle[k] as u16 {
            k += 1;
        }
        if k == n {
            return true;
        }
        i += 1;
    }
    false
}

/// Spotlight scorer. Higher = better, 0 = no match. Inputs are already lower-cased.
pub(crate) fn fuzzy_score(l: &[u16], p: &[u16], q: &[u16]) -> i32 {
    if q.is_empty() {
        return 1;
    }
    let llen = l.len() as i32;

    // 1. Prefix of the label.
    if l.len() >= q.len() && l[..q.len()] == *q {
        return 10000 - llen.min(500);
    }
    // 2. Substring of the label; a word start beats mid-word.
    if let Some(pos) = find(l, q) {
        let base = if pos == 0 || !alnum(l[pos - 1]) { 6000 } else { 3500 };
        return base - (pos as i32) * 20 - llen.min(200);
    }
    // 3. Ordered subsequence ("ytm" -> "YouTube Music").
    let mut qi = 0;
    let mut score = 0;
    let mut prev = false;
    for i in 0..l.len() {
        if qi < q.len() && l[i] == q[qi] {
            score += 120;
            if prev {
                score += 180;
            }
            if i == 0 || !alnum(l[i - 1]) {
                score += 250;
            }
            qi += 1;
            prev = true;
        } else {
            prev = false;
        }
    }
    if qi == q.len() {
        return 1000 + score - llen.min(200);
    }
    // 4. Package name.
    if find(p, q).is_some() {
        return 400;
    }
    0
}

/// `int[] nativeSearchApps(String[] labels, String[] pkgs, String query)`
/// Indices of matching apps, best match first.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeSearchApps(
    env: Env,
    _cls: Obj,
    labels: Obj,
    pkgs: Obj,
    query: Obj,
) -> Obj {
    let q = Str::from(env, query);
    // Trim surrounding spaces from the query.
    let mut qs = q.s();
    while let [0x20, rest @ ..] = qs {
        qs = rest;
    }
    while let [rest @ .., 0x20] = qs {
        qs = rest;
    }

    let none = |env: Env| new_array::<i32>(env, NEW_INT_ARRAY, SET_INT_ARRAY_REGION, &[]);
    let n = alen(env, labels);
    if n == 0 {
        return none(env);
    }
    let scores = malloc(n * 4) as *mut i32;
    let idx = malloc(n * 4) as *mut i32;
    if scores.is_null() || idx.is_null() {
        free(scores as *mut c_void);
        free(idx as *mut c_void);
        return none(env);
    }

    let mut m = 0usize;
    for i in 0..n {
        let jl = elem(env, labels, i as i32);
        let jp = elem(env, pkgs, i as i32);
        let l = Str::from(env, jl);
        let p = Str::from(env, jp);
        delete_local(env, jl);
        delete_local(env, jp);
        let s = fuzzy_score(l.s(), p.s(), qs);
        if s > 0 {
            // Insertion sort: descending score, stable on index.
            let mut j = m;
            while j > 0 && *scores.add(j - 1) < s {
                *scores.add(j) = *scores.add(j - 1);
                *idx.add(j) = *idx.add(j - 1);
                j -= 1;
            }
            *scores.add(j) = s;
            *idx.add(j) = i as i32;
            m += 1;
        }
    }

    let arr = new_array(env, NEW_INT_ARRAY, SET_INT_ARRAY_REGION, core::slice::from_raw_parts(idx, m));
    free(scores as *mut c_void);
    free(idx as *mut c_void);
    arr
}

/// `float[] nativeSquirclePoints(float size, int segments)`
/// The app-icon outline: a superellipse with n = 4.6 as [x0,y0,x1,y1,...] in a
/// `size` x `size` box.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeSquirclePoints(
    env: Env,
    _cls: Obj,
    size: f32,
    segments: i32,
) -> Obj {
    let seg = segments.clamp(16, 256) as usize;
    let mut pts = [0f32; 512];
    let half = size * 0.5;
    for i in 0..seg {
        let (x, y) = superellipse((i as f32) * core::f32::consts::TAU / (seg as f32), 2.0 / 4.6);
        pts[i * 2] = half + half * x;
        pts[i * 2 + 1] = half + half * y;
    }
    new_array(env, NEW_FLOAT_ARRAY, SET_FLOAT_ARRAY_REGION, &pts[..seg * 2])
}

/// `void nativeBlur(int[] argb, int w, int h, int radius, float saturation)`
///
/// In-place frosted-glass filter for the wallpaper backdrop: the shared three-pass box blur
/// followed by a saturation boost, the way UIKit materials do it.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeBlur(
    env: Env,
    _cls: Obj,
    pixels: Obj,
    w: i32,
    h: i32,
    radius: i32,
    saturation: f32,
) {
    if w <= 0 || h <= 0 || alen(env, pixels) < (w as usize) * (h as usize) {
        return;
    }
    let n = (w as usize) * (h as usize);
    let tmp = malloc(n * 4) as *mut u32;
    if tmp.is_null() {
        return;
    }
    let p: *mut u32 = pin(env, pixels);
    if p.is_null() {
        free(tmp as *mut c_void);
        return;
    }
    let px = core::slice::from_raw_parts_mut(p, n);
    blur3(px, core::slice::from_raw_parts_mut(tmp, n), w as usize, h as usize, radius.clamp(1, 64) as usize);
    let sat = (saturation * 256.0) as i32;
    if sat != 256 {
        for c in px.iter_mut() {
            let (r, g, b) = (((*c >> 16) & 255) as i32, ((*c >> 8) & 255) as i32, (*c & 255) as i32);
            let y = (r * 54 + g * 183 + b * 19) >> 8;
            let m = |v: i32| (y + (((v - y) * sat) >> 8)).clamp(0, 255) as u32;
            *c = 0xFF00_0000 | (m(r) << 16) | (m(g) << 8) | m(b);
        }
    }
    unpin(env, pixels, p);
    free(tmp as *mut c_void);
}

const SOCIAL: &[&[u8]] = &[
    b"whatsapp", b"orca", b"messenger", b"securesms", b"signal", b"telegram", b"musically",
    b"tiktok", b"instagram", b"facebook", b"twitter", b"discord", b"messaging", b"dialer",
    b"contacts", b"phone", b"snapchat", b"viber", b"linkedin", b"reddit", b"threads", b"imo",
    b"skype", b"meet", b"zoom", b"duo", b"social",
];
const FINANCE: &[&[u8]] = &[
    b"bank", b"esewa", b"khalti", b"f1soft", b"wallet", b"finance", b"money", b"fonepay",
    b"imepay", b"paypal", b"banking", b"invest", b"stock", b"trading", b"crypto", b"binance",
    b"samsungpay", b"spay", b".pay", b"payment", b"connectips",
];
const ENTERTAINMENT: &[&[u8]] = &[
    b"youtube", b"music", b"spotify", b"netflix", b"netmirror", b"video", b"gallery", b"photos",
    b"camera", b"chess", b"game", b"midtown", b"player", b"radio", b"podcast", b"twitch",
    b"prime", b"hotstar", b"vlc", b"tv", b"movie", b"anime", b"pubg", b"freefire", b"ludo",
];
const UTILITIES: &[&[u8]] = &[
    b"settings", b"clock", b"calculator", b"myfiles", b"files", b"authenticator", b"scanner",
    b"keyboard", b"chrome", b"browser", b"maps", b"vending", b"play store", b"revanced",
    b"galaxy store", b"galaxystore", b"weather", b"recorder", b"compass", b"flashlight", b"vpn",
    b"terminal", b"termux", b"firefox", b"translate", b"find", b"smartthings", b"devicecare",
    b"lool", b"wearable", b"tips", b"members", b"iosshell",
];
const PRODUCTIVITY: &[&[u8]] = &[
    b"notes", b"calendar", b"gmail", b"mail", b".gm", b"bard", b"gemini", b"docs", b"drive",
    b"pasal", b"office", b"sheets", b"slides", b"keep", b"notion", b"slack", b"teams", b"todo",
    b"task", b"reminder", b"claude", b"chatgpt", b"openai", b"github", b"word", b"excel",
    b"pdf", b"outlook", b"trello", b"jira",
];

/// `int nativeAppCategory(String pkg, String label, int systemCategory)`
/// 0 Social, 1 Finance, 2 Entertainment, 3 Utilities, 4 Productivity, 5 Other.
/// Keyword tables first, then the manifest's `ApplicationInfo.category` as a tie-breaker.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeAppCategory(
    env: Env,
    _cls: Obj,
    pkg: Obj,
    label: Obj,
    sys: i32,
) -> i32 {
    let p = Str::from(env, pkg);
    let l = Str::from(env, label);
    // The bundled apps (Phone, Notes, Clock, Calculator) share the shell's package, so only
    // their label says what they are.
    let own = has(p.s(), b"iosshell");
    let tables: [&[&[u8]]; 5] = [SOCIAL, FINANCE, ENTERTAINMENT, UTILITIES, PRODUCTIVITY];
    for (cat, table) in tables.iter().enumerate() {
        for k in table.iter() {
            if (!own && has(p.s(), k)) || has(l.s(), k) {
                return cat as i32;
            }
        }
    }
    if own {
        return 3;
    }
    // ApplicationInfo.CATEGORY_*: 0 game, 1 audio, 2 video, 3 image, 4 social, 5 news,
    // 6 maps, 7 productivity, 8 accessibility.
    match sys {
        4 => 0,
        0..=3 => 2,
        5 | 7 => 4,
        6 | 8 => 3,
        _ => 5,
    }
}
