#![forbid(unsafe_code)]

use std::fs::File;
use std::path::PathBuf;
use std::sync::atomic::AtomicBool;
use std::sync::Arc;
use std::thread;

use rille::analysis::{Analysis, Analyzer};
use rille::decode::{decode_file, DecodeSink};
use rille::dsp::common::{
    monotonic_ns, sync_monotonic_ns, wrap_centered, StereoBlock, Xorshift, K_BLOCK, PI_D,
};
use rille::dsp::fft::RealFft;
use rille::engine::beat_grid::{Anchor, BeatGrid};
use rille::engine::deck::{JogEvent, OnsetList};
use rille::engine::engine::{Engine, Op, PhonesMode};
use rille::engine::fx::FxType;
use rille::engine::loader::{to_int16, LoadRequest, Loader};
use rille::engine::pcm_buffer::PcmBuffer;
use rille::engine::piano::PianoSound;
use rille::engine::recorder::Recorder;

struct Song {
    sr: i32,
    x: Vec<f32>,
}

fn house(bpm: f64, seconds: f64, offset: f64, sr: i32, root: i32, breakdown: bool) -> Song {
    let n = (seconds * sr as f64) as usize;
    let mut x = vec![0.0_f32; n * 2];
    let beat = 60.0 / bpm;
    let mut rng = Xorshift::default();
    const PROG: [[i32; 3]; 4] = [[0, 3, 7], [5, 8, 12], [7, 10, 14], [0, 3, 7]];
    let mut lp = 0.0_f32;
    for i in 0..n {
        let t = i as f64 / sr as f64 - offset;
        if t < 0.0 {
            continue;
        }
        let b = t / beat;
        let bi = b as i32;
        let in_b = (b - bi as f64) * beat;
        let bar = bi / 4;
        let quiet = breakdown && (bar % 32) >= 16 && (bar % 32) < 24;
        let mut v = 0.0_f64;
        if !quiet {
            v += 0.75
                * (2.0 * PI_D * (48.0 * in_b + 190.0 / 38.0 * (1.0 - (-in_b * 38.0).exp()))).sin()
                * (-in_b * 7.5).exp();
            v += 0.25 * rng.bipolar() as f64 * (-in_b * 900.0).exp();
        }
        if (bi & 1) == 1 {
            v += 0.28 * rng.bipolar() as f64 * (-in_b * 28.0).exp();
        }
        let half = in_b - beat * 0.5;
        if half > 0.0 {
            let noise = rng.bipolar();
            let hp = noise - lp;
            lp = noise;
            v += 0.13 * hp as f64 * (-half * 45.0).exp();
            if !quiet {
                let note_hz =
                    440.0 * ((root + PROG[(bar % 4) as usize][0] - 36 - 9) as f64 / 12.0).exp2();
                v += 0.30 * (2.0 * PI_D * note_hz * t).sin() * (-half * 9.0).exp();
            }
        }
        for k in 0..3 {
            let hz = 440.0 * ((root + PROG[(bar % 4) as usize][k] - 9) as f64 / 12.0).exp2();
            v += 0.055 * (2.0 * PI_D * hz * t).sin() + 0.02 * (4.0 * PI_D * hz * t).sin();
        }
        let sv = (v * 0.8) as f32;
        x[2 * i] = sv;
        x[2 * i + 1] = sv;
    }
    Song { sr, x }
}

fn clicks(bpm: f64, seconds: f64, sr: i32, channel: usize) -> Song {
    let n = (seconds * sr as f64) as usize;
    let mut x = vec![0.0_f32; n * 2];
    let fpb = 60.0 / bpm * sr as f64;
    let mut b = 0i32;
    loop {
        let at = (b as f64 * fpb).round() as usize;
        if at + 600 >= n {
            break;
        }
        let mut r = Xorshift::default();
        for i in 0..500 {
            x[(at + i) * 2 + channel] = 0.8 * r.bipolar() * (-(i as f32) / 90.0).exp();
        }
        b += 1;
    }
    Song { sr, x }
}

fn to_pcm(s: &Song) -> Arc<PcmBuffer> {
    let frames = s.x.len() / 2;
    let p = PcmBuffer::create(frames as i64 + 64, s.sr, "", false).expect("pcm buffer");
    let mut c = vec![0_i16; s.x.len()];
    to_int16(&s.x, &mut c);
    p.append(&c, frames);
    p.finish();
    p
}

fn analyse_song(s: &Song) -> Arc<Analysis> {
    let frames = s.x.len() / 2;
    let mut a = Analyzer::new(s.sr, frames as i64, 0.0, 0.0);
    let mut i = 0usize;
    while i < frames {
        let take = 4096.min(frames - i);
        a.feed(&s.x[i * 2..(i + take) * 2], take);
        i += take;
    }
    a.finish(None).expect("analysis")
}

fn beat_onsets(bpm: f64, seconds: f64, sr: i32) -> Arc<OnsetList> {
    let mut o = Vec::new();
    let mut t = 0.0;
    while t < seconds {
        o.push((t * sr as f64).round() as i32);
        t += 60.0 / bpm;
    }
    Arc::new(o)
}

fn attacks(out: &[f32], ch: usize, thr: f32, gap: i32) -> Vec<i32> {
    let mut at = Vec::new();
    let mut last = -gap;
    let frames = out.len() / 2;
    for i in 0..frames {
        if out[i * 2 + ch].abs() > thr && (i as i32) - last > gap {
            at.push(i as i32);
            last = i as i32;
        }
    }
    at
}

