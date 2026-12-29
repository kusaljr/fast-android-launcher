//! Camera: the computational photography behind CameraActivity. The phone's HAL is LIMITED and
//! has no RAW, so everything here works on YUV_420_888 frames, copied out of the ImageReader
//! planes (row and pixel strides honoured) into tight planar buffers:
//!
//! * a streaming stacker (Night, HDR, Astrophotography): every frame is aligned to the first one
//!   with a coarse-to-fine tile search, weighted against it block by block and pixel by pixel so
//!   movement cannot ghost, and added to one running sum; no burst is ever held in memory;
//! * HDR+ exposure fusion of an EV bracket (Mertens weights, Laplacian pyramid, ghost rejection);
//! * portrait bokeh from the detected face, with an edge-guided matte;
//! * the finish: edge-preserving luma and chroma noise reduction, local tone mapping, the four
//!   colour profiles, halo-free sharpening, and rotation into the Bitmap that Java compresses.
//!
//! No allocator crate: buffers are calloc'd (`Buf`), rows are fanned out over pthreads (`par`).
#![allow(dead_code)]

use crate::sys::*;
use core::ffi::c_void;
use core::ops::{Deref, DerefMut};
use core::sync::atomic::{AtomicI32, AtomicUsize, Ordering::Relaxed};
use core::{mem, ptr, slice};

// ───────────────────────────── runtime ─────────────────────────────

#[cfg_attr(target_os = "android", link(name = "c"))]
extern "C" {
    fn calloc(n: usize, size: usize) -> *mut c_void;
    fn pthread_create(t: *mut usize, attr: *const c_void, f: extern "C" fn(*mut c_void) -> *mut c_void, arg: *mut c_void) -> i32;
    fn pthread_join(t: usize, ret: *mut *mut c_void) -> i32;
    fn sysconf(name: i32) -> isize;
    fn clock_gettime(clock: i32, ts: *mut [i64; 2]) -> i32;
}

/// A zeroed heap array.
pub(crate) struct Buf<T> {
    p: *mut T,
    n: usize,
}
unsafe impl<T: Send> Send for Buf<T> {}
unsafe impl<T: Sync> Sync for Buf<T> {}

impl<T> Buf<T> {
    const fn nil() -> Self {
        Buf { p: ptr::NonNull::dangling().as_ptr(), n: 0 }
    }
    fn new(n: usize) -> Self {
        if n == 0 {
            return Self::nil();
        }
        let p = unsafe { calloc(n, mem::size_of::<T>()) } as *mut T;
        assert!(!p.is_null());
        Buf { p, n }
    }
}
impl<T> Drop for Buf<T> {
    fn drop(&mut self) {
        if self.n != 0 {
            unsafe { free(self.p as *mut c_void) }
        }
    }
}
impl<T> Deref for Buf<T> {
    type Target = [T];
    #[inline]
    fn deref(&self) -> &[T] {
        unsafe { slice::from_raw_parts(self.p, self.n) }
    }
}
impl<T> DerefMut for Buf<T> {
    #[inline]
    fn deref_mut(&mut self) -> &mut [T] {
        unsafe { slice::from_raw_parts_mut(self.p, self.n) }
    }
}

/// An output plane shared by the row workers; each writes only the rows it was handed.
struct W<T>(*mut T, usize);
impl<T> Clone for W<T> {
    fn clone(&self) -> Self {
        *self
    }
}
impl<T> Copy for W<T> {}
unsafe impl<T> Sync for W<T> {}
impl<T> W<T> {
    fn of(s: &mut [T]) -> Self {
        W(s.as_mut_ptr(), s.len())
    }
    #[inline]
    #[allow(clippy::mut_from_ref)]
    unsafe fn sl<'a>(&self, off: usize, len: usize) -> &'a mut [T] {
        assert!(off + len <= self.1);
        slice::from_raw_parts_mut(self.0.add(off), len)
    }
}

struct Job<'a> {
    f: &'a (dyn Fn(usize, usize) + Sync),
    next: AtomicUsize,
    rows: usize,
    band: usize,
}
impl Job<'_> {
    fn run(&self) {
        loop {
            let y0 = self.next.fetch_add(1, Relaxed) * self.band;
            if y0 >= self.rows {
                break;
            }
            (self.f)(y0, (y0 + self.band).min(self.rows));
        }
    }
}
extern "C" fn worker(p: *mut c_void) -> *mut c_void {
    unsafe { (*(p as *const Job)).run() };
    ptr::null_mut()
}

fn threads() -> usize {
    // _SC_NPROCESSORS_ONLN
    let n = unsafe { sysconf(if cfg!(target_os = "android") { 97 } else { 58 }) };
    (n.max(1) as usize).min(8)
}

/// Runs `f(y0, y1)` over `rows` rows in bands, on every core. Bands are claimed on demand, so the
/// two big cores of a big.LITTLE chip simply take more of them. `band == 0` picks a size.
fn par(rows: usize, band: usize, f: &(dyn Fn(usize, usize) + Sync)) {
    let n = threads();
    let band = if band == 0 { (rows / (n * 4)).max(4) } else { band };
    let job = Job { f, next: AtomicUsize::new(0), rows, band };
    let mut ids = [0usize; 8];
    let mut k = 0;
    if rows > band {
        for _ in 1..n {
            if unsafe { pthread_create(&mut ids[k], ptr::null(), worker, &job as *const Job as *mut c_void) } == 0 {
                k += 1;
            }
        }
    }
    job.run();
    for id in &ids[..k] {
        unsafe { pthread_join(*id, ptr::null_mut()) };
    }
}

#[inline(always)]
fn cl8(v: i32) -> u8 {
    v.clamp(0, 255) as u8
}
#[inline(always)]
fn rnd8(v: f32) -> u8 {
    (v + 0.5).clamp(0.0, 255.0) as u8
}

/// Stage of the running finish, 0..100, for the ring around the shutter button.
pub(crate) static PROGRESS: AtomicI32 = AtomicI32::new(0);

/// Milliseconds the last finish spent in each stage, for the log: merge, luma NR, chroma NR,
/// portrait, tone, sharpen, output; then inside an HDR+ merge: align, weights, pyramid, half,
/// full.
pub(crate) static STAGE: [AtomicI32; 12] = [
    AtomicI32::new(0), AtomicI32::new(0), AtomicI32::new(0), AtomicI32::new(0), AtomicI32::new(0), AtomicI32::new(0),
    AtomicI32::new(0), AtomicI32::new(0), AtomicI32::new(0), AtomicI32::new(0), AtomicI32::new(0), AtomicI32::new(0),
];

fn now_ms() -> i64 {
    let mut ts = [0i64; 2];
    // CLOCK_MONOTONIC
    unsafe { clock_gettime(if cfg!(target_os = "android") { 1 } else { 6 }, &mut ts) };
    ts[0] * 1000 + ts[1] / 1_000_000
}

/// Books the time since `*t` to stage `i` and restarts the clock.
fn lap(t: &mut i64, i: usize) {
    let n = now_ms();
    STAGE[i].store((n - *t) as i32, Relaxed);
    *t = n;
}

// ───────────────────────────── frames ─────────────────────────────

/// Planar YUV 4:2:0, even dimensions, chroma at half size, full range BT.601 (JFIF).
pub(crate) struct Frame {
    pub w: usize,
    pub h: usize,
    pub y: Buf<u8>,
    pub u: Buf<u8>,
    pub v: Buf<u8>,
}

impl Frame {
    fn new(w: usize, h: usize) -> Self {
        Frame { w, h, y: Buf::new(w * h), u: Buf::new(w * h / 4), v: Buf::new(w * h / 4) }
    }
}

pub(crate) struct Plane {
    w: usize,
    h: usize,
    d: Buf<u8>,
}
impl Plane {
    const fn nil() -> Self {
        Plane { w: 0, h: 0, d: Buf::nil() }
    }
    fn new(w: usize, h: usize) -> Self {
        Plane { w, h, d: Buf::new(w * h) }
    }
}

/// Copies the crop `(cx, cy, cw, ch)` of a YUV_420_888 image out of its three planes. `ys` / `cs`
/// are the row strides, `cp` the chroma pixel stride (2 on this phone: interleaved UV).
pub(crate) fn ingest(
    y: &[u8], u: &[u8], v: &[u8], ys: usize, cs: usize, cp: usize, sw: usize, sh: usize,
    cx: usize, cy: usize, cw: usize, ch: usize,
) -> Option<Frame> {
    let (cx, cy, w, h) = (cx & !1, cy & !1, cw & !1, ch & !1);
    if w < 64 || h < 64 || w > 8192 || h > 8192 || cx + w > sw || cy + h > sh || cp == 0 || ys < sw {
        return None;
    }
    let (hw, hh) = (w / 2, h / 2);
    let last = (cy / 2 + hh - 1) * cs + (cx / 2 + hw - 1) * cp;
    if (cy + h - 1) * ys + cx + w > y.len() || last >= u.len() || last >= v.len() {
        return None;
    }
    let mut f = Frame::new(w, h);
    for r in 0..h {
        f.y[r * w..r * w + w].copy_from_slice(&y[(cy + r) * ys + cx..][..w]);
    }
    for r in 0..hh {
        let o = (cy / 2 + r) * cs + (cx / 2) * cp;
        let (du, dv) = (&mut f.u[r * hw..r * hw + hw], &mut f.v[r * hw..r * hw + hw]);
        if cp == 1 {
            du.copy_from_slice(&u[o..o + hw]);
            dv.copy_from_slice(&v[o..o + hw]);
        } else {
            for x in 0..hw {
                du[x] = u[o + x * cp];
                dv[x] = v[o + x * cp];
            }
        }
    }
    Some(f)
}

#[inline(always)]
fn rgba(px: &mut [u8], y: u8, u: u8, v: u8) {
    let (y, cu, cv) = (y as i32, u as i32 - 128, v as i32 - 128);
    px[0] = cl8(y + ((359 * cv + 128) >> 8));
    px[1] = cl8(y - ((88 * cu + 183 * cv + 128) >> 8));
    px[2] = cl8(y + ((454 * cu + 128) >> 8));
    px[3] = 255;
}

/// Builds a planar YUV frame from an RGBA_8888 image (a decoded JPEG, for the ultrawide whose HAL
/// gives an app no usable YUV stream), full-range BT.601, chroma 2x2-averaged: the inverse of `rgba`.
pub(crate) fn from_rgba(px: &[u8], w: usize, h: usize, stride: usize) -> Option<Frame> {
    let (w, h) = (w & !1, h & !1);
    if w < 2 || h < 2 || stride < w * 4 || px.len() < stride * h {
        return None;
    }
    let (hw, hh) = (w / 2, h / 2);
    let mut f = Frame::new(w, h);
    let (oy, ou, ov) = (W::of(&mut f.y), W::of(&mut f.u), W::of(&mut f.v));
    par(hh, 0, &|y0, y1| {
        for by in y0..y1 {
            let dy = unsafe { oy.sl(2 * by * w, 2 * w) };
            let (du, dv) = unsafe { (ou.sl(by * hw, hw), ov.sl(by * hw, hw)) };
            let (r0, r1) = (&px[2 * by * stride..][..w * 4], &px[(2 * by + 1) * stride..][..w * 4]);
            for bx in 0..hw {
                let (mut su, mut sv) = (0i32, 0i32);
                for (q, row) in [r0, r1].iter().enumerate() {
                    for e in 0..2 {
                        let o = (2 * bx + e) * 4;
                        let (r, g, b) = (row[o] as i32, row[o + 1] as i32, row[o + 2] as i32);
                        dy[q * w + 2 * bx + e] = ((77 * r + 150 * g + 29 * b) >> 8).clamp(0, 255) as u8;
                        su += (-43 * r - 85 * g + 128 * b) >> 8;
                        sv += (128 * r - 107 * g - 21 * b) >> 8;
                    }
                }
                du[bx] = (128 + ((su + 2) >> 2)).clamp(0, 255) as u8;
                dv[bx] = (128 + ((sv + 2) >> 2)).clamp(0, 255) as u8;
            }
        }
    });
    Some(f)
}

