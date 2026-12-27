use std::sync::atomic::{AtomicU32, Ordering};

use super::common::{clamp_f32, clamp_i32, Smooth, StereoBlock, PI, PI_D};

/// Transposed direct form II biquad, two channels.
#[derive(Clone, Copy)]
pub struct Biquad {
    b0: f32,
    b1: f32,
    b2: f32,
    a1: f32,
    a2: f32,
    z1l: f32,
    z2l: f32,
    z1r: f32,
    z2r: f32,
}

impl Default for Biquad {
    fn default() -> Self {
        Self {
            b0: 1.0,
            b1: 0.0,
            b2: 0.0,
            a1: 0.0,
            a2: 0.0,
            z1l: 0.0,
            z2l: 0.0,
            z1r: 0.0,
            z2r: 0.0,
        }
    }
}

impl Biquad {
    #[inline]
    pub fn reset(&mut self) {
        self.z1l = 0.0;
        self.z2l = 0.0;
        self.z1r = 0.0;
        self.z2r = 0.0;
    }

    #[inline]
    fn set(&mut self, nb0: f64, nb1: f64, nb2: f64, na0: f64, na1: f64, na2: f64) {
        let k = 1.0 / na0;
        self.b0 = (nb0 * k) as f32;
        self.b1 = (nb1 * k) as f32;
        self.b2 = (nb2 * k) as f32;
        self.a1 = (na1 * k) as f32;
        self.a2 = (na2 * k) as f32;
    }

    #[inline]
    fn omega(f: f64, sr: f64) -> f64 {
        2.0 * PI_D * f.min(sr * 0.49) / sr
    }

    pub fn lowpass(&mut self, f: f64, q: f64, sr: f64) {
        let w = Self::omega(f, sr);
        let c = w.cos();
        let al = w.sin() / (2.0 * q);
        self.set((1.0 - c) * 0.5, 1.0 - c, (1.0 - c) * 0.5, 1.0 + al, -2.0 * c, 1.0 - al);
    }

    pub fn highpass(&mut self, f: f64, q: f64, sr: f64) {
        let w = Self::omega(f, sr);
        let c = w.cos();
        let al = w.sin() / (2.0 * q);
        self.set((1.0 + c) * 0.5, -(1.0 + c), (1.0 + c) * 0.5, 1.0 + al, -2.0 * c, 1.0 - al);
    }

    pub fn allpass(&mut self, f: f64, q: f64, sr: f64) {
        let w = Self::omega(f, sr);
        let c = w.cos();
        let al = w.sin() / (2.0 * q);
        self.set(1.0 - al, -2.0 * c, 1.0 + al, 1.0 + al, -2.0 * c, 1.0 - al);
    }

    pub fn highshelf(&mut self, f: f64, gain_db: f64, q: f64, sr: f64) {
        let a = 10.0_f64.powf(gain_db / 40.0);
        let w = Self::omega(f, sr);
        let c = w.cos();
        let al = w.sin() / (2.0 * q);
        let s = 2.0 * a.sqrt() * al;
        self.set(
            a * ((a + 1.0) + (a - 1.0) * c + s),
            -2.0 * a * ((a - 1.0) + (a + 1.0) * c),
            a * ((a + 1.0) + (a - 1.0) * c - s),
            (a + 1.0) - (a - 1.0) * c + s,
            2.0 * ((a - 1.0) - (a + 1.0) * c),
            (a + 1.0) - (a - 1.0) * c - s,
        );
    }

    #[inline]
    pub fn tick_l(&mut self, x: f32) -> f32 {
        let y = self.b0 * x + self.z1l;
        self.z1l = self.b1 * x - self.a1 * y + self.z2l;
        self.z2l = self.b2 * x - self.a2 * y;
        y
    }

    #[inline]
    pub fn tick_r(&mut self, x: f32) -> f32 {
        let y = self.b0 * x + self.z1r;
        self.z1r = self.b1 * x - self.a1 * y + self.z2r;
        self.z2r = self.b2 * x - self.a2 * y;
        y
    }

