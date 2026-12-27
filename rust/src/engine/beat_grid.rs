#[repr(C)]
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Anchor {
    pub frame: f64,
    pub beat: f64,
    pub frames_per_beat: f64,
}

/// Maps source frames to beats. One anchor describes a constant tempo; variable-tempo tracks get
/// an anchor every few beats. Beats divisible by four are downbeats.
#[derive(Clone, Debug)]
pub struct BeatGrid {
    a: Vec<Anchor>,
}

impl BeatGrid {
    pub fn new(mut anchors: Vec<Anchor>) -> Self {
        if anchors.is_empty() {
            anchors.push(Anchor {
                frame: 0.0,
                beat: 0.0,
                frames_per_beat: 24_000.0,
            });
        }
        let n = anchors.len();
        for i in 0..n.saturating_sub(1) {
            let df = anchors[i + 1].frame - anchors[i].frame;
            let db = (anchors[i + 1].beat - anchors[i].beat).max(1e-9);
            anchors[i].frames_per_beat = (df / db).max(1.0);
        }
        if let Some(last) = anchors.last_mut() {
            if last.frames_per_beat < 1.0 || !last.frames_per_beat.is_finite() {
                last.frames_per_beat = 24_000.0;
            }
        }
        Self { a: anchors }
    }

    #[inline]
    pub fn beat_at(&self, frame: f64) -> f64 {
        let s = &self.a[self.by_frame(frame)];
        s.beat + (frame - s.frame) / s.frames_per_beat
    }

    #[inline]
    pub fn frame_at(&self, beat: f64) -> f64 {
        let mut lo = 0usize;
        let mut hi = self.a.len();
        while hi - lo > 1 {
            let m = (lo + hi) / 2;
            if self.a[m].beat <= beat {
                lo = m;
            } else {
                hi = m;
            }
        }
        self.a[lo].frame + (beat - self.a[lo].beat) * self.a[lo].frames_per_beat
    }

    #[inline]
    pub fn frames_per_beat(&self, frame: f64) -> f64 {
        self.a[self.by_frame(frame)].frames_per_beat
    }

    #[inline]
    pub fn anchors(&self) -> &[Anchor] {
        &self.a
    }

    #[inline]
    fn by_frame(&self, frame: f64) -> usize {
        let mut lo = 0usize;
        let mut hi = self.a.len();
        while hi - lo > 1 {
            let m = (lo + hi) / 2;
            if self.a[m].frame <= frame {
                lo = m;
            } else {
                hi = m;
            }
        }
        lo
    }
}
