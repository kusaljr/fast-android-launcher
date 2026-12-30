//! The calculator's keys: where they are, and how the scientific ones come out.
//!
//! Folded in, the scientific keys are a small drop of glass above the pad. Pulled up or tapped, the drop
//! spreads to the full width and pours upwards into a tray, while the pad below makes room by getting flatter.
//! A row of keys is there once the glass has reached it, so they come and go with it wherever it is stopped.
//! One spring moves all of it, and a finger can hold it anywhere. Java paints what this returns.

use crate::sys::*;
use core::ptr;

pub(crate) const STD: usize = 20;
pub(crate) const SCI: usize = 30;
const ALL: usize = STD + SCI;
/// Tray {left, top, right, bottom, radius}, how far out it is, where the display ends, spare; then each key.
const HEAD: usize = 8;
/// {middle x, y, half width, half height, light, alpha}
const PER: usize = 6;
const OUT: usize = HEAD + ALL * PER;

fn lerp(a: f32, b: f32, t: f32) -> f32 {
    a + (b - a) * t
}

struct Pad {
    w: f32,
    bottom: f32,
    top: f32,
    d: f32,
    out: Sp,
    press: [Sp; ALL],
    light: Sp,
    lx: f32,
    ly: f32,
    held: bool,
    from: f32,
}

const PAD0: Pad = Pad {
    w: 0.0, bottom: 0.0, top: 0.0, d: 1.0, out: SP0, press: [SP0; ALL], light: SP0, lx: 0.0, ly: 0.0, held: false, from: 0.0,
};

/// Everything that follows from how far out the tray is.
struct Lay {
    mx: f32,
    kw: f32,
    kh: f32,
    gap: f32,
    gy: f32,
    top: f32,
    tray: [f32; 5],
    sw: f32,
    sh: f32,
    sg: f32,
}

impl Pad {
    fn lay(&self, e: f32) -> Lay {
        let (d, w) = (self.d, self.w);
        let (mx, gap) = (16.0 * d, 12.0 * d);
        let kw = (w - 2.0 * mx - 3.0 * gap) / 4.0;
        let p = clampf(e, -0.04, 1.05);
        // A low screen gets lower keys.
        let round = minf(kw, (self.bottom - self.top - 4.0 * gap) / 5.0 - 30.0 * d);
        let (kh, gy) = (lerp(round, minf(round, 58.0 * d), p), lerp(gap, 9.0 * d, p));
        let top = self.bottom - 5.0 * kh - 4.0 * gy;
        let sg = 8.0 * d;
        let flat = self.bottom - 5.0 * minf(round, 58.0 * d) - 36.0 * d;
        let sh = minf(40.0 * d, (flat - self.top - 10.0 * d - 32.0 * d - 4.0 * sg) / 5.0);
        let sw = (w - 2.0 * mx - 5.0 * sg) / 6.0;
        let high = 5.0 * sh + 4.0 * sg + 32.0 * d;
        let foot = top - 10.0 * d;
        let h = maxf(lerp(26.0 * d, high, e), 20.0 * d);
        let hw = lerp(32.0 * d, w * 0.5 - 7.0 * d, smooth(e * 2.4));
        Lay { mx, kw, kh, gap, gy, top, tray: [w * 0.5 - hw, foot - h, w * 0.5 + hw, foot, minf(h * 0.5, 28.0 * d)], sw, sh, sg }
    }

    /// Middle and half size of a key, and how much of it is there.
    fn key(&self, l: &Lay, k: usize) -> [f32; 5] {
        if k < STD {
            let (c, r) = ((k % 4) as f32, (k / 4) as f32);
            return [
                l.mx + l.kw * 0.5 + c * (l.kw + l.gap),
                l.top + l.kh * 0.5 + r * (l.kh + l.gy),
                l.kw * 0.5,
                l.kh * 0.5,
                1.0,
            ];
        }
        let (c, up) = (((k - STD) % 6) as f32, (4 - (k - STD) / 6) as f32);
        let x = l.mx + l.sw * 0.5 + c * (l.sw + l.sg);
        let y = l.tray[3] - 10.0 * self.d - (up + 0.5) * l.sh - up * l.sg;
        // The glass has to be behind it, above and to the side.
        let above = smooth((y - l.sh * 0.5 - l.tray[1]) / (l.sh * 0.45));
        let beside = smooth((minf(x - l.tray[0], l.tray[2] - x) - l.sw * 0.3) / (l.sw * 0.3));
        [x, y, l.sw * 0.5, l.sh * 0.5, above * beside]
    }