fn run(e: &Engine, seconds: f64, sr: i32) -> Vec<f32> {
    let callback = 192usize;
    let n = (seconds * sr as f64) as usize;
    let mut out = vec![0.0_f32; n * 2];
    let mut i = 0usize;
    while i < n {
        let take = callback.min(n - i);
        e.render(&mut out[i * 2..(i + take) * 2], take, 2);
        i += take;
    }
    out
}

fn render_note(sound: i32, midi: i32, held: f64, seconds: f64, sr: i32, vel: f64) -> Vec<f32> {
    let e = Engine::new();
    e.set_sample_rate(sr);
    e.set_piano_sound(sound);
    e.command(Op::KeyDown, midi, vel, 0.0, 0);
    let mut out = run(&e, held, sr);
    e.command(Op::KeyUp, midi, 0.0, 0.0, 0);
    out.extend(run(&e, seconds - held, sr));
    out
}

#[test]
fn transparency() {
    let sr = 48_000;
    let e = Engine::new();
    e.set_sample_rate(sr);
    let pcm = to_pcm(&house(128.0, 20.0, 0.0, sr, 9, true));
    e.load_track(0, Some(Arc::clone(&pcm)), None, None, 0.0, 0);
    run(&e, 0.01, sr);
    e.deck_play_solo(0);
    let mut b = StereoBlock::default();
    let mut worst = 0.0_f64;
    let view = pcm.view();
    for blk in 0..4000 {
        let at = e.deck_position(0) as i64;
        e.render_deck_block(0, K_BLOCK, &mut b);
        if blk < 4 {
            continue;
        }
        for i in 0..K_BLOCK {
            let expected = view.sample_at(at + i as i64, 0) as f64 / 32_768.0;
            worst = worst.max((b.l[i] as f64 - expected).abs());
        }
    }
    assert!(worst < 2e-4, "bit-transparent failed: worst={worst:.6}");
}

#[test]
fn analysis() {
    let cases = [
        (124.0, 0.37, 44_100, 9),
        (127.63, 1.201, 48_000, 2),
        (90.5, 0.05, 44_100, 5),
        (140.0, 0.8, 44_100, 0),
        (133.333, 0.1, 48_000, 7),
    ];
    for (bpm, offset, sr, root) in cases {
        let s = house(bpm, 150.0, offset, sr, root, true);
        let a = analyse_song(&s);
        let fpb = 60.0 / bpm * sr as f64;
        let first_frame = a.anchors.first().map_or(0.0, |k| k.frame);
        let err = wrap_centered(first_frame / fpb - offset * sr as f64 / fpb, 1.0) * 60_000.0 / bpm;
        assert!(
            (a.bpm - bpm).abs() < 0.02 && a.steady,
            "tempo {bpm} -> {}",
            a.bpm
        );
        assert!(err.abs() < 3.0, "beat position {bpm}: {err:+.2} ms");
        let bar_err = wrap_centered((first_frame / fpb - offset * sr as f64 / fpb) / 4.0, 1.0).abs() * 4.0;
        assert!(bar_err < 0.1, "downbeat {bpm}: {bar_err:.2} beats off");
        assert_eq!(a.key, 12 + (root % 12), "key mismatch at {bpm} BPM");
        assert!(!a.sections.is_empty() && !a.onsets.is_empty());
    }
}

#[test]
fn grid() {
    let mut start_low = 1e9_f64;
    let mut start_high = -1e9_f64;
    let mut drift = 0.0_f64;
    let mut n = 0usize;
    for sr in [44_100, 48_000] {
        for k in 0..14 {
            let bpm = match k {
                12 => 120.02,
                13 => 97.98,
                _ => 86.0 + 7.313 * k as f64 + if k % 3 == 0 { 0.0 } else { 0.271 * k as f64 },
            };
            let offset = 0.05 + 0.1237 * k as f64;
            let seconds = if k % 4 == 1 || k > 11 { 200.0 } else { 60.0 };
            let a = analyse_song(&house(bpm, seconds, offset, sr, k, true));
            if a.anchors.is_empty() {
                continue;
            }
            let fpb = 60.0 / bpm
                * sr as f64
                * (a.anchors[0].frames_per_beat * bpm / 60.0 / sr as f64)
                    .log2()
                    .round()
                    .exp2();
            let err = wrap_centered((a.anchors[0].frame - offset * sr as f64) / fpb, 1.0)
                * 60_000.0
                / bpm;
            let slip = (a.anchors[0].frames_per_beat - fpb) / fpb * seconds * 1000.0;
            start_low = start_low.min(err);
            start_high = start_high.max(err);
            drift = drift.max(slip.abs());
            n += 1;
        }
    }
    assert!(
        n == 28 && start_low > -0.6 && start_high < 0.6 && drift < 0.7,
        "grid n={n} start=[{start_low:+.2}, {start_high:+.2}] ms drift={drift:.2} ms"
    );
}

