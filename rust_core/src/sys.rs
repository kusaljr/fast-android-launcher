//! Shared runtime of libiosshell: the few bionic libc/libm imports, float helpers, the one
//! spring, the one superellipse, the one box blur and the raw JNI plumbing. Home, shade and
//! lock screen all build on these, so each exists exactly once in the shared object.
#![allow(dead_code)]

use core::ffi::c_void;
use core::ptr;

#[cfg(not(test))]
#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    unsafe { abort() }
}

#[cfg_attr(target_os = "android", link(name = "c"))]
extern "C" {
    #[cfg(not(test))]
    fn abort() -> !;
    pub(crate) fn malloc(n: usize) -> *mut c_void;
    pub(crate) fn free(p: *mut c_void);
}

#[cfg(target_os = "android")]
#[link(name = "c")]
extern "C" {
    fn mallopt(param: i32, value: i32) -> i32;
}

#[cfg_attr(target_os = "android", link(name = "m"))]
extern "C" {
    pub(crate) fn powf(x: f32, y: f32) -> f32;
    pub(crate) fn sinf(x: f32) -> f32;
    pub(crate) fn cosf(x: f32) -> f32;
    pub(crate) fn expf(x: f32) -> f32;
    pub(crate) fn sqrtf(x: f32) -> f32;
    pub(crate) fn atan2f(y: f32, x: f32) -> f32;
}

// ───────────────────────────── math ─────────────────────────────

pub(crate) const PI: f32 = 3.141_592_7;

#[inline]
pub(crate) fn minf(a: f32, b: f32) -> f32 {
    if a < b { a } else { b }
}
#[inline]
pub(crate) fn maxf(a: f32, b: f32) -> f32 {
    if a > b { a } else { b }
}
#[inline]
pub(crate) fn clampf(x: f32, lo: f32, hi: f32) -> f32 {
    if x < lo { lo } else if x > hi { hi } else { x }
}
#[inline]
pub(crate) fn absf(x: f32) -> f32 {
    if x < 0.0 { -x } else { x }
}
#[inline]
pub(crate) fn sqrt(x: f32) -> f32 {
    unsafe { sqrtf(maxf(x, 0.0)) }
}
#[inline]
pub(crate) fn smooth(x: f32) -> f32 {
    let x = clampf(x, 0.0, 1.0);
    x * x * (3.0 - 2.0 * x)
}

/// iOS rubber band: distance travelled past a limit, asymptotically approaching `dim`.
#[inline]
pub(crate) fn rubber(x: f32, dim: f32) -> f32 {
    if x <= 0.0 || dim <= 0.0 {
        0.0
    } else {
        (1.0 - 1.0 / (x * 0.55 / dim + 1.0)) * dim
    }
}

/// Damped spring, integrated with the closed-form solution so it is exact and stable
/// at any frame time (no Euler blow-up when a 90 Hz frame is dropped).
#[derive(Clone, Copy)]
pub(crate) struct Sp {
    pub(crate) x: f32,
    pub(crate) v: f32,
    pub(crate) t: f32,
}

pub(crate) const SP0: Sp = Sp { x: 0.0, v: 0.0, t: 0.0 };
pub(crate) const SP1: Sp = Sp { x: 1.0, v: 0.0, t: 1.0 };

impl Sp {
    #[inline]
    pub(crate) fn snap(&mut self, x: f32) {
        self.x = x;
        self.v = 0.0;
        self.t = x;
    }

    /// Advance by `dt` seconds. `zeta >= 1` is critically damped. Returns true while moving.
    pub(crate) fn step(&mut self, dt: f32, om: f32, zeta: f32, eps: f32) -> bool {
        let d = self.x - self.t;
        if absf(d) < eps && absf(self.v) < eps * 12.0 {
            self.x = self.t;
            self.v = 0.0;
            return false;
        }
        unsafe {
            if zeta >= 0.999 {
                let e = expf(-om * dt);
                let c2 = self.v + om * d;
                self.x = self.t + (d + c2 * dt) * e;
                self.v = (self.v - om * c2 * dt) * e;
            } else {
                let wd = om * sqrt(1.0 - zeta * zeta);
                let e = expf(-zeta * om * dt);
                let (s, c) = (sinf(wd * dt), cosf(wd * dt));
                let b = (self.v + zeta * om * d) / wd;
                let pos = d * c + b * s;
                self.x = self.t + e * pos;
                self.v = e * (-zeta * om * pos + wd * (b * c - d * s));
            }
        }
        true
    }
}

