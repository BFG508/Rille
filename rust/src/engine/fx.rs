use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU32, Ordering};

use crate::dsp::common::{clamp_f32, clamp_f64, clamp_i32, Smooth, StereoBlock, Xorshift, PI, PI_D};

#[repr(i32)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FxType {
    Echo = 0,
    PingPong = 1,
    Dub = 2,
    Reverb = 3,
    Flanger = 4,
    Phaser = 5,
    Sweep = 6,
    Gate = 7,
    Roll = 8,
    Crush = 9,
    Drive = 10,
    Noise = 11,
    Count = 12,
}

impl FxType {
    pub fn from_i32(v: i32) -> Self {
        match clamp_i32(v, 0, Self::Count as i32 - 1) {
            0 => Self::Echo,
            1 => Self::PingPong,
            2 => Self::Dub,
            3 => Self::Reverb,
            4 => Self::Flanger,
            5 => Self::Phaser,
            6 => Self::Sweep,
            7 => Self::Gate,
            8 => Self::Roll,
            9 => Self::Crush,
            10 => Self::Drive,
            _ => Self::Noise,
        }
    }
}

#[derive(Clone, Copy)]
pub struct FxClock {
    pub beat: f64,
    pub beats_per_frame: f64,
}

#[derive(Clone, Copy)]
pub struct FxParams {
    pub kind: FxType,
    pub on: bool,
    pub amount: f32,
    pub wet: f32,
    pub beats: f64,
}

const K_SIZE: usize = 1 << 17;
const K_MASK: usize = K_SIZE - 1;
const K_FDN_SIZE: usize = 8192;
const K_FDN_MS: [f32; 8] = [31.7, 37.3, 41.9, 47.1, 53.9, 59.3, 67.1, 73.7];
const K_DIF_MS: [f32; 4] = [4.77, 8.27, 13.15, 19.85];

#[inline]
fn soft_clip(x: f32) -> f32 {
    x.tanh()
}

pub struct FxVoice {
    l: Box<[f32]>,
    r: Box<[f32]>,
    sr: f32,
    kind: FxType,
    running: bool,
    w: usize,
    written: i64,
    send: Smooth,
    wet: Smooth,
    amount: Smooth,
    tap_a: f64,
    tap_b: f64,
    tap_mix: f32,
    lo_l: f32,
    lo_r: f32,
    hi_l: f32,
    hi_r: f32,
    quiet: f32,
    ap: [[f32; 6]; 2],
    fb: [f32; 2],
    svf: [[f32; 2]; 2],
    damp: [f32; 8],
    fdn_w: usize,
    gate_env: f32,
    roll_len: f64,
    roll_pos: f64,
    roll_rec: i64,
    hold_l: f32,
    hold_r: f32,
    hold_phase: f32,
    rng: Xorshift,
    wow: f64,
}

impl Default for FxVoice {
    fn default() -> Self {
        Self {
            l: vec![0.0_f32; K_SIZE].into_boxed_slice(),
            r: vec![0.0_f32; K_SIZE].into_boxed_slice(),
            sr: 48_000.0,
            kind: FxType::Count,
            running: false,
            w: 0,
            written: 0,
            send: Smooth::new(0.0, 0.0, 5.0),
            wet: Smooth::new(0.0, 0.0, 12.0),
            amount: Smooth::new(0.0, 0.0, 20.0),
            tap_a: 0.0,
            tap_b: 0.0,
            tap_mix: 1.0,
            lo_l: 0.0,
            lo_r: 0.0,
            hi_l: 0.0,
            hi_r: 0.0,
            quiet: 0.0,
            ap: [[0.0; 6]; 2],
            fb: [0.0; 2],
            svf: [[0.0; 2]; 2],
            damp: [0.0; 8],
            fdn_w: 0,
            gate_env: 1.0,
            roll_len: 0.0,
            roll_pos: 0.0,
            roll_rec: 0,
            hold_l: 0.0,
            hold_r: 0.0,
            hold_phase: 1.0,
            rng: Xorshift::default(),
            wow: 0.0,
        }
    }
}

impl FxVoice {
    pub fn setup(&mut self, sample_rate: f32) {
        self.sr = sample_rate;
        self.kind = FxType::Count;
        self.running = false;
    }