    #[inline]
    pub fn process_in_place(&mut self, b: &mut StereoBlock, n: usize) {
        for i in 0..n {
            b.l[i] = self.tick_l(b.l[i]);
            b.r[i] = self.tick_r(b.r[i]);
        }
    }

    #[inline]
    pub fn process_to(&mut self, src: &StereoBlock, dst: &mut StereoBlock, n: usize) {
        for i in 0..n {
            dst.l[i] = self.tick_l(src.l[i]);
            dst.r[i] = self.tick_r(src.r[i]);
        }
    }
}

/// Three-band isolator on 4th-order Linkwitz-Riley crossovers.
pub struct Isolator {
    sr: f32,
    lp1: [Biquad; 2],
    hp1: [Biquad; 2],
    lp2: [Biquad; 2],
    hp2: [Biquad; 2],
    ap: Biquad,
    g: [Smooth; 3],
}

impl Default for Isolator {
    fn default() -> Self {
        Self {
            sr: 48_000.0,
            lp1: [Biquad::default(); 2],
            hp1: [Biquad::default(); 2],
            lp2: [Biquad::default(); 2],
            hp2: [Biquad::default(); 2],
            ap: Biquad::default(),
            g: [
                Smooth::new(1.0, 1.0, 6.0),
                Smooth::new(1.0, 1.0, 6.0),
                Smooth::new(1.0, 1.0, 6.0),
            ],
        }
    }
}

impl Isolator {
    pub fn setup(&mut self, sample_rate: f32) {
        self.setup_hz(sample_rate, 220.0, 2600.0);
    }

    pub fn setup_hz(&mut self, sample_rate: f32, low_hz: f32, high_hz: f32) {
        self.sr = sample_rate;
        let sr = sample_rate as f64;
        let q = 0.70710678;
        for f in &mut self.lp1 {
            f.lowpass(low_hz as f64, q, sr);
        }
        for f in &mut self.hp1 {
            f.highpass(low_hz as f64, q, sr);
        }
        for f in &mut self.lp2 {
            f.lowpass(high_hz as f64, q, sr);
        }
        for f in &mut self.hp2 {
            f.highpass(high_hz as f64, q, sr);
        }
        self.ap.allpass(high_hz as f64, q, sr);
        self.reset();
    }

    pub fn reset(&mut self) {
        for f in &mut self.lp1 {
            f.reset();
        }
        for f in &mut self.hp1 {
            f.reset();
        }
        for f in &mut self.lp2 {
            f.reset();
        }
        for f in &mut self.hp2 {
            f.reset();
        }
        self.ap.reset();
    }

    #[inline]
    pub fn set_gains(&mut self, low: f32, mid: f32, high: f32) {
        self.g[0].target = low;
        self.g[1].target = mid;
        self.g[2].target = high;
    }

    #[inline]
    pub fn snap_gains(&mut self) {
        for g in &mut self.g {
            g.snap(g.target);
        }
    }

    pub fn process(&mut self, b: &mut StereoBlock, n: usize) {
        let mut low = StereoBlock::default();
        let mut rest = StereoBlock::default();
        let mut mid = StereoBlock::default();

        self.lp1[0].process_to(b, &mut low, n);
        self.lp1[1].process_in_place(&mut low, n);
        self.ap.process_in_place(&mut low, n);

        self.hp1[0].process_to(b, &mut rest, n);
        self.hp1[1].process_in_place(&mut rest, n);

        self.lp2[0].process_to(&rest, &mut mid, n);
        self.lp2[1].process_in_place(&mut mid, n);

        self.hp2[0].process_in_place(&mut rest, n);
        self.hp2[1].process_in_place(&mut rest, n);

        let (l0, ls) = self.g[0].ramp(n, self.sr);
        let (m0, ms) = self.g[1].ramp(n, self.sr);
        let (h0, hs) = self.g[2].ramp(n, self.sr);
        for i in 0..n {
            let k = (i + 1) as f32;
            let gl = l0 + ls * k;
            let gm = m0 + ms * k;
            let gh = h0 + hs * k;
            b.l[i] = low.l[i] * gl + mid.l[i] * gm + rest.l[i] * gh;
            b.r[i] = low.r[i] * gl + mid.r[i] * gm + rest.r[i] * gh;
        }
    }
}