/// Writes the frame as NV21 (the Y plane, then V and U interleaved), turned `rot` degrees
/// clockwise and then mirrored: what YuvImage compresses to JPEG without a trip through RGB.
pub(crate) fn to_nv21(f: &Frame, rot: i32, mirror: bool, out: &mut [u8]) -> bool {
    let (w, h, cw, chh) = (f.w, f.h, f.w / 2, f.h / 2);
    let (ow, oh) = if rot == 90 || rot == 270 { (h, w) } else { (w, h) };
    if out.len() < ow * oh * 3 / 2 {
        return false;
    }
    let (ylen, o) = (ow * oh, W::of(out));
    if ow == w {
        let flip = (rot == 180) != mirror;
        par(oh, 0, &|y0, y1| {
            for oy in y0..y1 {
                let sy = if rot == 180 { h - 1 - oy } else { oy };
                let (d, s) = (unsafe { o.sl(oy * w, w) }, &f.y[sy * w..][..w]);
                if flip {
                    for (a, b) in d.iter_mut().zip(s.iter().rev()) {
                        *a = *b;
                    }
                } else {
                    d.copy_from_slice(s);
                }
            }
            for oy in y0 / 2..y1.div_ceil(2).min(chh) {
                if oy * 2 < y0 {
                    continue;
                }
                let sy = if rot == 180 { chh - 1 - oy } else { oy };
                let d = unsafe { o.sl(ylen + oy * w, w) };
                let (ur, vr) = (&f.u[sy * cw..][..cw], &f.v[sy * cw..][..cw]);
                for ox in 0..cw {
                    let sx = if flip { cw - 1 - ox } else { ox };
                    d[2 * ox] = vr[sx];
                    d[2 * ox + 1] = ur[sx];
                }
            }
        });
    } else {
        // An output row is a source column: walk the source row by row and scatter into a band
        // of output rows small enough to stay in cache.
        let back = (rot == 90) != mirror;
        par(oh, 32, &|y0, y1| {
            let band = unsafe { o.sl(y0 * ow, (y1 - y0) * ow) };
            for sy in 0..h {
                let ox = if back { h - 1 - sy } else { sy };
                let yr = &f.y[sy * w..][..w];
                for oy in y0..y1 {
                    band[(oy - y0) * ow + ox] = yr[if rot == 90 { oy } else { w - 1 - oy }];
                }
            }
        });
        par(cw, 16, &|y0, y1| {
            let band = unsafe { o.sl(ylen + y0 * ow, (y1 - y0) * ow) };
            for sy in 0..chh {
                let ox = if back { chh - 1 - sy } else { sy };
                let (ur, vr) = (&f.u[sy * cw..][..cw], &f.v[sy * cw..][..cw]);
                for oy in y0..y1 {
                    let sx = if rot == 90 { oy } else { cw - 1 - oy };
                    let at = (oy - y0) * ow + 2 * ox;
                    band[at] = vr[sx];
                    band[at + 1] = ur[sx];
                }
            }
        });
    }
    true
}

/// The frame shrunk to `tw` x `th` (both even) by averaging a few samples of each block: the
/// thumbnail, before any pixel has been compressed.
pub(crate) fn shrink(f: &Frame, tw: usize, th: usize) -> Frame {
    let mut t = Frame::new(tw, th);
    let (w, h, cw, chh) = (f.w, f.h, f.w / 2, f.h / 2);
    for y in 0..th {
        let (ya, yb) = (y * h / th, ((y + 1) * h / th).max(y * h / th + 1));
        for x in 0..tw {
            let (xa, xb) = (x * w / tw, ((x + 1) * w / tw).max(x * w / tw + 1));
            let (sx, sy) = (((xb - xa) / 4).max(1), ((yb - ya) / 4).max(1));
            let (mut s, mut n) = (0u32, 0u32);
            for yy in (ya..yb).step_by(sy) {
                for xx in (xa..xb).step_by(sx) {
                    s += f.y[yy * w + xx] as u32;
                    n += 1;
                }
            }
            t.y[y * tw + x] = ((s + n / 2) / n) as u8;
        }
    }
    for y in 0..th / 2 {
        let sy = ((2 * y + 1) * chh / th).min(chh - 1);
        for x in 0..tw / 2 {
            let sx = ((2 * x + 1) * cw / tw).min(cw - 1);
            t.u[y * (tw / 2) + x] = f.u[sy * cw + sx];
            t.v[y * (tw / 2) + x] = f.v[sy * cw + sx];
        }
    }
    t
}

/// Writes the frame as RGBA_8888, turned `rot` degrees clockwise (0/90/180/270) and then
/// mirrored, so the picture is upright in the file whatever way the sensor is mounted.
pub(crate) fn to_rgba(f: &Frame, rot: i32, mirror: bool, out: &mut [u8], stride: usize) -> bool {
    let (w, h, cw) = (f.w, f.h, f.w / 2);
    let (ow, oh) = if rot == 90 || rot == 270 { (h, w) } else { (w, h) };
    if stride < ow * 4 || out.len() < stride * oh {
        return false;
    }
    let o = W::of(out);
    if ow == w {
        let flip = (rot == 180) != mirror;
        par(oh, 0, &|y0, y1| {
            for oy in y0..y1 {
                let sy = if rot == 180 { h - 1 - oy } else { oy };
                let row = unsafe { o.sl(oy * stride, w * 4) };
                let (yr, ur, vr) = (&f.y[sy * w..][..w], &f.u[sy / 2 * cw..][..cw], &f.v[sy / 2 * cw..][..cw]);
                for ox in 0..w {
                    let sx = if flip { w - 1 - ox } else { ox };
                    rgba(&mut row[ox * 4..ox * 4 + 4], yr[sx], ur[sx / 2], vr[sx / 2]);
                }
            }
        });
    } else {
        // An output row is a source column: walk the source row by row and scatter into a band
        // of output rows small enough to stay in cache.
        par(oh, 32, &|y0, y1| {
            let band = unsafe { o.sl(y0 * stride, (y1 - y0 - 1) * stride + ow * 4) };
            for sy in 0..h {
                let ox = if (rot == 90) != mirror { h - 1 - sy } else { sy };
                let (yr, ur, vr) = (&f.y[sy * w..][..w], &f.u[sy / 2 * cw..][..cw], &f.v[sy / 2 * cw..][..cw]);
                for oy in y0..y1 {
                    let sx = if rot == 90 { oy } else { w - 1 - oy };
                    let at = (oy - y0) * stride + ox * 4;
                    rgba(&mut band[at..at + 4], yr[sx], ur[sx / 2], vr[sx / 2]);
                }
            }
        });
    }
    true
}

fn down2(s: &[u8], w: usize, h: usize) -> Plane {
    let (dw, dh) = (w / 2, h / 2);
    let mut p = Plane::new(dw, dh);
    let o = W::of(&mut p.d);
    par(dh, 0, &|y0, y1| {
        for y in y0..y1 {
            let d = unsafe { o.sl(y * dw, dw) };
            let (a, b) = (&s[2 * y * w..][..2 * dw], &s[(2 * y + 1) * w..][..2 * dw]);
            for x in 0..dw {
                d[x] = ((a[2 * x] as u16 + a[2 * x + 1] as u16 + b[2 * x] as u16 + b[2 * x + 1] as u16 + 2) >> 2) as u8;
            }
        }
    });
    p
}

/// Row `y` of `src` (sw x sh) resampled bilinearly to dw x dh. `tmp` holds sw values.
fn bilerp_row(src: &[u8], sw: usize, sh: usize, dw: usize, dh: usize, y: usize, tmp: &mut [u32], out: &mut [u8]) {
    let pos = ((((2 * y + 1) * sh * 128) / dh) as i64 - 128).clamp(0, ((sh - 1) * 256) as i64) as usize;
    let (y0, fy) = (pos >> 8, (pos & 255) as u32);
    let y1 = (y0 + 1).min(sh - 1);
    let (a, b) = (&src[y0 * sw..][..sw], &src[y1 * sw..][..sw]);
    for x in 0..sw {
        tmp[x] = a[x] as u32 * (256 - fy) + b[x] as u32 * fy;
    }
    let step = ((sw as i64) << 16) / dw as i64;
    let mut p = step / 2 - 32768;
    let top = ((sw - 1) as i64) << 16;
    for o in out[..dw].iter_mut() {
        let q = p.clamp(0, top) as usize;
        let (x0, fx) = (q >> 16, ((q >> 8) & 255) as u32);
        let x1 = (x0 + 1).min(sw - 1);
        *o = ((tmp[x0] * (256 - fx) + tmp[x1] * fx + 32768) >> 16) as u8;
        p += step;
    }
}

/// Box mean of radius `r` in place, edges renormalised. `t` is scratch of the same size.
fn boxf(s: &mut [f32], t: &mut [f32], w: usize, h: usize, r: usize) {
    // Lines are independent, so both passes fan out: rows first, then columns.
    let pass = |a: &[f32], b: W<f32>, n: usize, st: usize, lines: usize, ls: usize| {
        par(lines, 0, &|l0, l1| {
            for l in l0..l1 {
                let o = l * ls;
                let b = unsafe { b.sl(o, (n - 1) * st + 1) };
                let (mut acc, mut cnt) = (0f32, 0f32);
                for i in 0..=r.min(n - 1) {
                    acc += a[o + i * st];
                    cnt += 1.0;
                }
                for i in 0..n {
                    b[i * st] = acc / cnt;
                    if i + r + 1 < n {
                        acc += a[o + (i + r + 1) * st];
                        cnt += 1.0;
                    }
                    if i >= r {
                        acc -= a[o + (i - r) * st];
                        cnt -= 1.0;
                    }
                }
            }
        });
    };
    pass(s, W::of(t), w, 1, h, w);
    pass(t, W::of(s), h, w, w, 1);
}

/// He's guided filter: `p` smoothed, but keeping the edges of the guide `i`. Both 0..1.
fn guided(i: &[f32], p: &mut [f32], w: usize, h: usize, r: usize, eps: f32) {
    let n = w * h;
    let (mut mi, mut mp, mut ii, mut ip, mut t) =
        (Buf::<f32>::new(n), Buf::<f32>::new(n), Buf::<f32>::new(n), Buf::<f32>::new(n), Buf::<f32>::new(n));
    for k in 0..n {
        mi[k] = i[k];
        mp[k] = p[k];
        ii[k] = i[k] * i[k];
        ip[k] = i[k] * p[k];
    }
    boxf(&mut mi, &mut t, w, h, r);
    boxf(&mut mp, &mut t, w, h, r);
    boxf(&mut ii, &mut t, w, h, r);
    boxf(&mut ip, &mut t, w, h, r);
    for k in 0..n {
        let a = (ip[k] - mi[k] * mp[k]) / (ii[k] - mi[k] * mi[k] + eps);
        ip[k] = mp[k] - a * mi[k];
        ii[k] = a;
    }
    boxf(&mut ii, &mut t, w, h, r);
    boxf(&mut ip, &mut t, w, h, r);
    for k in 0..n {
        p[k] = ii[k] * i[k] + ip[k];
    }
}

/// The value below which `frac` of a 256-bin histogram lies, interpolated inside the bin.
fn pct(hist: &[u32; 256], frac: f32) -> f32 {
    let total: u32 = hist.iter().sum();
    let want = total as f32 * frac;
    let mut acc = 0f32;
    for (i, &c) in hist.iter().enumerate() {
        if acc + c as f32 >= want && c > 0 {
            return i as f32 + (want - acc) / c as f32;
        }
        acc += c as f32;
    }
    255.0
}

/// Noise sigma of a luma plane from its flattest third: |2c - l - r| has sigma sqrt(6) times the
/// pixel's, and the 30th percentile of a half-normal sits at 0.385 sigma.
fn noise(y: &[u8], w: usize, h: usize) -> f32 {
    let mut hist = [0u32; 256];
    for r in (2..h - 2).step_by(4) {
        let row = &y[r * w..][..w];
        for x in (1..w - 1).step_by(2) {
            hist[(2 * row[x] as i32 - row[x - 1] as i32 - row[x + 1] as i32).unsigned_abs().min(255) as usize] += 1;
        }
    }
    pct(&hist, 0.3) / (0.385 * 2.449)
}

// ───────────────────────────── alignment ─────────────────────────────

/// Levels 1..=n of a luma pyramid (level 0 is the frame itself), each half the one below.
pub(crate) struct Pyr {
    l: [Plane; 4],
    n: usize,
}

fn pyr(y: &[u8], w: usize, h: usize) -> Pyr {
    let mut p = Pyr { l: [Plane::nil(), Plane::nil(), Plane::nil(), Plane::nil()], n: 0 };
    let (mut sw, mut sh) = (w, h);
    while p.n < 4 && sw / 2 >= 16 && sh / 2 >= 16 {
        let nx = if p.n == 0 { down2(y, w, h) } else { down2(&p.l[p.n - 1].d, sw, sh) };
        sw = nx.w;
        sh = nx.h;
        p.l[p.n] = nx;
        p.n += 1;
    }
    p
}

#[inline]
fn level<'a>(y: &'a [u8], p: &'a Pyr, l: usize, w: usize, h: usize) -> (&'a [u8], usize, usize) {
    if l == 0 { (y, w, h) } else { (&p.l[l - 1].d, p.l[l - 1].w, p.l[l - 1].h) }
}

#[inline]
fn sad(a: &[u8], aw: usize, ax: usize, ay: usize, b: &[u8], bw: usize, bx: usize, by: usize, nw: usize, nh: usize) -> u32 {
    let mut s = 0u32;
    for r in 0..nh {
        let (ra, rb) = (&a[(ay + r) * aw + ax..][..nw], &b[(by + r) * bw + bx..][..nw]);
        let mut t = 0u32;
        for i in 0..nw {
            t += ra[i].abs_diff(rb[i]) as u32;
        }
        s += t;
    }
    s
}

const TILE: usize = 64;

