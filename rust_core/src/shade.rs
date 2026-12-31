//! The Liquid Glass shade engine (Control Center + Notification Center).
//!
//! Zero heap: one static `Engine` owns layout, hit-testing, the gesture state machine, every
//! spring (shade, pager, tile press, slider stretch, card swipe/reflow, scroll, touch sheen),
//! squircle + icon geometry and notification ordering. Java is a window/Canvas shim that
//! forwards touches, calls `nativeFrame` once per vsync and paints the float block it gets back.
#![allow(dead_code, clippy::too_many_arguments, clippy::needless_range_loop)]

use crate::sys::*;
use core::ffi::c_void;
use core::ptr;


// ───────────────────────────── model ─────────────────────────────

/// How far (dp) the liquid edge can sag below its sides, under the finger.
const SAG_DP: f32 = 78.0;

pub const N_EL: usize = 22;
pub const MAXN: usize = 24;
pub const MAXS: usize = 64;
pub const OUT_HDR: usize = 32;
pub const EL_STRIDE: usize = 8;
pub const CARD_BASE: usize = OUT_HDR + N_EL * EL_STRIDE;
pub const CARD_STRIDE: usize = 7;
/// Focus card (a control expanded by a long press): 16 floats after the cards.
pub const FOCUS_BASE: usize = CARD_BASE + MAXN * CARD_STRIDE;
pub const FOCUS_LEN: usize = 16;
pub const OUT_LEN: usize = FOCUS_BASE + FOCUS_LEN;
const FOCUS_ROWS: i32 = 6;
const FOCUS_HEAD_DP: f32 = 78.0;
const FOCUS_ROW_DP: f32 = 50.0;

const POD: usize = 0;
const AIR: usize = 1;
const CELL: usize = 2;
const WIFI: usize = 3;
const BT: usize = 4;
const MEDIA: usize = 5;
const PREV: usize = 6;
const PLAY: usize = 7;
const NEXT: usize = 8;
const BRIGHT: usize = 9;
const VOL: usize = 10;
const FLASH: usize = 11;
const ROT: usize = 12;
const DND: usize = 13;
const BATT: usize = 14;
const CAM: usize = 15;
const CALC: usize = 16;
const CLOCK: usize = 17;
const SETT: usize = 18;
const MIRROR: usize = 19;
const POWER: usize = 20;
const CLEAR: usize = 21;

const K_INERT: u8 = 0;
const K_BUTTON: u8 = 1;
const K_SLIDER: u8 = 2;

const M_NONE: u8 = 0;
const M_EDGE: u8 = 1;
const M_SHADE: u8 = 2;
const M_PRESS: u8 = 3;
const M_PRESS_CARD: u8 = 4;
const M_PRESS_BG: u8 = 5;
const M_PRESS_INERT: u8 = 6;
const M_SLIDER: u8 = 7;
const M_CARD: u8 = 8;
const M_SCROLL: u8 = 9;
const M_PAGE: u8 = 10;
const M_FOCUS: u8 = 11;

const H_BG: u8 = 0;
const H_EL: u8 = 1;
const H_INERT: u8 = 2;
const H_CARD: u8 = 3;

pub const EV_OPEN: i32 = 1 << 24;
pub const EV_TAP: i32 = 2 << 24;
pub const EV_TAP_CARD: i32 = 3 << 24;
pub const EV_SLIDER: i32 = 4 << 24;
pub const EV_SLIDER_END: i32 = 5 << 24;
pub const EV_PRESS: i32 = 6 << 24;
pub const EV_FOCUS: i32 = 7 << 24;
pub const EV_FOCUS_HOT: i32 = 8 << 24;

pub const F_ANIM: i32 = 1;
pub const F_CLOSED: i32 = 2;
pub const F_DISMISS: i32 = 4;
pub const F_CONTENT: i32 = 8;
pub const F_FOCUS: i32 = 16;

// nativeClassifySwipe results
pub const SW_NONE: i32 = 0;
pub const SW_DOWN_LEFT: i32 = 1;
pub const SW_DOWN_RIGHT: i32 = 2;
pub const SW_UP: i32 = 3;
pub const SW_LEFT: i32 = 4;
pub const SW_RIGHT: i32 = 5;
pub const SW_FLING: i32 = 16;

#[derive(Clone, Copy)]
struct El {
    x: f32,
    y: f32,
    w: f32,
    h: f32,
    press: Sp,
    glow: Sp,
    kind: u8,
    page: u8,
}

const EL0: El = El { x: 0.0, y: 0.0, w: 0.0, h: 0.0, press: SP1, glow: SP0, kind: K_INERT, page: 1 };

#[derive(Clone, Copy)]
struct Card {
    id: i32,
    h: f32,
    y: Sp,
    dx: Sp,
    alpha: Sp,
    press: Sp,
    flags: u8, // bit0 = clearable
    state: u8, // 0 live, 1 flying out, 2 gone
    delay: f32,
}

const CARD0: Card =
    Card { id: 0, h: 0.0, y: SP0, dx: SP0, alpha: SP1, press: SP1, flags: 0, state: 0, delay: 0.0 };

struct Engine {
    w: f32,
    h: f32,
    d: f32,
    sb: f32,
    travel: f32,
    // layout info mirrored to Java once
    info: [f32; 16],
    progress: Sp,
    page: Sp,
    els: [El; N_EL],
    sl_val: [Sp; 2],
    sl_st: [Sp; 2],
    sl_grab: f32,
    cards: [Card; MAXN],
    n: usize,
    card_x: f32,
    card_w: f32,
    list_top: f32,
    scroll: f32,
    scroll_v: f32,
    empty: Sp,
    sheen_x: Sp,
    sheen_y: Sp,
    sheen_a: Sp,
    mode: u8,
    target: i32,
    side: i32,
    x0: f32,
    y0: f32,
    lx: f32,
    ly: f32,
    lt: i64,
    t0: i64,
    vx: f32,
    vy: f32,
    drag_base: f32,
    drag_ref: f32,
    last_ns: i64,
    dq: [i32; MAXN],
    dq_n: usize,
    dirty: bool,
    edge_x: Sp,
    sag: Sp,
    from_open: bool,
    e_low: f32,
    e_sag: f32,
    e_hot: f32,
    // Focus card: one control lifted out of the grid by a long press.
    f_id: i32,
    f_rows: i32,
    f_w: Sp,
    f_h: Sp,
    f_k: Sp, // how far the rest of the grid has stepped back (no overshoot)
    f_src: [f32; 5], // tile rect + corner radius, screen space
    f_dst: [f32; 4], // open card rect, screen space
    f_hot: i32,
    f_last: i32,
    f_hl: Sp,
    f_armed: bool,
    f_out: bool,
    f_dirty: bool,
}

const ENGINE0: Engine = Engine {
    w: 540.0,
    h: 1200.0,
    d: 1.4,
    sb: 58.0,
    travel: 400.0,
    info: [0.0; 16],
    progress: SP0,
    page: SP1,
    els: [EL0; N_EL],
    sl_val: [SP0; 2],
    sl_st: [SP0; 2],
    sl_grab: 0.0,
    cards: [CARD0; MAXN],
    n: 0,
    card_x: 0.0,
    card_w: 0.0,
    list_top: 0.0,
    scroll: 0.0,
    scroll_v: 0.0,
    empty: SP0,
    sheen_x: SP0,
    sheen_y: SP0,
    sheen_a: SP0,
    mode: M_NONE,
    target: 0,
    side: 2,
    x0: 0.0,
    y0: 0.0,
    lx: 0.0,
    ly: 0.0,
    lt: 0,
    t0: 0,
    vx: 0.0,
    vy: 0.0,
    drag_base: 0.0,
    drag_ref: 0.0,
    last_ns: 0,
    dq: [0; MAXN],
    dq_n: 0,
    dirty: true,
    edge_x: SP0,
    sag: SP1,
    from_open: false,
    e_low: 0.0,
    e_sag: 0.0,
    e_hot: 0.0,
    f_id: -1,
    f_rows: 0,
    f_w: SP0,
    f_h: SP0,
    f_k: SP0,
    f_src: [0.0; 5],
    f_dst: [0.0; 4],
    f_hot: -1,
    f_last: 0,
    f_hl: SP0,
    f_armed: false,
    f_out: false,
    f_dirty: false,
};

static mut ENGINE: Engine = ENGINE0;

#[inline]
fn eng() -> &'static mut Engine {
    // Only ever touched from the Android main thread.
    unsafe { &mut *ptr::addr_of_mut!(ENGINE) }
}

/// Pure gesture classifier, also exported on its own as `nativeClassifySwipe`.
/// `x0` is where the finger went down; `dx,dy` the travel; `vx,vy` px/s.
pub fn classify(x0: f32, dx: f32, dy: f32, vx: f32, vy: f32, w: f32, d: f32) -> i32 {
    let slop = 7.0 * d;
    let fling = 650.0 * d;
    let (ax, ay) = (absf(dx), absf(dy));
    if ax < slop && ay < slop {
        return SW_NONE;
    }
    if ay >= ax * 0.8 {
        let f = if absf(vy) > fling { SW_FLING } else { 0 };
        if dy > 0.0 {
            (if x0 < w * 0.5 { SW_DOWN_LEFT } else { SW_DOWN_RIGHT }) | f
        } else {
            SW_UP | f
        }
    } else {
        let f = if absf(vx) > fling { SW_FLING } else { 0 };
        (if dx < 0.0 { SW_LEFT } else { SW_RIGHT }) | f
    }
}

impl Engine {
    fn set_el(&mut self, i: usize, x: f32, y: f32, w: f32, h: f32, kind: u8, page: u8) {
        let e = &mut self.els[i];
        e.x = x;
        e.y = y;
        e.w = w;
        e.h = h;
        e.kind = kind;
        e.page = page;
    }

    fn init(&mut self, w: f32, h: f32, d: f32, sb: f32) {
        self.w = w;
        self.h = h;
        self.d = d;
        self.sb = sb;
        self.travel = h + SAG_DP * d;
        self.layout();
    }

    /// Control Center grid + Notification Center metrics, all in px.
    fn layout(&mut self) {
        let (w, h, d) = (self.w, self.h, self.d);
        let m = 22.0 * d;
        let mut cw = minf(w - 2.0 * m, 400.0 * d);
        // As on an iPhone: Settings and Power in the corners, the status line under them, then the
        // grid, an eighth of the way down. `air` keeps all of it off the edge of a tall screen; what
        // is left over stays free at the bottom, where the thumb pushes the glass away.
        let air = if h > w { 0.028 * h } else { 0.0 };
        let line = self.sb + 14.0 * d + 1.2 * air;
        let top = line + 21.0 * d + 0.5 * air;
        let avail = h - top - 26.0 * d;
        let mut s = 1.0;
        let total_of = |cw: f32, s: f32| {
            let gap = 14.0 * d * s;
            let u = (cw - 3.0 * gap) / 4.0;
            2.0 * (2.0 * u + gap) + u + 2.0 * gap
        };
        let t0 = total_of(cw, s);
        if t0 > avail {
            // Landscape / short screens: shrink the whole grid uniformly.
            let k = avail / t0;
            cw *= k;
            s *= k;
        }
        let gap = 14.0 * d * s;
        let u = (cw - 3.0 * gap) / 4.0;
        let big = 2.0 * u + gap;
        let x0 = (w - cw) * 0.5;
        let y0 = top;
        let rad = big * 0.25;

        // two drops of glass, flush with the sides of the grid
        let k = minf(36.0 * d, self.sb - 2.0 * d + air);
        let ky = maxf(0.0, self.sb * 0.5 + 1.5 * d + 0.8 * air - k * 0.5);
        self.set_el(SETT, x0, ky, k, k, K_BUTTON, 1);
        self.set_el(POWER, x0 + cw - k, ky, k, k, K_BUTTON, 1);
        self.set_el(BATT, x0 + cw - 100.0 * d, line - 13.0 * d, 100.0 * d, 26.0 * d, K_BUTTON, 1);

        // Rows 1 and 2: connectivity pod | now playing
        self.set_el(POD, x0, y0, big, big, K_INERT, 1);
        let pad = big * 0.105;
        let c = (big - 3.0 * pad) * 0.5;
        for k in 0..4 {
            let (cx, cy) = ((k % 2) as f32, (k / 2) as f32);
            self.set_el(AIR + k, x0 + pad + cx * (c + pad), y0 + pad + cy * (c + pad), c, c, K_BUTTON, 1);
        }
        let mx = x0 + big + gap;
        self.set_el(MEDIA, mx, y0, big, big, K_BUTTON, 1);
        let bs = big * 0.27;
        for k in 0..3 {
            let cx = mx + big * (0.2 + 0.3 * k as f32);
            self.set_el(PREV + k, cx - bs * 0.5, y0 + big * 0.81 - bs * 0.5, bs, bs, K_BUTTON, 1);
        }
        // Rows 3 and 4: rotation lock and mirroring over Focus | brightness and volume
        let y1 = y0 + big + gap;
        self.set_el(ROT, x0, y1, u, u, K_BUTTON, 1);
        self.set_el(MIRROR, x0 + u + gap, y1, u, u, K_BUTTON, 1);
        self.set_el(DND, x0, y1 + u + gap, big, u, K_BUTTON, 1);
        self.set_el(BRIGHT, mx, y1, u, big, K_SLIDER, 1);
        self.set_el(VOL, mx + u + gap, y1, u, big, K_SLIDER, 1);
        // Row 5: flashlight, timer, calculator, camera
        let y2 = y1 + big + gap;
        for (k, id) in [FLASH, CLOCK, CALC, CAM].into_iter().enumerate() {
            self.set_el(id, x0 + k as f32 * (u + gap), y2, u, u, K_BUTTON, 1);
        }

        // Notification Center
        self.card_w = minf(w - 24.0 * d, 440.0 * d);
        self.card_x = (w - self.card_w) * 0.5;
        let date_y = self.sb + 46.0 * d;
        let clock_y = date_y + 88.0 * d;
        let title_y = clock_y + 50.0 * d;
        let (cl_w, cl_h) = (92.0 * d, 32.0 * d);
        self.set_el(
            CLEAR,
            self.card_x + self.card_w - cl_w - 4.0 * d,
            title_y - cl_h * 0.72,
            cl_w,
            cl_h,
            K_BUTTON,
            0,
        );
        self.list_top = title_y + 20.0 * d;

        self.dirty = true;
        self.info = [
            x0,
            y0,
            cw,
            u,
            gap,
            s,
            date_y,
            clock_y,
            title_y,
            self.list_top,
            self.card_x,
            self.card_w,
            line,
            self.travel,
            big,
            rad,
        ];
        self.retarget_cards();
    }

