use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU32, Ordering};
use std::sync::Arc;

use crate::dsp::common::{
    clamp_f32, clamp_f64, clamp_i32, monotonic_ns, wrap_centered, StereoBlock, K_BLOCK, PI, PI_D,
};
use crate::dsp::sinc::read_varispeed;
use crate::dsp::spsc_ring::SlotRing;
use crate::engine::beat_grid::BeatGrid;
use crate::engine::pcm_buffer::PcmBuffer;

pub type OnsetList = Vec<i32>;

#[derive(Clone, Copy, Default)]
pub struct LeaderClock {
    pub valid: bool,
    pub beat: f64,
    pub beats_per_frame: f64,
}

#[derive(Clone, Copy, Default)]
pub struct JogEvent {
    pub time_ns: i64,
    pub frames: f64,
    pub session: u32,
}

#[repr(u32)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum DeckEvent {
    Ended = 1,
}

const K_SPLICE_MS: f64 = 5.0;
const K_DRIFT_FADE_MS: f64 = 9.0;
const K_DRIFT_MIN_MS: f64 = 6.0;
const K_DRIFT_MAX_MS: f64 = 15.0;
const K_HOLD_MS: f64 = 45.0;
const K_MATCH_MS: f64 = 14.0;
const K_JOG_DELAY_NS: i64 = 14_000_000;
const K_PLATTER_OMEGA: f64 = 2.0 * PI_D * 38.0;

#[derive(Clone, Copy, Default)]
struct Tail {
    on: bool,
    pos: f64,
    rate: f64,
    i: i32,
    len: i32,
    rho: f32,
    g0: f32,
}

/// Shared atomic parameters written by control threads and read by the audio thread.
pub struct DeckParams {
    pub tempo: AtomicU32,
    pub key_shift: AtomicU32,
    pub bend: AtomicU32,
    pub start_sec: AtomicU32,
    pub brake_sec: AtomicU32,
    pub keylock: AtomicBool,
    pub slip: AtomicBool,
    pub quantize: AtomicBool,
    pub click: AtomicBool,
    pub sync_beats: AtomicI32,
    pub jog: SlotRing<JogEvent>,
}

impl Default for DeckParams {
    fn default() -> Self {
        Self {
            tempo: AtomicU32::new(0.0_f32.to_bits()),
            key_shift: AtomicU32::new(0.0_f32.to_bits()),
            bend: AtomicU32::new(0.0_f32.to_bits()),
            start_sec: AtomicU32::new(0.0_f32.to_bits()),
            brake_sec: AtomicU32::new(0.0_f32.to_bits()),
            keylock: AtomicBool::new(true),
            slip: AtomicBool::new(false),
            quantize: AtomicBool::new(true),
            click: AtomicBool::new(false),
            sync_beats: AtomicI32::new(4),
            jog: SlotRing::new(256),
        }
    }
}

impl DeckParams {
    #[inline]
    pub fn get_tempo(&self) -> f32 {
        f32::from_bits(self.tempo.load(Ordering::Relaxed))
    }
    #[inline]
    pub fn set_tempo(&self, v: f32) {
        self.tempo.store(v.to_bits(), Ordering::Relaxed);
    }
    #[inline]
    pub fn get_key_shift(&self) -> f32 {
        f32::from_bits(self.key_shift.load(Ordering::Relaxed))
    }
    #[inline]
    pub fn set_key_shift(&self, v: f32) {
        self.key_shift.store(v.to_bits(), Ordering::Relaxed);
    }
    #[inline]
    pub fn get_bend(&self) -> f32 {
        f32::from_bits(self.bend.load(Ordering::Relaxed))
    }
    #[inline]
    pub fn set_bend(&self, v: f32) {
        self.bend.store(v.to_bits(), Ordering::Relaxed);
    }
    #[inline]
    pub fn get_start_sec(&self) -> f32 {
        f32::from_bits(self.start_sec.load(Ordering::Relaxed))
    }
    #[inline]
    pub fn set_start_sec(&self, v: f32) {
        self.start_sec.store(v.to_bits(), Ordering::Relaxed);
    }
    #[inline]
    pub fn get_brake_sec(&self) -> f32 {
        f32::from_bits(self.brake_sec.load(Ordering::Relaxed))
    }
    #[inline]
    pub fn set_brake_sec(&self, v: f32) {
        self.brake_sec.store(v.to_bits(), Ordering::Relaxed);
    }
}

/// One player. All methods on `Deck` are called exclusively from the audio thread.
pub struct Deck {
    sr: f32,
    sr_ratio: f64,
    pcm: Option<Arc<PcmBuffer>>,
    grid: Option<Arc<BeatGrid>>,
    onsets: Option<Arc<OnsetList>>,

    playing: bool,
    moving: bool,
    cue_preview: bool,
    pos: f64,
    slip_pos: f64,
    cue: f64,
    voice: f64,
    rate: f64,
    cruise: f64,
    motor: f64,
    seen_tempo: f32,
    dir: i32,
    censor: bool,
    speed_gain: f32,

    lock: bool,
    voice_rate: f64,
    last_onset: f64,
    hold_until: f64,
    probe: i32,

    diverted: bool,
    loop_on: bool,
    rolling: bool,
    loop_in: f64,
    loop_out: f64,
    loop_beats: f64,
    loop_open: bool,

    held: bool,
    coasting: bool,
    vel: f64,
    coast_tau: f64,
    jog_base: f64,
    jog_a: JogEvent,
    jog_b: JogEvent,
    jog_clock: i64,
    jog_session: u32,
    anchored: bool,
    starved: bool,

    sync: bool,
    sync_mul: f64,
    phase_offset: f64,
    phase_error: f64,
    airtime: i64,

    tails: [Tail; 3],
    in_i: i32,
    in_len: i32,
    in_rho: f32,

    click_env: f32,
    click_phase: f32,
    click_freq: f32,
    events: u32,
}

impl Default for Deck {
    fn default() -> Self {
        Self {
            sr: 48_000.0,
            sr_ratio: 1.0,
            pcm: None,
            grid: None,
            onsets: None,
            playing: false,
            moving: false,
            cue_preview: false,
            pos: 0.0,
            slip_pos: 0.0,
            cue: 0.0,
            voice: 0.0,
            rate: 0.0,
            cruise: 1.0,
            motor: 0.0,
            seen_tempo: 0.0,
            dir: 1,
            censor: false,
            speed_gain: 1.0,
            lock: false,
            voice_rate: 1.0,
            last_onset: -1.0,
            hold_until: -1.0,
            probe: 0,
            diverted: false,
            loop_on: false,
            rolling: false,
            loop_in: 0.0,
            loop_out: 0.0,
            loop_beats: 0.0,
            loop_open: false,
            held: false,
            coasting: false,
            vel: 0.0,
            coast_tau: 0.05,
            jog_base: 0.0,
            jog_a: JogEvent::default(),
            jog_b: JogEvent::default(),
            jog_clock: 0,
            jog_session: 0,
            anchored: false,
            starved: false,
            sync: false,
            sync_mul: 1.0,
            phase_offset: 0.0,
            phase_error: 0.0,
            airtime: 0,
            tails: [Tail::default(); 3],
            in_i: 0,
            in_len: 0,
            in_rho: 0.0,
            click_env: 0.0,
            click_phase: 0.0,
            click_freq: 0.0,
            events: 0,
        }
    }
}