/// The best of a (2rx+1) x (2ry+1) grid of SADs over `n` pixels, each step away from the centre
/// charged what noise alone could win: the scatter of a SAD is its size over sqrt(n). So flat or
/// noisy tiles (a night sky) stay where their neighbours are instead of chasing the noise, while
/// real texture, which wins by far more than that, is followed exactly.
fn pick(c: &[u32], side: usize, rx: i32, ry: i32, n: usize) -> (i32, i32) {
    let min = c[..side * (2 * ry + 1) as usize].iter().copied().min().unwrap_or(0);
    let pen = ((n / 16) as u32).max((3.0 * min as f32 / sqrt(n as f32)) as u32);
    let (mut bx, mut by, mut best) = (0, 0, u32::MAX);
    for ey in -ry..=ry {
        for ex in -rx..=rx {
            let v = c[(ey + ry) as usize * side + (ex + rx) as usize].saturating_add(pen * (ex.abs() + ey.abs()) as u32);
            if v < best {
                (bx, by, best) = (ex, ey, v);
            }
        }
    }
    (bx, by)
}

/// Where each 64 px tile of the reference is found in the other frame: `ref(x, y)` matches
/// `alt(x + dx, y + dy)`. `mad` is the tile's mean absolute difference there, in 1/16 levels.
pub(crate) struct Field {
    tw: usize,
    th: usize,
    off: Buf<[i16; 2]>,
    mad: Buf<u16>,
    /// The frame's typical tile difference in levels: what noise alone costs.
    m0: f32,
    pub g: (i32, i32),
}

/// Handheld alignment, coarse to fine: one global translation found at the top of the pyramid
/// and refined down to 1/4 scale, then every tile on its own at 1/4, 1/2 and full size. Each step
/// pays a little for straying, so flat or noisy tiles stay with their neighbours.
pub(crate) fn align(ry: &[u8], rp: &Pyr, ay: &[u8], ap: &Pyr, w: usize, h: usize) -> Field {
    let top = rp.n.min(ap.n);
    let (rt, at) = (&rp.l[top - 1], &ap.l[top - 1]);
    let rad = (rt.w.min(rt.h) / 6).min(8) as i32;
    let m = rad as usize;
    let (nw, nh) = (rt.w - 2 * m, rt.h - 2 * m);
    let mut c = [0u32; 289];
    for dy in -rad..=rad {
        for dx in -rad..=rad {
            c[((dy + rad) * (2 * rad + 1) + dx + rad) as usize] = sad(&rt.d, rt.w, m, m, &at.d, at.w, (rad + dx) as usize, (rad + dy) as usize, nw, nh);
        }
    }
    let (mut gx, mut gy) = pick(&c, (2 * rad + 1) as usize, rad, rad, nw * nh);
    for l in (2..top).rev() {
        let (r, a) = (&rp.l[l - 1], &ap.l[l - 1]);
        gx *= 2;
        gy *= 2;
        let m = gx.abs().max(gy.abs()) as usize + 1;
        if 2 * m + 8 > r.w.min(r.h) {
            continue;
        }
        let (nw, nh) = (r.w - 2 * m, r.h - 2 * m);
        let mut c = [0u32; 9];
        for ey in -1..=1i32 {
            for ex in -1..=1i32 {
                c[((ey + 1) * 3 + ex + 1) as usize] = sad(&r.d, r.w, m, m, &a.d, a.w, (m as i32 + gx + ex) as usize, (m as i32 + gy + ey) as usize, nw, nh);
            }
        }
        let (bx, by) = pick(&c, 3, 1, 1, nw * nh);
        gx += bx;
        gy += by;
    }
    let (tw, th) = (w.div_ceil(TILE), h.div_ceil(TILE));
    let mut fld = Field { tw, th, off: Buf::new(tw * th), mad: Buf::new(tw * th), m0: 0.0, g: (gx * 4, gy * 4) };
    let (oo, om) = (W::of(&mut fld.off), W::of(&mut fld.mad));
    par(th, 1, &|t0, t1| {
        for ty in t0..t1 {
            let (off, mad) = unsafe { (oo.sl(ty * tw, tw), om.sl(ty * tw, tw)) };
            for tx in 0..tw {
                let (mut dx, mut dy, mut cost) = (gx, gy, u32::MAX);
                for l in (0..=2usize).rev() {
                    let (rl, lw, lh) = level(ry, rp, l, w, h);
                    let (al, _, _) = level(ay, ap, l, w, h);
                    let bs = TILE >> l;
                    if l < 2 {
                        dx *= 2;
                        dy *= 2;
                    }
                    let r = if l == 2 { 2i32 } else { 1 };
                    // A tile at the border is measured on a block moved inward, far enough for
                    // every candidate to stay inside the other frame.
                    let fit = |b: usize, d: i32, n: usize| -> Option<usize> {
                        let (lo, hi) = ((r - d).max(0), n as i32 - bs as i32 - (d + r).max(0));
                        if lo > hi { None } else { Some((b as i32).clamp(lo, hi) as usize) }
                    };
                    let (Some(bx), Some(by)) = (fit((tx * TILE) >> l, dx, lw), fit((ty * TILE) >> l, dy, lh)) else {
                        cost = u32::MAX;
                        continue;
                    };
                    let mut c = [0u32; 25];
                    let side = (2 * r + 1) as usize;
                    for ey in -r..=r {
                        for ex in -r..=r {
                            c[(ey + r) as usize * side + (ex + r) as usize] =
                                sad(rl, lw, bx, by, al, lw, (bx as i32 + dx + ex) as usize, (by as i32 + dy + ey) as usize, bs, bs);
                        }
                    }
                    let (ex, ey) = pick(&c, side, r, r, bs * bs);
                    dx += ex;
                    dy += ey;
                    cost = c[(ey + r) as usize * side + (ex + r) as usize];
                }
                off[tx] = [dx as i16, dy as i16];
                mad[tx] = if cost == u32::MAX { u16::MAX } else { (cost * 16 / (TILE * TILE) as u32).min(1023) as u16 };
            }
        }
    });
    // The median tile: at most half the picture is moving.
    let mut hist = [0u32; 1024];
    let mut n = 0u32;
    for &m in fld.mad.iter().filter(|&&m| m != u16::MAX) {
        hist[m as usize] += 1;
        n += 1;
    }
    let (mut acc, mut med) = (0u32, 0usize);
    while med < 1023 && acc + hist[med] <= n / 2 {
        acc += hist[med];
        med += 1;
    }
    fld.m0 = med as f32 / 16.0;
    fld
}

/// `n` pixels of row `y` starting at `x`, clamped to the plane when the tile hangs off it.
#[inline]
fn seg<'a>(src: &'a [u8], w: usize, h: usize, x: i32, y: i32, n: usize, tmp: &'a mut [u8; TILE]) -> &'a [u8] {
    let yy = y.clamp(0, h as i32 - 1) as usize;
    if x >= 0 && x as usize + n <= w {
        &src[yy * w + x as usize..][..n]
    } else {
        for i in 0..n {
            tmp[i] = src[yy * w + (x + i as i32).clamp(0, w as i32 - 1) as usize];
        }
        &tmp[..n]
    }
}

/// The frame resampled onto the reference's grid (whole pixels, tile by tile).
fn warp(a: &Frame, fld: &Field) -> Frame {
    let (w, h, cw, ch) = (a.w, a.h, a.w / 2, a.h / 2);
    let mut out = Frame::new(w, h);
    let (oy, ou, ov) = (W::of(&mut out.y), W::of(&mut out.u), W::of(&mut out.v));
    par(fld.th, 1, &|t0, t1| {
        let mut tmp = [0u8; TILE];
        for ty in t0..t1 {
            for tx in 0..fld.tw {
                let [dx, dy] = fld.off[ty * fld.tw + tx];
                let (x0, y0) = (tx * TILE, ty * TILE);
                let (nw, nh) = (TILE.min(w - x0), TILE.min(h - y0));
                for r in 0..nh {
                    let s = seg(&a.y, w, h, x0 as i32 + dx as i32, (y0 + r) as i32 + dy as i32, nw, &mut tmp);
                    unsafe { oy.sl((y0 + r) * w + x0, nw) }.copy_from_slice(s);
                }
                let (cx, cy, cdx, cdy) = ((x0 / 2) as i32, y0 / 2, (dx >> 1) as i32, (dy >> 1) as i32);
                for r in 0..nh / 2 {
                    let s = seg(&a.u, cw, ch, cx + cdx, (cy + r) as i32 + cdy, nw / 2, &mut tmp);
                    unsafe { ou.sl((cy + r) * cw + x0 / 2, nw / 2) }.copy_from_slice(s);
                    let s = seg(&a.v, cw, ch, cx + cdx, (cy + r) as i32 + cdy, nw / 2, &mut tmp);
                    unsafe { ov.sl((cy + r) * cw + x0 / 2, nw / 2) }.copy_from_slice(s);
                }
            }
        }
    });
    out
}

// ───────────────────────────── streaming stack ─────────────────────────────

/// Frames one stack can take, the reference included: a frame weighs at most 6 a pixel, and
/// 42 * 6 * 255 still fits the u16 sums (42 * 6 the u8 weights). A deep astro stack is 40.
pub(crate) const STACK_MAX: u32 = 42;
const WMAX: u16 = 6;

/// Night, HDR and Astro merge: the reference frame plus one running weighted sum. A frame is
/// aligned, added and dropped, so a 24 frame astro stack costs the memory of a 3 frame one.
pub(crate) struct Stack {
    r: Frame,
    rp: Pyr,
    sy: Buf<u16>,
    su: Buf<u16>,
    sv: Buf<u16>,
    wy: Buf<u8>,
    wc: Buf<u8>,
    pub n: u32,
}

pub(crate) fn stack_begin(r: Frame) -> Stack {
    let (n, c) = (r.w * r.h, r.w * r.h / 4);
    let mut t = now_ms();
    let mut s = Stack { rp: pyr(&r.y, r.w, r.h), sy: Buf::new(n), su: Buf::new(c), sv: Buf::new(c), wy: Buf::new(n), wc: Buf::new(c), n: 1, r };
    let (w, h) = (s.r.w, s.r.h);
    let (sy, su, sv, wy, wc, r) = (W::of(&mut s.sy), W::of(&mut s.su), W::of(&mut s.sv), W::of(&mut s.wy), W::of(&mut s.wc), &s.r);
    par(h / 2, 0, &|y0, y1| {
        let (a, b) = (2 * y0 * w, 2 * y1 * w);
        let (dy, dw) = unsafe { (sy.sl(a, b - a), wy.sl(a, b - a)) };
        for (o, v) in dy.iter_mut().zip(&r.y[a..b]) {
            *o = *v as u16 * WMAX;
        }
        dw.fill(WMAX as u8);
        let (a, b) = (y0 * (w / 2), y1 * (w / 2));
        let (du, dv, dc) = unsafe { (su.sl(a, b - a), sv.sl(a, b - a), wc.sl(a, b - a)) };
        for i in 0..b - a {
            du[i] = r.u[a + i] as u16 * WMAX;
            dv[i] = r.v[a + i] as u16 * WMAX;
        }
        dc.fill(WMAX as u8);
    });
    for k in 8..12 {
        STAGE[k].store(0, Relaxed);
    }
    lap(&mut t, 7);
    s
}

/// `top` below `lo`, falling to 0 at `hi`.
#[inline]
fn ramp(v: f32, lo: f32, hi: f32, top: u16) -> u16 {
    (clampf((hi - v) / (hi - lo), 0.0, 1.0) * top as f32 + 0.5) as u16
}

