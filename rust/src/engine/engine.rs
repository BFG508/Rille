use std::sync::atomic::{AtomicBool, AtomicI32, AtomicI64, AtomicU32, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;

use crate::dsp::common::{
    apply_gain_ramp, clamp_f32, clamp_i32, monotonic_ns, Smooth, StereoBlock, K_BLOCK, K_DECKS, PI,
};
use crate::dsp::filters::{Isolator, Limiter, SweepFilter};
use crate::dsp::sinc::SincBank;
use crate::dsp::spsc_ring::{FloatRing, SlotRing};
use crate::engine::beat_grid::BeatGrid;
use crate::engine::deck::{Deck, DeckEvent, DeckParams, LeaderClock, OnsetList};
use crate::engine::fx::{FxClock, FxUnit};
use crate::engine::pcm_buffer::PcmBuffer;
use crate::engine::piano::Piano;
use crate::engine::recorder::Recorder;
use crate::engine::sampler::Sampler;

pub const K_PREVIEW: usize = K_DECKS;

#[repr(i32)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Op {
    Play = 0,
    Pause = 1,
    Toggle = 2,
    CueDown = 3,
    CueUp = 4,
    SetCue = 5,
    Seek = 6,
    BeatJump = 7,
    AutoLoop = 8,
    SetLoop = 9,
    LoopIn = 10,
    LoopOut = 11,
    LoopExit = 12,
    LoopResize = 13,
    LoopMove = 14,
    Reloop = 15,
    RollStart = 16,
    RollEnd = 17,
    Reverse = 18,
    Censor = 19,
    Spinback = 20,
    PlatterDown = 21,
    PlatterUp = 22,
    Sync = 23,
    SlipRelease = 24,
    PadDown = 25,
    PadUp = 26,
    PadStopAll = 27,
    KeyDown = 28,
    KeyUp = 29,
    KeysStop = 30,
    LoadTrack = 31,
    SetGrid = 32,
    SetOnsets = 33,
    LoadPad = 34,
}

impl Op {
    pub fn from_i32(v: i32) -> Option<Self> {
        Some(match v {
            0 => Self::Play,
            1 => Self::Pause,
            2 => Self::Toggle,
            3 => Self::CueDown,
            4 => Self::CueUp,
            5 => Self::SetCue,
            6 => Self::Seek,
            7 => Self::BeatJump,
            8 => Self::AutoLoop,
            9 => Self::SetLoop,
            10 => Self::LoopIn,
            11 => Self::LoopOut,
            12 => Self::LoopExit,
            13 => Self::LoopResize,
            14 => Self::LoopMove,
            15 => Self::Reloop,
            16 => Self::RollStart,
            17 => Self::RollEnd,
            18 => Self::Reverse,
            19 => Self::Censor,
            20 => Self::Spinback,
            21 => Self::PlatterDown,
            22 => Self::PlatterUp,
            23 => Self::Sync,
            24 => Self::SlipRelease,
            25 => Self::PadDown,
            26 => Self::PadUp,
            27 => Self::PadStopAll,
            28 => Self::KeyDown,
            29 => Self::KeyUp,
            30 => Self::KeysStop,
            _ => return None,
        })
    }
}

pub mod deck_flag {
    pub const LOADED: u32 = 1 << 0;
    pub const PLAYING: u32 = 1 << 1;
    pub const CUEING: u32 = 1 << 2;
    pub const LOOPING: u32 = 1 << 3;
    pub const ROLLING: u32 = 1 << 4;
    pub const SYNCED: u32 = 1 << 5;
    pub const LEADER: u32 = 1 << 6;
    pub const SCRATCHING: u32 = 1 << 7;
    pub const REVERSED: u32 = 1 << 8;
    pub const BUFFERING: u32 = 1 << 9;
    pub const DECODING: u32 = 1 << 10;
    pub const HAS_GRID: u32 = 1 << 11;
    pub const MOVING: u32 = 1 << 12;
}

#[repr(i32)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PhonesMode {
    Off = 0,
    SplitCueLeft = 1,
    SplitCueRight = 2,
    SecondPair = 3,
    DualDevice = 4,
}

pub struct StripParams {
    pub trim: AtomicU32,
    pub auto_gain: AtomicU32,
    pub low: AtomicU32,
    pub mid: AtomicU32,
    pub high: AtomicU32,
    pub filter: AtomicU32,
    pub fader: AtomicU32,
    pub side: AtomicI32,
    pub pfl: AtomicBool,
    pub resonance: AtomicU32,
}

impl Default for StripParams {
    fn default() -> Self {
        Self {
            trim: AtomicU32::new(1.0_f32.to_bits()),
            auto_gain: AtomicU32::new(1.0_f32.to_bits()),
            low: AtomicU32::new(1.0_f32.to_bits()),
            mid: AtomicU32::new(1.0_f32.to_bits()),
            high: AtomicU32::new(1.0_f32.to_bits()),
            filter: AtomicU32::new(0.0_f32.to_bits()),
            fader: AtomicU32::new(1.0_f32.to_bits()),
            side: AtomicI32::new(0),
            pfl: AtomicBool::new(false),
            resonance: AtomicU32::new(1.15_f32.to_bits()),
        }
    }
}

impl StripParams {
    #[inline]
    pub fn set_trim(&self, v: f32) {
        self.trim.store(v.to_bits(), Ordering::Relaxed);
    }
    #[inline]
    pub fn set_auto_gain(&self, v: f32) {
        self.auto_gain.store(v.to_bits(), Ordering::Relaxed);
    }
    #[inline]
    pub fn set_low(&self, v: f32) {
        self.low.store(v.to_bits(), Ordering::Relaxed);
    }
    #[inline]
    pub fn set_mid(&self, v: f32) {
        self.mid.store(v.to_bits(), Ordering::Relaxed);
    }
    #[inline]
    pub fn set_high(&self, v: f32) {
        self.high.store(v.to_bits(), Ordering::Relaxed);
    }
    #[inline]
    pub fn set_filter(&self, v: f32) {
        self.filter.store(v.to_bits(), Ordering::Relaxed);
    }
    #[inline]
    pub fn set_fader(&self, v: f32) {
        self.fader.store(v.to_bits(), Ordering::Relaxed);
    }
    #[inline]
    pub fn set_resonance(&self, v: f32) {
        self.resonance.store(v.to_bits(), Ordering::Relaxed);
    }
}