/// One knob: left closes a low-pass, right opens a high-pass, centre is out of circuit.
pub struct SweepFilter {
    sr: f32,
    res_bits: AtomicU32,
    x: Smooth,
    wet: Smooth,
    s: [[f32; 2]; 4],
}

impl Default for SweepFilter {
    fn default() -> Self {
        Self {
            sr: 48_000.0,
            res_bits: AtomicU32::new(1.15_f32.to_bits()),
            x: Smooth::new(0.0, 0.0, 10.0),
            wet: Smooth::new(0.0, 0.0, 6.0),
            s: [[0.0; 2]; 4],
        }
    }
}

impl SweepFilter {
    pub fn setup(&mut self, sample_rate: f32) {
        self.sr = sample_rate;
        self.reset();
    }

    #[inline]
    pub fn reset(&mut self) {
        self.s = [[0.0; 2]; 4];
    }

    #[inline]
    pub fn set(&mut self, x: f32) {
        self.x.target = clamp_f32(x, -1.0, 1.0);
    }

    #[inline]
    pub fn set_resonance(&self, q: f32) {
        self.res_bits
            .store(clamp_f32(q, 0.6, 6.0).to_bits(), Ordering::Relaxed);
    }

    #[inline]
    pub fn snap(&mut self) {
        self.x.snap(self.x.target);
        self.wet
            .snap(if self.x.value.abs() > 0.015 { 1.0 } else { 0.0 });
    }

    pub fn process(&mut self, b: &mut StereoBlock, n: usize) {
        let (x0, xs) = self.x.ramp(n, self.sr);
        self.wet.target = if self.x.value.abs() > 0.015 { 1.0 } else { 0.0 };
        if self.wet.value <= 0.0 && self.wet.target <= 0.0 {
            return;
        }
        let (w0, ws) = self.wet.ramp(n, self.sr);
        let res = f32::from_bits(self.res_bits.load(Ordering::Relaxed));
        const K_STEP: usize = 16;
        let mut start = 0;
        while start < n {
            let m = K_STEP.min(n - start);
            let x = x0 + xs * (start + m) as f32;
            let hp = x > 0.0;
            let amt = x.abs();
            let hz = if hp {
                20.0 * 450.0_f32.powf(amt)
            } else {
                20_000.0 * 0.0035_f32.powf(amt)
            };
            let g = (PI * hz.min(self.sr * 0.45) / self.sr).tan();
            let k1 = 1.0 / 0.5412;
            let k2 = 1.0 / (1.3066 * res);
            let c1 = Coef::new(g, k1);
            let c2 = Coef::new(g, k2);
            for i in start..(start + m) {
                let w = w0 + ws * (i + 1) as f32;
                let l = Self::section(b.l[i], c1, k1, &mut self.s[0], hp);
                let l = Self::section(l, c2, k2, &mut self.s[1], hp);
                let r = Self::section(b.r[i], c1, k1, &mut self.s[2], hp);
                let r = Self::section(r, c2, k2, &mut self.s[3], hp);
                b.l[i] += (l - b.l[i]) * w;
                b.r[i] += (r - b.r[i]) * w;
            }
            start += K_STEP;
        }
        if self.wet.value <= 0.0 {
            self.reset();
        }
    }

    #[inline]
    fn section(input: f32, c: Coef, k: f32, s: &mut [f32; 2], hp: bool) -> f32 {
        let v3 = input - s[1];
        let v1 = c.a1 * s[0] + c.a2 * v3;
        let v2 = s[1] + c.a2 * s[0] + c.a3 * v3;
        s[0] = 2.0 * v1 - s[0];
        s[1] = 2.0 * v2 - s[1];
        if hp {
            input - k * v1 - v2
        } else {
            v2
        }
    }
}

#[derive(Clone, Copy)]
struct Coef {
    a1: f32,
    a2: f32,
    a3: f32,
}