impl Deck {
    pub fn setup(&mut self, sample_rate: f32) {
        self.sr = sample_rate;
        if let Some(ref pcm) = self.pcm {
            self.sr_ratio = pcm.sample_rate() as f64 / self.sr as f64;
        }
        for t in &mut self.tails {
            t.on = false;
        }
        self.in_i = 0;
        self.in_len = 0;
        self.rate = 0.0;
    }

    pub fn swap_track(
        &mut self,
        pcm: &mut Option<Arc<PcmBuffer>>,
        grid: &mut Option<Arc<BeatGrid>>,
        onsets: &mut Option<Arc<OnsetList>>,
        start_frame: f64,
        params: &DeckParams,
    ) {
        std::mem::swap(&mut self.pcm, pcm);
        std::mem::swap(&mut self.grid, grid);
        std::mem::swap(&mut self.onsets, onsets);
        self.sr_ratio = self
            .pcm
            .as_ref()
            .map_or(1.0, |p| p.sample_rate() as f64 / self.sr as f64);
        self.playing = false;
        self.moving = false;
        self.cue_preview = false;
        self.held = false;
        self.coasting = false;
        self.diverted = false;
        self.loop_on = false;
        self.rolling = false;
        self.loop_open = false;
        self.loop_in = 0.0;
        self.loop_out = 0.0;
        self.loop_beats = 0.0;
        self.motor = 0.0;
        self.dir = 1;
        self.censor = false;
        self.lock = false;
        self.starved = false;
        self.pos = start_frame;
        self.voice = start_frame;
        self.slip_pos = start_frame;
        self.cue = start_frame;
        self.rate = 0.0;
        self.cruise = 1.0 + params.get_tempo() as f64;
        self.voice_rate = self.sr_ratio;
        self.last_onset = -1.0;
        self.hold_until = -1.0;
        self.phase_offset = 0.0;
        self.phase_error = 0.0;
        for t in &mut self.tails {
            t.on = false;
        }
        self.in_i = 0;
        self.in_len = 0;
        self.speed_gain = 1.0;
        self.click_env = 0.0;
    }

    pub fn swap_grid(&mut self, grid: &mut Option<Arc<BeatGrid>>) {
        std::mem::swap(&mut self.grid, grid);
        self.refresh_sync();
    }

    pub fn swap_onsets(&mut self, onsets: &mut Option<Arc<OnsetList>>) {
        std::mem::swap(&mut self.onsets, onsets);
        self.last_onset = -1.0;
    }

    #[inline]
    pub fn loaded(&self) -> bool {
        self.pcm.is_some()
    }
    #[inline]
    pub fn playing(&self) -> bool {
        self.playing && !self.cue_preview
    }
    #[inline]
    pub fn audible(&self) -> bool {
        self.moving
    }
    #[inline]
    pub fn synced(&self) -> bool {
        self.sync
    }
    #[inline]
    pub fn has_grid(&self) -> bool {
        self.grid.is_some()
    }
    #[inline]
    pub fn looping(&self) -> bool {
        self.loop_on
    }
    #[inline]
    pub fn rolling(&self) -> bool {
        self.rolling
    }
    #[inline]
    pub fn scratching(&self) -> bool {
        self.held
    }
    #[inline]
    pub fn buffering(&self) -> bool {
        self.starved
    }
    #[inline]
    pub fn cueing(&self) -> bool {
        self.cue_preview
    }
    #[inline]
    pub fn reversed(&self) -> bool {
        self.dir < 0
    }
    #[inline]
    pub fn position(&self) -> f64 {
        self.pos
    }
    #[inline]
    pub fn slip_position(&self) -> f64 {
        if self.diverted {
            self.slip_pos
        } else {
            self.pos
        }
    }
    #[inline]
    pub fn rate(&self) -> f64 {
        self.rate
    }
    #[inline]
    pub fn source_ratio(&self) -> f64 {
        self.sr_ratio
    }
    #[inline]
    pub fn cue(&self) -> f64 {
        self.cue
    }
    #[inline]
    pub fn loop_in_frame(&self) -> f64 {
        self.loop_in
    }
    #[inline]
    pub fn loop_out_frame(&self) -> f64 {
        self.loop_out
    }
    #[inline]
    pub fn sync_multiplier(&self) -> f64 {
        self.sync_mul
    }
    #[inline]
    pub fn phase_offset(&self) -> f64 {
        self.phase_offset
    }
    #[inline]
    pub fn airtime(&self) -> i64 {
        self.airtime
    }
    #[inline]
    pub fn cruise_rate(&self) -> f64 {
        self.cruise
    }
    #[inline]
    pub fn last_phase_error(&self) -> f32 {
        self.phase_error as f32
    }
    #[inline]
    pub fn set_anchored(&mut self, v: bool) {
        self.anchored = v;
    }

    #[inline]
    pub fn track_bpm(&self) -> f64 {
        match (&self.grid, &self.pcm) {
            (Some(g), Some(p)) => {
                60.0 * p.sample_rate() as f64 / g.frames_per_beat(clamp_f64(self.pos, 0.0, 1e15))
            }
            _ => 0.0,
        }
    }

    pub fn clock(&self) -> LeaderClock {
        let mut c = LeaderClock::default();
        let (Some(g), Some(_)) = (&self.grid, &self.pcm) else {
            return c;
        };
        if !self.playing() || self.motor < 1.0 || self.dir < 0 {
            return c;
        }
        let p = self.slip_position();
        let r = if self.diverted || self.held || self.coasting {
            self.cruise * self.sr_ratio
        } else {
            self.rate
        };
        c.valid = r > 0.0;
        c.beat = g.beat_at(p);
        c.beats_per_frame = r / g.frames_per_beat(p);
        c
    }

    #[inline]
    pub fn ready_frames(&self) -> f64 {
        self.pcm
            .as_ref()
            .map_or(0.0, |p| p.ready.load(Ordering::Acquire) as f64)
    }
    #[inline]
    pub fn total_frames(&self) -> f64 {
        self.pcm
            .as_ref()
            .map_or(0.0, |p| p.total.load(Ordering::Acquire) as f64)
    }
    #[inline]
    pub fn decoded(&self) -> bool {
        self.pcm
            .as_ref()
            .is_some_and(|p| p.complete.load(Ordering::Acquire))
    }
    #[inline]
    pub fn take_events(&mut self) -> u32 {
        let e = self.events;
        self.events = 0;
        e
    }

    #[inline]
    fn track_end(&self) -> i64 {
        let Some(ref p) = self.pcm else {
            return 0;
        };
        if p.complete.load(Ordering::Acquire) {
            p.total.load(Ordering::Relaxed)
        } else {
            i64::MAX
        }
    }

    fn quantised(&self, frame: f64, beats: f64, params: &DeckParams) -> f64 {
        if !params.quantize.load(Ordering::Relaxed) {
            return frame;
        }
        match &self.grid {
            Some(g) => g.frame_at((g.beat_at(frame) / beats).round() * beats),
            None => frame,
        }
    }

