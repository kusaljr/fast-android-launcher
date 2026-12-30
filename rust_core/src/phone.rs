//! The Phone app: everything in it that moves, and what its glass stands in front of.
//!
//! The dock is a row of tabs beside a round search button. Touched, the lens under the chosen tab lifts
//! and follows the finger; searching, the row shrinks to a drop while the button pours out into a field,
//! and for a moment on the way the two are one liquid. The keypad's keys swell under the finger and light
//! their neighbours, and the digits make room for each other. Java paints what these return, with one
//! shader for the glass (Liquid.java); its shapes and their springs are all here.

use crate::sys::*;
use core::ptr;

fn lerp(a: f32, b: f32, t: f32) -> f32 {
    a + (b - a) * t
}

/// What a touch or a frame came to: bit 0 while something moves, then the event and its number.
fn tell(moving: bool, event: i32, n: i32) -> i32 {
    moving as i32 | event << 8 | n << 16
}

// ───────────────────────────── dock ─────────────────────────────

pub(crate) const TABS: usize = 3;
const DOCK_OUT: usize = 31;
/// Of the whole strip, of the glass at rest and while searching, and the room beside it (dp).
const STRIP: f32 = 90.0;
const TALL: f32 = 31.0;
const LOW: f32 = 25.0;
const SIDE: f32 = 20.0;
const GAP: f32 = 8.0;

const E_TAB: i32 = 1;
const E_SEARCH: i32 = 2;
const E_BACK: i32 = 3;
const E_TICK: i32 = 4;

#[derive(Clone, Copy, PartialEq)]
enum Hold {
    None,
    Tabs,
    Search,
    Back,
}

struct Dock {
    w: f32,
    d: f32,
    sel: i32,
    near: i32,
    lens: Sp,
    lift: Sp,
    morph: Sp,
    find: Sp,
    pull: Sp,
    hold: Hold,
    x0: f32,
    moved: bool,
}

const DOCK0: Dock = Dock {
    w: 720.0,
    d: 2.0,
    sel: 0,
    near: 0,
    lens: SP0,
    lift: SP0,
    morph: SP0,
    find: SP0,
    pull: SP0,
    hold: Hold::None,
    x0: 0.0,
    moved: false,
};

impl Dock {
    /// Left, right edge of the row of tabs, and the left edge of the search glass.
    fn edges(&self) -> (f32, f32, f32) {
        let (d, m, mc) = (self.d, self.morph.x, clampf(self.morph.x, 0.0, 1.0));
        let bump = 4.0 * mc * (1.0 - mc);
        let l = SIDE * d;
        let r = maxf(lerp(self.w - (SIDE + 2.0 * TALL + GAP) * d, (SIDE + 2.0 * LOW) * d, m), l + 2.0 * LOW * d);
        (l, r, r + GAP * d * (1.0 - 1.6 * bump))
    }

    fn tab_w(&self) -> f32 {
        let (l, r, _) = self.edges();
        (r - l - 8.0 * self.d) / TABS as f32
    }

    /// Where along the tabs a finger is: 0 is the middle of the first.
    fn along(&self, x: f32) -> f32 {
        (x - self.edges().0 - 4.0 * self.d) / self.tab_w() - 0.5
    }

    fn down(&mut self, x: f32) -> i32 {
        let (_, r, f) = self.edges();
        self.x0 = x;
        self.moved = false;
        self.hold = if self.morph.t > 0.5 {
            if x < f { Hold::Back } else { Hold::None }
        } else if x < (r + f) * 0.5 {
            Hold::Tabs
        } else {
            Hold::Search
        };
        let mut ev = 0;
        match self.hold {
            Hold::Tabs => {
                let i = clampf(self.along(x) + 0.5, 0.0, TABS as f32 - 0.01) as i32;
                ev = if i != self.near { E_TICK } else { 0 };
                self.near = i;
                self.lens.t = i as f32;
                self.lift.t = 1.0;
            }
            Hold::Search | Hold::Back => self.find.t = 1.0,
            Hold::None => {}
        }
        tell(self.hold != Hold::None, ev, 0)
    }

    fn drag(&mut self, x: f32) -> i32 {
        if self.hold != Hold::Tabs {
            return tell(self.hold != Hold::None, 0, 0);
        }
        self.moved |= absf(x - self.x0) > 6.0 * self.d;
        if !self.moved {
            return tell(true, 0, 0);
        }
        let (p, end) = (self.along(x), TABS as f32 - 1.0);
        self.lens.t = clampf(p, 0.0, end);
        // Past the last tab the whole row gives a little.
        let over = (p - self.lens.t) * self.tab_w();
        let give = rubber(absf(over), 90.0 * self.d) * 0.3;
        self.pull.t = if over < 0.0 { -give } else { give };
        let near = (self.lens.t + 0.5) as i32;
        let ev = if near != self.near { E_TICK } else { 0 };
        self.near = near;
        tell(true, ev, 0)
    }

    fn up(&mut self, x: f32, cancelled: bool) -> i32 {
        let hold = self.hold;
        self.hold = Hold::None;
        self.lift.t = 0.0;
        self.find.t = 0.0;
        self.pull.t = 0.0;
        let (_, r, f) = self.edges();
        let mid = (r + f) * 0.5;
        match hold {
            Hold::Tabs if !cancelled => {
                self.select(self.near, true);
                tell(true, E_TAB, self.sel)
            }
            Hold::Search if !cancelled && x > mid => tell(true, E_SEARCH, 0),
            Hold::Back if !cancelled && x < mid => tell(true, E_BACK, 0),
            _ => {
                self.near = self.sel;
                self.lens.t = self.sel as f32;
                tell(true, 0, 0)
            }
        }
    }

