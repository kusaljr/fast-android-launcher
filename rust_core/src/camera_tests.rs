//! Host tests of camera.rs on synthetic scenes.
use super::*;

struct Rng(u64);
impl Rng {
    fn next(&mut self) -> f32 {
        self.0 ^= self.0 << 13;
        self.0 ^= self.0 >> 7;
        self.0 ^= self.0 << 17;
        (self.0 >> 40) as f32 / (1u64 << 24) as f32
    }
    /// Standard normal, near enough: twelve uniforms.
    fn gauss(&mut self) -> f32 {
        (0..12).map(|_| self.next()).sum::<f32>() - 6.0
    }
}

fn hash(x: i32, y: i32) -> f32 {
    let mut h = (x as u32).wrapping_mul(0x9E37_79B1) ^ (y as u32).wrapping_mul(0x85EB_CA77);
    h ^= h >> 15;
    h = h.wrapping_mul(0x2C1B_3C6D);
    h ^= h >> 12;
    (h & 0xFFFF) as f32 / 65535.0
}

/// A scene with structure at every scale: random 12 px blocks over slow waves. 40..215.
fn scene(x: i32, y: i32) -> f32 {
    let waves = 28.0 * (x as f32 / 9.0).sin() + 22.0 * (y as f32 / 7.0 + x as f32 / 23.0).sin();
    128.0 + waves + 70.0 * (hash(x.div_euclid(12), y.div_euclid(12)) - 0.5)
}

/// The scene moved by (sx, sy) with gaussian noise, as a frame with mild colour.
fn shot(w: usize, h: usize, sx: i32, sy: i32, sigma: f32, rng: &mut Rng) -> Frame {
    let mut f = Frame::new(w, h);
    for y in 0..h {
        for x in 0..w {
            f.y[y * w + x] = rnd8(scene(x as i32 - sx, y as i32 - sy) + sigma * rng.gauss());
        }
    }
    for y in 0..h / 2 {
        for x in 0..w / 2 {
            f.u[y * w / 2 + x] = rnd8(118.0 + sigma * rng.gauss());
            f.v[y * w / 2 + x] = rnd8(140.0 + sigma * rng.gauss());
        }
    }
    f
}

fn rms(f: &Frame, truth: impl Fn(i32, i32) -> f32, m: usize) -> f32 {
    let (mut s, mut n) = (0f64, 0f64);
    for y in m..f.h - m {
        for x in m..f.w - m {
            let d = f.y[y * f.w + x] as f32 - truth(x as i32, y as i32);
            s += (d * d) as f64;
            n += 1.0;
        }
    }
    (s / n).sqrt() as f32
}

fn stdev(v: &[f32]) -> f32 {
    let m = v.iter().sum::<f32>() / v.len() as f32;
    (v.iter().map(|x| (x - m) * (x - m)).sum::<f32>() / v.len() as f32).sqrt()
}

fn region(f: &Frame, x0: usize, y0: usize, x1: usize, y1: usize) -> Vec<f32> {
    let mut v = Vec::new();
    for y in y0..y1 {
        for x in x0..x1 {
            v.push(f.y[y * f.w + x] as f32);
        }
    }
    v
}

/// Mean absolute horizontal gradient: how much fine detail a region holds.
fn detail(f: &Frame, x0: usize, y0: usize, x1: usize, y1: usize) -> f32 {
    let (mut s, mut n) = (0f32, 0f32);
    for y in y0..y1 {
        for x in x0..x1 - 1 {
            s += (f.y[y * f.w + x] as f32 - f.y[y * f.w + x + 1] as f32).abs();
            n += 1.0;
        }
    }
    s / n
}

fn params(mode: i32, hdr: i32, profile: i32) -> Params {
    Params { mode, hdr, profile, sharp: 1, rot: 0, mirror: false, faces: [[0.0; 4]; 4], nf: 0 }
}

// ───────────────────────────── ingestion and output ─────────────────────────────