    // --- voices ---------------------------------------------------------------------------------

    #[inline]
    fn fade_in_gain(&self) -> f32 {
        if self.in_i >= self.in_len {
            return 1.0;
        }
        let mut w = (self.in_i as f32 + 0.5) / self.in_len as f32;
        w = w * w * (3.0 - 2.0 * w);
        w / (w * w + (1.0 - w) * (1.0 - w) + 2.0 * self.in_rho * w * (1.0 - w)).sqrt()
    }

    fn push_tail(&mut self, fade_frames: i32, rho: f32) {
        let g0 = self.fade_in_gain() * self.speed_gain;
        let mut slot = 0usize;
        for i in 0..self.tails.len() {
            if !self.tails[i].on {
                slot = i;
                break;
            }
            if self.tails[i].len - self.tails[i].i < self.tails[slot].len - self.tails[slot].i {
                slot = i;
            }
        }
        self.tails[slot] = Tail {
            on: true,
            pos: self.voice,
            rate: self.voice_rate,
            i: 0,
            len: fade_frames.max(8),
            rho,
            g0,
        };
    }

    fn splice(&mut self, new_voice_pos: f64, fade_frames: i32, rho: f32) {
        self.push_tail(fade_frames, rho);
        self.voice = new_voice_pos;
        self.in_i = 0;
        self.in_len = fade_frames.max(8);
        self.in_rho = rho;
        self.probe = 0;
    }

    fn silence_voice(&mut self) {
        if self.moving {
            self.push_tail((0.005 * self.sr) as i32, 1.0);
        }
        self.moving = false;
        self.in_i = 0;
        self.in_len = 0;
        self.rate = 0.0;
        self.lock = false;
    }

    fn jump_to(&mut self, frame: f64) {
        if self.moving {
            self.push_tail((0.005 * self.sr) as i32, 1.0);
            self.in_i = 0;
            self.in_len = (0.001 * self.sr) as i32;
            self.in_rho = 1.0;
        }
        self.pos = frame;
        self.voice = frame;
        self.last_onset = -1.0;
        self.hold_until = -1.0;
        if self.loop_on && (frame < self.loop_in - 1.0 || frame >= self.loop_out) {
            self.loop_on = false;
            self.rolling = false;
        }
    }

    // --- transport ------------------------------------------------------------------------------

    fn phase_error_at(&self, frame: f64, leader: &LeaderClock, beats: i32) -> f64 {
        let g = self.grid.as_ref().unwrap();
        let period = self.sync_mul.min(1.0) * beats as f64;
        wrap_centered(
            leader.beat * self.sync_mul + self.phase_offset - g.beat_at(frame),
            period,
        )
    }

    pub fn play(&mut self, leader: &LeaderClock, any_beat: bool, params: &DeckParams) {
        if self.pcm.is_none() {
            return;
        }
        if self.cue_preview {
            self.cue_preview = false;
            if self.sync && leader.valid && self.grid.is_some() {
                self.choose_sync_multiplier(leader);
                self.phase_offset = 0.0;
                let beats = if any_beat {
                    1
                } else {
                    params.sync_beats.load(Ordering::Relaxed).max(1)
                };
                let e = self.phase_error_at(self.pos, leader, beats);
                if e.abs() > 0.004 {
                    let g = self.grid.as_ref().unwrap();
                    let to = g.frame_at(g.beat_at(self.pos) + e);
                    self.jump_to(to);
                }
            }
            return;
        }
        if self.playing {
            return;
        }
        let end = self.track_end() as f64;
        if self.pos >= end - 1.0 {
            self.pos = if self.cue < end - 1.0 { self.cue } else { 0.0 };
        }
        if self.sync && leader.valid && self.grid.is_some() {
            self.choose_sync_multiplier(leader);
            self.phase_offset = 0.0;
            let beats = if any_beat {
                1
            } else {
                params.sync_beats.load(Ordering::Relaxed).max(1)
            };
            let e = self.phase_error_at(self.pos, leader, beats);
            let g = self.grid.as_ref().unwrap();
            self.pos = g.frame_at(g.beat_at(self.pos) + e);
        }
        self.playing = true;
        if !self.held {
            self.coasting = false;
            self.voice = self.pos;
            if params.get_start_sec() <= 0.0 {
                self.motor = 1.0;
            }
            if !self.moving {
                self.rate = 0.0;
                self.in_i = 0;
                self.in_len = (0.0007 * self.sr) as i32;
                self.in_rho = 1.0;
                self.speed_gain = 1.0;
            }
            self.moving = true;
        }
    }

    pub fn pause(&mut self, params: &DeckParams) {
        if self.pcm.is_none() {
            return;
        }
        self.cue_preview = false;
        if !self.playing {
            return;
        }
        self.playing = false;
        if self.diverted && !self.held {
            self.slip_pos = self.pos;
            if !self.loop_on {
                self.diverted = false;
            }
        }
        if self.held {
            return;
        }
        if params.get_brake_sec() <= 0.0 {
            self.motor = 0.0;
            self.silence_voice();
            self.voice = self.pos;
        }
    }

    pub fn cue_down(&mut self, params: &DeckParams) {
        let Some(ref pcm) = self.pcm else {
            return;
        };
        let src_sr = pcm.sample_rate() as f64;
        if self.playing && !self.cue_preview {
            self.playing = false;
            self.motor = 0.0;
            self.coasting = false;
            self.diverted = false;
            if self.loop_on && (self.cue < self.loop_in - 1.0 || self.cue >= self.loop_out) {
                self.loop_on = false;
                self.rolling = false;
            }
            self.silence_voice();
            self.pos = self.cue;
            self.voice = self.cue;
            return;
        }
        if (self.pos - self.cue).abs() > 0.004 * src_sr {
            self.cue = clamp_f64(self.quantised(self.pos, 1.0, params), 0.0, 1e15);
            self.pos = self.cue;
            self.voice = self.cue;
            return;
        }
        self.cue_preview = true;
        self.playing = true;
        self.motor = 1.0;
        self.pos = self.cue;
        self.voice = self.cue;
        self.rate = 0.0;
        self.in_i = 0;
        self.in_len = (0.0007 * self.sr) as i32;
        self.in_rho = 1.0;
        self.speed_gain = 1.0;
        self.moving = true;
    }

    pub fn cue_up(&mut self) {
        if !self.cue_preview {
            return;
        }
        self.cue_preview = false;
        self.playing = false;
        self.motor = 0.0;
        self.silence_voice();
        self.pos = self.cue;
        self.voice = self.cue;
    }

    pub fn set_cue(&mut self, frame: f64) {
        self.cue = frame;
    }