    fn select(&mut self, i: i32, glide: bool) {
        self.sel = i.clamp(0, TABS as i32 - 1);
        self.near = self.sel;
        if glide {
            self.lens.t = self.sel as f32;
        } else {
            self.lens.snap(self.sel as f32);
        }
    }

    fn step(&mut self, dt: f32) -> bool {
        // Under the finger the lens keeps up; let go, it swings into its place.
        let held = self.hold == Hold::Tabs && self.moved;
        let mut m = self.lens.step(dt, if held { 42.0 } else { 19.0 }, if held { 1.0 } else { 0.76 }, 0.001);
        m |= self.lift.step(dt, if self.lift.t > 0.5 { 30.0 } else { 21.0 }, 0.66, 0.002);
        m |= self.morph.step(dt, 16.5, 0.8, 0.0008);
        m |= self.find.step(dt, 28.0, 0.6, 0.002);
        m |= self.pull.step(dt, 24.0, 0.7, 0.05);
        m || self.hold != Hold::None
    }

    fn put(&self, o: &mut [f32; DOCK_OUT]) {
        let d = self.d;
        let mc = clampf(self.morph.x, 0.0, 1.0);
        let (l, r, f) = self.edges();
        let end = self.w - SIDE * d;
        let hh = lerp(TALL, LOW, mc) * d;
        let cy = STRIP * 0.5 * d;
        let press = 1.0 + 0.07 * self.find.x;
        let (pa, pb) = if mc > 0.5 { (press, 1.0) } else { (1.0, press) };
        let hw = (r - l) * 0.5 * pa;
        o[0] = (l + r) * 0.5 + self.pull.x;
        o[1] = cy;
        o[2] = hw;
        o[3] = hh * pa;
        o[4] = minf(hw, hh * pa);
        let fw = maxf((end - f) * 0.5, hh) * pb;
        o[5] = minf((f + end) * 0.5, end - hh);
        o[6] = cy;
        o[7] = fw;
        o[8] = hh * pb;
        o[9] = hh * pb;
        o[10] = 26.0 * d * 4.0 * mc * (1.0 - mc);
        // The lens: wider the faster it goes, and no larger for it; lifted, it stands out of the row.
        let tw = (r - l - 8.0 * d) / TABS as f32;
        let run = minf(absf(self.lens.v) * 1.1, 11.0) * d;
        let up = self.lift.x;
        o[11] = l + 4.0 * d + tw * (self.lens.x + 0.5) + self.pull.x * 1.4;
        o[12] = cy;
        o[13] = maxf(tw * 0.5 + run + 5.0 * d * up, 1.0);
        o[14] = maxf(hh - 4.0 * d - run * 0.34 + 7.0 * d * up, 1.0);
        o[15] = minf(o[13], o[14]);
        o[16] = clampf(1.0 - 3.0 * mc, 0.0, 1.0);
        o[17] = clampf(up, 0.0, 1.0);
        o[18] = clampf(1.0 - 2.6 * mc, 0.0, 1.0);
        o[19] = clampf(2.6 * mc - 1.6, 0.0, 1.0);
        o[20] = STRIP * d;
        for i in 0..TABS {
            let near = smooth(1.0 - minf(absf(self.lens.x - i as f32), 1.0));
            o[21 + i * 3] = l + 4.0 * d + tw * (i as f32 + 0.5) + self.pull.x;
            o[22 + i * 3] = 1.0 + 0.13 * near * up;
            o[23 + i * 3] = near;
        }
        o[30] = press;
    }
}

static mut DOCK: Dock = DOCK0;

/// `int nativeDock(int op, float x, float y, float[] out)`: 0 begin (width, density), 1 choose a tab (y: glide),
/// 2 down, 3 move, 4 up, 5 cancel, 6 a frame of x seconds, 7 search (x: 1 or 0; y: at once).
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeDock(env: Env, _c: Obj, op: i32, x: f32, y: f32, out: Obj) -> i32 {
    // Only ever touched from the main thread.
    let k = &mut *ptr::addr_of_mut!(DOCK);
    let r = match op {
        0 => {
            k.w = x;
            k.d = y;
            0
        }
        1 => {
            k.select(x as i32, y > 0.5);
            tell(y > 0.5, 0, 0)
        }
        2 => k.down(x),
        3 => k.drag(x),
        4 => k.up(x, false),
        5 => k.up(x, true),
        6 => tell(k.step(clampf(x, 0.0, 0.05)), 0, 0),
        _ => {
            k.morph.t = x;
            if y > 0.5 {
                k.morph.snap(x);
            }
            tell(true, 0, 0)
        }
    };
    let mut o = [0f32; DOCK_OUT];
    k.put(&mut o);
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &o);
    r
}

// ───────────────────────────── keypad ─────────────────────────────

/// Twelve keys, then the call button and the one that takes a digit back.
const KEYS: usize = 14;
const PAD_OUT: usize = 5 + KEYS * 2;

struct Pad {
    dia: f32,
    x: f32,
    y: f32,
    sx: f32,
    sy: f32,
    press: [Sp; KEYS],
    light: Sp,
    lx: f32,
    ly: f32,
    down: i32,
}

const PAD0: Pad =
    Pad { dia: 0.0, x: 0.0, y: 0.0, sx: 0.0, sy: 0.0, press: [SP0; KEYS], light: SP0, lx: 0.0, ly: 0.0, down: -1 };