    /// The key at a point, STD + SCI for the tray itself, -1 for neither.
    fn hit(&self, x: f32, y: f32) -> i32 {
        let l = self.lay(self.out.x);
        let d = self.d;
        for k in 0..ALL {
            let [cx, cy, hw, hh, there] = self.key(&l, k);
            if there > 0.6 && absf(x - cx) <= hw + 5.0 * d && absf(y - cy) <= hh + 4.0 * d {
                return k as i32;
            }
        }
        let more = if self.out.x < 0.5 { 14.0 * d } else { 4.0 * d };
        let [left, top, right, bottom, _] = l.tray;
        if x > left - 2.0 * more && x < right + 2.0 * more && y > top - more && y < bottom + 4.0 * d { ALL as i32 } else { -1 }
    }

    fn travel(&self) -> f32 {
        maxf(self.lay(0.0).tray[1] - self.lay(1.0).tray[1], 1.0)
    }

    fn press(&mut self, k: usize, on: bool) {
        if k >= ALL {
            return;
        }
        let l = self.lay(self.out.x);
        let p = &mut self.press[k];
        if !on {
            p.x = maxf(p.x, 0.7); // however short the tap was, it is seen
        }
        p.t = on as i32 as f32;
        self.light.t = p.t;
        if on {
            let [x, y, ..] = self.key(&l, k);
            self.lx = x;
            self.ly = y;
        }
    }

    /// The finger has moved `dy` since it took hold.
    fn drag(&mut self, dy: f32) {
        if !self.held {
            self.held = true;
            self.from = self.out.x;
        }
        let e = self.from - dy / self.travel();
        // Past either end it gives, ever less.
        let over = |x: f32| 0.16 * x / (x + 0.4);
        self.out.x = if e > 1.0 { 1.0 + over(e - 1.0) } else if e < 0.0 { -over(-e) } else { e };
        self.out.v = 0.0;
        self.out.t = self.out.x;
    }

    /// Let go at `v` pixels per second (down is positive): it goes on to where it was heading.
    fn drop(&mut self, v: f32) {
        self.held = false;
        let v = clampf(-v / self.travel(), -9.0, 9.0);
        self.out.v = v;
        self.out.t = (self.out.x + v * 0.12 > 0.5) as i32 as f32;
    }

    fn step(&mut self, dt: f32) -> bool {
        let mut m = !self.held && self.out.step(dt, 17.5, 0.80, 0.0008);
        m |= self.light.step(dt, if self.light.t > 0.5 { 40.0 } else { 9.0 }, 1.0, 0.004);
        for p in self.press.iter_mut() {
            let on = p.t > 0.5;
            m |= p.step(dt, if on { 48.0 } else { 22.0 }, if on { 0.8 } else { 0.42 }, 0.003);
        }
        m
    }

    fn put(&self, o: &mut [f32; OUT]) {
        let l = self.lay(self.out.x);
        o[..5].copy_from_slice(&l.tray);
        o[5] = self.out.x;
        o[6] = l.tray[1] - 10.0 * self.d;
        for k in 0..ALL {
            let [x, y, hw, hh, there] = self.key(&l, k);
            let far = ((x - self.lx) * (x - self.lx) + (y - self.ly) * (y - self.ly)) / (l.kw * l.kw * 1.3 + 1.0);
            let (p, s) = (self.press[k].x, 0.5 + 0.5 * there);
            let grow = s * (1.0 + if k < STD { 0.07 } else { 0.10 } * p);
            let glow = clampf(maxf(p, 0.5 * self.light.x * unsafe { expf(-far) }), 0.0, 1.0);
            o[HEAD + k * PER..HEAD + (k + 1) * PER].copy_from_slice(&[x, y, hw * grow, hh * grow, glow, there]);
        }
    }
}

static mut PAD: Pad = PAD0;