    pub fn seek(&mut self, mut frame: f64, keep: i32, leader: Option<&LeaderClock>, params: &DeckParams) {
        if self.pcm.is_none() {
            return;
        }
        let keep_phase = keep != 0;
        let unit = if keep == 2 { 4.0 } else { 1.0 };
        let quant = params.quantize.load(Ordering::Relaxed);
        let slip = params.slip.load(Ordering::Relaxed);
        if keep_phase && self.playing && quant {
            if let Some(ref g) = self.grid {
                let tgt = g.beat_at(frame);
                let ref_beat = if self.sync {
                    if let Some(l) = leader.filter(|l| l.valid) {
                        l.beat * self.sync_mul + self.phase_offset
                    } else {
                        g.beat_at(self.slip_position())
                    }
                } else {
                    g.beat_at(self.slip_position())
                };
                frame = g.frame_at(tgt + unit * wrap_centered((ref_beat - tgt) / unit, 1.0));
            }
        }
        if slip && self.playing && keep_phase {
            self.divert();
        }
        if !self.playing && !self.held {
            self.motor = 0.0;
            self.coasting = false;
            self.silence_voice();
        }
        self.jump_to(frame);
        if !(slip && keep_phase) && !self.loop_on {
            self.diverted = false;
        }
    }

    pub fn beat_jump(&mut self, beats: f64) {
        let Some(ref pcm) = self.pcm else {
            return;
        };
        if self.loop_on && !self.rolling {
            self.loop_move(beats);
            return;
        }
        let to = match &self.grid {
            Some(g) => g.frame_at(g.beat_at(self.pos) + beats),
            None => self.pos + beats * 0.5 * pcm.sample_rate() as f64,
        };
        let max_f = (pcm.ready.load(Ordering::Relaxed) - 1).max(0) as f64;
        self.jump_to(clamp_f64(to, 0.0, max_f));
    }

    // --- slip -----------------------------------------------------------------------------------

    fn divert(&mut self) {
        if self.diverted {
            return;
        }
        self.diverted = true;
        self.slip_pos = self.pos;
    }

    fn rejoin(&mut self, align: bool, params: &DeckParams) {
        if !self.diverted {
            return;
        }
        self.diverted = false;
        if !self.playing {
            return;
        }
        if params.slip.load(Ordering::Relaxed) || self.rolling || self.censor {
            let mut to = self.slip_pos;
            if self.loop_on && self.loop_out > self.loop_in {
                let len = self.loop_out - self.loop_in;
                to = self.loop_in + ((to - self.loop_in) % len + len) % len;
            }
            self.jump_to(to);
            return;
        }
        if align {
            if let Some(ref g) = self.grid {
                let b = g.beat_at(self.pos);
                let e = wrap_centered(g.beat_at(self.slip_pos) - b, 1.0);
                if e.abs() > 0.003 {
                    let mut to = g.frame_at(b + e);
                    if self.loop_on && self.loop_out > self.loop_in {
                        let len = self.loop_out - self.loop_in;
                        to = self.loop_in + ((to - self.loop_in) % len + len) % len;
                    }
                    self.jump_to(to);
                }
            }
        }
    }

    pub fn slip_release(&mut self, params: &DeckParams) {
        self.rejoin(false, params);
    }

    // --- loops ----------------------------------------------------------------------------------

    pub fn set_loop(&mut self, in_f: f64, out_f: f64, active: bool, params: &DeckParams) {
        if self.pcm.is_none() || out_f - in_f < 32.0 {
            return;
        }
        self.loop_in = in_f;
        self.loop_out = out_f;
        self.loop_beats = match &self.grid {
            Some(g) => g.beat_at(out_f) - g.beat_at(in_f),
            None => 0.0,
        };
        self.loop_open = false;
        if active && !self.loop_on {
            self.divert();
        }
        if !active && self.loop_on {
            self.loop_exit(params);
            return;
        }
        self.loop_on = active;
    }

    pub fn auto_loop(&mut self, beats: f64, params: &DeckParams) {
        let Some(ref pcm) = self.pcm else {
            return;
        };
        let src_sr = pcm.sample_rate() as f64;
        if self.loop_on && (self.loop_beats - beats).abs() < 1e-4 {
            self.loop_exit(params);
            return;
        }
        let quant = params.quantize.load(Ordering::Relaxed);
        let mut in_f = self.loop_in;
        let out_f;
        if let Some(ref g) = self.grid {
            if !self.loop_on {
                let b = g.beat_at(self.pos);
                let unit = beats.min(1.0);
                in_f = if quant {
                    g.frame_at((b / unit + 0.15).floor() * unit)
                } else {
                    self.pos
                };
            }
            out_f = g.frame_at(g.beat_at(in_f) + beats);
        } else {
            if !self.loop_on {
                in_f = self.pos;
            }
            out_f = in_f + beats * 0.5 * src_sr;
        }
        let has_grid = self.grid.is_some();
        self.set_loop(in_f, out_f, true, params);
        if !has_grid {
            self.loop_beats = beats;
        }
    }

    pub fn loop_in_cmd(&mut self, params: &DeckParams) {
        if self.pcm.is_none() {
            return;
        }
        if self.loop_on {
            self.loop_exit(params);
        }
        self.loop_in = self.quantised(self.pos, 1.0, params);
        self.loop_out = 0.0;
        self.loop_open = true;
    }

    pub fn loop_out_cmd(&mut self, params: &DeckParams) {
        if self.pcm.is_none() || self.loop_on || !self.loop_open {
            return;
        }
        let mut out_f = self.quantised(self.pos, 1.0, params);
        if out_f <= self.loop_in {
            if let Some(ref g) = self.grid {
                out_f = g.frame_at(g.beat_at(self.loop_in) + 1.0);
            }
        }
        if out_f <= self.loop_in {
            return;
        }
        self.set_loop(self.loop_in, out_f, true, params);
    }

    pub fn loop_exit(&mut self, params: &DeckParams) {
        if !self.loop_on {
            return;
        }
        self.loop_on = false;
        self.rejoin(true, params);
        self.rolling = false;
    }

    pub fn loop_resize(&mut self, factor: f64) {
        let Some(ref pcm) = self.pcm else {
            return;
        };
        if self.loop_out <= self.loop_in {
            return;
        }
        let new_beats = self.loop_beats * factor;
        let out_f = match &self.grid {
            Some(g) if new_beats > 0.0 => g.frame_at(g.beat_at(self.loop_in) + new_beats),
            _ => self.loop_in + (self.loop_out - self.loop_in) * factor,
        };
        let len = out_f - self.loop_in;
        let unit = self
            .grid
            .as_ref()
            .map_or(0.5 * pcm.sample_rate() as f64, |g| {
                g.frames_per_beat(self.loop_in)
            });
        if len < unit / 64.0 - 1.0 || len > unit * 512.0 + 1.0 {
            return;
        }
        self.loop_out = out_f;
        self.loop_beats = new_beats;
    }

    pub fn loop_move(&mut self, beats: f64) {
        let Some(ref pcm) = self.pcm else {
            return;
        };
        if self.loop_out <= self.loop_in {
            return;
        }
        let old_in = self.loop_in;
        let in_f = match &self.grid {
            Some(g) => g.frame_at(g.beat_at(self.loop_in) + beats),
            None => self.loop_in + beats * 0.5 * pcm.sample_rate() as f64,
        };
        if in_f < 0.0 {
            return;
        }
        let out_f = match &self.grid {
            Some(g) if self.loop_beats > 0.0 => g.frame_at(g.beat_at(in_f) + self.loop_beats),
            _ => in_f + (self.loop_out - old_in),
        };
        if out_f <= in_f + 16.0 {
            return;
        }
        let shift = in_f - old_in;
        self.loop_in = in_f;
        self.loop_out = out_f;
        if self.loop_on && self.pos >= old_in {
            let target = clamp_f64(self.pos + shift, self.loop_in, self.loop_out - 1.0);
            self.jump_to(target);
        }
    }