impl Pad {
    /// `h` is where the pad has to end; what is left over stands above it, for the number.
    fn layout(&mut self, w: f32, h: f32, d: f32) {
        let gy = 13.0 * d;
        self.dia = maxf(minf(80.0 * d, (h - 190.0 * d - 4.0 * gy) / 5.0), 40.0 * d);
        let gx = minf(26.0 * d, (w - 3.0 * self.dia) / 4.0);
        self.sx = self.dia + gx;
        self.sy = self.dia + gy;
        self.x = w * 0.5 - self.sx;
        self.y = h - self.dia * 0.5 - 4.0 * self.sy;
    }

    fn at(&self, k: usize) -> (f32, f32) {
        let (c, r) = if k < 12 { (k % 3, k / 3) } else { (k - 11, 4) };
        (self.x + self.sx * c as f32, self.y + self.sy * r as f32)
    }

    fn hit(&self, x: f32, y: f32) -> i32 {
        let reach = self.dia * 0.5 + minf(self.sx, self.sy) * 0.09;
        for k in 0..KEYS {
            let (cx, cy) = self.at(k);
            if (x - cx) * (x - cx) + (y - cy) * (y - cy) <= reach * reach {
                return k as i32;
            }
        }
        -1
    }

    fn touch(&mut self, op: i32, x: f32, y: f32) -> i32 {
        let k = self.hit(x, y);
        self.lx = x;
        self.ly = y;
        match op {
            1 => {
                self.down = k;
                if k >= 0 {
                    self.press[k as usize].t = 1.0;
                    self.light.t = 1.0;
                }
                tell(k >= 0, k + 1, 0)
            }
            2 => tell(self.down >= 0, 0, 0),
            _ => {
                let was = self.down;
                self.down = -1;
                self.light.t = 0.0;
                if was >= 0 {
                    // A tap can be over before a frame has shown it: it still has to be seen.
                    let p = &mut self.press[was as usize];
                    p.x = maxf(p.x, 0.75);
                    p.t = 0.0;
                }
                tell(true, if op == 3 && was == k { k + 1 } else { 0 }, 0)
            }
        }
    }

    fn step(&mut self, dt: f32) -> bool {
        let mut m = self.light.step(dt, if self.light.t > 0.5 { 40.0 } else { 9.0 }, 1.0, 0.004);
        for p in self.press.iter_mut() {
            let on = p.t > 0.5;
            m |= p.step(dt, if on { 48.0 } else { 21.0 }, if on { 0.8 } else { 0.42 }, 0.003);
        }
        m
    }

    fn put(&self, o: &mut [f32; PAD_OUT]) {
        o[..5].copy_from_slice(&[self.dia, self.x, self.y, self.sx, self.sy]);
        for k in 0..KEYS {
            let (cx, cy) = self.at(k);
            let far = ((cx - self.lx) * (cx - self.lx) + (cy - self.ly) * (cy - self.ly)) / (self.sx * self.sx * 0.9 + 1.0);
            let p = self.press[k].x;
            o[5 + k * 2] = 1.0 + 0.1 * p;
            o[6 + k * 2] = clampf(maxf(p, 0.55 * self.light.x * unsafe { expf(-far) }), 0.0, 1.0);
        }
    }
}

static mut PAD: Pad = PAD0;

/// `int nativePad(int op, float x, float y, float d, float[] out)`: 0 lay out in width x down to y, 1 down, 2 move,
/// 3 up, 4 cancel, 5 a frame of x seconds. The event is the key + 1, on the way down and, if it is still under
/// the finger, on the way up. out = {diameter, first key x, y, steps}, then {scale, light} for each key.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativePad(env: Env, _c: Obj, op: i32, x: f32, y: f32, d: f32, out: Obj) -> i32 {
    let k = &mut *ptr::addr_of_mut!(PAD);
    let r = match op {
        0 => {
            *k = PAD0;
            k.layout(x, y, d);
            0
        }
        5 => tell(k.step(clampf(x, 0.0, 0.05)), 0, 0),
        _ => k.touch(op, x, y),
    };
    let mut o = [0f32; PAD_OUT];
    k.put(&mut o);
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &o);
    r
}

// ───────────────────────────── the number being dialled ─────────────────────────────

/// A digit keeps its slot (its place among the digits) while the spaces and dashes between them come and
/// go: those have the slots from 48, after the digit they follow.
const SLOTS: usize = 96;

struct Digits {
    x: [Sp; SLOTS],
    a: [Sp; SLOTS],
    order: [u8; SLOTS],
    n: usize,
    size: Sp,
}

const DIGITS0: Digits = Digits { x: [SP0; SLOTS], a: [SP0; SLOTS], order: [0; SLOTS], n: 0, size: SP0 };

impl Digits {
    fn set(&mut self, slots: &[i32], xs: &[f32], size: f32) {
        let mut have = [false; SLOTS];
        for i in 0..self.n {
            have[self.order[i] as usize] = true;
        }
        if self.n == 0 {
            self.size.snap(size);
        }
        self.size.t = size;
        let n = slots.len().min(xs.len()).min(SLOTS);
        for i in 0..n {
            let s = slots[i].clamp(0, SLOTS as i32 - 1) as usize;
            if !have[s] {
                self.x[s].snap(xs[i]);
                self.a[s] = Sp { x: 0.0, v: 0.0, t: 1.0 };
            }
            self.x[s].t = xs[i];
            self.order[i] = s as u8;
        }
        self.n = n;
    }

    fn step(&mut self, dt: f32) -> bool {
        let mut m = self.size.step(dt, 24.0, 1.0, 0.02);
        for i in 0..self.n {
            let s = self.order[i] as usize;
            m |= self.x[s].step(dt, 27.0, 0.86, 0.05);
            m |= self.a[s].step(dt, 25.0, 0.6, 0.004);
        }
        m
    }
}