    #[inline]
    fn cgap(&self) -> f32 {
        9.0 * self.d
    }

    fn content_y(&self) -> f32 {
        // Tiles ride down inside the glass with a little parallax, then stretch on over-pull.
        let p = self.progress.x;
        if p <= 1.0 {
            -(1.0 - p) * 0.10 * self.h
        } else {
            (p - 1.0) * self.travel * 0.5
        }
    }

    /// (nc_x, nc_y, cc_x, cc_y) page origins in screen space.
    fn origins(&self) -> (f32, f32, f32, f32) {
        let p = self.page.x;
        (-p * self.w, -self.scroll, (1.0 - p) * self.w, 0.0)
    }

    fn max_scroll(&self) -> f32 {
        let mut c = self.list_top;
        for i in 0..self.n {
            if self.cards[i].state == 0 {
                c += self.cards[i].h + self.cgap();
            }
        }
        maxf(0.0, c + 40.0 * self.d - self.h)
    }

    fn retarget_cards(&mut self) {
        let mut y = self.list_top;
        let g = self.cgap();
        for i in 0..self.n {
            let c = &mut self.cards[i];
            c.y.t = y;
            if c.state == 0 {
                y += c.h + g;
            }
        }
    }

    fn find_card(&self, id: i32) -> Option<usize> {
        (0..self.n).find(|&i| self.cards[i].id == id && self.cards[i].state == 0)
    }

    fn hit(&self, x: f32, y: f32) -> (u8, i32) {
        let (ncx, ncy, ccx, ccy) = self.origins();
        let pad = 3.0 * self.d;
        if self.page.x > 0.5 {
            let (lx, ly) = (x - ccx, y - ccy);
            const ORDER: [usize; 21] = [1, 2, 3, 4, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 5, 0];
            for &i in ORDER.iter() {
                let e = &self.els[i];
                let p = if e.kind == K_INERT { 0.0 } else { pad };
                if lx >= e.x - p && lx <= e.x + e.w + p && ly >= e.y - p && ly <= e.y + e.h + p {
                    return if e.kind == K_INERT { (H_INERT, 0) } else { (H_EL, i as i32) };
                }
            }
        } else {
            let (lx, ly) = (x - ncx, y - ncy);
            let e = &self.els[CLEAR];
            let p = 8.0 * self.d;
            if self.n > 0 && lx >= e.x - p && lx <= e.x + e.w + p && ly >= e.y - p && ly <= e.y + e.h + p {
                return (H_EL, CLEAR as i32);
            }
            for i in 0..self.n {
                let c = &self.cards[i];
                if c.state != 0 {
                    continue;
                }
                let cx = self.card_x + c.dx.x;
                if lx >= cx && lx <= cx + self.card_w && ly >= c.y.x && ly <= c.y.x + c.h {
                    return (H_CARD, c.id);
                }
            }
        }
        (H_BG, 0)
    }

    fn begin_shade(&mut self, y: f32) {
        self.mode = M_SHADE;
        self.from_open = self.progress.x > 0.5;
        // Opening from closed: anchor the glass edge just below the fingertip.
        self.drag_base = if self.progress.x < 0.02 { (y + 22.0 * self.d) / self.travel } else { self.progress.x };
        self.drag_ref = y;
        self.sheen_a.t = 0.0;
        if self.progress.x < 0.02 {
            self.edge_x.snap(self.lx);
        }
    }

    fn touch(&mut self, src: i32, action: i32, x: f32, y: f32, t: i64) -> i32 {
        let before = self.mode;
        let ev = self.touch_inner(src, action, x, y, t);
        // A pure shade drag only moves `progress`, which Java applies as a layer transform:
        // the tile layer does not need repainting. Everything else does.
        // Letting go of the shade does not change a tile either.
        let shade_only = (action == 2 && before == self.mode && (before == M_SHADE || before == M_EDGE))
            || (action != 0 && action != 2 && before == M_SHADE);
        if before == M_FOCUS || self.mode == M_FOCUS {
            self.f_dirty = true;
        } else if !shade_only {
            self.dirty = true;
        }
        ev
    }

    fn touch_inner(&mut self, src: i32, action: i32, x: f32, y: f32, t: i64) -> i32 {
        let d = self.d;
        let slop = 8.0 * d;
        match action {
            0 => {
                self.x0 = x;
                self.y0 = y;
                self.lx = x;
                self.ly = y;
                self.lt = t;
                self.t0 = t;
                self.vx = 0.0;
                self.vy = 0.0;
                if src != 0 {
                    self.mode = M_EDGE;
                    self.side = src;
                    return 0;
                }
                self.scroll_v = 0.0;
                if self.f_id >= 0 {
                    // The card owns the screen: a row can be pressed, anywhere else puts it away.
                    if self.f_w.t < 0.5 {
                        self.mode = M_PRESS_INERT;
                        return 0;
                    }
                    self.mode = M_FOCUS;
                    self.f_armed = true;
                    self.f_out = !self.focus_inside(x, y);
                    self.f_hot = self.focus_row(x, y);
                    return if self.f_hot >= 0 { EV_FOCUS_HOT | self.f_hot } else { 0 };
                }
                if self.sheen_a.x < 0.05 {
                    self.sheen_x.snap(x);
                    self.sheen_y.snap(y);
                }
                self.sheen_x.t = x;
                self.sheen_y.t = y;
                let (k, id) = self.hit(x, y);
                // The sheen lives on the glass: a touch on empty backdrop (the usual way to
                // fling the shade away) lights nothing, so it repaints nothing.
                self.sheen_a.t = if k == H_EL || k == H_CARD { 1.0 } else { 0.0 };
                match k {
                    H_EL => {
                        self.target = id;
                        let i = id as usize;
                        if self.els[i].kind == K_SLIDER {
                            let s = i - BRIGHT;
                            self.mode = M_SLIDER;
                            self.els[i].press.t = 1.045;
                            let v = self.sl_val[s].t;
                            self.sl_val[s].snap(v);
                            self.sl_grab = v;
                        } else {
                            self.mode = M_PRESS;
                            self.els[i].press.t = 0.94;
                        }
                        EV_PRESS | id
                    }
                    H_CARD => {
                        self.mode = M_PRESS_CARD;
                        self.target = id;
                        if let Some(i) = self.find_card(id) {
                            self.cards[i].press.t = 0.965;
                        }
                        0
                    }
                    H_INERT => {
                        self.mode = M_PRESS_INERT;
                        0
                    }
                    _ => {
                        self.mode = M_PRESS_BG;
                        0
                    }
                }
            }
            2 => {
                let dtm = (t - self.lt) as f32;
                if dtm > 0.0 {
                    let k = 1000.0 / dtm;
                    self.vx = 0.45 * self.vx + 0.55 * (x - self.lx) * k;
                    self.vy = 0.45 * self.vy + 0.55 * (y - self.ly) * k;
                    self.lt = t;
                }
                self.lx = x;
                self.ly = y;
                if self.mode != M_EDGE {
                    self.sheen_x.t = x;
                    self.sheen_y.t = y;
                }
                let (dx, dy) = (x - self.x0, y - self.y0);
                match self.mode {
                    M_EDGE => {
                        let c = classify(self.x0, dx, dy, self.vx, self.vy, self.w, d) & 15;
                        if c == SW_DOWN_LEFT || c == SW_DOWN_RIGHT {
                            let pg = if self.side == 2 { 1.0 } else { 0.0 };
                            if self.progress.x < 0.05 {
                                self.page.snap(pg);
                                self.scroll = 0.0;
                                self.scroll_v = 0.0;
                            } else {
                                self.page.t = pg;
                            }
                            self.begin_shade(y);
                            return EV_OPEN | self.side;
                        }
                        0
                    }
                    M_SHADE => {
                        let raw = self.drag_base + (y - self.drag_ref) / self.travel;
                        let p = if raw > 1.0 { 1.0 + rubber(raw - 1.0, 0.12) } else { maxf(raw, 0.0) };
                        self.progress.snap(p);
                        0
                    }
                    M_PRESS | M_PRESS_CARD | M_PRESS_BG | M_PRESS_INERT => {
                        if absf(dx) > slop || absf(dy) > slop {
                            self.release_press();
                            if absf(dx) > absf(dy) {
                                let card = if self.mode == M_PRESS_CARD { self.find_card(self.target) } else { None };
                                if let Some(i) = card {
                                    self.mode = M_CARD;
                                    self.drag_base = self.cards[i].dx.x;
                                } else {
                                    self.mode = M_PAGE;
                                    self.drag_base = self.page.x;
                                }
                                self.drag_ref = x;
                            } else if self.page.x < 0.5
                                && self.max_scroll() > 0.0
                                && !(self.y0 > 0.86 * self.h && dy < 0.0)
                            {
                                self.mode = M_SCROLL;
                                self.drag_base = self.scroll;
                                self.drag_ref = y;
                            } else {
                                self.begin_shade(y);
                            }
                        }
                        0
                    }
                    M_SLIDER => {
                        let i = self.target as usize;
                        let s = i - BRIGHT;
                        let h = self.els[i].h;
                        let raw = self.sl_grab + (self.y0 - y) / h;
                        let v = clampf(raw, 0.0, 1.0);
                        // Liquid stretch: the capsule elongates past 0 % / 100 %.
                        let over = (raw - v) * h;
                        let st = if over >= 0.0 { rubber(over, 0.30 * h) } else { -rubber(-over, 0.30 * h) };
                        self.sl_st[s].snap(st);
                        self.sl_val[s].snap(v);
                        EV_SLIDER | ((s as i32) << 16) | (v * 10000.0 + 0.5) as i32
                    }
                    M_CARD => {
                        if let Some(i) = self.find_card(self.target) {
                            let mut raw = self.drag_base + (x - self.drag_ref);
                            if self.cards[i].flags & 1 == 0 {
                                let r = rubber(absf(raw), 0.22 * self.card_w);
                                raw = if raw < 0.0 { -r } else { r };
                            }
                            self.cards[i].dx.snap(raw);
                        } else {
                            self.mode = M_PRESS_INERT;
                        }
                        0
                    }
                    M_SCROLL => {
                        let raw = self.drag_base - (y - self.drag_ref);
                        let max = self.max_scroll();
                        let lim = 0.3 * self.h;
                        self.scroll = if raw < 0.0 {
                            -rubber(-raw, lim)
                        } else if raw > max {
                            max + rubber(raw - max, lim)
                        } else {
                            raw
                        };
                        0
                    }
                    M_FOCUS => {
                        // The finger that made the long press is still down, resting where a row
                        // may now be: rows only arm once it has deliberately moved.
                        if !self.f_armed && (absf(dx) > slop || absf(dy) > slop) {
                            self.f_armed = true;
                        }
                        if self.f_armed {
                            let r = self.focus_row(x, y);
                            if r != self.f_hot {
                                self.f_hot = r;
                                if r >= 0 {
                                    return EV_FOCUS_HOT | r;
                                }
                            }
                        }
                        0
                    }
                    M_PAGE => {
                        let raw = self.drag_base - (x - self.drag_ref) / self.w;
                        let p = if raw < 0.0 {
                            -rubber(-raw, 0.25)
                        } else if raw > 1.0 {
                            1.0 + rubber(raw - 1.0, 0.25)
                        } else {
                            raw
                        };
                        self.page.snap(p);
                        0
                    }
                    _ => 0,
                }
            }
            _ => {
                // UP (1) or CANCEL (3)
                let up = action == 1;
                if !up && src != 0 && (self.mode == M_EDGE || self.mode == M_SHADE) && t - self.t0 < 700 {
                    // Android 13's DisplayPolicy detects "swipe from top" and transfers the touch
                    // from whatever window holds it to the StatusBar, cancelling ours. That only
                    // ever happens for a downward pull, so finish the gesture as an open fling.
                    if self.mode == M_EDGE {
                        let pg = if self.side == 2 { 1.0 } else { 0.0 };
                        if self.progress.x < 0.05 {
                            self.page.snap(pg);
                            self.scroll = 0.0;
                            self.scroll_v = 0.0;
                        } else {
                            self.page.t = pg;
                        }
                    }
                    self.mode = M_NONE;
                    self.sheen_a.t = 0.0;
                    if self.progress.x < 0.02 {
                        self.edge_x.snap(self.lx);
                    }
                    self.progress.t = 1.0;
                    self.progress.v = clampf(self.vy / self.travel, 1.6, 14.0);
                    self.sag.v += 4.0;
                    return EV_OPEN | self.side;
                }
                if t - self.lt > 90 {
                    self.vx = 0.0;
                    self.vy = 0.0;
                }
                let m = self.mode;
                self.mode = M_NONE;
                self.sheen_a.t = 0.0;
                match m {
                    M_SHADE => {
                        // iOS-style projection: where would the sheet coast to?
                        let v = clampf(self.vy / self.travel, -14.0, 14.0);
                        let proj = self.progress.x + v * 0.16;
                        // Pulling open commits early; lifting it away needs a real swipe.
                        let gate = if self.from_open { 0.72 } else { 0.30 };
                        self.progress.t = if proj > gate { 1.0 } else { 0.0 };
                        self.progress.v = v;
                        // let go: the stretched drop snaps back and jiggles
                        self.sag.v += clampf(self.vy / (900.0 * d), -4.0, 6.0);
                        0
                    }
                    M_PRESS => {
                        self.els[self.target as usize].press.t = 1.0;
                        if up { EV_TAP | self.target } else { 0 }
                    }
                    M_FOCUS => {
                        let r = self.f_hot;
                        self.f_hot = -1;
                        if up && r >= 0 {
                            return EV_FOCUS | r;
                        }
                        if up && self.f_out && !self.focus_inside(x, y) {
                            self.focus_close(false);
                        }
                        0
                    }
                    M_PRESS_CARD => {
                        if let Some(i) = self.find_card(self.target) {
                            self.cards[i].press.t = 1.0;
                            if up {
                                return EV_TAP_CARD | i as i32;
                            }
                        }
                        0
                    }
                    M_PRESS_BG => {
                        if up {
                            self.progress.t = 0.0;
                        }
                        0
                    }
                    M_SLIDER => {
                        let i = self.target as usize;
                        let s = i - BRIGHT;
                        self.els[i].press.t = 1.0;
                        self.sl_st[s].t = 0.0;
                        EV_SLIDER_END | ((s as i32) << 16) | (self.sl_val[s].x * 10000.0 + 0.5) as i32
                    }
                    M_CARD => {
                        if let Some(i) = self.find_card(self.target) {
                            let c = classify(0.0, self.cards[i].dx.x, 0.0, self.vx, 0.0, self.w, d);
                            let far = absf(self.cards[i].dx.x) > 0.33 * self.card_w;
                            let with = self.vx * self.cards[i].dx.x > 0.0;
                            let card = &mut self.cards[i];
                            if up && card.flags & 1 != 0 && (far || (c & SW_FLING != 0 && with)) {
                                card.state = 1;
                                card.delay = 0.0;
                                card.dx.t = if card.dx.x < 0.0 { -self.w * 1.3 } else { self.w * 1.3 };
                            } else {
                                card.dx.t = 0.0;
                            }
                            card.dx.v = self.vx;
                            self.retarget_cards();
                        }
                        0
                    }
                    M_SCROLL => {
                        self.scroll_v = -self.vy;
                        0
                    }
                    M_PAGE => {
                        let v = clampf(-self.vx / self.w, -14.0, 14.0);
                        let proj = self.page.x + v * 0.18;
                        self.page.t = if proj > 0.5 { 1.0 } else { 0.0 };
                        self.page.v = v;
                        0
                    }
                    _ => 0,
                }
            }
        }
    }