/// `int nativeCalcPad(int op, float x, float y, float d, float[] out)`. op: 0 lay out {width x, from out[0] down to
/// y}, folded in; 1 press key x, 2 let go of it; 3 the tray was dragged by y; 4 let go of at y px/s; 5 a frame of x
/// seconds; 6 fold it in (x 0) or out (1), at once if y is 1; 7 what is at x, y. Returns 1 while something moves,
/// or for 7 the key + 1, 51 for the tray, 0 for nothing.
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeCalcPad(env: Env, _c: Obj, op: i32, x: f32, y: f32, d: f32, out: Obj) -> i32 {
    let k = &mut *ptr::addr_of_mut!(PAD);
    let mut o = [0f32; OUT];
    if alen(env, out) < OUT {
        return 0;
    }
    let mut r = 1;
    match op {
        0 => {
            get_region(env, out, GET_FLOAT_ARRAY_REGION, &mut o[..1]);
            let e = k.out;
            *k = PAD0;
            k.w = x;
            k.bottom = y;
            k.top = o[0];
            k.d = d;
            k.out.snap(e.t);
            r = 0;
        }
        1 | 2 => k.press(maxf(x, 0.0) as usize, op == 1),
        3 => k.drag(y),
        4 => k.drop(y),
        5 => r = k.step(clampf(x, 0.0, 0.05)) as i32,
        6 => {
            k.held = false;
            if y > 0.5 { k.out.snap(x) } else { k.out.t = x }
        }
        _ => return k.hit(x, y) + 1,
    }
    k.put(&mut o);
    set_region(env, out, SET_FLOAT_ARRAY_REGION, &o);
    r
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pad() -> Pad {
        Pad { w: 720.0, bottom: 1530.0, top: 300.0, d: 2.0, ..PAD0 }
    }

    fn out(p: &Pad) -> [f32; OUT] {
        let mut o = [0.0; OUT];
        p.put(&mut o);
        o
    }

    fn key(o: &[f32; OUT], k: usize) -> &[f32] {
        &o[HEAD + k * PER..HEAD + (k + 1) * PER]
    }

    fn rest(p: &mut Pad) -> usize {
        let mut n = 0;
        while p.step(1.0 / 90.0) {
            n += 1;
            assert!(n < 120, "it has to come to rest");
        }
        n
    }

    #[test]
    fn folded_in_there_are_only_the_basic_keys() {
        let p = pad();
        let o = out(&p);
        for k in 0..STD {
            let q = key(&o, k);
            assert!(q[5] == 1.0 && absf(q[2] - q[3]) < 0.01, "round and there");
        }
        for k in STD..ALL {
            assert_eq!(key(&o, k)[5], 0.0);
        }
        assert!(o[2] - o[0] < 140.0 && o[3] - o[1] < 60.0, "the tray is a small drop");
        assert_eq!(p.hit((o[0] + o[2]) / 2.0, (o[1] + o[3]) / 2.0), ALL as i32);
        assert_eq!(p.hit(100.0, o[1] - 100.0), -1);
    }

    #[test]
    fn folded_out_every_key_has_its_place() {
        let mut p = pad();
        p.out.t = 1.0;
        rest(&mut p);
        let o = out(&p);
        assert!(o[1] >= 300.0, "room for the number: {}", o[1]);
        for k in 0..ALL {
            let a = key(&o, k);
            assert_eq!(a[5], 1.0, "{k}");
            assert_eq!(p.hit(a[0], a[1]), k as i32);
            assert!(a[0] - a[2] > 0.0 && a[0] + a[2] < 720.0 && a[1] + a[3] <= 1530.1);
            if k >= STD {
                assert!(a[0] - a[2] > o[0] && a[0] + a[2] < o[2] && a[1] - a[3] > o[1] && a[1] + a[3] < o[3], "inside the tray");
            }
            for j in 0..k {
                let b = key(&o, j);
                assert!(absf(a[0] - b[0]) >= a[2] + b[2] || absf(a[1] - b[1]) >= a[3] + b[3], "{k} over {j}");
            }
        }
    }

    #[test]
    fn no_key_is_ever_without_glass_behind_it() {
        let mut p = pad();
        for i in 0..=105 {
            p.out.snap(i as f32 / 100.0);
            let o = out(&p);
            for k in STD..ALL {
                let q = key(&o, k);
                if q[5] > 0.5 {
                    assert!(q[1] - q[3] >= o[1] - 1.0 && q[0] - q[2] >= o[0] - 8.0 && q[0] + q[2] <= o[2] + 8.0, "{i} {k}");
                }
            }
        }
    }

    #[test]
    fn the_tray_follows_the_finger_and_goes_where_it_was_thrown() {
        let mut p = pad();
        let (t, y0) = (p.travel(), out(&p)[1]);
        p.drag(-t * 0.4);
        assert!(absf(y0 - out(&p)[1] - t * 0.4) < t * 0.02, "under the finger");
        p.drop(-1500.0);
        rest(&mut p);
        assert_eq!(p.out.x, 1.0);
        p.drag(t * 0.3);
        p.drop(0.0);
        rest(&mut p);
        assert_eq!(p.out.x, 1.0, "not far enough");
        p.drag(t * 0.2);
        p.drop(2500.0);
        rest(&mut p);
        assert_eq!(p.out.x, 0.0, "thrown");
        p.drag(-t * 3.0);
        assert!(p.out.x > 1.0 && p.out.x < 1.16);
    }

    #[test]
    fn a_tap_is_seen_and_forgotten() {
        let mut p = pad();
        p.press(5, true);
        p.press(5, false);
        assert!(key(&out(&p), 5)[4] > 0.6 && key(&out(&p), 5)[2] > key(&out(&p), 6)[2]);
        rest(&mut p);
        assert_eq!(key(&out(&p), 5)[4], 0.0);
    }
}