/// Planes as an ImageReader hands them over: padded rows, and chroma either planar
/// (pixel stride 1) or two views one byte apart into the same interleaved buffer (stride 2).
#[test]
fn ingest_honours_row_and_pixel_strides() {
    let (w, h, ys, cs) = (96usize, 80usize, 96 + 32, 96 + 32);
    let lum = |x: usize, y: usize| ((x * 3 + y * 5) % 251) as u8;
    let cu = |x: usize, y: usize| ((x * 7 + y) % 200 + 20) as u8;
    let cv = |x: usize, y: usize| ((x + y * 11) % 200 + 30) as u8;
    let mut yb = vec![0xEEu8; ys * (h - 1) + w];
    for y in 0..h {
        for x in 0..w {
            yb[y * ys + x] = lum(x, y);
        }
    }
    // Semi-planar: the last row is short, exactly as on the device (no padding after the last pixel).
    let mut uv = vec![0xEEu8; cs * (h / 2 - 1) + w];
    let (mut pu, mut pv) = (vec![0xEEu8; (cs / 2) * (h / 2 - 1) + w / 2], vec![0xEEu8; (cs / 2) * (h / 2 - 1) + w / 2]);
    for y in 0..h / 2 {
        for x in 0..w / 2 {
            uv[y * cs + 2 * x] = cu(x, y);
            uv[y * cs + 2 * x + 1] = cv(x, y);
            pu[y * (cs / 2) + x] = cu(x, y);
            pv[y * (cs / 2) + x] = cv(x, y);
        }
    }
    let n = uv.len();
    let semi = ingest(&yb, &uv[..n - 1], &uv[1..], ys, cs, 2, w, h, 0, 0, w, h).expect("semi-planar");
    let planar = ingest(&yb, &pu, &pv, ys, cs / 2, 1, w, h, 0, 0, w, h).expect("planar");
    for f in [&semi, &planar] {
        assert_eq!((f.w, f.h), (w, h));
        for y in 0..h {
            for x in 0..w {
                assert_eq!(f.y[y * w + x], lum(x, y));
                assert_eq!(f.u[(y / 2) * (w / 2) + x / 2], cu(x / 2, y / 2));
                assert_eq!(f.v[(y / 2) * (w / 2) + x / 2], cv(x / 2, y / 2));
            }
        }
    }
    // A 16:9-style centre crop keeps luma and chroma registered.
    let c = ingest(&yb, &uv[..n - 1], &uv[1..], ys, cs, 2, w, h, 8, 6, 80, 64).expect("crop");
    assert_eq!((c.w, c.h), (80, 64));
    assert_eq!(c.y[0], lum(8, 6));
    assert_eq!(c.y[63 * 80 + 79], lum(87, 69));
    assert_eq!(c.u[0], cu(4, 3));
    assert_eq!(c.v[31 * 40 + 39], cv(43, 34));
    // Anything that would read past a plane is refused, not read.
    assert!(ingest(&yb, &uv[..n - 1], &uv[1..], ys, cs, 2, w, h, 0, 0, w + 2, h).is_none());
    assert!(ingest(&yb[..yb.len() - 1], &uv[..n - 1], &uv[1..], ys, cs, 2, w, h, 0, 0, w, h).is_none());
    assert!(ingest(&yb, &uv[..n - 3], &uv[1..], ys, cs, 2, w, h, 0, 0, w, h).is_none());
    assert!(ingest(&yb, &uv[..n - 1], &uv[1..], ys, cs, 2, w, h, 0, 0, 32, 32).is_none());
}

#[test]
fn rgba_is_upright_for_every_sensor_rotation() {
    let (w, h) = (64usize, 96usize);
    let mut f = Frame::new(w, h);
    f.u.fill(128);
    f.v.fill(128);
    // Top-left 200, top-right 150, bottom-left 100, bottom-right 50 (in 2x2 blocks).
    for (x, y, v) in [(0, 0, 200u8), (w - 2, 0, 150), (0, h - 2, 100), (w - 2, h - 2, 50)] {
        for (dx, dy) in [(0, 0), (1, 0), (0, 1), (1, 1)] {
            f.y[(y + dy) * w + x + dx] = v;
        }
    }
    // (rotation, mirror) -> the source corner that lands top-left, top-right, bottom-left.
    let cases = [
        (0, false, [200, 150, 100]),
        (90, false, [100, 200, 50]),
        (180, false, [50, 100, 150]),
        (270, false, [150, 50, 200]),
        (0, true, [150, 200, 50]),
        (270, true, [50, 150, 100]),
    ];
    for (rot, mirror, want) in cases {
        let (ow, oh) = if rot % 180 == 0 { (w, h) } else { (h, w) };
        let stride = ow * 4 + 16;
        let mut px = vec![0u8; stride * oh];
        assert!(to_rgba(&f, rot, mirror, &mut px, stride));
        let got = [px[0], px[(ow - 1) * 4], px[(oh - 1) * stride]];
        assert_eq!(got, want, "rot {rot} mirror {mirror}");
        assert_eq!(px[3], 255);
        assert_eq!((px[0], px[1], px[2]), (want[0], want[0], want[0]), "grey stays grey");
    }
    // Colour: saturated red in BT.601 full range.
    f.y.fill(76);
    f.u.fill(85);
    f.v.fill(255);
    let mut px = vec![0u8; w * h * 4];
    assert!(to_rgba(&f, 0, false, &mut px, w * 4));
    assert!(px[0] > 245 && px[1] < 12 && px[2] < 12, "{:?}", &px[..4]);
    assert!(!to_rgba(&f, 90, false, &mut px[..100], w * 4), "a short buffer is refused");
}

// ───────────────────────────── alignment ─────────────────────────────

#[test]
fn alignment_recovers_a_handheld_shift() {
    let (w, h) = (320usize, 256usize);
    let mut rng = Rng(7);
    let r = shot(w, h, 0, 0, 4.0, &mut rng);
    for (sx, sy) in [(10, -6), (-23, 17), (0, 0), (3, 1)] {
        let a = shot(w, h, sx, sy, 4.0, &mut rng);
        let fld = align(&r.y, &pyr(&r.y, w, h), &a.y, &pyr(&a.y, w, h), w, h);
        let exact = fld.off.iter().filter(|o| (o[0] as i32, o[1] as i32) == (sx, sy)).count();
        assert!(exact * 10 >= fld.off.len() * 8, "shift ({sx},{sy}): only {exact}/{} tiles", fld.off.len());
        // With every tile on target what is left is the noise of the two frames, and no more.
        assert!(fld.m0 > 2.0 && fld.m0 < 8.0, "m0 {}", fld.m0);
        let back = warp(&a, &fld);
        let m = 32;
        let (mut s, mut n) = (0f32, 0f32);
        for y in m..h - m {
            for x in m..w - m {
                s += (back.y[y * w + x] as f32 - r.y[y * w + x] as f32).abs();
                n += 1.0;
            }
        }
        assert!(s / n < 6.0, "shift ({sx},{sy}): residual {}", s / n);
    }
}