#[test]
fn piano() {
    let sr = 48_000;
    let mut cents = 0.0_f64;
    let mut step = 0.0_f64;
    let mut peak = 0.0_f64;
    let mut tail = 0.0_f64;
    for sound in 0..(PianoSound::Count as i32) {
        for midi in [33, 48, 60, 69, 84, 96] {
            let x = render_note(sound, midi, 1.0, 3.0, sr, 0.8);
            let hz = 440.0 * ((midi - 69) as f64 / 12.0).exp2();
            let span = ((0.3 * hz).round() / hz * sr as f64) as usize;
            let mut off = 0.0_f64;
            for ch in 0..2 {
                let mut phase = [0.0_f64; 2];
                for part in 0..2 {
                    let mut re = 0.0_f64;
                    let mut im = 0.0_f64;
                    for i in 0..span {
                        let at = i + (sr as usize) / 10 + part * span;
                        let t = at as f64 / sr as f64;
                        let v = x[at * 2 + ch] as f64
                            * (0.5 - 0.5 * (2.0 * PI_D * i as f64 / span as f64).cos());
                        re += v * (2.0 * PI_D * hz * t).cos();
                        im += v * (2.0 * PI_D * hz * t).sin();
                    }
                    phase[part] = (-im).atan2(re) / (2.0 * PI_D);
                }
                off += wrap_centered(phase[1] - phase[0], 1.0) / (span as f64 / sr as f64) / hz / 2.0;
            }
            cents = cents.max((1200.0 * (1.0 + off).log2()).abs());
            for &v in &x {
                peak = peak.max((v as f64).abs());
            }
            if midi <= 88 {
                let start = x.len() - (sr as usize) / 5;
                for &v in &x[start..] {
                    tail = tail.max((v as f64).abs());
                }
            }
            let mut before = 1e-9_f64;
            let mut after = 0.0_f64;
            for i in (sr as usize * 9 / 10)..(sr as usize) {
                before = before.max((x[i * 2] - x[i * 2 - 2]).abs() as f64);
            }
            for i in (sr as usize)..(sr as usize * 11 / 10) {
                after = after.max((x[i * 2] - x[i * 2 - 2]).abs() as f64);
            }
            step = step.max(after / before);
        }
    }
    assert!(cents < 1.5, "piano cents={cents:.2}");
    assert!(
        step < 1.3 && tail < 1e-4 && peak > 0.05 && peak < 0.9,
        "piano step={step:.2} tail={tail:.6} peak={peak:.2}"
    );

    let e = Engine::new();
    e.set_sample_rate(sr);
    e.set_piano_sustain(true);
    let mut loudest = 0.0_f64;
    for round in 0..12 {
        for k in 0..10 {
            e.command(Op::KeyDown, 36 + (round * 5 + k * 5) % 52, 1.0, 0.0, 0);
        }
        for v in run(&e, 0.5, sr) {
            loudest = loudest.max((v as f64).abs());
        }
    }
    assert!(loudest <= 1.0 && loudest > 0.2, "piano loudest={loudest:.2}");
}

#[test]
fn sync() {
    let sr = 48_000;
    for (ba, bb) in [(124.0, 131.5), (128.0, 125.37), (174.0, 87.4)] {
        let e = Engine::new();
        e.set_sample_rate(sr);
        let a = clicks(ba, 90.0, 44_100, 0);
        let b = clicks(bb, 90.0, 48_000, 1);
        e.load_track(
            0,
            Some(to_pcm(&a)),
            Some(Arc::new(BeatGrid::new(vec![Anchor {
                frame: 0.0,
                beat: 0.0,
                frames_per_beat: 60.0 / ba * 44_100.0,
            }]))),
            Some(beat_onsets(ba, 90.0, 44_100)),
            0.0,
            0,
        );
        e.load_track(
            1,
            Some(to_pcm(&b)),
            Some(Arc::new(BeatGrid::new(vec![Anchor {
                frame: 0.0,
                beat: 0.0,
                frames_per_beat: 60.0 / bb * 48_000.0,
            }]))),
            Some(beat_onsets(bb, 90.0, 48_000)),
            0.0,
            0,
        );
        e.deck_params[0].set_tempo(0.031);
        e.command(Op::Play, 0, 0.0, 0.0, 0);
        run(&e, 3.21, sr);
        e.command(Op::Sync, 1, 0.0, 0.0, 1);
        e.command(Op::Play, 1, 0.0, 0.0, 0);
        run(&e, 0.5, sr);
        let out = run(&e, 25.0, sr);
        e.deck_params[0].set_tempo(-0.05);
        let moved = run(&e, 15.0, sr);

        let mut worst = 0.0_f64;
        let mut count = 0usize;
        let mut doubles = 0usize;
        for o in [&out, &moved] {
            for ch in 0..2 {
                let fine = attacks(o, ch, 0.05, sr / 40);
                for i in 1..fine.len() {
                    if fine[i] - fine[i - 1] < sr / 5 {
                        doubles += 1;
                    }
                }
            }
            let l = attacks(o, 0, 0.05, sr / 8);
            let r = attacks(o, 1, 0.05, sr / 8);
            let (few, many) = if l.len() < r.len() { (&l, &r) } else { (&r, &l) };
            for &x in few {
                let mut best = 1_i32 << 30;
                for &y in many {
                    if (y - x).abs() < best.abs() {
                        best = y - x;
                    }
                }
                worst = worst.max((best as f64 * 1000.0 / sr as f64).abs());
                count += 1;
            }
        }
        assert!(
            count > 40 && worst < 0.15 && doubles == 0,
            "sync {ba}/{bb}: worst={worst:.3} ms count={count} doubles={doubles}"
        );
    }
}

