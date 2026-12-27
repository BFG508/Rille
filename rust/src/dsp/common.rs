use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::OnceLock;
use std::time::Instant;

pub const K_DECKS: usize = 4;
pub const K_BLOCK: usize = 64;
pub const PI_D: f64 = std::f64::consts::PI;
pub const PI: f32 = std::f32::consts::PI;

#[inline]
pub fn clamp_f32(v: f32, lo: f32, hi: f32) -> f32 {
    if !(v >= lo) {
        return lo;
    }
    if v > hi {
        hi
    } else {
        v
    }
}

#[inline]
pub fn clamp_f64(v: f64, lo: f64, hi: f64) -> f64 {
    if !(v >= lo) {
        return lo;
    }
    if v > hi {
        hi
    } else {
        v
    }
}

#[inline]
pub fn clamp_i32(v: i32, lo: i32, hi: i32) -> i32 {
    v.max(lo).min(hi)
}

#[inline]
pub fn clamp_i64(v: i64, lo: i64, hi: i64) -> i64 {
    v.max(lo).min(hi)
}

#[inline]
pub fn clamp_usize(v: usize, lo: usize, hi: usize) -> usize {
    v.max(lo).min(hi)
}

/// Wraps `x` into `[-p/2, p/2)`.
#[inline]
pub fn wrap_centered(x: f64, p: f64) -> f64 {
    x - p * (x / p + 0.5).floor()
}

#[repr(C, align(16))]
#[derive(Clone, Copy)]
pub struct StereoBlock {
    pub l: [f32; K_BLOCK],
    pub r: [f32; K_BLOCK],
}

impl Default for StereoBlock {
    fn default() -> Self {
        Self {
            l: [0.0; K_BLOCK],
            r: [0.0; K_BLOCK],
        }
    }
}

impl StereoBlock {
    #[inline]
    pub fn clear(&mut self, n: usize) {
        self.l[..n].fill(0.0);
        self.r[..n].fill(0.0);
    }

    #[inline]
    pub fn add(&mut self, o: &StereoBlock, n: usize) {
        for i in 0..n {
            self.l[i] += o.l[i];
        }
        for i in 0..n {
            self.r[i] += o.r[i];
        }
    }

    #[inline]
    pub fn add_scaled(&mut self, o: &StereoBlock, g: f32, n: usize) {
        for i in 0..n {
            self.l[i] += o.l[i] * g;
        }
        for i in 0..n {
            self.r[i] += o.r[i] * g;
        }
    }
}

/// Parameter smoother evaluated once per block, with a linear ramp inside the block.
#[derive(Clone, Copy)]
pub struct Smooth {
    pub value: f32,
    pub target: f32,
    pub tau_ms: f32,
}

impl Smooth {
    pub const fn new(value: f32, target: f32, tau_ms: f32) -> Self {
        Self {
            value,
            target,
            tau_ms,
        }
    }

    #[inline]
    pub fn snap(&mut self, v: f32) {
        self.value = v;
        self.target = v;
    }

    /// Advances one block and returns `(start, per_frame_step)`.
    #[inline]
    pub fn ramp(&mut self, n: usize, sample_rate: f32) -> (f32, f32) {
        let start = self.value;
        let k = 1.0 - (-(n as f32) / (self.tau_ms * 0.001 * sample_rate)).exp();
        self.value += (self.target - self.value) * k;
        if (self.target - self.value).abs() < 1e-5 {
            self.value = self.target;
        }
        (start, (self.value - start) / n as f32)
    }
}

#[inline]
pub fn apply_gain_ramp(b: &mut StereoBlock, start: f32, step: f32, n: usize) {
    for i in 0..n {
        let g = start + step * (i + 1) as f32;
        b.l[i] *= g;
        b.r[i] *= g;
    }
}

#[derive(Clone, Copy)]
pub struct Xorshift {
    pub s: u32,
}

impl Default for Xorshift {
    fn default() -> Self {
        Self { s: 0x9E37_79B9 }
    }
}

impl Xorshift {
    #[inline]
    pub fn next(&mut self) -> u32 {
        self.s ^= self.s << 13;
        self.s ^= self.s >> 17;
        self.s ^= self.s << 5;
        self.s
    }

    #[inline]
    pub fn bipolar(&mut self) -> f32 {
        (self.next() as i32) as f32 * (1.0 / 2_147_483_648.0)
    }
}

static CLOCK_OFFSET_NS: AtomicI64 = AtomicI64::new(0);

#[inline]
fn monotonic_local_ns() -> i64 {
    static START: OnceLock<Instant> = OnceLock::new();
    let base = START.get_or_init(Instant::now);
    base.elapsed().as_nanos() as i64
}

/// Aligns `monotonic_ns()` with Kotlin's `System.nanoTime()` clock domain.
#[inline]
pub fn sync_monotonic_ns(external_ns: i64) {
    CLOCK_OFFSET_NS.store(
        external_ns.wrapping_sub(monotonic_local_ns()),
        Ordering::Release,
    );
}

/// Monotonic nanoseconds backed by `std::time::Instant` (CLOCK_MONOTONIC on Android/Unix).
#[inline]
pub fn monotonic_ns() -> i64 {
    monotonic_local_ns().wrapping_add(CLOCK_OFFSET_NS.load(Ordering::Acquire))
}