static mut DIGITS: Digits = DIGITS0;

/// `void nativeDigits(int[] slots, float[] xs, int n, float size)`: where each character belongs now.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeDigits(env: Env, _c: Obj, slots: Obj, xs: Obj, n: i32, size: f32) {
    let (mut s, mut x) = ([0i32; SLOTS], [0f32; SLOTS]);
    let have = get_region(env, slots, GET_INT_ARRAY_REGION, &mut s).min(get_region(env, xs, GET_FLOAT_ARRAY_REGION, &mut x));
    let n = have.min(n.max(0) as usize);
    (*ptr::addr_of_mut!(DIGITS)).set(&s[..n], &x[..n], size);
}

/// `boolean nativeDigitsStep(float dt, float[] out)`: out = {text size}, then {x, presence} of each character.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeDigitsStep(env: Env, _c: Obj, dt: f32, out: Obj) -> u8 {
    let k = &mut *ptr::addr_of_mut!(DIGITS);
    let m = k.step(clampf(dt, 0.0, 0.05));
    let mut o = [0f32; 1 + SLOTS * 2];
    o[0] = k.size.x;
    for i in 0..k.n {
        let s = k.order[i] as usize;
        o[1 + i * 2] = k.x[s].x;
        o[2 + i * 2] = k.a[s].x;
    }
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &o);
    m as u8
}

// ───────────────────────────── a caller ─────────────────────────────

const RIM: usize = 72;

/// The outline of a drop of radius 1 that is never quite still: three slow waves run round it.
fn drop(t: f32, amp: f32, out: &mut [f32; RIM * 2 + 4]) {
    for i in 0..RIM {
        let a = i as f32 * 2.0 * PI / RIM as f32;
        let r = 1.0
            + amp
                * unsafe {
                    0.034 * sinf(2.0 * a + 1.15 * t) + 0.019 * sinf(3.0 * a - 1.7 * t + 1.0) + 0.008 * sinf(5.0 * a + 2.4 * t + 2.0)
                };
        out[i * 2] = r * unsafe { cosf(a) };
        out[i * 2 + 1] = r * unsafe { sinf(a) };
    }
    // Two rings that leave it, one after the other: {radius, strength}
    for i in 0..2 {
        let p = t / 2.6 + i as f32 * 0.5;
        let p = p - (p as i32) as f32;
        out[RIM * 2 + i * 2] = 1.0 + 0.85 * p;
        out[RIM * 2 + i * 2 + 1] = amp * (1.0 - p) * (1.0 - p) * smooth(p * 6.0);
    }
}

/// `void nativeDrop(float t, float amp, float[] out)`: 72 points {x, y}, then two rings {radius, strength}.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeDrop(env: Env, _c: Obj, t: f32, amp: f32, out: Obj) {
    let mut o = [0f32; RIM * 2 + 4];
    drop(maxf(t, 0.0), amp, &mut o);
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &o);
}

/// Buttons that spring up one after the other, t seconds in: how large the i-th of them is.
fn pop(t: f32, i: usize) -> (f32, bool) {
    let t = t - 0.032 * i as f32;
    if t <= 0.0 {
        return (0.0, true);
    }
    let mut s = Sp { x: 0.0, v: 0.0, t: 1.0 };
    let moving = s.step(t, 17.0, 0.68, 0.001) && t < 1.2;
    (if moving { maxf(s.x, 0.0) } else { 1.0 }, moving)
}

/// `boolean nativePop(float t, float[] out)`: a scale for every float of out. False once they all stand.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativePop(env: Env, _c: Obj, t: f32, out: Obj) -> u8 {
    let mut o = [0f32; 16];
    let n = alen(env, out).min(16);
    let mut any = false;
    for (i, v) in o.iter_mut().enumerate().take(n) {
        let (s, m) = pop(t, i);
        *v = s;
        any |= m;
    }
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &o[..n]);
    any as u8
}

// ───────────────────────────── out of the Island ─────────────────────────────

const POUR_GEO: usize = 8;
const POUR_OUT: usize = 13;

