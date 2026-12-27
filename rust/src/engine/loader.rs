use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use symphonia::core::io::MediaSource;

use crate::analysis::{Analysis, Analyzer};
use crate::decode::{decode_source, DecodeSink, Pipeline};
use crate::dsp::common::{clamp_f32, K_DECKS};
use crate::engine::beat_grid::BeatGrid;
use crate::engine::deck::OnsetList;
use crate::engine::engine::Engine;
use crate::engine::pcm_buffer::PcmBuffer;

#[inline]
pub fn to_int16(input: &[f32], out: &mut [i16]) {
    let n = input.len().min(out.len());
    for i in 0..n {
        let s = if input[i].is_finite() { input[i] } else { 0.0 };
        let v = clamp_f32(s * 32_768.0, -32_768.0, 32_767.0);
        out[i] = (v + if v < 0.0 { -0.5 } else { 0.5 }) as i16;
    }
}

pub struct LoadRequest {
    pub deck: usize,
    pub ticket: i32,
    pub start_seconds: f64,
    pub known: Option<Arc<Analysis>>,
    pub bpm_low: f32,
    pub bpm_high: f32,
    pub ram_budget: i64,
}

#[derive(Default)]
struct Slot {
    cancel: Option<Arc<AtomicBool>>,
    analyzer: Option<Arc<Mutex<Analyzer>>>,
}

pub struct Loader {
    engine: Arc<Engine>,
    cache_dir: String,
    slots: [Mutex<Slot>; K_DECKS + 1],
}

pub struct LoadResult {
    pub analysis: Option<Arc<Analysis>>,
    pub error: String,
    pub try_platform: bool,
}

struct LoadSink {
    engine: Arc<Engine>,
    cache_dir: String,
    deck: usize,
    ticket: i32,
    start_seconds: f64,
    known: Option<Arc<Analysis>>,
    bpm_low: f32,
    bpm_high: f32,
    ram_budget: i64,
    cancel: Arc<AtomicBool>,
    slot_analyzer: Option<Arc<Mutex<Analyzer>>>,
    grid: Option<Arc<BeatGrid>>,
    onsets: Option<Arc<OnsetList>>,
    pcm: Option<Arc<PcmBuffer>>,
    posted: bool,
    start_frame: f64,
    rate: i32,
    conv: Vec<i16>,
    on_analyzer_ready: Option<Box<dyn FnOnce(Arc<Mutex<Analyzer>>) + Send>>,
}

impl DecodeSink for LoadSink {
    fn on_format(&mut self, sample_rate: i32, estimate: i64) -> bool {
        self.rate = sample_rate;
        let unknown = (sample_rate as i64)
            * 60
            * if std::mem::size_of::<usize>() == 8 {
                240
            } else {
                30
            };
        let margin = (sample_rate as i64) * 20;
        let cap = if estimate > 0 {
            estimate + margin.max(estimate / 20)
        } else {
            unknown
        };
        let spill = estimate <= 0 || estimate.saturating_mul(4) > self.ram_budget;
        let Some(buf) = PcmBuffer::create(cap, sample_rate, &self.cache_dir, spill) else {
            return false;
        };
        buf.total
            .store(if estimate > 0 { estimate } else { 0 }, Ordering::Relaxed);
        self.pcm = Some(buf);
        self.start_frame = self.start_seconds * sample_rate as f64;
        if let Some(ref k) = self.known {
            if k.sample_rate != sample_rate {
                self.grid = None;
                self.onsets = None;
            }
        }
        if self
            .known
            .as_ref()
            .is_none_or(|k| k.sample_rate != sample_rate)
        {
            let an = Arc::new(Mutex::new(Analyzer::new(
                sample_rate,
                cap,
                self.bpm_low,
                self.bpm_high,
            )));
            if let Some(cb) = self.on_analyzer_ready.take() {
                cb(Arc::clone(&an));
            }
            self.slot_analyzer = Some(an);
        }
        true
    }