/// Aligns `a` to the reference and adds it. An 8 px block that differs by more than noise can
/// explain (something moved, or the tile could not be aligned) is left out; inside the blocks
/// that stay, single pixels far from the reference are tapered off the same way.
pub(crate) fn stack_add(s: &mut Stack, a: &Frame) -> bool {
    let (w, h, cw, ch) = (s.r.w, s.r.h, s.r.w / 2, s.r.h / 2);
    if a.w != w || a.h != h || s.n >= STACK_MAX {
        return false;
    }
    let t0 = now_ms();
    let ap = pyr(&a.y, w, h);
    let t1 = now_ms();
    let fld = align(&s.r.y, &s.rp, &a.y, &ap, w, h);
    let t2 = now_ms();
    let sf = fld.m0 / 0.8;
    let (blo, bhi) = (1.4 * fld.m0 + 2.0, 2.4 * fld.m0 + 5.0);
    let (mut ly, mut lc) = ([0u16; 256], [0u16; 256]);
    for d in 0..256 {
        ly[d] = ramp(d as f32, 2.5 * sf + 2.0, 5.0 * sf + 6.0, 8);
        lc[d] = ramp(d as f32, 3.0 * sf + 5.0, 6.0 * sf + 10.0, 8);
    }
    let r = &s.r;
    let (sy, su, sv, wy, wc) = (W::of(&mut s.sy), W::of(&mut s.su), W::of(&mut s.sv), W::of(&mut s.wy), W::of(&mut s.wc));
    par(fld.th, 1, &|t0, t1| {
        let (mut ta, mut tb) = ([0u8; TILE], [0u8; TILE]);
        for ty in t0..t1 {
            for tx in 0..fld.tw {
                let [dx, dy] = fld.off[ty * fld.tw + tx];
                let (dx, dy) = (dx as i32, dy as i32);
                let (x0, y0) = (tx * TILE, ty * TILE);
                let (nw, nh) = (TILE.min(w - x0), TILE.min(h - y0));
                for by in (0..nh).step_by(8) {
                    for bx in (0..nw).step_by(8) {
                        let (px, py) = (x0 + bx, y0 + by);
                        let (bw, bh) = (8.min(w - px), 8.min(h - py));
                        let mut d = 0u32;
                        for k in 0..bh {
                            let ar = seg(&a.y, w, h, px as i32 + dx, (py + k) as i32 + dy, bw, &mut ta);
                            let rr = &r.y[(py + k) * w + px..][..bw];
                            for i in 0..bw {
                                d += ar[i].abs_diff(rr[i]) as u32;
                            }
                        }
                        let wb = ramp(d as f32 / (bw * bh) as f32, blo, bhi, WMAX);
                        if wb == 0 {
                            continue;
                        }
                        for k in 0..bh {
                            let ar = seg(&a.y, w, h, px as i32 + dx, (py + k) as i32 + dy, bw, &mut ta);
                            let o = (py + k) * w + px;
                            let (rr, acc, wt) = (&r.y[o..o + bw], unsafe { sy.sl(o, bw) }, unsafe { wy.sl(o, bw) });
                            for i in 0..bw {
                                let g = (ly[ar[i].abs_diff(rr[i]) as usize] * wb) >> 3;
                                acc[i] += g * ar[i] as u16;
                                wt[i] += g as u8;
                            }
                        }
                        let (qx, qy, qw, qh) = (px / 2, py / 2, bw / 2, bh / 2);
                        for k in 0..qh {
                            let o = (qy + k) * cw + qx;
                            let (au, av) = (
                                seg(&a.u, cw, ch, qx as i32 + (dx >> 1), (qy + k) as i32 + (dy >> 1), qw, &mut ta),
                                seg(&a.v, cw, ch, qx as i32 + (dx >> 1), (qy + k) as i32 + (dy >> 1), qw, &mut tb),
                            );
                            let (ru, rv) = (&r.u[o..o + qw], &r.v[o..o + qw]);
                            let (cu, cv, wt) = unsafe { (su.sl(o, qw), sv.sl(o, qw), wc.sl(o, qw)) };
                            for i in 0..qw {
                                let g = (lc[au[i].abs_diff(ru[i]).max(av[i].abs_diff(rv[i])) as usize] * wb) >> 3;
                                cu[i] += g * au[i] as u16;
                                cv[i] += g * av[i] as u16;
                                wt[i] += g as u8;
                            }
                        }
                    }
                }
            }
        }
    });
    // For the log, summed over the frames: pyramid, alignment, accumulation.
    STAGE[8].fetch_add((t1 - t0) as i32, Relaxed);
    STAGE[9].fetch_add((t2 - t1) as i32, Relaxed);
    STAGE[10].fetch_add((now_ms() - t2) as i32, Relaxed);
    s.n += 1;
    true
}

/// The stacked picture: every sum divided by its weight, written back over the reference.
pub(crate) fn stack_resolve(mut s: Stack) -> Frame {
    let (w, h) = (s.r.w, s.r.h);
    let (oy, ou, ov) = (W::of(&mut s.r.y), W::of(&mut s.r.u), W::of(&mut s.r.v));
    let (sy, su, sv, wy, wc) = (&s.sy, &s.su, &s.sv, &s.wy, &s.wc);
    // Rounded divides in float (the sums fit its mantissa), so the loops vectorise.
    par(h / 2, 0, &|y0, y1| {
        let (a, b) = (2 * y0 * w, 2 * y1 * w);
        let d = unsafe { oy.sl(a, b - a) };
        for i in 0..b - a {
            d[i] = (sy[a + i] as f32 / wy[a + i] as f32 + 0.5) as i32 as u8;
        }
        let (a, b) = (y0 * (w / 2), y1 * (w / 2));
        let (du, dv) = unsafe { (ou.sl(a, b - a), ov.sl(a, b - a)) };
        for i in 0..b - a {
            let r = 1.0 / wc[a + i] as f32;
            du[i] = (su[a + i] as f32 * r + 0.5) as i32 as u8;
            dv[i] = (sv[a + i] as f32 * r + 0.5) as i32 as u8;
        }
    });
    s.r
}

/// Hot pixels: a lone pixel more than twice its brightest neighbour is the sensor, not the sky,
/// and is pulled down to that neighbour. A star, however small, is smeared over a few pixels by
/// the lens and the demosaic, so its neighbours carry it and it is left alone.
pub(crate) fn dehot(f: &mut Frame) {
    let (w, h) = (f.w, f.h);
    let mut out = Buf::<u8>::new(w * h);
    out.copy_from_slice(&f.y);
    let (o, src) = (W::of(&mut out), &f.y);
    par(h - 2, 0, &|y0, y1| {
        for y in y0 + 1..y1 + 1 {
            let d = unsafe { o.sl(y * w, w) };
            let (a, b, c) = (&src[(y - 1) * w..][..w], &src[y * w..][..w], &src[(y + 1) * w..][..w]);
            for x in 1..w - 1 {
                let m = a[x - 1].max(a[x]).max(a[x + 1]).max(b[x - 1]).max(b[x + 1]).max(c[x - 1]).max(c[x]).max(c[x + 1]);
                if b[x] as u32 > 2 * m as u32 + 24 {
                    d[x] = m;
                }
            }
        }
    });
    f.y = out;
}

// ───────────────────────────── HDR+ exposure fusion ─────────────────────────────

/// Tone map from `src` to `dst` by histogram matching: what an exposure bracket's frames need
/// before they can be compared or aligned. Histograms alone can be fooled (a moving subject of a
/// tone nothing else has is matched to whatever stood there before), so the map is held within
/// 24 levels of the plain exposure gain between the two frames, which the same histograms give.
fn match_lut(src: &Frame, dst: &Frame) -> [u8; 256] {
    let (mut hs, mut hd) = ([0u32; 256], [0u32; 256]);
    for i in (0..src.y.len()).step_by(7) {
        hs[src.y[i] as usize] += 1;
        hd[dst.y[i] as usize] += 1;
    }
    let mut lut = [0u8; 256];
    let (mut cs, mut cd, mut j) = (0u32, hd[0], 0usize);
    for i in 0..256 {
        cs += hs[i];
        while j < 255 && cd < cs {
            j += 1;
            cd += hd[j];
        }
        lut[i] = j as u8;
    }
    let (mut num, mut den) = (0f32, 0f32);
    for i in 24..232 {
        if (24..232).contains(&lut[i]) {
            num += hs[i] as f32 * lut[i] as f32 / i as f32;
            den += hs[i] as f32;
        }
    }
    if den > 0.0 {
        let gain = num / den;
        for (i, l) in lut.iter_mut().enumerate() {
            let m = minf(gain * i as f32, 255.0);
            *l = rnd8(clampf(*l as f32, m - 24.0, m + 24.0));
        }
    }
    lut
}

struct Fp {
    w: usize,
    h: usize,
    d: Buf<f32>,
}
impl Fp {
    const fn nil() -> Self {
        Fp { w: 0, h: 0, d: Buf::nil() }
    }
    fn new(w: usize, h: usize) -> Self {
        Fp { w, h, d: Buf::new(w * h) }
    }
    fn half(&self) -> Fp {
        let mut o = Fp::new((self.w / 2).max(1), (self.h / 2).max(1));
        for y in 0..o.h {
            let (y0, y1) = (2 * y, (2 * y + 1).min(self.h - 1));
            for x in 0..o.w {
                let (x0, x1) = (2 * x, (2 * x + 1).min(self.w - 1));
                o.d[y * o.w + x] =
                    (self.d[y0 * self.w + x0] + self.d[y0 * self.w + x1] + self.d[y1 * self.w + x0] + self.d[y1 * self.w + x1]) * 0.25;
            }
        }
        o
    }
}

trait Px: Copy + Sync {
    fn f(self) -> f32;
}
impl Px for u8 {
    #[inline(always)]
    fn f(self) -> f32 {
        self as f32
    }
}
impl Px for f32 {
    #[inline(always)]
    fn f(self) -> f32 {
        self
    }
}

/// Row `y` of `src` (sw x sh) at twice the size, bilinear. `tmp` holds sw values, `out` any width.
#[inline]
fn up_row<T: Px>(src: &[T], sw: usize, sh: usize, y: usize, out: &mut [f32], tmp: &mut [f32]) {
    let sy = (y / 2).min(sh - 1);
    let oy = if y & 1 == 1 { (sy + 1).min(sh - 1) } else { sy.saturating_sub(1) };
    let (a, b) = (&src[sy * sw..][..sw], &src[oy * sw..][..sw]);
    for x in 0..sw {
        tmp[x] = 0.75 * a[x].f() + 0.25 * b[x].f();
    }
    // Interior output pairs (2x, 2x + 1) come from tmp[x - 1], tmp[x], tmp[x + 1]: a straight
    // run; the two ends and any odd tail take the general form.
    let ow = out.len();
    let edge = |x: usize| {
        let sx = (x / 2).min(sw - 1);
        let ox = if x & 1 == 1 { (sx + 1).min(sw - 1) } else { sx.saturating_sub(1) };
        0.75 * tmp[sx] + 0.25 * tmp[ox]
    };
    let n = (ow / 2).min(sw).saturating_sub(1);
    if n > 1 {
        let (l, c, r) = (&tmp[..n - 1], &tmp[1..n], &tmp[2..n + 1]);
        for (i, o) in out[2..2 * n].chunks_exact_mut(2).enumerate() {
            o[0] = 0.75 * c[i] + 0.25 * l[i];
            o[1] = 0.75 * c[i] + 0.25 * r[i];
        }
    }
    for x in (0..2.min(ow)).chain((2 * n.max(1)).min(ow)..ow) {
        out[x] = edge(x);
    }
}

const LEVELS: usize = 8;