/// A flat, noisy frame has nothing to lock on to: the search must stay put, not chase noise.
#[test]
fn alignment_does_not_chase_noise() {
    let (w, h) = (256usize, 192usize);
    let mut rng = Rng(11);
    let mk = |rng: &mut Rng| {
        let mut f = Frame::new(w, h);
        for p in f.y.iter_mut() {
            *p = rnd8(20.0 + 9.0 * rng.gauss());
        }
        f
    };
    let (r, a) = (mk(&mut rng), mk(&mut rng));
    let fld = align(&r.y, &pyr(&r.y, w, h), &a.y, &pyr(&a.y, w, h), w, h);
    assert_eq!(fld.g, (0, 0));
    assert!(fld.off.iter().all(|o| *o == [0, 0]));
}

// ───────────────────────────── Night: temporal merge ─────────────────────────────

#[test]
fn night_stack_cuts_noise_without_blurring() {
    let (w, h, sigma) = (320usize, 256usize, 12.0);
    let mut rng = Rng(3);
    let single = shot(w, h, 0, 0, sigma, &mut rng);
    let before = rms(&single, scene, 24);
    let mut st = stack_begin(single);
    for (sx, sy) in [(4, -3), (-6, 2), (1, 5), (-2, -7), (9, 4)] {
        assert!(stack_add(&mut st, &shot(w, h, sx, sy, sigma, &mut rng)));
    }
    assert_eq!(st.n, 6);
    let out = stack_resolve(st);
    let after = rms(&out, scene, 24);
    // Six frames: sqrt(6) = 2.45 at best. Demand most of it, measured against the clean scene,
    // so a merge that blurred or misaligned would fail just as a noisy one would.
    assert!(before > 10.0 && after < before / 2.0, "rms {before} -> {after}");
    // Chroma, flat here, comes down too.
    let cu: Vec<f32> = out.u.iter().map(|&v| v as f32).collect();
    assert!(stdev(&cu) < sigma / 2.0, "chroma sigma {}", stdev(&cu));
}

#[test]
fn night_stack_rejects_a_moving_subject() {
    let (w, h, sigma) = (320usize, 256usize, 6.0);
    let mut rng = Rng(5);
    let mut st = stack_begin(shot(w, h, 0, 0, sigma, &mut rng));
    // A bright box crosses the later frames; the reference never saw it.
    for k in 0..5 {
        let mut a = shot(w, h, 0, 0, sigma, &mut rng);
        let bx = 40 + 44 * k;
        for y in 96..144 {
            for x in bx..bx + 40 {
                a.y[y * w + x] = 250;
            }
        }
        stack_add(&mut st, &a);
    }
    let out = stack_resolve(st);
    // Along the box's path the result must still be the scene: no pale ghost of the box.
    let mut worst = 0f32;
    for y in 100..140 {
        for x in 44..256 {
            worst = worst.max((out.y[y * w + x] as f32 - scene(x as i32, y as i32)).abs());
        }
    }
    assert!(worst < 5.0 * sigma, "ghost of {worst} levels");
    let path = rms(&out, scene, 100);
    assert!(path < sigma * 1.1, "path rms {path}");
    // Away from it the stack still did its job.
    let mut top = Frame::new(w, 64);
    top.y.copy_from_slice(&out.y[..w * 64]);
    assert!(rms(&top, scene, 8) < sigma / 1.7);
}

// ───────────────────────────── Astrophotography ─────────────────────────────

const STARS: [(usize, usize, f32); 6] = [(40, 30, 215.0), (150, 44, 180.0), (97, 101, 230.0), (201, 150, 160.0), (60, 160, 200.0), (230, 60, 140.0)];
const HOT: [(usize, usize); 4] = [(120, 80), (33, 140), (210, 100), (170, 170)];

/// Night sky: a dark background, stars with a 0.8 px gaussian point spread, sensor noise, and
/// hot pixels that stay on the same sensor sites while the tripod trembles by (sx, sy).
fn sky(w: usize, h: usize, sx: i32, sy: i32, sigma: f32, rng: &mut Rng) -> Frame {
    let mut f = Frame::new(w, h);
    f.u.fill(128);
    f.v.fill(128);
    for y in 0..h {
        for x in 0..w {
            let mut v = 14.0;
            for (cx, cy, peak) in STARS {
                let (dx, dy) = (x as f32 - (cx as i32 + sx) as f32, y as f32 - (cy as i32 + sy) as f32);
                v += peak * (-(dx * dx + dy * dy) / (2.0 * 0.8 * 0.8)).exp();
            }
            f.y[y * w + x] = rnd8(v + sigma * rng.gauss());
        }
    }
    for (x, y) in HOT {
        f.y[y * w + x] = 235;
    }
    for p in f.u.iter_mut().chain(f.v.iter_mut()) {
        *p = rnd8(128.0 + sigma * rng.gauss());
    }
    f
}

