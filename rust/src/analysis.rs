use std::fs::{self, File};
use std::io::{Read, Write};
use std::sync::atomic::{AtomicBool, AtomicU8, AtomicUsize, Ordering};
use std::sync::Arc;

use crate::dsp::common::{clamp_f32, clamp_f64, clamp_i32, clamp_i64, wrap_centered, PI_D};
use crate::dsp::fft::RealFft;
use crate::dsp::filters::Biquad;
use crate::engine::beat_grid::{Anchor, BeatGrid};

const K_TWO_PI: f64 = 2.0 * PI_D;
const K_SPAN: usize = 70;
const K_WIN: usize = 512;
const K_HOP: usize = 64;

pub const K_SURE_ENOUGH: f32 = 0.99;
pub const K_WAVE_RATE: i32 = 150;

#[repr(u8)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SectionKind {
    Intro = 0,
    Verse = 1,
    Build = 2,
    Drop = 3,
    Break = 4,
    Outro = 5,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Section {
    pub beat: f64,
    pub kind: u8,
    pub energy: u8,
}

#[derive(Clone, Debug)]
pub struct Analysis {
    pub sample_rate: i32,
    pub frames: i64,
    pub bpm: f64,
    pub steady: bool,
    pub beat_confidence: f32,
    pub anchors: Vec<Anchor>,
    pub key: i32,
    pub key_confidence: f32,
    pub lufs: f32,
    pub peak: f32,
    pub first_sound: i64,
    pub last_sound: i64,
    pub onsets: Vec<i32>,
    pub sections: Vec<Section>,
    pub wave: Vec<u8>,
}

impl Default for Analysis {
    fn default() -> Self {
        Self {
            sample_rate: 0,
            frames: 0,
            bpm: 0.0,
            steady: true,
            beat_confidence: 0.0,
            anchors: Vec::new(),
            key: -1,
            key_confidence: 0.0,
            lufs: -70.0,
            peak: 0.0,
            first_sound: 0,
            last_sound: 0,
            onsets: Vec::new(),
            sections: Vec::new(),
            wave: Vec::new(),
        }
    }
}

const K_MAGIC: u32 = 0x3152_4353; // "SCR1"
const K_VERSION: u32 = 4;

fn put_u8(w: &mut impl Write, v: u8) -> std::io::Result<()> {
    w.write_all(&[v])
}
fn put_u32(w: &mut impl Write, v: u32) -> std::io::Result<()> {
    w.write_all(&v.to_le_bytes())
}
fn put_i32(w: &mut impl Write, v: i32) -> std::io::Result<()> {
    w.write_all(&v.to_le_bytes())
}
fn put_i64(w: &mut impl Write, v: i64) -> std::io::Result<()> {
    w.write_all(&v.to_le_bytes())
}
fn put_f32(w: &mut impl Write, v: f32) -> std::io::Result<()> {
    w.write_all(&v.to_le_bytes())
}
fn put_f64(w: &mut impl Write, v: f64) -> std::io::Result<()> {
    w.write_all(&v.to_le_bytes())
}

fn get_u8(r: &mut impl Read) -> std::io::Result<u8> {
    let mut b = [0u8; 1];
    r.read_exact(&mut b)?;
    Ok(b[0])
}
fn get_u32(r: &mut impl Read) -> std::io::Result<u32> {
    let mut b = [0u8; 4];
    r.read_exact(&mut b)?;
    Ok(u32::from_le_bytes(b))
}
fn get_i32(r: &mut impl Read) -> std::io::Result<i32> {
    let mut b = [0u8; 4];
    r.read_exact(&mut b)?;
    Ok(i32::from_le_bytes(b))
}
fn get_i64(r: &mut impl Read) -> std::io::Result<i64> {
    let mut b = [0u8; 8];
    r.read_exact(&mut b)?;
    Ok(i64::from_le_bytes(b))
}
fn get_f32(r: &mut impl Read) -> std::io::Result<f32> {
    let mut b = [0u8; 4];
    r.read_exact(&mut b)?;
    Ok(f32::from_le_bytes(b))
}
fn get_f64(r: &mut impl Read) -> std::io::Result<f64> {
    let mut b = [0u8; 8];
    r.read_exact(&mut b)?;
    Ok(f64::from_le_bytes(b))
}

impl Analysis {
    pub fn save(&self, path: &str) -> bool {
        let tmp = format!("{path}.tmp");
        let ok = (|| -> std::io::Result<()> {
            let file = File::create(&tmp)?;
            let mut w = std::io::BufWriter::new(file);
            put_u32(&mut w, K_MAGIC)?;
            put_u32(&mut w, K_VERSION)?;
            put_i32(&mut w, self.sample_rate)?;
            put_i64(&mut w, self.frames)?;
            put_f64(&mut w, self.bpm)?;
            put_u8(&mut w, if self.steady { 1 } else { 0 })?;
            put_f32(&mut w, self.beat_confidence)?;
            put_i32(&mut w, self.key)?;
            put_f32(&mut w, self.key_confidence)?;
            put_f32(&mut w, self.lufs)?;
            put_f32(&mut w, self.peak)?;
            put_i64(&mut w, self.first_sound)?;
            put_i64(&mut w, self.last_sound)?;

            put_u32(&mut w, self.anchors.len() as u32)?;
            for k in &self.anchors {
                put_f64(&mut w, k.frame)?;
                put_f64(&mut w, k.beat)?;
                put_f64(&mut w, k.frames_per_beat)?;
            }

            put_u32(&mut w, self.onsets.len() as u32)?;
            for &o in &self.onsets {
                put_i32(&mut w, o)?;
            }

            put_u32(&mut w, self.sections.len() as u32)?;
            for s in &self.sections {
                put_f64(&mut w, s.beat)?;
                put_u8(&mut w, s.kind)?;
                put_u8(&mut w, s.energy)?;
            }

            put_u32(&mut w, self.wave.len() as u32)?;
            w.write_all(&self.wave)?;
            w.flush()?;
            Ok(())
        })();

        if ok.is_ok() && fs::rename(&tmp, path).is_ok() {
            true
        } else {
            let _ = fs::remove_file(&tmp);
            false
        }
    }