/// Exposure fusion of up to three aligned frames, `f[0]` the reference, written over it.
///
/// Per frame a weight (how well exposed, how much local contrast, how colourful; zero where the
/// frame disagrees with the reference after tone matching, which is what stops ghosts), then a
/// Laplacian pyramid blend so the weights never show as seams. The weights live at quarter size;
/// the two finest pyramid levels are streamed straight from the u8 planes.
fn hdr_fuse(f: &mut [Frame], lut: &[[u8; 256]], inv: &[[u8; 256]]) {
    let n = f.len();
    let (w, h) = (f[0].w, f[0].h);
    let (hw, hh) = (w / 2, h / 2);
    let mut p1 = [Plane::nil(), Plane::nil(), Plane::nil()];
    let mut gi: [[Fp; LEVELS]; 3] = [const { [const { Fp::nil() }; LEVELS] }; 3];
    let mut gw: [[Fp; LEVELS]; 3] = [const { [const { Fp::nil() }; LEVELS] }; 3];
    let mut q0 = Plane::nil();
    let mut t0 = now_ms();
    let mut ex = [0f32; 256];
    for (i, e) in ex.iter_mut().enumerate() {
        let d = i as f32 / 255.0 - 0.5;
        *e = unsafe { expf(-d * d / 0.05) } * if !(4..=250).contains(&i) { 0.05 } else { 1.0 } + 0.01;
    }
    for k in 0..n {
        p1[k] = down2(&f[k].y, w, h);
        let q = down2(&p1[k].d, hw, hh);
        let (qw, qh) = (q.w, q.h);
        let (mut i, mut wt) = (Fp::new(qw, qh), Fp::new(qw, qh));
        // Where this frame disagrees with the reference after tone matching, something moved.
        // The verdict is spread two pixels outward (a min filter) to take the soft rim of the
        // mover with it.
        let mut ok = Buf::<f32>::new(qw * qh);
        if k > 0 {
            let (oko, qd, q0d, l) = (W::of(&mut ok), &q.d, &q0.d, &lut[k]);
            par(qh, 0, &|y0, y1| {
                let mut row = [Buf::<f32>::new(qw), Buf::<f32>::new(qw), Buf::<f32>::new(qw), Buf::<f32>::new(qw), Buf::<f32>::new(qw)];
                let mut raw = Buf::<f32>::new(qw);
                let hmin = |y: usize, raw: &mut [f32], out: &mut [f32]| {
                    for x in 0..qw {
                        raw[x] = clampf((30.0 - l[qd[y * qw + x] as usize].abs_diff(q0d[y * qw + x]) as f32) / 18.0, 0.0, 1.0);
                    }
                    for x in 0..qw {
                        let mut m = raw[x];
                        for c in x.saturating_sub(2)..(x + 3).min(qw) {
                            m = minf(m, raw[c]);
                        }
                        out[x] = m;
                    }
                };
                for y in y0..y1 {
                    // Five rows of horizontal minima around y, recomputed at a band's start and
                    // rolled forward after it.
                    let (ra, rb) = (y.saturating_sub(2), (y + 2).min(qh - 1));
                    if y == y0 {
                        for r in ra..=rb {
                            hmin(r, &mut raw, &mut row[r % 5]);
                        }
                    } else if y + 2 < qh {
                        hmin(y + 2, &mut raw, &mut row[(y + 2) % 5]);
                    }
                    let d = unsafe { oko.sl(y * qw, qw) };
                    d.fill(1.0);
                    for r in ra..=rb {
                        let s = &row[r % 5];
                        for x in 0..qw {
                            d[x] = minf(d[x], s[x]);
                        }
                    }
                }
            });
        }
        let (io, wo, fk, okr, q0r, qd) = (W::of(&mut i.d), W::of(&mut wt.d), &f[k], &ok, &q0, &q.d);
        par(qh, 0, &|y0, y1| {
          for y in y0..y1 {
            let (ya, yb) = (y.saturating_sub(1), (y + 1).min(qh - 1));
            let (id, wd) = unsafe { (io.sl(y * qw, qw), wo.sl(y * qw, qw)) };
            for x in 0..qw {
                let (xa, xb) = (x.saturating_sub(1), (x + 1).min(qw - 1));
                let l = qd[y * qw + x] as i32;
                let lap = (4 * l - qd[y * qw + xa] as i32 - qd[y * qw + xb] as i32 - qd[ya * qw + x] as i32 - qd[yb * qw + x] as i32).abs();
                let c = (2 * y).min(hh - 1) * hw + (2 * x).min(hw - 1);
                let sat = (fk.u[c] as i32 - 128).abs() + (fk.v[c] as i32 - 128).abs();
                let mut g = ex[l as usize] * (0.2 + lap.min(64) as f32 / 64.0) * (0.5 + sat.min(96) as f32 / 96.0);
                let mut v = l as f32;
                if k > 0 {
                    // There the frame gets no say, and its coarse content is swapped for the
                    // reference's (in this frame's exposure) so that the pyramid cannot carry
                    // the ghost in from the levels below.
                    let ok = okr[y * qw + x];
                    g *= ok;
                    v = ok * v + (1.0 - ok) * inv[k][q0r.d[y * qw + x] as usize] as f32;
                } else {
                    g += 1e-4;
                }
                id[x] = v;
                wd[x] = g;
            }
          }
        });
        let mut t = Buf::<f32>::new(qw * qh);
        boxf(&mut wt.d, &mut t, qw, qh, 1);
        if k == 0 {
            q0 = q;
        }
        gi[k][0] = i;
        gw[k][0] = wt;
    }
    lap(&mut t0, 8);
    let (qw, qh) = (gi[0][0].w, gi[0][0].h);
    for i in 0..qw * qh {
        let s = (0..n).map(|k| gw[k][0].d[i]).sum::<f32>();
        for g in gw.iter_mut().take(n) {
            g[0].d[i] /= s;
        }
    }
    let mut top = 0;
    while top + 1 < LEVELS && gi[0][top].w.min(gi[0][top].h) >= 8 {
        for k in 0..n {
            gi[k][top + 1] = gi[k][top].half();
            gw[k][top + 1] = gw[k][top].half();
        }
        top += 1;
    }
    PROGRESS.store(45, Relaxed);
    // Collapse from the top: res[l] = up(res[l+1]) + sum_k W_k[l] * (G_k[l] - up(G_k[l+1])).
    let mut res = Fp::new(gi[0][top].w, gi[0][top].h);
    for i in 0..res.d.len() {
        res.d[i] = (0..n).map(|k| gw[k][top].d[i] * gi[k][top].d[i]).sum();
    }
    for l in (0..top).rev() {
        let (lw, lh, cw, ch) = (gi[0][l].w, gi[0][l].h, gi[0][l + 1].w, gi[0][l + 1].h);
        let mut nx = Fp::new(lw, lh);
        let (mut up, mut tmp) = (Buf::<f32>::new(lw), Buf::<f32>::new(cw));
        for y in 0..lh {
            let acc = &mut nx.d[y * lw..y * lw + lw];
            up_row(&res.d, cw, ch, y, acc, &mut tmp);
            for k in 0..n {
                up_row(&gi[k][l + 1].d, cw, ch, y, &mut up, &mut tmp);
                let (g, wt) = (&gi[k][l].d[y * lw..][..lw], &gw[k][l].d[y * lw..][..lw]);
                for x in 0..lw {
                    acc[x] += wt[x] * (g[x] - up[x]);
                }
            }
        }
        res = nx;
    }
    lap(&mut t0, 9);
    // Half size: the quarter-size weights and Gaussians, upsampled on the fly.
    let mut oh = Plane::new(hw, hh);
    let mut wh = [Plane::new(hw, hh), Plane::new(hw, hh), Plane::new(hw, hh)];
    let (o, ow) = (W::of(&mut oh.d), [W::of(&mut wh[0].d), W::of(&mut wh[1].d), W::of(&mut wh[2].d)]);
    let (gi, gw, p1r) = (&gi, &gw, &p1);
    par(hh, 0, &|y0, y1| {
        let (mut acc, mut up, mut uw, mut tmp) = (Buf::<f32>::new(hw), Buf::<f32>::new(hw), Buf::<f32>::new(hw), Buf::<f32>::new(qw));
        for y in y0..y1 {
            up_row(&res.d, qw, qh, y, &mut acc, &mut tmp);
            for k in 0..n {
                up_row(&gi[k][0].d, qw, qh, y, &mut up, &mut tmp);
                up_row(&gw[k][0].d, qw, qh, y, &mut uw, &mut tmp);
                let (g, wo) = (&p1r[k].d[y * hw..][..hw], unsafe { ow[k].sl(y * hw, hw) });
                for x in 0..hw {
                    acc[x] += uw[x] * (g[x] as f32 - up[x]);
                    wo[x] = rnd8(uw[x] * 255.0);
                }
            }
            let d = unsafe { o.sl(y * hw, hw) };
            for x in 0..hw {
                d[x] = rnd8(acc[x]);
            }
        }
    });
    PROGRESS.store(55, Relaxed);
    lap(&mut t0, 10);
    // Full size, in place over the reference: row y only ever reads row y of the frames.
    let fy: [W<u8>; 3] = core::array::from_fn(|k| W::of(&mut f[k.min(n - 1)].y));
    let (wh, oh) = (&wh, &oh);
    par(h, 0, &|y0, y1| {
        let (mut acc, mut up, mut tmp, mut wf) = (Buf::<f32>::new(w), Buf::<f32>::new(w), Buf::<f32>::new(hw), Buf::<f32>::new(w));
        for y in y0..y1 {
            up_row(&oh.d, hw, hh, y, &mut acc, &mut tmp);
            for k in 0..n {
                up_row(&p1r[k].d, hw, hh, y, &mut up, &mut tmp);
                let (g, wt) = (unsafe { fy[k].sl(y * w, w) }, &wh[k].d[(y / 2) * hw..][..hw]);
                // The half-size weights spread to a full row first, so the sum below is a
                // straight run the compiler can vectorise.
                for (o, v) in wf.chunks_exact_mut(2).zip(wt) {
                    let f = *v as f32 * (1.0 / 255.0);
                    o[0] = f;
                    o[1] = f;
                }
                let (acc, up, wf, g) = (&mut acc[..w], &up[..w], &wf[..w], &g[..w]);
                for x in 0..w {
                    acc[x] += wf[x] * (g[x] as f32 - up[x]);
                }
            }
            let d = unsafe { fy[0].sl(y * w, w) };
            for x in 0..w {
                d[x] = rnd8(acc[x]);
            }
        }
    });
    // Chroma with the same weights, its strength following the fused luma so colour neither
    // washes out where shadows were lifted nor burns where highlights came down.
    let fu: [W<u8>; 3] = core::array::from_fn(|k| W::of(&mut f[k.min(n - 1)].u));
    let fv: [W<u8>; 3] = core::array::from_fn(|k| W::of(&mut f[k.min(n - 1)].v));
    par(hh, 0, &|y0, y1| {
        // Row y of the reference's chroma is read before it is written, and only by this band.
        for i in y0 * hw..y1 * hw {
            let (mut ys, mut us, mut vs) = (0f32, 0f32, 0f32);
            for k in 0..n {
                let g = wh[k].d[i] as f32;
                ys += g * p1r[k].d[i] as f32;
                let (pu, pv) = unsafe { (fu[k].sl(i, 1), fv[k].sl(i, 1)) };
                us += g * (pu[0] as f32 - 128.0);
                vs += g * (pv[0] as f32 - 128.0);
            }
            let r = clampf(1.0 + 0.8 * (oh.d[i] as f32 * 255.0 / maxf(ys, 255.0) - 1.0), 0.6, 1.8) / 255.0;
            let (pu, pv) = unsafe { (fu[0].sl(i, 1), fv[0].sl(i, 1)) };
            pu[0] = rnd8(128.0 + us * r);
            pv[0] = rnd8(128.0 + vs * r);
        }
    });
    lap(&mut t0, 11);
}

/// Aligns a stored EV bracket to its first frame and fuses it into that frame.
fn hdr(fr: &mut [Frame]) {
    let n = fr.len().min(3);
    let (w, h) = (fr[0].w, fr[0].h);
    let (mut lut, mut inv) = ([[0u8; 256]; 3], [[0u8; 256]; 3]);
    let rp = pyr(&fr[0].y, w, h);
    let mut t = now_ms();
    for k in 1..n {
        lut[k] = match_lut(&fr[k], &fr[0]);
        inv[k] = match_lut(&fr[0], &fr[k]);
        let mut m = Buf::<u8>::new(w * h);
        let (mo, src, l) = (W::of(&mut m), &fr[k].y, &lut[k]);
        par(h, 0, &|y0, y1| {
            let d = unsafe { mo.sl(y0 * w, (y1 - y0) * w) };
            for (o, v) in d.iter_mut().zip(&src[y0 * w..y1 * w]) {
                *o = l[*v as usize];
            }
        });
        let fld = align(&fr[0].y, &rp, &m, &pyr(&m, w, h), w, h);
        fr[k] = warp(&fr[k], &fld);
        PROGRESS.store(10 + 12 * k as i32, Relaxed);
    }
    lap(&mut t, 7);
    hdr_fuse(&mut fr[..n], &lut, &inv);
}

// ───────────────────────────── noise reduction ─────────────────────────────

/// 3x3 sigma filter with taps `step` apart: neighbours count by how close they are to the centre
/// (`t - |d|`, none beyond `t`), so flat areas average and edges stay put.
fn sigma_filter(src: &[u8], w: usize, h: usize, step: usize, t: i32, dst: &mut [u8]) {
    let o = W::of(dst);
    par(h, 0, &|y0, y1| {
        for y in y0..y1 {
            let (ym, yp) = (y.saturating_sub(step), (y + step).min(h - 1));
            let (r0, r1, r2) = (&src[ym * w..][..w], &src[y * w..][..w], &src[yp * w..][..w]);
            let d = unsafe { o.sl(y * w, w) };
            let px = |x: usize, xm: usize, xp: usize| -> u8 {
                let c = r1[x] as i32;
                let (mut s, mut ws) = (c * t, t);
                for n in [r0[xm], r0[x], r0[xp], r1[xm], r1[xp], r2[xm], r2[x], r2[xp]] {
                    let g = (t - (n as i32 - c).abs()).max(0);
                    s += g * n as i32;
                    ws += g;
                }
                ((s + ws / 2) / ws) as u8
            };
            let (lo, hi) = (step.min(w), w.saturating_sub(step).max(step.min(w)));
            for x in 0..lo {
                d[x] = px(x, x.saturating_sub(step), (x + step).min(w - 1));
            }
            // The interior, written over equal-length slices with the division in float: no
            // bounds checks and no integer divide, so it compiles to NEON.
            let n = hi - lo;
            let (a0, a1, a2) = (&r0[lo - step..][..n], &r0[lo..][..n], &r0[lo + step..][..n]);
            let (b0, b1, b2) = (&r1[lo - step..][..n], &r1[lo..][..n], &r1[lo + step..][..n]);
            let (c0, c1, c2) = (&r2[lo - step..][..n], &r2[lo..][..n], &r2[lo + step..][..n]);
            let dd = &mut d[lo..hi];
            for i in 0..n {
                let c = b1[i] as i32;
                let (mut s, mut ws) = (c * t, t);
                for v in [a0[i], a1[i], a2[i], b0[i], b2[i], c0[i], c1[i], c2[i]] {
                    let v = v as i32;
                    let g = (t - (v - c).abs()).max(0);
                    s += g * v;
                    ws += g;
                }
                dd[i] = ((s + ws / 2) as f32 / ws as f32) as i32 as u8;
            }
            for x in hi..w {
                d[x] = px(x, x.saturating_sub(step), (x + step).min(w - 1));
            }
        }
    });
}

fn luma_nr(f: &mut Frame, t: f32, passes: usize) {
    let mut tmp = Buf::<u8>::new(f.w * f.h);
    for p in 0..passes {
        let t = (if p == 0 { t } else { t * 0.6 }).clamp(1.0, 28.0) as i32;
        sigma_filter(&f.y, f.w, f.h, 1 << p, t, &mut tmp);
        mem::swap(&mut f.y, &mut tmp);
    }
}