/// Point on the unit superellipse |x|^n + |y|^n = 1 at parameter angle `a`, with `e` = 2/n.
/// Every squircle in the shell (app icons, glass tiles, lock screen cards) is cut from this.
pub(crate) fn superellipse(a: f32, e: f32) -> (f32, f32) {
    let (c, s) = unsafe { (cosf(a), sinf(a)) };
    let (x, y) = unsafe { (powf(absf(c), e), powf(absf(s), e)) };
    (if c < 0.0 { -x } else { x }, if s < 0.0 { -y } else { y })
}

// ───────────────────────────── blur ─────────────────────────────

/// One sliding-window box pass over `lines` lines of `n` opaque pixels, edges clamped.
/// `stride` is the distance between pixels of a line, `line_stride` between lines.
/// Uses exact fixed-point reciprocal multiplication instead of per-pixel hardware integer division.
pub(crate) fn box_pass(src: &[u32], dst: &mut [u32], n: usize, stride: usize, lines: usize, line_stride: usize, r: usize) {
    let win = (2 * r + 1) as u64;
    let inv = ((1u64 << 24) + win - 1) / win;
    for l in 0..lines {
        let base = l * line_stride;
        let at = |i: isize| -> u32 {
            let i = if i < 0 { 0 } else if i as usize >= n { n - 1 } else { i as usize };
            src[base + i * stride]
        };
        let (mut sr, mut sg, mut sb) = (0u32, 0u32, 0u32);
        for k in -(r as isize)..=(r as isize) {
            let p = at(k);
            sr += (p >> 16) & 255;
            sg += (p >> 8) & 255;
            sb += p & 255;
        }
        for i in 0..n {
            let rr = ((sr as u64 * inv) >> 24) as u32;
            let gg = ((sg as u64 * inv) >> 24) as u32;
            let bb = ((sb as u64 * inv) >> 24) as u32;
            dst[base + i * stride] = 0xFF00_0000 | (rr << 16) | (gg << 8) | bb;
            let o = at(i as isize - r as isize);
            let a = at(i as isize + r as isize + 1);
            sr = sr + ((a >> 16) & 255) - ((o >> 16) & 255);
            sg = sg + ((a >> 8) & 255) - ((o >> 8) & 255);
            sb = sb + (a & 255) - (o & 255);
        }
    }
}

/// Cache-friendly vertical sliding-window pass: processes 8 columns in lockstep in row-major
/// order so every read/write hits sequential cache lines instead of striding across `w` pixels.
fn box_pass_v(src: &[u32], dst: &mut [u32], w: usize, h: usize, r: usize) {
    let win = (2 * r + 1) as u64;
    let inv = ((1u64 << 24) + win - 1) / win;
    let mut x0 = 0;
    while x0 + 8 <= w {
        let mut sr = [0u32; 8];
        let mut sg = [0u32; 8];
        let mut sb = [0u32; 8];
        for k in -(r as isize)..=(r as isize) {
            let y = if k < 0 { 0 } else if k as usize >= h { h - 1 } else { k as usize };
            let row = y * w + x0;
            for j in 0..8 {
                let p = src[row + j];
                sr[j] += (p >> 16) & 255;
                sg[j] += (p >> 8) & 255;
                sb[j] += p & 255;
            }
        }
        for y in 0..h {
            let dst_row = y * w + x0;
            let yo = if y < r { 0 } else { y - r };
            let ya = if y + r + 1 >= h { h - 1 } else { y + r + 1 };
            let ro = yo * w + x0;
            let ra = ya * w + x0;
            for j in 0..8 {
                let rr = ((sr[j] as u64 * inv) >> 24) as u32;
                let gg = ((sg[j] as u64 * inv) >> 24) as u32;
                let bb = ((sb[j] as u64 * inv) >> 24) as u32;
                dst[dst_row + j] = 0xFF00_0000 | (rr << 16) | (gg << 8) | bb;
                let o = src[ro + j];
                let a = src[ra + j];
                sr[j] = sr[j] + ((a >> 16) & 255) - ((o >> 16) & 255);
                sg[j] = sg[j] + ((a >> 8) & 255) - ((o >> 8) & 255);
                sb[j] = sb[j] + (a & 255) - (o & 255);
            }
        }
        x0 += 8;
    }
    if x0 < w {
        box_pass(&src[x0..], &mut dst[x0..], h, w, w - x0, 1, r);
    }
}