#[test]
fn astro_stack_cleans_the_sky_and_keeps_the_stars() {
    let (w, h, sigma) = (256usize, 192usize, 10.0);
    let mut rng = Rng(21);
    let mut s = Session::new();
    let flags = F_STACK | F_DEHOT;
    let first = sky(w, h, 0, 0, sigma, &mut rng);
    let sky_before = stdev(&region(&first, 100, 120, 140, 150));
    assert_eq!(s.add(first, flags), 1);
    for k in 1..40 {
        assert_eq!(s.add(sky(w, h, (k % 3) as i32 - 1, (k % 2) as i32, sigma, &mut rng), flags), k + 1);
    }
    // The stack before finishing: one frame's worth of accumulator, 40 frames deep.
    let st = s.stack.take().unwrap();
    assert_eq!(st.n, 40);
    assert_eq!((st.sy.len(), st.su.len(), st.wy.len()), (w * h, w * h / 4, w * h));
    let out = stack_resolve(st);
    let sky_after = stdev(&region(&out, 100, 120, 140, 150));
    assert!(sky_before > 8.0 && sky_after < sky_before / 4.0, "sky sigma {sky_before} -> {sky_after}");
    for (cx, cy, peak) in STARS {
        let got = out.y[cy * w + cx] as f32;
        assert!(got > 0.85 * (peak + 14.0).min(255.0), "star at ({cx},{cy}): {got} of {peak}");
        // Still a point: two pixels out it is back to sky.
        assert!((out.y[cy * w + cx + 3] as f32) < 40.0, "star at ({cx},{cy}) smeared");
    }
    for (x, y) in HOT {
        assert!(out.y[y * w + x] < 50, "hot pixel at ({x},{y}) survived: {}", out.y[y * w + x]);
    }
    // The cap holds: frames past it are refused rather than overflowing the sums.
    let mut st = stack_begin(sky(w, h, 0, 0, sigma, &mut rng));
    st.n = STACK_MAX;
    assert!(!stack_add(&mut st, &sky(w, h, 0, 0, sigma, &mut rng)));
}

#[test]
fn astro_finish_gives_a_black_sky_and_bright_stars() {
    let (w, h, sigma) = (256usize, 192usize, 10.0);
    let mut rng = Rng(22);
    let mut s = Session::new();
    for k in 0..24 {
        // A sky that the +2 EV capture has lifted to a muddy grey.
        let mut f = sky(w, h, (k % 2) as i32, 0, sigma, &mut rng);
        for p in f.y.iter_mut() {
            *p = p.saturating_add(36);
        }
        s.add(f, F_STACK | F_DEHOT);
    }
    let out = s.finish(&params(ASTRO, 0, NATURAL)).unwrap();
    let bg = region(&out, 100, 120, 140, 150);
    let mean = bg.iter().sum::<f32>() / bg.len() as f32;
    assert!(mean < 26.0, "sky left at {mean}: grey, not black");
    assert!(stdev(&bg) < 3.0, "sky noise {}", stdev(&bg));
    for (cx, cy, _) in STARS {
        assert!(out.y[cy * w + cx] > 150, "star at ({cx},{cy}) faded to {}", out.y[cy * w + cx]);
    }
    // No colour speckle left in the dark.
    let cu: Vec<f32> = out.u.iter().map(|&v| v as f32).collect();
    assert!(stdev(&cu) < 1.5, "chroma sigma {}", stdev(&cu));
}

// ───────────────────────────── HDR+ ─────────────────────────────

/// Scene radiance in three bands: deep shadow, midtone, and a sky beyond what 0 EV can hold.
fn radiance(x: i32, y: i32, w: usize) -> f32 {
    let t = 0.5 + 0.5 * ((x as f32 / 5.0).sin() * (y as f32 / 6.0).cos());
    match x.clamp(0, w as i32 - 1) as usize * 3 / w {
        0 => 0.004 + 0.008 * t,
        1 => 0.12 + 0.2 * t,
        _ => 1.25 + 0.9 * t,
    }
}

fn exposure(w: usize, h: usize, ev: f32, sx: i32, sy: i32, rng: &mut Rng) -> Frame {
    let mut f = Frame::new(w, h);
    let k = 2f32.powf(ev);
    for y in 0..h {
        for x in 0..w {
            let l = (radiance(x as i32 - sx, y as i32 - sy, w) * k).min(1.0);
            f.y[y * w + x] = rnd8(255.0 * l.powf(1.0 / 2.2) + 1.5 * rng.gauss());
        }
    }
    f.u.fill(120);
    f.v.fill(138);
    f
}

#[test]
fn hdr_fusion_keeps_shadows_and_highlights() {
    let (w, h) = (384usize, 256usize);
    let mut rng = Rng(9);
    let reference = exposure(w, h, 0.0, 0, 0, &mut rng);
    // At 0 EV the sky is burnt out: no texture at all.
    assert!(stdev(&region(&reference, 280, 40, 360, 200)) < 2.5);
    let shadow_ref = stdev(&region(&reference, 20, 40, 100, 200));
    let mean = |f: &Frame| region(f, 20, 40, 100, 200).iter().sum::<f32>() / 12800.0;
    let shadow_mean = mean(&reference);
    let mut fr = [reference, exposure(w, h, -1.2, 5, -3, &mut rng), exposure(w, h, 0.9, -4, 2, &mut rng)];
    hdr(&mut fr);
    let out = &fr[0];
    let sky = stdev(&region(out, 280, 40, 360, 200));
    let shadow = stdev(&region(out, 20, 40, 100, 200));
    assert!(sky > 8.0, "sky texture not recovered: sigma {sky}");
    // Shadows come up out of the murk and gain contrast doing it (the +0.9 EV frame's share).
    assert!(shadow > shadow_ref * 1.02, "shadow detail {shadow_ref} -> {shadow}");
    assert!(mean(out) > shadow_mean + 3.0, "shadow level {shadow_mean} -> {}", mean(out));
    // The midtones stay midtones.
    let mid = region(out, 150, 40, 230, 200);
    let mean = mid.iter().sum::<f32>() / mid.len() as f32;
    assert!((90.0..190.0).contains(&mean), "midtone mean {mean}");
    // Colour survives the blend.
    assert!((out.u[1000] as i32 - 120).abs() <= 6 && (out.v[1000] as i32 - 138).abs() <= 8, "chroma {} {}", out.u[1000], out.v[1000]);
}