/// Chroma noise: the same filter over ever wider taps (1, 2, 4 ... px of the half-size planes),
/// which is what reaches the big colour blotches of this sensor, guided by luma so colour does
/// not bleed across an edge that only the luma shows.
fn chroma_nr(f: &mut Frame, tc: f32, passes: usize) {
    let (cw, ch) = (f.w / 2, f.h / 2);
    let g = down2(&f.y, f.w, f.h);
    let (tc, ty) = (tc.clamp(2.0, 28.0) as i32, (tc as i32 + 10).min(40));
    let (mut nu, mut nv) = (Buf::<u8>::new(cw * ch), Buf::<u8>::new(cw * ch));
    for p in 0..passes {
        let st = 1usize << p;
        let (ou, ov) = (W::of(&mut nu), W::of(&mut nv));
        let (su, sv) = (&f.u, &f.v);
        par(ch, 0, &|y0, y1| {
            for y in y0..y1 {
                let (du, dv) = unsafe { (ou.sl(y * cw, cw), ov.sl(y * cw, cw)) };
                let ys = [y.saturating_sub(st) * cw, y * cw, (y + st).min(ch - 1) * cw];
                let px = |x: usize, du: &mut [u8], dv: &mut [u8]| {
                    let xs = [x.saturating_sub(st), x, (x + st).min(cw - 1)];
                    let c = y * cw + x;
                    let (u0, v0, g0) = (su[c] as i32, sv[c] as i32, g.d[c] as i32);
                    let (mut au, mut av, mut ws) = (0i32, 0i32, 0i32);
                    for yo in ys {
                        for xo in xs {
                            let i = yo + xo;
                            let (u, v) = (su[i] as i32, sv[i] as i32);
                            let wc = (tc - (u - u0).abs().max((v - v0).abs())).max(0);
                            let wl = (ty - (g.d[i] as i32 - g0).abs()).max(0);
                            au += wc * wl * u;
                            av += wc * wl * v;
                            ws += wc * wl;
                        }
                    }
                    du[x] = ((au + ws / 2) / ws) as u8;
                    dv[x] = ((av + ws / 2) / ws) as u8;
                };
                let (lo, hi) = (st.min(cw), cw.saturating_sub(st).max(st.min(cw)));
                for x in (0..lo).chain(hi..cw) {
                    px(x, du, dv);
                }
                // The interior: branch-free over equal-length slices, the divide in float (the
                // sums stay under 2^24, so it is exact enough to round the same way).
                let n = hi - lo;
                let (uc, vc, gc) = (&su[ys[1] + lo..][..n], &sv[ys[1] + lo..][..n], &g.d[ys[1] + lo..][..n]);
                let (eu, ev) = (&mut du[lo..hi], &mut dv[lo..hi]);
                let mut acc = [[0i32; 3]; 64];
                let mut x = 0;
                while x < n {
                    let m = (n - x).min(64);
                    let acc = &mut acc[..m];
                    acc.fill([0; 3]);
                    for yo in ys {
                        for xo in [lo - st, lo, lo + st] {
                            let (tu, tv, tg) = (&su[yo + xo + x..][..m], &sv[yo + xo + x..][..m], &g.d[yo + xo + x..][..m]);
                            let (cu, cv, cg) = (&uc[x..][..m], &vc[x..][..m], &gc[x..][..m]);
                            for i in 0..m {
                                let (u, v) = (tu[i] as i32, tv[i] as i32);
                                let wc = (tc - (u - cu[i] as i32).abs().max((v - cv[i] as i32).abs())).max(0);
                                let wl = (ty - (tg[i] as i32 - cg[i] as i32).abs()).max(0);
                                let k = wc * wl;
                                acc[i][0] += k * u;
                                acc[i][1] += k * v;
                                acc[i][2] += k;
                            }
                        }
                    }
                    for i in 0..m {
                        let r = 1.0 / acc[i][2] as f32;
                        eu[x + i] = (acc[i][0] as f32 * r + 0.5) as i32 as u8;
                        ev[x + i] = (acc[i][1] as f32 * r + 0.5) as i32 as u8;
                    }
                    x += m;
                }
            }
        });
        mem::swap(&mut f.u, &mut nu);
        mem::swap(&mut f.v, &mut nv);
    }
}

// ───────────────────────────── portrait ─────────────────────────────

/// Background blur for Portrait. The matte is a head-and-shoulders shape hung from each detected
/// face (`faces` are left, top, right, bottom as fractions of the frame; without one, a subject
/// in the upper middle is assumed), snapped to the picture's own edges by a guided filter. The
/// background is blurred in linear light, subject excluded, so highlights bloom instead of
/// greying and nothing of the subject smears into the blur; then two strengths are blended by
/// the matte. `rot` says which way is down in the sensor's frame.
pub(crate) fn portrait(f: &mut Frame, faces: &[[f32; 4]], rot: i32) {
    let (w, h, hw, hh) = (f.w, f.h, f.w / 2, f.h / 2);
    let l2 = {
        let l1 = down2(&f.y, w, h);
        down2(&l1.d, l1.w, l1.h)
    };
    let l3 = down2(&l2.d, l2.w, l2.h);
    let (qw, qh, mw, mh) = (l2.w, l2.h, l3.w, l3.h);
    let (dx, dy) = match rot {
        90 => (1.0, 0.0),
        180 => (0.0, -1.0),
        270 => (-1.0, 0.0),
        _ => (0.0f32, 1.0f32),
    };
    let mut fc = [[0f32; 3]; 4];
    let mut nf = faces.len().min(4);
    for (c, r) in fc.iter_mut().zip(faces) {
        *c = [(r[0] + r[2]) * 0.5 * mw as f32, (r[1] + r[3]) * 0.5 * mh as f32, maxf((r[2] - r[0]) * mw as f32, (r[3] - r[1]) * mh as f32)];
    }
    if nf == 0 {
        let along = absf(dx) * mw as f32 + absf(dy) * mh as f32;
        fc[0] = [mw as f32 * 0.5 - dx * 0.13 * along, mh as f32 * 0.5 - dy * 0.13 * along, 0.27 * mw.min(mh) as f32];
        nf = 1;
    }
    let n = mw * mh;
    let (mut m, mut gd) = (Buf::<f32>::new(n), Buf::<f32>::new(n));
    for y in 0..mh {
        for x in 0..mw {
            let mut best = 0f32;
            for c in &fc[..nf] {
                let (px, py, s) = (x as f32 + 0.5 - c[0], y as f32 + 0.5 - c[1], maxf(c[2], 2.0));
                let (a, b) = (px * dx + py * dy, absf(py * dx - px * dy));
                let (eb, ea) = (b / (0.8 * s), (a + 0.15 * s) / s);
                let head = smooth((1.3 - eb * eb - ea * ea) / 0.6);
                let wide = minf(s + 0.7 * (a - 0.45 * s), 2.3 * s);
                let body = smooth((wide - b) / (0.35 * s)) * smooth((a - 0.45 * s) / (0.3 * s));
                best = maxf(best, maxf(head, body));
            }
            m[y * mw + x] = best;
            gd[y * mw + x] = l3.d[y * mw + x] as f32 / 255.0;
        }
    }
    guided(&gd, &mut m, mw, mh, (mw.min(mh) / 18).max(2), 0.004);
    let mut m8 = Plane::new(mw, mh);
    for i in 0..n {
        m8.d[i] = rnd8(smooth((m[i] - 0.25) * 2.0) * 255.0);
    }
    PROGRESS.store(62, Relaxed);

    // Quarter size: weight, weighted linear luma, and luminance-weighted chroma.
    let qn = qw * qh;
    let mut pl: [Buf<f32>; 5] = core::array::from_fn(|_| Buf::new(qn));
    let mut t = Buf::<f32>::new(qn);
    let mut lin = [0f32; 256];
    for (i, l) in lin.iter_mut().enumerate() {
        *l = unsafe { powf(i as f32 / 255.0, 2.2) };
    }
    let (mut tmp, mut row) = (Buf::<u32>::new(mw), Buf::<u8>::new(qw));
    for y in 0..qh {
        bilerp_row(&m8.d, mw, mh, qw, qh, y, &mut tmp, &mut row);
        for x in 0..qw {
            let (i, c) = (y * qw + x, (2 * y).min(hh - 1) * hw + (2 * x).min(hw - 1));
            let o = 1.004 - row[x] as f32 / 255.0;
            let l = lin[l2.d[i] as usize];
            let lw = o * (l + 0.03);
            pl[0][i] = o;
            pl[1][i] = o * l;
            pl[2][i] = lw;
            pl[3][i] = lw * (f.u[c] as f32 - 128.0);
            pl[4][i] = lw * (f.v[c] as f32 - 128.0);
        }
    }
    let r2 = ((qw.max(qh) as f32 * 0.014) as usize).max(2);
    let mut bl: [[Plane; 3]; 2] = core::array::from_fn(|_| core::array::from_fn(|_| Plane::new(qw, qh)));
    for (s, b) in bl.iter_mut().enumerate() {
        let r = if s == 0 { (r2 / 3).max(1) } else { r2 };
        for p in pl.iter_mut() {
            boxf(p, &mut t, qw, qh, r);
            boxf(p, &mut t, qw, qh, r);
        }
        for i in 0..qn {
            b[0].d[i] = rnd8(unsafe { powf(clampf(pl[1][i] / pl[0][i], 0.0, 1.0), 1.0 / 2.2) } * 255.0);
            b[1].d[i] = rnd8(128.0 + pl[3][i] / pl[2][i]);
            b[2].d[i] = rnd8(128.0 + pl[4][i] / pl[2][i]);
        }
        PROGRESS.store(66 + 4 * s as i32, Relaxed);
    }
    // Compose: sharp -> light blur -> heavy blur as the matte falls from 1 to 0.
    let mix = |src: &mut [u8], m: &[u8], a: &[u8], b: &[u8]| {
        for x in 0..src.len() {
            let k = 255 - m[x] as i32;
            let (lo, hi, t) = if k < 128 { (src[x] as i32, a[x] as i32, 2 * k) } else { (a[x] as i32, b[x] as i32, 2 * (k - 128) + 1) };
            src[x] = (lo + (((hi - lo) * t + 127) >> 8)) as u8;
        }
    };
    let (bl, m8r) = (&bl, &m8);
    let o = W::of(&mut f.y);
    par(h, 0, &|y0, y1| {
        let (mut tm, mut tq) = (Buf::<u32>::new(mw), Buf::<u32>::new(qw));
        let (mut rm, mut ra, mut rb) = (Buf::<u8>::new(w), Buf::<u8>::new(w), Buf::<u8>::new(w));
        for y in y0..y1 {
            bilerp_row(&m8r.d, mw, mh, w, h, y, &mut tm, &mut rm);
            bilerp_row(&bl[0][0].d, qw, qh, w, h, y, &mut tq, &mut ra);
            bilerp_row(&bl[1][0].d, qw, qh, w, h, y, &mut tq, &mut rb);
            mix(unsafe { o.sl(y * w, w) }, &rm, &ra, &rb);
        }
    });
    let (ou, ov) = (W::of(&mut f.u), W::of(&mut f.v));
    par(hh, 0, &|y0, y1| {
        let (mut tm, mut tq) = (Buf::<u32>::new(mw), Buf::<u32>::new(qw));
        let (mut rm, mut ra, mut rb) = (Buf::<u8>::new(hw), Buf::<u8>::new(hw), Buf::<u8>::new(hw));
        for y in y0..y1 {
            bilerp_row(&m8r.d, mw, mh, hw, hh, y, &mut tm, &mut rm);
            for (c, o) in [(1, ou), (2, ov)] {
                bilerp_row(&bl[0][c].d, qw, qh, hw, hh, y, &mut tq, &mut ra);
                bilerp_row(&bl[1][c].d, qw, qh, hw, hh, y, &mut tq, &mut rb);
                mix(unsafe { o.sl(y * hw, hw) }, &rm, &ra, &rb);
            }
        }
    });
    // A light touch on skin: a third of the way to an edge-preserving smooth, fading out to the
    // rim of the face so eyes, brows and hairline keep their bite.
    for r in faces.iter().take(4) {
        let (x0, y0) = ((clampf(r[0], 0.0, 1.0) * w as f32) as usize, (clampf(r[1], 0.0, 1.0) * h as f32) as usize);
        let (x1, y1) = ((clampf(r[2], 0.0, 1.0) * w as f32) as usize, (clampf(r[3], 0.0, 1.0) * h as f32) as usize);
        if x1 < x0 + 8 || y1 < y0 + 8 {
            continue;
        }
        let (rw, rh) = (x1 - x0, y1 - y0);
        let (mut a, mut b) = (Buf::<u8>::new(rw * rh), Buf::<u8>::new(rw * rh));
        for y in 0..rh {
            a[y * rw..y * rw + rw].copy_from_slice(&f.y[(y0 + y) * w + x0..][..rw]);
        }
        sigma_filter(&a, rw, rh, 2, 14, &mut b);
        for y in 0..rh {
            let ey = (y as f32 + 0.5) / rh as f32 * 2.0 - 1.0;
            for x in 0..rw {
                let ex = (x as f32 + 0.5) / rw as f32 * 2.0 - 1.0;
                let k = (smooth((1.0 - ex * ex - ey * ey) * 2.0) * 90.0) as i32;
                let i = (y0 + y) * w + x0 + x;
                f.y[i] = (a[y * rw + x] as i32 + (((b[y * rw + x] as i32 - a[y * rw + x] as i32) * k) >> 8)) as u8;
            }
        }
    }
}