impl Coef {
    #[inline]
    fn new(g: f32, k: f32) -> Self {
        let a1 = 1.0 / (1.0 + g * (g + k));
        let a2 = g * a1;
        let a3 = g * a2;
        Self { a1, a2, a3 }
    }
}

/// Look-ahead peak limiter using a sliding-minimum moving average.
pub struct Limiter {
    look: usize,
    rel: f32,
    dl: [f32; Self::K_MAX],
    dr: [f32; Self::K_MAX],
    avg: [f32; Self::K_MAX],
    min_val: [f32; Self::K_MAX * 2],
    min_at: [u32; Self::K_MAX * 2],
    w: usize,
    head: u32,
    tail: u32,
    t: u32,
    env: f32,
    sum: f64,
    reduction: f32,
}

impl Default for Limiter {
    fn default() -> Self {
        Self {
            look: 77,
            rel: 0.999,
            dl: [0.0; Self::K_MAX],
            dr: [0.0; Self::K_MAX],
            avg: [1.0; Self::K_MAX],
            min_val: [1.0; Self::K_MAX * 2],
            min_at: [0; Self::K_MAX * 2],
            w: 0,
            head: 0,
            tail: 0,
            t: 0,
            env: 1.0,
            sum: 77.0,
            reduction: 1.0,
        }
    }
}

impl Limiter {
    const K_MAX: usize = 256;
    const K_MASK: usize = Self::K_MAX * 2 - 1;

    pub fn setup(&mut self, sample_rate: f32) {
        self.look = clamp_i32((sample_rate * 0.0016) as i32, 16, Self::K_MAX as i32) as usize;
        self.rel = (-1.0 / (0.090 * sample_rate)).exp();
        self.reset();
    }

    pub fn reset(&mut self) {
        self.dl.fill(0.0);
        self.dr.fill(0.0);
        self.avg.fill(1.0);
        self.min_val.fill(1.0);
        self.min_at.fill(0);
        self.w = 0;
        self.head = 0;
        self.tail = 0;
        self.env = 1.0;
        self.sum = self.look as f64;
        self.t = 0;
        self.reduction = 1.0;
    }

    #[inline]
    pub fn reduction(&self) -> f32 {
        self.reduction
    }

    pub fn process(&mut self, b: &mut StereoBlock, n: usize, ceiling: f32) {
        let mut lowest = 1.0_f32;
        for i in 0..n {
            let in_l = if b.l[i].is_finite() { b.l[i] } else { 0.0 };
            let in_r = if b.r[i].is_finite() { b.r[i] } else { 0.0 };
            let pk = in_l.abs().max(in_r.abs());
            let mut need = if pk > ceiling { ceiling / pk } else { 1.0 };
            self.env = if need < self.env {
                need
            } else {
                1.0 + (self.env - 1.0) * self.rel
            };
            need = need.min(self.env);
            while self.tail != self.head
                && self.min_val[self.tail.wrapping_sub(1) as usize & Self::K_MASK] >= need
            {
                self.tail = self.tail.wrapping_sub(1);
            }
            self.min_val[self.tail as usize & Self::K_MASK] = need;
            self.min_at[self.tail as usize & Self::K_MASK] = self.t;
            self.tail = self.tail.wrapping_add(1);
            while self.t.wrapping_sub(self.min_at[self.head as usize & Self::K_MASK])
                > self.look as u32
            {
                self.head = self.head.wrapping_add(1);
            }
            let m = self.min_val[self.head as usize & Self::K_MASK];
            self.sum += (m - self.avg[self.w]) as f64;
            self.avg[self.w] = m;
            let g = 1.0_f32.min((self.sum / self.look as f64) as f32);
            let ol = self.dl[self.w];
            let or_ = self.dr[self.w];
            self.dl[self.w] = in_l;
            self.dr[self.w] = in_r;
            self.w += 1;
            if self.w >= self.look {
                self.w = 0;
            }
            self.t = self.t.wrapping_add(1);
            b.l[i] = clamp_f32(ol * g, -ceiling, ceiling);
            b.r[i] = clamp_f32(or_ * g, -ceiling, ceiling);
            lowest = lowest.min(g);
        }
        self.reduction = lowest;
    }
}