/// Three horizontal + vertical box passes: a close Gaussian, in place (`tmp` is scratch).
pub(crate) fn blur3(px: &mut [u32], tmp: &mut [u32], w: usize, h: usize, r: usize) {
    for _ in 0..3 {
        box_pass(px, tmp, w, 1, h, w, r);
        box_pass_v(tmp, px, w, h, r);
    }
}

// ───────────────────────────── JNI ─────────────────────────────
//
// Spoken through the raw function table; indices verified against NDK 27 `jni.h`
// (`struct JNINativeInterface`).

pub(crate) type Env = *mut *const *const c_void;
pub(crate) type Obj = *mut c_void;

pub(crate) const DELETE_LOCAL_REF: usize = 23;
pub(crate) const GET_STRING_LENGTH: usize = 164;
pub(crate) const NEW_STRING_UTF: usize = 167;
pub(crate) const GET_ARRAY_LENGTH: usize = 171;
pub(crate) const GET_OBJECT_ARRAY_ELEMENT: usize = 173;
pub(crate) const NEW_INT_ARRAY: usize = 179;
pub(crate) const NEW_FLOAT_ARRAY: usize = 181;
pub(crate) const GET_INT_ARRAY_REGION: usize = 203;
pub(crate) const GET_LONG_ARRAY_REGION: usize = 204;
pub(crate) const GET_FLOAT_ARRAY_REGION: usize = 205;
pub(crate) const SET_CHAR_ARRAY_REGION: usize = 209;
pub(crate) const SET_INT_ARRAY_REGION: usize = 211;
pub(crate) const SET_DOUBLE_ARRAY_REGION: usize = 214;
pub(crate) const GET_STRING_CHARS: usize = 165;
pub(crate) const RELEASE_STRING_CHARS: usize = 166;
pub(crate) const SET_FLOAT_ARRAY_REGION: usize = 213;
pub(crate) const GET_STRING_REGION: usize = 220;
pub(crate) const GET_PRIMITIVE_ARRAY_CRITICAL: usize = 222;
pub(crate) const RELEASE_PRIMITIVE_ARRAY_CRITICAL: usize = 223;

/// Entry `idx` of the JNI function table; every entry is a plain function pointer.
#[inline(always)]
pub(crate) unsafe fn vt<T: Copy>(env: Env, idx: usize) -> T {
    ptr::read((*env).add(idx) as *const T)
}

pub(crate) unsafe fn alen(env: Env, a: Obj) -> usize {
    if a.is_null() {
        return 0;
    }
    let g: unsafe extern "C" fn(Env, Obj) -> i32 = vt(env, GET_ARRAY_LENGTH);
    let n = g(env, a);
    if n < 0 { 0 } else { n as usize }
}

/// Copies a primitive Java array into `buf`; `idx` is the matching Get*ArrayRegion.
pub(crate) unsafe fn get_region<T>(env: Env, a: Obj, idx: usize, buf: &mut [T]) -> usize {
    let n = alen(env, a).min(buf.len());
    if n > 0 {
        let g: unsafe extern "C" fn(Env, Obj, i32, i32, *mut T) = vt(env, idx);
        g(env, a, 0, n as i32, buf.as_mut_ptr());
    }
    n
}

/// Copies `buf` into a primitive Java array; `idx` is the matching Set*ArrayRegion.
pub(crate) unsafe fn set_region<T>(env: Env, a: Obj, idx: usize, buf: &[T]) -> usize {
    let n = alen(env, a).min(buf.len());
    if n > 0 {
        let s: unsafe extern "C" fn(Env, Obj, i32, i32, *const T) = vt(env, idx);
        s(env, a, 0, n as i32, buf.as_ptr());
    }
    n
}