    /// The finger has rested on a control: take the press away from the tap path. Returns the
    /// control id (slider value * 10000 in the bits above 8, so Java can undo the tiny drag a
    /// resting finger makes), or -1 when there is nothing to expand.
    fn long_press(&mut self) -> i32 {
        let slop = 8.0 * self.d;
        if self.f_id >= 0 || self.progress.t < 1.0 || self.page.x < 0.5 {
            return -1;
        }
        let id = self.target;
        let mut val = 0;
        match self.mode {
            M_PRESS if id != CLEAR as i32 => {}
            M_SLIDER if absf(self.lx - self.x0) <= slop && absf(self.ly - self.y0) <= slop => {
                let s = id as usize - BRIGHT;
                let g = self.sl_grab;
                self.sl_val[s].snap(g);
                self.sl_st[s].snap(0.0);
                val = (g * 10000.0 + 0.5) as i32;
            }
            _ => return -1,
        }
        // The card grows out of the tile and hides it at once, so the tile and the touch sheen
        // are simply put back: one repaint of the tile layer, then only the card moves.
        self.els[id as usize].press.snap(1.0);
        self.sheen_a.snap(0.0);
        self.mode = M_FOCUS;
        self.f_armed = false;
        self.f_out = false;
        self.f_hot = -1;
        self.x0 = self.lx;
        self.y0 = self.ly;
        self.sheen_a.t = 0.0;
        self.dirty = true;
        id | (val << 8)
    }

    /// Grow a glass card with `rows` action rows out of control `id`. The card is centred on
    /// the tile and pushed back inside the screen; calling it again for the open card only
    /// re-fits it (the rows changed), it does not replay the motion.
    fn focus_open(&mut self, id: i32, rows: i32) {
        if id < 0 || id as usize >= N_EL || self.els[id as usize].kind == K_INERT {
            return;
        }
        let d = self.d;
        let rows = if rows < 1 { 1 } else if rows > FOCUS_ROWS { FOCUS_ROWS } else { rows };
        if self.f_id != id {
            let e = self.els[id as usize];
            let (_, _, ccx, ccy) = self.origins();
            let rad = if id as usize == MEDIA { self.info[15] } else { minf(e.w, e.h) * 0.5 };
            self.f_src = [ccx + e.x, ccy + e.y, e.w, e.h, rad];
            self.f_w.snap(0.0);
            self.f_h.snap(0.0);
            self.f_k.snap(0.0);
            self.f_hl.snap(0.0);
            self.f_hot = -1;
        }
        let m = 16.0 * d;
        let top = self.sb + 8.0 * d;
        let w = minf(self.w - 2.0 * m, 300.0 * d);
        let h = minf((FOCUS_HEAD_DP + rows as f32 * FOCUS_ROW_DP + 8.0) * d, self.h - top - 24.0 * d);
        let s = self.f_src;
        let x = clampf(s[0] + s[2] * 0.5 - w * 0.5, m, maxf(m, self.w - m - w));
        let y = clampf(s[1] + s[3] * 0.5 - h * 0.5, top, maxf(top, self.h - 24.0 * d - h));
        self.f_dst = [x, y, w, h];
        self.f_id = id;
        self.f_rows = rows;
        self.f_w.t = 1.0;
        self.f_h.t = 1.0;
        self.f_k.t = 1.0;
        self.f_dirty = true;
    }

    fn focus_close(&mut self, instant: bool) {
        if self.f_id < 0 {
            return;
        }
        self.f_w.t = 0.0;
        self.f_h.t = 0.0;
        self.f_k.t = 0.0;
        self.f_hot = -1;
        self.f_dirty = true;
        if instant {
            self.f_id = -1;
            self.f_w.snap(0.0);
            self.f_h.snap(0.0);
            self.f_k.snap(0.0);
            self.f_hl.snap(0.0);
            if self.mode == M_FOCUS {
                self.mode = M_PRESS_INERT;
            }
        }
    }

    fn focus_inside(&self, x: f32, y: f32) -> bool {
        let r = self.f_dst;
        x >= r[0] && x <= r[0] + r[2] && y >= r[1] && y <= r[1] + r[3]
    }

    /// Row under the finger, or -1. Rows only exist once the card has (nearly) grown.
    fn focus_row(&self, x: f32, y: f32) -> i32 {
        if self.f_id < 0 || self.f_w.t < 0.5 || self.f_h.x < 0.8 || !self.focus_inside(x, y) {
            return -1;
        }
        let rel = y - self.f_dst[1] - FOCUS_HEAD_DP * self.d;
        if rel < 0.0 {
            return -1;
        }
        let r = (rel / (FOCUS_ROW_DP * self.d)) as i32;
        if r < self.f_rows { r } else { -1 }
    }

    fn release_press(&mut self) {
        if self.mode == M_PRESS {
            self.els[self.target as usize].press.t = 1.0;
        } else if self.mode == M_PRESS_CARD {
            if let Some(i) = self.find_card(self.target) {
                self.cards[i].press.t = 1.0;
            }
        }
    }

    fn set_cards(&mut self, n: usize, ids: &[i32], hs: &[f32], flags: &[i32], animate: bool) {
        let old = self.cards;
        let old_n = self.n;
        let g = self.cgap();
        let mut y = self.list_top;
        let n = n.min(MAXN);
        for i in 0..n {
            let mut c = CARD0;
            c.id = ids[i];
            c.h = hs[i];
            c.flags = (flags[i] & 0xff) as u8;
            let mut found = false;
            if animate {
                for j in 0..old_n {
                    if old[j].id == ids[i] {
                        c.y = old[j].y;
                        c.dx = old[j].dx;
                        c.alpha = old[j].alpha;
                        c.press = old[j].press;
                        c.state = old[j].state;
                        c.delay = old[j].delay;
                        found = true;
                        break;
                    }
                }
            }
            if !found {
                c.y.snap(y);
                c.alpha = if animate { Sp { x: 0.0, v: 0.0, t: 1.0 } } else { SP1 };
            }
            if c.state == 0 {
                c.y.t = y;
                y += hs[i] + g;
            }
            self.cards[i] = c;
        }
        self.n = n;
        self.dirty = true;
        if !animate {
            self.empty.snap(if n == 0 { 1.0 } else { 0.0 });
        }
    }

    fn clear_all(&mut self) {
        self.dirty = true;
        let mut k = 0.0;
        for i in 0..self.n {
            let c = &mut self.cards[i];
            if c.state == 0 && c.flags & 1 != 0 {
                c.state = 1;
                c.delay = k * 0.045;
                c.dx.t = self.w * 1.3;
                k += 1.0;
            }
        }
        self.retarget_cards();
    }

    fn reset_transient(&mut self) {
        self.scroll = 0.0;
        self.scroll_v = 0.0;
        self.sheen_a.snap(0.0);
        for e in self.els.iter_mut() {
            e.press.snap(1.0);
        }
        for s in 0..2 {
            self.sl_st[s].snap(0.0);
        }
        self.focus_close(true);
        if self.mode != M_EDGE {
            self.mode = M_NONE;
        }
        self.last_ns = 0;
    }