    pub fn load(path: &str) -> Option<Arc<Self>> {
        let file = File::open(path).ok()?;
        let mut r = std::io::BufReader::new(file);
        let magic = get_u32(&mut r).ok()?;
        if magic != K_MAGIC {
            return None;
        }
        let version = get_u32(&mut r).ok()?;
        if version != K_VERSION && version != 3 && version != 2 {
            return None;
        }
        let sample_rate = get_i32(&mut r).ok()?;
        let frames = get_i64(&mut r).ok()?;
        let bpm = get_f64(&mut r).ok()?;
        let st = get_u8(&mut r).ok()?;
        let mut beat_confidence = get_f32(&mut r).ok()?;
        let key = get_i32(&mut r).ok()?;
        let key_confidence = get_f32(&mut r).ok()?;
        let lufs = get_f32(&mut r).ok()?;
        let peak = get_f32(&mut r).ok()?;
        let first_sound = get_i64(&mut r).ok()?;
        let last_sound = get_i64(&mut r).ok()?;

        let n_anchors = get_u32(&mut r).ok()?;
        if n_anchors > (1u32 << 20) {
            return None;
        }
        let mut anchors = Vec::with_capacity(n_anchors as usize);
        for _ in 0..n_anchors {
            anchors.push(Anchor {
                frame: get_f64(&mut r).ok()?,
                beat: get_f64(&mut r).ok()?,
                frames_per_beat: get_f64(&mut r).ok()?,
            });
        }

        let n_onsets = get_u32(&mut r).ok()?;
        if n_onsets > (1u32 << 24) {
            return None;
        }
        let mut onsets = Vec::with_capacity(n_onsets as usize);
        for _ in 0..n_onsets {
            onsets.push(get_i32(&mut r).ok()?);
        }

        let n_sections = get_u32(&mut r).ok()?;
        if n_sections > (1u32 << 16) {
            return None;
        }
        let mut sections = Vec::with_capacity(n_sections as usize);
        if version < 4 {
            // Prior versions wrote the padded C struct `Section { double beat; uint8_t kind; uint8_t energy; }` (16 bytes).
            let mut pad = [0u8; 6];
            for _ in 0..n_sections {
                let beat = get_f64(&mut r).ok()?;
                let kind = get_u8(&mut r).ok()?;
                let energy = get_u8(&mut r).ok()?;
                r.read_exact(&mut pad).ok()?;
                sections.push(Section { beat, kind, energy });
            }
        } else {
            for _ in 0..n_sections {
                sections.push(Section {
                    beat: get_f64(&mut r).ok()?,
                    kind: get_u8(&mut r).ok()?,
                    energy: get_u8(&mut r).ok()?,
                });
            }
        }

        let n_wave = get_u32(&mut r).ok()?;
        if n_wave > (1u32 << 28) {
            return None;
        }
        let mut wave = vec![0u8; n_wave as usize];
        r.read_exact(&mut wave).ok()?;

        if !(4000..=384_000).contains(&sample_rate) || frames < 0 || !bpm.is_finite() {
            return None;
        }
        for i in 0..anchors.len() {
            let k = anchors[i];
            if !k.frame.is_finite()
                || !k.beat.is_finite()
                || !k.frames_per_beat.is_finite()
                || k.frames_per_beat <= 0.0
            {
                return None;
            }
            if i > 0 && (k.frame <= anchors[i - 1].frame || k.beat <= anchors[i - 1].beat) {
                return None;
            }
        }
        for s in &sections {
            if !s.beat.is_finite() || s.kind >= 6 {
                return None;
            }
        }
        if version == 2 {
            beat_confidence = beat_confidence.min(K_SURE_ENOUGH);
        }

        Some(Arc::new(Self {
            sample_rate,
            frames,
            bpm,
            steady: st != 0,
            beat_confidence,
            anchors,
            key,
            key_confidence,
            lufs,
            peak,
            first_sound,
            last_sound,
            onsets,
            sections,
            wave,
        }))
    }
}

fn percentile(mut v: Vec<f32>, p: f64) -> f32 {
    if v.is_empty() {
        return 0.0;
    }
    let k = ((p * v.len() as f64) as usize).min(v.len() - 1);
    v.select_nth_unstable_by(k, |a, b| a.total_cmp(b));
    v[k]
}

fn emphasise(x: &mut [f32], radius: usize) {
    let n = x.len();
    if n == 0 {
        return;
    }
    let mut cum = vec![0.0_f64; n + 1];
    for i in 0..n {
        cum[i + 1] = cum[i] + x[i] as f64;
    }
    let mut total = 0.0_f64;
    for i in 0..n {
        let a = i.saturating_sub(radius);
        let b = (i + radius + 1).min(n);
        let m = ((cum[b] - cum[a]) / (b - a) as f64) as f32;
        x[i] = (x[i] - m).max(0.0);
        total += x[i] as f64;
    }
    let k = (n as f64 / total.max(1e-9)) as f32;
    for v in x.iter_mut() {
        *v *= k;
    }
}

#[derive(Clone, Copy, Default)]
struct Cpx {
    re: f64,
    im: f64,
}

impl Cpx {
    #[inline]
    fn mag(self) -> f64 {
        self.re.hypot(self.im)
    }
    #[inline]
    fn phase(self) -> f64 {
        self.im.atan2(self.re)
    }
}

fn dtft(x: &[f32], from: i32, to: i32, f: f64) -> Cpx {
    let from = from.max(0) as usize;
    let to = to.max(0).min(x.len() as i32) as usize;
    let mut s = Cpx::default();
    let mut c = (-K_TWO_PI * f * from as f64).cos();
    let mut d = (-K_TWO_PI * f * from as f64).sin();
    let cr = (-K_TWO_PI * f).cos();
    let ci = (-K_TWO_PI * f).sin();
    for i in from..to {
        let xi = x[i] as f64;
        s.re += xi * c;
        s.im += xi * d;
        let nc = c * cr - d * ci;
        d = c * ci + d * cr;
        c = nc;
        if (i & 1023) == 0 {
            let k = 1.0 / c.hypot(d);
            c *= k;
            d *= k;
        }
    }
    s
}

type Attack = [f64; K_SPAN * 2 + 1];

struct Tempo {
    hz: f64,
    phase: f64,
    steady: bool,
    confidence: f32,
    beats: Vec<f64>,
}

/// Fed while the track decodes; `finish()` runs once all audio has arrived.
/// The waveform buffer never reallocates so readers can copy columns concurrently.
pub struct Analyzer {
    sr: i32,
    bpm_low: f32,
    bpm_high: f32,
    frames: i64,

    low: Biquad,
    high_hp: Biquad,
    mid_hp: Biquad,
    mid_lp: Biquad,
    wave: Box<[AtomicU8]>,
    wave_count: AtomicUsize,
    col_acc: f64,
    col_len: f64,
    col_low: f32,
    col_mid: f32,
    col_high: f32,
    low_hold: f32,
    mid_hold: f32,
    low_fall: f32,
    mid_fall: f32,

    k_shelf: Biquad,
    k_high: Biquad,
    loud_acc: f64,
    loud_count: usize,
    loud_hop: usize,
    loud: Vec<f32>,
    peak: f32,

    dec: usize,
    fd: f64,
    fir: Vec<f32>,
    fir_buf: Vec<f32>,
    fir_pos: usize,
    dec_phase: usize,
    mono: Vec<f32>,

    env_hop: usize,
    env_count: usize,
    env_full: f32,
    env_low: f32,
    env_f: Vec<f32>,
    env_l: Vec<f32>,

    fr: f64,
    odf: Vec<f32>,
    odf_low: Vec<f32>,
    odf_mid: Vec<f32>,
    odf_high: Vec<f32>,
}