pub struct FxParamBank {
    kind: AtomicI32,
    on: AtomicBool,
    amount: AtomicU32,
    wet: AtomicU32,
    beats: AtomicU32,
    mask: AtomicU32,
}

impl Default for FxParamBank {
    fn default() -> Self {
        Self {
            kind: AtomicI32::new(0),
            on: AtomicBool::new(false),
            amount: AtomicU32::new(0.5_f32.to_bits()),
            wet: AtomicU32::new(0.5_f32.to_bits()),
            beats: AtomicU32::new(0.5_f32.to_bits()),
            mask: AtomicU32::new(0),
        }
    }
}

impl FxParamBank {
    fn set(&self, what: i32, v: f32) {
        match what {
            0 => self.kind.store(v as i32, Ordering::Relaxed),
            1 => self.on.store(v > 0.5, Ordering::Relaxed),
            2 => self.amount.store(v.to_bits(), Ordering::Relaxed),
            3 => self.wet.store(v.to_bits(), Ordering::Relaxed),
            4 => self.beats.store(v.to_bits(), Ordering::Relaxed),
            5 => self.mask.store(v as u32, Ordering::Relaxed),
            _ => {}
        }
    }

    fn apply_to(&self, unit: &FxUnit) {
        unit.kind.store(self.kind.load(Ordering::Relaxed), Ordering::Relaxed);
        unit.on.store(self.on.load(Ordering::Relaxed), Ordering::Relaxed);
        unit.set_amount(f32::from_bits(self.amount.load(Ordering::Relaxed)));
        unit.set_wet(f32::from_bits(self.wet.load(Ordering::Relaxed)));
        unit.set_beats(f32::from_bits(self.beats.load(Ordering::Relaxed)));
        unit.mask.store(self.mask.load(Ordering::Relaxed), Ordering::Relaxed);
    }
}

struct PadParamBank {
    gain: AtomicU32,
    mode: AtomicI32,
    bpm: AtomicU32,
}

impl Default for PadParamBank {
    fn default() -> Self {
        Self {
            gain: AtomicU32::new(1.0_f32.to_bits()),
            mode: AtomicI32::new(0),
            bpm: AtomicU32::new(0.0_f32.to_bits()),
        }
    }
}

struct StripState {
    eq: Isolator,
    gain: Smooth,
    volume: Smooth,
    level: [f32; 2],
    hang: i32,
}

impl Default for StripState {
    fn default() -> Self {
        Self {
            eq: Isolator::default(),
            gain: Smooth::new(1.0, 1.0, 8.0),
            volume: Smooth::new(1.0, 1.0, 5.0),
            level: [0.0; 2],
            hang: 0,
        }
    }
}

#[derive(Clone, Copy, Default)]
pub struct DeckView {
    pub heard_at_ns: i64,
    pub pos: f64,
    pub slip_pos: f64,
    pub cue: f64,
    pub loop_in: f64,
    pub loop_out: f64,
    pub frames_per_second: f64,
    pub beat: f64,
    pub bpm: f64,
    pub track_bpm: f64,
    pub ready: f64,
    pub total: f64,
    pub source_rate: f64,
    pub level_l: f32,
    pub level_r: f32,
    pub tempo: f32,
    pub phase_error: f32,
    pub flags: u32,
    pub ended_count: u32,
    pub ticket: i32,
}

#[derive(Clone, Copy)]
pub struct EngineView {
    pub decks: [DeckView; K_DECKS + 1],
    pub master_l: f32,
    pub master_r: f32,
    pub limiter: f32,
    pub mic_level: f32,
    pub leader: i32,
    pub master_bpm: f64,
    pub master_beat: f64,
    pub pads: u32,
    pub load: f32,
    pub sample_rate: i32,
}

impl Default for EngineView {
    fn default() -> Self {
        Self {
            decks: [DeckView::default(); K_DECKS + 1],
            master_l: 0.0,
            master_r: 0.0,
            limiter: 1.0,
            mic_level: 0.0,
            leader: -1,
            master_bpm: 0.0,
            master_beat: 0.0,
            pads: 0,
            load: 0.0,
            sample_rate: 48_000,
        }
    }
}

enum CmdPayload {
    None,
    Track {
        pcm: Option<Arc<PcmBuffer>>,
        grid: Option<Arc<BeatGrid>>,
        onsets: Option<Arc<OnsetList>>,
        start: f64,
    },
    Grid(Option<Arc<BeatGrid>>),
    Onsets(Option<Arc<OnsetList>>),
    Pad(Option<Arc<PcmBuffer>>),
}

struct Cmd {
    op: Op,
    target: i32,
    a: f64,
    b: f64,
    i: i64,
    payload: CmdPayload,
}

#[allow(dead_code)]
enum Trash {
    Pcm(Option<Arc<PcmBuffer>>),
    Grid(Option<Arc<BeatGrid>>),
    Onsets(Option<Arc<OnsetList>>),
}

struct AudioState {
    sr: f32,
    decks: [Deck; K_DECKS + 1],
    strips: [StripState; K_DECKS],
    sweeps: [SweepFilter; K_DECKS],
    fx: [FxUnit; 2],
    sampler: Sampler,
    piano: Piano,
    deck_out: [StereoBlock; K_DECKS + 1],
    master: StereoBlock,
    phones: StereoBlock,
    sampler_out: StereoBlock,
    piano_out: StereoBlock,
    limiter: Limiter,
    phones_limiter: Limiter,
    master_smooth: Smooth,
    sampler_smooth: Smooth,
    piano_smooth: Smooth,
    duck: Smooth,
    mic_smooth: Smooth,
    leader: i32,
    realign: bool,
    leader_clock: LeaderClock,
    free_beat: f64,
    free_bps: f64,
    master_level: [f32; 2],
    mic_level: f32,
    ended: [u32; K_DECKS + 1],
    tickets: [i32; K_DECKS + 1],
    rec_buf: [f32; K_BLOCK * 2],
    clock_ns: f64,
    load: f32,
}