    pub fn reloop(&mut self, params: &DeckParams) {
        if self.pcm.is_none() || self.loop_out <= self.loop_in {
            return;
        }
        if self.loop_on {
            self.loop_exit(params);
            return;
        }
        self.divert();
        let mut to = self.loop_in;
        if self.playing && params.quantize.load(Ordering::Relaxed) {
            if let Some(ref g) = self.grid {
                let tgt = g.beat_at(self.loop_in);
                to = g.frame_at(tgt + wrap_centered(g.beat_at(self.slip_pos) - tgt, 1.0));
            }
        }
        self.jump_to(to);
        self.loop_on = true;
    }

    pub fn roll_start(&mut self, beats: f64, params: &DeckParams) {
        let Some(ref pcm) = self.pcm else {
            return;
        };
        let src_sr = pcm.sample_rate() as f64;
        if !self.playing {
            return;
        }
        if self.loop_on && !self.rolling {
            self.loop_exit(params);
        }
        let resize = self.rolling;
        self.divert();
        self.rolling = true;
        let mut in_f = self.loop_in;
        if !resize {
            if let Some(ref g) = self.grid {
                if params.quantize.load(Ordering::Relaxed) {
                    let unit = beats.min(1.0);
                    in_f = g.frame_at((g.beat_at(self.pos) / unit + 0.15).floor() * unit);
                } else {
                    in_f = self.pos;
                }
            } else {
                in_f = self.pos;
            }
        }
        self.loop_in = in_f;
        self.loop_out = match &self.grid {
            Some(g) => g.frame_at(g.beat_at(in_f) + beats),
            None => in_f + beats * 0.5 * src_sr,
        };
        self.loop_beats = beats;
        self.loop_on = true;
        self.loop_open = false;
    }

    pub fn roll_end(&mut self, params: &DeckParams) {
        if !self.rolling {
            return;
        }
        self.loop_on = false;
        self.rejoin(false, params);
        self.rolling = false;
        self.loop_in = 0.0;
        self.loop_out = 0.0;
        self.loop_beats = 0.0;
    }

    pub fn reverse(&mut self, on: bool, censor: bool, params: &DeckParams) {
        if self.pcm.is_none() || (self.dir < 0) == on {
            return;
        }
        if on {
            self.divert();
            self.censor = censor;
            self.dir = -1;
            if self.moving {
                self.splice(self.pos, (0.004 * self.sr) as i32, 0.0);
            }
        } else {
            self.dir = 1;
            let jumps = censor || params.slip.load(Ordering::Relaxed);
            if self.moving && !jumps {
                self.splice(self.pos, (0.004 * self.sr) as i32, 0.0);
            }
            self.rejoin(true, params);
            self.censor = false;
        }
        self.rate = 0.0;
    }

    pub fn spinback(&mut self) {
        if self.pcm.is_none() || !self.moving {
            return;
        }
        self.playing = false;
        self.cue_preview = false;
        self.diverted = false;
        if self.loop_on {
            self.loop_on = false;
            self.rolling = false;
        }
        self.motor = 0.0;
        if self.voice != self.pos {
            self.splice(self.pos, (0.004 * self.sr) as i32, 0.5);
        }
        self.coasting = true;
        self.coast_tau = 0.33;
        self.vel = -6.5 * self.sr_ratio;
        self.rate = self.vel;
    }

    // --- platter --------------------------------------------------------------------------------

    pub fn platter_down(&mut self, session: u32) {
        if self.pcm.is_none() {
            return;
        }
        self.jog_session = session;
        let now = monotonic_ns() - K_JOG_DELAY_NS;
        let ev = JogEvent {
            time_ns: now,
            frames: 0.0,
            session,
        };
        self.jog_a = ev;
        self.jog_b = ev;
        self.jog_clock = now;
        if !self.held {
            if self.playing {
                self.divert();
            }
            self.held = true;
            self.coasting = false;
            self.vel = if self.moving { self.rate } else { 0.0 };
            if self.moving && self.voice != self.pos {
                self.splice(self.pos, (0.004 * self.sr) as i32, 0.6);
            }
            if !self.moving {
                self.voice = self.pos;
                self.speed_gain = 0.0;
                self.in_i = 0;
                self.in_len = 0;
            }
            self.moving = true;
        }
        self.jog_base = self.pos;
    }

    pub fn platter_up(&mut self, params: &DeckParams) {
        if !self.held {
            return;
        }
        self.held = false;
        self.coasting = true;
        if self.playing {
            self.coast_tau = 0.045;
            self.motor = 1.0;
            let snap = params.slip.load(Ordering::Relaxed)
                || ((self.sync || self.anchored) && self.grid.is_some() && self.dir > 0);
            if snap && self.diverted {
                let keep = self.loop_on;
                self.rejoin(true, params);
                self.diverted = keep;
                self.coasting = false;
                self.vel = self.cruise * self.sr_ratio * self.dir as f64;
                self.rate = self.vel;
            } else if !self.loop_on {
                self.diverted = false;
            }
        } else {
            self.coast_tau = 0.20;
            self.diverted = self.loop_on;
        }
    }

    fn track_platter(&mut self, n: usize, params: &DeckParams) {
        self.jog_clock += (n as f64 * 1e9 / self.sr as f64) as i64;
        let real = monotonic_ns() - K_JOG_DELAY_NS;
        let err = real - self.jog_clock;
        if err.abs() > 40_000_000 {
            self.jog_clock = real;
        } else {
            self.jog_clock += err / 64;
        }
        while self.jog_b.time_ns <= self.jog_clock {
            let Some(e) = params.jog.pop() else {
                break;
            };
            if e.session != self.jog_session {
                continue;
            }
            self.jog_a = self.jog_b;
            self.jog_b = e;
            if self.jog_b.time_ns - self.jog_a.time_ns > 24_000_000 {
                self.jog_a.time_ns = self.jog_b.time_ns - 12_000_000;
            }
        }
        let mut target = self.jog_b.frames;
        let mut speed = 0.0_f64;
        if self.jog_clock < self.jog_b.time_ns && self.jog_b.time_ns > self.jog_a.time_ns {
            let span = (self.jog_b.time_ns - self.jog_a.time_ns) as f64;
            let w = clamp_f64((self.jog_clock - self.jog_a.time_ns) as f64 / span, 0.0, 1.0);
            target = self.jog_a.frames + (self.jog_b.frames - self.jog_a.frames) * w;
            speed = (self.jog_b.frames - self.jog_a.frames) / (span * 1e-9);
        }
        let dt = n as f64 / self.sr as f64;
        let mut v = self.vel * self.sr as f64;
        v += dt
            * (K_PLATTER_OMEGA * K_PLATTER_OMEGA * (self.jog_base + target - self.pos)
                + 2.0 * K_PLATTER_OMEGA * (speed - v));
        self.vel = clamp_f64(v / self.sr as f64, -24.0 * self.sr_ratio, 24.0 * self.sr_ratio);
    }