impl Analyzer {
    pub fn new(sample_rate: i32, estimated_frames: i64, bpm_low: f32, bpm_high: f32) -> Self {
        let sr_f = sample_rate as f64;
        let col_len = sr_f / K_WAVE_RATE as f64;
        let mut low = Biquad::default();
        let mut mid_hp = Biquad::default();
        let mut mid_lp = Biquad::default();
        let mut high_hp = Biquad::default();
        low.lowpass(180.0, 0.707, sr_f);
        mid_hp.highpass(180.0, 0.707, sr_f);
        mid_lp.lowpass(2400.0, 0.707, sr_f);
        high_hp.highpass(2400.0, 0.707, sr_f);

        let low_fall = (-1.0 / (0.045 * sample_rate as f32)).exp();
        let mid_fall = (-1.0 / (0.006 * sample_rate as f32)).exp();
        let safe_frames = clamp_i64(estimated_frames, 0, sample_rate as i64 * 60 * 60 * 12);
        let max_wave_cap = (usize::MAX / 16) as i64;
        let cap = ((safe_frames as f64 / col_len * 1.1) as i64 + K_WAVE_RATE as i64 * 60)
            .min(max_wave_cap) as usize;
        let wave = (0..cap * 3)
            .map(|_| AtomicU8::new(0))
            .collect::<Vec<_>>()
            .into_boxed_slice();

        let mut k_shelf = Biquad::default();
        let mut k_high = Biquad::default();
        k_shelf.highshelf(1681.97, 4.0, 0.7071, sr_f);
        k_high.highpass(38.13, 0.5003, sr_f);
        let loud_hop = (sample_rate / 10).max(1) as usize;

        let dec = ((sr_f / 11_025.0).round() as usize).max(1);
        let fd = sr_f / dec as f64;
        let taps = dec * 12 + 1;
        let mut fir = vec![0.0_f32; taps];
        let mut sum = 0.0_f64;
        let half = (taps - 1) as f64 * 0.5;
        let fc = 0.44 / dec as f64;
        for i in 0..taps {
            let x = i as f64 - half;
            let s = if x.abs() < 1e-9 {
                2.0 * fc
            } else {
                (K_TWO_PI * fc * x).sin() / (PI_D * x)
            };
            let t = i as f64 / (taps - 1) as f64;
            let w = 0.42 - 0.5 * (K_TWO_PI * t).cos() + 0.08 * (4.0 * PI_D * t).cos();
            fir[i] = (s * w) as f32;
            sum += s * w;
        }
        for c in &mut fir {
            *c = (*c as f64 / sum) as f32;
        }
        let fir_buf = vec![0.0_f32; taps * 2];

        let max_reserve = if std::mem::size_of::<usize>() == 8 {
            1usize << 27
        } else {
            1usize << 23
        };
        let mono_cap = ((safe_frames as usize) / dec + 4096).min(max_reserve);
        let env_hop = ((sr_f * 0.001).round() as usize).max(1);
        let env_cap = ((safe_frames as usize) / env_hop + 4096).min(max_reserve);

        Self {
            sr: sample_rate,
            bpm_low,
            bpm_high,
            frames: 0,
            low,
            high_hp,
            mid_hp,
            mid_lp,
            wave,
            wave_count: AtomicUsize::new(0),
            col_acc: 0.0,
            col_len,
            col_low: 0.0,
            col_mid: 0.0,
            col_high: 0.0,
            low_hold: 0.0,
            mid_hold: 0.0,
            low_fall,
            mid_fall,
            k_shelf,
            k_high,
            loud_acc: 0.0,
            loud_count: 0,
            loud_hop,
            loud: Vec::new(),
            peak: 0.0,
            dec,
            fd,
            fir,
            fir_buf,
            fir_pos: 0,
            dec_phase: 0,
            mono: Vec::with_capacity(mono_cap),
            env_hop,
            env_count: 0,
            env_full: 0.0,
            env_low: 0.0,
            env_f: Vec::with_capacity(env_cap),
            env_l: Vec::with_capacity(env_cap),
            fr: 0.0,
            odf: Vec::new(),
            odf_low: Vec::new(),
            odf_mid: Vec::new(),
            odf_high: Vec::new(),
        }
    }

    #[inline]
    pub fn wave_columns(&self) -> usize {
        self.wave_count.load(Ordering::Acquire)
    }

    /// Safely copies up to `dst.len() / 3` completed waveform columns starting at `from`.
    pub fn copy_wave(&self, from: usize, dst: &mut [u8]) -> usize {
        let have = self.wave_columns();
        let max_cols = dst.len() / 3;
        let n = have.saturating_sub(from).min(max_cols);
        if n > 0 {
            let src_start = from * 3;
            for i in 0..(n * 3) {
                dst[i] = self.wave[src_start + i].load(Ordering::Relaxed);
            }
        }
        n
    }

    fn close_column(&mut self) {
        let c = self.wave_count.load(Ordering::Relaxed);
        if (c + 1) * 3 <= self.wave.len() {
            let q = |v: f32| (255.0 * clamp_f32(v, 0.0, 1.0).sqrt()).round() as u8;
            self.wave[c * 3].store(q(self.col_low), Ordering::Relaxed);
            self.wave[c * 3 + 1].store(q(self.col_mid), Ordering::Relaxed);
            self.wave[c * 3 + 2].store(q(self.col_high), Ordering::Relaxed);
            self.wave_count.store(c + 1, Ordering::Release);
        }
        self.col_low = 0.0;
        self.col_mid = 0.0;
        self.col_high = 0.0;
    }

    pub fn feed(&mut self, x: &[f32], n: usize) {
        let taps = self.fir.len();
        for i in 0..n {
            let l = if x[2 * i].is_finite() { x[2 * i] } else { 0.0 };
            let r = if x[2 * i + 1].is_finite() {
                x[2 * i + 1]
            } else {
                0.0
            };
            let m = 0.5 * (l + r);
            self.peak = self.peak.max(l.abs().max(r.abs()));

            let lo = self.low.tick_l(m);
            let mi = self.mid_lp.tick_l(self.mid_hp.tick_l(m));
            let hi = self.high_hp.tick_l(m);
            self.low_hold = lo.abs().max(self.low_hold * self.low_fall);
            self.mid_hold = mi.abs().max(self.mid_hold * self.mid_fall);
            self.col_low = self.col_low.max(self.low_hold);
            self.col_mid = self.col_mid.max(self.mid_hold);
            self.col_high = self.col_high.max(hi.abs());
            self.col_acc += 1.0;
            if self.col_acc >= self.col_len {
                self.col_acc -= self.col_len;
                self.close_column();
            }

            let kl = self.k_high.tick_l(self.k_shelf.tick_l(l));
            let kr = self.k_high.tick_r(self.k_shelf.tick_r(r));
            self.loud_acc += (kl as f64) * (kl as f64) + (kr as f64) * (kr as f64);
            self.loud_count += 1;
            if self.loud_count >= self.loud_hop {
                self.loud
                    .push((self.loud_acc / self.loud_hop as f64) as f32);
                self.loud_acc = 0.0;
                self.loud_count = 0;
            }

            self.env_full = self.env_full.max(m.abs());
            self.env_low = self.env_low.max(lo.abs());
            self.env_count += 1;
            if self.env_count >= self.env_hop {
                self.env_f.push(self.env_full);
                self.env_l.push(self.env_low);
                self.env_full = 0.0;
                self.env_low = 0.0;
                self.env_count = 0;
            }

            self.fir_buf[self.fir_pos] = m;
            self.fir_buf[self.fir_pos + taps] = m;
            self.fir_pos += 1;
            if self.fir_pos >= taps {
                self.fir_pos = 0;
            }
            self.dec_phase += 1;
            if self.dec_phase >= self.dec {
                self.dec_phase = 0;
                let mut s = 0.0_f32;
                let base = self.fir_pos;
                for k in 0..taps {
                    s += self.fir_buf[base + k] * self.fir[k];
                }
                self.mono.push(s);
            }
        }
        self.frames += n as i64;
    }