/// A new Java array holding `buf`; `new` / `set` are the New*Array / Set*ArrayRegion pair.
pub(crate) unsafe fn new_array<T>(env: Env, new: usize, set: usize, buf: &[T]) -> Obj {
    let mk: unsafe extern "C" fn(Env, i32) -> Obj = vt(env, new);
    let a = mk(env, buf.len() as i32);
    if !a.is_null() {
        set_region(env, a, set, buf);
    }
    a
}

/// Pins a primitive array for direct access. Nothing may call back into JNI until `unpin`.
pub(crate) unsafe fn pin<T>(env: Env, a: Obj) -> *mut T {
    let g: unsafe extern "C" fn(Env, Obj, *mut u8) -> *mut c_void = vt(env, GET_PRIMITIVE_ARRAY_CRITICAL);
    g(env, a, ptr::null_mut()) as *mut T
}

pub(crate) unsafe fn unpin<T>(env: Env, a: Obj, p: *mut T) {
    let g: unsafe extern "C" fn(Env, Obj, *mut c_void, i32) = vt(env, RELEASE_PRIMITIVE_ARRAY_CRITICAL);
    g(env, a, p as *mut c_void, 0)
}

// ───────────────────── natives shared by every surface ─────────────────────

/// `int nativeSpring(float[] state, float target, float omega, float zeta, float dt, float eps)`
///
/// The one spring of the shell. Advances `state = [position, velocity]` in place and returns
/// 1 while it is still moving; at rest the state is snapped onto the target.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeSpring(
    env: Env,
    _c: Obj,
    state: Obj,
    target: f32,
    omega: f32,
    zeta: f32,
    dt: f32,
    eps: f32,
) -> i32 {
    let mut s = [0f32; 2];
    if get_region(env, state, GET_FLOAT_ARRAY_REGION, &mut s) < 2 {
        return 0;
    }
    let mut sp = Sp { x: s[0], v: s[1], t: target };
    let moving = sp.step(clampf(dt, 0.0, 0.05), maxf(omega, 1.0), maxf(zeta, 0.05), eps);
    s[0] = sp.x;
    s[1] = sp.v;
    set_region(env, state, SET_FLOAT_ARRAY_REGION, &s);
    moving as i32
}

/// `float nativeRubber(float over, float dim)`: UIScrollView's rubber band, signed.
#[no_mangle]
pub extern "C" fn Java_com_f22_iosshell_Core_nativeRubber(_env: Env, _c: Obj, over: f32, dim: f32) -> f32 {
    if over < 0.0 { -rubber(-over, dim) } else { rubber(over, dim) }
}

/// bionic `M_PURGE`: return every free page the allocator is holding to the kernel.
const M_PURGE: i32 = -101;

/// Called once the GL context has been torn down: the driver's freed heap is otherwise kept by
/// the allocator for the life of the process.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeTrim(_env: Env, _c: Obj) {
    #[cfg(target_os = "android")]
    mallopt(M_PURGE, 0);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn box_pass_v_matches_reference_and_exact_division() {
        for r in [1usize, 3, 5, 10, 16] {
            let win = (2 * r + 1) as u64;
            let inv = ((1u64 << 24) + win - 1) / win;
            for sr in 0..=(255 * win) {
                assert_eq!((sr * inv) >> 24, sr / win, "r={r} sr={sr}");
            }
        }
        let (w, h, r) = (21usize, 19usize, 4usize);
        let mut src = vec![0u32; w * h];
        for (i, p) in src.iter_mut().enumerate() {
            let rv = ((i * 73 + 19) & 255) as u32;
            let gv = ((i * 131 + 7) & 255) as u32;
            let bv = ((i * 29 + 91) & 255) as u32;
            *p = 0xFF00_0000 | (rv << 16) | (gv << 8) | bv;
        }
        let mut a = vec![0u32; w * h];
        let mut b = vec![0u32; w * h];
        box_pass(&src, &mut a, h, w, w, 1, r);
        box_pass_v(&src, &mut b, w, h, r);
        assert_eq!(a, b);
    }
}