impl AudioState {
    fn new(sr: f32) -> Self {
        let mut s = Self {
            sr,
            decks: std::array::from_fn(|_| Deck::default()),
            strips: std::array::from_fn(|_| StripState::default()),
            sweeps: std::array::from_fn(|_| SweepFilter::default()),
            fx: std::array::from_fn(|_| FxUnit::default()),
            sampler: Sampler::default(),
            piano: Piano::default(),
            deck_out: [StereoBlock::default(); K_DECKS + 1],
            master: StereoBlock::default(),
            phones: StereoBlock::default(),
            sampler_out: StereoBlock::default(),
            piano_out: StereoBlock::default(),
            limiter: Limiter::default(),
            phones_limiter: Limiter::default(),
            master_smooth: Smooth::new(1.0, 1.0, 10.0),
            sampler_smooth: Smooth::new(0.8, 0.8, 10.0),
            piano_smooth: Smooth::new(0.8, 0.8, 10.0),
            duck: Smooth::new(1.0, 1.0, 60.0),
            mic_smooth: Smooth::new(0.0, 0.0, 20.0),
            leader: -1,
            realign: false,
            leader_clock: LeaderClock::default(),
            free_beat: 0.0,
            free_bps: 2.0,
            master_level: [0.0; 2],
            mic_level: 0.0,
            ended: [0; K_DECKS + 1],
            tickets: [0; K_DECKS + 1],
            rec_buf: [0.0; K_BLOCK * 2],
            clock_ns: 0.0,
            load: 0.0,
        };
        s.setup(sr);
        s
    }

    fn setup(&mut self, sr: f32) {
        self.sr = sr;
        for d in &mut self.decks {
            d.setup(sr);
        }
        for s in &mut self.strips {
            s.eq.setup(sr);
        }
        for sw in &mut self.sweeps {
            sw.setup(sr);
        }
        for u in &mut self.fx {
            u.setup(sr);
        }
        self.sampler.setup(sr);
        self.piano.setup(sr);
        self.limiter.setup(sr);
        self.phones_limiter.setup(sr);
        self.clock_ns = 0.0;
    }
}

pub struct Engine {
    pub deck_params: [DeckParams; K_DECKS + 1],
    pub strip_params: [StripParams; K_DECKS],
    fx_params: [FxParamBank; 2],
    pad_params: [PadParamBank; Sampler::K_SLOTS],
    sampler_quantize: AtomicBool,
    piano_sound: AtomicI32,
    piano_sustain: AtomicBool,

    pub recorder: Recorder,

    pub crossfader: AtomicU32,
    pub crossfader_curve: AtomicI32,
    pub master_gain: AtomicU32,
    pub sampler_gain: AtomicU32,
    pub piano_gain: AtomicU32,
    pub sampler_pfl: AtomicBool,
    pub phones_mode: AtomicI32,
    pub phones_gain: AtomicU32,
    pub phones_mix: AtomicU32,
    pub pinned_leader: AtomicI32,
    pub mic_gain: AtomicU32,
    pub mic_duck: AtomicU32,
    pub output_latency_ns: AtomicI64,
    pub mic: FloatRing,
    pub mic_on: AtomicBool,

    sample_rate: AtomicI32,
    producer: Mutex<()>,
    cmds: SlotRing<Cmd>,
    trash: SlotRing<Trash>,

    audio: Mutex<AudioState>,
    rendering: AtomicBool,
    dropped_trash: AtomicU32,

    views: [Mutex<EngineView>; 2],
    front: AtomicUsize,
}

impl Default for Engine {
    fn default() -> Self {
        Self::new()
    }
}

impl Engine {
    pub fn new() -> Self {
        SincBank::get();
        Self {
            deck_params: std::array::from_fn(|_| DeckParams::default()),
            strip_params: std::array::from_fn(|_| StripParams::default()),
            fx_params: std::array::from_fn(|_| FxParamBank::default()),
            pad_params: std::array::from_fn(|_| PadParamBank::default()),
            sampler_quantize: AtomicBool::new(true),
            piano_sound: AtomicI32::new(0),
            piano_sustain: AtomicBool::new(false),
            recorder: Recorder::new(),
            crossfader: AtomicU32::new(0.0_f32.to_bits()),
            crossfader_curve: AtomicI32::new(0),
            master_gain: AtomicU32::new(1.0_f32.to_bits()),
            sampler_gain: AtomicU32::new(0.8_f32.to_bits()),
            piano_gain: AtomicU32::new(0.8_f32.to_bits()),
            sampler_pfl: AtomicBool::new(false),
            phones_mode: AtomicI32::new(0),
            phones_gain: AtomicU32::new(0.9_f32.to_bits()),
            phones_mix: AtomicU32::new(0.0_f32.to_bits()),
            pinned_leader: AtomicI32::new(-1),
            mic_gain: AtomicU32::new(0.0_f32.to_bits()),
            mic_duck: AtomicU32::new(0.5_f32.to_bits()),
            output_latency_ns: AtomicI64::new(20_000_000),
            mic: FloatRing::new(1 << 14),
            mic_on: AtomicBool::new(false),
            sample_rate: AtomicI32::new(48_000),
            producer: Mutex::new(()),
            cmds: SlotRing::new(1024),
            trash: SlotRing::new(1024),
            audio: Mutex::new(AudioState::new(48_000.0)),
            rendering: AtomicBool::new(false),
            dropped_trash: AtomicU32::new(0),
            views: [
                Mutex::new(EngineView::default()),
                Mutex::new(EngineView::default()),
            ],
            front: AtomicUsize::new(0),
        }
    }

    pub fn set_sample_rate(&self, sr: i32) {
        if sr < 8000 || sr > 192_000 {
            return;
        }
        self.sample_rate.store(sr, Ordering::Relaxed);
        if let Ok(mut a) = self.audio.lock() {
            a.setup(sr as f32);
        }
    }

    #[inline]
    pub fn sample_rate(&self) -> i32 {
        self.sample_rate.load(Ordering::Relaxed)
    }

    #[inline]
    pub fn set_sweep_resonance(&self, deck: usize, q: f32) {
        if deck < K_DECKS {
            self.strip_params[deck].set_resonance(q);
        }
    }

    #[inline]
    pub fn set_sampler_quantize(&self, on: bool) {
        self.sampler_quantize.store(on, Ordering::Relaxed);
    }