    fn onset_function(&mut self) {
        self.fr = self.fd / K_HOP as f64;
        let n = self.mono.len();
        if n < K_WIN * 2 {
            return;
        }
        let mut fft = RealFft::new(K_WIN);
        let bins = fft.bins();
        let mut win = vec![0.0_f32; K_WIN];
        let mut buf = vec![0.0_f32; K_WIN];
        let mut re = vec![0.0_f32; bins];
        let mut im = vec![0.0_f32; bins];
        for i in 0..K_WIN {
            win[i] = (0.5 - 0.5 * (K_TWO_PI * i as f64 / K_WIN as f64).cos()) as f32;
        }

        const K_BANDS: usize = 22;
        let mut edge = [0usize; K_BANDS + 1];
        for b in 0..=K_BANDS {
            let hz = 30.0 * ((self.fd * 0.47).min(5200.0) / 30.0).powf(b as f64 / K_BANDS as f64);
            edge[b] = clamp_i32(
                (hz * K_WIN as f64 / self.fd).round() as i32,
                1,
                (bins - 1) as i32,
            ) as usize;
        }
        for b in 1..=K_BANDS {
            edge[b] = edge[b].max(edge[b - 1] + 1);
        }
        let mut low_end = 0usize;
        let mut mid_end = 0usize;
        for b in 0..K_BANDS {
            let centre = (edge[b] + edge[b + 1]) as f64 * 0.5 * self.fd / K_WIN as f64;
            if centre < 170.0 {
                low_end = b + 1;
            }
            if centre < 1800.0 {
                mid_end = b + 1;
            }
        }

        let count = (n - K_WIN) / K_HOP;
        self.odf_low = vec![0.0; count];
        self.odf_mid = vec![0.0; count];
        self.odf_high = vec![0.0; count];
        let mut hist = [[0.0_f32; K_BANDS]; 4];
        for t in 0..count {
            let x = &self.mono[t * K_HOP..t * K_HOP + K_WIN];
            for i in 0..K_WIN {
                buf[i] = x[i] * win[i];
            }
            fft.forward(&buf, &mut re, &mut im);
            let cur_idx = t & 3;
            for b in 0..K_BANDS {
                let mut e = 0.0_f32;
                let hi = edge[b + 1].min(bins);
                for k in edge[b]..hi {
                    e += re[k] * re[k] + im[k] * im[k];
                }
                let span = hi.saturating_sub(edge[b]).max(1) as f32;
                hist[cur_idx][b] = (1.0 + 30.0 * (e / span).sqrt()).ln();
            }
            if t < 3 {
                continue;
            }
            let cur = hist[cur_idx];
            let old = hist[(t - 3) & 3];
            let mut s = [0.0_f32; 3];
            for b in 0..K_BANDS {
                let mut r_val = old[b];
                if b > 0 {
                    r_val = r_val.max(old[b - 1] * 0.95);
                }
                if b + 1 < K_BANDS {
                    r_val = r_val.max(old[b + 1] * 0.95);
                }
                let d = cur[b] - r_val;
                if d > 0.0 {
                    let slot = if b < low_end {
                        0
                    } else if b < mid_end {
                        1
                    } else {
                        2
                    };
                    s[slot] += d;
                }
            }
            self.odf_low[t] = s[0] / low_end.max(1) as f32;
            self.odf_mid[t] = s[1] / mid_end.saturating_sub(low_end).max(1) as f32;
            self.odf_high[t] = s[2] / K_BANDS.saturating_sub(mid_end).max(1) as f32;
        }
        let radius = (0.35 * self.fr) as usize;
        emphasise(&mut self.odf_low, radius);
        emphasise(&mut self.odf_mid, radius);
        emphasise(&mut self.odf_high, radius);
        self.odf = (0..count)
            .map(|t| {
                1.6 * self.odf_low[t].min(14.0)
                    + 1.0 * self.odf_mid[t].min(14.0)
                    + 0.5 * self.odf_high[t].min(14.0)
            })
            .collect();
    }

    fn find_tempo(&self) -> Tempo {
        let mut out = Tempo {
            hz: 0.0,
            phase: 0.0,
            steady: true,
            confidence: 0.0,
            beats: Vec::new(),
        };
        let n = self.odf.len();
        if (n as f64) < self.fr * 6.0 {
            return out;
        }

        let mut size = 1usize;
        while size < n * 2 {
            size <<= 1;
        }
        size = size.min(1 << 19);
        let used = n.min(size / 2);
        let mut fft = RealFft::new(size);
        let mut pad = vec![0.0_f32; size];
        let mut re = vec![0.0_f32; fft.bins()];
        let mut im = vec![0.0_f32; fft.bins()];
        let mean = self.odf[..used].iter().map(|&v| v as f64).sum::<f64>() / used as f64;
        for i in 0..used {
            pad[i] = (self.odf[i] as f64 - mean) as f32;
        }
        fft.forward(&pad, &mut re, &mut im);
        let mut pw = vec![0.0_f32; size];
        for k in 0..=size / 2 {
            let p = re[k] * re[k] + im[k] * im[k];
            pw[k] = p;
            if k > 0 && k < size / 2 {
                pw[size - k] = p;
            }
        }
        fft.forward(&pw, &mut re, &mut im);
        let max_lag = (size / 2).min((self.fr * 18.0) as usize);
        let mut ac = vec![0.0_f32; max_lag + 2];
        let zero = re[0].max(1e-9);
        for k in 0..=max_lag {
            ac[k] = re[k] / zero * used as f32 / (used / 4).max(used.saturating_sub(k)) as f32;
        }
        let at = |lag: f64| -> f32 {
            if lag >= max_lag as f64 || lag < 0.0 {
                return 0.0;
            }
            let i = lag as usize;
            let f = (lag - i as f64) as f32;
            ac[i] + (ac[i + 1] - ac[i]) * f
        };

        let ranged = self.bpm_low > 0.0 && self.bpm_high > self.bpm_low;
        let mut best_bpm = 0.0_f64;
        let mut best_score = -1e9_f64;
        let mut bpm = 55.0_f64;
        while bpm <= 215.0 {
            let lag = 60.0 * self.fr / bpm;
            let mut s = 0.75 * at(lag) as f64
                + 0.8 * at(2.0 * lag) as f64
                + 1.0 * at(4.0 * lag) as f64
                + 0.6 * at(8.0 * lag) as f64
                + 0.4 * at(16.0 * lag) as f64;
            let half = at(0.5 * lag);
            s += 0.35 * at(3.0 * lag) as f64 + 0.3 * half as f64;
            if half < 0.0 {
                s *= 0.72;
            }
            let prior = if ranged {
                if bpm >= self.bpm_low as f64 && bpm < self.bpm_high as f64 {
                    1.0
                } else {
                    0.05
                }
            } else {
                let d = (bpm / 122.0).log2() / 0.55;
                (-0.5 * d * d).exp()
            };
            s *= prior;
            if s > best_score {
                best_score = s;
                best_bpm = bpm;
            }
            bpm += 0.2;
        }
        if best_bpm <= 0.0 {
            return out;
        }
        if !ranged && best_bpm > 76.0 && best_bpm < 100.0 && self.runs_double(best_bpm / 60.0) {
            best_bpm *= 2.0;
        }

        let mut f = best_bpm / 60.0;
        let total = n as f64 / self.fr;
        let strength = |hz: f64| -> f64 {
            dtft(&self.odf, 0, n as i32, hz / self.fr).mag()
                + 0.6 * dtft(&self.odf, 0, n as i32, 2.0 * hz / self.fr).mag()
                + 0.3 * dtft(&self.odf, 0, n as i32, 4.0 * hz / self.fr).mag()
        };
        {
            let span = f * 0.006;
            let step = (0.30 / total).max(span / 40.0);
            let mut top = -1.0_f64;
            let mut where_hz = f;
            let mut hz = f - span;
            while hz <= f + span {
                let s = strength(hz);
                if s > top {
                    top = s;
                    where_hz = hz;
                }
                hz += step;
            }
            let a = strength(where_hz - step);
            let c = strength(where_hz + step);
            let den = a - 2.0 * top + c;
            f = where_hz
                + if den.abs() > 1e-9 {
                    clamp_f64(0.5 * (a - c) / den, -1.0, 1.0) * step
                } else {
                    0.0
                };
        }

        let seg = (16.0 * self.fr) as usize;
        let hop = (6.0 * self.fr) as usize;
        let mut tm = Vec::new();
        let mut ph = Vec::new();
        let mut wt = Vec::new();
        let mut s = 0usize;
        while s + seg / 2 < n {
            let c = dtft(&self.odf, s as i32, (s + seg) as i32, f / self.fr);
            tm.push((s as f64 + seg.min(n - s) as f64 * 0.5) / self.fr);
            ph.push(c.phase() / K_TWO_PI);
            wt.push(c.mag());
            s += hop.max(1);
        }
        let w_max = wt.iter().copied().fold(0.0_f64, f64::max);
        for v in &mut wt {
            if *v < 0.25 * w_max {
                *v = 0.0;
            }
        }
        let mut sum = Cpx::default();
        for i in 0..tm.len() {
            sum.re += wt[i] * (K_TWO_PI * ph[i]).cos();
            sum.im += wt[i] * (K_TWO_PI * ph[i]).sin();
        }
        let mut inter = sum.phase() / K_TWO_PI;
        let mut slope = 0.0_f64;
        for pass in 0..7 {
            if tm.len() < 3 {
                break;
            }
            let gate = if pass < 3 { 0.25 } else { 0.12 };
            let (mut sw, mut sx, mut sy, mut sxx, mut sxy) = (0.0, 0.0, 0.0, 0.0, 0.0);
            for i in 0..tm.len() {
                let e = wrap_centered(ph[i] - inter - slope * tm[i], 1.0);
                let w = if e.abs() < gate { wt[i] * wt[i] } else { 0.0 };
                sw += w;
                sx += w * tm[i];
                sy += w * e;
                sxx += w * tm[i] * tm[i];
                sxy += w * tm[i] * e;
            }
            let den = sw * sxx - sx * sx;
            if sw <= 0.0 || den.abs() < 1e-12 {
                break;
            }
            let d = (sw * sxy - sx * sy) / den;
            slope += d;
            inter += (sy - d * sx) / sw;
        }
        let mut straight = 0.0_f64;
        let mut all = 0.0_f64;
        for i in 0..tm.len() {
            let e = wrap_centered(ph[i] - inter - slope * tm[i], 1.0).abs();
            all += wt[i];
            if e < 0.10 || e > 0.42 {
                straight += wt[i];
            }
        }
        out.steady = tm.len() < 3 || straight > 0.78 * all;
        if out.steady {
            f += slope;
        }
        out.confidence = clamp_f32((best_score / 2.5) as f32, 0.0, K_SURE_ENOUGH);

        if out.steady {
            let mut bpm = f * 60.0;
            for grid in [1.0_f64, 2.0] {
                let r = (bpm * grid).round() / grid;
                if (r - bpm).abs() / 60.0 * total * 0.5 < 0.018 && (r - bpm).abs() < 0.07 {
                    bpm = r;
                    break;
                }
            }
            f = bpm / 60.0;
            let c = dtft(&self.odf, 0, n as i32, f / self.fr);
            let cycles = -c.phase() / K_TWO_PI;
            out.hz = f;
            out.phase = cycles / f + (K_WIN as f64 * 0.5) / self.fd;
            let middle = out.phase + ((total * 0.5 - out.phase) * f).round() / f;
            let mut period = self.straighten(1.0 / f, out.phase);
            let fine = 60.0 / period;
            let round = (fine * 2.0).round() / 2.0;
            if (round / fine - 1.0).abs() * total < 0.002 {
                period = 60.0 / round;
            }
            out.hz = 1.0 / period;
            out.phase = self.refine_phase(period, middle);
        } else {
            out.hz = f;
            out.beats = self.track_beats(f);
            if out.beats.len() < 8 {
                out.steady = true;
                out.phase = self.refine_phase(1.0 / f, (K_WIN as f64 * 0.5) / self.fd);
                out.beats.clear();
            }
        }
        out
    }

