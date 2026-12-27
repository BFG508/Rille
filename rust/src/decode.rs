use std::fs::File;
use std::io::SeekFrom;
use std::sync::atomic::{AtomicBool, Ordering};

use symphonia::core::audio::SampleBuffer;
use symphonia::core::codecs::{DecoderOptions, CODEC_TYPE_NULL};
use symphonia::core::errors::Error as SymphoniaError;
use symphonia::core::formats::FormatOptions;
use symphonia::core::io::{MediaSource, MediaSourceStream};
use symphonia::core::meta::MetadataOptions;
use symphonia::core::probe::Hint;

use crate::dsp::common::PI_D;

pub trait DecodeSink {
    fn on_format(&mut self, sample_rate: i32, estimated_frames: i64) -> bool;
    fn on_audio(&mut self, stereo: &[f32], frames: usize) -> bool;
}

/// Halves the sample rate with a 31-tap Blackman half-band filter.
struct Halver {
    c: [f32; Self::K_TAPS],
    hist: Vec<f32>,
    phase: usize,
}

impl Halver {
    const K_TAPS: usize = 31;

    fn new() -> Self {
        let mut c = [0.0_f32; Self::K_TAPS];
        let mut sum = 0.0_f64;
        let half = ((Self::K_TAPS - 1) / 2) as f64;
        for i in 0..Self::K_TAPS {
            let x = i as f64 - half;
            let s = if x == 0.0 {
                0.5
            } else {
                (PI_D * x * 0.5).sin() / (PI_D * x)
            };
            let t = i as f64 / (Self::K_TAPS - 1) as f64;
            let w = 0.42 - 0.5 * (2.0 * PI_D * t).cos() + 0.08 * (4.0 * PI_D * t).cos();
            c[i] = (s * w) as f32;
            sum += s * w;
        }
        for v in &mut c {
            *v = (*v as f64 / sum) as f32;
        }
        Self {
            c,
            hist: vec![0.0; (Self::K_TAPS - 1) * 2],
            phase: 0,
        }
    }

    fn process(&mut self, x: &mut [f32], frames: usize) -> usize {
        self.hist.extend_from_slice(&x[..frames * 2]);
        let have = self.hist.len() / 2;
        let mut out = 0usize;
        let mut at = self.phase;
        while at + Self::K_TAPS <= have {
            let mut l = 0.0_f32;
            let mut r = 0.0_f32;
            let base = at * 2;
            for k in 0..Self::K_TAPS {
                let ck = self.c[k];
                l += self.hist[base + 2 * k] * ck;
                r += self.hist[base + 2 * k + 1] * ck;
            }
            x[out * 2] = l;
            x[out * 2 + 1] = r;
            at += 2;
            out += 1;
        }
        let drop_frames = at.min(have);
        self.hist.drain(..drop_frames * 2);
        self.phase = at.saturating_sub(have);
        out
    }
}

/// Folds channels to stereo and halves high sample rates down, then feeds the sink.
/// Shared by Symphonia and Kotlin's `MediaCodec` streaming fallback.
pub struct Pipeline {
    channels: usize,
    ready: bool,
    halvers: Vec<Halver>,
    buf: Vec<f32>,
}

impl Default for Pipeline {
    fn default() -> Self {
        Self::new()
    }
}

impl Pipeline {
    pub fn new() -> Self {
        Self {
            channels: 2,
            ready: false,
            halvers: Vec::new(),
            buf: Vec::new(),
        }
    }

    #[inline]
    pub fn ready(&self) -> bool {
        self.ready
    }

    pub fn format(
        &mut self,
        sample_rate: i32,
        channels: usize,
        mut frames: i64,
        sink: &mut dyn DecodeSink,
    ) -> bool {
        if sample_rate < 4000 || channels < 1 {
            return false;
        }
        self.channels = channels;
        let mut rate = sample_rate;
        self.halvers.clear();
        while rate > 50_000 {
            self.halvers.push(Halver::new());
            rate /= 2;
            frames /= 2;
        }
        self.ready = true;
        sink.on_format(rate, frames)
    }

    pub fn audio(&mut self, input: &[f32], mut frames: usize, sink: &mut dyn DecodeSink) -> bool {
        if frames == 0 {
            return true;
        }
        let needed = frames * 2;
        if self.buf.len() < needed {
            self.buf.resize(needed, 0.0);
        }
        match self.channels {
            1 => {
                for i in 0..frames {
                    self.buf[2 * i] = input[i];
                    self.buf[2 * i + 1] = input[i];
                }
            }
            2 => {
                self.buf[..needed].copy_from_slice(&input[..needed]);
            }
            4 => {
                for i in 0..frames {
                    let f = &input[i * 4..i * 4 + 4];
                    self.buf[2 * i] = (f[0] + 0.707 * f[2]) * 0.6;
                    self.buf[2 * i + 1] = (f[1] + 0.707 * f[3]) * 0.6;
                }
            }
            ch => {
                for i in 0..frames {
                    let f = &input[i * ch..(i + 1) * ch];
                    let mut l = f[0] + if ch >= 3 { 0.707 * f[2] } else { 0.0 };
                    let mut r = f[1] + if ch >= 3 { 0.707 * f[2] } else { 0.0 };
                    if ch >= 6 {
                        l += 0.707 * f[4];
                        r += 0.707 * f[5];
                    }
                    if ch >= 8 {
                        l += 0.5 * f[6];
                        r += 0.5 * f[7];
                    }
                    self.buf[2 * i] = l * 0.55;
                    self.buf[2 * i + 1] = r * 0.55;
                }
            }
        }
        for h in &mut self.halvers {
            frames = h.process(&mut self.buf, frames);
        }
        frames == 0 || sink.on_audio(&self.buf[..frames * 2], frames)
    }
}