// ───────────────────────────── tone and colour ─────────────────────────────

pub(crate) const NATURAL: i32 = 0;
pub(crate) const VIVID: i32 = 1;
pub(crate) const LEICA: i32 = 2;
pub(crate) const MONO: i32 = 3;

/// A colour profile: a tone curve, saturation and a tint by brightness, vibrance, vignette.
pub(crate) struct Look {
    curve: [u8; 256],
    sat: [u16; 256],
    tu: [i8; 256],
    tv: [i8; 256],
    vib: i32,
    vig: i32,
    mono: bool,
}

/// Pixel Natural: a gentle S (shadows roll off crisply, highlights keep their shoulder), a touch
/// of saturation, shadows a shade cool. Vivid: more of both, vibrance lifting the dull colours
/// first. Leica Moody: blacks set down, a deep filmic S, colour held back, teal shadows against
/// warm highlights, a vignette. Monochrome: a red-filtered black and white with a firm curve.
pub(crate) fn look(profile: i32) -> Look {
    let (con, gam, crush, sat, vib, vig) = match profile {
        VIVID => (0.24, 1.0, 0.0, 1.30, 64, 0),
        LEICA => (0.32, 1.08, 0.03, 0.86, 0, 300),
        MONO => (0.30, 1.0, 0.01, 1.0, 0, 0),
        _ => (0.16f32, 1.0f32, 0.0f32, 1.10f32, 0, 0),
    };
    let mut k = Look { curve: [0; 256], sat: [0; 256], tu: [0; 256], tv: [0; 256], vib, vig, mono: profile == MONO };
    for i in 0..256 {
        let v = i as f32;
        let x = maxf(0.0, (v / 255.0 - crush) / (1.0 - crush));
        let x = x - con * unsafe { sinf(2.0 * PI * x) } / (2.0 * PI);
        k.curve[i] = rnd8(unsafe { powf(maxf(x, 0.0), gam) } * 255.0);
        // Colour fades out of clipped highlights and out of the noise floor.
        k.sat[i] = (sat * (1.0 - 0.5 * smooth((v - 228.0) / 27.0)) * (0.55 + 0.45 * smooth(v / 28.0)) * 256.0) as u16;
        let (sh, hl) = (1.0 - smooth(v / 90.0), smooth((v - 150.0) / 105.0));
        let (tu, tv) = match profile {
            NATURAL => (0.5 + 1.5 * sh, -0.5 - sh),
            LEICA => (1.5 * sh - 2.0 * hl, -2.0 * sh + 2.5 * hl),
            _ => (0.0, 0.0),
        };
        k.tu[i] = (tu + if tu < 0.0 { -0.5 } else { 0.5 }) as i8;
        k.tv[i] = (tv + if tv < 0.0 { -0.5 } else { 0.5 }) as i8;
    }
    k
}

pub(crate) struct Tone {
    /// How far the darkest areas are lifted (gain 1 + shadows at black), scaled by how dark the scene is.
    pub shadows: f32,
    /// How far the brightest areas are pulled down.
    pub highlights: f32,
    /// Micro-contrast against the local base, Q8.
    pub local: i32,
    /// Sky-black levels for astrophotography instead of the gentle everyday ones.
    pub astro: bool,
}

/// Local tone mapping and colour in one pass each over luma and chroma.
///
/// Luma: a gain looked up from an edge-preserving base (1/8 size, guided filter, so no halos
/// around the skyline), a little micro-contrast against that base, the vignette, then levels and
/// the profile's curve. Chroma follows the luma change so saturation survives the lift, then
/// takes the profile's saturation, vibrance and tint and a slight grey-world correction.
pub(crate) fn tone(f: &mut Frame, tn: &Tone, lk: &Look) {
    let (w, h, hw, hh) = (f.w, f.h, f.w / 2, f.h / 2);
    let mut hist = [0u32; 256];
    for y in (0..h).step_by(3) {
        for x in (0..w).step_by(3) {
            hist[f.y[y * w + x] as usize] += 1;
        }
    }
    let (plo, med, phi) = (pct(&hist, 0.005), pct(&hist, 0.5), pct(&hist, 0.997));
    let (black, gain) = if tn.astro {
        // The sky's own level goes down to a deep, clean dark; the stars are stretched up to white.
        let b = med * 0.82;
        (b, clampf(240.0 / maxf(phi - b, 1.0), 1.0, 3.2))
    } else {
        let b = minf(plo, 24.0) * 0.6;
        let g = 255.0 / (255.0 - b);
        (b, clampf(250.0 / maxf(phi - b, 1.0), g, g * 1.1))
    };
    let mut fin = [0u8; 256];
    for (i, o) in fin.iter_mut().enumerate() {
        *o = lk.curve[rnd8((i as f32 - black) * gain) as usize];
    }
    let (sh, hl) = (tn.shadows * clampf((120.0 - med) / 100.0, 0.2, 1.0), tn.highlights);
    let mut glut = [0i32; 256];
    for (i, g) in glut.iter_mut().enumerate() {
        let v = i as f32;
        let (a, b) = (maxf(1.0 - v / 120.0, 0.0), maxf((v - 150.0) / 105.0, 0.0));
        *g = ((1.0 + sh * a * a - hl * b * b) * 1024.0) as i32;
    }
    let base = {
        let l1 = down2(&f.y, w, h);
        let l2 = down2(&l1.d, l1.w, l1.h);
        let mut l3 = down2(&l2.d, l2.w, l2.h);
        let n = l3.w * l3.h;
        let (mut g, mut p) = (Buf::<f32>::new(n), Buf::<f32>::new(n));
        for i in 0..n {
            g[i] = l3.d[i] as f32 / 255.0;
            p[i] = g[i];
        }
        guided(&g, &mut p, l3.w, l3.h, (l3.w.min(l3.h) / 20).max(2), 0.01);
        for i in 0..n {
            l3.d[i] = rnd8(p[i] * 255.0);
        }
        l3
    };
    let den = ((w * w + h * h) / 4).max(1) as u64;
    let mut xx = Buf::<u32>::new(w);
    for x in 0..w {
        let d = x as i64 - (w / 2) as i64;
        xx[x] = ((d * d) as u64 * 1024 / den) as u32;
    }
    let mut ny = Buf::<u8>::new(w * h);
    let o = W::of(&mut ny);
    let (src, fu, fv, xx) = (&f.y, &f.u, &f.v, &xx);
    par(h, 0, &|y0, y1| {
        let (mut tmp, mut br) = (Buf::<u32>::new(base.w), Buf::<u8>::new(w));
        for y in y0..y1 {
            bilerp_row(&base.d, base.w, base.h, w, h, y, &mut tmp, &mut br);
            let dy = y as i64 - (h / 2) as i64;
            let yy = ((dy * dy) as u64 * 1024 / den) as i32;
            let (s, d) = (&src[y * w..][..w], unsafe { o.sl(y * w, w) });
            let (ur, vr) = (&fu[(y / 2) * hw..][..hw], &fv[(y / 2) * hw..][..hw]);
            for x in 0..w {
                let b = br[x] as i32;
                let mut v = s[x] as i32;
                if lk.mono {
                    v = (v + ((77 * (vr[x / 2] as i32 - 128) - 30 * (ur[x / 2] as i32 - 128)) >> 8)).clamp(0, 255);
                }
                v = ((v * glut[b as usize]) >> 10) + ((tn.local * (v - b)) >> 8);
                if lk.vig > 0 {
                    let r2 = xx[x] as i32 + yy;
                    v = (v * (1024 - ((((lk.vig * r2) >> 10) * r2) >> 10))) >> 10;
                }
                d[x] = fin[cl8(v) as usize];
            }
        }
    });
    // Grey world, gently: the average of the nearly neutral midtones is nudged toward neutral.
    let (mut su, mut sv, mut cnt) = (0i64, 0i64, 0i64);
    if !tn.astro && !lk.mono {
        for y in (0..hh).step_by(2) {
            for x in (0..hw).step_by(2) {
                let (cu, cv, l) = (f.u[y * hw + x] as i32 - 128, f.v[y * hw + x] as i32 - 128, f.y[2 * y * w + 2 * x]);
                if cu.abs() < 24 && cv.abs() < 24 && (40..220).contains(&l) {
                    su += cu as i64;
                    sv += cv as i64;
                    cnt += 1;
                }
            }
        }
    }
    let (au, av) = if cnt > (hw * hh / 40) as i64 {
        ((clampf(-0.35 * su as f32 / cnt as f32, -3.0, 3.0) * 256.0) as i32, (clampf(-0.35 * sv as f32 / cnt as f32, -3.0, 3.0) * 256.0) as i32)
    } else {
        (0, 0)
    };
    let (ou, ov, nyr) = (W::of(&mut f.u), W::of(&mut f.v), &ny);
    par(hh, 0, &|y0, y1| {
        for y in y0..y1 {
            let (du, dv) = unsafe { (ou.sl(y * hw, hw), ov.sl(y * hw, hw)) };
            if lk.mono {
                du.fill(128);
                dv.fill(128);
                continue;
            }
            let (a0, a1, b0, b1) = (&src[2 * y * w..][..w], &src[(2 * y + 1) * w..][..w], &nyr[2 * y * w..][..w], &nyr[(2 * y + 1) * w..][..w]);
            for x in 0..hw {
                let yo = a0[2 * x] as i32 + a0[2 * x + 1] as i32 + a1[2 * x] as i32 + a1[2 * x + 1] as i32;
                let yn = b0[2 * x] as i32 + b0[2 * x + 1] as i32 + b1[2 * x] as i32 + b1[2 * x + 1] as i32;
                let ratio = (((yn + 8) << 8) / (yo + 8)).clamp(128, 560);
                let l = (yn >> 2) as usize;
                let (cu, cv) = (du[x] as i32 - 128, dv[x] as i32 - 128);
                let mut s = (lk.sat[l] as i32 * (256 + (((ratio - 256) * 3) >> 2))) >> 8;
                s += (s * lk.vib * (96 - cu.abs().max(cv.abs())).max(0) / 96) >> 8;
                let k = (yn >> 2).min(160);
                du[x] = cl8(128 + ((cu * s) >> 8) + lk.tu[l] as i32 + ((au * k) >> 15));
                dv[x] = cl8(128 + ((cv * s) >> 8) + lk.tv[l] as i32 + ((av * k) >> 15));
            }
        }
    });
    f.y = ny;
}

/// Unsharp mask without the halos: detail under `core` levels (noise) is left alone, and the
/// result may not overshoot the local 3x3 range by more than an eighth of it.
pub(crate) fn sharpen(f: &mut Frame, amt: i32, core: i32) {
    let (w, h) = (f.w, f.h);
    let mut out = Buf::<u8>::new(w * h);
    out.copy_from_slice(&f.y);
    let (o, src) = (W::of(&mut out), &f.y);
    par(h - 2, 0, &|y0, y1| {
        for y in y0 + 1..y1 + 1 {
            let d = unsafe { o.sl(y * w, w) };
            let (a, b, c) = (&src[(y - 1) * w..][..w], &src[y * w..][..w], &src[(y + 1) * w..][..w]);
            // Branch-free over equal-length slices so it vectorises: detail under the core gets
            // e = 0, and the clamp to the local range is then a no-op.
            let n = w - 2;
            let (a0, a1, a2) = (&a[..n], &a[1..][..n], &a[2..][..n]);
            let (b0, b1, b2) = (&b[..n], &b[1..][..n], &b[2..][..n]);
            let (c0, c1, c2) = (&c[..n], &c[1..][..n], &c[2..][..n]);
            let dd = &mut d[1..w - 1];
            for i in 0..n {
                let v = b1[i] as i32;
                let (p0, p1, p2, p3, p4, p5, p6, p7) =
                    (a0[i] as i32, a1[i] as i32, a2[i] as i32, b0[i] as i32, b2[i] as i32, c0[i] as i32, c1[i] as i32, c2[i] as i32);
                let d16 = 12 * v - 2 * (p1 + p3 + p4 + p6) - (p0 + p2 + p5 + p7);
                let mag = (d16.abs() - core * 16).max(0);
                let mn = v.min(p0).min(p1).min(p2).min(p3).min(p4).min(p5).min(p6).min(p7);
                let mx = v.max(p0).max(p1).max(p2).max(p3).max(p4).max(p5).max(p6).max(p7);
                let m = 2 + (mx - mn) / 8;
                let e = (mag * amt) >> 12;
                let e = if d16 < 0 { -e } else { e };
                dd[i] = (v + e).clamp(mn - m, mx + m).clamp(0, 255) as u8;
            }
        }
    });
    f.y = out;
}

// ───────────────────────────── a capture ─────────────────────────────

pub(crate) const PHOTO: i32 = 0;
pub(crate) const NIGHT: i32 = 1;
pub(crate) const PORTRAIT: i32 = 2;
pub(crate) const ASTRO: i32 = 3;

/// `nativeCamAdd` flags.
pub(crate) const F_STACK: i32 = 1;
pub(crate) const F_DEHOT: i32 = 2;

/// One shutter press: either a stack being accumulated, or up to three stored frames (a single
/// shot, or the EV bracket of HDR+).
pub(crate) struct Session {
    fr: [Option<Frame>; 3],
    nf: usize,
    stack: Option<Stack>,
    count: i32,
}