    #[inline]
    pub fn set_pad_param(&self, slot: usize, what: i32, v: f32) {
        if slot >= Sampler::K_SLOTS {
            return;
        }
        let s = &self.pad_params[slot];
        match what {
            0 => s.gain.store(v.to_bits(), Ordering::Relaxed),
            1 => s.mode.store(v as i32, Ordering::Relaxed),
            2 => s.bpm.store(v.to_bits(), Ordering::Relaxed),
            _ => {}
        }
    }

    #[inline]
    pub fn set_fx_param(&self, unit: usize, what: i32, v: f32) {
        if unit <= 1 {
            self.fx_params[unit].set(what, v);
        }
    }

    #[inline]
    pub fn set_piano_sound(&self, sound: i32) {
        self.piano_sound.store(sound, Ordering::Relaxed);
    }

    #[inline]
    pub fn set_piano_sustain(&self, sustain: bool) {
        self.piano_sustain.store(sustain, Ordering::Relaxed);
    }

    #[inline]
    pub fn set_crossfader(&self, v: f32) {
        self.crossfader.store(v.to_bits(), Ordering::Relaxed);
    }

    #[inline]
    pub fn set_master_gain(&self, v: f32) {
        self.master_gain.store(v.to_bits(), Ordering::Relaxed);
    }

    #[inline]
    pub fn set_sampler_gain(&self, v: f32) {
        self.sampler_gain.store(v.to_bits(), Ordering::Relaxed);
    }

    #[inline]
    pub fn set_piano_gain(&self, v: f32) {
        self.piano_gain.store(v.to_bits(), Ordering::Relaxed);
    }

    #[inline]
    pub fn set_phones_gain(&self, v: f32) {
        self.phones_gain.store(v.to_bits(), Ordering::Relaxed);
    }

    #[inline]
    pub fn set_phones_mix(&self, v: f32) {
        self.phones_mix.store(v.to_bits(), Ordering::Relaxed);
    }

    #[inline]
    pub fn set_mic_gain(&self, v: f32) {
        self.mic_gain.store(v.to_bits(), Ordering::Relaxed);
    }

    #[inline]
    pub fn set_mic_duck(&self, v: f32) {
        self.mic_duck.store(v.to_bits(), Ordering::Relaxed);
    }

    #[inline]
    pub fn set_output_latency_ns(&self, ns: i64) {
        self.output_latency_ns.store(ns.clamp(0, 1_000_000_000), Ordering::Relaxed);
    }

    #[inline]
    pub fn set_mic_on(&self, on: bool) {
        self.mic_on.store(on, Ordering::Relaxed);
        if !on {
            self.mic.discard();
        }
    }

    #[inline]
    pub fn push_mic(&self, samples: &[f32]) {
        self.mic.push_many(samples);
    }

    fn post(&self, mut c: Cmd) {
        let _g = self.producer.lock().unwrap();
        let mut tries = 0u32;
        while let Err(returned) = self.cmds.try_push(c) {
            c = returned;
            tries += 1;
            if tries > 200 {
                if !self.rendering.load(Ordering::Acquire) {
                    if let Ok(mut a) = self.audio.try_lock() {
                        self.drain(&mut a);
                        self.execute(&mut a, c);
                        return;
                    }
                }
                if tries > 2000 {
                    return;
                }
            }
            thread::yield_now();
        }
    }

    pub fn command(&self, op: Op, target: i32, a: f64, b: f64, i: i64) {
        self.post(Cmd {
            op,
            target,
            a,
            b,
            i,
            payload: CmdPayload::None,
        });
    }

    pub fn load_track(
        &self,
        deck: usize,
        pcm: Option<Arc<PcmBuffer>>,
        grid: Option<Arc<BeatGrid>>,
        onsets: Option<Arc<OnsetList>>,
        start_frame: f64,
        ticket: i32,
    ) {
        self.post(Cmd {
            op: Op::LoadTrack,
            target: deck as i32,
            a: 0.0,
            b: 0.0,
            i: ticket as i64,
            payload: CmdPayload::Track {
                pcm,
                grid,
                onsets,
                start: start_frame,
            },
        });
    }

    pub fn set_grid(&self, deck: usize, grid: Option<Arc<BeatGrid>>) {
        self.post(Cmd {
            op: Op::SetGrid,
            target: deck as i32,
            a: 0.0,
            b: 0.0,
            i: 0,
            payload: CmdPayload::Grid(grid),
        });
    }

    pub fn set_onsets(&self, deck: usize, onsets: Option<Arc<OnsetList>>) {
        self.post(Cmd {
            op: Op::SetOnsets,
            target: deck as i32,
            a: 0.0,
            b: 0.0,
            i: 0,
            payload: CmdPayload::Onsets(onsets),
        });
    }

    pub fn load_pad(&self, slot: usize, pcm: Option<Arc<PcmBuffer>>) {
        self.post(Cmd {
            op: Op::LoadPad,
            target: slot as i32,
            a: 0.0,
            b: 0.0,
            i: 0,
            payload: CmdPayload::Pad(pcm),
        });
    }

    pub fn collect_garbage(&self) {
        let _g = self.producer.lock().unwrap();
        while let Some(t) = self.trash.pop() {
            drop(t);
        }
    }

    pub fn view(&self) -> EngineView {
        let idx = self.front.load(Ordering::Acquire);
        self.views[idx].lock().map(|g| *g).unwrap_or_default()
    }

    /// Test helpers (called while no audio callback is running).
    pub fn deck_position(&self, d: usize) -> f64 {
        self.audio.lock().unwrap().decks[d].position()
    }
    pub fn deck_sync_multiplier(&self, d: usize) -> f64 {
        self.audio.lock().unwrap().decks[d].sync_multiplier()
    }
    pub fn deck_cruise_rate(&self, d: usize) -> f64 {
        self.audio.lock().unwrap().decks[d].cruise_rate()
    }
    pub fn render_deck_block(&self, d: usize, n: usize, out: &mut StereoBlock) {
        let mut a = self.audio.lock().unwrap();
        a.decks[d].render(n, None, out, &self.deck_params[d]);
    }
    pub fn deck_play_solo(&self, d: usize) {
        let mut a = self.audio.lock().unwrap();
        a.decks[d].play(&LeaderClock::default(), false, &self.deck_params[d]);
    }
    pub fn dropped_trash(&self) -> u32 {
        self.dropped_trash.load(Ordering::Relaxed)
    }