    fn on_audio(&mut self, stereo: &[f32], frames: usize) -> bool {
        let samples = frames * 2;
        if self.conv.len() < samples {
            self.conv.resize(samples, 0);
        }
        to_int16(&stereo[..samples], &mut self.conv[..samples]);
        let pcm = self.pcm.as_ref().unwrap();
        pcm.append(&self.conv[..samples], frames);
        if let Some(ref an) = self.slot_analyzer {
            if let Ok(mut guard) = an.lock() {
                guard.feed(stereo, frames);
            }
        }
        let ready = pcm.ready.load(Ordering::Relaxed);
        if !self.posted && (ready as f64) > self.start_frame + (self.rate as f64) * 0.35 {
            self.posted = true;
            if !self.cancel.load(Ordering::Relaxed) {
                self.engine.load_track(
                    self.deck,
                    Some(Arc::clone(pcm)),
                    self.grid.clone(),
                    self.onsets.clone(),
                    self.start_frame,
                    self.ticket,
                );
            }
        }
        ready < pcm.capacity()
    }
}

impl LoadSink {
    fn finalize(mut self, mut err: String) -> (Option<Arc<Analysis>>, String) {
        if self.cancel.load(Ordering::Relaxed) {
            return (None, "cancelled".to_string());
        }
        let Some(pcm) = self.pcm.take() else {
            return (
                None,
                if err.is_empty() {
                    "unsupported".to_string()
                } else {
                    err
                },
            );
        };
        if pcm.ready.load(Ordering::Relaxed) < 1024 {
            if err.is_empty() {
                err = "unsupported".to_string();
            }
            return (None, err);
        }
        pcm.finish();
        if !self.posted {
            let clamped = self.start_frame.min(pcm.ready.load(Ordering::Relaxed) as f64);
            self.engine
                .load_track(self.deck, Some(pcm), self.grid, self.onsets, clamped, self.ticket);
        }
        let Some(an) = self.slot_analyzer else {
            return (self.known, err);
        };
        let finished = an.lock().ok().and_then(|mut a| a.finish(Some(&self.cancel)));
        let Some(analysis) = finished else {
            return (None, err);
        };
        if self.cancel.load(Ordering::Relaxed) {
            return (None, "cancelled".to_string());
        }
        if !analysis.anchors.is_empty() {
            self.engine
                .set_grid(self.deck, Some(Arc::new(BeatGrid::new(analysis.anchors.clone()))));
        }
        self.engine
            .set_onsets(self.deck, Some(Arc::new(analysis.onsets.clone())));
        (Some(analysis), err)
    }
}

struct AnalyseSink {
    an: Option<Analyzer>,
    seen: i64,
    limit: i64,
    bpm_low: f32,
    bpm_high: f32,
}

impl DecodeSink for AnalyseSink {
    fn on_format(&mut self, sample_rate: i32, estimate: i64) -> bool {
        let est = if estimate > 0 {
            estimate
        } else {
            sample_rate as i64 * 600
        };
        self.an = Some(Analyzer::new(sample_rate, est, self.bpm_low, self.bpm_high));
        self.limit = sample_rate as i64 * 60 * 240;
        true
    }
    fn on_audio(&mut self, stereo: &[f32], frames: usize) -> bool {
        if let Some(ref mut a) = self.an {
            a.feed(stereo, frames);
        }
        self.seen += frames as i64;
        self.seen < self.limit
    }
}

struct AllSink {
    cache_dir: String,
    max_seconds: i32,
    pcm: Option<Arc<PcmBuffer>>,
    conv: Vec<i16>,
}

impl DecodeSink for AllSink {
    fn on_format(&mut self, sample_rate: i32, _estimate: i64) -> bool {
        self.pcm = PcmBuffer::create(
            sample_rate as i64 * self.max_seconds as i64,
            sample_rate,
            &self.cache_dir,
            false,
        );
        self.pcm.is_some()
    }
    fn on_audio(&mut self, stereo: &[f32], frames: usize) -> bool {
        let samples = frames * 2;
        if self.conv.len() < samples {
            self.conv.resize(samples, 0);
        }
        to_int16(&stereo[..samples], &mut self.conv[..samples]);
        let pcm = self.pcm.as_ref().unwrap();
        pcm.append(&self.conv[..samples], frames);
        pcm.ready.load(Ordering::Relaxed) < pcm.capacity()
    }
}

/// Streaming fallback session fed from Kotlin `MediaCodec` (AAC/M4A/OGG/Opus).
pub struct StreamSession(StreamSessionInner);

enum StreamSessionInner {
    Load {
        pipeline: Pipeline,
        sink: LoadSink,
    },
    Analyse {
        pipeline: Pipeline,
        sink: AnalyseSink,
    },
    Pad {
        slot: usize,
        engine: Arc<Engine>,
        pipeline: Pipeline,
        sink: AllSink,
    },
}