#[test]
fn bars() {
    let sr = 48_000;
    for (ba, bb) in [(124.0, 128.0), (174.0, 87.0), (87.0, 174.0)] {
        let mut worst = 0.0_f64;
        let mut moved = 0.0_f64;
        let mut near = true;
        for k in 0..9 {
            let e = Engine::new();
            e.set_sample_rate(sr);
            let a = clicks(ba, 30.0, sr, 0);
            let b = clicks(bb, 30.0, sr, 1);
            let fa = 60.0 / ba * sr as f64;
            let fb = 60.0 / bb * sr as f64;
            let pcm_a = to_pcm(&a);
            let pcm_b = to_pcm(&b);
            let ga = Arc::new(BeatGrid::new(vec![Anchor {
                frame: 0.0,
                beat: 0.0,
                frames_per_beat: fa,
            }]));
            let gb = Arc::new(BeatGrid::new(vec![Anchor {
                frame: 0.0,
                beat: 0.0,
                frames_per_beat: fb,
            }]));
            e.load_track(0, Some(Arc::clone(&pcm_a)), Some(Arc::clone(&ga)), None, 0.0, 0);
            e.load_track(1, Some(Arc::clone(&pcm_b)), Some(Arc::clone(&gb)), None, fb * 16.0, 0);
            e.command(Op::Sync, 1, 0.0, 0.0, 1);
            e.command(Op::Play, 0, 0.0, 0.0, 0);
            run(&e, 1.0 + k as f64 * 0.23, sr);
            e.command(Op::Play, 1, 0.0, 0.0, 0);
            run(&e, 0.01, sr);
            moved = moved.max((e.deck_position(1) / fb - 16.0).abs());
            run(&e, 4.0, sr);
            let la = e.deck_position(0) / fa;
            let lb = e.deck_position(1) / fb;
            let mul = e.deck_sync_multiplier(1);
            worst = worst.max(wrap_centered(la * mul - lb, 4.0 * mul.min(1.0)).abs() * 60_000.0 / bb);

            let h = Engine::new();
            h.set_sample_rate(sr);
            h.load_track(0, Some(pcm_a), Some(ga), None, 0.0, 0);
            h.load_track(1, Some(pcm_b), Some(gb), None, fb * 16.0, 0);
            h.command(Op::Sync, 1, 0.0, 0.0, 1);
            h.command(Op::Play, 0, 0.0, 0.0, 0);
            run(&h, 1.0 + k as f64 * 0.23, sr);
            h.command(Op::Play, 1, 0.0, 0.0, 1);
            run(&h, 0.004, sr);
            near = near && (h.deck_position(1) / fb - 16.0).abs() < 0.52;
        }
        assert!(worst < 1.0 && moved <= 2.05, "bars {ba}/{bb}: worst={worst:.3} moved={moved:.2}");
        assert!(near, "hot cue moved at {ba}/{bb}");
    }
}

#[test]
fn late() {
    let sr = 48_000;
    let mut worst = 0.0_f64;
    let mut tempo = 0.0_f64;
    let mut moved = 0.0_f64;
    let mut leads = 0;
    for k in 0..8 {
        let e = Engine::new();
        e.set_sample_rate(sr);
        let a = clicks(126.0, 40.0, sr, 0);
        let b = clicks(139.0, 40.0, sr, 1);
        let fa = 60.0 / 126.0 * sr as f64;
        let fb = 60.0 / 139.0 * sr as f64;
        e.load_track(0, Some(to_pcm(&a)), None, None, 0.0, 0);
        e.load_track(
            1,
            Some(to_pcm(&b)),
            Some(Arc::new(BeatGrid::new(vec![Anchor {
                frame: 0.0,
                beat: 0.0,
                frames_per_beat: fb,
            }]))),
            None,
            0.0,
            0,
        );
        e.command(Op::Sync, 0, 0.0, 0.0, 1);
        e.command(Op::Sync, 1, 0.0, 0.0, 1);
        e.command(Op::Play, 0, 0.0, 0.0, 0);
        run(&e, 1.1 + k as f64 * 0.071, sr);
        e.command(Op::Play, 1, 0.0, 0.0, 0);
        run(&e, 1.0, sr);
        let before = e.deck_position(0);
        e.set_grid(
            0,
            Some(Arc::new(BeatGrid::new(vec![Anchor {
                frame: 0.0,
                beat: 0.0,
                frames_per_beat: fa,
            }]))),
        );
        run(&e, 0.1, sr);
        moved = moved.max((e.deck_position(0) - before - 0.1 * sr as f64).abs() * 1000.0 / sr as f64);
        run(&e, 0.4, sr);
        worst = worst.max(
            wrap_centered(e.deck_position(0) / fa - e.deck_position(1) / fb, 1.0).abs()
                * 60_000.0
                / 126.0,
        );
        tempo = tempo.max((e.deck_cruise_rate(1) - 126.0 / 139.0).abs());
        if e.deck_cruise_rate(0) == 1.0 {
            leads += 1;
        }
    }
    assert!(
        worst < 1.0 && moved < 1.0 && tempo < 1e-6 && leads == 8,
        "late worst={worst:.3} moved={moved:.2} tempo={tempo} leads={leads}"
    );

    let e = Engine::new();
    e.set_sample_rate(sr);
    let a = clicks(124.0, 40.0, sr, 0);
    let b = clicks(128.0, 40.0, sr, 1);
    let fa = 60.0 / 124.0 * sr as f64;
    let fb = 60.0 / 128.0 * sr as f64;
    e.load_track(
        0,
        Some(to_pcm(&a)),
        Some(Arc::new(BeatGrid::new(vec![Anchor {
            frame: 0.0,
            beat: 0.0,
            frames_per_beat: fa,
        }]))),
        None,
        0.0,
        0,
    );
    e.load_track(
        1,
        Some(to_pcm(&b)),
        Some(Arc::new(BeatGrid::new(vec![Anchor {
            frame: 0.0,
            beat: 0.0,
            frames_per_beat: fb,
        }]))),
        None,
        0.0,
        0,
    );
    e.command(Op::Sync, 0, 0.0, 0.0, 1);
    e.command(Op::Sync, 1, 0.0, 0.0, 1);
    e.command(Op::Play, 0, 0.0, 0.0, 0);
    run(&e, 0.5, sr);
    e.command(Op::Play, 1, 0.0, 0.0, 0);
    run(&e, 1.0, sr);
    e.deck_params[1].set_bend(0.04);
    run(&e, 1.0, sr);
    e.deck_params[1].set_bend(0.0);
    run(&e, 1.0, sr);
    let apart = || wrap_centered(e.deck_position(1) / fb - e.deck_position(0) / fa, 1.0) * 60_000.0 / 124.0;
    let was = apart();
    e.pinned_leader.store(1, std::sync::atomic::Ordering::Relaxed);
    run(&e, 0.02, sr);
    let soon = apart();
    run(&e, 5.0, sr);
    let later = apart();
    assert!(
        (was - 40.0).abs() < 3.0 && (soon - was).abs() < 0.5 && (later - was).abs() < 0.5,
        "correction failed: was={was:.2} soon={soon:.2} later={later:.2}"
    );
}