    // --- sync -----------------------------------------------------------------------------------

    fn choose_sync_multiplier(&mut self, leader: &LeaderClock) {
        let mine = self.grid.as_ref().unwrap().frames_per_beat(self.pos) / self.sr_ratio;
        let ratio = leader.beats_per_frame * mine;
        let mut best = 1e9_f64;
        for mul in [1.0_f64, 0.5, 2.0] {
            let d = (ratio * mul).log2().abs() + if mul == 1.0 { 0.0 } else { 0.05 };
            if d < best {
                best = d;
                self.sync_mul = mul;
            }
        }
    }

    pub fn set_sync(&mut self, on: bool, leader: &LeaderClock, params: &DeckParams) {
        if !on && !self.sync {
            return;
        }
        if !on {
            self.sync = false;
            params.set_tempo((self.cruise - 1.0) as f32);
            return;
        }
        self.sync = true;
        self.phase_offset = 0.0;
        if leader.valid && self.grid.is_some() && self.pcm.is_some() {
            self.choose_sync_multiplier(leader);
            if self.playing && !self.held {
                let beats = params.sync_beats.load(Ordering::Relaxed).max(1);
                let e = self.phase_error_at(self.slip_position(), leader, beats);
                if e.abs() > 0.004 {
                    self.skip_beats(e);
                }
            }
        }
    }

    fn skip_beats(&mut self, beats: f64) {
        let target = {
            let g = self.grid.as_ref().unwrap();
            let t = g.frame_at(g.beat_at(self.pos) + beats);
            if self.diverted {
                self.slip_pos = g.frame_at(g.beat_at(self.slip_pos) + beats);
            }
            t
        };
        let looping = self.loop_on;
        let mut to = target;
        if looping && self.loop_out > self.loop_in {
            let len = self.loop_out - self.loop_in;
            to = self.loop_in + ((to - self.loop_in) % len + len) % len;
        }
        self.loop_on = false;
        self.jump_to(to);
        self.loop_on = looping;
    }

    pub fn catch_up(&mut self, leader: &LeaderClock) {
        if !self.sync
            || !leader.valid
            || self.grid.is_none()
            || self.pcm.is_none()
            || !self.playing
            || self.held
            || self.coasting
            || self.dir < 0
        {
            return;
        }
        self.choose_sync_multiplier(leader);
        let e = self.phase_error_at(self.slip_position(), leader, 1);
        if e.abs() > 0.06 {
            self.skip_beats(e);
        }
    }

    pub fn rebase(&mut self, led: bool, offset: f64, mul: f64) {
        self.phase_offset = if led {
            -offset / mul
        } else {
            self.phase_offset - offset * self.sync_mul / mul
        };
    }

    pub fn become_leader(&mut self, params: &DeckParams) {
        self.phase_offset = 0.0;
        if self.sync {
            params.set_tempo((self.cruise - 1.0) as f32);
        }
        self.seen_tempo = params.get_tempo();
    }

    fn refresh_sync(&mut self) {
        self.phase_offset = 0.0;
        if let Some(ref g) = self.grid {
            if self.loop_out > self.loop_in {
                self.loop_beats = g.beat_at(self.loop_out) - g.beat_at(self.loop_in);
            }
        }
    }

    // --- per block ------------------------------------------------------------------------------

    fn update_speed(&mut self, n: usize, leader: Option<&LeaderClock>, params: &DeckParams) {
        let nudge = params.get_bend() as f64;
        let mut r: f64;
        let fader = params.get_tempo();
        if self.sync && leader.is_some_and(|l| l.valid) && self.grid.is_some() {
            let l = leader.unwrap();
            let p = self.slip_position();
            let fpb = self.grid.as_ref().unwrap().frames_per_beat(p);
            r = l.beats_per_frame * self.sync_mul * fpb;
            self.cruise = r / self.sr_ratio;
            let steady = self.playing() && self.motor >= 1.0 && !self.held && !self.coasting && self.dir > 0;
            if nudge != 0.0 {
                r *= 1.0 + nudge;
                if steady {
                    let g = self.grid.as_ref().unwrap();
                    self.phase_offset = wrap_centered(
                        g.beat_at(p + r * n as f64) - l.beat * self.sync_mul,
                        self.sync_mul.min(1.0),
                    );
                }
            } else if steady {
                let e = self.phase_error_at(p + r * n as f64, l, 1);
                self.phase_error = e;
                r += clamp_f64(e * fpb / (0.055 * self.sr as f64), -0.03 * r, 0.03 * r);
            }
        } else {
            if !(self.sync && leader.is_some()) || fader != self.seen_tempo {
                self.cruise = 1.0 + fader as f64;
            }
            r = self.cruise * self.sr_ratio * (1.0 + nudge);
        }
        self.seen_tempo = fader;

        if self.playing {
            if self.motor < 1.0 {
                let s = params.get_start_sec();
                self.motor = if s > 0.0 {
                    (self.motor + n as f64 / (s as f64 * self.sr as f64)).min(1.0)
                } else {
                    1.0
                };
            }
        } else if self.motor > 0.0 {
            let s = params.get_brake_sec();
            self.motor = if s > 0.0 {
                (self.motor - n as f64 / (s as f64 * self.sr as f64)).max(0.0)
            } else {
                0.0
            };
            if self.motor <= 0.0 && !self.held && !self.coasting {
                self.moving = false;
            }
        }
        let free = r * self.motor * self.dir as f64;

        if self.diverted && self.playing {
            self.slip_pos += r * n as f64;
        }

        if self.held {
            self.track_platter(n, params);
        } else if self.coasting {
            self.vel = free + (self.vel - free) * (-(n as f64) / (self.coast_tau * self.sr as f64)).exp();
            if (self.vel - free).abs() < 0.004 * self.sr_ratio {
                self.coasting = false;
                self.vel = free;
                if !self.playing && self.motor <= 0.0 {
                    self.moving = false;
                }
            }
        } else {
            self.vel = free;
        }
    }

    fn similarity(&self, a: f64, b: f64) -> f32 {
        let Some(ref pcm) = self.pcm else {
            return 0.0;
        };
        let d = PcmBuffer::K_LOW_DECIM;
        let low = pcm.low();
        let have = pcm.low_frames();
        let w = (K_MATCH_MS * 0.001 * pcm.sample_rate() as f64 / d as f64) as i64;
        let ia = (a / d as f64) as i64;
        let ib = (b / d as f64) as i64;
        if ia < 0 || ib < 0 || ia + w > have || ib + w > have {
            return 0.0;
        }
        let mut xy = 0.0_f32;
        let mut xx = 1.0_f32;
        let mut yy = 1.0_f32;
        for k in 0..w {
            let x = low[(ia + k) as usize].load(Ordering::Relaxed) as f32;
            let y = low[(ib + k) as usize].load(Ordering::Relaxed) as f32;
            xy += x * y;
            xx += x * x;
            yy += y * y;
        }
        clamp_f32(xy / (xx * yy).sqrt(), 0.0, 1.0)
    }