    #[inline]
    pub fn idle(&self) -> bool {
        !self.running
    }

    fn restart(&mut self, kind: FxType) {
        self.kind = kind;
        self.written = 0;
        self.w = 0;
        self.send.snap(0.0);
        self.wet.snap(0.0);
        self.tap_a = 0.0;
        self.tap_b = 0.0;
        self.tap_mix = 1.0;
        self.lo_l = 0.0;
        self.lo_r = 0.0;
        self.hi_l = 0.0;
        self.hi_r = 0.0;
        self.quiet = 0.0;
        self.ap = [[0.0; 6]; 2];
        self.fb = [0.0; 2];
        self.svf = [[0.0; 2]; 2];
        self.damp = [0.0; 8];
        self.fdn_w = 0;
        self.gate_env = 1.0;
        self.roll_len = 0.0;
        self.roll_pos = 0.0;
        self.roll_rec = 0;
        self.hold_phase = 1.0;
        if kind == FxType::Reverb {
            self.l[..K_FDN_SIZE * 8].fill(0.0);
            self.r[..8192].fill(0.0);
        }
    }

    #[inline]
    fn read_line(line: &[f32], w: usize, written: i64, mut delay: f64) -> f32 {
        if delay < 2.0 {
            delay = 2.0;
        }
        if delay + 3.0 > written as f64 {
            return 0.0;
        }
        let at = w as f64 - delay;
        let fl = at.floor();
        let f = (at - fl) as f32;
        let i = fl as i32;
        let a = line[(i.wrapping_sub(1)) as usize & K_MASK];
        let b = line[i as usize & K_MASK];
        let c = line[(i.wrapping_add(1)) as usize & K_MASK];
        let d = line[(i.wrapping_add(2)) as usize & K_MASK];
        let c1 = 0.5 * (c - a);
        let c2 = a - 2.5 * b + 2.0 * c - 0.5 * d;
        let c3 = 0.5 * (d - a) + 1.5 * (b - c);
        ((c3 * f + c2) * f + c1) * f + b
    }

    pub fn process(&mut self, p: &FxParams, c: &FxClock, b: &mut StereoBlock, n: usize) {
        if p.kind != self.kind || (!self.running && p.on) {
            if !p.on && p.kind != self.kind {
                self.running = false;
                return;
            }
            self.restart(p.kind);
            self.amount.snap(p.amount);
            self.running = true;
        }
        self.send.target = if p.on { 1.0 } else { 0.0 };
        self.amount.target = p.amount;
        match self.kind {
            FxType::Echo | FxType::PingPong | FxType::Dub => self.delay_fx(p, c, b, n),
            FxType::Reverb => self.reverb(p, b, n),
            FxType::Flanger => self.flanger(p, c, b, n),
            FxType::Phaser => self.phaser(p, c, b, n),
            FxType::Sweep => self.sweep(p, c, b, n),
            FxType::Gate => self.gate(p, c, b, n),
            FxType::Roll => self.roll(p, c, b, n),
            FxType::Crush => self.crush(p, b, n),
            FxType::Drive => self.drive(p, b, n),
            FxType::Noise => self.noise(p, b, n),
            FxType::Count => {}
        }
        let rings = matches!(
            self.kind,
            FxType::Echo | FxType::PingPong | FxType::Dub | FxType::Reverb
        );
        if !p.on && self.send.value <= 0.0 && (!rings || self.quiet > 1.6 * self.sr) {
            self.running = false;
        }
    }