#[test]
fn loops() {
    let sr = 48_000;
    let e = Engine::new();
    e.set_sample_rate(sr);
    let a = clicks(125.0, 40.0, sr, 0);
    e.load_track(
        0,
        Some(to_pcm(&a)),
        Some(Arc::new(BeatGrid::new(vec![Anchor {
            frame: 0.0,
            beat: 0.0,
            frames_per_beat: 23_040.0,
        }]))),
        Some(beat_onsets(125.0, 40.0, sr)),
        0.0,
        0,
    );
    e.command(Op::Play, 0, 0.0, 0.0, 0);
    run(&e, 2.0, sr);
    e.command(Op::AutoLoop, 0, 1.0, 0.0, 0);
    let out = run(&e, 60.0, sr);
    let at = attacks(&out, 0, 0.1, sr / 10);
    let mut worst = 0_i32;
    for i in 1..at.len() {
        worst = worst.max((at[i] - at[i - 1] - 23_040).abs());
    }
    assert!(at.len() > 120 && worst <= 1, "one-beat loop: len={} worst={worst}", at.len());

    for tempo in [-0.06_f32, 0.08] {
        e.deck_params[0].set_tempo(tempo);
        run(&e, 1.0, sr);
        let slow = attacks(&run(&e, 30.0, sr), 0, 0.1, sr / 40);
        let mut off = 0.0_f64;
        for i in 1..slow.len() {
            off = off.max(((slow[i] - slow[i - 1]) as f64 - 23_040.0 / (1.0 + tempo as f64)).abs());
        }
        assert!(
            slow.len() > 55 && off < sr as f64 * 0.0012,
            "loop keylock {tempo}: len={} off={:.2} ms",
            slow.len(),
            off * 1000.0 / sr as f64
        );
    }
}

#[test]
fn keylock() {
    let sr = 48_000;
    let notes = [110.0_f64, 220.0, 277.18, 329.63];
    let n_s = sr as usize * 40;
    let mut x = vec![0.0_f32; n_s * 2];
    for i in 0..n_s {
        let mut v = 0.0_f64;
        for &hz in &notes {
            v += 0.12 * (2.0 * PI_D * hz * i as f64 / sr as f64).sin();
        }
        x[2 * i] = v as f32;
        x[2 * i + 1] = v as f32;
    }
    let pcm = to_pcm(&Song { sr, x });

    for (tempo, hits) in [
        (0.06_f32, false),
        (-0.08, false),
        (0.16, false),
        (0.06, true),
        (-0.08, true),
    ] {
        let e = Engine::new();
        e.set_sample_rate(sr);
        e.load_track(
            0,
            Some(Arc::clone(&pcm)),
            None,
            if hits {
                Some(beat_onsets(248.0, 40.0, sr))
            } else {
                None
            },
            0.0,
            0,
        );
        e.deck_params[0].set_tempo(tempo);
        e.command(Op::Play, 0, 0.0, 0.0, 0);
        run(&e, 1.0, sr);
        let p0 = e.deck_position(0);
        let out = run(&e, 8.0, sr);
        let speed = (e.deck_position(0) - p0) / (8.0 * sr as f64);

        let fft_n = 1usize << 18;
        let mut fft = RealFft::new(fft_n);
        let mut buf = vec![0.0_f32; fft_n];
        let mut re = vec![0.0_f32; fft.bins()];
        let mut im = vec![0.0_f32; fft.bins()];
        for i in 0..fft_n {
            buf[i] = out[i * 2] * (0.5 - 0.5 * (2.0 * PI_D * i as f64 / fft_n as f64).cos()) as f32;
        }
        fft.forward(&buf, &mut re, &mut im);
        let mut cents = 0.0_f64;
        let mut tone = 0.0_f64;
        let mut all = 0.0_f64;
        for k in 200..40_000 {
            all += (re[k] * re[k] + im[k] * im[k]) as f64;
        }
        for &hz in &notes {
            let c = (hz * fft_n as f64 / sr as f64).round() as usize;
            let mut best = c;
            for k in (c - 60)..=(c + 60) {
                if re[k].hypot(im[k]) > re[best].hypot(im[best]) {
                    best = k;
                }
            }
            cents = cents.max((1200.0 * (best as f64 * sr as f64 / fft_n as f64 / hz).log2()).abs());
            for k in (best - 30)..=(best + 30) {
                tone += (re[k] * re[k] + im[k] * im[k]) as f64;
            }
        }
        let thd = 10.0 * ((all - tone) / all).max(1e-12).log10();
        assert!(
            (speed - 1.0 - tempo as f64).abs() < 1e-4
                && if hits { thd < -9.0 } else { cents < 4.0 && thd < -12.0 },
            "keylock {tempo} hits={hits}: speed={speed:.5} cents={cents:.1} thd={thd:.1}"
        );
    }
}

