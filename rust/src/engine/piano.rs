use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};

use crate::dsp::common::{clamp_f32, clamp_f64, clamp_i32, StereoBlock, K_BLOCK, PI_D};

#[repr(i32)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PianoSound {
    Grand = 0,
    Electric = 1,
    Organ = 2,
    Synth = 3,
    Count = 4,
}

impl PianoSound {
    fn from_i32(v: i32) -> Self {
        match clamp_i32(v, 0, Self::Count as i32 - 1) {
            0 => Self::Grand,
            1 => Self::Electric,
            2 => Self::Organ,
            _ => Self::Synth,
        }
    }
}

const K_PARTIALS: usize = 64;

#[repr(C, align(16))]
#[derive(Clone, Copy)]
struct Voice {
    re: [f32; K_PARTIALS],
    im: [f32; K_PARTIALS],
    c: [f32; K_PARTIALS],
    s: [f32; K_PARTIALS],
    l: [f32; K_PARTIALS],
    r: [f32; K_PARTIALS],
    count: usize,
    note: i32,
    born: u32,
    seed: u32,
    sound: PianoSound,
    on: bool,
    held: bool,
    dying: bool,
    level: f32,
    rise: f32,
    release: f32,
    knock: f32,
    knock_fall: f32,
    knock_low: f32,
    knock_tone: f32,
    recent: f32,
}

impl Default for Voice {
    fn default() -> Self {
        Self {
            re: [0.0; K_PARTIALS],
            im: [0.0; K_PARTIALS],
            c: [0.0; K_PARTIALS],
            s: [0.0; K_PARTIALS],
            l: [0.0; K_PARTIALS],
            r: [0.0; K_PARTIALS],
            count: 0,
            note: 0,
            born: 0,
            seed: 1,
            sound: PianoSound::Grand,
            on: false,
            held: false,
            dying: false,
            level: 0.0,
            rise: 1.0,
            release: 1.0,
            knock: 0.0,
            knock_fall: 0.0,
            knock_low: 0.0,
            knock_tone: 0.0,
            recent: 0.0,
        }
    }
}

/// Digital piano built from damped oscillator pairs per harmonic. Zero allocations, exact pitch.
pub struct Piano {
    pub sound: AtomicI32,
    pub sustain: AtomicBool,
    voices: [Voice; Self::K_VOICES],
    count: u32,
    sr: f32,
}

impl Default for Piano {
    fn default() -> Self {
        Self {
            sound: AtomicI32::new(0),
            sustain: AtomicBool::new(false),
            voices: [Voice::default(); Self::K_VOICES],
            count: 0,
            sr: 48_000.0,
        }
    }
}

impl Piano {
    pub const K_LOW: i32 = 21;
    pub const K_HIGH: i32 = 108;
    pub const K_VOICES: usize = 16;

    pub fn setup(&mut self, sample_rate: f32) {
        self.sr = sample_rate;
        for v in &mut self.voices {
            v.on = false;
        }
    }

    pub fn down(&mut self, note: i32, velocity: f32) {
        if !(Self::K_LOW..=Self::K_HIGH).contains(&note) {
            return;
        }
        let mut busy = 0usize;
        let mut oldest: Option<usize> = None;
        for i in 0..Self::K_VOICES {
            if !self.voices[i].on {
                continue;
            }
            if self.voices[i].note == note {
                self.damp(i, 0.03);
            }
            if self.voices[i].dying {
                continue;
            }
            busy += 1;
            if oldest.is_none_or(|o| self.voices[i].born < self.voices[o].born) {
                oldest = Some(i);
            }
        }
        if busy >= Self::K_VOICES - 4 {
            if let Some(o) = oldest {
                self.damp(o, 0.02);
            }
        }
        let mut free: Option<usize> = None;
        for i in 0..Self::K_VOICES {
            if !self.voices[i].on {
                free = Some(i);
                break;
            }
            if free.is_none_or(|f| self.voices[i].level < self.voices[f].level) {
                free = Some(i);
            }
        }
        if let Some(idx) = free {
            self.strike(idx, note, clamp_f32(velocity, 0.05, 1.0));
        }
    }

    pub fn up(&mut self, note: i32) {
        for v in &mut self.voices {
            if v.on && v.note == note {
                v.held = false;
            }
        }
    }

    pub fn stop_all(&mut self) {
        for i in 0..Self::K_VOICES {
            if self.voices[i].on {
                self.damp(i, 0.03);
            }
        }
    }