    fn delay_fx(&mut self, p: &FxParams, c: &FxClock, b: &mut StereoBlock, n: usize) {
        let bpf = if c.beats_per_frame > 1e-9 {
            c.beats_per_frame
        } else {
            2.0 / self.sr as f64
        };
        let mut beats = p.beats.max(0.0625);
        while beats / bpf > (K_SIZE - 64) as f64 {
            beats *= 0.5;
        }
        let want = beats / bpf;
        let dub = self.kind == FxType::Dub;
        let pong = self.kind == FxType::PingPong;
        if self.tap_b <= 0.0 {
            self.tap_a = want;
            self.tap_b = want;
        }
        if !dub && self.tap_mix >= 1.0 && (want - self.tap_b).abs() > self.tap_b * 0.0005 {
            self.tap_a = self.tap_b;
            self.tap_b = want;
            self.tap_mix = 0.0;
        }
        self.wet.target = p.wet;
        let (s0, ss) = self.send.ramp(n, self.sr);
        let (w0, ws) = self.wet.ramp(n, self.sr);
        let fb = 0.18 + 0.76 * self.amount.ramp(n, self.sr).0;
        let lo_k = 1.0 - (-2.0 * PI * if dub { 2400.0 } else { 7500.0 } / self.sr).exp();
        let hi_k = 1.0 - (-2.0 * PI * if dub { 120.0 } else { 170.0 } / self.sr).exp();
        let glide = 1.0 - (-1.0 / (0.09 * self.sr)).exp();
        let mix_step = 1.0 / (0.030 * self.sr);
        let mut energy = 0.0_f32;
        for i in 0..n {
            let k = (i + 1) as f32;
            let send = s0 + ss * k;
            let wet = w0 + ws * k;
            let (yl, yr) = if dub {
                self.tap_b += (want - self.tap_b) * glide as f64;
                self.wow += 0.7 / self.sr as f64;
                if self.wow >= 1.0 {
                    self.wow -= 1.0;
                }
                let d = self.tap_b + (2.0 * PI_D * self.wow).sin() * 0.0009 * self.sr as f64;
                (
                    Self::read_line(&self.l, self.w, self.written, d),
                    Self::read_line(&self.r, self.w, self.written, d),
                )
            } else if self.tap_mix < 1.0 {
                let m = self.tap_mix;
                let yl = Self::read_line(&self.l, self.w, self.written, self.tap_a) * (1.0 - m)
                    + Self::read_line(&self.l, self.w, self.written, self.tap_b) * m;
                let yr = Self::read_line(&self.r, self.w, self.written, self.tap_a) * (1.0 - m)
                    + Self::read_line(&self.r, self.w, self.written, self.tap_b) * m;
                self.tap_mix = (self.tap_mix + mix_step).min(1.0);
                (yl, yr)
            } else {
                (
                    Self::read_line(&self.l, self.w, self.written, self.tap_b),
                    Self::read_line(&self.r, self.w, self.written, self.tap_b),
                )
            };
            self.lo_l += (yl - self.lo_l) * lo_k;
            self.lo_r += (yr - self.lo_r) * lo_k;
            self.hi_l += (self.lo_l - self.hi_l) * hi_k;
            self.hi_r += (self.lo_r - self.hi_r) * hi_k;
            let mut fl = (self.lo_l - self.hi_l) * fb;
            let mut fr = (self.lo_r - self.hi_r) * fb;
            if dub {
                fl = soft_clip(fl * 1.4) * 0.76;
                fr = soft_clip(fr * 1.4) * 0.76;
            }
            let in_l = b.l[i] * send;
            let in_r = b.r[i] * send;
            if pong {
                self.l[self.w] = (in_l + in_r) * 0.6 + fr;
                self.r[self.w] = fl;
            } else {
                self.l[self.w] = in_l + fl;
                self.r[self.w] = in_r + fr;
            }
            self.w = (self.w + 1) & K_MASK;
            self.written += 1;
            b.l[i] += yl * wet;
            b.r[i] += yr * wet;
            energy = energy.max(yl.abs() + yr.abs() + in_l.abs() + in_r.abs());
        }
        self.quiet = if energy < 3e-4 {
            self.quiet + n as f32
        } else {
            0.0
        };
    }