/// The call screen between the Island's shape and the whole display.
///
/// Two springs again, as in the Island itself: `s = {p, velocity, q, velocity}`, p for the height and q for
/// the width. Opening, the width leads and the rest pours down after it; closing, it is drawn up until it is
/// as flat as a pill, and only that is squeezed together, past the Island by a little and back: on no part of
/// the way is it a block.
/// geo = the Island's {left, top, right, bottom, radius}, the display's {width, height, corner radius}.
/// out = {left, top, right, bottom, radius}, how black the shape still is, how much of the Island's own
/// contents and of the screen's can be seen, the way of the picture across and down, the shade over what is
/// behind, and how far, in pixels, its lower edge and its sides run ahead in the middle (held back, if less than
/// 0). True while it moves.
fn pour(s: &mut [f32; 4], target: f32, dt: f32, g: &[f32; POUR_GEO], out: &mut [f32; POUR_OUT]) -> bool {
    let k = if target > 0.5 { [(15.5, 0.86), (21.0, 0.84)] } else { [(20.0, 1.0), (21.0, 0.80)] };
    let mut moving = false;
    for (i, (om, zeta)) in k.iter().enumerate() {
        // The width waits for the height, and then goes with it.
        let to = if i == 1 && target < 0.5 { smooth((s[0] - 0.02) / 0.10) } else { target };
        let mut sp = Sp { x: s[i * 2], v: s[i * 2 + 1], t: to };
        moving |= sp.step(dt, *om, *zeta, 0.0012) || to != target;
        s[i * 2] = sp.x;
        s[i * 2 + 1] = sp.v;
    }
    let [l, t, r, b, rad, w, h, corner] = *g;
    let (p, q) = (s[0], s[2]);
    let pc = clampf(p, 0.0, 1.0);
    // Never narrower than it is tall when it is the pill, never thinner than that is worth seeing.
    let (hw, hh) = (maxf(lerp((r - l) * 0.5, w * 0.5, q), (b - t) * 0.5), maxf(lerp(b - t, h, p), (b - t) * 0.86));
    let cx = lerp((l + r) * 0.5, w * 0.5, clampf(q, 0.0, 1.0));
    let top = lerp(t, 0.0, pc);
    // The corners get rounder on the way than they are at either end.
    let round = lerp(lerp(rad, maxf(rad, w * 0.12), smooth(pc * 24.0)), corner, smooth((pc - 0.7) / 0.3));
    out[..5].copy_from_slice(&[cx - hw, top, cx + hw, top + hh, minf(round, minf(hw, hh * 0.5))]);
    out[5] = 1.0 - smooth((pc - 0.06) / 0.5);
    out[6] = 1.0 - smooth(pc / 0.2);
    out[7] = smooth((pc - 0.4) / 0.45);
    out[8] = clampf(q, 0.0, 1.06);
    out[9] = clampf(p, 0.0, 1.06);
    out[10] = 0.42 * smooth(pc);
    let lead = |v: f32, most: f32| {
        let g = 0.022 * v;
        let most = minf(most, hh * 0.3);
        g / (1.0 + absf(g) / maxf(most, 0.01))
    };
    let d = w / 360.0;
    out[11] = lead(s[1] * (h - (b - t)) * if s[1] < 0.0 { 0.4 } else { 1.0 }, 17.0 * d);
    out[12] = lead(s[3] * (w - (r - l)) * 0.3, 8.0 * d);
    moving
}

/// `boolean nativePour(float[] state, float target, float dt, float[] geo, float[] out)`: see [`pour`].
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativePour(env: Env, _c: Obj, state: Obj, target: f32, dt: f32, geo: Obj, out: Obj) -> u8 {
    let (mut s, mut g, mut o) = ([0f32; 4], [0f32; POUR_GEO], [0f32; POUR_OUT]);
    if alen(env, out) < POUR_OUT
        || get_region(env, state, GET_FLOAT_ARRAY_REGION, &mut s) < 4
        || get_region(env, geo, GET_FLOAT_ARRAY_REGION, &mut g) < POUR_GEO
    {
        return 0;
    }
    let moving = pour(&mut s, target, dt, &g, &mut o);
    set_region(env, state, SET_FLOAT_ARRAY_REGION, &s);
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &o);
    moving as u8
}

// ───────────────────────────── backdrop ─────────────────────────────

/// Averages 4 x 4 pixels into one.
fn quarter(px: &[u32], w: usize, h: usize, out: &mut [u32], qw: usize, qh: usize) {
    for y in 0..qh {
        for x in 0..qw {
            let (mut r, mut g, mut b) = (0u32, 0u32, 0u32);
            for j in 0..4 {
                let row = (y * 4 + j).min(h - 1) * w;
                for i in 0..4 {
                    let p = px[row + (x * 4 + i).min(w - 1)];
                    r += p >> 16 & 255;
                    g += p >> 8 & 255;
                    b += p & 255;
                }
            }
            out[y * qw + x] = 0xFF00_0000 | (r / 16) << 16 | (g / 16) << 8 | b / 16;
        }
    }
}

/// How the picture goes from sharp to melted, and what is laid over it.
struct Look {
    /// Sharp down to here, melted from there on (px). Both 0: melted all over.
    from: f32,
    to: f32,
    veil: [f32; 3],
    alpha: f32,
    vivid: f32,
}

/// One row of a quarter-size picture, stretched over the full width.
fn stretch(q: &[u32], qw: usize, qh: usize, y: usize, out: &mut [[f32; 3]]) {
    let fy = clampf((y as f32 + 0.5) / 4.0 - 0.5, 0.0, (qh - 1) as f32);
    let y0 = fy as usize;
    let (y1, ty) = ((y0 + 1).min(qh - 1), fy - y0 as f32);
    let at = |x: usize| -> [f32; 3] {
        let (a, b) = (q[y0 * qw + x], q[y1 * qw + x]);
        let c = |s: u32| lerp((a >> s & 255) as f32, (b >> s & 255) as f32, ty);
        [c(16), c(8), c(0)]
    };
    let (mut l, mut r, mut have) = ([0.0; 3], [0.0; 3], usize::MAX);
    for (x, o) in out.iter_mut().enumerate() {
        let fx = clampf((x as f32 + 0.5) / 4.0 - 0.5, 0.0, (qw - 1) as f32);
        let x0 = fx as usize;
        if x0 != have {
            l = at(x0);
            r = at((x0 + 1).min(qw - 1));
            have = x0;
        }
        let t = fx - x0 as f32;
        *o = [lerp(l[0], r[0], t), lerp(l[1], r[1], t), lerp(l[2], r[2], t)];
    }
}