    pub fn process(&mut self, out: &mut StereoBlock, n: usize) -> bool {
        let pedal = self.sustain.load(Ordering::Relaxed);
        let sr = self.sr;
        let mut any = false;
        for v in &mut self.voices {
            if !v.on {
                continue;
            }
            any = true;
            Self::render_voice(v, sr, pedal, out, n);
        }
        any
    }

    fn damp(&mut self, idx: usize, seconds: f32) {
        let v = &mut self.voices[idx];
        v.dying = true;
        v.held = false;
        v.release = (-6.9 * K_BLOCK as f32 / (seconds * self.sr)).exp();
    }

    #[inline]
    fn add_partial(v: &mut Voice, sr: f64, hz: f64, amp: f64, tau: f64, pan: f64) {
        if v.count >= K_PARTIALS || hz > (sr * 0.45).min(14_000.0) || amp <= 0.0 {
            return;
        }
        let w = 2.0 * PI_D * hz / sr;
        let fall = if tau > 0.0 {
            (-1.0 / (tau * sr)).exp()
        } else {
            1.0
        };
        let k = v.count;
        v.count += 1;
        v.re[k] = 1.0;
        v.im[k] = 0.0;
        v.c[k] = (w.cos() * fall) as f32;
        v.s[k] = (w.sin() * fall) as f32;
        v.l[k] = (amp * (0.5 - 0.5 * pan).sqrt()) as f32;
        v.r[k] = (amp * (0.5 + 0.5 * pan).sqrt()) as f32;
    }

    fn strike(&mut self, idx: usize, note: i32, velocity: f32) {
        let sr = self.sr as f64;
        let f = 440.0 * ((note - 69) as f64 / 12.0).exp2();
        let vel = velocity as f64;
        let place = clamp_f64((note - 64) as f64 / 60.0, -0.6, 0.6);
        self.count = self.count.wrapping_add(1);
        let sound = PianoSound::from_i32(self.sound.load(Ordering::Relaxed));
        let v = &mut self.voices[idx];
        v.count = 0;
        v.note = note;
        v.born = self.count;
        v.seed = self.count.wrapping_mul(2_654_435_761) | 1;
        v.sound = sound;
        v.held = true;
        v.on = true;
        v.dying = false;
        v.level = 0.0;
        v.recent = 1.0;
        v.knock = 0.0;

        let mut attack = 0.0015_f64;
        let release: f64;
        let mut loud = 0.2 * vel.powf(1.2);
        match v.sound {
            PianoSound::Grand => {
                let stiff = 0.00022 * ((note - 48) as f64 / 9.0).max(-1.0).exp2();
                let bright = (900.0 + 3600.0 * vel * vel) * ((note - 60) as f64 / 40.0).exp2();
                let tau = 5.0 * ((60 - note) as f64 / 18.0).exp2();
                for k in 1..=(K_PARTIALS / 2) {
                    let kf = k as f64;
                    let hz = kf * f * ((1.0 + stiff * kf * kf) / (1.0 + stiff)).sqrt();
                    let struck = 0.12 + (kf * PI_D / 7.7).sin().abs();
                    let amp = struck * (-hz / bright).exp() / kf.powf(0.55);
                    let fade = tau / (1.0 + 0.22 * (kf - 1.0));
                    Self::add_partial(v, sr, hz * 0.99988, amp, fade * 0.35, place - 0.25);
                    Self::add_partial(v, sr, hz * 1.00012, amp * 0.55, fade, place + 0.25);
                }
                v.knock = (0.10 * vel * vel) as f32;
                v.knock_fall = (-1.0 / (0.007 * sr)).exp() as f32;
                v.knock_tone = (1.0 - (-2.0 * PI_D * (700.0 + 1800.0 * vel) / sr).exp()) as f32;
                v.knock_low = 0.0;
                release = if note > 88 {
                    1.2
                } else {
                    0.16 + 0.12 * ((60 - note) as f64 / 40.0).max(0.0)
                };
            }
            PianoSound::Electric => {
                let tau = 2.6 * ((60 - note) as f64 / 24.0).exp2();
                Self::add_partial(v, sr, f * 0.9998, 1.0, tau, place - 0.35);
                Self::add_partial(v, sr, f * 1.0002, 0.8, tau, place + 0.35);
                Self::add_partial(v, sr, f * 2.0, 0.10 + 0.42 * vel, tau * 0.5, place - 0.3);
                Self::add_partial(v, sr, f * 3.0, 0.20 * vel * vel, tau * 0.35, place + 0.3);
                Self::add_partial(v, sr, f * 4.0, 0.12 * vel * vel, tau * 0.3, place);
                Self::add_partial(v, sr, f * 5.0, 0.06 * vel * vel, tau * 0.25, place);
                Self::add_partial(v, sr, f * 7.03, 0.10 * vel, 0.22, place - 0.4);
                Self::add_partial(v, sr, f * 14.1, 0.16 * vel, 0.09, place + 0.4);
                release = 0.14;
                loud *= 0.95;
            }
            PianoSound::Organ => {
                const BARS: [(f64, f64); 8] = [
                    (0.5, 0.8),
                    (1.5, 0.55),
                    (1.0, 1.0),
                    (2.0, 0.6),
                    (3.0, 0.35),
                    (4.0, 0.4),
                    (6.0, 0.18),
                    (8.0, 0.22),
                ];
                let turn = (f * 0.001).min(0.42);
                for &(mult, amp) in &BARS {
                    Self::add_partial(v, sr, f * mult - turn, amp, 0.0, -0.6);
                    Self::add_partial(v, sr, f * mult + turn, amp, 0.0, 0.6);
                }
                attack = 0.005;
                release = 0.05;
                loud = 0.15;
            }
            _ => {
                let top = 700.0 + 3800.0 * vel;
                for k in 1..=(K_PARTIALS / 2) {
                    let kf = k as f64;
                    let amp = 1.0 / kf / (1.0 + (kf * f / top).powi(2));
                    if amp < 0.0015 {
                        break;
                    }
                    Self::add_partial(v, sr, kf * f * 0.9972, amp, 0.0, -0.8);
                    Self::add_partial(v, sr, kf * f * 1.0028, amp, 0.0, 0.8);
                }
                attack = 0.03;
                release = 0.5;
                loud = 0.17 * vel.powf(0.6);
            }
        }
        let mut power = 1e-9_f64;
        for k in 0..v.count {
            power += (v.l[k] * v.l[k] + v.r[k] * v.r[k]) as f64;
        }
        let g = (loud / power.sqrt()) as f32;
        for k in 0..v.count {
            v.l[k] *= g;
            v.r[k] *= g;
        }
        while v.count % 4 != 0 && v.count < K_PARTIALS {
            let k = v.count;
            v.count += 1;
            v.re[k] = 0.0;
            v.im[k] = 0.0;
            v.c[k] = 0.0;
            v.s[k] = 0.0;
            v.l[k] = 0.0;
            v.r[k] = 0.0;
        }
        v.rise = (K_BLOCK as f64 / (attack * sr)) as f32;
        v.release = (-6.9 * K_BLOCK as f64 / (release * sr)).exp() as f32;
    }