    fn runs_double(&self, hz: f64) -> bool {
        let n = self.odf_low.len() as i32;
        let low = dtft(&self.odf_low, 0, n, hz / self.fr);
        let mid = dtft(&self.odf_mid, 0, n, hz / self.fr);
        let low2 = dtft(&self.odf_low, 0, n, 2.0 * hz / self.fr);
        if low.mag() < 0.25 * low2.mag() {
            return true;
        }
        let corr = |lag: f64| -> f64 {
            let l = lag.round() as usize;
            let n_u = self.odf_mid.len();
            if l >= n_u {
                return 0.0;
            }
            let count = n_u - l;
            let m = self.odf_mid[..count]
                .iter()
                .map(|&v| v.min(14.0) as f64)
                .sum::<f64>()
                / count.max(1) as f64;
            let mut xy = 0.0_f64;
            let mut xx = 0.0_f64;
            for i in 0..count {
                let a = self.odf_mid[i].min(14.0) as f64 - m;
                let b = self.odf_mid[i + l].min(14.0) as f64 - m;
                xy += a * b;
                xx += a * a;
            }
            xy / xx.max(1e-9)
        };
        let one = corr(self.fr / hz);
        let two = corr(2.0 * self.fr / hz);
        (low.phase() - mid.phase()).cos() < -0.2 && one > 0.6 * two
    }

    fn track_beats(&self, hz: f64) -> Vec<f64> {
        let n = self.odf.len();
        let period = self.fr / hz;
        let mut score = vec![0.0_f32; n];
        let mut prev = vec![-1_i32; n];
        let lo = (period * 0.55) as usize;
        let hi = (period * 1.8) as usize;
        let dev = percentile(self.odf.clone(), 0.9) + 1e-6;
        let mut penalty = vec![0.0_f32; hi + 1];
        for d in lo.max(1)..=hi {
            let l = (d as f64 / period).ln() as f32;
            penalty[d] = -320.0 * l * l * 0.5;
        }
        for t in 0..n {
            let mut best = 0.0_f32;
            let mut arg = -1_i32;
            let d_hi = hi.min(t);
            for d in lo.max(1)..=d_hi {
                let s = score[t - d] + penalty[d];
                if s > best {
                    best = s;
                    arg = (t - d) as i32;
                }
            }
            score[t] = (self.odf[t] / dev).min(4.0) + best;
            prev[t] = arg;
        }
        let mut t = (n - 1) as i32;
        let mut top = -1.0_f32;
        for i in n.saturating_sub((period * 1.5) as usize)..n {
            if score[i] > top {
                top = score[i];
                t = i as i32;
            }
        }
        let mut beats = Vec::new();
        while t >= 0 {
            beats.push(t as f64 / self.fr + (K_WIN as f64 * 0.5) / self.fd);
            t = prev[t as usize];
        }
        beats.reverse();
        beats
    }

    fn fold(&self, period: f64, phase: f64, from: f64, to: f64, prof: &mut Attack) {
        let hop_sec = self.env_hop as f64 / self.sr as f64;
        let n = self.env_f.len() as i32;
        prof.fill(0.0);
        let mut beat = ((from - phase) / period).ceil().max(0.0);
        loop {
            let t = phase + beat * period;
            if t >= to {
                break;
            }
            let c = (t / hop_sec).floor() as i32;
            if c - K_SPAN as i32 - 4 >= 0 && c + K_SPAN as i32 <= n {
                let part = t / hop_sec - c as f64;
                for j in (-(K_SPAN as i32) + 1)..=(K_SPAN as i32) {
                    let i = (c + j) as usize;
                    let full =
                        ((self.env_f[i] as f64 + 0.004) / (self.env_f[i - 3] as f64 + 0.004)).ln();
                    let low =
                        ((self.env_l[i] as f64 + 0.004) / (self.env_l[i - 4] as f64 + 0.004)).ln();
                    let v = clamp_f64(full, 0.0, 1.5) + clamp_f64(low, 0.0, 1.5);
                    let idx = (j + K_SPAN as i32) as usize;
                    prof[idx] += v * (1.0 - part);
                    prof[idx - 1] += v * part;
                }
            }
            beat += 1.0;
        }
    }