/// Melts a picture in place: sharp at the top if the look says so, softer and softer below, veiled, and with
/// a grain finer than one step of colour, without which a dark gradient shows its bands.
/// `soft`, `wide` and `tmp` hold a quarter of it each way; `a` and `b` a row.
fn melt(px: &mut [u32], w: usize, h: usize, k: &Look, soft: &mut [u32], wide: &mut [u32], tmp: &mut [u32], a: &mut [[f32; 3]], b: &mut [[f32; 3]]) {
    let (qw, qh) = (w.div_ceil(4), h.div_ceil(4));
    quarter(px, w, h, soft, qw, qh);
    blur3(soft, tmp, qw, qh, (qw / 60).max(1));
    wide.copy_from_slice(soft);
    blur3(wide, tmp, qw, qh, (qw / 9).max(2));
    let poster = k.to > k.from;
    let mut seed = 0x9E37_79B9u32;
    for y in 0..h {
        let f = if poster { smooth((y as f32 - k.from) / (k.to - k.from)) } else { 1.0 };
        // The name stands on the top of a poster.
        let top = if poster { 0.5 * smooth(1.0 - y as f32 / (0.26 * h as f32)) } else { 0.0 };
        let va = maxf(top, k.alpha * f);
        if f < 1.0 {
            stretch(soft, qw, qh, y, a);
        }
        if f > 0.5 {
            stretch(wide, qw, qh, y, b);
        }
        let row = &mut px[y * w..(y + 1) * w];
        for x in 0..w {
            let mut c = if f >= 1.0 {
                b[x]
            } else if f > 0.5 {
                let t = 2.0 * f - 1.0;
                [lerp(a[x][0], b[x][0], t), lerp(a[x][1], b[x][1], t), lerp(a[x][2], b[x][2], t)]
            } else {
                let p = row[x];
                let t = 2.0 * f;
                [lerp((p >> 16 & 255) as f32, a[x][0], t), lerp((p >> 8 & 255) as f32, a[x][1], t), lerp((p & 255) as f32, a[x][2], t)]
            };
            let grey = 0.3 * c[0] + 0.59 * c[1] + 0.11 * c[2];
            let vivid = lerp(1.0, k.vivid, f);
            seed = seed.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            let grain = (seed >> 24) as f32 / 256.0;
            for i in 0..3 {
                c[i] = clampf(lerp(grey + (c[i] - grey) * vivid, k.veil[i], va) + grain, 0.0, 255.0);
            }
            row[x] = 0xFF00_0000 | (c[0] as u32) << 16 | (c[1] as u32) << 8 | c[2] as u32;
        }
    }
}

/// `boolean nativeMelt(int[] argb, int w, int h, float from, float to, int veil, float vivid)`, see [`melt`].
/// The veil's alpha is how much of it lies over what is melted. Any thread.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeMelt(env: Env, _c: Obj, argb: Obj, w: i32, h: i32, from: f32, to: f32, veil: i32, vivid: f32) -> u8 {
    let (w, h) = (w.max(0) as usize, h.max(0) as usize);
    if w < 8 || h < 8 || alen(env, argb) < w * h {
        return 0;
    }
    let q = w.div_ceil(4) * h.div_ceil(4);
    let mem = malloc(q * 12 + w * 24) as *mut u32;
    if mem.is_null() {
        return 0;
    }
    let v = veil as u32;
    let k = Look {
        from,
        to,
        veil: [(v >> 16 & 255) as f32, (v >> 8 & 255) as f32, (v & 255) as f32],
        alpha: (v >> 24) as f32 / 255.0,
        vivid,
    };
    ptr::write_bytes(mem as *mut u8, 0, q * 12 + w * 24);
    let part = |i: usize| core::slice::from_raw_parts_mut(mem.add(q * i), q);
    let rows = mem.add(q * 3) as *mut [f32; 3];
    let px: *mut u32 = pin(env, argb);
    if !px.is_null() {
        melt(
            core::slice::from_raw_parts_mut(px, w * h),
            w,
            h,
            &k,
            part(0),
            part(1),
            part(2),
            core::slice::from_raw_parts_mut(rows, w),
            core::slice::from_raw_parts_mut(rows.add(w), w),
        );
        unpin(env, argb, px);
    }
    free(mem as *mut _);
    !px.is_null() as u8
}

#[cfg(test)]
mod tests {
    use super::*;

    const DT: f32 = 1.0 / 90.0;

    fn dock() -> Dock {
        Dock { w: 720.0, d: 2.0, ..DOCK0 }
    }

    fn rest(k: &mut Dock) -> [f32; DOCK_OUT] {
        let mut n = 0;
        while k.step(DT) {
            n += 1;
            assert!(n < 200, "never comes to rest");
        }
        let mut o = [0.0; DOCK_OUT];
        k.put(&mut o);
        o
    }

    #[test]
    fn the_dock_fits_the_screen_in_both_forms() {
        let mut k = dock();
        for m in [0.0, 1.0] {
            k.morph.t = m;
            let o = rest(&mut k);
            assert!((o[0] - o[2] - 40.0).abs() < 0.5, "starts at the margin: {o:?}");
            assert!((o[5] + o[7] - 680.0).abs() < 0.5, "ends at the margin");
            assert!((o[5] - o[7] - (o[0] + o[2]) - 16.0).abs() < 0.5, "a gap between the two");
            assert!(o[10] < 0.5, "two drops, not one");
            let (small, wide) = if m == 0.0 { (o[7], o[2]) } else { (o[2], o[7]) };
            assert!((small - o[3]).abs() < 0.5 && wide > 150.0);
        }
    }

    #[test]
    fn on_the_way_to_searching_they_are_one_liquid() {
        let mut k = dock();
        k.morph.t = 1.0;
        let mut joined = 0;
        while k.step(DT) {
            let mut o = [0.0; DOCK_OUT];
            k.put(&mut o);
            assert!(o.iter().all(|v| v.is_finite()));
            assert!(o[0] - o[2] > 30.0 && o[5] + o[7] < 690.0, "never leaves the screen: {o:?}");
            joined += (o[5] - o[7] < o[0] + o[2] && o[10] > 20.0) as i32;
        }
        assert!(joined > 3, "{joined} frames");
    }