#[test]
fn limiter() {
    let sr = 48_000;
    let e = Engine::new();
    e.set_sample_rate(sr);
    let pcm = to_pcm(&house(128.0, 30.0, 0.0, sr, 9, false));
    for d in 0..4 {
        e.load_track(d, Some(Arc::clone(&pcm)), None, None, d as f64 * 1000.0, 0);
        e.strip_params[d].set_trim(4.0);
        e.command(Op::Play, d as i32, 0.0, 0.0, 0);
    }
    let out = run(&e, 10.0, sr);
    let pk = out.iter().fold(0.0_f32, |m, &v| m.max(v.abs()));
    assert!(pk <= 0.967 && pk > 0.8, "limiter peak={pk:.3}");
}

#[test]
fn scratch() {
    let sr = 48_000;
    let e = Engine::new();
    e.set_sample_rate(sr);
    e.load_track(0, Some(to_pcm(&house(120.0, 30.0, 0.0, sr, 9, true))), None, None, sr as f64 * 5.0, 0);
    run(&e, 0.01, sr);
    e.command(Op::PlatterDown, 0, 0.0, 0.0, 7);

    let t0 = monotonic_ns() as f64 * 1e-9;
    let mut sent = 0.0_f64;
    let mut off = Vec::new();
    let mut rendered = 0_i64;
    let mut buf = vec![0.0_f32; 192 * 2];
    let mut pk = 0.0_f32;
    loop {
        let t = monotonic_ns() as f64 * 1e-9 - t0;
        if t >= 1.5 {
            break;
        }
        if t - sent >= 1.0 / 120.0 {
            sent = t;
            e.deck_params[0].jog.push(JogEvent {
                time_ns: monotonic_ns(),
                frames: 6000.0 * (2.0 * PI_D * 3.0 * t).sin(),
                session: 7,
            });
        }
        while rendered < (t * sr as f64) as i64 {
            e.render(&mut buf, 192, 2);
            rendered += 192;
            for &v in &buf {
                pk = pk.max(v.abs());
            }
        }
        if t > 0.3 {
            let want = sr as f64 * 5.0 + 6000.0 * (2.0 * PI_D * 3.0 * (t - 0.016)).sin();
            off.push((e.deck_position(0) - want).abs() * 1000.0 / sr as f64);
        }
        let until = monotonic_ns() + 1_500_000;
        while monotonic_ns() < until {
            thread::yield_now();
        }
    }
    off.sort_by(|a, b| a.total_cmp(b));
    let usual = off[off.len() * 9 / 10];
    assert!(usual < 22.0 && pk > 0.02, "scratch usual={usual:.1} ms pk={pk:.2}");
}

#[test]
fn storage() {
    let a = analyse_song(&house(125.0, 60.0, 0.2, 44_100, 9, true));
    let path = std::env::temp_dir().join("rille_test.an");
    let path_str = path.to_string_lossy().to_string();
    assert!(a.save(&path_str));
    let b = Analysis::load(&path_str).expect("load analysis");
    let _ = std::fs::remove_file(&path);
    assert_eq!(b.bpm, a.bpm);
    assert_eq!(b.wave, a.wave);
    assert_eq!(b.onsets, a.onsets);
    assert_eq!(b.anchors.len(), a.anchors.len());
}

#[test]
fn edge() {
    let e = Engine::new();
    e.set_sample_rate(96_000);
    e.phones_mode
        .store(PhonesMode::SplitCueLeft as i32, std::sync::atomic::Ordering::Relaxed);
    e.set_fx_param(0, 0, FxType::Roll as i32 as f32);
    e.set_fx_param(0, 4, 0.0);
    e.set_fx_param(0, 5, (1u32 << 5) as f32);
    e.set_fx_param(0, 1, 1.0);
    let mut mono = vec![0.0_f32; 17];
    e.render(&mut mono, 17, 1);
    assert!(mono[0].is_finite() && mono[16].is_finite());
}

#[test]
fn speed() {
    let sr = 48_000;
    let e = Engine::new();
    e.set_sample_rate(sr);
    let s = house(126.0, 60.0, 0.0, 44_100, 9, true);
    let a = analyse_song(&s);
    let pcm = to_pcm(&s);
    for d in 0..4 {
        e.load_track(
            d,
            Some(Arc::clone(&pcm)),
            Some(Arc::new(BeatGrid::new(a.anchors.clone()))),
            Some(Arc::new(a.onsets.clone())),
            0.0,
            0,
        );
        e.deck_params[d].set_tempo(0.04);
        e.command(Op::Play, d as i32, 0.0, 0.0, 0);
        if d > 0 {
            e.command(Op::Sync, d as i32, 0.0, 0.0, 1);
        }
    }
    e.set_fx_param(0, 0, FxType::Reverb as i32 as f32);
    e.set_fx_param(0, 1, 1.0);
    e.set_fx_param(0, 5, 3.0);
    e.set_fx_param(1, 0, FxType::Echo as i32 as f32);
    e.set_fx_param(1, 1, 1.0);
    e.set_fx_param(1, 5, 12.0);
    let t0 = monotonic_ns();
    run(&e, 20.0, sr);
    let load = (monotonic_ns() - t0) as f64 / 1e9 / 20.0 * 100.0;
    assert!(load < 25.0, "4-deck mix too slow: {load:.1}% of one core");
}