    // --- audio thread ---------------------------------------------------------------------------

    #[inline]
    fn retire(&self, item: Trash) {
        if !self.trash.push(item) {
            self.dropped_trash.fetch_add(1, Ordering::Relaxed);
        }
    }

    #[inline]
    fn leader_clock_for(a: &AudioState, deck: usize) -> LeaderClock {
        if deck as i32 == a.leader {
            LeaderClock::default()
        } else {
            a.leader_clock
        }
    }

    fn drain(&self, a: &mut AudioState) {
        while let Some(c) = self.cmds.pop() {
            self.execute(a, c);
        }
    }

    fn sync_params(&self, a: &mut AudioState) {
        for d in 0..K_DECKS {
            a.sweeps[d].set_resonance(f32::from_bits(
                self.strip_params[d].resonance.load(Ordering::Relaxed),
            ));
        }
        for u in 0..2 {
            self.fx_params[u].apply_to(&a.fx[u]);
        }
        a.sampler
            .quantize
            .store(self.sampler_quantize.load(Ordering::Relaxed), Ordering::Relaxed);
        for slot in 0..Sampler::K_SLOTS {
            let src = &self.pad_params[slot];
            let dst = &a.sampler.slots[slot];
            dst.set_gain(f32::from_bits(src.gain.load(Ordering::Relaxed)));
            dst.mode.store(src.mode.load(Ordering::Relaxed), Ordering::Relaxed);
            dst.set_bpm(f32::from_bits(src.bpm.load(Ordering::Relaxed)));
        }
        a.piano
            .sound
            .store(self.piano_sound.load(Ordering::Relaxed), Ordering::Relaxed);
        a.piano
            .sustain
            .store(self.piano_sustain.load(Ordering::Relaxed), Ordering::Relaxed);
    }

    fn execute(&self, a: &mut AudioState, c: Cmd) {
        match c.op {
            Op::PadDown => {
                let slot = clamp_i32(c.target, 0, (Sampler::K_SLOTS - 1) as i32) as usize;
                a.sampler.trigger(slot, a.leader_clock.valid);
                return;
            }
            Op::PadUp => {
                let slot = clamp_i32(c.target, 0, (Sampler::K_SLOTS - 1) as i32) as usize;
                a.sampler.release(slot);
                return;
            }
            Op::PadStopAll => {
                a.sampler.stop_all();
                return;
            }
            Op::KeyDown => {
                a.piano.down(c.target, c.a as f32);
                return;
            }
            Op::KeyUp => {
                a.piano.up(c.target);
                return;
            }
            Op::KeysStop => {
                a.piano.stop_all();
                return;
            }
            Op::LoadPad => {
                let slot = clamp_i32(c.target, 0, (Sampler::K_SLOTS - 1) as i32) as usize;
                if let CmdPayload::Pad(mut pcm) = c.payload {
                    a.sampler.swap(slot, &mut pcm);
                    self.retire(Trash::Pcm(pcm));
                }
                return;
            }
            _ => {}
        }

        if c.target < 0 || c.target > K_DECKS as i32 {
            return;
        }
        let d_idx = c.target as usize;
        let lc = Self::leader_clock_for(a, d_idx);
        let dp = &self.deck_params[d_idx];
        match c.op {
            Op::Play => {
                let d = &mut a.decks[d_idx];
                d.play(&lc, c.i == 1, dp);
                if !a.leader_clock.valid && d.clock().valid {
                    a.realign = true;
                }
            }
            Op::Pause => a.decks[d_idx].pause(dp),
            Op::Toggle => {
                let d = &mut a.decks[d_idx];
                if d.playing() {
                    d.pause(dp);
                } else {
                    d.play(&lc, false, dp);
                    if !a.leader_clock.valid && d.clock().valid {
                        a.realign = true;
                    }
                }
            }
            Op::CueDown => a.decks[d_idx].cue_down(dp),
            Op::CueUp => a.decks[d_idx].cue_up(),
            Op::SetCue => a.decks[d_idx].set_cue(c.a),
            Op::Seek => a.decks[d_idx].seek(c.a, c.i as i32, Some(&lc), dp),
            Op::BeatJump => a.decks[d_idx].beat_jump(c.a),
            Op::AutoLoop => a.decks[d_idx].auto_loop(c.a, dp),
            Op::SetLoop => a.decks[d_idx].set_loop(c.a, c.b, c.i != 0, dp),
            Op::LoopIn => a.decks[d_idx].loop_in_cmd(dp),
            Op::LoopOut => a.decks[d_idx].loop_out_cmd(dp),
            Op::LoopExit => a.decks[d_idx].loop_exit(dp),
            Op::LoopResize => a.decks[d_idx].loop_resize(c.a),
            Op::LoopMove => a.decks[d_idx].loop_move(c.a),
            Op::Reloop => a.decks[d_idx].reloop(dp),
            Op::RollStart => a.decks[d_idx].roll_start(c.a, dp),
            Op::RollEnd => a.decks[d_idx].roll_end(dp),
            Op::Reverse => a.decks[d_idx].reverse(c.i != 0, false, dp),
            Op::Censor => a.decks[d_idx].reverse(c.i != 0, true, dp),
            Op::Spinback => a.decks[d_idx].spinback(),
            Op::PlatterDown => a.decks[d_idx].platter_down(c.i as u32),
            Op::PlatterUp => a.decks[d_idx].platter_up(dp),
            Op::Sync => a.decks[d_idx].set_sync(c.i != 0, &lc, dp),
            Op::SlipRelease => a.decks[d_idx].slip_release(dp),
            Op::LoadTrack => {
                if let CmdPayload::Track {
                    mut pcm,
                    mut grid,
                    mut onsets,
                    start,
                } = c.payload
                {
                    a.decks[d_idx].swap_track(&mut pcm, &mut grid, &mut onsets, start, dp);
                    a.tickets[d_idx] = c.i as i32;
                    self.retire(Trash::Pcm(pcm));
                    self.retire(Trash::Grid(grid));
                    self.retire(Trash::Onsets(onsets));
                }
            }
            Op::SetGrid => {
                if let CmdPayload::Grid(mut grid) = c.payload {
                    let first = !a.decks[d_idx].has_grid();
                    a.decks[d_idx].swap_grid(&mut grid);
                    self.retire(Trash::Grid(grid));
                    let pinned = self.pinned_leader.load(Ordering::Relaxed);
                    if first
                        && a.leader >= 0
                        && a.leader != c.target
                        && pinned < 0
                        && a.decks[d_idx].clock().valid
                        && a.decks[d_idx].airtime() > a.decks[a.leader as usize].airtime()
                    {
                        for other in &mut a.decks {
                            other.rebase(true, 0.0, 1.0);
                        }
                        a.decks[d_idx].become_leader(dp);
                        a.leader = c.target;
                    }
                    a.realign = true;
                }
            }
            Op::SetOnsets => {
                if let CmdPayload::Onsets(mut onsets) = c.payload {
                    a.decks[d_idx].swap_onsets(&mut onsets);
                    self.retire(Trash::Onsets(onsets));
                }
            }
            _ => {}
        }
    }