    fn reverb(&mut self, p: &FxParams, b: &mut StereoBlock, n: usize) {
        self.wet.target = p.wet;
        let (s0, ss) = self.send.ramp(n, self.sr);
        let (w0, ws) = self.wet.ramp(n, self.sr);
        let a = self.amount.ramp(n, self.sr).0;
        let rt = 0.5 * 16.0_f32.powf(a);
        let scale = ((K_FDN_SIZE - 64) as f32 / (K_FDN_MS[7] * 0.001 * self.sr)).min(1.0);
        let mut len = [0usize; 8];
        let mut gain = [0.0_f32; 8];
        for k in 0..8 {
            len[k] = ((K_FDN_MS[k] * 0.001 * self.sr * scale) as usize) | 1;
            gain[k] = 10.0_f32.powf(-3.0 * len[k] as f32 / (rt * self.sr));
        }
        let damp_k = 1.0 - (-2.0 * PI * (6500.0 - 2500.0 * a) / self.sr).exp();
        let hi_k = 1.0 - (-2.0 * PI * 190.0 / self.sr).exp();
        let mut dif_len = [0usize; 4];
        for s in 0..4 {
            dif_len[s] = clamp_i32((K_DIF_MS[s] * 0.001 * self.sr) as i32, 16, 2040) as usize;
        }
        let mut energy = 0.0_f32;
        for i in 0..n {
            let k1 = (i + 1) as f32;
            let send = s0 + ss * k1;
            let wet = w0 + ws * k1;
            let in_l = b.l[i] * send;
            let in_r = b.r[i] * send;
            self.hi_l += (in_l - self.hi_l) * hi_k;
            self.hi_r += (in_r - self.hi_r) * hi_k;
            let mut xl = in_l - self.hi_l;
            let mut xr = in_r - self.hi_r;
            for s in 0..4 {
                let off = s * 2048;
                let x = if (s & 1) != 0 { &mut xr } else { &mut xl };
                let d = self.r[off + (self.fdn_w.wrapping_sub(dif_len[s]) & 2047)];
                let v = *x - 0.62 * d;
                self.r[off + (self.fdn_w & 2047)] = v;
                *x = d + 0.62 * v;
            }
            let mut y = [0.0_f32; 8];
            let mut sum = 0.0_f32;
            for k in 0..8 {
                let d = self.l[k * K_FDN_SIZE + (self.fdn_w.wrapping_sub(len[k]) & (K_FDN_SIZE - 1))];
                self.damp[k] += (d - self.damp[k]) * damp_k;
                y[k] = self.damp[k] * gain[k];
                sum += y[k];
            }
            sum *= 0.25;
            for k in 0..8 {
                let x = if (k & 1) != 0 { xr } else { xl };
                self.l[k * K_FDN_SIZE + (self.fdn_w & (K_FDN_SIZE - 1))] = y[k] - sum + x * 0.42;
            }
            self.fdn_w = self.fdn_w.wrapping_add(1);
            let ol = y[0] - y[2] + y[4] - y[6] + 0.5 * (y[1] - y[5]);
            let orr = y[1] - y[3] + y[5] - y[7] + 0.5 * (y[2] - y[6]);
            b.l[i] = b.l[i] * (1.0 - 0.35 * wet) + ol * wet * 0.9;
            b.r[i] = b.r[i] * (1.0 - 0.35 * wet) + orr * wet * 0.9;
            energy = energy.max(ol.abs() + orr.abs() + in_l.abs() + in_r.abs());
        }
        self.quiet = if energy < 3e-4 {
            self.quiet + n as f32 * 8.0
        } else {
            0.0
        };
    }

    fn flanger(&mut self, p: &FxParams, c: &FxClock, b: &mut StereoBlock, n: usize) {
        self.wet.target = if p.on { p.wet } else { 0.0 };
        self.send.ramp(n, self.sr);
        let (w0, ws) = self.wet.ramp(n, self.sr);
        let fb = 0.15 + 0.75 * self.amount.ramp(n, self.sr).0;
        let beats = p.beats.max(0.0625);
        let inc = c.beats_per_frame / beats;
        let ph = c.beat / beats;
        for i in 0..n {
            let wet = w0 + ws * (i + 1) as f32;
            let t = ph + inc * i as f64;
            let lfo = 0.5 - 0.5 * (2.0 * PI * (t - t.floor()) as f32).cos();
            let d = (0.0004 + 0.0068 * (lfo * lfo) as f64) * self.sr as f64;
            let yl = Self::read_line(&self.l, self.w, self.written, d);
            let yr = Self::read_line(&self.r, self.w, self.written, d);
            self.l[self.w] = b.l[i] + yl * fb;
            self.r[self.w] = b.r[i] + yr * fb;
            self.w = (self.w + 1) & K_MASK;
            self.written += 1;
            let norm = 1.0 / (1.0 + 0.45 * wet);
            b.l[i] = (b.l[i] + yl * wet) * norm;
            b.r[i] = (b.r[i] + yr * wet) * norm;
        }
    }