    fn render_voice(v: &mut Voice, sr: f32, pedal: bool, out: &mut StereoBlock, n: usize) {
        let from = v.level;
        let release_now = v.dying || (!v.held && !pedal);
        let share = n as f32 / K_BLOCK as f32;
        let to = if release_now {
            from * if n == K_BLOCK {
                v.release
            } else {
                v.release.powf(share)
            }
        } else {
            (from + v.rise * share).min(1.0)
        };
        let step = (to - from) / n as f32;
        let count = v.count;
        let mut most = 0.0_f32;
        for i in 0..n {
            let mut l = 0.0_f32;
            let mut r = 0.0_f32;
            for k in 0..count {
                let re = v.re[k];
                let im = v.im[k];
                let c = v.c[k];
                let s = v.s[k];
                let a = re * c - im * s;
                let b = re * s + im * c;
                v.re[k] = a;
                v.im[k] = b;
                l += b * v.l[k];
                r += b * v.r[k];
            }
            if v.knock > 1e-5 {
                v.seed ^= v.seed << 13;
                v.seed ^= v.seed >> 17;
                v.seed ^= v.seed << 5;
                let noise = (v.seed as i32) as f32 * 4.6566e-10 * v.knock;
                v.knock_low += (noise - v.knock_low) * v.knock_tone;
                v.knock *= v.knock_fall;
                l += v.knock_low;
                r += v.knock_low;
            }
            let g = from + step * (i + 1) as f32;
            out.l[i] += l * g;
            out.r[i] += r * g;
            most = most.max(l.abs().max(r.abs()) * g);
        }
        v.level = to;
        if v.sound == PianoSound::Organ || v.sound == PianoSound::Synth {
            for k in 0..count {
                let fix = 1.5 - 0.5 * (v.re[k] * v.re[k] + v.im[k] * v.im[k]);
                v.re[k] *= fix;
                v.im[k] *= fix;
            }
        }
        v.recent = most.max(v.recent * (-(n as f32) / (0.045 * sr)).exp());
        if (release_now || v.level >= 1.0) && v.recent < 1e-5 {
            v.on = false;
        }
    }
}