    fn pick_leader(&self, a: &mut AudioState) {
        let pin = self.pinned_leader.load(Ordering::Relaxed);
        let mut next = a.leader;
        if pin >= 0 && (pin as usize) < K_DECKS && a.decks[pin as usize].clock().valid {
            next = pin;
        } else if a.leader < 0 || !a.decks[a.leader as usize].clock().valid {
            next = -1;
            for pass in 0..2 {
                if next >= 0 {
                    break;
                }
                for d in 0..K_DECKS {
                    if a.decks[d].clock().valid && (pass == 1 || a.decks[d].synced()) {
                        next = d as i32;
                        break;
                    }
                }
            }
        }
        if next != a.leader {
            self.lead(a, next);
        }
    }

    fn lead(&self, a: &mut AudioState, next: i32) {
        if next >= 0 {
            let ni = next as usize;
            let locked = a.leader >= 0 && a.decks[ni].synced();
            let offset = if locked { a.decks[ni].phase_offset() } else { 0.0 };
            let mul = if locked { a.decks[ni].sync_multiplier() } else { 1.0 };
            for d in 0..K_DECKS {
                if d != ni {
                    a.decks[d].rebase(d as i32 == a.leader || !locked, offset, mul);
                }
            }
            a.decks[ni].become_leader(&self.deck_params[ni]);
        }
        a.leader = next;
        a.realign = true;
    }

    fn process_strip(&self, a: &mut AudioState, d: usize, live: bool, n: usize) {
        let sp = &self.strip_params[d];
        let s = &mut a.strips[d];
        let sw = &mut a.sweeps[d];
        let b = &mut a.deck_out[d];
        let sr = a.sr;

        if live {
            s.hang = (0.15 * sr) as i32;
        } else if s.hang > 0 {
            s.hang -= n as i32;
        }

        let x = clamp_f32(f32::from_bits(self.crossfader.load(Ordering::Relaxed)), -1.0, 1.0);
        let side = sp.side.load(Ordering::Relaxed);
        let mut xf = 1.0_f32;
        if side != 0 {
            let t = clamp_f32(
                if side < 0 {
                    (1.0 - x) * 0.5
                } else {
                    (1.0 + x) * 0.5
                },
                0.0,
                1.0,
            );
            xf = match self.crossfader_curve.load(Ordering::Relaxed) {
                1 => (t * 2.0).min(1.0).mul_add(PI * 0.5, 0.0).sin().min(1.0),
                2 => clamp_f32(t * 14.0, 0.0, 1.0),
                _ => (t * PI * 0.5).sin(),
            };
        }
        let trim = f32::from_bits(sp.trim.load(Ordering::Relaxed));
        let auto_gain = f32::from_bits(sp.auto_gain.load(Ordering::Relaxed));
        let fader = f32::from_bits(sp.fader.load(Ordering::Relaxed));
        s.gain.target = trim * auto_gain;
        s.volume.target = fader * xf;
        s.eq.set_gains(
            f32::from_bits(sp.low.load(Ordering::Relaxed)),
            f32::from_bits(sp.mid.load(Ordering::Relaxed)),
            f32::from_bits(sp.high.load(Ordering::Relaxed)),
        );
        sw.set(f32::from_bits(sp.filter.load(Ordering::Relaxed)));

        let fall = (-(n as f32) / (0.18 * sr)).exp();
        s.level[0] *= fall;
        s.level[1] *= fall;
        if !live && s.hang <= 0 {
            s.gain.snap(s.gain.target);
            s.volume.snap(s.volume.target);
            s.eq.snap_gains();
            s.eq.reset();
            sw.snap();
            sw.reset();
            b.clear(n);
            return;
        }
        let (g0, gs) = s.gain.ramp(n, sr);
        apply_gain_ramp(b, g0, gs, n);
        s.eq.process(b, n);
        sw.process(b, n);
        for i in 0..n {
            s.level[0] = s.level[0].max(b.l[i].abs());
            s.level[1] = s.level[1].max(b.r[i].abs());
        }
        if sp.pfl.load(Ordering::Relaxed) {
            a.phones.add(b, n);
        }
        let (v0, vs) = s.volume.ramp(n, sr);
        apply_gain_ramp(b, v0, vs, n);
    }