    fn phaser(&mut self, p: &FxParams, c: &FxClock, b: &mut StereoBlock, n: usize) {
        self.wet.target = if p.on { p.wet } else { 0.0 };
        self.send.ramp(n, self.sr);
        let (w0, ws) = self.wet.ramp(n, self.sr);
        let fb = 0.2 + 0.65 * self.amount.ramp(n, self.sr).0;
        let beats = p.beats.max(0.0625);
        let frac = c.beat / beats - (c.beat / beats).floor();
        let lfo = 0.5 - 0.5 * (2.0 * PI * frac as f32).cos();
        let hz = 180.0 * 22.0_f32.powf(lfo);
        let t = (PI * hz.min(self.sr * 0.45) / self.sr).tan();
        let a = (t - 1.0) / (t + 1.0);
        for ch in 0..2 {
            let x = if ch == 0 { &mut b.l } else { &mut b.r };
            for i in 0..n {
                let wet = w0 + ws * (i + 1) as f32;
                let mut v = x[i] + self.fb[ch] * fb;
                for z in &mut self.ap[ch] {
                    let y = a * v + *z;
                    *z = v - a * y;
                    v = y;
                }
                self.fb[ch] = v;
                x[i] = x[i] * (1.0 - 0.5 * wet) + v * 0.5 * wet;
            }
        }
    }

    fn sweep(&mut self, p: &FxParams, c: &FxClock, b: &mut StereoBlock, n: usize) {
        self.wet.target = if p.on { p.wet } else { 0.0 };
        self.send.ramp(n, self.sr);
        let (w0, ws) = self.wet.ramp(n, self.sr);
        let beats = p.beats.max(0.0625);
        let frac = c.beat / beats - (c.beat / beats).floor();
        let lfo = 0.5 - 0.5 * (2.0 * PI * frac as f32).cos();
        let hz = 130.0 * 75.0_f32.powf(lfo);
        let g = (PI * hz.min(self.sr * 0.45) / self.sr).tan();
        let k = 1.0 / (0.8 + 5.0 * self.amount.ramp(n, self.sr).0);
        let a1 = 1.0 / (1.0 + g * (g + k));
        let a2 = g * a1;
        let a3 = g * a2;
        for ch in 0..2 {
            let x = if ch == 0 { &mut b.l } else { &mut b.r };
            let s = &mut self.svf[ch];
            for i in 0..n {
                let v3 = x[i] - s[1];
                let v1 = a1 * s[0] + a2 * v3;
                let v2 = s[1] + a2 * s[0] + a3 * v3;
                s[0] = 2.0 * v1 - s[0];
                s[1] = 2.0 * v2 - s[1];
                x[i] += (v2 - x[i]) * (w0 + ws * (i + 1) as f32);
            }
        }
    }

    fn gate(&mut self, p: &FxParams, c: &FxClock, b: &mut StereoBlock, n: usize) {
        self.wet.target = if p.on { p.wet } else { 0.0 };
        self.send.ramp(n, self.sr);
        let (w0, ws) = self.wet.ramp(n, self.sr);
        let duty = 0.85 - 0.70 * self.amount.ramp(n, self.sr).0;
        let k = 1.0 - (-1.0 / (0.0016 * self.sr)).exp();
        let beats = p.beats.max(0.0625);
        let inc = c.beats_per_frame / beats;
        let ph = c.beat / beats;
        for i in 0..n {
            let at = ph + inc * i as f64;
            let open = if at - at.floor() < duty as f64 {
                1.0
            } else {
                0.0
            };
            self.gate_env += (open - self.gate_env) * k;
            let g = 1.0 - (w0 + ws * (i + 1) as f32) * (1.0 - self.gate_env);
            b.l[i] *= g;
            b.r[i] *= g;
        }
    }