impl StreamSession {
    pub fn is_analyse(&self) -> bool {
        matches!(self.0, StreamSessionInner::Analyse { .. })
    }

    pub fn feed(&mut self, samples: &[f32], frames: usize, cancel: Option<&AtomicBool>) -> bool {
        if cancel.is_some_and(|c| c.load(Ordering::Relaxed)) {
            return false;
        }
        match &mut self.0 {
            StreamSessionInner::Load { pipeline, sink } => {
                if sink.cancel.load(Ordering::Relaxed) {
                    return false;
                }
                pipeline.audio(samples, frames, sink)
            }
            StreamSessionInner::Analyse { pipeline, sink } => pipeline.audio(samples, frames, sink),
            StreamSessionInner::Pad { pipeline, sink, .. } => pipeline.audio(samples, frames, sink),
        }
    }

    pub fn finish_load(self) -> (Option<Arc<Analysis>>, String) {
        match self.0 {
            StreamSessionInner::Load { sink, .. } => sink.finalize(String::new()),
            _ => (None, "invalid".to_string()),
        }
    }

    pub fn finish_analyse(self, cancel: &AtomicBool) -> Option<Arc<Analysis>> {
        match self.0 {
            StreamSessionInner::Analyse { sink, .. } => {
                if sink.seen < 4096 || cancel.load(Ordering::Relaxed) {
                    return None;
                }
                sink.an.and_then(|mut a| a.finish(Some(cancel)))
            }
            _ => None,
        }
    }

    pub fn finish_pad(self) -> bool {
        match self.0 {
            StreamSessionInner::Pad { slot, engine, sink, .. } => {
                let Some(pcm) = sink.pcm else {
                    return false;
                };
                if pcm.ready.load(Ordering::Relaxed) < 32 {
                    return false;
                }
                pcm.finish();
                engine.load_pad(slot, Some(pcm));
                true
            }
            _ => false,
        }
    }
}

impl Loader {
    pub fn new(engine: Arc<Engine>, cache_dir: String) -> Self {
        Self {
            engine,
            cache_dir,
            slots: std::array::from_fn(|_| Mutex::new(Slot::default())),
        }
    }

    pub fn cancel(&self, deck: usize) {
        if deck <= K_DECKS {
            if let Ok(slot) = self.slots[deck].lock() {
                if let Some(c) = &slot.cancel {
                    c.store(true, Ordering::Relaxed);
                }
            }
        }
    }

    pub fn unload(&self, deck: usize) {
        self.cancel(deck);
        self.engine.load_track(deck, None, None, None, 0.0, 0);
    }

    fn make_load_sink(self: &Arc<Self>, r: LoadRequest) -> (LoadSink, Arc<AtomicBool>) {
        let cancel = Arc::new(AtomicBool::new(false));
        {
            let mut slot = self.slots[r.deck].lock().unwrap();
            if let Some(prev) = &slot.cancel {
                prev.store(true, Ordering::Relaxed);
            }
            slot.cancel = Some(Arc::clone(&cancel));
            slot.analyzer = None;
        }
        let mut grid = None;
        let mut onsets = None;
        if let Some(ref k) = r.known {
            if !k.anchors.is_empty() {
                grid = Some(Arc::new(BeatGrid::new(k.anchors.clone())));
            }
            onsets = Some(Arc::new(k.onsets.clone()));
        }
        let loader_ref = Arc::clone(self);
        let deck = r.deck;
        let sink = LoadSink {
            engine: Arc::clone(&self.engine),
            cache_dir: self.cache_dir.clone(),
            deck: r.deck,
            ticket: r.ticket,
            start_seconds: r.start_seconds,
            known: r.known,
            bpm_low: r.bpm_low,
            bpm_high: r.bpm_high,
            ram_budget: r.ram_budget,
            cancel: Arc::clone(&cancel),
            slot_analyzer: None,
            grid,
            onsets,
            pcm: None,
            posted: false,
            start_frame: 0.0,
            rate: 0,
            conv: Vec::new(),
            on_analyzer_ready: Some(Box::new(move |an| {
                if let Ok(mut s) = loader_ref.slots[deck].lock() {
                    s.analyzer = Some(an);
                }
            })),
        };
        (sink, cancel)
    }