    fn frame(&mut self, ns: i64, out: &mut [f32; OUT_LEN]) -> i32 {
        let mut dt = if self.last_ns == 0 { 1.0 / 90.0 } else { (ns - self.last_ns) as f32 * 1e-9 };
        if dt > 0.1 || dt < 0.0 {
            dt = 1.0 / 90.0; // loop was parked; don't lurch
        }
        dt = minf(dt, 0.034);
        self.last_ns = ns;
        let d = self.d;
        let mut act = false;

        let mut moving = self.mode != M_SHADE && self.progress.step(dt, 12.5, 1.0, 0.0004);
        // Liquid edge: its low point trails the finger sideways; its depth swells with pull
        // speed and wobbles back like a drop when the finger slows or lets go.
        if self.mode == M_SHADE {
            self.edge_x.t = self.lx;
            let idle = ((ns / 1_000_000) - self.lt) > 60;
            self.sag.t = 1.0 + if idle { 0.0 } else { clampf(self.vy / (2400.0 * d), -0.55, 0.9) };
        } else {
            self.sag.t = 1.0;
        }
        if self.progress.x < 1.0 || self.progress.t < 1.0 || self.sag.x != 1.0 || self.sag.v != 0.0 {
            moving |= self.edge_x.step(dt, 26.0, 1.0, 0.4);
            moving |= self.sag.step(dt, 17.0, 0.34, 0.002);
        } else {
            self.edge_x.x = self.edge_x.t;
        }
        if self.mode != M_PAGE {
            act |= self.page.step(dt, 17.0, 1.0, 0.0006);
        }
        for e in self.els.iter_mut() {
            act |= e.press.step(dt, 27.0, 0.48, 0.0008);
            act |= e.glow.step(dt, 15.0, 1.0, 0.003);
        }
        for s in 0..2 {
            if !(self.mode == M_SLIDER && self.target as usize == BRIGHT + s) {
                act |= self.sl_st[s].step(dt, 21.0, 0.36, 0.06);
                act |= self.sl_val[s].step(dt, 22.0, 1.0, 0.0006);
            }
        }
        act |= self.sheen_a.step(dt, 11.0, 1.0, 0.004);
        if self.sheen_a.x > 0.0 || self.sheen_a.t > 0.0 {
            act |= self.sheen_x.step(dt, 36.0, 1.0, 0.3);
            act |= self.sheen_y.step(dt, 36.0, 1.0, 0.3);
        } else {
            // invisible: follow the finger for free instead of animating (and repainting)
            let (tx, ty) = (self.sheen_x.t, self.sheen_y.t);
            self.sheen_x.snap(tx);
            self.sheen_y.snap(ty);
        }

        // Notification cards
        let mut live = 0;
        let mut clearable = 0;
        let mut changed = false;
        for i in 0..self.n {
            let dragging = self.mode == M_CARD && self.cards[i].id == self.target && self.cards[i].state == 0;
            let c = &mut self.cards[i];
            match c.state {
                0 => {
                    live += 1;
                    if c.flags & 1 != 0 {
                        clearable += 1;
                    }
                    if !dragging {
                        act |= c.dx.step(dt, 19.0, 0.72, 0.2);
                    }
                }
                1 => {
                    act = true;
                    if c.delay > 0.0 {
                        c.delay -= dt;
                    } else {
                        c.dx.step(dt, 12.0, 1.0, 0.2);
                        if absf(c.dx.x) > self.w * 0.98 {
                            c.state = 2;
                            if self.dq_n < MAXN {
                                self.dq[self.dq_n] = c.id;
                                self.dq_n += 1;
                            }
                            changed = true;
                        }
                    }
                }
                _ => {}
            }
            act |= c.y.step(dt, 17.0, 0.82, 0.2);
            act |= c.alpha.step(dt, 13.0, 1.0, 0.004);
            act |= c.press.step(dt, 27.0, 0.5, 0.0008);
        }
        if changed {
            self.retarget_cards();
        }
        self.empty.t = if live == 0 { 1.0 } else { 0.0 };
        act |= self.empty.step(dt, 9.0, 1.0, 0.004);

        // Scroll: momentum inside bounds, spring back outside.
        if self.mode != M_SCROLL {
            let max = self.max_scroll();
            if self.scroll < -0.5 || self.scroll > max + 0.5 {
                let mut s = Sp { x: self.scroll, v: self.scroll_v, t: if self.scroll < 0.0 { 0.0 } else { max } };
                s.step(dt, 16.0, 1.0, 0.3);
                self.scroll = s.x;
                self.scroll_v = s.v;
                act = true;
            } else if absf(self.scroll_v) > 6.0 * d {
                self.scroll += self.scroll_v * dt;
                self.scroll_v *= unsafe { expf(-2.6 * dt) };
                act = true;
            } else {
                self.scroll_v = 0.0;
                self.scroll = clampf(self.scroll, 0.0, max);
            }
        }

        // Focus card. Width leads and height follows on a softer spring, so the glass spreads
        // sideways first and then pours down, overshooting and settling like a drop.
        let mut fact = false;
        if self.f_id >= 0 {
            let open = self.f_w.t > 0.5;
            fact |= self.f_w.step(dt, if open { 19.0 } else { 23.0 }, if open { 0.60 } else { 1.0 }, 0.0006);
            fact |= self.f_h.step(dt, if open { 14.5 } else { 26.0 }, if open { 0.66 } else { 1.0 }, 0.0006);
            if self.f_hot >= 0 {
                self.f_last = self.f_hot;
            }
            self.f_hl.t = if self.f_hot >= 0 { 1.0 } else { 0.0 };
            fact |= self.f_hl.step(dt, 34.0, 1.0, 0.01);
            // The grid behind steps back on its own critically damped spring: it is at rest
            // long before the card stops wobbling, so the wobble only redraws the card.
            fact |= self.f_k.step(dt, if open { 20.0 } else { 24.0 }, 1.0, 0.004);
            if !open && self.f_w.x < 0.006 && self.f_h.x < 0.006 && self.f_k.x < 0.02 {
                self.focus_close(true);
                self.f_dirty = true;
            }
        }
        let fb = FOCUS_BASE;
        if self.f_id >= 0 {
            let (pw, ph) = (self.f_w.x, self.f_h.x);
            let (s, t) = (self.f_src, self.f_dst);
            let w = maxf(s[2] + (t[2] - s[2]) * pw, 1.0);
            let h = maxf(s[3] + (t[3] - s[3]) * ph, 1.0);
            let cx = s[0] + s[2] * 0.5 + (t[0] + t[2] * 0.5 - s[0] - s[2] * 0.5) * pw;
            let cy = s[1] + s[3] * 0.5 + (t[1] + t[3] * 0.5 - s[1] - s[3] * 0.5) * ph;
            let k = clampf(minf(pw, ph), 0.0, 1.0);
            out[fb] = 1.0;
            out[fb + 1] = cx - w * 0.5;
            out[fb + 2] = cy - h * 0.5;
            out[fb + 3] = w;
            out[fb + 4] = h;
            out[fb + 5] = minf(s[4] + (30.0 * d - s[4]) * k, minf(w, h) * 0.5);
            out[fb + 6] = clampf(self.f_k.x, 0.0, 1.0);
            out[fb + 7] = self.f_last as f32;
            out[fb + 8] = self.f_hl.x;
            out[fb + 9] = t[2];
            out[fb + 10] = t[3];
            out[fb + 11] = FOCUS_HEAD_DP * d;
            out[fb + 12] = FOCUS_ROW_DP * d;
            out[fb + 13] = t[0];
            out[fb + 14] = t[1];
            out[fb + 15] = if self.f_w.t > 0.5 { 1.0 } else { 0.0 };
        } else {
            for v in out[fb..fb + FOCUS_LEN].iter_mut() {
                *v = 0.0;
            }
        }

        // ── write the frame block ──
        let p = self.progress.x;
        let (ncx, ncy, ccx, ccy) = self.origins();
        out[0] = p;
        out[1] = self.page.x;
        out[2] = clampf(p * 1.5, 0.0, 1.0);
        out[3] = self.sheen_x.x;
        out[4] = self.sheen_y.x;
        out[5] = self.sheen_a.x;
        out[6] = self.scroll;
        out[7] = self.content_y();
        for s in 0..2 {
            let st = self.sl_st[s].x;
            let h = self.els[BRIGHT + s].h;
            let sy = 1.0 + absf(st) / maxf(h, 1.0);
            let b = 8 + s * 4;
            out[b] = self.sl_val[s].x;
            out[b + 1] = 1.0 / sqrt(sy); // volume-preserving squish
            out[b + 2] = sy;
            out[b + 3] = if st >= 0.0 { 1.0 } else { 0.0 }; // pinned end: 1 = bottom
        }
        out[16] = ncx;
        out[17] = ncy;
        out[18] = ccx;
        out[19] = ccy;
        out[20] = self.n as f32;
        out[21] = self.empty.x;
        out[22] = clearable as f32;
        out[23] = live as f32;
        // Whole-sheet transform, applied by Java as RenderNode properties on a GPU layer.
        out[24] = if p <= 1.0 { 1.0 } else { 1.0 + (p - 1.0) * 0.25 };
        out[25] = 1.0;
        out[26] = 1.0;
        out[27] = clampf(self.page.x, 0.0, 1.0);
        // The glass curtain: everything above a liquid edge whose lowest point hangs under the
        // finger and whose sides trail `sag` above it. `edge_mesh` turns it into triangles.
        let sag_cap = SAG_DP * d;
        let low = p * self.travel;
        let sag_px = minf(sag_cap, low * 0.36) * clampf(self.sag.x, 0.15, 2.2);
        self.e_low = low;
        self.e_sag = sag_px;
        self.e_hot = clampf(
            0.4 + absf(self.sag.x - 1.0) * 1.5 + if self.mode == M_SHADE { 0.35 } else { 0.0 },
            0.0,
            1.0,
        );
        out[28] = low - sag_px;
        out[29] = self.edge_x.x;
        out[30] = low;
        out[31] = if low - sag_px < self.h - 0.5 { 1.0 } else { 0.0 };

        let reach = 120.0 * d;
        let (sx, sy, sa) = (self.sheen_x.x, self.sheen_y.x, self.sheen_a.x);
        for i in 0..N_EL {
            let e = &self.els[i];
            let (ox, oy) = if e.page == 1 { (ccx, ccy) } else { (ncx, ncy) };
            let (cx, cy) = (e.x + e.w * 0.5, e.y + e.h * 0.5);
            let qx = maxf(absf(sx - (cx + ox)) - e.w * 0.5, 0.0);
            let qy = maxf(absf(sy - (cy + oy)) - e.h * 0.5, 0.0);
            let inten = sa * clampf(1.0 - sqrt(qx * qx + qy * qy) / reach, 0.0, 1.0);
            let b = OUT_HDR + i * EL_STRIDE;
            out[b] = e.x;
            out[b + 1] = e.y;
            out[b + 2] = e.w;
            out[b + 3] = e.h;
            out[b + 4] = e.press.x;
            out[b + 5] = e.glow.x;
            out[b + 6] = inten;
            out[b + 7] = 1.0;
        }
        for i in 0..MAXN {
            let b = CARD_BASE + i * CARD_STRIDE;
            if i >= self.n || self.cards[i].state == 2 {
                out[b + 4] = 0.0;
                continue;
            }
            let c = &self.cards[i];
            let x = self.card_x + c.dx.x;
            let qx = maxf(absf(sx - (x + self.card_w * 0.5 + ncx)) - self.card_w * 0.5, 0.0);
            let qy = maxf(absf(sy - (c.y.x + c.h * 0.5 + ncy)) - c.h * 0.5, 0.0);
            out[b] = x;
            out[b + 1] = c.y.x;
            out[b + 2] = self.card_w;
            out[b + 3] = c.h;
            out[b + 4] = c.alpha.x * clampf(1.0 - absf(c.dx.x) / (0.85 * self.card_w), 0.0, 1.0);
            out[b + 5] = c.press.x;
            out[b + 6] = sa * clampf(1.0 - sqrt(qx * qx + qy * qy) / reach, 0.0, 1.0);
        }

        let mut flags = 0;
        if act || moving || fact {
            flags |= F_ANIM;
        }
        if fact || self.f_dirty {
            flags |= F_FOCUS;
        }
        self.f_dirty = false;
        if act || self.dirty {
            flags |= F_CONTENT;
        }
        self.dirty = false;
        if self.dq_n > 0 {
            flags |= F_DISMISS;
        }
        // Closed once the glass has retreated to within a few pixels of the top: the last
        // sliver of the critically damped tail is invisible, so do not keep the window for it.
        if self.progress.t == 0.0 && self.progress.x <= 0.004 && self.mode != M_SHADE && self.mode != M_EDGE {
            self.progress.snap(0.0);
            flags |= F_CLOSED;
            self.reset_transient();
        }
        flags
    }
}

// ───────────────────────────── geometry ─────────────────────────────

struct W {
    b: [f32; 512],
    n: usize,
    rot: bool,
}

impl W {
    const fn new() -> W {
        W { b: [0.0; 512], n: 0, rot: false }
    }
    fn p(&mut self, v: f32) {
        if self.n < self.b.len() {
            self.b[self.n] = v;
            self.n += 1;
        }
    }
    /// Push a point, optionally rotated 45° clockwise about the unit-box centre.
    fn pt(&mut self, x: f32, y: f32) {
        if self.rot {
            const C: f32 = 0.707_106_77;
            let (dx, dy) = (x - 0.5, y - 0.5);
            self.p(0.5 + (dx - dy) * C);
            self.p(0.5 + (dx + dy) * C);
        } else {
            self.p(x);
            self.p(y);
        }
    }
    fn m(&mut self, x: f32, y: f32) {
        self.p(0.0);
        self.pt(x, y);
    }
    fn l(&mut self, x: f32, y: f32) {
        self.p(1.0);
        self.pt(x, y);
    }
    fn c(&mut self, a: f32, b: f32, c: f32, d: f32, x: f32, y: f32) {
        self.p(2.0);
        self.pt(a, b);
        self.pt(c, d);
        self.pt(x, y);
    }
    fn z(&mut self) {
        self.p(3.0);
    }
    fn circle(&mut self, cx: f32, cy: f32, r: f32, ccw: bool) {
        self.p(4.0);
        self.p(cx);
        self.p(cy);
        self.p(r);
        self.p(if ccw { 1.0 } else { 0.0 });
    }
    /// arcTo on a circle; `new` starts a fresh contour.
    fn arc(&mut self, cx: f32, cy: f32, r: f32, start: f32, sweep: f32, new: bool) {
        self.p(if new { 6.0 } else { 5.0 });
        self.p(cx - r);
        self.p(cy - r);
        self.p(cx + r);
        self.p(cy + r);
        self.p(start);
        self.p(sweep);
    }
    fn rrect(&mut self, l: f32, t: f32, r: f32, b: f32, rad: f32, ccw: bool) {
        self.p(7.0);
        self.p(l);
        self.p(t);
        self.p(r);
        self.p(b);
        self.p(rad);
        self.p(if ccw { 1.0 } else { 0.0 });
    }
    fn line(&mut self, x0: f32, y0: f32, x1: f32, y1: f32) {
        self.m(x0, y0);
        self.l(x1, y1);
    }
}

/// Continuous-curvature (superellipse) rounded rect, centred on the origin, as a
/// clockwise polyline: `[x0,y0,x1,y1,…]`. Returns the number of floats.
fn squircle(w: f32, h: f32, r: f32, out: &mut W) {
    const SEG: usize = 16;
    let e = minf(r * 1.528, minf(w, h) * 0.5);
    let (hw, hh) = (w * 0.5, h * 0.5);
    for corner in 0..4 {
        for i in 0..=SEG {
            let t = i as f32 / SEG as f32 * PI * 0.5;
            let (c, s) = superellipse(t, 0.5);
            let (x, y) = match corner {
                0 => (hw - e + e * s, -hh + e - e * c),
                1 => (hw - e + e * c, hh - e + e * s),
                2 => (-hw + e - e * s, hh - e + e * c),
                _ => (-hw + e - e * c, -hh + e - e * s),
            };
            out.p(x);
            out.p(y);
        }
    }
}

pub const N_ICONS: i32 = 29;