#[test]
fn decode_assets() {
    struct Probe {
        rate: i32,
        frames: usize,
        peak: f32,
    }
    impl DecodeSink for Probe {
        fn on_format(&mut self, sample_rate: i32, _est: i64) -> bool {
            self.rate = sample_rate;
            true
        }
        fn on_audio(&mut self, stereo: &[f32], frames: usize) -> bool {
            self.frames += frames;
            for &s in &stereo[..frames * 2] {
                self.peak = self.peak.max(s.abs());
            }
            true
        }
    }
    let assets_root = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets");
    let mut checked = 0usize;
    for sub in ["demo", "kit"] {
        let dir = assets_root.join(sub);
        let Ok(entries) = std::fs::read_dir(&dir) else {
            continue;
        };
        for entry in entries.flatten() {
            let path = entry.path();
            let ext = path
                .extension()
                .and_then(|e| e.to_str())
                .unwrap_or("")
                .to_ascii_lowercase();
            if !matches!(ext.as_str(), "mp3" | "flac" | "wav") {
                continue;
            }
            let file = File::open(&path).expect("open asset");
            let mut probe = Probe {
                rate: 0,
                frames: 0,
                peak: 0.0,
            };
            let cancel = AtomicBool::new(false);
            let mut err = String::new();
            let ok = decode_file(file, &mut probe, &cancel, &mut err);
            assert!(
                ok && probe.rate > 0 && probe.frames > 0 && probe.peak > 0.01,
                "failed decoding {}: ok={ok} err={err} rate={} frames={} peak={}",
                path.display(),
                probe.rate,
                probe.frames,
                probe.peak
            );
            checked += 1;
        }
    }
    assert!(checked >= 20, "expected bundled audio assets, checked={checked}");
}

#[test]
fn dual_device_bus() {
    use std::sync::atomic::Ordering;
    let sr = 48_000;
    let e = Engine::new();
    e.set_sample_rate(sr);
    let pcm = to_pcm(&house(128.0, 4.0, 0.0, sr, 9, false));
    e.load_track(0, Some(pcm), None, None, 0.0, 0);
    e.strip_params[0].set_fader(0.0);
    e.strip_params[0].pfl.store(true, Ordering::Relaxed);
    e.phones_mode
        .store(PhonesMode::DualDevice as i32, Ordering::Relaxed);
    e.command(Op::Play, 0, 0.0, 0.0, 0);
    // Let the 5 ms fader smoother settle to 0.0 before measuring master bleed.
    run(&e, 0.06, sr);

    let mut quad = vec![0.0_f32; 192 * 4];
    let mut master_pk = 0.0_f32;
    let mut cue_pk = 0.0_f32;
    for _ in 0..8 {
        e.render(&mut quad, 192, 4);
        for i in 0..192 {
            master_pk = master_pk.max(quad[i * 4].abs()).max(quad[i * 4 + 1].abs());
            cue_pk = cue_pk.max(quad[i * 4 + 2].abs()).max(quad[i * 4 + 3].abs());
        }
    }
    assert!(
        master_pk < 1e-4 && cue_pk > 0.01,
        "dual_device_bus failed: master_pk={master_pk:.6} cue_pk={cue_pk:.6}"
    );

    let mut stereo = vec![0.0_f32; 192 * 2];
    e.render(&mut stereo, 192, 2);
    let stereo_pk = stereo.iter().fold(0.0_f32, |m, &v| m.max(v.abs()));
    assert!(stereo_pk < 1e-4, "expected silent stereo fallback, got {stereo_pk:.6}");
}

#[test]
fn stream_pipeline_and_cancel() {
    let sr = 48_000;
    let song = house(128.0, 20.0, 0.0, sr, 9, false);
    let total_frames = song.x.len() / 2;

    // Stream load -> feed -> finish -> analysis BPM ~128 and deck plays.
    let e = Arc::new(Engine::new());
    e.set_sample_rate(sr);
    let loader = Arc::new(Loader::new(Arc::clone(&e), String::new()));
    let mut sess = loader
        .start_load_stream(
            LoadRequest {
                deck: 0,
                ticket: 42,
                start_seconds: 0.0,
                known: None,
                bpm_low: 0.0,
                bpm_high: 0.0,
                ram_budget: 64 * 1024 * 1024,
            },
            sr,
            2,
            total_frames as i64,
        )
        .expect("start_load_stream");
    let mut i = 0usize;
    while i < total_frames {
        let take = 4096.min(total_frames - i);
        assert!(sess.feed(&song.x[i * 2..(i + take) * 2], take, None));
        i += take;
    }
    let (analysis, err) = sess.finish_load();
    let analysis = analysis.expect(&format!("finish_load failed: {err}"));
    assert!(
        (analysis.bpm - 128.0).abs() < 0.2,
        "stream load bpm={}",
        analysis.bpm
    );

    // Mid-stream cancellation returns (None, "cancelled").
    let mut cancel_sess = loader
        .start_load_stream(
            LoadRequest {
                deck: 0,
                ticket: 43,
                start_seconds: 0.0,
                known: None,
                bpm_low: 0.0,
                bpm_high: 0.0,
                ram_budget: 64 * 1024 * 1024,
            },
            sr,
            2,
            total_frames as i64,
        )
        .expect("start_load_stream cancel");
    assert!(cancel_sess.feed(&song.x[..4096 * 2], 4096, None));
    loader.cancel(0);
    assert!(!cancel_sess.feed(&song.x[4096 * 2..8192 * 2], 4096, None));
    let (cancelled, cerr) = cancel_sess.finish_load();
    assert!(cancelled.is_none() && cerr == "cancelled", "got cerr={cerr}");

    // Stream analyse -> finish.
    let mut a_sess = loader
        .start_analyse_stream(0.0, 0.0, sr, 2, total_frames as i64)
        .expect("start_analyse_stream");
    let never = AtomicBool::new(false);
    i = 0;
    while i < total_frames {
        let take = 4096.min(total_frames - i);
        assert!(a_sess.feed(&song.x[i * 2..(i + take) * 2], take, Some(&never)));
        i += take;
    }
    let a2 = a_sess.finish_analyse(&never).expect("finish_analyse");
    assert!((a2.bpm - 128.0).abs() < 0.2, "stream analyse bpm={}", a2.bpm);

    // Stream pad -> finish.
    let mut p_sess = loader
        .start_pad_stream(0, 10, sr, 2, 4096)
        .expect("start_pad_stream");
    assert!(p_sess.feed(&song.x[..4096 * 2], 4096, None));
    assert!(p_sess.finish_pad());
}