#[test]
fn hdr_fusion_does_not_double_expose_movement() {
    let (w, h) = (384usize, 256usize);
    let mut rng = Rng(10);
    let make = |ghost: bool, rng: &mut Rng| {
        let mut fr = [exposure(w, h, 0.0, 0, 0, rng), exposure(w, h, -1.2, 0, 0, rng), exposure(w, h, 0.9, 0, 0, rng)];
        if ghost {
            // Somebody walks into the midtone band after the reference frame.
            for (k, level) in [(1usize, 30u8), (2, 60)] {
                for y in 100..150 {
                    for x in 160 + 20 * k..200 + 20 * k {
                        fr[k].y[y * w + x] = level;
                    }
                }
            }
        }
        hdr(&mut fr);
        let [out, _, _] = fr;
        out
    };
    let (clean, ghosted) = (make(false, &mut rng), make(true, &mut rng));
    let (mut worst, mut sum, mut n) = (0f32, 0f32, 0f32);
    for y in 104..146 {
        for x in 184..236 {
            let d = (clean.y[y * w + x] as f32 - ghosted.y[y * w + x] as f32).abs();
            worst = worst.max(d);
            sum += d;
            n += 1.0;
        }
    }
    // The walker was ~90 levels darker than the scene there; nothing of that may remain.
    assert!(sum / n < 5.0 && worst < 26.0, "ghost: mean {} worst {worst}", sum / n);
}

// ───────────────────────────── Portrait ─────────────────────────────

#[test]
fn portrait_blurs_the_background_and_keeps_the_face() {
    let (w, h) = (384usize, 512usize);
    let mut rng = Rng(13);
    let mut f = Frame::new(w, h);
    for p in f.y.iter_mut() {
        *p = rnd8(128.0 + 40.0 * rng.gauss());
    }
    f.u.fill(128);
    f.v.fill(128);
    let face = [[0.38, 0.22, 0.62, 0.40]];
    let (fx0, fy0, fx1, fy1) = (160, 125, 224, 190);
    let (face_in, bg_in, body_in) = (detail(&f, fx0, fy0, fx1, fy1), detail(&f, 8, 8, 90, 90), detail(&f, 150, 330, 234, 420));
    portrait(&mut f, &face, 0);
    let (face_out, bg_out, body_out) = (detail(&f, fx0, fy0, fx1, fy1), detail(&f, 8, 8, 90, 90), detail(&f, 150, 330, 234, 420));
    assert!(bg_out < bg_in * 0.25, "background detail {bg_in} -> {bg_out}");
    assert!(face_out > face_in * 0.6, "face detail {face_in} -> {face_out}");
    assert!(body_out > body_in * 0.7, "shoulders detail {body_in} -> {body_out}");
    // The far corners are blurred, not darkened or tinted.
    let corner = region(&f, 300, 8, 376, 80);
    let mean = corner.iter().sum::<f32>() / corner.len() as f32;
    assert!((115.0..165.0).contains(&mean), "background mean {mean}");
    assert!(f.u.iter().all(|&v| (126..=130).contains(&v)));
}

/// The sensor is mounted sideways: with a 90 degree rotation "below the face" is +x in the frame.
#[test]
fn portrait_follows_the_sensor_rotation_and_survives_no_face() {
    let (w, h) = (512usize, 384usize);
    let mut rng = Rng(14);
    let mk = |rng: &mut Rng| {
        let mut f = Frame::new(w, h);
        for p in f.y.iter_mut() {
            *p = rnd8(128.0 + 40.0 * rng.gauss());
        }
        f.u.fill(128);
        f.v.fill(128);
        f
    };
    let mut f = mk(&mut rng);
    let before = detail(&f, 330, 150, 420, 234);
    portrait(&mut f, &[[0.22, 0.38, 0.40, 0.62]], 90);
    assert!(detail(&f, 330, 150, 420, 234) > before * 0.7, "shoulders are toward +x");
    assert!(detail(&f, 8, 8, 60, 60) < before * 0.3);
    // No face: a subject in the upper middle of the upright picture is assumed.
    let mut f = mk(&mut rng);
    portrait(&mut f, &[], 0);
    assert!(detail(&f, 236, 130, 276, 170) > before * 0.6, "centre kept");
    assert!(detail(&f, 8, 8, 60, 60) < before * 0.3, "corner blurred");
}

// ───────────────────────────── colour profiles and finish ─────────────────────────────