    fn block(&self, a: &mut AudioState, n: usize) {
        self.pick_leader(a);
        let mut any_synced = false;
        for d in 0..K_DECKS {
            if d as i32 != a.leader && a.decks[d].synced() && a.decks[d].playing() {
                any_synced = true;
            }
        }

        if a.leader >= 0 {
            let li = a.leader as usize;
            a.decks[li].set_anchored(any_synced);
            a.decks[li].render(n, None, &mut a.deck_out[li], &self.deck_params[li]);
            a.leader_clock = a.decks[li].clock();
            if !a.leader_clock.valid {
                a.leader_clock = LeaderClock::default();
            }
        } else {
            a.leader_clock = LeaderClock::default();
        }
        for d in 0..K_DECKS {
            if d as i32 == a.leader {
                continue;
            }
            a.decks[d].set_anchored(false);
            if a.realign {
                let mut start = a.leader_clock;
                start.beat -= start.beats_per_frame * n as f64;
                a.decks[d].catch_up(&start);
            }
            a.decks[d].render(n, Some(&a.leader_clock), &mut a.deck_out[d], &self.deck_params[d]);
        }
        if a.leader_clock.valid {
            a.realign = false;
            a.free_beat = a.leader_clock.beat - a.leader_clock.beats_per_frame * n as f64;
            a.free_bps = a.leader_clock.beats_per_frame * a.sr as f64;
        }
        let common = FxClock {
            beat: a.free_beat,
            beats_per_frame: a.free_bps / a.sr as f64,
        };

        a.master.clear(n);
        a.phones.clear(n);
        for d in 0..K_DECKS {
            let live = a.decks[d].loaded() && (a.decks[d].audible() || a.decks[d].playing());
            self.process_strip(a, d, live, n);
            let mut own = common;
            let mine = a.decks[d].clock();
            if mine.valid {
                own = FxClock {
                    beat: mine.beat - mine.beats_per_frame * n as f64,
                    beats_per_frame: mine.beats_per_frame,
                };
            }
            for u in &mut a.fx {
                u.process(d, &own, &mut a.deck_out[d], n);
            }
            a.master.add(&a.deck_out[d], n);
        }

        let pads = a.sampler.process(&common, &mut a.sampler_out, n);
        if !pads {
            a.sampler_out.clear(n);
        }
        a.sampler_smooth.target = f32::from_bits(self.sampler_gain.load(Ordering::Relaxed));
        let (p0, ps) = a.sampler_smooth.ramp(n, a.sr);
        if pads {
            apply_gain_ramp(&mut a.sampler_out, p0, ps, n);
        }
        a.piano_smooth.target = f32::from_bits(self.piano_gain.load(Ordering::Relaxed));
        let (k0, ks) = a.piano_smooth.ramp(n, a.sr);
        a.piano_out.clear(n);
        if a.piano.process(&mut a.piano_out, n) {
            apply_gain_ramp(&mut a.piano_out, k0, ks, n);
            a.sampler_out.add(&a.piano_out, n);
        }
        if self.sampler_pfl.load(Ordering::Relaxed) {
            a.phones.add(&a.sampler_out, n);
        }
        for u in &mut a.fx {
            u.process(4, &common, &mut a.sampler_out, n);
        }
        a.master.add(&a.sampler_out, n);

        for u in &mut a.fx {
            u.process(5, &common, &mut a.master, n);
        }
        if !a.leader_clock.valid {
            a.free_beat += a.free_bps / a.sr as f64 * n as f64;
        }

        let mic_on = self.mic_on.load(Ordering::Relaxed);
        a.mic_smooth.target = if mic_on {
            f32::from_bits(self.mic_gain.load(Ordering::Relaxed))
        } else {
            0.0
        };
        let mut mic_peak = 0.0_f32;
        let mut voice = [0.0_f32; K_BLOCK];
        if mic_on {
            let have = self.mic.available();
            let high = (a.sr * 0.060) as usize;
            let keep = (a.sr * 0.020) as usize;
            if have > high {
                let mut junk = [0.0_f32; K_BLOCK];
                let mut drop_n = have - keep;
                while drop_n >= K_BLOCK {
                    self.mic.pop_many(&mut junk);
                    drop_n -= K_BLOCK;
                }
            }
            self.mic.pop_many(&mut voice[..n]);
            for i in 0..n {
                mic_peak = mic_peak.max(voice[i].abs());
            }
        }
        a.mic_level = mic_peak.max(a.mic_level * (-(n as f32) / (0.25 * a.sr)).exp());
        let mic_duck = f32::from_bits(self.mic_duck.load(Ordering::Relaxed));
        a.duck.target = if a.mic_level * a.mic_smooth.target > 0.03 {
            1.0 - mic_duck
        } else {
            1.0
        };
        let (d0, ds) = a.duck.ramp(n, a.sr);
        if d0 != 1.0 || ds != 0.0 {
            apply_gain_ramp(&mut a.master, d0, ds, n);
        }
        let (m0, ms) = a.mic_smooth.ramp(n, a.sr);
        if a.mic_smooth.value > 0.0 || m0 > 0.0 {
            for i in 0..n {
                let v = voice[i] * (m0 + ms * (i + 1) as f32);
                a.master.l[i] += v;
                a.master.r[i] += v;
            }
        }

        a.master_smooth.target = f32::from_bits(self.master_gain.load(Ordering::Relaxed));
        let (g0, gs) = a.master_smooth.ramp(n, a.sr);
        apply_gain_ramp(&mut a.master, g0, gs, n);

        let pm = self.phones_mode.load(Ordering::Relaxed);
        let preview_audible = a.decks[K_PREVIEW].loaded()
            && (a.decks[K_PREVIEW].audible() || a.decks[K_PREVIEW].playing());
        a.decks[K_PREVIEW].render(n, None, &mut a.deck_out[K_PREVIEW], &self.deck_params[K_PREVIEW]);
        if preview_audible {
            if pm == 0 {
                a.master.add_scaled(&a.deck_out[K_PREVIEW], 0.7, n);
            } else {
                a.phones.add_scaled(&a.deck_out[K_PREVIEW], 0.7, n);
            }
        }

        a.limiter.process(&mut a.master, n, 0.966);
        let fall = (-(n as f32) / (0.18 * a.sr)).exp();
        let mut pk = [a.master_level[0] * fall, a.master_level[1] * fall];
        for i in 0..n {
            pk[0] = pk[0].max(a.master.l[i].abs());
            pk[1] = pk[1].max(a.master.r[i].abs());
        }
        a.master_level = pk;

        if self.recorder.active() {
            for i in 0..n {
                a.rec_buf[2 * i] = a.master.l[i];
                a.rec_buf[2 * i + 1] = a.master.r[i];
            }
            self.recorder.push(&a.rec_buf[..n * 2], n);
        }

        if pm != 0 {
            let mix = f32::from_bits(self.phones_mix.load(Ordering::Relaxed));
            let g = f32::from_bits(self.phones_gain.load(Ordering::Relaxed));
            let ca = (mix * PI * 0.5).cos() * g;
            let cb = (mix * PI * 0.5).sin() * g;
            for i in 0..n {
                a.phones.l[i] = a.phones.l[i] * ca + a.master.l[i] * cb;
                a.phones.r[i] = a.phones.r[i] * ca + a.master.r[i] * cb;
            }
            a.phones_limiter.process(&mut a.phones, n, 0.95);
        }
    }