#[test]
fn recorder_ring_and_overflow() {
    let rec = Recorder::new();
    assert!(!rec.active());
    assert!(rec.start());
    assert!(rec.active());

    let chunk: Vec<f32> = (0..512).map(|i| (i as f32) / 512.0).collect();
    rec.push(&chunk, 256);
    assert_eq!(rec.frames(), 256);
    let mut out = vec![0.0_f32; 512];
    assert_eq!(rec.pull(&mut out), 512);
    assert_eq!(out, chunk);

    // Push past the 2^19 sample ring capacity without panicking.
    let big = vec![0.25_f32; 4096];
    for _ in 0..150 {
        rec.push(&big, 2048);
    }
    let mut drain = vec![0.0_f32; 8192];
    let mut total = 0usize;
    loop {
        let n = rec.pull(&mut drain);
        if n == 0 {
            break;
        }
        total += n;
    }
    assert!(total > 0 && total <= (1 << 19), "drained={total}");
    rec.stop();
    assert!(!rec.active());
}

#[test]
fn phones_routing_and_clock_sync() {
    use std::sync::atomic::Ordering;
    let sr = 48_000;
    let e = Engine::new();
    e.set_sample_rate(sr);
    e.load_track(0, Some(to_pcm(&house(128.0, 4.0, 0.0, sr, 9, false))), None, None, 0.0, 0);
    e.strip_params[0].set_fader(0.0);
    e.strip_params[0].pfl.store(true, Ordering::Relaxed);
    e.command(Op::Play, 0, 0.0, 0.0, 0);

    // SplitCueLeft: cue on ch 0, master (silent) on ch 1.
    e.phones_mode
        .store(PhonesMode::SplitCueLeft as i32, Ordering::Relaxed);
    run(&e, 0.06, sr);
    let mut stereo = vec![0.0_f32; 192 * 2];
    e.render(&mut stereo, 192, 2);
    let (mut l_pk, mut r_pk) = (0.0_f32, 0.0_f32);
    for i in 0..192 {
        l_pk = l_pk.max(stereo[i * 2].abs());
        r_pk = r_pk.max(stereo[i * 2 + 1].abs());
    }
    assert!(l_pk > 0.01 && r_pk < 1e-4, "SplitCueLeft l={l_pk} r={r_pk}");

    // SplitCueRight: cue on ch 1, master (silent) on ch 0.
    e.phones_mode
        .store(PhonesMode::SplitCueRight as i32, Ordering::Relaxed);
    e.render(&mut stereo, 192, 2);
    l_pk = 0.0;
    r_pk = 0.0;
    for i in 0..192 {
        l_pk = l_pk.max(stereo[i * 2].abs());
        r_pk = r_pk.max(stereo[i * 2 + 1].abs());
    }
    assert!(r_pk > 0.01 && l_pk < 1e-4, "SplitCueRight l={l_pk} r={r_pk}");

    // SecondPair: 4-ch output, master silent on 0-1, cue audible on 2-3.
    e.phones_mode
        .store(PhonesMode::SecondPair as i32, Ordering::Relaxed);
    let mut quad = vec![0.0_f32; 192 * 4];
    e.render(&mut quad, 192, 4);
    let m_pk = quad.chunks_exact(4).fold(0.0_f32, |m, c| m.max(c[0].abs()).max(c[1].abs()));
    let c_pk = quad.chunks_exact(4).fold(0.0_f32, |m, c| m.max(c[2].abs()).max(c[3].abs()));
    assert!(m_pk < 1e-4 && c_pk > 0.01, "SecondPair m={m_pk} c={c_pk}");

    // Clock sync offset shifts monotonic_ns() cleanly and restores within nanoseconds.
    let before = monotonic_ns();
    let target = before + 5_000_000;
    sync_monotonic_ns(target);
    let synced = monotonic_ns();
    sync_monotonic_ns(before + (synced - target));
    let delta = synced - before;
    assert!(
        delta >= 4_500_000 && delta < 50_000_000,
        "sync_monotonic_ns delta={delta} ns"
    );
}