/// A grey ramp across, with a colour patch band along the bottom.
fn chart(w: usize, h: usize) -> Frame {
    let mut f = Frame::new(w, h);
    for y in 0..h {
        for x in 0..w {
            f.y[y * w + x] = (16 + x * 224 / w) as u8;
        }
    }
    for y in 0..h / 2 {
        for x in 0..w / 2 {
            let patch = y > h * 3 / 8;
            f.u[y * w / 2 + x] = if patch { 100 } else { 128 };
            f.v[y * w / 2 + x] = if patch { 164 } else { 128 };
        }
    }
    f
}

fn graded(profile: i32) -> Frame {
    let mut f = chart(256, 192);
    tone(&mut f, &Tone { shadows: 0.0, highlights: 0.0, local: 0, astro: false }, &look(profile));
    f
}

fn chroma_amp(f: &Frame) -> f32 {
    let i = (f.h / 2 - 8) * (f.w / 2) + f.w / 4;
    (f.u[i] as f32 - 128.0).abs() + (f.v[i] as f32 - 128.0).abs()
}

#[test]
fn colour_profiles() {
    let (nat, viv, leica, mono) = (graded(NATURAL), graded(VIVID), graded(LEICA), graded(MONO));
    let w = nat.w;
    let row = |f: &Frame, y: usize| -> Vec<i32> { (0..w).map(|x| f.y[y * w + x] as i32).collect() };
    // Every curve is monotonic across the ramp and uses the range.
    for (name, f) in [("natural", &nat), ("vivid", &viv), ("leica", &leica), ("mono", &mono)] {
        let r = row(f, 96);
        assert!(r.windows(2).all(|p| p[1] >= p[0] - 1), "{name} curve is not monotonic");
        assert!(r[2] < 40 && r[w - 3] > 200, "{name} range {}..{}", r[2], r[w - 3]);
    }
    // Pixel Natural: mid grey stays where it is, neutral greys stay nearly neutral (a shade cool
    // in the shadows), colour is a touch richer.
    let mid = nat.y[96 * w + w / 2] as i32;
    assert!((mid - 128).abs() <= 10, "natural mid grey {mid}");
    let hi = 40 * (w / 2) + w / 2 - 10;
    assert!((nat.u[hi] as i32 - 128).abs() <= 2 && (nat.v[hi] as i32 - 128).abs() <= 2);
    let lo = 40 * (w / 2) + 6;
    assert!(nat.u[lo] >= 128 && nat.v[lo] <= 128, "shadows lean cool: {} {}", nat.u[lo], nat.v[lo]);
    // Vivid: more colour and more contrast than Natural.
    assert!(chroma_amp(&viv) > chroma_amp(&nat) * 1.1, "vivid {} natural {}", chroma_amp(&viv), chroma_amp(&nat));
    let slope = |f: &Frame| f.y[96 * w + w * 5 / 8] as i32 - f.y[96 * w + w * 3 / 8] as i32;
    assert!(slope(&viv) > slope(&nat));
    // Leica Moody: held-back colour, deeper shadows, warm highlights, and a vignette.
    assert!(chroma_amp(&leica) < chroma_amp(&nat) * 0.92);
    assert!(leica.y[96 * w + w / 4] < nat.y[96 * w + w / 4]);
    assert!(leica.v[hi] > 128 && leica.u[hi] < 128, "highlights lean warm");
    let (centre, edge) = (leica.y[96 * w + w / 2] as i32, nat.y[96 * w + w / 2] as i32);
    let _ = (centre, edge);
    let corner_drop = |f: &Frame| f.y[96 * w + w - 4] as i32 - f.y[4 * w + w - 4] as i32;
    assert!(corner_drop(&leica) > corner_drop(&nat) + 12, "vignette: {} vs {}", corner_drop(&leica), corner_drop(&nat));
    // Monochrome: no chroma anywhere, and the red patch reads lighter than plain luma would.
    assert!(mono.u.iter().chain(mono.v.iter()).all(|&v| v == 128));
    let (patch, plain) = (mono.y[180 * w + w / 2] as i32, mono.y[96 * w + w / 2] as i32);
    assert!(patch > plain + 4, "red filter: patch {patch} plain {plain}");
}