    #[test]
    fn a_tap_chooses_and_the_lens_arrives() {
        let mut k = dock();
        let mut o = [0.0; DOCK_OUT];
        k.put(&mut o);
        let x = o[21 + 2 * 3];
        assert_eq!(k.down(x) >> 8 & 255, E_TICK);
        for _ in 0..6 {
            k.step(DT);
        }
        assert_eq!(k.up(x, false), tell(true, E_TAB, 2));
        let o = rest(&mut k);
        assert!((o[11] - x).abs() < 1.0 && (o[29] - 1.0).abs() < 0.01 && o[23] < 0.01);
    }

    #[test]
    fn a_dragged_lens_follows_and_lands_on_the_nearest_tab() {
        let mut k = dock();
        let mut o = [0.0; DOCK_OUT];
        k.put(&mut o);
        k.down(o[21]);
        for i in 0..=20 {
            k.drag(o[21] + (o[24] - o[21]) * 0.7 * i as f32 / 20.0);
            k.step(DT);
        }
        assert!(k.lens.x > 0.4 && k.lift.x > 0.9);
        assert_eq!(k.up(0.0, false), tell(true, E_TAB, 1));
        // Dragged off the end it stays on the last, and the row gives.
        k.down(o[27]);
        k.drag(719.0);
        for _ in 0..40 {
            k.step(DT);
        }
        assert!(k.lens.x <= 2.05 && k.pull.x > 2.0);
        assert_eq!(k.up(0.0, true) >> 8, 0, "taken away by the system: nothing is chosen");
        assert_eq!(k.sel, 1);
    }

    #[test]
    fn search_opens_from_its_button_and_closes_from_the_drop() {
        let mut k = dock();
        assert_eq!(k.down(650.0) >> 8, 0);
        assert_eq!(k.up(650.0, false) >> 8 & 255, E_SEARCH);
        k.morph.snap(1.0);
        k.down(650.0);
        assert_eq!(k.up(650.0, false) >> 8, 0, "the field is not a button");
        k.down(60.0);
        assert_eq!(k.up(60.0, false) >> 8 & 255, E_BACK);
    }

    #[test]
    fn every_key_is_found_and_only_there() {
        let mut p = PAD0;
        p.layout(720.0, 1390.0, 2.0);
        for k in 0..KEYS {
            let (x, y) = p.at(k);
            assert_eq!(p.hit(x, y), k as i32);
            assert!(x - p.dia / 2.0 > 0.0 && x + p.dia / 2.0 < 720.0 && y + p.dia / 2.0 <= 1390.5);
        }
        assert!(p.at(0).1 - p.dia / 2.0 > 300.0, "room for the number");
        assert_eq!(p.hit(p.at(12).0 - p.sx, p.at(12).1), -1, "nothing left of the call button");
        assert_eq!(p.hit(5.0, 5.0), -1);
    }

    #[test]
    fn a_key_swells_and_lights_its_neighbours() {
        let mut p = PAD0;
        p.layout(720.0, 1390.0, 2.0);
        let (x, y) = p.at(4);
        assert_eq!(p.touch(1, x, y), tell(true, 5, 0));
        for _ in 0..12 {
            p.step(DT);
        }
        let mut o = [0.0; PAD_OUT];
        p.put(&mut o);
        assert!(o[5 + 8] > 1.08, "the key: {}", o[5 + 8]);
        assert!(o[6 + 2] > 0.1 && o[6 + 2] < o[6 + 8], "its neighbour is lit less");
        assert!(o[6 + 22] < 0.08, "a far one is not");
        assert_eq!(p.touch(3, x + 200.0, y) >> 8, 0, "let go elsewhere");
        let mut n = 0;
        while p.step(DT) {
            n += 1;
            assert!(n < 250);
        }
        p.put(&mut o);
        assert!(o[5..].chunks(2).all(|k| k[0] == 1.0 && k[1] < 0.01));
    }

    #[test]
    fn digits_make_room_for_each_other() {
        let mut g = DIGITS0;
        g.set(&[0, 1], &[-10.0, 10.0], 76.0);
        while g.step(DT) {}
        g.set(&[0, 1, 49, 2], &[-30.0, -10.0, 0.0, 10.0], 76.0);
        assert!(g.x[0].x == -10.0 && g.a[0].x == 1.0, "an old digit starts from where it is");
        assert!(g.x[2].x == 10.0 && g.a[2].x == 0.0, "a new one appears in its place");
        while g.step(DT) {}
        assert!(g.x[0].x == -30.0 && g.a[49].x == 1.0);
        g.set(&[], &[], 76.0);
        assert!(g.n == 0 && !g.step(DT));
    }

    #[test]
    fn a_drop_is_round_at_rest_and_closed_when_not() {
        let mut o = [0.0; RIM * 2 + 4];
        drop(3.0, 0.0, &mut o);
        for p in o[..RIM * 2].chunks(2) {
            assert!((p[0] * p[0] + p[1] * p[1] - 1.0).abs() < 1e-4);
        }
        for i in 0..400 {
            drop(i as f32 * 0.05, 1.0, &mut o);
            for j in 0..RIM {
                let (a, b) = (j * 2, (j + 1) % RIM * 2);
                let step = ((o[a] - o[b]).powi(2) + (o[a + 1] - o[b + 1]).powi(2)).sqrt();
                assert!(step < 0.12, "a tear at {j}: {step}");
            }
            assert!(o[RIM * 2] >= 1.0 && o[RIM * 2] <= 1.86 && (0.0..=1.0).contains(&o[RIM * 2 + 1]));
        }
    }