    fn roll(&mut self, p: &FxParams, c: &FxClock, b: &mut StereoBlock, n: usize) {
        self.wet.target = if p.on { p.wet } else { 0.0 };
        self.send.ramp(n, self.sr);
        let (w0, ws) = self.wet.ramp(n, self.sr);
        let bpf = if c.beats_per_frame > 1e-9 {
            c.beats_per_frame
        } else {
            2.0 / self.sr as f64
        };
        let mut beats = p.beats.max(0.0625);
        while beats / bpf > (K_SIZE - 64) as f64 {
            beats *= 0.5;
        }
        let len = (beats / bpf).max(64.0);
        if self.roll_len <= 0.0 {
            self.roll_len = len;
        }
        if (len - self.roll_len).abs() > 1.0 {
            if len > self.roll_rec as f64 {
                self.roll_rec = 0;
            }
            self.roll_len = len;
            self.roll_pos = 0.0;
        }
        let tone = self.amount.ramp(n, self.sr).0;
        let lo_k =
            1.0 - (-2.0 * PI * (18_000.0 * 0.03_f32.powf(tone)).min(self.sr * 0.45) / self.sr).exp();
        let l_len = clamp_i32(self.roll_len as i32, 16, (K_SIZE - 1) as i32) as usize;
        let xf = 96.min(l_len / 8);
        for i in 0..n {
            let wet = w0 + ws * (i + 1) as f32;
            if (self.roll_rec as usize) < l_len + xf && (self.roll_rec as usize) < K_SIZE {
                let rec = self.roll_rec as usize;
                self.l[rec] = b.l[i];
                self.r[rec] = b.r[i];
                self.roll_rec += 1;
                if (self.roll_rec as usize) <= l_len {
                    continue;
                }
            }
            let at = clamp_i32(self.roll_pos as i32, 0, (l_len - 1) as i32) as usize;
            let mut yl = self.l[at];
            let mut yr = self.r[at];
            if at < xf && (self.roll_rec as usize) >= l_len + xf && l_len + at < K_SIZE {
                let g = at as f32 / xf as f32;
                yl = yl * g + self.l[l_len + at] * (1.0 - g);
                yr = yr * g + self.r[l_len + at] * (1.0 - g);
            }
            self.roll_pos += 1.0;
            if self.roll_pos >= l_len as f64 {
                self.roll_pos -= l_len as f64;
            }
            self.lo_l += (yl - self.lo_l) * lo_k;
            self.lo_r += (yr - self.lo_r) * lo_k;
            if tone > 0.01 {
                yl = self.lo_l;
                yr = self.lo_r;
            }
            b.l[i] += (yl - b.l[i]) * wet;
            b.r[i] += (yr - b.r[i]) * wet;
        }
    }

    fn crush(&mut self, p: &FxParams, b: &mut StereoBlock, n: usize) {
        self.wet.target = if p.on { p.wet } else { 0.0 };
        self.send.ramp(n, self.sr);
        let (w0, ws) = self.wet.ramp(n, self.sr);
        let a = self.amount.ramp(n, self.sr).0;
        let rate = 0.035_f32.powf(a) * (44_100.0 / self.sr).min(1.0);
        let levels = 2.0_f32.powf(14.0 - 10.5 * a);
        for i in 0..n {
            self.hold_phase += rate;
            if self.hold_phase >= 1.0 {
                self.hold_phase -= 1.0;
                self.hold_l = (b.l[i] * levels + 0.5).floor() / levels;
                self.hold_r = (b.r[i] * levels + 0.5).floor() / levels;
            }
            let wet = w0 + ws * (i + 1) as f32;
            b.l[i] += (self.hold_l - b.l[i]) * wet;
            b.r[i] += (self.hold_r - b.r[i]) * wet;
        }
    }

    fn drive(&mut self, p: &FxParams, b: &mut StereoBlock, n: usize) {
        self.wet.target = if p.on { p.wet } else { 0.0 };
        self.send.ramp(n, self.sr);
        let (w0, ws) = self.wet.ramp(n, self.sr);
        let a = self.amount.ramp(n, self.sr).0;
        let g = 18.0_f32.powf(a) * 1.2;
        let comp = 0.9 / soft_clip(0.55 * g);
        let lo_k = 1.0 - (-2.0 * PI * (12_000.0 - 6000.0 * a) / self.sr).exp();
        let dc_k = 1.0 - (-2.0 * PI * 15.0 / self.sr).exp();
        for i in 0..n {
            let wet = w0 + ws * (i + 1) as f32;
            let dl = soft_clip((b.l[i] + 0.06 * a) * g) * comp * 0.55;
            let dr = soft_clip((b.r[i] + 0.06 * a) * g) * comp * 0.55;
            self.lo_l += (dl - self.lo_l) * lo_k;
            self.lo_r += (dr - self.lo_r) * lo_k;
            self.hi_l += (self.lo_l - self.hi_l) * dc_k;
            self.hi_r += (self.lo_r - self.hi_r) * dc_k;
            b.l[i] += (self.lo_l - self.hi_l - b.l[i]) * wet;
            b.r[i] += (self.lo_r - self.hi_r - b.r[i]) * wet;
        }
    }