#[test]
fn noise_reduction_smooths_flats_and_keeps_edges() {
    let (w, h, sigma) = (256usize, 192usize, 8.0);
    let mut rng = Rng(17);
    let mut f = Frame::new(w, h);
    for y in 0..h {
        for x in 0..w {
            f.y[y * w + x] = rnd8(if x < w / 2 { 60.0 } else { 170.0 } + sigma * rng.gauss());
        }
    }
    // Blotchy chroma noise, two chroma pixels wide, plus a real colour edge at the luma edge.
    for y in 0..h / 2 {
        for x in 0..w / 2 {
            let n = 9.0 * (hash((x / 2) as i32, (y / 2) as i32) - 0.5) * 2.0;
            f.u[y * w / 2 + x] = rnd8(if x < w / 4 { 110.0 } else { 150.0 } + n);
            f.v[y * w / 2 + x] = rnd8(128.0 - n);
        }
    }
    let est = noise(&f.y, w, h);
    assert!((est - sigma).abs() < sigma * 0.3, "noise estimate {est} for sigma {sigma}");
    let (yb, ub) = (stdev(&region(&f, 16, 16, 100, 176)), stdev(&f.u[..w / 8].iter().map(|&v| v as f32).collect::<Vec<_>>()));
    luma_nr(&mut f, 3.0 * est + 2.0, 2);
    chroma_nr(&mut f, 24.0, 4);
    let ya = stdev(&region(&f, 16, 16, 100, 176));
    assert!(ya < yb / 2.5, "luma sigma {yb} -> {ya}");
    let flat: Vec<f32> = (40..80).flat_map(|y| (8..50).map(move |x| (x, y))).map(|(x, y)| f.u[y * w / 2 + x] as f32).collect();
    assert!(stdev(&flat) < 1.6, "chroma blotches left: {} (was ~{ub})", stdev(&flat));
    // The step is still a step, one pixel wide, in luma and in colour.
    for y in [20, 96, 170] {
        let (l, r) = (f.y[y * w + w / 2 - 2] as i32, f.y[y * w + w / 2 + 1] as i32);
        assert!(r - l > 90, "luma edge softened at row {y}: {l} {r}");
    }
    let (l, r) = (f.u[48 * w / 2 + w / 4 - 2] as i32, f.u[48 * w / 2 + w / 4 + 1] as i32);
    assert!(r - l > 30, "colour bled across the edge: {l} {r}");
}

#[test]
fn sharpening_is_crisp_without_halos() {
    let (w, h) = (128usize, 96usize);
    let mk = || {
        let mut f = Frame::new(w, h);
        // A soft edge (a 3 px ramp from 80 to 160) and fine low-contrast texture on the left.
        for y in 0..h {
            for x in 0..w {
                let e = ((x as f32 - 62.0) / 3.0).clamp(0.0, 1.0);
                let t = if x < 40 { 6.0 * (((x + y) % 4) as f32 - 1.5) } else { 0.0 };
                f.y[y * w + x] = rnd8(80.0 + 80.0 * e + t);
            }
        }
        f
    };
    let base = mk();
    let mut prev = detail(&base, 60, 10, 68, 80);
    for amt in [70, 150, 250] {
        let mut f = mk();
        sharpen(&mut f, amt, 1);
        let d = detail(&f, 60, 10, 68, 80);
        let slope = (f.y[48 * w + 64] as i32 - f.y[48 * w + 63] as i32).max(f.y[48 * w + 63] as i32 - f.y[48 * w + 62] as i32);
        assert!(slope >= 27, "amount {amt}: edge slope {slope}");
        assert!(d >= prev - 0.01, "amount {amt}: more sharpening, less edge?");
        prev = d;
        // No bright or dark fringe beside the edge: at most a few levels past the plateaus.
        let (mn, mx) = (0..w).fold((255u8, 0u8), |(a, b), x| (a.min(f.y[48 * w + x.max(41)]), b.max(f.y[48 * w + x.max(41)])));
        assert!(mn >= 80 - 6 && mx <= 160 + 6, "amount {amt}: halo {mn}..{mx}");
        assert!(detail(&f, 4, 10, 36, 80) >= detail(&base, 4, 10, 36, 80), "texture kept");
    }
}

/// Every mode end to end, on a size that is not a multiple of the tile, the blocks or 16.
#[test]
fn every_mode_runs_end_to_end() {
    let (w, h) = (200usize, 136usize);
    let mut rng = Rng(31);
    let cases = [
        (PHOTO, 0, 1, 0, NATURAL),
        (PHOTO, 1, 3, F_STACK, VIVID),
        (PHOTO, 2, 3, 0, LEICA),
        (PHOTO, 2, 2, 0, NATURAL),
        (NIGHT, 0, 6, F_STACK, NATURAL),
        (PORTRAIT, 0, 1, 0, MONO),
        (ASTRO, 0, 12, F_STACK | F_DEHOT, NATURAL),
    ];
    for (mode, hdr, frames, flags, profile) in cases {
        let mut s = Session::new();
        for k in 0..frames {
            let mut f = shot(w, h, k as i32 % 3, -(k as i32 % 2), 5.0, &mut rng);
            if hdr == 2 && k > 0 {
                for p in f.y.iter_mut() {
                    *p = if k == 1 { *p / 2 } else { p.saturating_add(*p / 2) };
                }
            }
            assert_eq!(s.add(f, flags), k as i32 + 1);
        }
        assert_eq!(s.add(Frame::new(w + 2, h), flags), -1, "a frame of another size is refused");
        let mut p = params(mode, hdr, profile);
        p.rot = 90;
        p.mirror = true;
        p.faces[0] = [0.3, 0.3, 0.6, 0.7];
        p.nf = 1;
        let out = s.finish(&p).unwrap_or_else(|| panic!("mode {mode} hdr {hdr} gave nothing"));
        assert_eq!((out.w, out.h), (w, h));
        let mean = out.y.iter().map(|&v| v as f32).sum::<f32>() / (w * h) as f32;
        assert!(mean > 20.0 && mean < 235.0, "mode {mode} hdr {hdr}: mean {mean}");
        let mut px = vec![0u8; w * h * 4];
        assert!(to_rgba(&out, p.rot, p.mirror, &mut px, h * 4));
        assert!(s.finish(&p).is_none(), "the session is spent");
    }
    // The smallest frame the camera will ever hand over, and params straight from Java.
    let mut s = Session::new();
    s.add(shot(64, 64, 0, 0, 3.0, &mut rng), F_STACK);
    s.add(shot(64, 64, 1, 0, 3.0, &mut rng), F_STACK);
    let mut v = [0f32; 24];
    v[..7].copy_from_slice(&[NIGHT as f32, 0.0, LEICA as f32, 2.0, 270.0, 1.0, 9.0]);
    let p = Params::parse(&v);
    assert_eq!((p.mode, p.profile, p.sharp, p.rot, p.mirror, p.nf), (NIGHT, LEICA, 2, 270, true, 4));
    assert!(s.finish(&p).is_some());
}