    /// The F22's pill, its card, and the notch with nothing around it.
    const NESTS: [[f32; POUR_GEO]; 3] = [
        [158.0, 4.0, 562.0, 60.0, 28.0, 720.0, 1600.0, 60.0],
        [8.0, 4.0, 712.0, 188.0, 80.0, 720.0, 1600.0, 60.0],
        [278.0, 4.0, 442.0, 60.0, 28.0, 720.0, 1600.0, 60.0],
    ];

    #[test]
    fn a_call_pours_from_the_island_to_the_whole_screen() {
        for g in &NESTS {
            let (mut s, mut o) = ([0.0; 4], [0.0; POUR_OUT]);
            pour(&mut s, 1.0, 0.0, g, &mut o);
            assert_eq!(o[..5], g[..5], "it begins as exactly what the Island was");
            assert_eq!(o[5..8], [1.0, 1.0, 0.0]);
            let mut n = 0;
            let mut last = o;
            while pour(&mut s, 1.0, 1.0 / 90.0, g, &mut o) {
                n += 1;
                assert!(n < 90, "a second is too long");
                assert!(o[3] - last[3] < 230.0, "no leaps: {}", o[3] - last[3]);
                assert!(o[4] <= (o[3] - o[1]) / 2.0 + 0.01 && o[1] >= 0.0);
                last = o;
            }
            for (v, want) in o.iter().zip([0.0, 0.0, 720.0, 1600.0, 60.0, 0.0, 0.0, 1.0]) {
                assert!(absf(v - want) < 0.01, "{v} {want}");
            }
        }
    }

    #[test]
    fn it_goes_back_into_the_island_from_anywhere() {
        for g in &NESTS {
            for frames in [4, 12, 90] {
                let (mut s, mut o) = ([0.0; 4], [0.0; POUR_OUT]);
                for _ in 0..frames {
                    pour(&mut s, 1.0, 1.0 / 90.0, g, &mut o);
                }
                let mut n = 0;
                while pour(&mut s, 0.0, 1.0 / 90.0, g, &mut o) {
                    n += 1;
                    assert!(n < 90);
                    assert!(o[2] - o[0] >= g[3] - g[1] && o[3] - o[1] >= (g[3] - g[1]) * 0.85, "never vanishes");
                }
                for i in 0..5 {
                    assert!(absf(o[i] - g[i]) < 0.01, "{i}: {} {}", o[i], g[i]);
                }
                assert_eq!(o[5..8], [1.0, 1.0, 0.0]);
            }
        }
    }

    #[test]
    fn what_goes_into_the_pill_is_never_a_block() {
        for g in [&NESTS[0], &NESTS[2]] {
            let (mut s, mut o) = ([1.0, 0.0, 1.0, 0.0], [0.0; POUR_OUT]);
            while pour(&mut s, 0.0, 1.0 / 90.0, g, &mut o) {
                let (w, h) = (o[2] - o[0], o[3] - o[1]);
                assert!(h > 600.0 || w > 600.0 || w > h * 2.0, "{w} x {h}");
                assert!(h > 180.0 || o[4] > h * 0.45, "round ends: {} of {h}", o[4]);
            }
        }
    }

    #[test]
    fn buttons_pop_in_order_and_come_to_rest() {
        assert_eq!(pop(0.0, 0), (0.0, true));
        assert!(pop(0.1, 0).0 > pop(0.1, 3).0);
        assert_eq!(pop(2.0, 7), (1.0, false));
    }

    fn melted(px: &mut [u32], w: usize, h: usize, k: &Look) {
        let q = w.div_ceil(4) * h.div_ceil(4);
        let (mut s, mut b, mut t) = (vec![0; q], vec![0; q], vec![0; q]);
        let (mut r0, mut r1) = (vec![[0.0; 3]; w], vec![[0.0; 3]; w]);
        melt(px, w, h, k, &mut s, &mut b, &mut t, &mut r0, &mut r1);
    }

    #[test]
    fn a_poster_is_sharp_above_and_melted_below() {
        let (w, h) = (90, 200);
        let checks = |x: usize, y: usize| if (x / 3 + y / 3) % 2 == 0 { 0xFFFF_FFFFu32 } else { 0xFF00_0000 };
        let mut px: Vec<u32> = (0..w * h).map(|i| checks(i % w, i / w)).collect();
        melted(&mut px, w, h, &Look { from: 90.0, to: 140.0, veil: [0.0; 3], alpha: 0.4, vivid: 1.0 });
        let spread = |y: usize| {
            let row = &px[y * w..(y + 1) * w];
            let g = |p: &u32| (p >> 8 & 255) as i32;
            row.iter().map(g).max().unwrap() - row.iter().map(g).min().unwrap()
        };
        assert!(spread(80) > 250, "sharp: {}", spread(80));
        assert!(spread(170) < 12, "melted: {}", spread(170));
        assert!(spread(4) < spread(80) - 60, "darker under the name");
        let mid = (px[170 * w + 45] >> 8 & 255) as i32;
        assert!((mid - 76).abs() < 14, "grey, veiled by 0.4: {mid}");
        assert!(px.iter().all(|p| p >> 24 == 255));
    }

    #[test]
    fn one_colour_stays_that_colour() {
        let (w, h) = (61, 47); // not a multiple of four either way
        let mut px = vec![0xFF20_4060u32; w * h];
        melted(&mut px, w, h, &Look { from: 0.0, to: 0.0, veil: [0.0; 3], alpha: 0.0, vivid: 1.0 });
        for p in &px {
            for (s, want) in [(16, 0x20), (8, 0x40), (0, 0x60)] {
                assert!(((p >> s & 255) as i32 - want).abs() <= 1, "{p:x}");
            }
        }
    }
}
