use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};

use crate::dsp::spsc_ring::FloatRing;

/// Lock-free PCM capture buffer for the master output.
/// The audio thread pushes interleaved stereo `f32` samples; Kotlin pulls and encodes WAV/M4A.
pub struct Recorder {
    ring: FloatRing,
    active: AtomicBool,
    frames: AtomicI64,
}

impl Default for Recorder {
    fn default() -> Self {
        Self::new()
    }
}

impl Recorder {
    pub fn new() -> Self {
        Self {
            ring: FloatRing::new(1 << 19),
            active: AtomicBool::new(false),
            frames: AtomicI64::new(0),
        }
    }

    pub fn start(&self) -> bool {
        self.ring.discard();
        self.frames.store(0, Ordering::Relaxed);
        self.active.store(true, Ordering::Release);
        true
    }

    pub fn stop(&self) {
        self.active.store(false, Ordering::Release);
    }

    #[inline]
    pub fn active(&self) -> bool {
        self.active.load(Ordering::Acquire)
    }

    #[inline]
    pub fn frames(&self) -> i64 {
        self.frames.load(Ordering::Relaxed)
    }

    #[inline]
    pub fn push(&self, interleaved: &[f32], frames: usize) {
        if !self.active.load(Ordering::Acquire) {
            return;
        }
        let want = (frames * 2).min(interleaved.len());
        self.ring.push_many(&interleaved[..want]);
        self.frames.fetch_add(frames as i64, Ordering::Relaxed);
    }

    #[inline]
    pub fn pull(&self, out: &mut [f32]) -> usize {
        self.ring.pop_many(out)
    }
}