impl Session {
    pub(crate) const fn new() -> Self {
        Session { fr: [None, None, None], nf: 0, stack: None, count: 0 }
    }

    /// Takes a frame; returns how many are in, or -1 if this one does not fit the others.
    pub(crate) fn add(&mut self, mut f: Frame, flags: i32) -> i32 {
        let first = self.stack.as_ref().map(|s| (s.r.w, s.r.h)).or(self.fr[0].as_ref().map(|r| (r.w, r.h)));
        if first.is_some_and(|d| d != (f.w, f.h)) {
            return -1;
        }
        if flags & F_STACK != 0 {
            if flags & F_DEHOT != 0 {
                dehot(&mut f);
            }
            match self.stack.as_mut() {
                None => self.stack = Some(stack_begin(f)),
                Some(s) => {
                    stack_add(s, &f);
                }
            }
        } else if self.nf < 3 {
            self.fr[self.nf] = Some(f);
            self.nf += 1;
        }
        self.count += 1;
        self.count
    }

    /// Merges whatever was added and finishes it. The session is empty afterwards.
    pub(crate) fn finish(&mut self, p: &Params) -> Option<Frame> {
        PROGRESS.store(5, Relaxed);
        let mut t = now_ms();
        for s in &STAGE[..7] {
            s.store(0, Relaxed);
        }
        let mut f = if let Some(s) = self.stack.take() {
            stack_resolve(s)
        } else if self.nf >= 2 && p.hdr == 2 {
            let mut fr = [self.fr[0].take()?, self.fr[1].take()?, self.fr[2].take().unwrap_or_else(|| Frame::new(0, 0))];
            let n = self.nf;
            hdr(&mut fr[..n]);
            let [f, _, _] = fr;
            f
        } else {
            self.fr[0].take()?
        };
        self.fr = [None, None, None];
        self.nf = 0;
        PROGRESS.store(60, Relaxed);
        lap(&mut t, 0);
        let sg = noise(&f.y, f.w, f.h);
        // Daylight frames arrive clean (the ISP has denoised a single shot, a stack has averaged
        // its own): the luma filter would only cost detail and time there, and one chroma pass
        // is plenty. Night and Astro always get the full treatment.
        let (lt, lp, ct, cp) = match p.mode {
            NIGHT => (3.0 * sg + 2.0, 2, 4.0 * sg + 10.0, 4),
            ASTRO => (3.0 * sg + 3.0, 3, 28.0, 5),
            _ => (minf(1.6 * sg + 1.0, 10.0), (sg >= 1.8) as usize, minf(3.0 * sg + 5.0, 14.0), if sg < 2.5 { 1 } else { 2 }),
        };
        luma_nr(&mut f, lt, lp);
        lap(&mut t, 1);
        chroma_nr(&mut f, ct, cp);
        lap(&mut t, 2);
        if p.mode == PORTRAIT {
            portrait(&mut f, &p.faces[..p.nf], p.rot);
        }
        lap(&mut t, 3);
        PROGRESS.store(75, Relaxed);
        let tn = match p.mode {
            NIGHT => Tone { shadows: 0.9, highlights: 0.15, local: 30, astro: false },
            ASTRO => Tone { shadows: 0.0, highlights: 0.0, local: 36, astro: true },
            PORTRAIT => Tone { shadows: 0.3, highlights: 0.1, local: 20, astro: false },
            _ if p.hdr == 2 => Tone { shadows: 0.25, highlights: 0.1, local: 34, astro: false },
            _ if p.hdr == 1 => Tone { shadows: 0.5, highlights: 0.18, local: 30, astro: false },
            _ => Tone { shadows: 0.3, highlights: 0.1, local: 24, astro: false },
        };
        tone(&mut f, &tn, &look(p.profile));
        lap(&mut t, 4);
        PROGRESS.store(90, Relaxed);
        let amt = [70, 150, 250][p.sharp.clamp(0, 2) as usize] * if p.mode == NIGHT { 7 } else { 10 } / 10;
        sharpen(&mut f, amt, if p.mode == NIGHT || p.mode == ASTRO { 2 } else { 1 });
        lap(&mut t, 5);
        PROGRESS.store(95, Relaxed);
        Some(f)
    }
}

pub(crate) struct Params {
    pub mode: i32,
    /// 0 off, 1 HDR (a short same-exposure stack), 2 HDR+ (an EV bracket to fuse).
    pub hdr: i32,
    pub profile: i32,
    pub sharp: i32,
    pub rot: i32,
    pub mirror: bool,
    pub faces: [[f32; 4]; 4],
    pub nf: usize,
}

impl Params {
    /// `[mode, hdr, profile, sharpness, rotation, mirror, faces, 4 x (l, t, r, b)]`
    pub(crate) fn parse(v: &[f32; 24]) -> Self {
        let mut p = Params {
            mode: v[0] as i32, hdr: v[1] as i32, profile: v[2] as i32, sharp: v[3] as i32, rot: v[4] as i32,
            mirror: v[5] != 0.0, faces: [[0.0; 4]; 4], nf: (v[6] as usize).min(4),
        };
        for i in 0..p.nf {
            p.faces[i].copy_from_slice(&v[7 + 4 * i..11 + 4 * i]);
        }
        p
    }
}

// ───────────────────────────── JNI ─────────────────────────────

#[cfg(target_os = "android")]
mod jni {
    use super::*;

    const GET_DIRECT_BUFFER_ADDRESS: usize = 230;
    const GET_DIRECT_BUFFER_CAPACITY: usize = 231;

    #[link(name = "jnigraphics")]
    extern "C" {
        fn AndroidBitmap_getInfo(env: Env, bmp: Obj, info: *mut [u32; 5]) -> i32;
        fn AndroidBitmap_lockPixels(env: Env, bmp: Obj, out: *mut *mut c_void) -> i32;
        fn AndroidBitmap_unlockPixels(env: Env, bmp: Obj) -> i32;
    }

    unsafe fn direct<'a>(env: Env, b: Obj) -> Option<&'a [u8]> {
        if b.is_null() {
            return None;
        }
        let addr: unsafe extern "C" fn(Env, Obj) -> *mut c_void = vt(env, GET_DIRECT_BUFFER_ADDRESS);
        let cap: unsafe extern "C" fn(Env, Obj) -> i64 = vt(env, GET_DIRECT_BUFFER_CAPACITY);
        let (p, n) = (addr(env, b), cap(env, b));
        if p.is_null() || n <= 0 { None } else { Some(slice::from_raw_parts(p as *const u8, n as usize)) }
    }

    /// `long nativeCamNew()`: a capture session; free it with `nativeCamFree`.
    #[no_mangle]
    pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeCamNew(_env: Env, _c: Obj) -> i64 {
        let s = malloc(mem::size_of::<Session>()) as *mut Session;
        if !s.is_null() {
            ptr::write(s, Session::new());
        }
        s as i64
    }

    #[no_mangle]
    pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeCamFree(_env: Env, _c: Obj, h: i64) {
        let s = h as *mut Session;
        if !s.is_null() {
            ptr::drop_in_place(s);
            free(s as *mut c_void);
        }
    }

    /// `int nativeCamAdd(long h, ByteBuffer y, u, v, int yStride, int uvStride, int uvPixel,
    /// int w, int hgt, int cx, int cy, int cw, int ch, int flags)`
    ///
    /// Copies the crop of one YUV_420_888 image in (the Image can be closed on return) and, with
    /// F_STACK, aligns and accumulates it right away. Returns the frame count, or < 0.
    #[no_mangle]
    pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeCamAdd(
        env: Env, _c: Obj, h: i64, y: Obj, u: Obj, v: Obj, ys: i32, cs: i32, cp: i32,
        w: i32, hgt: i32, cx: i32, cy: i32, cw: i32, ch: i32, flags: i32,
    ) -> i32 {
        let s = h as *mut Session;
        let (Some(y), Some(u), Some(v)) = (direct(env, y), direct(env, u), direct(env, v)) else {
            return -2;
        };
        if s.is_null() || ys <= 0 || cs <= 0 || cp <= 0 || w <= 0 || hgt <= 0 || cx < 0 || cy < 0 || cw <= 0 || ch <= 0 {
            return -2;
        }
        match ingest(y, u, v, ys as usize, cs as usize, cp as usize, w as usize, hgt as usize, cx as usize, cy as usize, cw as usize, ch as usize) {
            Some(f) => (*s).add(f, flags),
            None => -3,
        }
    }

    /// `int nativeCamAddBitmap(long h, Bitmap src)`: ingests one RGBA_8888 image (a decoded JPEG)
    /// as the session's single frame, for a camera that gives an app no usable YUV stream. Returns < 0 on error.
    #[no_mangle]
    pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeCamAddBitmap(env: Env, _c: Obj, h: i64, src: Obj) -> i32 {
        let s = h as *mut Session;
        if s.is_null() || src.is_null() {
            return -2;
        }
        let mut info = [0u32; 5];
        let mut px: *mut c_void = ptr::null_mut();
        if AndroidBitmap_getInfo(env, src, &mut info) != 0 || info[3] != 1 {
            return -4;
        }
        let (w, hgt, stride) = (info[0] as usize, info[1] as usize, info[2] as usize);
        if AndroidBitmap_lockPixels(env, src, &mut px) != 0 || px.is_null() {
            return -5;
        }
        let f = from_rgba(slice::from_raw_parts(px as *const u8, stride * hgt), w, hgt, stride);
        AndroidBitmap_unlockPixels(env, src);
        match f {
            Some(f) => (*s).add(f, 0),
            None => -3,
        }
    }

    /// `int nativeCamFinish(long h, float[] params, byte[] nv21, Bitmap thumb)`
    ///
    /// Merges and finishes the session into `nv21`, upright (the crop's size, swapped for a
    /// 90/270 rotation; w * h * 3 / 2 bytes), and a small ARGB_8888 `thumb` of the same shape
    /// with even sides. Returns 1, or <= 0 with both untouched.
    #[no_mangle]
    pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeCamFinish(env: Env, _c: Obj, h: i64, params: Obj, nv21: Obj, thumb: Obj) -> i32 {
        let s = h as *mut Session;
        let mut v = [0f32; 24];
        if s.is_null() || nv21.is_null() || thumb.is_null() || get_region(env, params, GET_FLOAT_ARRAY_REGION, &mut v) < 7 {
            return -2;
        }
        let len: unsafe extern "C" fn(Env, Obj) -> i32 = vt(env, GET_ARRAY_LENGTH);
        let n = len(env, nv21) as usize;
        let p = Params::parse(&v);
        let Some(f) = (*s).finish(&p) else {
            return 0;
        };
        let mut t = now_ms();
        let swap = p.rot == 90 || p.rot == 270;
        let (ow, oh) = if swap { (f.h, f.w) } else { (f.w, f.h) };
        let mut info = [0u32; 5];
        let mut px: *mut c_void = ptr::null_mut();
        if n < ow * oh * 3 / 2 || AndroidBitmap_getInfo(env, thumb, &mut info) != 0 || info[3] != 1 || info[0] % 2 != 0 || info[1] % 2 != 0 || info[0] < 2 || info[1] < 2 {
            return -4;
        }
        let (tw, th) = (info[0] as usize, info[1] as usize);
        let small = if swap { shrink(&f, th, tw) } else { shrink(&f, tw, th) };
        if AndroidBitmap_lockPixels(env, thumb, &mut px) != 0 || px.is_null() {
            return -5;
        }
        let stride = info[2] as usize;
        let mut ok = to_rgba(&small, p.rot, p.mirror, slice::from_raw_parts_mut(px as *mut u8, stride * th), stride);
        AndroidBitmap_unlockPixels(env, thumb);
        let get: unsafe extern "C" fn(Env, Obj, *mut u8) -> *mut c_void = vt(env, GET_PRIMITIVE_ARRAY_CRITICAL);
        let rel: unsafe extern "C" fn(Env, Obj, *mut c_void, i32) = vt(env, RELEASE_PRIMITIVE_ARRAY_CRITICAL);
        let d = get(env, nv21, ptr::null_mut());
        if d.is_null() {
            return -5;
        }
        ok &= to_nv21(&f, p.rot, p.mirror, slice::from_raw_parts_mut(d as *mut u8, n));
        rel(env, nv21, d, 0);
        lap(&mut t, 6);
        PROGRESS.store(100, Relaxed);
        ok as i32
    }

    /// `int nativeCamStage(int i)`: milliseconds the last finish spent in stage `i`.
    #[no_mangle]
    pub extern "C" fn Java_com_f22_iosshell_Core_nativeCamStage(_env: Env, _c: Obj, i: i32) -> i32 {
        STAGE.get(i as usize).map_or(0, |s| s.load(Relaxed))
    }

    /// `int nativeCamProgress()`: 0..100 through the finish that is running.
    #[no_mangle]
    pub extern "C" fn Java_com_f22_iosshell_Core_nativeCamProgress(_env: Env, _c: Obj) -> i32 {
        PROGRESS.load(Relaxed)
    }
}

#[cfg(test)]
#[path = "camera_tests.rs"]
mod tests;