fn sniff_extension(source: &mut dyn MediaSource) -> Option<&'static str> {
    let mut h = [0u8; 12];
    let _ = source.read(&mut h);
    let mut audio_at = 0u64;
    if &h[..3] == b"ID3" {
        audio_at = 10
            + (((h[6] & 0x7f) as u64) << 21
                | ((h[7] & 0x7f) as u64) << 14
                | ((h[8] & 0x7f) as u64) << 7
                | (h[9] & 0x7f) as u64)
            + if (h[5] & 0x10) != 0 { 10 } else { 0 };
        let limit = source.byte_len().unwrap_or(audio_at);
        let _ = source.seek(SeekFrom::Start(audio_at.min(limit)));
        let mut g = [0u8; 12];
        let _ = source.read(&mut g);
        h = g;
    }
    let _ = source.seek(SeekFrom::Start(0));

    let sync = h[0] == 0xFF && (h[1] & 0xE0) == 0xE0;
    let adts = sync && (h[1] & 0x06) == 0;
    if &h[..4] == b"fLaC" {
        Some("flac")
    } else if &h[..4] == b"RIFF" || &h[..4] == b"RF64" {
        Some("wav")
    } else if (sync && !adts) || (audio_at > 0 && !adts) {
        Some("mp3")
    } else {
        None
    }
}

/// Decodes MP3, FLAC or WAV via pure-Rust Symphonia.
/// Returns `(handled, ok)`: when `!handled`, callers can fall back to Android `MediaCodec`.
pub fn decode_source(
    mut source: Box<dyn MediaSource>,
    sink: &mut dyn DecodeSink,
    cancel: &AtomicBool,
    error: &mut String,
) -> (bool, bool) {
    let Some(ext) = sniff_extension(source.as_mut()) else {
        return (false, false);
    };
    let mss = MediaSourceStream::new(source, Default::default());
    let mut hint = Hint::new();
    hint.with_extension(ext);
    let probed = match symphonia::default::get_probe().format(
        &hint,
        mss,
        &FormatOptions {
            enable_gapless: true,
            ..Default::default()
        },
        &MetadataOptions::default(),
    ) {
        Ok(pr) => pr,
        Err(_) => return (false, false),
    };
    let mut format = probed.format;
    let Some(track) = format
        .tracks()
        .iter()
        .find(|t| t.codec_params.codec != CODEC_TYPE_NULL)
    else {
        return (false, false);
    };
    let track_id = track.id;
    let codec_params = track.codec_params.clone();
    let Ok(mut decoder) =
        symphonia::default::get_codecs().make(&codec_params, &DecoderOptions::default())
    else {
        return (false, false);
    };

    let est_frames = codec_params.n_frames.unwrap_or(0) as i64;
    let mut pipeline = Pipeline::new();
    let mut sample_buf: Option<SampleBuffer<f32>> = None;
    let mut ok = true;

    while ok && !cancel.load(Ordering::Relaxed) {
        let packet = match format.next_packet() {
            Ok(pkt) => pkt,
            Err(SymphoniaError::IoError(ref e))
                if e.kind() == std::io::ErrorKind::UnexpectedEof =>
            {
                break;
            }
            Err(SymphoniaError::ResetRequired) => break,
            Err(_) => {
                if pipeline.ready() {
                    break;
                } else {
                    return (false, false);
                }
            }
        };
        if packet.track_id() != track_id {
            continue;
        }
        let decoded = match decoder.decode(&packet) {
            Ok(d) => d,
            Err(SymphoniaError::DecodeError(_)) => continue,
            Err(_) => break,
        };
        let spec = *decoded.spec();
        let ch = spec.channels.count();
        let sr = spec.rate as i32;
        if !pipeline.ready() && !pipeline.format(sr, ch, est_frames, sink) {
            ok = false;
            break;
        }
        let frames = decoded.frames();
        if frames == 0 {
            continue;
        }
        let capacity = decoded.capacity() as u64;
        let sb = match sample_buf {
            Some(ref mut s) if s.capacity() >= frames * ch => s,
            _ => {
                sample_buf = Some(SampleBuffer::<f32>::new(capacity, spec));
                sample_buf.as_mut().unwrap()
            }
        };
        sb.copy_interleaved_ref(decoded);
        ok = pipeline.audio(sb.samples(), frames, sink);
    }

    let success = ok && pipeline.ready() && !cancel.load(Ordering::Relaxed);
    if !success && error.is_empty() {
        *error = if cancel.load(Ordering::Relaxed) {
            "cancelled".to_string()
        } else {
            "unsupported".to_string()
        };
    }
    (pipeline.ready(), success)
}

/// Decodes a host `File` (used by unit/engine tests).
pub fn decode_file(
    file: File,
    sink: &mut dyn DecodeSink,
    cancel: &AtomicBool,
    error: &mut String,
) -> bool {
    decode_source(Box::new(file), sink, cancel, error).1
}
