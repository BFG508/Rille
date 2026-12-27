use std::sync::atomic::{AtomicBool, AtomicI16, AtomicI64, Ordering};
use std::sync::{Arc, Mutex};

use crate::dsp::sinc::PcmView;

struct AppendState {
    low_acc: i32,
    low_count: i32,
    low_write: usize,
}

/// Safe decoded track buffer. The decoder appends while the audio thread reads concurrently;
/// `ready` uses Release/Acquire ordering so samples written before `ready` are visible.
pub struct PcmBuffer {
    samples: Box<[AtomicI16]>,
    low: Box<[AtomicI16]>,
    capacity: i64,
    sample_rate: i32,
    state: Mutex<AppendState>,

    pub ready: AtomicI64,
    pub total: AtomicI64,
    pub complete: AtomicBool,
}

impl PcmBuffer {
    pub const K_LOW_DECIM: i64 = 8;
    pub const K_LOW_GUARD: usize = 32;

    pub fn create(
        capacity_frames: i64,
        sample_rate: i32,
        _spill_dir: &str,
        _spill: bool,
    ) -> Option<Arc<Self>> {
        if capacity_frames <= 0 || sample_rate <= 0 {
            return None;
        }
        let max_frames: u64 = if std::mem::size_of::<usize>() == 8 {
            (sample_rate as u64) * 60 * 60 * 12
        } else {
            (usize::MAX / 8) as u64
        };
        if (capacity_frames as u64) > max_frames {
            return None;
        }
        let total_frames = (capacity_frames as u64).checked_add((PcmView::K_GUARD as u64) * 2)?;
        let sample_count64 = total_frames.checked_mul(2)?;
        let low_count64 = (capacity_frames as u64) / (Self::K_LOW_DECIM as u64)
            + (Self::K_LOW_GUARD as u64) * 2
            + 1;
        if sample_count64 > (usize::MAX / 4) as u64 || low_count64 > (usize::MAX / 4) as u64 {
            return None;
        }

        let mut samples = Vec::new();
        samples.try_reserve_exact(sample_count64 as usize).ok()?;
        samples.resize_with(sample_count64 as usize, || AtomicI16::new(0));

        let mut low = Vec::new();
        low.try_reserve_exact(low_count64 as usize).ok()?;
        low.resize_with(low_count64 as usize, || AtomicI16::new(0));

        Some(Arc::new(Self {
            samples: samples.into_boxed_slice(),
            low: low.into_boxed_slice(),
            capacity: capacity_frames,
            sample_rate,
            state: Mutex::new(AppendState {
                low_acc: 0,
                low_count: 0,
                low_write: 0,
            }),
            ready: AtomicI64::new(0),
            total: AtomicI64::new(0),
            complete: AtomicBool::new(false),
        }))
    }

    pub fn append(&self, interleaved: &[i16], mut frames: usize) {
        let at = self.ready.load(Ordering::Relaxed);
        let room = self.capacity - at;
        if room <= 0 {
            return;
        }
        if frames as i64 > room {
            frames = room as usize;
        }
        let sample_count = frames * 2;
        if sample_count > interleaved.len() {
            return;
        }
        let base = ((at + PcmView::K_GUARD) * 2) as usize;
        for (i, &s) in interleaved[..sample_count].iter().enumerate() {
            self.samples[base + i].store(s, Ordering::Relaxed);
        }
        if let Ok(mut st) = self.state.lock() {
            for i in 0..frames {
                st.low_acc += interleaved[2 * i] as i32 + interleaved[2 * i + 1] as i32;
                st.low_count += 1;
                if st.low_count as i64 == Self::K_LOW_DECIM {
                    let idx = Self::K_LOW_GUARD + st.low_write;
                    if idx < self.low.len() {
                        self.low[idx].store(
                            (st.low_acc / (2 * Self::K_LOW_DECIM as i32)) as i16,
                            Ordering::Relaxed,
                        );
                    }
                    st.low_write += 1;
                    st.low_acc = 0;
                    st.low_count = 0;
                }
            }
        }
        self.ready.store(at + frames as i64, Ordering::Release);
    }

    pub fn finish(&self) {
        self.total
            .store(self.ready.load(Ordering::Relaxed), Ordering::Release);
        self.complete.store(true, Ordering::Release);
    }

    #[inline]
    pub fn view(&self) -> PcmView<'_> {
        let done = self.complete.load(Ordering::Acquire);
        let frames = self.ready.load(Ordering::Acquire);
        PcmView {
            samples: &self.samples,
            frames,
            complete: done,
        }
    }

    #[inline]
    pub fn low(&self) -> &[AtomicI16] {
        &self.low[Self::K_LOW_GUARD..]
    }

    #[inline]
    pub fn low_frames(&self) -> i64 {
        self.ready.load(Ordering::Acquire) / Self::K_LOW_DECIM
    }

    #[inline]
    pub fn capacity(&self) -> i64 {
        self.capacity
    }

    #[inline]
    pub fn sample_rate(&self) -> i32 {
        self.sample_rate
    }
}
