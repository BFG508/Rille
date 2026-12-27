use std::sync::atomic::{AtomicI16, Ordering};
use std::sync::OnceLock;

use super::common::{clamp_i32, PI_D};

pub const K_PHASES: usize = 256;
pub const K_TABLES: usize = 13;
pub const K_MAX_TAPS: usize = 96;

pub struct SincTable {
    pub taps: usize,
    pub c: Vec<f32>, // (K_PHASES + 1) rows of `taps`
}

/// Polyphase windowed-sinc kernels. Table 0 is bit-transparent at 1x speed.
pub struct SincBank {
    tables: [SincTable; K_TABLES],
}

fn bessel_i0(x: f64) -> f64 {
    let mut sum = 1.0;
    let mut term = 1.0;
    for k in 1..32 {
        let h = x / (2.0 * k as f64);
        term *= h * h;
        sum += term;
        if term < sum * 1e-12 {
            break;
        }
    }
    sum
}

impl SincBank {
    pub fn get() -> &'static SincBank {
        static BANK: OnceLock<SincBank> = OnceLock::new();
        BANK.get_or_init(SincBank::build)
    }

    #[inline]
    pub fn for_rate(&self, abs_rate: f64) -> &SincTable {
        if abs_rate <= 1.06 {
            return &self.tables[0];
        }
        let i = (abs_rate.log2() * 4.0 - 1e-6).ceil() as i32;
        &self.tables[clamp_i32(i, 1, (K_TABLES - 1) as i32) as usize]
    }

    fn build() -> Self {
        let beta = 8.0_f64;
        let fine = 4096usize;
        let norm = 1.0 / bessel_i0(beta);
        let mut window = vec![0.0_f64; fine + 1];
        for i in 0..fine {
            let frac = i as f64 / fine as f64;
            window[i] = bessel_i0(beta * (1.0 - frac * frac).sqrt()) * norm;
        }
        window[fine] = norm;

        let tables = std::array::from_fn(|i| {
            let ratio = 2.0_f64.powf(i as f64 / 4.0);
            let cutoff = if i == 0 { 1.0 } else { 0.96 / ratio };
            let mut taps = ((24.0 * ratio / 8.0).round() as usize) * 8;
            taps = taps.min(K_MAX_TAPS);
            let mut c = vec![0.0_f32; (K_PHASES + 1) * taps];
            let scale = fine as f64 / (taps as f64 * 0.5);
            let turn_c = (PI_D * cutoff).cos();
            let turn_s = (PI_D * cutoff).sin();
            let half_taps = (taps / 2 - 1) as f64;

            for p in 0..=K_PHASES {
                let frac = p as f64 / K_PHASES as f64;
                let mut sum = 0.0_f64;
                let row = &mut c[p * taps..(p + 1) * taps];
                let a0 = PI_D * cutoff * (-half_taps - frac);
                let mut si = a0.sin();
                let mut co = a0.cos();
                for k in 0..taps {
                    let x = (k as f64 - half_taps) - frac;
                    let w = x.abs() * scale;
                    let wi = w as usize;
                    let win = if wi >= fine {
                        0.0
                    } else {
                        window[wi] + (window[wi + 1] - window[wi]) * (w - wi as f64)
                    };
                    let s = if x.abs() < 1e-9 {
                        cutoff
                    } else {
                        si / (PI_D * x)
                    };
                    row[k] = (s * win) as f32;
                    sum += s * win;
                    let next = si * turn_c + co * turn_s;
                    co = co * turn_c - si * turn_s;
                    si = next;
                }
                for v in row.iter_mut() {
                    *v = (*v as f64 / sum) as f32;
                }
            }
            SincTable { taps, c }
        });

        Self { tables }
    }
}

/// Safe view over interleaved 16-bit stereo PCM with `K_GUARD` zeroed guard frames on both sides.
/// Frame 0 starts at `samples[(K_GUARD * 2) as usize]`.
#[derive(Clone, Copy)]
pub struct PcmView<'a> {
    pub samples: &'a [AtomicI16],
    pub frames: i64,
    pub complete: bool,
}