    fn straighten(&self, mut period: f64, mut phase: f64) -> f64 {
        let hop_sec = self.env_hop as f64 / self.sr as f64;
        let total = self.env_f.len() as f64 * hop_sec;
        let parts = clamp_i32((total / 8.0) as i32, 4, 48) as usize;
        let mut part = vec![[0.0_f64; K_SPAN * 2 + 1]; parts];
        let mut where_pos = vec![0.0_f64; parts];
        let middle = phase + ((total * 0.5 - phase) / period).round() * period;

        let mut sum = [0.0_f64; K_SPAN * 2 + 1];
        for reach in [80.0_f64, 12.0, 3.0] {
            phase = middle - (middle / period).floor() * period;
            for k in 0..parts {
                self.fold(
                    period,
                    phase,
                    total * k as f64 / parts as f64,
                    total * (k + 1) as f64 / parts as f64,
                    &mut part[k],
                );
                where_pos[k] = total * (k as f64 + 0.5) / parts as f64 - middle;
                let mean = part[k].iter().sum::<f64>() / part[k].len() as f64;
                let mut power = 1e-6_f64;
                for &v in &part[k] {
                    power += (v - mean) * (v - mean);
                }
                let scale = 1.0 / power.sqrt().sqrt();
                for v in &mut part[k] {
                    *v = (*v - mean) * scale;
                }
                for _ in 0..2 {
                    for j in 0..(K_SPAN * 2) {
                        part[k][j] = 0.5 * (part[k][j] + part[k][j + 1]);
                    }
                }
            }

            let pile = |slip: f64, sum: &mut Attack| -> f64 {
                sum.fill(0.0);
                for k in 0..parts {
                    let shift = slip * where_pos[k] / total;
                    let whole = shift.floor();
                    let frac = shift - whole;
                    let s = whole as i32;
                    let j_lo = (-s).max(0);
                    let mut j = j_lo;
                    while j < (K_SPAN * 2) as i32 && j + s + 1 <= (K_SPAN * 2) as i32 {
                        let js = j + s;
                        if js >= 0 {
                            let idx = js as usize;
                            sum[j as usize] +=
                                part[k][idx] * (1.0 - frac) + part[k][idx + 1] * frac;
                        }
                        j += 1;
                    }
                }
                sum.iter().map(|&v| v * v).sum()
            };

            let step = reach / 40.0;
            let mut best = -1.0_f64;
            let mut at = 0.0_f64;
            let mut slip = -reach;
            while slip <= reach + 1e-9 {
                let s = pile(slip, &mut sum);
                if s > best {
                    best = s;
                    at = slip;
                }
                slip += step;
            }
            let a = pile(at - step, &mut sum);
            let c = pile(at + step, &mut sum);
            let den = a - 2.0 * best + c;
            if den.abs() > 1e-12 {
                at += clamp_f64(0.5 * (a - c) / den, -0.5, 0.5) * step;
            }
            if reach > 50.0 {
                let fine = 60.0 / (period * (1.0 + at * hop_sec / total));
                let round = fine.round();
                let slip_r = (60.0 / round / period - 1.0) * total / hop_sec;
                if slip_r.abs() < reach && pile(slip_r, &mut sum) > best * 0.75 {
                    at = slip_r;
                }
            }
            period *= 1.0 + at * hop_sec / total;
        }
        period
    }

    fn refine_phase(&self, period: f64, mut phase: f64) -> f64 {
        let hop_sec = self.env_hop as f64 / self.sr as f64;
        phase -= (phase / period).floor() * period;
        let mut prof = [0.0_f64; K_SPAN * 2 + 1];
        let mut sm = [0.0_f64; K_SPAN * 2 + 1];
        self.fold(period, phase, 0.0, self.env_f.len() as f64 * hop_sec, &mut prof);
        let mut at = 0usize;
        let mut top = -1.0_f64;
        for j in 1..(K_SPAN * 2) {
            sm[j] = 0.25 * prof[j - 1] + 0.5 * prof[j] + 0.25 * prof[j + 1];
        }
        for j in 1..(K_SPAN * 2) {
            let d = (j as f64 - K_SPAN as f64).abs() * hop_sec;
            let s = sm[j] * if d < 0.030 { 1.0 } else { 0.75 };
            if s > top {
                top = s;
                at = j;
            }
        }
        let mut foot = at;
        let line = 0.35 * sm[at];
        while foot > 1 && at - foot < 10 && sm[foot - 1] > line {
            foot -= 1;
        }
        let cross = if sm[foot] > sm[foot - 1] {
            clamp_f64((sm[foot] - line) / (sm[foot] - sm[foot - 1]), 0.0, 1.0)
        } else {
            0.0
        };
        let mut t = phase + (foot as f64 - cross - K_SPAN as f64 + 1.5) * hop_sec;
        t -= (t / period).floor() * period;
        t
    }

    fn find_downbeat(&self, tp: &Tempo) -> usize {
        let mut beats = tp.beats.clone();
        if beats.is_empty() {
            let end = self.odf.len() as f64 / self.fr;
            let mut t = tp.phase;
            while t < end {
                beats.push(t);
                t += 1.0 / tp.hz;
            }
        }
        let n = beats.len();
        if n < 16 {
            return 0;
        }

        let size = 2048usize;
        let mut fft = RealFft::new(size);
        let bins = fft.bins();
        let mut buf = vec![0.0_f32; size];
        let mut re = vec![0.0_f32; bins];
        let mut im = vec![0.0_f32; bins];
        let mut chroma = vec![[0.0_f32; 12]; n];
        let mut level = vec![0.0_f32; n];
        for b in 0..n {
            let from = ((beats[b] + 0.02) * self.fd) as i64;
            if from < 0 || from + size as i64 > self.mono.len() as i64 {
                continue;
            }
            let fu = from as usize;
            for i in 0..size {
                buf[i] = self.mono[fu + i]
                    * (0.5 - 0.5 * (K_TWO_PI * i as f64 / size as f64).cos()) as f32;
            }
            fft.forward(&buf, &mut re, &mut im);
            let mut norm = 1e-6_f32;
            let mut e = 0.0_f32;
            for k in 8..bins {
                let hz = k as f64 * self.fd / size as f64;
                let m = (re[k] * re[k] + im[k] * im[k]).sqrt();
                e += m * m;
                if hz > 1200.0 {
                    continue;
                }
                let pc = ((12.0 * (hz / 440.0).log2()).round() as i32 + 9 + 1200) % 12;
                chroma[b][pc as usize] += m;
            }
            for &v in &chroma[b] {
                norm = norm.max(v);
            }
            for v in &mut chroma[b] {
                *v /= norm;
            }
            level[b] = (1e-4 + e).ln();
        }
        let odf_at = |o: &[f32], sec: f64| -> f32 {
            let c = ((sec - (K_WIN as f64 * 0.5) / self.fd) * self.fr) as i32;
            let mut m = 0.0_f32;
            let lo = (c - 4).max(0) as usize;
            let hi = (c + 7).max(0).min(o.len() as i32 - 1) as usize;
            if !o.is_empty() && lo <= hi {
                for &v in &o[lo..=hi] {
                    m = m.max(v);
                }
            }
            m.min(12.0)
        };
        let mut score = [0.0_f64; 4];
        for b in 4..(n - 4) {
            let mut change = 0.0_f32;
            for k in 0..12 {
                change += (chroma[b][k] - chroma[b - 1][k]).abs();
            }
            let before: f32 = (1..=4).map(|k| level[b - k]).sum();
            let after: f32 = (0..4).map(|k| level[b + k]).sum();
            let jump = (after - before).abs().min(6.0);
            score[b & 3] += 0.30 * change as f64
                + 0.9 * jump as f64
                + 0.05 * odf_at(&self.odf_low, beats[b]) as f64
                - 0.045 * odf_at(&self.odf_mid, beats[b]) as f64;
        }
        score
            .iter()
            .enumerate()
            .max_by(|a, b| a.1.total_cmp(b.1))
            .map(|(i, _)| i)
            .unwrap_or(0)
    }

    fn find_onsets(&self, a: &mut Analysis) {
        let n = self.odf.len();
        if n < 16 {
            return;
        }
        let strong = percentile(self.odf.clone(), 0.985) * 0.30;
        let hop_sec = self.env_hop as f64 / self.sr as f64;
        let mut last = -1.0_f64;
        for t in 3..(n - 3) {
            let v = self.odf[t];
            if v < strong
                || v < self.odf[t - 1]
                || v <= self.odf[t + 1]
                || v < self.odf[t - 2]
                || v <= self.odf[t + 2]
            {
                continue;
            }
            let sec = t as f64 / self.fr + (K_WIN as f64 * 0.5) / self.fd;
            let c = (sec / hop_sec) as i32;
            let mut top = 0.0_f64;
            let mut at = -1_i32;
            let lo = (c - 26).max(4) as usize;
            let hi = (c + 24).max(0).min(self.env_f.len() as i32) as usize;
            for i in lo..hi {
                let rise =
                    ((self.env_f[i] as f64 + 0.003) / (self.env_f[i - 2] as f64 + 0.003)).ln();
                if rise > top {
                    top = rise;
                    at = i as i32;
                }
            }
            if at < 0 || top < 0.55 {
                continue;
            }
            let when = (at - 1) as f64 * hop_sec;
            if when - last < 0.055 {
                continue;
            }
            last = when;
            a.onsets.push((when * self.sr as f64) as i32);
        }
    }