    fn best_match(&self, lo: f64, hi: f64) -> (f64, f32) {
        let Some(ref pcm) = self.pcm else {
            return ((lo + hi) * 0.5, 0.0);
        };
        let d = PcmBuffer::K_LOW_DECIM;
        let low = pcm.low();
        let have = pcm.low_frames();
        let w = (K_MATCH_MS * 0.001 * pcm.sample_rate() as f64 / d as f64) as i64;
        let ref_i = (self.voice / d as f64) as i64;
        let from = ((lo / d as f64) as i64).max(0);
        let to = (hi / d as f64) as i64;
        if ref_i < 0 || ref_i + w > have || to + w > have || to < from {
            return (clamp_f64((lo + hi) * 0.5, lo, hi), 0.0);
        }

        let mut xx = 1.0_f32;
        for k in 0..w {
            let x = low[(ref_i + k) as usize].load(Ordering::Relaxed) as f32;
            xx += x * x;
        }
        let mut best = -2.0_f32;
        let mut at = from;
        for g in from..=to {
            let mut xy = 0.0_f32;
            let mut yy = 1.0_f32;
            for k in 0..w {
                let fx = low[(ref_i + k) as usize].load(Ordering::Relaxed) as f32;
                let fy = low[(g + k) as usize].load(Ordering::Relaxed) as f32;
                xy += fx * fy;
                yy += fy * fy;
            }
            let rho = xy / (xx * yy).sqrt();
            if rho > best {
                best = rho;
                at = g;
            }
        }
        let rho_out = clamp_f32(best, 0.0, 1.0);

        let v = pcm.view();
        let a = self.voice as i64;
        let centre = a + (at - ref_i) * d;
        const K_WIN: i64 = 288;
        if a < 0 || centre < d || centre + d + K_WIN > v.frames || a + K_WIN > v.frames {
            return (centre as f64, rho_out);
        }
        let mut best_f = -1e30_f32;
        let mut best_lag = 0_i64;
        for lag in (-d + 1)..d {
            let mut xy = 0.0_f32;
            let mut yy = 1.0_f32;
            for k in 0..K_WIN {
                let x_idx = a + k;
                let y_idx = centre + lag + k;
                let fx = (v.sample_at(x_idx, 0) as i32 + v.sample_at(x_idx, 1) as i32) as f32;
                let fy = (v.sample_at(y_idx, 0) as i32 + v.sample_at(y_idx, 1) as i32) as f32;
                xy += fx * fy;
                yy += fy * fy;
            }
            let s = xy / yy.sqrt();
            if s > best_f {
                best_f = s;
                best_lag = lag;
            }
        }
        (
            (centre + best_lag) as f64 + (self.voice - self.voice.floor()),
            rho_out,
        )
    }

    fn handle_loop(&mut self, m: &mut usize, r: f64, q: f64) {
        let len = self.loop_out - self.loop_in;
        if len < 16.0 {
            return;
        }
        let lead = (K_SPLICE_MS * 0.001 * self.sr as f64 * r.abs()).min(len * 0.25);
        let fade = (lead / r.abs()) as i32;
        if r > 0.0 {
            let limit = self.loop_out - lead;
            if self.pos >= limit {
                let wraps = ((self.pos - (self.loop_in - lead)) / len).floor().max(1.0);
                let to = self.pos - len * wraps;
                let mut voice = to;
                if self.lock && to < self.loop_in {
                    voice = self.loop_in - q * (self.loop_in - to) / r;
                }
                let rho = self.similarity(self.voice, voice);
                self.splice(voice, fade, rho);
                self.pos = to;
                self.last_onset = if to < self.loop_in { self.loop_in } else { -1.0 };
                let src_sr = self.pcm.as_ref().unwrap().sample_rate() as f64;
                self.hold_until = self.loop_in + K_HOLD_MS * 0.001 * src_sr;
            } else {
                let rem = ((limit - self.pos) / r).ceil().max(1.0);
                *m = (*m as f64).min(rem) as usize;
            }
        } else if r < 0.0 {
            let limit = self.loop_in + lead;
            if self.pos <= limit {
                let wraps = (((self.loop_out + lead) - self.pos) / len).floor().max(1.0);
                let to = self.pos + len * wraps;
                let rho = self.similarity(self.voice, to);
                self.splice(to, fade, rho);
                self.pos = to;
            } else {
                let rem = ((limit - self.pos) / r).ceil().max(1.0);
                *m = (*m as f64).min(rem) as usize;
            }
        }
    }

    fn handle_stretch(&mut self, m: &mut usize, r: f64, q: f64) {
        let src_sr = self.pcm.as_ref().unwrap().sample_rate() as f64;
        let fade = (K_SPLICE_MS * 0.001 * self.sr as f64) as i32;
        let guard = 0.0015 * src_sr;

        let mut next = 1e18_f64;
        if let Some(ref onsets) = self.onsets {
            if !onsets.is_empty() {
                let key = (self.pos + 1.0) as i32;
                let mut idx = onsets.partition_point(|&v| v < key);
                if idx < onsets.len() && onsets[idx] as f64 == self.last_onset {
                    idx += 1;
                }
                if idx < onsets.len() {
                    next = onsets[idx] as f64;
                }
            }
        }
        if next < 1e17 {
            let nominal = (next - self.pos) / r - fade as f64;
            let early = (next - guard - self.voice) / q - fade as f64;
            let due = nominal.min(early);
            if due <= 0.5 {
                let k = (next - self.pos) / r;
                let miss = self.voice + q * k - next;
                if miss.abs() > 0.5 {
                    let to = next - q * k;
                    let rho = self.similarity(self.voice, to);
                    self.splice(to, clamp_i32(k as i32, 24, fade), rho);
                }
                self.last_onset = next;
                self.hold_until = next + K_HOLD_MS * 0.001 * src_sr;
            } else {
                *m = (*m as f64).min(due.ceil().max(1.0)) as usize;
            }
        }

        if self.in_i < self.in_len {
            return;
        }
        let drift = if r > q {
            self.pos - self.voice
        } else {
            self.voice - self.pos
        };
        let d_min = K_DRIFT_MIN_MS * 0.001 * src_sr;
        let d_max = K_DRIFT_MAX_MS * 0.001 * src_sr;
        if drift < d_min || (self.pos < self.hold_until && drift < d_max) {
            return;
        }
        if drift < d_max {
            self.probe += 1;
            if self.probe % 3 != 0 {
                return;
            }
        }
        let mut lo = if r > q { self.pos } else { self.pos - d_max };
        let mut hi = if r > q { self.pos + d_max } else { self.pos };
        if r > q {
            hi = hi.min(next - guard - q * fade as f64 * 2.0);
        } else if self.last_onset >= 0.0 && self.last_onset < self.pos {
            lo = lo.max(self.last_onset + 0.030 * src_sr);
        }
        if hi - lo < 0.001 * src_sr {
            return;
        }
        let (raw_to, rho) = self.best_match(lo, hi);
        let to = clamp_f64(raw_to, lo, hi);
        if rho > 0.88 || drift >= d_max {
            self.splice(to, (K_DRIFT_FADE_MS * 0.001 * self.sr as f64) as i32, rho);
        }
    }