impl<'a> PcmView<'a> {
    pub const K_GUARD: i64 = 128;

    #[inline]
    pub fn sample_at(&self, frame: i64, ch: usize) -> i16 {
        let idx = ((frame + Self::K_GUARD) * 2) as usize + ch;
        self.samples[idx].load(Ordering::Relaxed)
    }
}

#[inline]
fn convolve_24(src: &[AtomicI16], a: &[f32], b: &[f32], f: f32) -> (f32, f32) {
    let mut l = 0.0_f32;
    let mut r = 0.0_f32;
    for t in 0..24usize {
        let av = a[t];
        let c = av + (b[t] - av) * f;
        l += c * src[2 * t].load(Ordering::Relaxed) as f32;
        r += c * src[2 * t + 1].load(Ordering::Relaxed) as f32;
    }
    (l * (1.0 / 32_768.0), r * (1.0 / 32_768.0))
}

#[inline]
fn convolve_n(taps: usize, src: &[AtomicI16], a: &[f32], b: &[f32], f: f32) -> (f32, f32) {
    let mut l = 0.0_f32;
    let mut r = 0.0_f32;
    for t in 0..taps {
        let av = a[t];
        let c = av + (b[t] - av) * f;
        l += c * src[2 * t].load(Ordering::Relaxed) as f32;
        r += c * src[2 * t + 1].load(Ordering::Relaxed) as f32;
    }
    (l * (1.0 / 32_768.0), r * (1.0 / 32_768.0))
}

/// Reads `n` stereo frames starting at `pos`, advancing by `rate0` ramping by `rate_step` per frame.
/// Returns the updated position.
pub fn read_varispeed(
    pcm: &PcmView<'_>,
    mut pos: f64,
    rate0: f64,
    rate_step: f64,
    l: &mut [f32],
    r: &mut [f32],
    n: usize,
) -> f64 {
    if pcm.samples.is_empty()
        || n == 0
        || !pos.is_finite()
        || !rate0.is_finite()
        || !rate_step.is_finite()
    {
        if n > 0 {
            l[..n].fill(0.0);
            r[..n].fill(0.0);
        }
        return if pos.is_finite() { pos } else { 0.0 };
    }
    let rate_end = rate0 + rate_step * n as f64;
    let max_rate = rate0.abs().max(rate_end.abs());
    let tab = SincBank::get().for_rate(max_rate);
    let taps = tab.taps;
    let back = (taps / 2 - 1) as i64;

    let hi_guard = if pcm.complete {
        pcm.frames + PcmView::K_GUARD
    } else {
        pcm.frames
    };
    let span = max_rate * n as f64 + taps as f64 + 2.0;
    let safe = pos - span > -(PcmView::K_GUARD as f64) && pos + span < hi_guard as f64;

    let mut rate = rate0;
    let c_slice = &tab.c;
    for i in 0..n {
        let fl = pos.floor();
        let idx = fl as i64;
        let ph = (pos - fl) * K_PHASES as f64;
        let p = clamp_i32(ph as i32, 0, (K_PHASES - 1) as i32) as usize;
        let f = (ph - p as f64) as f32;
        let first = idx - back;
        if safe || (first >= -PcmView::K_GUARD && first + taps as i64 <= hi_guard) {
            let s_off = ((first + PcmView::K_GUARD) * 2) as usize;
            let s_end = s_off + taps * 2;
            if s_end <= pcm.samples.len() {
                let src = &pcm.samples[s_off..s_end];
                let a_off = p * taps;
                let a = &c_slice[a_off..a_off + taps];
                let b = &c_slice[a_off + taps..a_off + taps * 2];
                let (ol, or_) = if taps == 24 {
                    convolve_24(src, a, b, f)
                } else {
                    convolve_n(taps, src, a, b, f)
                };
                l[i] = ol;
                r[i] = or_;
            } else {
                l[i] = 0.0;
                r[i] = 0.0;
            }
        } else {
            l[i] = 0.0;
            r[i] = 0.0;
        }
        rate += rate_step;
        pos += rate;
    }
    pos
}
