#![allow(non_snake_case)]

use jni::objects::{JByteArray, JClass, JDoubleArray, JFloatArray, JObject, JObjectArray, JString};
use jni::sys::{jboolean, jdouble, jfloat, jint, jlong};
use jni::JNIEnv;

/// Entire JNI implementation under `#[forbid(unsafe_code)]` — zero `unsafe` blocks, fns, impls, or traits.
#[forbid(unsafe_code)]
mod imp {
    use std::collections::HashMap;
    use std::io::{Read, Seek, SeekFrom};
    use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};
    use std::sync::{Arc, Mutex, OnceLock};

    use jni::objects::{
        GlobalRef, JByteArray, JDoubleArray, JFloatArray, JObject, JObjectArray, JString, JValue,
    };
    use jni::sys::{jboolean, jbyte, jdouble, jfloat, jint, jlong, JNI_FALSE, JNI_TRUE};
    use jni::{JNIEnv, JavaVM};
    use symphonia::core::io::MediaSource;

    use crate::analysis::Analysis;
    use crate::dsp::common::{monotonic_ns, sync_monotonic_ns, K_DECKS};
    use crate::engine::beat_grid::{Anchor, BeatGrid};
    use crate::engine::deck::JogEvent;
    use crate::engine::engine::{Engine, Op};
    use crate::engine::loader::{LoadRequest, Loader, StreamSession};
    use crate::engine::sampler::Sampler;

    struct StreamEntry {
        session: StreamSession,
        scratch: Vec<f32>,
        channels: usize,
    }

    struct App {
        engine: Arc<Engine>,
        loader: Arc<Loader>,
        stop_batch: AtomicBool,
        jog_lock: Mutex<()>,
        analyses: Mutex<HashMap<i64, Arc<Analysis>>>,
        streams: Mutex<HashMap<i64, StreamEntry>>,
        next_id: AtomicI64,
        render_buf: Mutex<Vec<f32>>,
        mic_buf: Mutex<Vec<f32>>,
        rec_buf: Mutex<Vec<f32>>,
    }

    impl App {
        fn alloc_id(&self) -> i64 {
            self.next_id.fetch_add(1, Ordering::Relaxed)
        }

        fn insert_analysis(&self, a: Option<Arc<Analysis>>) -> i64 {
            let Some(arc) = a else { return 0 };
            let id = self.alloc_id();
            if let Ok(mut map) = self.analyses.lock() {
                map.insert(id, arc);
                id
            } else {
                0
            }
        }

        fn get_analysis(&self, id: i64) -> Option<Arc<Analysis>> {
            if id <= 0 {
                return None;
            }
            self.analyses.lock().ok()?.get(&id).cloned()
        }

        fn remove_analysis(&self, id: i64) {
            if id <= 0 {
                return;
            }
            if let Ok(mut map) = self.analyses.lock() {
                map.remove(&id);
            }
        }

        fn insert_stream(&self, session: StreamSession, channels: usize) -> i64 {
            let id = self.alloc_id();
            if let Ok(mut map) = self.streams.lock() {
                map.insert(
                    id,
                    StreamEntry {
                        session,
                        scratch: Vec::new(),
                        channels: channels.max(1),
                    },
                );
                id
            } else {
                0
            }
        }

        fn take_stream(&self, id: i64) -> Option<StreamEntry> {
            if id <= 0 {
                return None;
            }
            self.streams.lock().ok()?.remove(&id)
        }
    }

    static APP: OnceLock<App> = OnceLock::new();

    #[inline]
    fn app() -> Option<&'static App> {
        APP.get()
    }

    #[inline]
    fn deck_ok(d: i32) -> bool {
        d >= 0 && d <= K_DECKS as i32
    }

    #[inline]
    fn strip_ok(d: i32) -> bool {
        d >= 0 && d < K_DECKS as i32
    }

    fn jstring_to_string(env: &mut JNIEnv, s: &JString) -> String {
        if s.is_null() {
            return String::new();
        }
        env.get_string(s)
            .map(|js| js.into())
            .unwrap_or_default()
    }

    fn clear_exc(env: &mut JNIEnv) {
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_clear();
        }
    }

    /// Safe Symphonia `MediaSource` backed by a Kotlin `ByteSource` object.
    struct JniSource {
        vm: JavaVM,
        source: GlobalRef,
        scratch: GlobalRef,
        scratch_i8: Vec<jbyte>,
        pos: u64,
        len: u64,
    }

    impl JniSource {
        const CHUNK: usize = 65_536;

        fn new(env: &mut JNIEnv, source: JObject) -> Option<Self> {
            if source.is_null() {
                return None;
            }
            let vm = env.get_java_vm().ok()?;
            let source_ref = env.new_global_ref(&source).ok()?;
            let len_res = env.call_method(source_ref.as_obj(), "length", "()J", &[]);
            let len_j = match len_res.and_then(|v| v.j()) {
                Ok(v) => v,
                Err(_) => {
                    clear_exc(env);
                    return None;
                }
            };
            let arr = env.new_byte_array(Self::CHUNK as i32).ok()?;
            let scratch = env.new_global_ref(&arr).ok()?;
            Some(Self {
                vm,
                source: source_ref,
                scratch,
                scratch_i8: vec![0; Self::CHUNK],
                pos: 0,
                len: len_j.max(0) as u64,
            })
        }
    }

    impl Read for JniSource {
        fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
            if buf.is_empty() {
                return Ok(0);
            }
            if self.len > 0 && self.pos >= self.len {
                return Ok(0);
            }
            let want = buf.len().min(Self::CHUNK);
            let mut env = self
                .vm
                .get_env()
                .map_err(|_| std::io::Error::new(std::io::ErrorKind::Other, "jni env unavailable"))?;
            let read_res = env.with_local_frame(16, |env| -> jni::errors::Result<Option<usize>> {
                let got = env
                    .call_method(
                        self.source.as_obj(),
                        "read",
                        "([BJI)I",
                        &[
                            JValue::Object(self.scratch.as_obj()),
                            JValue::Long(self.pos as jlong),
                            JValue::Int(want as jint),
                        ],
                    )?
                    .i()?;
                if got <= 0 {
                    return Ok(Some(0));
                }
                let got_usize = (got as usize).min(want);
                let local = env.new_local_ref(self.scratch.as_obj())?;
                let jba = JByteArray::from(local);
                env.get_byte_array_region(&jba, 0, &mut self.scratch_i8[..got_usize])?;
                Ok(Some(got_usize))
            });
            let got_usize = match read_res {
                Ok(Some(n)) => n,
                Ok(None) => 0,
                Err(_) => {
                    clear_exc(&mut env);
                    return Err(std::io::Error::new(std::io::ErrorKind::Other, "read failed"));
                }
            };
            if got_usize == 0 {
                return Ok(0);
            }
            for (dst, &src) in buf[..got_usize].iter_mut().zip(&self.scratch_i8[..got_usize]) {
                *dst = src as u8;
            }
            self.pos = self.pos.saturating_add(got_usize as u64);
            Ok(got_usize)
        }
    }

    impl Seek for JniSource {
        fn seek(&mut self, style: SeekFrom) -> std::io::Result<u64> {
            let next = match style {
                SeekFrom::Start(p) => Some(p),
                SeekFrom::Current(off) => self.pos.checked_add_signed(off),
                SeekFrom::End(off) => {
                    if self.len == 0 {
                        return Err(std::io::Error::new(
                            std::io::ErrorKind::Unsupported,
                            "unknown length",
                        ));
                    }
                    self.len.checked_add_signed(off)
                }
            };
            let Some(p) = next else {
                return Err(std::io::Error::new(
                    std::io::ErrorKind::InvalidInput,
                    "invalid seek position",
                ));
            };
            self.pos = p;
            Ok(p)
        }
    }

    impl MediaSource for JniSource {
        fn is_seekable(&self) -> bool {
            true
        }
        fn byte_len(&self) -> Option<u64> {
            if self.len > 0 { Some(self.len) } else { None }
        }
    }

    fn parse_anchors(env: &mut JNIEnv, arr: &JDoubleArray) -> Option<Vec<Anchor>> {
        if arr.is_null() {
            return Some(Vec::new());
        }
        let total = env.get_array_length(arr).ok()? as usize;
        let n = total / 3;
        if n == 0 {
            return Some(Vec::new());
        }
        let mut v = vec![0.0_f64; n * 3];
        env.get_double_array_region(arr, 0, &mut v).ok()?;
        let mut out = Vec::with_capacity(n);
        for i in 0..n {
            let f = v[i * 3];
            let b = v[i * 3 + 1];
            let fpb = v[i * 3 + 2];
            if !f.is_finite() || !b.is_finite() || !fpb.is_finite() || fpb <= 0.0 {
                return None;
            }
            if let Some(prev) = out.last() {
                let prev: &Anchor = prev;
                if f <= prev.frame || b <= prev.beat {
                    return None;
                }
            }
            out.push(Anchor {
                frame: f,
                beat: b,
                frames_per_beat: fpb,
            });
        }
        Some(out)
    }

    fn set_error(env: &mut JNIEnv, error: &JObjectArray, msg: &str) {
        if error.is_null() {
            return;
        }
        if env.get_array_length(error).unwrap_or(0) > 0 {
            if let Ok(s) = env.new_string(msg) {
                let _ = env.set_object_array_element(error, 0, s);
            }
        }
    }

    pub fn init(mut env: JNIEnv, cache: JString, now_ns: jlong) {
        sync_monotonic_ns(now_ns);
        let dir = jstring_to_string(&mut env, &cache);
        let _ = APP.get_or_init(|| {
            let engine = Arc::new(Engine::new());
            let loader = Arc::new(Loader::new(Arc::clone(&engine), dir));
            App {
                engine,
                loader,
                stop_batch: AtomicBool::new(false),
                jog_lock: Mutex::new(()),
                analyses: Mutex::new(HashMap::new()),
                streams: Mutex::new(HashMap::new()),
                next_id: AtomicI64::new(1),
                render_buf: Mutex::new(Vec::new()),
                mic_buf: Mutex::new(Vec::new()),
                rec_buf: Mutex::new(Vec::new()),
            }
        });
    }

    pub fn set_sample_rate(sample_rate: jint) {
        if let Some(a) = app() {
            a.engine.set_sample_rate(sample_rate);
        }
    }

    pub fn set_output_latency_ns(ns: jlong) {
        if let Some(a) = app() {
            a.engine.set_output_latency_ns(ns);
        }
    }

    pub fn set_mic_on(on: jboolean) {
        if let Some(a) = app() {
            a.engine.set_mic_on(on != JNI_FALSE);
        }
    }

    pub fn render(env: JNIEnv, out: JFloatArray, frames: jint, channels: jint) {
        let Some(a) = app() else { return };
        if out.is_null() || frames <= 0 || channels <= 0 {
            return;
        }
        let ch = channels as usize;
        let fr = frames as usize;
        let need = fr.saturating_mul(ch);
        let Ok(arr_len) = env.get_array_length(&out) else {
            return;
        };
        if need == 0 || (arr_len as usize) < need {
            return;
        }
        let Ok(mut buf) = a.render_buf.lock() else {
            return;
        };
        if buf.len() < need {
            buf.resize(need, 0.0);
        }
        a.engine.render(&mut buf[..need], fr, ch);
        let _ = env.set_float_array_region(&out, 0, &buf[..need]);
    }

    pub fn push_mic(env: JNIEnv, samples: JFloatArray, count: jint) {
        let Some(a) = app() else { return };
        if samples.is_null() || count <= 0 {
            return;
        }
        let Ok(arr_len) = env.get_array_length(&samples) else {
            return;
        };
        let n = (count as usize).min(arr_len.max(0) as usize);
        if n == 0 {
            return;
        }
        let Ok(mut buf) = a.mic_buf.lock() else {
            return;
        };
        if buf.len() < n {
            buf.resize(n, 0.0);
        }
        if env.get_float_array_region(&samples, 0, &mut buf[..n]).is_ok() {
            a.engine.push_mic(&buf[..n]);
        }
    }

    pub fn command(op: jint, target: jint, a: jdouble, b: jdouble, i: jlong) {
        let Some(app) = app() else { return };
        if let Some(op_e) = Op::from_i32(op) {
            if a.is_finite() && b.is_finite() {
                app.engine.command(op_e, target, a, b, i);
            }
        }
    }

    pub fn jog(deck: jint, time_ns: jlong, frames: jdouble, session: jint) {
        let Some(a) = app() else { return };
        if !deck_ok(deck) || !frames.is_finite() {
            return;
        }
        if let Ok(_g) = a.jog_lock.lock() {
            a.engine.deck_params[deck as usize].jog.push(JogEvent {
                time_ns,
                frames,
                session: session as u32,
            });
        }
    }

    pub fn deck_param(deck: jint, what: jint, v: jfloat) {
        let Some(a) = app() else { return };
        if !deck_ok(deck) || !v.is_finite() {
            return;
        }
        let dp = &a.engine.deck_params[deck as usize];
        match what {
            0 => dp.set_tempo(v),
            1 => dp.set_key_shift(v),
            2 => dp.set_bend(v),
            3 => dp.set_start_sec(v),
            4 => dp.set_brake_sec(v),
            5 => dp.keylock.store(v > 0.5, Ordering::Relaxed),
            6 => dp.slip.store(v > 0.5, Ordering::Relaxed),
            7 => dp.quantize.store(v > 0.5, Ordering::Relaxed),
            8 => dp.click.store(v > 0.5, Ordering::Relaxed),
            9 => dp.sync_beats.store((v as i32).max(1), Ordering::Relaxed),
            20..=29 if strip_ok(deck) => {
                let sp = &a.engine.strip_params[deck as usize];
                match what {
                    20 => sp.set_trim(v),
                    21 => sp.set_auto_gain(v),
                    22 => sp.set_low(v),
                    23 => sp.set_mid(v),
                    24 => sp.set_high(v),
                    25 => sp.set_filter(v),
                    26 => sp.set_fader(v),
                    27 => sp.side.store(v as i32, Ordering::Relaxed),
                    28 => sp.pfl.store(v > 0.5, Ordering::Relaxed),
                    29 => a.engine.set_sweep_resonance(deck as usize, v),
                    _ => {}
                }
            }
            _ => {}
        }
    }

    pub fn mix_param(what: jint, v: jfloat) {
        let Some(a) = app() else { return };
        if !v.is_finite() {
            return;
        }
        let e = &a.engine;
        match what {
            0 => e.set_crossfader(v),
            1 => e.crossfader_curve.store(v as i32, Ordering::Relaxed),
            2 => e.set_master_gain(v),
            3 => e.set_sampler_gain(v),
            4 => e.sampler_pfl.store(v > 0.5, Ordering::Relaxed),
            5 => e.phones_mode.store(v as i32, Ordering::Relaxed),
            6 => e.set_phones_gain(v),
            7 => e.set_phones_mix(v),
            8 => e.pinned_leader.store(v as i32, Ordering::Relaxed),
            9 => e.set_mic_gain(v),
            10 => e.set_mic_duck(v),
            11 => e.set_sampler_quantize(v > 0.5),
            12 => e.set_piano_gain(v),
            13 => e.set_piano_sound(v as i32),
            14 => e.set_piano_sustain(v > 0.5),
            _ => {}
        }
    }

    pub fn fx_param(unit: jint, what: jint, v: jfloat) {
        let Some(a) = app() else { return };
        if !(0..=1).contains(&unit) || !v.is_finite() {
            return;
        }
        a.engine.set_fx_param(unit as usize, what, v);
    }

    pub fn pad_param(slot: jint, what: jint, v: jfloat) {
        let Some(a) = app() else { return };
        if slot < 0 || slot >= Sampler::K_SLOTS as i32 || !v.is_finite() {
            return;
        }
        a.engine.set_pad_param(slot as usize, what, v);
    }

    pub fn snapshot(env: JNIEnv, arr: JDoubleArray) {
        let Some(a) = app() else { return };
        if arr.is_null() {
            return;
        }
        const LEN: usize = 16 + (K_DECKS + 1) * 24;
        let Ok(arr_len) = env.get_array_length(&arr) else {
            return;
        };
        if (arr_len as usize) < LEN {
            return;
        }
        let mut out = [0.0_f64; LEN];
        let v = a.engine.view();
        out[0] = monotonic_ns() as f64;
        out[1] = v.master_l as f64;
        out[2] = v.master_r as f64;
        out[3] = v.limiter as f64;
        out[4] = v.leader as f64;
        out[5] = v.master_bpm;
        out[6] = v.master_beat;
        out[7] = v.pads as f64;
        out[8] = v.load as f64;
        out[9] = v.sample_rate as f64;
        out[10] = v.mic_level as f64;
        out[11] = if a.engine.recorder.active() {
            a.engine.recorder.frames() as f64
        } else {
            -1.0
        };
        for i in 0..=K_DECKS {
            let d = &v.decks[i];
            let o = &mut out[16 + i * 24..16 + (i + 1) * 24];
            o[0] = d.flags as f64;
            o[1] = d.pos;
            o[2] = d.frames_per_second;
            o[3] = d.heard_at_ns as f64;
            o[4] = d.loop_in;
            o[5] = d.loop_out;
            o[6] = d.slip_pos;
            o[7] = d.cue;
            o[8] = d.bpm;
            o[9] = d.track_bpm;
            o[10] = d.beat;
            o[11] = d.level_l as f64;
            o[12] = d.level_r as f64;
            o[13] = d.ready;
            o[14] = d.total;
            o[15] = d.tempo as f64;
            o[16] = d.phase_error as f64;
            o[17] = d.ended_count as f64;
            o[18] = d.source_rate;
            o[19] = d.ticket as f64;
        }
        let _ = env.set_double_array_region(&arr, 0, &out);
    }

    pub fn housekeeping() {
        if let Some(a) = app() {
            a.engine.collect_garbage();
        }
    }

    #[allow(clippy::too_many_arguments)]
    pub fn load(
        mut env: JNIEnv,
        deck: jint,
        ticket: jint,
        source: JObject,
        start: jdouble,
        known: jlong,
        lo: jfloat,
        hi: jfloat,
        budget: jlong,
        error: JObjectArray,
    ) -> jlong {
        let Some(a) = app() else { return 0 };
        if !deck_ok(deck) {
            return 0;
        }
        let Some(src) = JniSource::new(&mut env, source) else {
            set_error(&mut env, &error, "source");
            return 0;
        };
        let req = LoadRequest {
            deck: deck as usize,
            ticket,
            start_seconds: if start.is_finite() { start } else { 0.0 },
            known: a.get_analysis(known),
            bpm_low: lo,
            bpm_high: hi,
            ram_budget: budget,
        };
        let res = a.loader.load_source(Box::new(src), req);
        if res.try_platform {
            return -1;
        }
        if res.analysis.is_none() {
            set_error(&mut env, &error, &res.error);
        }
        a.insert_analysis(res.analysis)
    }

    pub fn analyse(mut env: JNIEnv, source: JObject, lo: jfloat, hi: jfloat) -> jlong {
        let Some(a) = app() else { return 0 };
        let Some(src) = JniSource::new(&mut env, source) else {
            return 0;
        };
        let (res, try_platform) = a.loader.analyse_source(Box::new(src), lo, hi, &a.stop_batch);
        if try_platform {
            return -1;
        }
        a.insert_analysis(res)
    }

    pub fn load_pad(mut env: JNIEnv, slot: jint, source: JObject) -> jint {
        let Some(a) = app() else { return 0 };
        if slot < 0 || slot >= Sampler::K_SLOTS as i32 {
            return 0;
        }
        let Some(src) = JniSource::new(&mut env, source) else {
            return 0;
        };
        let (ok, try_platform) = a.loader.decode_pad_source(slot as usize, Box::new(src), 60);
        if try_platform {
            -1
        } else if ok {
            1
        } else {
            0
        }
    }

    #[allow(clippy::too_many_arguments)]
    pub fn stream_load_start(
        deck: jint,
        ticket: jint,
        sample_rate: jint,
        channels: jint,
        estimated_frames: jlong,
        start: jdouble,
        known: jlong,
        lo: jfloat,
        hi: jfloat,
        budget: jlong,
    ) -> jlong {
        let Some(a) = app() else { return 0 };
        if !deck_ok(deck) || sample_rate <= 0 || channels <= 0 {
            return 0;
        }
        let ch = channels as usize;
        let req = LoadRequest {
            deck: deck as usize,
            ticket,
            start_seconds: if start.is_finite() { start } else { 0.0 },
            known: a.get_analysis(known),
            bpm_low: lo,
            bpm_high: hi,
            ram_budget: budget,
        };
        let Some(session) = a
            .loader
            .start_load_stream(req, sample_rate, ch, estimated_frames)
        else {
            return 0;
        };
        a.insert_stream(session, ch)
    }

    pub fn stream_analyse_start(
        lo: jfloat,
        hi: jfloat,
        sample_rate: jint,
        channels: jint,
        estimated_frames: jlong,
    ) -> jlong {
        let Some(a) = app() else { return 0 };
        if sample_rate <= 0 || channels <= 0 {
            return 0;
        }
        let ch = channels as usize;
        let Some(session) = a
            .loader
            .start_analyse_stream(lo, hi, sample_rate, ch, estimated_frames)
        else {
            return 0;
        };
        a.insert_stream(session, ch)
    }

    pub fn stream_pad_start(
        slot: jint,
        sample_rate: jint,
        channels: jint,
        estimated_frames: jlong,
    ) -> jlong {
        let Some(a) = app() else { return 0 };
        if slot < 0 || slot >= Sampler::K_SLOTS as i32 || sample_rate <= 0 || channels <= 0 {
            return 0;
        }
        let ch = channels as usize;
        let Some(session) = a
            .loader
            .start_pad_stream(slot as usize, 60, sample_rate, ch, estimated_frames)
        else {
            return 0;
        };
        a.insert_stream(session, ch)
    }

    pub fn stream_feed(env: JNIEnv, handle: jlong, samples: JFloatArray, frames: jint) -> jboolean {
        let Some(a) = app() else { return JNI_FALSE };
        if handle <= 0 || samples.is_null() || frames <= 0 {
            return JNI_FALSE;
        }
        let Ok(arr_len) = env.get_array_length(&samples) else {
            return JNI_FALSE;
        };
        let Ok(mut map) = a.streams.lock() else {
            return JNI_FALSE;
        };
        let Some(entry) = map.get_mut(&handle) else {
            return JNI_FALSE;
        };
        let fr = frames as usize;
        let need = fr.saturating_mul(entry.channels);
        if need == 0 || (arr_len as usize) < need {
            return JNI_FALSE;
        }
        if entry.scratch.len() < need {
            entry.scratch.resize(need, 0.0);
        }
        if env
            .get_float_array_region(&samples, 0, &mut entry.scratch[..need])
            .is_err()
        {
            return JNI_FALSE;
        }
        let cancel = if entry.session.is_analyse() {
            Some(&a.stop_batch)
        } else {
            None
        };
        if entry.session.feed(&entry.scratch[..need], fr, cancel) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    pub fn stream_load_finish(mut env: JNIEnv, handle: jlong, error: JObjectArray) -> jlong {
        let Some(a) = app() else { return 0 };
        let Some(entry) = a.take_stream(handle) else {
            return 0;
        };
        let (analysis, err) = entry.session.finish_load();
        if analysis.is_none() && !err.is_empty() {
            set_error(&mut env, &error, &err);
        }
        a.insert_analysis(analysis)
    }

    pub fn stream_analyse_finish(handle: jlong) -> jlong {
        let Some(a) = app() else { return 0 };
        let Some(entry) = a.take_stream(handle) else {
            return 0;
        };
        a.insert_analysis(entry.session.finish_analyse(&a.stop_batch))
    }

    pub fn stream_pad_finish(handle: jlong) -> jboolean {
        let Some(a) = app() else { return JNI_FALSE };
        let Some(entry) = a.take_stream(handle) else {
            return JNI_FALSE;
        };
        if entry.session.finish_pad() {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    pub fn stream_cancel(handle: jlong) {
        if let Some(a) = app() {
            let _ = a.take_stream(handle);
        }
    }

    pub fn cancel_load(deck: jint) {
        if let Some(a) = app() {
            if deck_ok(deck) {
                a.loader.cancel(deck as usize);
            }
        }
    }

    pub fn unload(deck: jint) {
        if let Some(a) = app() {
            if deck_ok(deck) {
                a.loader.unload(deck as usize);
            }
        }
    }

    pub fn live_wave(
        env: JNIEnv,
        deck: jint,
        from: jint,
        out: JByteArray,
        out_column: jint,
        max_columns: jint,
    ) -> jint {
        let Some(a) = app() else { return 0 };
        if !deck_ok(deck) || out.is_null() || from < 0 || out_column < 0 || max_columns <= 0 {
            return 0;
        }
        let Ok(out_len) = env.get_array_length(&out) else {
            return 0;
        };
        let out_cols = out_len / 3;
        if out_column >= out_cols {
            return 0;
        }
        let capped = max_columns.min(out_cols - out_column) as usize;
        let mut tmp = vec![0u8; capped * 3];
        let n = a.loader.live_wave(deck as usize, from as usize, &mut tmp);
        if n > 0 {
            let signed: Vec<jbyte> = tmp[..n * 3].iter().map(|&b| b as jbyte).collect();
            let _ = env.set_byte_array_region(&out, out_column * 3, &signed);
        }
        n as jint
    }

    pub fn set_grid(mut env: JNIEnv, deck: jint, anchors: JDoubleArray) {
        let Some(a) = app() else { return };
        if !deck_ok(deck) {
            return;
        }
        let Some(list) = parse_anchors(&mut env, &anchors) else {
            return;
        };
        if list.is_empty() {
            a.engine.set_grid(deck as usize, None);
        } else {
            a.engine
                .set_grid(deck as usize, Some(Arc::new(BeatGrid::new(list))));
        }
    }

    pub fn clear_pad(slot: jint) {
        if let Some(a) = app() {
            if slot >= 0 && slot < Sampler::K_SLOTS as i32 {
                a.engine.load_pad(slot as usize, None);
            }
        }
    }

    pub fn stop_analysis(stop: jboolean) {
        if let Some(a) = app() {
            a.stop_batch.store(stop != JNI_FALSE, Ordering::Relaxed);
        }
    }

    pub fn analysis_load(mut env: JNIEnv, path: JString) -> jlong {
        let Some(a) = app() else { return 0 };
        let p = jstring_to_string(&mut env, &path);
        a.insert_analysis(Analysis::load(&p))
    }

    pub fn analysis_save(mut env: JNIEnv, h: jlong, path: JString) -> jboolean {
        let Some(app) = app() else { return JNI_FALSE };
        let Some(a) = app.get_analysis(h) else {
            return JNI_FALSE;
        };
        let p = jstring_to_string(&mut env, &path);
        if a.save(&p) { JNI_TRUE } else { JNI_FALSE }
    }

    pub fn analysis_free(h: jlong) {
        if let Some(a) = app() {
            a.remove_analysis(h);
        }
    }

    pub fn analysis_info<'local>(env: JNIEnv<'local>, h: jlong) -> JDoubleArray<'local> {
        let Some(app) = app() else {
            return JObject::null().into();
        };
        let Some(a) = app.get_analysis(h) else {
            return JObject::null().into();
        };
        let v: [f64; 12] = [
            a.bpm,
            if a.steady { 1.0 } else { 0.0 },
            a.beat_confidence as f64,
            a.key as f64,
            a.key_confidence as f64,
            a.lufs as f64,
            a.peak as f64,
            a.sample_rate as f64,
            a.frames as f64,
            a.first_sound as f64,
            a.last_sound as f64,
            0.0,
        ];
        let Ok(out) = env.new_double_array(12) else {
            return JObject::null().into();
        };
        let _ = env.set_double_array_region(&out, 0, &v);
        out
    }

    pub fn analysis_grid<'local>(env: JNIEnv<'local>, h: jlong) -> JDoubleArray<'local> {
        let Some(app) = app() else {
            return JObject::null().into();
        };
        let Some(a) = app.get_analysis(h) else {
            return JObject::null().into();
        };
        let mut v = Vec::with_capacity(a.anchors.len() * 3);
        for k in &a.anchors {
            v.extend_from_slice(&[k.frame, k.beat, k.frames_per_beat]);
        }
        let Ok(out) = env.new_double_array(v.len() as i32) else {
            return JObject::null().into();
        };
        if !v.is_empty() {
            let _ = env.set_double_array_region(&out, 0, &v);
        }
        out
    }

    pub fn analysis_regrid(mut env: JNIEnv, h: jlong, anchors: JDoubleArray) -> jlong {
        let Some(app) = app() else { return 0 };
        let Some(a) = app.get_analysis(h) else {
            return 0;
        };
        let Some(list) = parse_anchors(&mut env, &anchors) else {
            return 0;
        };
        if list.is_empty() {
            return 0;
        }
        let n = list.len();
        let grid = BeatGrid::new(list);
        let mut b = (*a).clone();
        b.anchors = grid.anchors().to_vec();
        b.steady = n == 1;
        b.bpm = if n == 1 {
            60.0 * a.sample_rate as f64 / b.anchors[0].frames_per_beat
        } else {
            let front = b.anchors.first().unwrap();
            let back = b.anchors.last().unwrap();
            60.0 * a.sample_rate as f64 * (back.beat - front.beat)
                / (back.frame - front.frame).max(1.0)
        };
        b.beat_confidence = 1.0;
        app.insert_analysis(Some(Arc::new(b)))
    }

    pub fn analysis_sections<'local>(env: JNIEnv<'local>, h: jlong) -> JDoubleArray<'local> {
        let Some(app) = app() else {
            return JObject::null().into();
        };
        let Some(a) = app.get_analysis(h) else {
            return JObject::null().into();
        };
        let mut v = Vec::with_capacity(a.sections.len() * 3);
        for s in &a.sections {
            v.extend_from_slice(&[s.beat, s.kind as f64, s.energy as f64 / 255.0]);
        }
        let Ok(out) = env.new_double_array(v.len() as i32) else {
            return JObject::null().into();
        };
        if !v.is_empty() {
            let _ = env.set_double_array_region(&out, 0, &v);
        }
        out
    }

    pub fn analysis_wave<'local>(env: JNIEnv<'local>, h: jlong) -> JByteArray<'local> {
        let Some(app) = app() else {
            return JObject::null().into();
        };
        let Some(a) = app.get_analysis(h) else {
            return JObject::null().into();
        };
        let Ok(out) = env.new_byte_array(a.wave.len() as i32) else {
            return JObject::null().into();
        };
        if !a.wave.is_empty() {
            let signed: Vec<jbyte> = a.wave.iter().map(|&b| b as jbyte).collect();
            let _ = env.set_byte_array_region(&out, 0, &signed);
        }
        out
    }

    pub fn record_start() -> jboolean {
        let Some(a) = app() else { return JNI_FALSE };
        if a.engine.recorder.start() {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    pub fn record_stop() {
        if let Some(a) = app() {
            a.engine.recorder.stop();
        }
    }

    pub fn record_pull(env: JNIEnv, out: JFloatArray) -> jint {
        let Some(a) = app() else { return 0 };
        if out.is_null() {
            return 0;
        }
        let Ok(arr_len) = env.get_array_length(&out) else {
            return 0;
        };
        let cap = arr_len.max(0) as usize;
        if cap == 0 {
            return 0;
        }
        let Ok(mut buf) = a.rec_buf.lock() else {
            return 0;
        };
        if buf.len() < cap {
            buf.resize(cap, 0.0);
        }
        let got = a.engine.recorder.pull(&mut buf[..cap]);
        if got > 0 {
            let _ = env.set_float_array_region(&out, 0, &buf[..got]);
        }
        got as jint
    }
}

// One-line symbol export shims required by Android's `System.loadLibrary("rille")`.
// Every line delegates directly to `imp` (`#[forbid(unsafe_code)]`) with zero logic here.

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_init<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    cache: JString<'local>,
    now_ns: jlong,
) {
    imp::init(env, cache, now_ns);
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_setSampleRate<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    sample_rate: jint,
) {
    imp::set_sample_rate(sample_rate);
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_setOutputLatencyNs<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    ns: jlong,
) {
    imp::set_output_latency_ns(ns);
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_setMicOn<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    on: jboolean,
) {
    imp::set_mic_on(on);
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_render<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    out: JFloatArray<'local>,
    frames: jint,
    channels: jint,
) {
    imp::render(env, out, frames, channels);
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_pushMic<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    samples: JFloatArray<'local>,
    count: jint,
) {
    imp::push_mic(env, samples, count);
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_command<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    op: jint,
    target: jint,
    a: jdouble,
    b: jdouble,
    i: jlong,
) {
    imp::command(op, target, a, b, i);
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_jog<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    deck: jint,
    time_ns: jlong,
    frames: jdouble,
    session: jint,
) {
    imp::jog(deck, time_ns, frames, session);
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_deckParam<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    deck: jint,
    what: jint,
    v: jfloat,
) {
    imp::deck_param(deck, what, v);
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_mixParam<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    what: jint,
    v: jfloat,
) {
    imp::mix_param(what, v);
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_fxParam<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    unit: jint,
    what: jint,
    v: jfloat,
) {
    imp::fx_param(unit, what, v);
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_padParam<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    slot: jint,
    what: jint,
    v: jfloat,
) {
    imp::pad_param(slot, what, v);
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_snapshot<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    arr: JDoubleArray<'local>,
) {
    imp::snapshot(env, arr);
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_housekeeping<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
) {
    imp::housekeeping();
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_load<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    deck: jint,
    ticket: jint,
    source: JObject<'local>,
    start: jdouble,
    known: jlong,
    lo: jfloat,
    hi: jfloat,
    budget: jlong,
    error: JObjectArray<'local>,
) -> jlong {
    imp::load(env, deck, ticket, source, start, known, lo, hi, budget, error)
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_analyse<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    source: JObject<'local>,
    lo: jfloat,
    hi: jfloat,
) -> jlong {
    imp::analyse(env, source, lo, hi)
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_loadPad<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    slot: jint,
    source: JObject<'local>,
) -> jint {
    imp::load_pad(env, slot, source)
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_streamLoadStart<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    deck: jint,
    ticket: jint,
    sample_rate: jint,
    channels: jint,
    estimated_frames: jlong,
    start: jdouble,
    known: jlong,
    lo: jfloat,
    hi: jfloat,
    budget: jlong,
) -> jlong {
    imp::stream_load_start(deck, ticket, sample_rate, channels, estimated_frames, start, known, lo, hi, budget)
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_streamAnalyseStart<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    lo: jfloat,
    hi: jfloat,
    sample_rate: jint,
    channels: jint,
    estimated_frames: jlong,
) -> jlong {
    imp::stream_analyse_start(lo, hi, sample_rate, channels, estimated_frames)
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_streamPadStart<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    slot: jint,
    sample_rate: jint,
    channels: jint,
    estimated_frames: jlong,
) -> jlong {
    imp::stream_pad_start(slot, sample_rate, channels, estimated_frames)
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_streamFeed<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    handle: jlong,
    samples: JFloatArray<'local>,
    frames: jint,
) -> jboolean {
    imp::stream_feed(env, handle, samples, frames)
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_streamLoadFinish<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    handle: jlong,
    error: JObjectArray<'local>,
) -> jlong {
    imp::stream_load_finish(env, handle, error)
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_streamAnalyseFinish<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    handle: jlong,
) -> jlong {
    imp::stream_analyse_finish(handle)
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_streamPadFinish<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    handle: jlong,
) -> jboolean {
    imp::stream_pad_finish(handle)
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_streamCancel<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    handle: jlong,
) {
    imp::stream_cancel(handle);
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_cancelLoad<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    deck: jint,
) {
    imp::cancel_load(deck);
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_unload<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    deck: jint,
) {
    imp::unload(deck);
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_liveWave<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    deck: jint,
    from: jint,
    out: JByteArray<'local>,
    out_column: jint,
    max_columns: jint,
) -> jint {
    imp::live_wave(env, deck, from, out, out_column, max_columns)
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_setGrid<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    deck: jint,
    anchors: JDoubleArray<'local>,
) {
    imp::set_grid(env, deck, anchors);
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_clearPad<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    slot: jint,
) {
    imp::clear_pad(slot);
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_stopAnalysis<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    stop: jboolean,
) {
    imp::stop_analysis(stop);
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_analysisLoad<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    path: JString<'local>,
) -> jlong {
    imp::analysis_load(env, path)
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_analysisSave<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    h: jlong,
    path: JString<'local>,
) -> jboolean {
    imp::analysis_save(env, h, path)
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_analysisFree<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    h: jlong,
) {
    imp::analysis_free(h);
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_analysisInfo<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    h: jlong,
) -> JDoubleArray<'local> {
    imp::analysis_info(env, h)
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_analysisGrid<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    h: jlong,
) -> JDoubleArray<'local> {
    imp::analysis_grid(env, h)
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_analysisRegrid<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    h: jlong,
    anchors: JDoubleArray<'local>,
) -> jlong {
    imp::analysis_regrid(env, h, anchors)
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_analysisSections<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    h: jlong,
) -> JDoubleArray<'local> {
    imp::analysis_sections(env, h)
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_analysisWave<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    h: jlong,
) -> JByteArray<'local> {
    imp::analysis_wave(env, h)
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_recordStart<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
) -> jboolean {
    imp::record_start()
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_recordStop<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
) {
    imp::record_stop();
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_rille_dj_audio_Native_recordPull<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    out: JFloatArray<'local>,
) -> jint {
    imp::record_pull(env, out)
}