/// Icon glyphs in a unit box. `out[0]` is the stroke width (0 = filled), then a
/// command stream: 0 M, 1 L, 2 C, 3 Z, 4 circle, 5 arcTo, 6 addArc, 7 roundRect.
fn icon(id: i32, o: &mut W) {
    let deg = |a: f32| a * PI / 180.0;
    let stroke = match id {
        1 | 3 | 9 | 11 | 12 | 13 | 15 | 17 | 20 | 28 => 0.072,
        27 => 0.095,
        2 => 0.1,
        23 => 0.115,
        _ => 0.0,
    };
    o.p(stroke);
    match id {
        0 => {
            // airplane, nose up then rotated 45° to point up-right
            o.rot = true;
            o.m(0.5, 0.05);
            o.c(0.54, 0.05, 0.57, 0.10, 0.57, 0.18);
            o.l(0.57, 0.38);
            o.l(0.95, 0.62);
            o.l(0.95, 0.71);
            o.l(0.57, 0.60);
            o.l(0.555, 0.80);
            o.l(0.69, 0.90);
            o.l(0.69, 0.96);
            o.l(0.5, 0.91);
            o.l(0.31, 0.96);
            o.l(0.31, 0.90);
            o.l(0.445, 0.80);
            o.l(0.43, 0.60);
            o.l(0.05, 0.71);
            o.l(0.05, 0.62);
            o.l(0.43, 0.38);
            o.l(0.43, 0.18);
            o.c(0.43, 0.10, 0.46, 0.05, 0.5, 0.05);
            o.z();
            o.rot = false;
        }
        1 => {
            // cellular antenna
            o.line(0.5, 0.44, 0.5, 0.88);
            o.line(0.5, 0.42, 0.5, 0.421);
            for r in [0.19_f32, 0.35] {
                o.arc(0.5, 0.42, r, -48.0, 96.0, true);
                o.arc(0.5, 0.42, r, 132.0, 96.0, true);
            }
        }
        2 => {
            // wifi
            for r in [0.24_f32, 0.44, 0.64] {
                o.arc(0.5, 0.82, r, 225.0, 90.0, true);
            }
            o.line(0.5, 0.82, 0.5, 0.821);
        }
        3 => {
            // bluetooth rune
            o.m(0.30, 0.32);
            o.l(0.68, 0.68);
            o.l(0.5, 0.86);
            o.l(0.5, 0.14);
            o.l(0.68, 0.32);
            o.l(0.30, 0.68);
        }
        4 => {
            o.m(0.28, 0.14);
            o.l(0.86, 0.5);
            o.l(0.28, 0.86);
            o.z();
        }
        5 => {
            o.rrect(0.22, 0.15, 0.42, 0.85, 0.05, false);
            o.rrect(0.58, 0.15, 0.78, 0.85, 0.05, false);
        }
        6 | 7 => {
            // next / previous
            let f = |x: f32| if id == 7 { 1.0 - x } else { x };
            for b in [0.06_f32, 0.50] {
                o.m(f(b), 0.24);
                o.l(f(b + 0.44), 0.5);
                o.l(f(b), 0.76);
                o.z();
            }
        }
        8 => o.circle(0.5, 0.5, 0.21, false),
        9 => {
            // sun rays
            for k in 0..8 {
                let a = deg(45.0 * k as f32);
                let (s, c) = unsafe { (sinf(a), cosf(a)) };
                o.line(0.5 + 0.33 * c, 0.5 + 0.33 * s, 0.5 + 0.43 * c, 0.5 + 0.43 * s);
            }
        }
        10 => {
            // speaker body
            o.m(0.10, 0.38);
            o.l(0.26, 0.38);
            o.l(0.46, 0.20);
            o.l(0.46, 0.80);
            o.l(0.26, 0.62);
            o.l(0.10, 0.62);
            o.z();
        }
        11 | 12 | 13 => {
            let r = 0.16 + 0.14 * (id - 11) as f32;
            o.arc(0.46, 0.5, r, -42.0, 84.0, true);
        }
        14 => {
            // flashlight
            o.m(0.30, 0.08);
            o.l(0.70, 0.08);
            o.l(0.70, 0.26);
            o.l(0.61, 0.40);
            o.l(0.61, 0.88);
            o.c(0.61, 0.91, 0.59, 0.93, 0.56, 0.93);
            o.l(0.44, 0.93);
            o.c(0.41, 0.93, 0.39, 0.91, 0.39, 0.88);
            o.l(0.39, 0.40);
            o.l(0.30, 0.26);
            o.z();
            o.circle(0.5, 0.56, 0.05, true);
        }
        15 => {
            // rotation lock: circular arrow + padlock
            o.arc(0.5, 0.5, 0.39, -60.0, 300.0, true);
            let a = deg(240.0);
            let (tx, ty) = unsafe { (0.5 + 0.39 * cosf(a), 0.5 + 0.39 * sinf(a)) };
            let back = a - PI * 0.5; // opposite of the clockwise tangent
            for da in [-0.62_f32, 0.62] {
                let (s, c) = unsafe { (sinf(back + da), cosf(back + da)) };
                o.line(tx, ty, tx + 0.15 * c, ty + 0.15 * s);
            }
            o.arc(0.5, 0.44, 0.085, 180.0, 180.0, true);
            o.rrect(0.365, 0.455, 0.635, 0.665, 0.045, false);
        }
        16 => {
            // crescent moon: big disc minus an offset disc, traced with two arcs
            let (c1x, c1y, r1) = (0.47_f32, 0.53_f32, 0.39_f32);
            let (c2x, c2y, r2) = (0.66_f32, 0.34_f32, 0.33_f32);
            let (dx, dy) = (c2x - c1x, c2y - c1y);
            let dd = sqrt(dx * dx + dy * dy);
            let a = (r1 * r1 - r2 * r2 + dd * dd) / (2.0 * dd);
            let hh = sqrt(r1 * r1 - a * a);
            let (ux, uy) = (dx / dd, dy / dd);
            let (px, py) = (c1x + a * ux, c1y + a * uy);
            let (i1x, i1y) = (px - hh * uy, py + hh * ux);
            let (i2x, i2y) = (px + hh * uy, py - hh * ux);
            let ang = |cx: f32, cy: f32, x: f32, y: f32| unsafe { atan2f(y - cy, x - cx) * 180.0 / PI };
            let a1 = ang(c1x, c1y, i1x, i1y);
            let mut a2 = ang(c1x, c1y, i2x, i2y);
            if a2 < a1 {
                a2 += 360.0;
            }
            o.arc(c1x, c1y, r1, a1, a2 - a1, true);
            let b2 = ang(c2x, c2y, i2x, i2y);
            let mut b1 = ang(c2x, c2y, i1x, i1y);
            if b1 > b2 {
                b1 -= 360.0;
            }
            o.arc(c2x, c2y, r2, b2, b1 - b2, false);
            o.z();
        }
        17 => {
            // battery shell
            o.rrect(0.05, 0.29, 0.83, 0.71, 0.11, false);
            o.line(0.925, 0.43, 0.925, 0.57);
        }
        18 => {
            // camera
            o.rrect(0.07, 0.27, 0.93, 0.81, 0.11, false);
            o.m(0.35, 0.275);
            o.l(0.41, 0.17);
            o.l(0.59, 0.17);
            o.l(0.65, 0.275);
            o.z();
            o.circle(0.5, 0.54, 0.155, true);
            o.circle(0.5, 0.54, 0.085, false);
        }
        19 => {
            // calculator
            o.rrect(0.20, 0.07, 0.80, 0.93, 0.11, false);
            o.rrect(0.29, 0.16, 0.71, 0.34, 0.04, true);
            for r in 0..3 {
                for c in 0..3 {
                    o.circle(0.335 + 0.165 * c as f32, 0.50 + 0.15 * r as f32, 0.052, true);
                }
            }
        }
        20 => {
            // timer
            o.circle(0.5, 0.57, 0.33, false);
            o.line(0.5, 0.24, 0.5, 0.13);
            o.line(0.41, 0.115, 0.59, 0.115);
            o.line(0.5, 0.57, 0.62, 0.43);
        }
        21 => {
            // gear
            for k in 0..8 {
                let a = 45.0 * k as f32;
                let pts = [(0.33_f32, a - 17.0), (0.45, a - 9.5), (0.45, a + 9.5), (0.33, a + 17.0)];
                for (j, (r, ad)) in pts.iter().enumerate() {
                    let (s, c) = unsafe { (sinf(deg(*ad)), cosf(deg(*ad))) };
                    let (x, y) = (0.5 + r * c, 0.5 + r * s);
                    if k == 0 && j == 0 {
                        o.m(x, y);
                    } else {
                        o.l(x, y);
                    }
                }
            }
            o.z();
            o.circle(0.5, 0.5, 0.15, true);
        }
        22 => {
            // charging bolt
            o.m(0.58, 0.04);
            o.l(0.22, 0.56);
            o.l(0.46, 0.56);
            o.l(0.40, 0.96);
            o.l(0.78, 0.42);
            o.l(0.54, 0.42);
            o.z();
        }
        23 => {
            o.line(0.27, 0.27, 0.73, 0.73);
            o.line(0.73, 0.27, 0.27, 0.73);
        }
        24 => {
            // bell
            o.m(0.5, 0.10);
            o.c(0.30, 0.10, 0.24, 0.26, 0.24, 0.44);
            o.l(0.24, 0.60);
            o.l(0.14, 0.74);
            o.l(0.86, 0.74);
            o.l(0.76, 0.60);
            o.l(0.76, 0.44);
            o.c(0.76, 0.26, 0.70, 0.10, 0.5, 0.10);
            o.z();
            o.circle(0.5, 0.845, 0.07, false);
        }
        25 => {
            // music note
            o.rrect(0.555, 0.14, 0.625, 0.72, 0.02, false);
            o.m(0.555, 0.14);
            o.l(0.82, 0.21);
            o.l(0.82, 0.36);
            o.l(0.555, 0.29);
            o.z();
            o.circle(0.47, 0.72, 0.145, false);
        }
        27 => {
            // power
            o.arc(0.5, 0.54, 0.36, -56.0, 292.0, true);
            o.line(0.5, 0.10, 0.5, 0.50);
        }
        28 => {
            // screen mirroring: one screen in front of another
            o.rrect(0.30, 0.40, 0.94, 0.85, 0.09, false);
            o.m(0.16, 0.62);
            o.c(0.10, 0.62, 0.06, 0.58, 0.06, 0.52);
            o.l(0.06, 0.26);
            o.c(0.06, 0.20, 0.10, 0.16, 0.16, 0.16);
            o.l(0.60, 0.16);
            o.c(0.66, 0.16, 0.70, 0.20, 0.70, 0.26);
        }
        _ => {
            // 26: cellular bars
            for k in 0..4 {
                let x = 0.12 + 0.2 * k as f32;
                o.rrect(x, 0.70 - 0.17 * k as f32, x + 0.14, 0.86, 0.03, false);
            }
        }
    }
}

/// Order notifications: bucket ascending, then app groups by their newest member,
/// then newest first inside a group. Stable, allocation free, n ≤ MAXS.
fn sort_notifs(n: usize, bucket: &[i32], pkg: &[i32], when: &[i64], order: &mut [i32]) {
    let mut gmax = [0i64; MAXS];
    for i in 0..n {
        let mut m = when[i];
        for j in 0..n {
            if bucket[j] == bucket[i] && pkg[j] == pkg[i] && when[j] > m {
                m = when[j];
            }
        }
        gmax[i] = m;
    }
    let less = |a: usize, b: usize| -> bool {
        if bucket[a] != bucket[b] {
            return bucket[a] < bucket[b];
        }
        if gmax[a] != gmax[b] {
            return gmax[a] > gmax[b];
        }
        if pkg[a] != pkg[b] {
            return pkg[a] < pkg[b];
        }
        if when[a] != when[b] {
            return when[a] > when[b];
        }
        a < b
    };
    for i in 0..n {
        order[i] = i as i32;
    }
    for i in 1..n {
        let v = order[i];
        let mut j = i;
        while j > 0 && less(v as usize, order[j - 1] as usize) {
            order[j] = order[j - 1];
            j -= 1;
        }
        order[j] = v;
    }
}

/// Frosted-glass backdrop: three box-blur passes (a close gaussian approximation) followed
/// by a vibrancy boost, run once on a tiny downscaled screenshot. Pure function of its
/// buffers, so it is safe to call off the UI thread.
const FROST_MAX: usize = 16384;

fn frost(px: &mut [u32], w: usize, h: usize, r: usize, tmp: &mut [u32]) {
    blur3(px, tmp, w, h, r);
    // Vibrancy: push chroma away from luma so colour survives the dark scrim, like iOS.
    for p in px.iter_mut() {
        let (r8, g8, b8) = (((*p >> 16) & 255) as i32, ((*p >> 8) & 255) as i32, (*p & 255) as i32);
        let l = (r8 * 77 + g8 * 150 + b8 * 29) >> 8;
        let f = |c: i32| -> u32 {
            let v = l + ((c - l) * 26 >> 4); // x1.625
            (if v < 0 { 0 } else if v > 255 { 255 } else { v }) as u32
        };
        *p = 0xFF00_0000 | (f(r8) << 16) | (f(g8) << 8) | f(b8);
    }
}

/// The vignette that sits on the frost: alpha and colour at 0, 55 and 100 % of the radius.
const VIGNETTE: [(f32, [f32; 4]); 3] = [
    (0.0, [0x54 as f32, 0x0E as f32, 0x13 as f32, 0x22 as f32]),
    (0.55, [0x70 as f32, 0x08 as f32, 0x0A as f32, 0x12 as f32]),
    (1.0, [0x98 as f32, 0x04 as f32, 0x05 as f32, 0x08 as f32]),
];

/// Lays the vignette into the frost itself. Drawn on top of it, it was a second blended pass over
/// the whole screen on every frame; this way the backdrop is one opaque picture.
fn vignette(px: &mut [u32], w: usize, h: usize) {
    let (cx, cy) = (w as f32 * 0.5, h as f32 * 0.30);
    let rad = w.max(h) as f32 * 0.78;
    for y in 0..h {
        for x in 0..w {
            let (dx, dy) = (x as f32 + 0.5 - cx, y as f32 + 0.5 - cy);
            let t = clampf(sqrt(dx * dx + dy * dy) / rad, 0.0, 1.0);
            let (a, b) = if t < VIGNETTE[1].0 { (&VIGNETTE[0], &VIGNETTE[1]) } else { (&VIGNETTE[1], &VIGNETTE[2]) };
            let k = (t - a.0) / (b.0 - a.0);
            let v = |i: usize| a.1[i] + (b.1[i] - a.1[i]) * k;
            let al = v(0) / 255.0;
            let p = &mut px[y * w + x];
            let mix = |sh: u32, i: usize| -> u32 { (((*p >> sh) & 255) as f32 * (1.0 - al) + v(i) * al + 0.5) as u32 };
            *p = 0xFF00_0000 | (mix(16, 1) << 16) | (mix(8, 2) << 8) | mix(0, 3);
        }
    }
}