    fn noise(&mut self, p: &FxParams, b: &mut StereoBlock, n: usize) {
        self.wet.target = if p.on { p.wet } else { 0.0 };
        self.send.ramp(n, self.sr);
        let (w0, ws) = self.wet.ramp(n, self.sr);
        let hz = 180.0 * 60.0_f32.powf(self.amount.ramp(n, self.sr).0);
        let g = (PI * hz.min(self.sr * 0.45) / self.sr).tan();
        let k = 0.55_f32;
        let a1 = 1.0 / (1.0 + g * (g + k));
        let a2 = g * a1;
        let a3 = g * a2;
        for i in 0..n {
            let level = (w0 + ws * (i + 1) as f32) * 0.34;
            let mut x = [self.rng.bipolar(), self.rng.bipolar()];
            for ch in 0..2 {
                let s = &mut self.svf[ch];
                let v3 = x[ch] - s[1];
                let v1 = a1 * s[0] + a2 * v3;
                let v2 = s[1] + a2 * s[0] + a3 * v3;
                s[0] = 2.0 * v1 - s[0];
                s[1] = 2.0 * v2 - s[1];
                x[ch] = v1 + v2 * 0.35;
            }
            b.l[i] += x[0] * level;
            b.r[i] += x[1] * level;
        }
    }
}

pub struct FxUnit {
    pub kind: AtomicI32,
    pub on: AtomicBool,
    pub amount: AtomicU32,
    pub wet: AtomicU32,
    pub beats: AtomicU32,
    pub mask: AtomicU32,
    voices: [FxVoice; Self::K_CHANNELS],
}

impl Default for FxUnit {
    fn default() -> Self {
        Self {
            kind: AtomicI32::new(0),
            on: AtomicBool::new(false),
            amount: AtomicU32::new(0.5_f32.to_bits()),
            wet: AtomicU32::new(0.5_f32.to_bits()),
            beats: AtomicU32::new(0.5_f32.to_bits()),
            mask: AtomicU32::new(0),
            voices: std::array::from_fn(|_| FxVoice::default()),
        }
    }
}

impl FxUnit {
    pub const K_CHANNELS: usize = 6;

    pub fn setup(&mut self, sample_rate: f32) {
        for v in &mut self.voices {
            v.setup(sample_rate);
        }
    }

    pub fn set_amount(&self, v: f32) {
        self.amount.store(v.to_bits(), Ordering::Relaxed);
    }

    pub fn set_wet(&self, v: f32) {
        self.wet.store(v.to_bits(), Ordering::Relaxed);
    }

    pub fn set_beats(&self, v: f32) {
        self.beats.store(v.to_bits(), Ordering::Relaxed);
    }

    pub fn params(&self) -> FxParams {
        let amt = f32::from_bits(self.amount.load(Ordering::Relaxed));
        let wet = f32::from_bits(self.wet.load(Ordering::Relaxed));
        let beats = f32::from_bits(self.beats.load(Ordering::Relaxed));
        FxParams {
            kind: FxType::from_i32(self.kind.load(Ordering::Relaxed)),
            on: self.on.load(Ordering::Relaxed),
            amount: clamp_f32(amt, 0.0, 1.0),
            wet: clamp_f32(wet, 0.0, 1.0),
            beats: clamp_f64(beats as f64, 0.0625, 32.0),
        }
    }

    pub fn process(&mut self, channel: usize, c: &FxClock, b: &mut StereoBlock, n: usize) {
        let mut p = self.params();
        p.on = p.on && ((self.mask.load(Ordering::Relaxed) >> channel) & 1) != 0;
        let v = &mut self.voices[channel];
        if !p.on && v.idle() {
            return;
        }
        v.process(&p, c, b, n);
    }
}