    fn render_voices(&mut self, out: &mut StereoBlock, at: usize, n: usize, q0: f64, qs: f64) {
        let view = self.pcm.as_ref().unwrap().view();
        self.voice = read_varispeed(
            &view,
            self.voice,
            q0,
            qs,
            &mut out.l[at..at + n],
            &mut out.r[at..at + n],
            n,
        );
        if self.in_i < self.in_len {
            for i in 0..n {
                let g = self.fade_in_gain();
                out.l[at + i] *= g;
                out.r[at + i] *= g;
                if self.in_i < self.in_len {
                    self.in_i += 1;
                }
            }
        }
    }

    pub fn render(&mut self, n: usize, leader: Option<&LeaderClock>, out: &mut StereoBlock, params: &DeckParams) {
        if self.pcm.is_none() {
            out.clear(n);
            return;
        }
        let click_from = self.pos;
        let was_moving = self.moving;
        self.airtime = if self.playing() {
            self.airtime + n as i64
        } else {
            0
        };
        if self.moving {
            self.update_speed(n, leader, params);
        } else if self.sync && leader.is_some() {
            let l = leader.unwrap();
            if l.valid && self.grid.is_some() {
                self.choose_sync_multiplier(l);
                let fpb = self.grid.as_ref().unwrap().frames_per_beat(self.pos);
                self.cruise = l.beats_per_frame * self.sync_mul * fpb / self.sr_ratio;
            }
        } else {
            self.cruise = 1.0 + params.get_tempo() as f64;
        }

        self.starved = false;
        if self.moving && was_moving {
            let steady = self.playing && self.motor >= 1.0 && !self.held && !self.coasting && self.dir > 0;
            let shift = params.get_key_shift() as f64;
            let pitch = if shift == 0.0 {
                1.0
            } else {
                (shift / 12.0).exp2()
            };
            let r1 = self.vel;
            let q = if steady {
                (if params.keylock.load(Ordering::Relaxed) {
                    self.sr_ratio
                } else {
                    r1
                }) * pitch
            } else {
                r1
            };
            let lock = steady && (q - r1).abs() > 1e-7 * self.sr_ratio;
            if self.lock && !lock && self.voice != self.pos {
                let rho = self.similarity(self.voice, self.pos);
                self.splice(self.pos, (K_SPLICE_MS * 0.001 * self.sr as f64) as i32, rho);
            }
            self.lock = lock;

            let ramp = !lock && self.rate != 0.0;
            let mut r0 = if ramp { self.rate } else { r1 };
            let rs = if ramp { (r1 - r0) / n as f64 } else { 0.0 };

            let (complete, limit, src_sr) = {
                let p = self.pcm.as_ref().unwrap();
                (
                    p.complete.load(Ordering::Acquire),
                    p.ready.load(Ordering::Acquire) as f64,
                    p.sample_rate() as f64,
                )
            };

            let mut done = 0usize;
            while done < n {
                let mut m = n - done;
                if self.loop_on && !self.held && r1 != 0.0 {
                    self.handle_loop(&mut m, r1, q);
                }
                if self.lock {
                    self.handle_stretch(&mut m, r1, q);
                }
                if !complete
                    && (self.pos + r1.abs() * m as f64 + 256.0 > limit
                        || (lock && self.voice + q.abs() * m as f64 + 256.0 > limit))
                {
                    self.starved = true;
                    break;
                }
                if complete && r1 > 0.0 && self.pos >= limit && !self.held {
                    self.playing = false;
                    self.cue_preview = false;
                    self.moving = false;
                    self.coasting = false;
                    self.motor = 0.0;
                    self.pos = limit;
                    self.voice = limit;
                    self.events |= DeckEvent::Ended as u32;
                    break;
                }
                if r1 < 0.0 && self.pos < -0.25 * src_sr && !self.held {
                    self.playing = false;
                    self.moving = false;
                    self.coasting = false;
                    self.motor = 0.0;
                    self.dir = 1;
                    self.diverted = false;
                    self.censor = false;
                    self.pos = 0.0;
                    self.voice = 0.0;
                    break;
                }
                self.render_voices(
                    out,
                    done,
                    m,
                    if lock { q } else { r0 },
                    if lock { 0.0 } else { rs },
                );
                if lock {
                    self.pos += r1 * m as f64;
                } else {
                    self.pos = self.voice;
                }
                r0 += rs * m as f64;
                done += m;
            }
            if done < n {
                out.l[done..n].fill(0.0);
                out.r[done..n].fill(0.0);
            }
            self.voice_rate = if lock { q } else { r1 };
            self.rate = r1;

            let want = if lock || steady {
                1.0
            } else {
                clamp_f32((r1.abs() / self.sr_ratio) as f32 * 28.0, 0.0, 1.0)
            };
            if want < 1.0 || self.speed_gain < 1.0 {
                let step = (want - self.speed_gain) / n as f32;
                for i in 0..n {
                    let g = self.speed_gain + step * (i + 1) as f32;
                    out.l[i] *= g;
                    out.r[i] *= g;
                }
                self.speed_gain = want;
            }
        } else {
            out.clear(n);
            if !self.moving {
                self.rate = 0.0;
            }
        }

        let view = self.pcm.as_ref().unwrap().view();
        let mut tl = [0.0_f32; K_BLOCK];
        let mut tr = [0.0_f32; K_BLOCK];
        for t in &mut self.tails {
            if !t.on {
                continue;
            }
            let m = n.min((t.len - t.i) as usize);
            t.pos = read_varispeed(&view, t.pos, t.rate, 0.0, &mut tl[..m], &mut tr[..m], m);
            for i in 0..m {
                let mut w = ((t.i + i as i32) as f32 + 0.5) / t.len as f32;
                w = w * w * (3.0 - 2.0 * w);
                let g = t.g0 * (1.0 - w)
                    / (w * w + (1.0 - w) * (1.0 - w) + 2.0 * t.rho * w * (1.0 - w)).sqrt();
                out.l[i] += tl[i] * g;
                out.r[i] += tr[i] * g;
            }
            t.i += m as i32;
            if t.i >= t.len {
                t.on = false;
            }
        }

        if params.click.load(Ordering::Relaxed) {
            self.click_track(out, n, click_from, self.pos);
        }
    }

    fn click_track(&mut self, out: &mut StereoBlock, n: usize, from: f64, to: f64) {
        let mut start = 0usize;
        if let Some(ref g) = self.grid {
            if self.playing && to > from {
                let b0 = g.beat_at(from);
                let b1 = g.beat_at(to);
                let next = b0.ceil();
                if next < b1 {
                    start = (((next - b0) / (b1 - b0)) * n as f64) as usize;
                    self.click_env = 0.55;
                    self.click_phase = 0.0;
                    self.click_freq = if ((next as i64) & 3) == 0 {
                        1760.0
                    } else {
                        1175.0
                    };
                }
            }
        }
        let decay = (-1.0 / (0.012 * self.sr)).exp();
        let step = 2.0 * PI * self.click_freq / self.sr;
        for i in start..n {
            if self.click_env <= 1e-4 {
                break;
            }
            let s = self.click_phase.sin() * self.click_env;
            self.click_phase += step;
            if self.click_phase > 2.0 * PI {
                self.click_phase -= 2.0 * PI;
            }
            self.click_env *= decay;
            out.l[i] += s;
            out.r[i] += s;
        }
    }
}