/// Average `src` (tightly described by stride, in RGBA byte order) down to `fw` x `fh` ARGB.
fn downsample(src: &[u8], w: usize, h: usize, stride: usize, dst: &mut [u32], fw: usize, fh: usize) {
    for oy in 0..fh {
        let (y0, y1) = (oy * h / fh, ((oy + 1) * h / fh).max(oy * h / fh + 1).min(h));
        let ys = ((y1 - y0) / 4).max(1);
        for ox in 0..fw {
            let (x0, x1) = (ox * w / fw, ((ox + 1) * w / fw).max(ox * w / fw + 1).min(w));
            let xs = ((x1 - x0) / 4).max(1);
            let (mut r, mut g, mut b, mut n) = (0u32, 0u32, 0u32, 0u32);
            let mut y = y0;
            while y < y1 {
                let mut x = x0;
                while x < x1 {
                    let i = (y * stride + x) * 4;
                    r += src[i] as u32;
                    g += src[i + 1] as u32;
                    b += src[i + 2] as u32;
                    n += 1;
                    x += xs;
                }
                y += ys;
            }
            dst[oy * fw + ox] = 0xFF00_0000 | ((r / n) << 16) | ((g / n) << 8) | (b / n);
        }
    }
}

#[repr(C)]
struct AhbDesc {
    width: u32,
    height: u32,
    layers: u32,
    format: u32,
    usage: u64,
    stride: u32,
    rfu0: u32,
    rfu1: u64,
}

#[cfg(target_os = "android")]
#[link(name = "android")]
extern "C" {
    fn AHardwareBuffer_fromHardwareBuffer(env: Env, obj: Obj) -> *mut c_void;
    fn AHardwareBuffer_describe(buf: *const c_void, desc: *mut AhbDesc);
    fn AHardwareBuffer_lock(buf: *mut c_void, usage: u64, fence: i32, rect: *const c_void, out: *mut *mut c_void) -> i32;
    fn AHardwareBuffer_unlock(buf: *mut c_void, fence: *mut i32) -> i32;
}

/// Map a screenshot's gralloc buffer for CPU reading and hand its pixels to `f`. This is why
/// the idle process never needs a GPU context: no Bitmap, no HWUI readback, no big copy.
#[cfg(target_os = "android")]
unsafe fn with_screen<R>(env: Env, hb: Obj, f: impl FnOnce(&[u8], usize, usize, usize) -> R) -> Option<R> {
    if hb.is_null() {
        return None;
    }
    let buf = AHardwareBuffer_fromHardwareBuffer(env, hb);
    if buf.is_null() {
        return None;
    }
    let mut d = AhbDesc { width: 0, height: 0, layers: 0, format: 0, usage: 0, stride: 0, rfu0: 0, rfu1: 0 };
    AHardwareBuffer_describe(buf, &mut d);
    // RGBA_8888 (1) / RGBX_8888 (2) only; anything exotic falls back to the plain scrim.
    if (d.format != 1 && d.format != 2) || d.width == 0 || d.height == 0 || d.stride < d.width {
        return None;
    }
    let mut p: *mut c_void = ptr::null_mut();
    if AHardwareBuffer_lock(buf, 2 /* CPU_READ_RARELY */, -1, ptr::null(), &mut p) != 0 || p.is_null() {
        return None;
    }
    let (w, h, stride) = (d.width as usize, d.height as usize, d.stride as usize);
    let r = f(core::slice::from_raw_parts(p as *const u8, stride * h * 4), w, h, stride);
    AHardwareBuffer_unlock(buf, ptr::null_mut());
    Some(r)
}

#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeFrostBuffer(
    env: Env,
    _c: Obj,
    hb: Obj,
    out: Obj,
    fw: i32,
    fh: i32,
    radius: i32,
) -> i32 {
    let n = (fw as usize).wrapping_mul(fh as usize);
    if fw <= 0 || fh <= 0 || radius < 1 || n > FROST_MAX || alen(env, out) < n {
        return 0;
    }
    let mut px = [0u32; FROST_MAX];
    let ok = with_screen(env, hb, |src, w, h, stride| downsample(src, w, h, stride, &mut px[..n], fw as usize, fh as usize));
    if ok.is_none() {
        return 0;
    }
    let mut tmp = [0u32; FROST_MAX];
    frost(&mut px[..n], fw as usize, fh as usize, radius as usize, &mut tmp[..n]);
    vignette(&mut px[..n], fw as usize, fh as usize);
    let set: unsafe extern "C" fn(Env, Obj, i32, i32, *const u32) = vt(env, SET_INT_ARRAY_REGION);
    set(env, out, 0, n as i32, px.as_ptr());
    1
}

/// Samples the strip behind the status bar straight out of the screenshot buffer.
/// Returns 1 (dark glyphs), 0 (light glyphs) or -1 if the buffer could not be read.
#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeBarTintBuffer(
    env: Env,
    _c: Obj,
    hb: Obj,
    sb: i32,
    logical_w: i32,
    was_dark: i32,
    island: i32,
) -> i32 {
    // The outer four first: the others are under the Island when there is one.
    const XS: [f32; 8] = [0.03, 0.075, 0.925, 0.97, 0.315, 0.36, 0.64, 0.685];
    let xs = if island != 0 { &XS[..4] } else { &XS[..] };
    let r = with_screen(env, hb, |src, w, h, stride| {
        let k = w as f32 / maxf(logical_w as f32, 1.0);
        let mut px = [0i32; 16];
        let mut n = 0;
        for row in [0.42_f32, 0.82] {
            let y = ((sb as f32 * row * k) as usize).min(h - 1);
            for fx in xs {
                let x = ((*fx * w as f32) as usize).min(w - 1);
                let i = (y * stride + x) * 4;
                px[n] = (0xFF00_0000u32 | ((src[i] as u32) << 16) | ((src[i + 1] as u32) << 8) | src[i + 2] as u32) as i32;
                n += 1;
            }
        }
        bar_tint(&px[..n], was_dark != 0)
    });
    match r {
        Some(true) => 1,
        Some(false) => 0,
        None => -1,
    }
}

// ───────────────────────────── JNI ─────────────────────────────
// ───────────────────────── liquid edge mesh ─────────────────────────
//
// The curtain's edge is drawn as two small triangle grids so the GPU does all of it: no path
// rasterisation, no clip mask. Grid 1 (blended DST_OUT) erases everything below the edge with a
// 1.5 px feather. Grid 2 is the glass lip itself: light pooling along the inside of the edge, a
// specular hairline that flares where the finger stretches the drop, and the soft shadow the
// lip casts on the screen below.

pub const MESH_N: usize = 32;
pub const MESH_ER: usize = 3;
pub const MESH_GR: usize = 8;
pub const MESH_COLS: usize = MESH_N + 1;
pub const MESH_EV: usize = MESH_COLS * MESH_ER;
pub const MESH_GV: usize = MESH_COLS * MESH_GR;

impl Engine {
    /// Height of the liquid edge at screen x: flat-bottomed under the finger, easing up to
    /// `sag` above it 0.8 screen widths away.
    fn edge_y(&self, x: f32) -> f32 {
        let r = minf(absf(x - self.edge_x.x) / (0.8 * self.w), 1.0);
        self.e_low - self.e_sag * r * r * (3.0 - 2.0 * r)
    }