    pub fn render(&self, out: &mut [f32], frames: usize, channels: usize) {
        if out.is_empty() || frames == 0 || channels == 0 {
            return;
        }
        struct RenderGuard<'a>(&'a AtomicBool);
        impl Drop for RenderGuard<'_> {
            fn drop(&mut self) {
                self.0.store(false, Ordering::Release);
            }
        }
        self.rendering.store(true, Ordering::Release);
        let _guard = RenderGuard(&self.rendering);

        let t0 = monotonic_ns();
        let Ok(mut a) = self.audio.lock() else {
            return;
        };
        self.sync_params(&mut a);
        self.drain(&mut a);

        let max_frames = frames.min(out.len() / channels);
        let mut done = 0usize;
        while done < max_frames {
            let n = K_BLOCK.min(max_frames - done);
            self.block(&mut a, n);
            let mode = self.phones_mode.load(Ordering::Relaxed);
            let base = done * channels;
            if channels >= 4
                && (mode == PhonesMode::SecondPair as i32
                    || mode == PhonesMode::DualDevice as i32)
            {
                for i in 0..n {
                    let o = base + i * channels;
                    out[o] = a.master.l[i];
                    out[o + 1] = a.master.r[i];
                    out[o + 2] = a.phones.l[i];
                    out[o + 3] = a.phones.r[i];
                    for c in 4..channels {
                        out[o + c] = 0.0;
                    }
                }
            } else if channels >= 2
                && (mode == PhonesMode::SplitCueLeft as i32
                    || mode == PhonesMode::SplitCueRight as i32)
            {
                let cue_ch = if mode == PhonesMode::SplitCueLeft as i32 {
                    0
                } else {
                    1
                };
                for i in 0..n {
                    let o = base + i * channels;
                    for c in 0..channels {
                        out[o + c] = 0.0;
                    }
                    out[o + cue_ch] = 0.5 * (a.phones.l[i] + a.phones.r[i]);
                    out[o + (1 - cue_ch)] = 0.5 * (a.master.l[i] + a.master.r[i]);
                }
            } else {
                for i in 0..n {
                    let o = base + i * channels;
                    out[o] = if channels == 1 {
                        0.5 * (a.master.l[i] + a.master.r[i])
                    } else {
                        a.master.l[i]
                    };
                    if channels > 1 {
                        out[o + 1] = a.master.r[i];
                    }
                    for c in 2..channels {
                        out[o + c] = 0.0;
                    }
                }
            }
            done += n;
        }
        self.publish(&mut a, max_frames, t0);
    }

    fn publish(&self, a: &mut AudioState, frames: usize, start_ns: i64) {
        let span = frames as f64 * 1e9 / a.sr as f64;
        let predicted = a.clock_ns + span;
        let err = start_ns as f64 - predicted;
        a.clock_ns = if err.abs() > 60e6 {
            start_ns as f64
        } else {
            predicted + err * 0.03
        };
        let heard = (a.clock_ns + span) as i64 + self.output_latency_ns.load(Ordering::Relaxed);
        let used = (monotonic_ns() - start_ns) as f64 / span;
        a.load += (used as f32 - a.load) * 0.05;

        let back = 1 - self.front.load(Ordering::Acquire);
        let Ok(mut v) = self.views[back].try_lock() else {
            return;
        };
        for i in 0..=K_DECKS {
            let d = &mut a.decks[i];
            let dv = &mut v.decks[i];
            if (d.take_events() & DeckEvent::Ended as u32) != 0 {
                a.ended[i] = a.ended[i].wrapping_add(1);
            }
            dv.heard_at_ns = heard;
            dv.pos = d.position();
            dv.slip_pos = d.slip_position();
            dv.cue = d.cue();
            dv.loop_in = d.loop_in_frame();
            dv.loop_out = d.loop_out_frame();
            dv.frames_per_second = if d.audible() && !d.buffering() {
                d.rate() * a.sr as f64
            } else {
                0.0
            };
            let tb = if d.loaded() { d.track_bpm() } else { 0.0 };
            dv.track_bpm = tb;
            dv.bpm = tb * d.cruise_rate();
            let c = d.clock();
            dv.beat = if c.valid { c.beat } else { 0.0 };
            dv.tempo = if d.synced() {
                (d.cruise_rate() - 1.0) as f32
            } else {
                self.deck_params[i].get_tempo()
            };
            dv.phase_error = d.last_phase_error();
            dv.level_l = if i < K_DECKS { a.strips[i].level[0] } else { 0.0 };
            dv.level_r = if i < K_DECKS { a.strips[i].level[1] } else { 0.0 };
            dv.ended_count = a.ended[i];
            dv.ticket = a.tickets[i];
            let mut f = 0u32;
            if d.loaded() {
                f |= deck_flag::LOADED;
            }
            if d.playing() {
                f |= deck_flag::PLAYING;
            }
            if d.cueing() {
                f |= deck_flag::CUEING;
            }
            if d.looping() {
                f |= deck_flag::LOOPING;
            }
            if d.rolling() {
                f |= deck_flag::ROLLING;
            }
            if d.synced() {
                f |= deck_flag::SYNCED;
            }
            if i as i32 == a.leader {
                f |= deck_flag::LEADER;
            }
            if d.scratching() {
                f |= deck_flag::SCRATCHING;
            }
            if d.reversed() {
                f |= deck_flag::REVERSED;
            }
            if d.buffering() {
                f |= deck_flag::BUFFERING;
            }
            if d.has_grid() {
                f |= deck_flag::HAS_GRID;
            }
            if d.audible() {
                f |= deck_flag::MOVING;
            }
            dv.ready = d.ready_frames();
            dv.total = d.total_frames();
            dv.source_rate = d.source_ratio() * a.sr as f64;
            if d.loaded() && !d.decoded() {
                f |= deck_flag::DECODING;
            }
            dv.flags = f;
        }
        v.master_l = a.master_level[0];
        v.master_r = a.master_level[1];
        v.limiter = a.limiter.reduction();
        v.mic_level = a.mic_level;
        v.leader = a.leader;
        v.master_bpm = a.free_bps * 60.0;
        v.master_beat = a.free_beat;
        v.pads = a.sampler.active_mask();
        v.load = a.load;
        v.sample_rate = a.sr as i32;
        drop(v);
        self.front.store(back, Ordering::Release);
    }
}