/// Not a test: timings at the sensor's 12 MP (`cargo test --release -- --ignored --nocapture bench`).
#[test]
#[ignore]
fn bench_12mp() {
    let (w, h) = (4000usize, 3000usize);
    let mut rng = Rng(1);
    let base = shot(w, h, 0, 0, 6.0, &mut rng);
    let copy = |sx: usize| {
        let mut f = Frame::new(w, h);
        for y in 0..h {
            for x in 0..w {
                f.y[y * w + x] = base.y[y * w + (x + sx).min(w - 1)].wrapping_add((x * 7 + y * 3 + sx) as u8 % 5);
            }
        }
        f.u.copy_from_slice(&base.u);
        f.v.copy_from_slice(&base.v);
        f
    };
    for (name, mode, hdr, n, flags) in [("photo", PHOTO, 0, 1, 0), ("hdr", PHOTO, 1, 3, F_STACK), ("hdr+", PHOTO, 2, 3, 0), ("night", NIGHT, 0, 6, F_STACK), ("portrait", PORTRAIT, 0, 1, 0), ("astro x8", ASTRO, 0, 8, F_STACK | F_DEHOT)] {
        let mut s = Session::new();
        let t = std::time::Instant::now();
        for k in 0..n {
            s.add(copy(k * 3), flags);
        }
        let added = t.elapsed();
        let out = s.finish(&params(mode, hdr, NATURAL)).unwrap();
        let mut nv = vec![0u8; w * h * 3 / 2];
        let mut px = vec![0u8; 192 * 256 * 4];
        assert!(to_nv21(&out, 90, false, &mut nv));
        assert!(to_rgba(&shrink(&out, 256, 192), 90, false, &mut px, 192 * 4));
        let st: Vec<i32> = STAGE.iter().map(|s| s.load(std::sync::atomic::Ordering::Relaxed)).collect();
        println!("{name:10} add {:>5} ms   total {:>5} ms   stages {st:?}", added.as_millis(), t.elapsed().as_millis());
    }
}

#[test]
fn nv21_output_turns_and_mirrors_like_the_rgba_one() {
    let (w, h) = (96usize, 64usize);
    let mut f = Frame::new(w, h);
    for i in 0..w * h {
        f.y[i] = (i * 37 % 251) as u8;
    }
    for i in 0..w * h / 4 {
        f.u[i] = (i * 13 % 241) as u8;
        f.v[i] = (i * 29 % 239) as u8;
    }
    // Grey twins: luma only, and each chroma plane posing as a luma plane of half the size.
    let grey = |src: &[u8], w: usize, h: usize| {
        let mut g = Frame::new(w, h);
        g.y.copy_from_slice(src);
        g.u.fill(128);
        g.v.fill(128);
        g
    };
    let (gy, gu, gv) = (grey(&f.y, w, h), grey(&f.u, w / 2, h / 2), grey(&f.v, w / 2, h / 2));
    for rot in [0, 90, 180, 270] {
        for mirror in [false, true] {
            let (ow, oh) = if rot == 90 || rot == 270 { (h, w) } else { (w, h) };
            let mut nv = vec![0u8; ow * oh * 3 / 2];
            assert!(to_nv21(&f, rot, mirror, &mut nv));
            let plane = |g: &Frame, ow: usize, oh: usize| {
                let mut px = vec![0u8; ow * oh * 4];
                assert!(to_rgba(g, rot, mirror, &mut px, ow * 4));
                (0..ow * oh).map(|i| px[i * 4]).collect::<Vec<u8>>()
            };
            assert_eq!(&nv[..ow * oh], &plane(&gy, ow, oh)[..], "luma rot {rot} mirror {mirror}");
            let (eu, ev) = (plane(&gu, ow / 2, oh / 2), plane(&gv, ow / 2, oh / 2));
            for i in 0..ow * oh / 4 {
                assert_eq!((nv[ow * oh + 2 * i], nv[ow * oh + 2 * i + 1]), (ev[i], eu[i]), "chroma rot {rot} mirror {mirror} at {i}");
            }
        }
    }
    assert!(!to_nv21(&f, 0, false, &mut vec![0u8; 10]));
}

#[test]
fn shrink_keeps_the_picture() {
    let (w, h) = (640usize, 480usize);
    let mut f = Frame::new(w, h);
    for y in 0..h {
        for x in 0..w {
            f.y[y * w + x] = if x < w / 2 { 40 } else { 200 };
        }
    }
    f.u.fill(100);
    f.v.fill(150);
    let t = shrink(&f, 96, 72);
    assert_eq!((t.w, t.h), (96, 72));
    assert_eq!((t.y[36 * 96 + 10], t.y[36 * 96 + 86]), (40, 200));
    assert!(t.u.iter().all(|&u| u == 100) && t.v.iter().all(|&v| v == 150));
}