    fn edge_mesh(
        &self,
        ve: &mut [f32; MESH_EV * 2],
        ce: &mut [u32; MESH_EV],
        vg: &mut [f32; MESH_GV * 2],
        cg: &mut [u32; MESH_GV],
    ) {
        let d = self.d;
        // (offset from the edge in dp, base alpha, extra alpha at the hot spot, rgb)
        const G: [(f32, f32, f32, u32); MESH_GR] = [
            (-48.0, 0.0, 0.0, 0xFFFFFF),
            (-16.0, 22.0, 14.0, 0xFFFFFF),
            (-4.0, 52.0, 40.0, 0xFFFFFF),
            (-1.3, 110.0, 60.0, 0xFFFFFF),
            (0.0, 190.0, 65.0, 0xFFFFFF),
            (1.1, 70.0, 0.0, 0x000000),
            (9.0, 34.0, 0.0, 0x000000),
            (36.0, 0.0, 0.0, 0x000000),
        ];
        let reach = 120.0 * d;
        for i in 0..MESH_COLS {
            let x = self.w * i as f32 / MESH_N as f32;
            let y = self.edge_y(x);
            let u = (x - self.edge_x.x) / reach;
            let hs = self.e_hot * unsafe { expf(-u * u) };
            let e: [(f32, u32); MESH_ER] =
                [(y - 0.75, 0x0000_0000), (y + 0.75, 0xFF00_0000), (self.e_low + 2.0, 0xFF00_0000)];
            for (r, p) in e.iter().enumerate() {
                let k = r * MESH_COLS + i;
                ve[k * 2] = x;
                ve[k * 2 + 1] = p.0;
                ce[k] = p.1;
            }
            for (r, g) in G.iter().enumerate() {
                let a = clampf(g.1 + g.2 * hs, 0.0, 255.0) as u32;
                let k = r * MESH_COLS + i;
                vg[k * 2] = x;
                vg[k * 2 + 1] = y + g.0 * d;
                cg[k] = (a << 24) | g.3;
            }
        }
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeEdgeMesh(
    env: Env,
    _c: Obj,
    erase_v: Obj,
    erase_c: Obj,
    lip_v: Obj,
    lip_c: Obj,
) {
    let mut ve = [0.0f32; MESH_EV * 2];
    let mut ce = [0u32; MESH_EV];
    let mut vg = [0.0f32; MESH_GV * 2];
    let mut cg = [0u32; MESH_GV];
    eng().edge_mesh(&mut ve, &mut ce, &mut vg, &mut cg);
    set_region(env, erase_v, SET_FLOAT_ARRAY_REGION, &ve);
    set_region(env, erase_c, SET_INT_ARRAY_REGION, &ce);
    set_region(env, lip_v, SET_FLOAT_ARRAY_REGION, &vg);
    set_region(env, lip_c, SET_INT_ARRAY_REGION, &cg);
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeInit(
    env: Env,
    _c: Obj,
    w: f32,
    h: f32,
    d: f32,
    sb: f32,
    info: Obj,
) {
    let e = eng();
    e.init(w, h, d, sb);
    set_region(env, info, SET_FLOAT_ARRAY_REGION, &e.info);
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeTouch(
    _env: Env,
    _c: Obj,
    src: i32,
    action: i32,
    x: f32,
    y: f32,
    t: i64,
) -> i32 {
    eng().touch(src, action, x, y, t)
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeFrame(env: Env, _c: Obj, ns: i64, out: Obj) -> i32 {
    let mut buf = [0.0f32; OUT_LEN];
    let flags = eng().frame(ns, &mut buf);
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &buf);
    flags
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeOpen(_env: Env, _c: Obj, side: i32) {
    let e = eng();
    let pg = if side == 2 { 1.0 } else { 0.0 };
    if e.progress.x < 0.05 {
        e.page.snap(pg);
        e.scroll = 0.0;
    } else {
        e.page.t = pg;
    }
    if e.mode != M_EDGE {
        e.mode = M_NONE;
    }
    if e.progress.x < 0.02 {
        let x = e.w * if side == 2 { 0.78 } else { 0.22 };
        e.edge_x.snap(x);
        e.sag.v += 3.0;
    }
    e.progress.t = 1.0;
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeClose(_env: Env, _c: Obj, instant: i32) {
    let e = eng();
    e.release_press();
    e.focus_close(instant != 0);
    e.mode = M_NONE;
    e.sheen_a.t = 0.0;
    e.progress.t = 0.0;
    if instant != 0 {
        e.progress.snap(0.0);
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeLongPress(_env: Env, _c: Obj) -> i32 {
    eng().long_press()
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeFocusOpen(_env: Env, _c: Obj, id: i32, rows: i32) {
    eng().focus_open(id, rows);
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeFocusClose(_env: Env, _c: Obj) {
    eng().focus_close(false);
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeSetActive(
    _env: Env,
    _c: Obj,
    id: i32,
    on: i32,
    instant: i32,
) {
    if id >= 0 && (id as usize) < N_EL {
        eng().dirty = true;
        let g = &mut eng().els[id as usize].glow;
        g.t = if on != 0 { 1.0 } else { 0.0 };
        if instant != 0 {
            g.snap(g.t);
        }
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeSetSlider(
    _env: Env,
    _c: Obj,
    s: i32,
    v: f32,
    instant: i32,
) {
    if (0..2).contains(&s) {
        let e = eng();
        if e.mode == M_SLIDER && e.target as usize == BRIGHT + s as usize {
            return; // the finger owns it right now
        }
        e.dirty = true;
        let sp = &mut e.sl_val[s as usize];
        sp.t = clampf(v, 0.0, 1.0);
        if instant != 0 {
            sp.snap(sp.t);
        }
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeSetCards(
    env: Env,
    _c: Obj,
    n: i32,
    ids: Obj,
    hs: Obj,
    flags: Obj,
    animate: i32,
) {
    let mut i = [0i32; MAXN];
    let mut h = [0f32; MAXN];
    let mut f = [0i32; MAXN];
    let a = get_region(env, ids, GET_INT_ARRAY_REGION, &mut i);
    let b = get_region(env, hs, GET_FLOAT_ARRAY_REGION, &mut h);
    let c = get_region(env, flags, GET_INT_ARRAY_REGION, &mut f);
    let n = (if n < 0 { 0 } else { n as usize }).min(a).min(b).min(c);
    eng().set_cards(n, &i, &h, &f, animate != 0);
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativePollDismiss(_env: Env, _c: Obj, out: Obj) -> i32 {
    let e = eng();
    let n = set_region(_env, out, SET_INT_ARRAY_REGION, &e.dq[..e.dq_n]);
    e.dq_n = 0;
    n as i32
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeClearAll(_env: Env, _c: Obj) {
    eng().clear_all();
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeSquirclePath(
    env: Env,
    _c: Obj,
    w: f32,
    h: f32,
    r: f32,
    out: Obj,
) -> i32 {
    let mut o = W::new();
    squircle(w, h, r, &mut o);
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &o.b[..o.n]) as i32
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeIconPath(env: Env, _c: Obj, id: i32, out: Obj) -> i32 {
    let mut o = W::new();
    icon(id, &mut o);
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &o.b[..o.n]) as i32
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeSortNotifications(
    env: Env,
    _c: Obj,
    n: i32,
    bucket: Obj,
    pkg: Obj,
    when: Obj,
    order: Obj,
) {
    let mut b = [0i32; MAXS];
    let mut p = [0i32; MAXS];
    let mut w = [0i64; MAXS];
    let mut o = [0i32; MAXS];
    let n = (if n < 0 { 0 } else { n as usize })
        .min(get_region(env, bucket, GET_INT_ARRAY_REGION, &mut b))
        .min(get_region(env, pkg, GET_INT_ARRAY_REGION, &mut p))
        .min(get_region(env, when, GET_LONG_ARRAY_REGION, &mut w));
    sort_notifs(n, &b, &p, &w, &mut o);
    set_region(env, order, SET_INT_ARRAY_REGION, &o[..n]);
}

/// Dark glyphs or light ones, by the median: a few samples that hit a glyph or an icon do not count.
fn bar_tint(px: &[i32], was_dark: bool) -> bool {
    let n = px.len().min(16);
    if n == 0 {
        return was_dark;
    }
    let mut l = [0i32; 16];
    for i in 0..n {
        let p = px[i] as u32;
        let v = ((((p >> 16) & 255) * 77 + ((p >> 8) & 255) * 150 + (p & 255) * 29) >> 8) as i32;
        let mut j = i;
        while j > 0 && l[j - 1] > v {
            l[j] = l[j - 1];
            j -= 1;
        }
        l[j] = v;
    }
    let mid = l[(n - 1) / 2];
    if was_dark { mid > 140 } else { mid > 176 }
}

/// Perceptual brightness curve. dir 0: slider 0..1 -> setting 0..1, dir 1: inverse.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeCurve(_env: Env, _c: Obj, dir: i32, v: f32) -> f32 {
    let v = clampf(v, 0.0, 1.0);
    powf(v, if dir == 0 { 1.7 } else { 1.0 / 1.7 })
}

// ───────────────────────────── host tests ─────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;

    fn fresh() -> Engine {
        let mut e = ENGINE0;
        e.init(540.0, 1200.0, 1.40625, 58.0);
        e
    }

    fn run(e: &mut Engine, ns: &mut i64, max: usize) -> (i32, [f32; OUT_LEN]) {
        let mut out = [0.0; OUT_LEN];
        let mut fl = 0;
        for _ in 0..max {
            *ns += 11_111_111;
            fl = e.frame(*ns, &mut out);
            if fl & F_ANIM == 0 {
                break;
            }
        }
        (fl, out)
    }

    #[test]
    fn spring_converges_both_regimes() {
        for z in [1.0, 0.4] {
            let mut s = Sp { x: 0.0, v: 0.0, t: 1.0 };
            let mut n = 0;
            while s.step(1.0 / 90.0, 20.0, z, 0.0005) {
                n += 1;
                assert!(n < 400, "never settled");
                assert!(s.x.is_finite() && s.x < 1.6);
            }
            assert_eq!(s.x, 1.0);
        }
        // huge dt must not explode
        let mut s = Sp { x: 0.0, v: 900.0, t: 1.0 };
        s.step(0.5, 30.0, 0.3, 0.001);
        assert!(s.x.is_finite() && s.x.abs() < 50.0);
    }

    #[test]
    fn layout_fits_portrait_and_landscape() {
        for (w, h, sb) in [(540.0, 1200.0, 58.0), (1200.0, 540.0, 34.0), (720.0, 1600.0, 58.0)] {
            let mut e = ENGINE0;
            e.init(w, h, 1.40625, sb);
            for i in 0..CLEAR {
                let el = &e.els[i];
                assert!(el.w > 8.0 && el.h > 8.0, "el {i} degenerate");
                assert!(el.x >= 0.0 && el.x + el.w <= w + 0.5, "el {i} x out {w}x{h}");
                // only the two corner buttons are up beside the camera
                let top = if i == SETT || i == POWER { 0.0 } else { sb };
                assert!(el.y >= top && el.y + el.h <= h + 0.5, "el {i} y out {w}x{h}: {} {}", el.y, el.h);
                let grid = e.els[POD].y / h;
                assert!(h < w || (0.11..0.14).contains(&grid), "neither stuck to the top nor adrift: {grid}");
                for j in 0..i {
                    let o = &e.els[j];
                    let inside = j == POD && i <= BT || j == MEDIA && i <= NEXT;
                    let apart = el.x >= o.x + o.w - 0.5 || o.x >= el.x + el.w - 0.5
                        || el.y >= o.y + o.h - 0.5 || o.y >= el.y + el.h - 0.5;
                    assert!(inside || apart, "{i} lies on {j} at {w}x{h}");
                }
            }
        }
    }

    #[test]
    fn edge_drag_opens_tap_toggles_swipe_up_closes() {
        let mut e = fresh();
        let mut ns = 0i64;
        assert_eq!(e.touch(2, 0, 420.0, 20.0, 0), 0);
        let mut opened = false;
        for k in 1..=20 {
            let ev = e.touch(2, 2, 420.0, 20.0 + 14.0 * k as f32, k * 11);
            if ev >> 24 == 1 {
                assert_eq!(ev & 0xff, 2);
                opened = true;
            }
        }
        assert!(opened);
        // the glass edge hangs just below the fingertip (finger at y=300)
        let mut out = [0.0; OUT_LEN];
        ns += 11_111_111;
        e.frame(ns, &mut out);
        let low = out[0] * e.travel;
        assert!(low > 300.0 && low < 360.0, "edge should sit under the finger: {low}");
        assert!(out[31] == 1.0 && out[28] < low && (out[30] - low).abs() < 0.01);
        // the mesh: the edge's lowest point is under the finger, sides trail above it
        let mut ev = [0.0f32; MESH_EV * 2];
        let mut mc = [0u32; MESH_EV];
        let mut mv = [0.0f32; MESH_GV * 2];
        let mut gc = [0u32; MESH_GV];
        e.edge_mesh(&mut ev, &mut mc, &mut mv, &mut gc);
        let rim = 4 * MESH_COLS;
        let (mut lo, mut lo_x) = (0.0f32, 0.0f32);
        for i in 0..MESH_COLS {
            let (x, y) = (mv[(rim + i) * 2], mv[(rim + i) * 2 + 1]);
            assert!(y <= low + 0.01 && y >= out[28] - 0.01);
            assert!(gc[rim + i] >> 24 >= 190, "rim hairline must be bright");
            assert_eq!(mc[i], 0, "erase feather starts transparent");
            assert_eq!(mc[MESH_COLS + i] >> 24, 255);
            if y > lo {
                lo = y;
                lo_x = x;
            }
        }
        assert!((lo - low).abs() < 2.0 && (lo_x - 420.0).abs() < 40.0, "low point {lo_x},{lo}");
        assert_eq!(ev[0], 0.0);
        assert_eq!(ev[(MESH_COLS - 1) * 2], 540.0);
        e.touch(2, 1, 420.0, 300.0, 225);
        let (fl, out) = run(&mut e, &mut ns, 400);
        assert_eq!(fl & F_CLOSED, 0);
        assert!((out[0] - 1.0).abs() < 1e-3 && out[1] == 1.0);

        // tap the Wi-Fi tile
        let el = e.els[WIFI];
        let (x, y) = (el.x + el.w / 2.0, el.y + el.h / 2.0);
        assert_eq!(e.touch(0, 0, x, y, 1000), EV_PRESS | WIFI as i32);
        assert_eq!(e.touch(0, 1, x, y, 1060), EV_TAP | WIFI as i32);
        // inert pod padding does nothing, and does not close
        let pod = e.els[POD];
        e.touch(0, 0, pod.x + 2.0, pod.y + 2.0, 1100);
        assert_eq!(e.touch(0, 1, pod.x + 2.0, pod.y + 2.0, 1150), 0);
        assert_eq!(e.progress.t, 1.0);

        // slider: drag up past 100 % stretches, release springs back
        let sl = e.els[VOL];
        let (sx, sy) = (sl.x + sl.w / 2.0, sl.y + sl.h * 0.5);
        e.touch(0, 0, sx, sy, 2000);
        let ev = e.touch(0, 2, sx, sy - 600.0, 2050);
        assert_eq!(ev >> 24, 4);
        assert_eq!(ev & 0xffff, 10000);
        assert!(e.sl_st[1].x > 10.0);
        let mut out = [0.0; OUT_LEN];
        ns += 11_111_111;
        e.frame(ns, &mut out);
        assert!(out[14] > 1.02 && out[13] < 1.0 && out[15] == 1.0);
        assert_eq!(e.touch(0, 1, sx, sy - 600.0, 2100) >> 24, 5);
        let (_, out) = run(&mut e, &mut ns, 600);
        assert!((out[14] - 1.0).abs() < 1e-3);

        // swipe up from the background closes
        e.touch(0, 0, 270.0, 1150.0, 3000);
        for k in 1..=12 {
            e.touch(0, 2, 270.0, 1150.0 - 30.0 * k as f32, 3000 + k * 11);
        }
        e.touch(0, 1, 270.0, 790.0, 3140);
        let (fl, out) = run(&mut e, &mut ns, 600);
        assert_ne!(fl & F_CLOSED, 0);
        assert!(out[0] <= 0.001);
    }

    fn opened() -> (Engine, i64) {
        let mut e = fresh();
        let mut ns = 0i64;
        e.page.snap(1.0);
        e.progress.t = 1.0;
        run(&mut e, &mut ns, 600);
        (e, ns)
    }

    #[test]
    fn long_press_grows_a_focus_card_instead_of_tapping() {
        let (mut e, mut ns) = opened();
        let el = e.els[WIFI];
        let (x, y) = (el.x + el.w / 2.0, el.y + el.h / 2.0);
        assert_eq!(e.long_press(), -1, "nothing is pressed");
        assert_eq!(e.touch(0, 0, x, y, 1000), EV_PRESS | WIFI as i32);
        assert_eq!(e.long_press(), WIFI as i32);
        e.focus_open(WIFI as i32, 2);
        // first frame: the card still is the tile
        let mut out = [0.0; OUT_LEN];
        ns += 11_111_111;
        assert_ne!(e.frame(ns, &mut out) & F_FOCUS, 0);
        let fb = FOCUS_BASE;
        assert!(out[fb] == 1.0 && out[fb + 3] < el.w * 1.6 && out[fb + 6] < 0.3, "starts at the tile");
        // it overshoots on the way (liquid wobble) and settles exactly on the card rect
        let mut peak = 0.0f32;
        for k in 0..40 {
            ns += 11_111_111;
            let fl = e.frame(ns, &mut out);
            // only the card moves: the tile layer underneath must not be repainted for it
            assert_eq!(fl & F_CONTENT, 0, "tile layer repainted on grow frame {k}");
            assert_ne!(fl & F_FOCUS, 0);
            assert!(out[fb + 6] <= 1.0, "the grid steps back without overshoot");
            peak = peak.max(out[fb + 3] / out[fb + 9]);
        }
        assert!(peak > 1.02 && peak < 1.2, "width overshoot {peak}");
        let (_, out) = run(&mut e, &mut ns, 600);
        let (cx, cy, cw, ch) = (out[fb + 1], out[fb + 2], out[fb + 3], out[fb + 4]);
        assert!((cw - out[fb + 9]).abs() < 0.5 && (ch - out[fb + 10]).abs() < 0.5);
        assert!(cx >= 0.0 && cx + cw <= 540.0 && cy >= e.sb && cy + ch <= 1200.0, "card on screen");
        assert!(cx <= x && cx + cw >= x && cy <= y && cy + ch >= y, "card covers its tile");
        assert!(e.f_rows == 2 && (out[fb + 13] - cx).abs() < 0.5 && (out[fb + 14] - cy).abs() < 0.5);
        assert_eq!(out[fb + 6], 1.0);
        // letting go of the long press is not a tap and keeps the card
        assert_eq!(e.touch(0, 1, x, y, 1600), 0);
        assert!(e.f_id == WIFI as i32 && e.f_w.t == 1.0);

        // sliding the still-down finger onto a row and lifting picks it
        let (mut e2, mut ns2) = (e, ns);
        let ry = cy + out[fb + 11] + out[fb + 12] * 1.5;
        e2.touch(0, 0, cx + cw / 2.0, ry, 2000);
        assert_eq!(e2.touch(0, 1, cx + cw / 2.0, ry, 2050), EV_FOCUS | 1);
        assert!(e2.f_id >= 0, "choosing a row leaves the card to Java");
        // header is not a row
        assert_eq!(e2.touch(0, 0, cx + cw / 2.0, cy + 10.0, 2100), 0);
        assert_eq!(e2.touch(0, 1, cx + cw / 2.0, cy + 10.0, 2150), 0);
        assert!(e2.f_w.t == 1.0);
        // a tap outside pours it back into the tile, without closing the shade or tapping tiles
        let bt = e2.els[BT];
        assert!(!e2.focus_inside(270.0, 1150.0));
        assert_eq!(e2.touch(0, 0, 270.0, 1150.0, 2200), 0);
        assert_eq!(e2.touch(0, 1, 270.0, 1150.0, 2250), 0);
        assert!(e2.f_w.t == 0.0 && e2.progress.t == 1.0);
        let (fl, out) = run(&mut e2, &mut ns2, 600);
        assert!(e2.f_id == -1 && out[fb] == 0.0 && fl & F_CLOSED == 0);
        // and the grid is live again
        let (bx, by) = (bt.x + bt.w / 2.0, bt.y + bt.h / 2.0);
        assert_eq!(e2.touch(0, 0, bx, by, 3000), EV_PRESS | BT as i32);
        assert_eq!(e2.touch(0, 1, bx, by, 3050), EV_TAP | BT as i32);
    }

    #[test]
    fn resting_finger_does_not_pick_a_row_and_sliders_only_focus_when_still() {
        let (mut e, mut ns) = opened();
        let el = e.els[FLASH];
        let (x, y) = (el.x + el.w / 2.0, el.y + el.h / 2.0);
        e.touch(0, 0, x, y, 0);
        assert_eq!(e.long_press(), FLASH as i32);
        e.focus_open(FLASH as i32, 4);
        run(&mut e, &mut ns, 600);
        // jitter under the slop, then lift: nothing chosen even if a row is under the finger
        assert_eq!(e.touch(0, 2, x + 3.0, y + 3.0, 700), 0);
        assert_eq!(e.touch(0, 1, x + 3.0, y + 3.0, 720), 0);
        assert!(e.f_id == FLASH as i32);
        // closing the shade drops the card with it
        e.focus_close(true);
        assert_eq!(e.f_id, -1);

        // a slider that has been dragged is a drag, not a long press
        let sl = e.els[BRIGHT];
        let (sx, sy) = (sl.x + sl.w / 2.0, sl.y + sl.h / 2.0);
        e.sl_val[0].snap(0.5);
        e.touch(0, 0, sx, sy, 1000);
        e.touch(0, 2, sx, sy - 60.0, 1050);
        assert_eq!(e.long_press(), -1);
        e.touch(0, 1, sx, sy - 60.0, 1100);
        // one that only trembled is, and its value goes back to where it was grabbed
        e.sl_val[0].snap(0.5);
        e.touch(0, 0, sx, sy, 2000);
        e.touch(0, 2, sx, sy - 4.0, 2050);
        assert!(e.sl_val[0].x > 0.5);
        let r = e.long_press();
        assert_eq!(r & 0xff, BRIGHT as i32);
        assert_eq!(r >> 8, 5000);
        assert_eq!(e.sl_val[0].x, 0.5);
        assert_eq!(e.touch(0, 1, sx, sy - 4.0, 2500), 0, "no slider event after the long press");
    }

    #[test]
    fn cards_swipe_dismiss_and_clear_all() {
        let mut e = fresh();
        let mut ns = 0i64;
        e.set_cards(3, &[11, 22, 33], &[100.0, 100.0, 100.0], &[1, 0, 1], false);
        e.page.snap(0.0);
        e.progress.snap(1.0);
        run(&mut e, &mut ns, 10);
        let y0 = e.cards[0].y.x + 50.0;
        e.touch(0, 0, 270.0, y0, 0);
        for k in 1..=10 {
            e.touch(0, 2, 270.0 + 30.0 * k as f32, y0, k * 11);
        }
        e.touch(0, 1, 570.0, y0, 115);
        let (fl, _) = run(&mut e, &mut ns, 600);
        assert_ne!(fl & F_DISMISS, 0);
        assert_eq!(e.dq_n, 1);
        assert_eq!(e.dq[0], 11);
        e.dq_n = 0;
        // the non-clearable card rubber-bands and stays
        let y1 = e.cards[1].y.x + 50.0;
        e.touch(0, 0, 270.0, y1, 1000);
        for k in 1..=10 {
            e.touch(0, 2, 270.0 - 30.0 * k as f32, y1, 1000 + k * 11);
        }
        assert!(e.cards[1].dx.x.abs() < 0.25 * e.card_w);
        e.touch(0, 1, -30.0, y1, 1115);
        run(&mut e, &mut ns, 600);
        assert_eq!(e.dq_n, 0);
        assert_eq!(e.cards[1].state, 0);
        // reflowed up into the freed slot
        assert!((e.cards[1].y.x - e.list_top).abs() < 1.0);
        e.clear_all();
        run(&mut e, &mut ns, 900);
        assert_eq!(e.dq_n, 1);
        assert_eq!(e.dq[0], 33);
    }

    #[test]
    fn clear_all_survives_rebuild_without_flickering_remaining_cards() {
        let mut e = fresh();
        let mut ns = 0i64;
        e.set_cards(3, &[1, 2, 3], &[100.0, 100.0, 100.0], &[1, 1, 1], false);
        e.page.snap(0.0);
        e.progress.snap(1.0);
        run(&mut e, &mut ns, 10);
        e.clear_all();
        // Step until the first card finishes flying off and triggers F_DISMISS.
        let mut out = [0f32; OUT_LEN];
        let mut dismissed_first = false;
        for _ in 0..100 {
            ns += 11_111_111;
            let fl = e.frame(ns, &mut out);
            if fl & F_DISMISS != 0 {
                assert_eq!(e.dq_n, 1);
                assert_eq!(e.dq[0], 1);
                e.dq_n = 0;
                dismissed_first = true;
                break;
            }
        }
        assert!(dismissed_first);
        // Java removes card 1 and calls set_cards([2, 3], animate=true) while 2 & 3 are still flying off.
        let dx2_before = e.cards[1].dx.x;
        e.set_cards(2, &[2, 3], &[100.0, 100.0], &[1, 1], true);
        assert_eq!(e.cards[0].state, 1, "card 2 must keep dismissing instead of resetting");
        assert_eq!(e.cards[1].state, 1, "card 3 must keep dismissing instead of resetting");
        assert!((e.cards[0].dx.x - dx2_before).abs() < 0.01);
        // Zero-dt resync writes the new indices cleanly into out[].
        e.frame(ns, &mut out);
        assert!((out[CARD_BASE] - (e.card_x + dx2_before)).abs() < 0.01);
        // Remaining cards finish dismissing cleanly.
        run(&mut e, &mut ns, 900);
        assert_eq!(e.dq_n, 2);
    }

    #[test]
    fn sort_orders_buckets_groups_recency() {
        let bucket = [2, 1, 2, 0, 2];
        let pkg = [7, 3, 9, 5, 7];
        let when = [100i64, 50, 300, 10, 400];
        let mut order = [0i32; 5];
        sort_notifs(5, &bucket, &pkg, &when, &mut order);
        // ongoing(3) -> messaging(1) -> pkg7 group (newest 400: idx4, idx0) -> pkg9
        assert_eq!(order, [3, 1, 4, 0, 2]);
    }

    #[test]
    fn system_cancel_on_edge_finishes_as_open_and_resting_finger_keeps_sheet() {
        let mut e = fresh();
        let mut ns = 0i64;
        let mut out = [0.0; OUT_LEN];
        e.touch(1, 0, 100.0, 12.0, 0);
        ns += 11_111_111;
        assert_eq!(e.frame(ns, &mut out) & F_CLOSED, 0, "pre-attached sheet must survive a resting finger");
        // system steals the gesture 18 ms in, before any MOVE reached us
        assert_eq!(e.touch(1, 3, 100.0, 12.0, 18), EV_OPEN | 1);
        let (fl, mut out) = run(&mut e, &mut ns, 600);
        assert_eq!(fl & F_CLOSED, 0);
        assert!((out[0] - 1.0).abs() < 1e-3 && out[1] == 0.0);
        // a plain tap on the strip opens nothing and lets the sheet go
        let mut e = fresh();
        e.touch(2, 0, 400.0, 12.0, 0);
        assert_eq!(e.touch(2, 1, 400.0, 12.0, 60), 0);
        assert_ne!(e.frame(11_111_111, &mut out) & F_CLOSED, 0);
    }

    #[test]
    fn frost_blurs_and_stays_opaque() {
        let (w, h) = (68usize, 150usize);
        let mut px = [0xFF000000u32; 68 * 150];
        for y in 70..80 {
            for x in 29..39 {
                px[y * w + x] = 0xFFFFFFFF;
            }
        }
        let mut tmp = [0u32; 68 * 150];
        frost(&mut px, w, h, 3, &mut tmp);
        assert!(px.iter().all(|p| p >> 24 == 0xFF));
        let c = px[75 * w + 34] & 255;
        let edge = px[75 * w + 42] & 255;
        let far = px[75 * w + 60] & 255;
        assert!(c > 60 && c < 255, "centre should soften: {c}");
        assert!(edge > 0 && edge < c, "light should bleed past the block: {edge}");
        assert_eq!(far, 0);
    }

    #[test]
    fn vignette_darkens_outwards_and_stays_opaque() {
        let (w, h) = (68usize, 151usize);
        let mut px = [0xFFFFFFFFu32; 68 * 151];
        vignette(&mut px, w, h);
        assert!(px.iter().all(|p| p >> 24 == 0xFF));
        let red = |x: usize, y: usize| (px[y * w + x] >> 16) & 255;
        let mid = red(34, 45); // 0x54 of 0x0E over white
        assert!((mid as i32 - 176).abs() <= 2, "centre: {mid}");
        assert!(red(34, 100) < mid && red(34, 150) < red(34, 100) && red(34, 150) > 90);
    }

    #[test]
    fn downsample_averages_blocks_and_respects_stride() {
        // 8x4 image stored with stride 10: left half red, right half blue
        let (w, h, stride) = (8usize, 4usize, 10usize);
        let mut src = [0u8; 10 * 4 * 4];
        for y in 0..h {
            for x in 0..w {
                let i = (y * stride + x) * 4;
                if x < 4 { src[i] = 255 } else { src[i + 2] = 255 }
                src[i + 3] = 255;
            }
        }
        let mut dst = [0u32; 2];
        downsample(&src, w, h, stride, &mut dst, 2, 1);
        assert_eq!(dst, [0xFFFF0000, 0xFF0000FF]);
    }

    #[test]
    fn shade_drag_does_not_dirty_the_tile_layer() {
        let mut e = fresh();
        let mut out = [0.0; OUT_LEN];
        e.set_cards(0, &[], &[], &[], false); // what the sheet does on attach
        e.touch(2, 0, 420.0, 20.0, 0);
        e.touch(2, 2, 420.0, 80.0, 11);
        assert_ne!(e.frame(11_111_111, &mut out) & F_CONTENT, 0); // first frame paints
        for k in 2..8 {
            e.touch(2, 2, 420.0, 80.0 + 30.0 * k as f32, 11 * k);
            let fl = e.frame(11_111_111 * k, &mut out);
            assert_eq!(fl & F_CONTENT, 0, "drag frame {k} repainted tiles");
            assert_ne!(fl & F_ANIM, 0);
            assert!(out[31] == 1.0 && out[28] > 0.0 && out[30] > out[28]);
        }
    }

    #[test]
    fn bar_tint_has_hysteresis() {
        let white = [0xFFFFFFFFu32 as i32; 8];
        let black = [0xFF000000u32 as i32; 8];
        let mid = [0xFFA0A0A0u32 as i32; 8]; // luma 160
        assert!(bar_tint(&white, false));
        assert!(!bar_tint(&black, true));
        assert!(!bar_tint(&mid, false));
        assert!(bar_tint(&mid, true));
    }

    #[test]
    fn bar_tint_ignores_stray_samples() {
        let (w, k) = (0xFFFFFFFFu32 as i32, 0xFF000000u32 as i32);
        assert!(bar_tint(&[w, k, w, w, k, w, w, k], false)); // black glyphs on white
        assert!(!bar_tint(&[k, w, k, k, w, k, k, w], true)); // white glyphs on black
        assert!(!bar_tint(&[w, k], true)); // undecided: the light ones carry a shadow
    }

    #[test]
    fn classifier() {
        let d = 1.4;
        assert_eq!(classify(100.0, 2.0, 3.0, 0.0, 0.0, 540.0, d), SW_NONE);
        assert_eq!(classify(100.0, 5.0, 60.0, 0.0, 100.0, 540.0, d), SW_DOWN_LEFT);
        assert_eq!(classify(400.0, 5.0, 60.0, 0.0, 2000.0, 540.0, d), SW_DOWN_RIGHT | SW_FLING);
        assert_eq!(classify(400.0, 5.0, -60.0, 0.0, 0.0, 540.0, d), SW_UP);
        assert_eq!(classify(400.0, -80.0, 6.0, -3000.0, 0.0, 540.0, d), SW_LEFT | SW_FLING);
        assert_eq!(classify(400.0, 80.0, 6.0, 0.0, 0.0, 540.0, d), SW_RIGHT);
    }

    #[test]
    fn geometry_streams_are_well_formed() {
        let mut o = W::new();
        squircle(200.0, 120.0, 36.0, &mut o);
        assert_eq!(o.n, 4 * 17 * 2);
        for k in 0..o.n / 2 {
            let (x, y) = (o.b[2 * k], o.b[2 * k + 1]);
            assert!(x.is_finite() && y.is_finite());
            assert!(x.abs() <= 100.001 && y.abs() <= 60.001);
        }
        for id in 0..N_ICONS {
            let mut o = W::new();
            icon(id, &mut o);
            assert!(o.n > 3 && o.n < 500, "icon {id} size {}", o.n);
            let mut i = 1;
            while i < o.n {
                let op = o.b[i] as i32;
                let args = match op {
                    0 | 1 => 2,
                    2 => 6,
                    3 => 0,
                    4 => 4,
                    5 | 6 => 6,
                    7 => 6,
                    _ => panic!("icon {id}: bad op {op} at {i}"),
                };
                for k in 0..args {
                    assert!(o.b[i + 1 + k].is_finite(), "icon {id} NaN");
                }
                i += 1 + args;
            }
            assert_eq!(i, o.n, "icon {id} stream misaligned");
        }
    }
}
