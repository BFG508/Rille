use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU32, Ordering};
use std::sync::Arc;

use crate::dsp::common::{clamp_f32, clamp_f64, clamp_i32, StereoBlock, K_BLOCK};
use crate::dsp::sinc::read_varispeed;
use crate::engine::fx::FxClock;
use crate::engine::pcm_buffer::PcmBuffer;

#[repr(i32)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PadMode {
    OneShot = 0,
    Hold = 1,
    Loop = 2,
}

pub struct SamplerSlot {
    pub pcm: Option<Arc<PcmBuffer>>,
    pub gain: AtomicU32,
    pub mode: AtomicI32,
    pub bpm: AtomicU32,
    pos: f64,
    on: bool,
    armed: bool,
    env: f32,
    env_target: f32,
    tail_pos: f64,
    tail_env: f32,
}

impl Default for SamplerSlot {
    fn default() -> Self {
        Self {
            pcm: None,
            gain: AtomicU32::new(1.0_f32.to_bits()),
            mode: AtomicI32::new(0),
            bpm: AtomicU32::new(0.0_f32.to_bits()),
            pos: 0.0,
            on: false,
            armed: false,
            env: 0.0,
            env_target: 0.0,
            tail_pos: 0.0,
            tail_env: 0.0,
        }
    }
}

impl SamplerSlot {
    fn start(&mut self) {
        if self.on {
            self.tail_pos = self.pos;
            self.tail_env = self.env;
        }
        self.pos = 0.0;
        self.env = 0.0;
        self.env_target = 1.0;
        self.on = true;
    }

    pub fn set_gain(&self, v: f32) {
        self.gain.store(v.to_bits(), Ordering::Relaxed);
    }

    pub fn set_bpm(&self, v: f32) {
        self.bpm.store(v.to_bits(), Ordering::Relaxed);
    }

    fn mode(&self) -> PadMode {
        match self.mode.load(Ordering::Relaxed) {
            1 => PadMode::Hold,
            2 => PadMode::Loop,
            _ => PadMode::OneShot,
        }
    }
}

pub struct Sampler {
    pub slots: [SamplerSlot; Self::K_SLOTS],
    pub quantize: AtomicBool,
    sr: f32,
}

impl Default for Sampler {
    fn default() -> Self {
        Self {
            slots: std::array::from_fn(|_| SamplerSlot::default()),
            quantize: AtomicBool::new(true),
            sr: 48_000.0,
        }
    }
}

impl Sampler {
    pub const K_SLOTS: usize = 32;

    pub fn setup(&mut self, sample_rate: f32) {
        self.sr = sample_rate;
    }

    pub fn swap(&mut self, i: usize, pcm: &mut Option<Arc<PcmBuffer>>) {
        let s = &mut self.slots[i];
        std::mem::swap(&mut s.pcm, pcm);
        s.on = false;
        s.armed = false;
        s.env = 0.0;
        s.tail_env = 0.0;
    }

    pub fn trigger(&mut self, i: usize, clock_running: bool) {
        let quantize = self.quantize.load(Ordering::Relaxed);
        let s = &mut self.slots[i];
        if s.pcm.is_none() {
            return;
        }
        let mode = s.mode();
        if mode == PadMode::Loop && (s.on || s.armed) {
            s.armed = false;
            s.env_target = 0.0;
            return;
        }
        if mode == PadMode::Loop && clock_running && quantize {
            s.armed = true;
            return;
        }
        s.start();
    }

    pub fn release(&mut self, i: usize) {
        let s = &mut self.slots[i];
        if s.mode() == PadMode::Hold {
            s.env_target = 0.0;
        }
    }

    pub fn stop_all(&mut self) {
        for s in &mut self.slots {
            s.armed = false;
            s.env_target = 0.0;
        }
    }

    pub fn active_mask(&self) -> u32 {
        let mut m = 0u32;
        for (i, s) in self.slots.iter().enumerate() {
            if s.on || s.armed {
                m |= 1u32 << i;
            }
        }
        m
    }

    pub fn process(&mut self, c: &FxClock, out: &mut StereoBlock, n: usize) -> bool {
        let mut any = false;
        let beat = c.beat.floor() != (c.beat + c.beats_per_frame * n as f64).floor();
        let step = 1.0 / (0.004 * self.sr);
        let mut l = [0.0_f32; K_BLOCK];
        let mut r = [0.0_f32; K_BLOCK];

        for s in &mut self.slots {
            if s.armed && beat {
                s.armed = false;
                s.start();
            }
            if (!s.on && s.tail_env <= 0.0) || s.pcm.is_none() {
                continue;
            }
            if !any {
                out.clear(n);
                any = true;
            }
            let pcm = s.pcm.as_ref().unwrap();
            let v = pcm.view();
            let is_loop = s.mode() == PadMode::Loop;
            let mut rate = pcm.sample_rate() as f64 / self.sr as f64;
            let bpm = f32::from_bits(s.bpm.load(Ordering::Relaxed));
            if is_loop && bpm > 0.0 {
                rate *= clamp_f64(c.beats_per_frame * self.sr as f64 * 60.0 / bpm as f64, 0.5, 2.0);
            }
            let g = f32::from_bits(s.gain.load(Ordering::Relaxed));

            if s.on {
                if is_loop && v.frames > 0 && rate > 0.0 {
                    let mut done = 0usize;
                    while done < n {
                        let rem = v.frames as f64 - s.pos;
                        let take = if rem <= 0.0 {
                            1
                        } else {
                            clamp_i32((rem / rate).ceil() as i32, 1, (n - done) as i32) as usize
                        };
                        s.pos = read_varispeed(
                            &v,
                            s.pos,
                            rate,
                            0.0,
                            &mut l[done..done + take],
                            &mut r[done..done + take],
                            take,
                        );
                        done += take;
                        if s.pos >= v.frames as f64 {
                            s.pos %= v.frames as f64;
                        }
                    }
                } else {
                    s.pos = read_varispeed(&v, s.pos, rate, 0.0, &mut l[..n], &mut r[..n], n);
                    if s.pos >= v.frames as f64 {
                        s.on = false;
                    }
                }
                for i in 0..n {
                    s.env += clamp_f32(s.env_target - s.env, -step, step * 6.0);
                    out.l[i] += l[i] * s.env * g;
                    out.r[i] += r[i] * s.env * g;
                }
                if s.env_target <= 0.0 && s.env <= 0.0 {
                    s.on = false;
                }
            }
            if s.tail_env > 0.0 {
                s.tail_pos = read_varispeed(&v, s.tail_pos, rate, 0.0, &mut l[..n], &mut r[..n], n);
                for i in 0..n {
                    s.tail_env = (s.tail_env - step).max(0.0);
                    out.l[i] += l[i] * s.tail_env * g;
                    out.r[i] += r[i] * s.tail_env * g;
                }
            }
        }
        any
    }
}