    fn find_key(&self, a: &mut Analysis) {
        let size = 8192usize;
        let hop = 4096usize;
        let n = self.mono.len();
        if n < size * 2 {
            return;
        }
        let mut fft = RealFft::new(size);
        let bins = fft.bins();
        let mut win = vec![0.0_f32; size];
        let mut buf = vec![0.0_f32; size];
        let mut re = vec![0.0_f32; bins];
        let mut im = vec![0.0_f32; bins];
        let mut mag = vec![0.0_f32; bins];
        for i in 0..size {
            win[i] = (0.5 - 0.5 * (K_TWO_PI * i as f64 / size as f64).cos()) as f32;
        }
        let k_lo = ((60.0 * size as f64 / self.fd) as usize).max(1);
        let k_hi = ((1900.0 * size as f64 / self.fd) as usize).min(bins.saturating_sub(2));

        let mut frames: Vec<Vec<(f32, f32)>> = Vec::new();
        let mut tuning = Cpx::default();
        let mut s = 0usize;
        while s + size <= n {
            for i in 0..size {
                buf[i] = self.mono[s + i] * win[i];
            }
            fft.forward(&buf, &mut re, &mut im);
            let mut top = 0.0_f32;
            for k in (k_lo - 1)..=(k_hi + 1) {
                mag[k] = (re[k] * re[k] + im[k] * im[k]).sqrt();
                top = top.max(mag[k]);
            }
            if top >= 0.5 {
                let mut peaks = Vec::new();
                for k in k_lo..=k_hi {
                    if mag[k] <= mag[k - 1] || mag[k] < mag[k + 1] || mag[k] < top * 0.02 {
                        continue;
                    }
                    let den = mag[k - 1] - 2.0 * mag[k] + mag[k + 1];
                    let pos = k as f64
                        + if den.abs() > 1e-9 {
                            0.5 * (mag[k - 1] - mag[k + 1]) as f64 / den as f64
                        } else {
                            0.0
                        };
                    let note = 69.0 + 12.0 * (pos * self.fd / size as f64 / 440.0).log2();
                    let mut w = (mag[k] / top).sqrt();
                    for h in [3.0_f64, 5.0, 6.0, 7.0] {
                        let at = (pos / h).round() as usize;
                        if at < k_lo {
                            break;
                        }
                        if mag[at].max(mag[at - 1].max(mag[at + 1])) > mag[k] * 0.8 {
                            w *= 0.3;
                            break;
                        }
                    }
                    peaks.push((note as f32, w));
                    tuning.re += w as f64 * (K_TWO_PI * note).cos();
                    tuning.im += w as f64 * (K_TWO_PI * note).sin();
                }
                frames.push(peaks);
            }
            s += hop;
        }
        if frames.is_empty() {
            return;
        }
        let detune = tuning.phase() / K_TWO_PI;
        let mut chroma = [0.0_f64; 12];
        for fr in &frames {
            let mut c = [0.0_f64; 12];
            let mut sum = 1e-9_f64;
            for &(note_f, w_f) in fr {
                let note = note_f as f64 - detune;
                let near = note.round();
                let off = note - near;
                let pc = (((near as i32) % 12) + 12) % 12;
                let w = w_f as f64 * (-off * off * 18.0).exp() * if near < 52.0 { 1.25 } else { 1.0 };
                c[pc as usize] += w;
                sum += w;
            }
            for k in 0..12 {
                chroma[k] += c[k] / sum;
            }
        }
        const K_MAJOR: [f64; 12] = [6.6, 2.0, 3.5, 2.2, 4.6, 4.0, 2.3, 5.4, 2.3, 3.7, 2.2, 2.9];
        const K_MINOR: [f64; 12] = [6.7, 2.2, 3.5, 5.2, 2.1, 3.8, 2.2, 5.2, 3.6, 2.3, 3.9, 2.4];
        let cm = chroma.iter().sum::<f64>() / 12.0;
        let mut best = -2.0_f64;
        let mut second = -2.0_f64;
        for mode in 0..2 {
            let prof = if mode == 1 { &K_MINOR } else { &K_MAJOR };
            let pm = prof.iter().sum::<f64>() / 12.0;
            for root in 0..12 {
                let (mut xy, mut xx, mut yy) = (0.0, 1e-12, 1e-12);
                for k in 0..12 {
                    let x = chroma[(k + root) % 12] - cm;
                    let y = prof[k] - pm;
                    xy += x * y;
                    xx += x * x;
                    yy += y * y;
                }
                let rho = xy / (xx * yy).sqrt() + if mode == 1 { 0.02 } else { 0.0 };
                if rho > best {
                    second = best;
                    best = rho;
                    a.key = (mode * 12 + root) as i32;
                } else if rho > second {
                    second = rho;
                }
            }
        }
        a.key_confidence = clamp_f32(((best - second) * 6.0 + best * 0.4) as f32, 0.0, 1.0);
    }

    fn loudness(&self, a: &mut Analysis) {
        let mut blocks = Vec::with_capacity(self.loud.len());
        for i in 0..self.loud.len().saturating_sub(3) {
            blocks.push(
                (self.loud[i] + self.loud[i + 1] + self.loud[i + 2] + self.loud[i + 3]) as f64 / 4.0,
            );
        }
        let lufs = |e: f64| -0.691 + 10.0 * e.max(1e-12).log10();
        let gated = |thr: f64| -> f64 {
            let mut s = 0.0;
            let mut c = 0usize;
            for &e in &blocks {
                if lufs(e) > thr {
                    s += e;
                    c += 1;
                }
            }
            if c > 0 {
                lufs(s / c as f64)
            } else {
                -70.0
            }
        };
        a.lufs = gated(gated(-70.0) - 10.0) as f32;
        a.peak = self.peak;
    }