    pub fn load_source(self: &Arc<Self>, source: Box<dyn MediaSource>, r: LoadRequest) -> LoadResult {
        let (mut sink, cancel) = self.make_load_sink(r);
        let mut err = String::new();
        let (handled, _) = decode_source(source, &mut sink, &cancel, &mut err);
        if !handled && !cancel.load(Ordering::Relaxed) {
            return LoadResult {
                analysis: None,
                error: err,
                try_platform: true,
            };
        }
        let (analysis, error) = sink.finalize(err);
        LoadResult {
            analysis,
            error,
            try_platform: false,
        }
    }

    pub fn start_load_stream(
        self: &Arc<Self>,
        r: LoadRequest,
        sample_rate: i32,
        channels: usize,
        estimated_frames: i64,
    ) -> Option<StreamSession> {
        let (mut sink, _) = self.make_load_sink(r);
        let mut pipeline = Pipeline::new();
        if !pipeline.format(sample_rate, channels, estimated_frames, &mut sink) {
            return None;
        }
        Some(StreamSession(StreamSessionInner::Load { pipeline, sink }))
    }

    pub fn analyse_source(
        &self,
        source: Box<dyn MediaSource>,
        bpm_low: f32,
        bpm_high: f32,
        cancel: &AtomicBool,
    ) -> (Option<Arc<Analysis>>, bool) {
        let mut sink = AnalyseSink {
            an: None,
            seen: 0,
            limit: 0,
            bpm_low,
            bpm_high,
        };
        let mut err = String::new();
        let (handled, _) = decode_source(source, &mut sink, cancel, &mut err);
        if !handled && !cancel.load(Ordering::Relaxed) {
            return (None, true);
        }
        if sink.seen < 4096 || cancel.load(Ordering::Relaxed) {
            return (None, false);
        }
        (sink.an.and_then(|mut a| a.finish(Some(cancel))), false)
    }

    pub fn start_analyse_stream(
        &self,
        bpm_low: f32,
        bpm_high: f32,
        sample_rate: i32,
        channels: usize,
        estimated_frames: i64,
    ) -> Option<StreamSession> {
        let mut sink = AnalyseSink {
            an: None,
            seen: 0,
            limit: 0,
            bpm_low,
            bpm_high,
        };
        let mut pipeline = Pipeline::new();
        if !pipeline.format(sample_rate, channels, estimated_frames, &mut sink) {
            return None;
        }
        Some(StreamSession(StreamSessionInner::Analyse { pipeline, sink }))
    }

    pub fn decode_pad_source(&self, slot: usize, source: Box<dyn MediaSource>, max_seconds: i32) -> (bool, bool) {
        let mut sink = AllSink {
            cache_dir: self.cache_dir.clone(),
            max_seconds,
            pcm: None,
            conv: Vec::new(),
        };
        let never = AtomicBool::new(false);
        let mut err = String::new();
        let (handled, _) = decode_source(source, &mut sink, &never, &mut err);
        if !handled {
            return (false, true);
        }
        let Some(pcm) = sink.pcm else {
            return (false, false);
        };
        if pcm.ready.load(Ordering::Relaxed) < 32 {
            return (false, false);
        }
        pcm.finish();
        self.engine.load_pad(slot, Some(pcm));
        (true, false)
    }

    pub fn start_pad_stream(
        &self,
        slot: usize,
        max_seconds: i32,
        sample_rate: i32,
        channels: usize,
        estimated_frames: i64,
    ) -> Option<StreamSession> {
        let mut sink = AllSink {
            cache_dir: self.cache_dir.clone(),
            max_seconds,
            pcm: None,
            conv: Vec::new(),
        };
        let mut pipeline = Pipeline::new();
        if !pipeline.format(sample_rate, channels, estimated_frames, &mut sink) {
            return None;
        }
        Some(StreamSession(StreamSessionInner::Pad {
            slot,
            engine: Arc::clone(&self.engine),
            pipeline,
            sink,
        }))
    }

    pub fn live_wave(&self, deck: usize, from: usize, out: &mut [u8]) -> usize {
        if deck > K_DECKS {
            return 0;
        }
        let an = self.slots[deck]
            .lock()
            .ok()
            .and_then(|s| s.analyzer.clone());
        let Some(an) = an else {
            return 0;
        };
        let Ok(guard) = an.try_lock() else {
            return 0;
        };
        guard.copy_wave(from, out)
    }
}
