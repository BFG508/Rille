use std::sync::atomic::{AtomicU32, AtomicUsize, Ordering};
use std::sync::Mutex;

#[repr(align(64))]
struct AlignedAtomicUsize(AtomicUsize);

/// Lock-free single-producer / single-consumer ring buffer of `f32` samples with zero `unsafe`.
pub struct FloatRing {
    buf: Box<[AtomicU32]>,
    mask: usize,
    write: AlignedAtomicUsize,
    read: AlignedAtomicUsize,
}

impl FloatRing {
    pub fn new(capacity: usize) -> Self {
        let mut c = 1usize;
        while c < capacity.max(1) {
            c <<= 1;
        }
        let buf = (0..c).map(|_| AtomicU32::new(0)).collect::<Vec<_>>().into_boxed_slice();
        Self {
            buf,
            mask: c - 1,
            write: AlignedAtomicUsize(AtomicUsize::new(0)),
            read: AlignedAtomicUsize(AtomicUsize::new(0)),
        }
    }

    #[inline]
    pub fn push_many(&self, src: &[f32]) -> usize {
        let w = self.write.0.load(Ordering::Relaxed);
        let r = self.read.0.load(Ordering::Acquire);
        let space = (self.mask + 1).saturating_sub(w.wrapping_sub(r));
        let n = src.len().min(space);
        for (i, &v) in src[..n].iter().enumerate() {
            self.buf[w.wrapping_add(i) & self.mask].store(v.to_bits(), Ordering::Relaxed);
        }
        self.write.0.store(w.wrapping_add(n), Ordering::Release);
        n
    }

    #[inline]
    pub fn pop_many(&self, dst: &mut [f32]) -> usize {
        let r = self.read.0.load(Ordering::Relaxed);
        let w = self.write.0.load(Ordering::Acquire);
        let avail = w.wrapping_sub(r);
        let n = dst.len().min(avail);
        for (i, out) in dst[..n].iter_mut().enumerate() {
            *out = f32::from_bits(self.buf[r.wrapping_add(i) & self.mask].load(Ordering::Relaxed));
        }
        self.read.0.store(r.wrapping_add(n), Ordering::Release);
        n
    }

    #[inline]
    pub fn available(&self) -> usize {
        self.write
            .0
            .load(Ordering::Acquire)
            .wrapping_sub(self.read.0.load(Ordering::Acquire))
    }

    #[inline]
    pub fn discard(&self) {
        self.read
            .0
            .store(self.write.0.load(Ordering::Acquire), Ordering::Release);
    }
}

/// Safe single-producer / single-consumer ring buffer using per-slot `Mutex<Option<T>>`.
/// After `Release`/`Acquire` on `write`/`read`, slots are uncontended so `try_lock` succeeds immediately.
pub struct SlotRing<T> {
    slots: Box<[Mutex<Option<T>>]>,
    mask: usize,
    write: AlignedAtomicUsize,
    read: AlignedAtomicUsize,
}

impl<T> SlotRing<T> {
    pub fn new(capacity: usize) -> Self {
        let mut c = 1usize;
        while c < capacity.max(1) {
            c <<= 1;
        }
        let slots = (0..c)
            .map(|_| Mutex::new(None))
            .collect::<Vec<_>>()
            .into_boxed_slice();
        Self {
            slots,
            mask: c - 1,
            write: AlignedAtomicUsize(AtomicUsize::new(0)),
            read: AlignedAtomicUsize(AtomicUsize::new(0)),
        }
    }

    #[inline]
    pub fn push(&self, v: T) -> bool {
        self.try_push(v).is_ok()
    }

    #[inline]
    pub fn try_push(&self, v: T) -> Result<(), T> {
        let w = self.write.0.load(Ordering::Relaxed);
        let r = self.read.0.load(Ordering::Acquire);
        if w.wrapping_sub(r) > self.mask {
            return Err(v);
        }
        let Ok(mut slot) = self.slots[w & self.mask].try_lock() else {
            return Err(v);
        };
        *slot = Some(v);
        drop(slot);
        self.write.0.store(w.wrapping_add(1), Ordering::Release);
        Ok(())
    }

    #[inline]
    pub fn pop(&self) -> Option<T> {
        let r = self.read.0.load(Ordering::Relaxed);
        let w = self.write.0.load(Ordering::Acquire);
        if r == w {
            return None;
        }
        let Ok(mut slot) = self.slots[r & self.mask].try_lock() else {
            return None;
        };
        let v = slot.take();
        drop(slot);
        self.read.0.store(r.wrapping_add(1), Ordering::Release);
        v
    }
}