    fn find_sections(&self, a: &mut Analysis) {
        if a.anchors.is_empty() || a.bpm <= 0.0 {
            return;
        }
        let grid = BeatGrid::new(a.anchors.clone());
        let last_beat = grid.beat_at(a.last_sound as f64);
        let hop_f = self.env_hop as f64;
        const K_BARS: usize = 4;
        #[derive(Clone, Copy)]
        struct Bar {
            beat: f64,
            low: f32,
            full: f32,
            busy: f32,
        }
        let mut bars = Vec::new();
        let mut b = (grid.beat_at(a.first_sound as f64) / 4.0 - 0.3).ceil() * 4.0;
        while b + 4.0 <= last_beat + 2.0 {
            let i0 = (grid.frame_at(b) / hop_f) as i64;
            let i1 = (grid.frame_at(b + 4.0) / hop_f) as i64;
            let mut lo = 0.0_f64;
            let mut fu = 0.0_f64;
            let mut c = 0usize;
            let start = i0.max(0) as usize;
            let end = (i1.max(0) as usize).min(self.env_f.len());
            for i in start..end {
                lo += (self.env_l[i] as f64) * (self.env_l[i] as f64);
                fu += (self.env_f[i] as f64) * (self.env_f[i] as f64);
                c += 1;
            }
            let o0 = (grid.frame_at(b) / self.sr as f64 * self.fr) as i32;
            let o1 = (grid.frame_at(b + 4.0) / self.sr as f64 * self.fr) as i32;
            let mut busy = 0.0_f64;
            let os = o0.max(0) as usize;
            let oe = (o1.max(0) as usize).min(self.odf_high.len());
            for i in os..oe {
                busy += (self.odf_high[i] + self.odf_low[i]).min(8.0) as f64;
            }
            let c = c.max(1) as f64;
            let ospan = (o1 - o0).max(1) as f64;
            bars.push(Bar {
                beat: b,
                low: (lo / c).sqrt() as f32,
                full: (fu / c).sqrt() as f32,
                busy: (busy / ospan) as f32,
            });
            b += 4.0;
        }
        if bars.len() < 8 {
            return;
        }
        let hi_l = percentile(bars.iter().map(|b| b.low).collect(), 0.92) + 1e-6;
        let hi_f = percentile(bars.iter().map(|b| b.full).collect(), 0.92) + 1e-6;
        let hi_b = percentile(bars.iter().map(|b| b.busy).collect(), 0.92) + 1e-6;
        for bar in &mut bars {
            bar.low = (bar.low / hi_l).min(1.2);
            bar.full = (bar.full / hi_f).min(1.2);
            bar.busy = (bar.busy / hi_b).min(1.2);
        }

        let mut offset = 0usize;
        let mut top = -1.0_f64;
        for o in 0..K_BARS {
            let mut s = 0.0_f64;
            let mut i = o;
            while i < bars.len() {
                if i >= 2 && i + 2 <= bars.len() {
                    s += (bars[i].low + bars[i + 1].low - bars[i - 1].low - bars[i - 2].low).abs()
                        as f64
                        + (bars[i].full - bars[i - 1].full).abs() as f64;
                }
                i += K_BARS;
            }
            s /= ((bars.len() - o + K_BARS - 1) / K_BARS) as f64;
            if s > top {
                top = s;
                offset = o;
            }
        }
        struct Part {
            beat: f64,
            low: f32,
            full: f32,
            busy: f32,
            bars: usize,
        }
        let mut parts: Vec<Part> = Vec::new();
        let mut i = 0usize;
        while i < bars.len() {
            let end = if i == 0 && offset > 0 {
                offset
            } else {
                (i + K_BARS).min(bars.len())
            };
            let mut p = Part {
                beat: bars[i].beat,
                low: 0.0,
                full: 0.0,
                busy: 0.0,
                bars: 0,
            };
            for k in i..end {
                p.low += bars[k].low;
                p.full += bars[k].full;
                p.busy += bars[k].busy;
                p.bars += 1;
            }
            p.low /= p.bars as f32;
            p.full /= p.bars as f32;
            p.busy /= p.bars as f32;
            if let Some(q) = parts.last_mut() {
                if (q.low - p.low).abs() < 0.20
                    && (q.full - p.full).abs() < 0.17
                    && (q.busy - p.busy).abs() < 0.26
                {
                    let wa = q.bars as f32;
                    let wb = p.bars as f32;
                    let w = wa + wb;
                    q.low = (q.low * wa + p.low * wb) / w;
                    q.full = (q.full * wa + p.full * wb) / w;
                    q.busy = (q.busy * wa + p.busy * wb) / w;
                    q.bars += p.bars;
                    i = end;
                    continue;
                }
            }
            parts.push(p);
            i = end;
        }
        for i in 0..parts.len() {
            let p = &parts[i];
            let e = clamp_f32(0.45 * p.low + 0.35 * p.full + 0.20 * p.busy, 0.0, 1.0);
            let k = if i == 0 && e < 0.86 {
                SectionKind::Intro
            } else if i + 1 == parts.len() && e < 0.86 {
                SectionKind::Outro
            } else if p.low < 0.45 {
                if i + 1 < parts.len() && parts[i + 1].low > 0.75 && p.bars <= 4 && p.busy > 0.5 {
                    SectionKind::Build
                } else {
                    SectionKind::Break
                }
            } else if e > 0.82 {
                SectionKind::Drop
            } else {
                SectionKind::Verse
            };
            a.sections.push(Section {
                beat: p.beat,
                kind: k as u8,
                energy: (e * 255.0).round() as u8,
            });
        }
    }

    pub fn finish(&mut self, cancel: Option<&AtomicBool>) -> Option<Arc<Analysis>> {
        let stop = || cancel.is_some_and(|c| c.load(Ordering::Relaxed));
        let mut a = Analysis {
            sample_rate: self.sr,
            frames: self.frames,
            wave: self.wave[..self.wave_count.load(Ordering::Relaxed) * 3]
                .iter()
                .map(|b| b.load(Ordering::Relaxed))
                .collect(),
            ..Analysis::default()
        };
        self.loudness(&mut a);

        let gate = (self.peak * 0.012).max(0.0025);
        let mut i0 = 0usize;
        let mut i1 = self.env_f.len();
        while i0 < self.env_f.len() && self.env_f[i0] < gate {
            i0 += 1;
        }
        while i1 > i0 && self.env_f[i1 - 1] < gate {
            i1 -= 1;
        }
        a.first_sound = if i0 >= self.env_f.len() {
            0
        } else {
            (i0 * self.env_hop) as i64
        };
        a.last_sound = if i1 == 0 {
            self.frames
        } else {
            self.frames.min((i1 * self.env_hop) as i64)
        };

        if stop() {
            return None;
        }
        self.onset_function();
        if stop() {
            return None;
        }
        let t = self.find_tempo();
        if t.hz > 0.0 {
            a.steady = t.steady;
            a.beat_confidence = t.confidence;
            let down = self.find_downbeat(&t);
            if t.steady {
                a.bpm = t.hz * 60.0;
                let fpb = self.sr as f64 / t.hz;
                a.anchors.push(Anchor {
                    frame: t.phase * self.sr as f64 + down as f64 * fpb,
                    beat: 0.0,
                    frames_per_beat: fpb,
                });
            } else {
                let n = t.beats.len();
                let hop_sec = self.env_hop as f64 / self.sr as f64;
                let env_n = self.env_f.len() as i32;
                let mut b = down;
                while b + 4 < n {
                    let mut sec = t.beats[b];
                    let c = (sec / hop_sec) as i32;
                    let lo = (c - 26).max(4) as usize;
                    let hi = (c + 24).max(0).min(env_n) as usize;
                    let mut top_rise = 0.0_f64;
                    let mut at = -1_i32;
                    for i in lo..hi {
                        let rise = ((self.env_f[i] as f64 + 0.003)
                            / (self.env_f[i - 2] as f64 + 0.003))
                            .ln();
                        if rise > top_rise {
                            top_rise = rise;
                            at = i as i32;
                        }
                    }
                    if at >= 0 && top_rise > 0.45 {
                        sec = (at - 1) as f64 * hop_sec;
                    }
                    a.anchors.push(Anchor {
                        frame: sec * self.sr as f64,
                        beat: (b - down) as f64,
                        frames_per_beat: 0.0,
                    });
                    b += 4;
                }
                if a.anchors.len() < 2 {
                    let fpb = self.sr as f64 / t.hz;
                    let start_sec = if down < n { t.beats[down] } else { t.beats[0] };
                    a.anchors = vec![Anchor {
                        frame: start_sec * self.sr as f64,
                        beat: 0.0,
                        frames_per_beat: fpb,
                    }];
                } else {
                    let len = a.anchors.len();
                    let prev_frame = a.anchors[len - 2].frame;
                    a.anchors[len - 1].frames_per_beat =
                        ((a.anchors[len - 1].frame - prev_frame) / 4.0).max(1.0);
                }
                let g = BeatGrid::new(a.anchors);
                a.anchors = g.anchors().to_vec();
                let front = a.anchors.first().copied().unwrap();
                let back = a.anchors.last().copied().unwrap();
                a.bpm = if a.anchors.len() > 1 {
                    60.0 * self.sr as f64 * (back.beat - front.beat)
                        / (back.frame - front.frame).max(1.0)
                } else {
                    t.hz * 60.0
                };
            }
        }
        if stop() {
            return None;
        }
        self.find_onsets(&mut a);
        self.find_key(&mut a);
        if stop() {
            return None;
        }
        self.find_sections(&mut a);
        Some(Arc::new(a))
    }
}
