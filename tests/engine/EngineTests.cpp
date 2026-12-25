// Offline checks for the audio engine. Runs on a device or emulator:
//   rille_tests                 synthetic checks, exit code 0 when everything passes
//   rille_tests analyse FILE... prints what the analyser finds in real files
#include <fcntl.h>
#include <unistd.h>

#include <chrono>
#include <cstdio>
#include <ctime>
#include <string>

#include "engine/Loader.h"

using namespace rille;

namespace {

int failures = 0;

void check(bool ok, const char* name, const std::string& detail) {
    std::printf("%s  %-34s %s\n", ok ? "ok  " : "FAIL", name, detail.c_str());
    std::fflush(stdout);
    if (!ok) ++failures;
}

template <typename... A>
std::string fmt(const char* f, A... a) {
    char b[256];
    std::snprintf(b, sizeof(b), f, a...);
    return b;
}

double nowSec() { return static_cast<double>(monotonicNs()) * 1e-9; }

struct Song {
    int sr;
    std::vector<float> x;  // interleaved stereo
    double firstBeat;
};

// A plain house arrangement: kick on every beat, clap on two and four, off-beat hat and bass, a pad
// that changes chord every bar. `root` picks the minor key.
Song house(double bpm, double seconds, double offset, int sr, int root = 9, bool breakdown = true) {
    Song s{sr, std::vector<float>(static_cast<size_t>(seconds * sr) * 2), offset};
    const double beat = 60.0 / bpm;
    Xorshift rng;
    const int n = static_cast<int>(seconds * sr);
    static const int prog[4][3] = {{0, 3, 7}, {5, 8, 12}, {7, 10, 14}, {0, 3, 7}};
    std::vector<double> ph(8, 0.0);
    float lp = 0;
    for (int i = 0; i < n; ++i) {
        const double t = static_cast<double>(i) / sr - offset;
        if (t < 0) continue;
        const double b = t / beat;
        const int bi = static_cast<int>(b);
        const double in = (b - bi) * beat;
        const int bar = bi / 4;
        const bool quiet = breakdown && (bar % 32) >= 16 && (bar % 32) < 24;
        double v = 0;
        if (!quiet) {
            const double f = 48 + 190 * std::exp(-in * 38);
            v += 0.75 * std::sin(2 * kPiD * (48 * in + 190.0 / 38 * (1 - std::exp(-in * 38)))) * std::exp(-in * 7.5);
            (void)f;
            v += 0.25 * rng.bipolar() * std::exp(-in * 900);
        }
        if ((bi & 1) == 1) v += 0.28 * rng.bipolar() * std::exp(-in * 28);
        const double half = in - beat * 0.5;
        if (half > 0) {
            const float noise = rng.bipolar();
            const float hp = noise - lp;
            lp = noise;
            v += 0.13 * hp * std::exp(-half * 45);
            if (!quiet) v += 0.30 * std::sin(2 * kPiD * 440.0 * std::pow(2.0, (root + prog[bar % 4][0] - 36 - 9) / 12.0) * t) * std::exp(-half * 9);
        }
        for (int k = 0; k < 3; ++k) {
            const double hz = 440.0 * std::pow(2.0, (root + prog[bar % 4][k] - 9) / 12.0);
            v += 0.055 * std::sin(2 * kPiD * hz * t) + 0.02 * std::sin(4 * kPiD * hz * t);
        }
        s.x[2 * i] = s.x[2 * i + 1] = static_cast<float>(v * 0.8);
    }
    return s;
}

std::shared_ptr<PcmBuffer> toPcm(const Song& s) {
    const int frames = static_cast<int>(s.x.size() / 2);
    auto p = PcmBuffer::create(frames + 64, s.sr, "", false);
    std::vector<int16_t> c(s.x.size());
    toInt16(s.x.data(), c.data(), static_cast<int>(s.x.size()));
    p->append(c.data(), frames);
    p->finish();
    return p;
}

std::shared_ptr<const Analysis> analyseSong(const Song& s) {
    Analyzer a(s.sr, static_cast<int64_t>(s.x.size() / 2), 0, 0);
    const int frames = static_cast<int>(s.x.size() / 2);
    for (int i = 0; i < frames; i += 4096) a.feed(s.x.data() + i * 2, std::min(4096, frames - i));
    return a.finish();
}

// Short noise bursts on every beat, on one channel only.
Song clicks(double bpm, double seconds, int sr, int channel) {
    Song s{sr, std::vector<float>(static_cast<size_t>(seconds * sr) * 2), 0.0};
    const double fpb = 60.0 / bpm * sr;
    for (int b = 0;; ++b) {
        const int at = static_cast<int>(std::lround(b * fpb));
        if (at + 600 >= static_cast<int>(seconds * sr)) break;
        Xorshift r;
        for (int i = 0; i < 500; ++i) s.x[(at + i) * 2 + channel] = 0.8f * r.bipolar() * std::exp(-i / 90.0f);
    }
    return s;
}

std::shared_ptr<OnsetList> beatOnsets(double bpm, double seconds, int sr) {
    auto o = std::make_shared<OnsetList>();
    for (double t = 0; t < seconds; t += 60.0 / bpm) o->push_back(static_cast<int32_t>(std::lround(t * sr)));
    return o;
}

std::vector<int> attacks(const std::vector<float>& out, int ch, float thr, int gap) {
    std::vector<int> at;
    int last = -gap;
    for (size_t i = 0; i < out.size() / 2; ++i)
        if (std::fabs(out[i * 2 + ch]) > thr && static_cast<int>(i) - last > gap) {
            at.push_back(static_cast<int>(i));
            last = static_cast<int>(i);
        }
    return at;
}

std::vector<float> run(Engine& e, double seconds, int sr, int callback = 192) {
    const int n = static_cast<int>(seconds * sr);
    std::vector<float> out(static_cast<size_t>(n) * 2);
    for (int i = 0; i < n; i += callback) e.render(out.data() + i * 2, std::min(callback, n - i), 2);
    return out;
}

void testAnalysis() {
    struct Case {
        double bpm, offset;
        int sr, root;
    };
    for (const Case& c : {Case{124.0, 0.37, 44100, 9}, Case{127.63, 1.201, 48000, 2}, Case{90.5, 0.05, 44100, 5}, Case{140.0, 0.8, 44100, 0}, Case{133.333, 0.1, 48000, 7}}) {
        const Song s = house(c.bpm, 150, c.offset, c.sr, c.root);
        const auto a = analyseSong(s);
        const double fpb = 60.0 / c.bpm * c.sr;
        const double err = wrapCentered((a->anchors.empty() ? 0 : a->anchors[0].frame) / fpb - c.offset * c.sr / fpb) * 60000.0 / c.bpm;
        check(std::fabs(a->bpm - c.bpm) < 0.02 && a->steady, "tempo", fmt("%.3f -> %.3f", c.bpm, a->bpm));
        check(std::fabs(err) < 3.0, "beat position", fmt("%+.2f ms", err));
        const double barErr = a->anchors.empty() ? 9 : std::fabs(wrapCentered((a->anchors[0].frame / fpb - c.offset * c.sr / fpb) / 4) * 4);
        check(barErr < 0.1, "downbeat", fmt("%.2f beats off", barErr));
        check(a->key == 12 + (c.root % 12), "key", fmt("expected %d got %d (%.2f)", 12 + c.root, a->key, a->keyConfidence));
        check(!a->sections.empty() && !a->onsets.empty(), "structure", fmt("%zu sections, %zu onsets, %.1f LUFS", a->sections.size(), a->onsets.size(), a->lufs));
    }
}

// How far the measured beats are from the real ones, at the start and at the end, over many tempos.
// One note alone, as loud as it was struck.
std::vector<float> note(int sound, int midi, double held, double seconds, int sr, float velocity = 0.8f) {
    Engine e;
    e.setSampleRate(sr);
    e.piano.sound = sound;
    e.command(Op::KeyDown, midi, velocity);
    std::vector<float> out = run(e, held, sr);
    e.command(Op::KeyUp, midi);
    const std::vector<float> rest = run(e, seconds - held, sr);
    out.insert(out.end(), rest.begin(), rest.end());
    return out;
}

void testPiano() {
    const int sr = 48000;
    double cents = 0, step = 0, peak = 0, tail = 0;
    for (int sound = 0; sound < static_cast<int>(PianoSound::Count); ++sound) {
        for (const int midi : {33, 48, 60, 69, 84, 96}) {
            const auto x = note(sound, midi, 1.0, 3.0, sr);
            // Turn the first harmonic to a standstill and see how fast its phase still moves.
            const double hz = 440.0 * std::exp2((midi - 69) / 12.0);
            const int span = static_cast<int>(std::round(0.3 * hz) / hz * sr);
            double off = 0;  // the pairs lean one to each side, and what counts is their middle
            for (int ch = 0; ch < 2; ++ch) {
                std::array<double, 2> phase{};
                for (int part = 0; part < 2; ++part) {
                    double re = 0, im = 0;
                    for (int i = 0; i < span; ++i) {
                        const int at = i + sr / 10 + part * span;
                        const double t = at / static_cast<double>(sr), v = x[at * 2 + ch] * (0.5 - 0.5 * std::cos(2 * kPiD * i / span));
                        re += v * std::cos(2 * kPiD * hz * t);
                        im += v * std::sin(2 * kPiD * hz * t);
                    }
                    phase[part] = std::atan2(-im, re) / (2 * kPiD);
                }
                off += wrapCentered(phase[1] - phase[0]) / (static_cast<double>(span) / sr) / hz / 2;
            }
            cents = std::max(cents, std::fabs(1200 * std::log2(1 + off)));
            if (std::getenv("RILLE_VERBOSE")) std::printf("      sound %d, note %d: %+.2f cents\n", sound, midi, 1200 * std::log2(1 + off));
            for (size_t i = 0; i < x.size(); ++i) peak = std::max(peak, static_cast<double>(std::fabs(x[i])));
            for (size_t i = x.size() - sr / 5; i < x.size(); ++i) if (midi <= 88) tail = std::max(tail, static_cast<double>(std::fabs(x[i])));
            // A click when the key is let go would stand out from the steps the note was already making.
            double before = 1e-9, after = 0;
            for (int i = sr * 9 / 10; i < sr; ++i) before = std::max(before, std::fabs(static_cast<double>(x[i * 2]) - x[i * 2 - 2]));
            for (int i = sr; i < sr * 11 / 10; ++i) after = std::max(after, std::fabs(static_cast<double>(x[i * 2]) - x[i * 2 - 2]));
            step = std::max(step, after / before);
        }
    }
    check(cents < 1.5, "piano in tune", fmt("%.1f cents off at most", cents));
    check(step < 1.3 && tail < 1e-4 && peak > 0.05 && peak < 0.9, "piano notes end cleanly", fmt("step %.2f, tail %.6f, peak %.2f", step, tail, peak));

    // Both hands flat on the keyboard, over and over, with the pedal down.
    Engine e;
    e.setSampleRate(sr);
    e.piano.sustain = true;
    double loudest = 0, spent = 0;
    for (int round = 0; round < 12; ++round) {
        for (int k = 0; k < 10; ++k) e.command(Op::KeyDown, 36 + (round * 5 + k * 5) % 52, 1.0);
        const auto t0 = std::chrono::steady_clock::now();
        for (const float v : run(e, 0.5, sr)) loudest = std::max(loudest, static_cast<double>(std::fabs(v)));
        spent += std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    }
    check(loudest <= 1.0 && loudest > 0.2, "piano under two hands", fmt("peak %.2f, %.1f %% of a core", loudest, spent / 6.0 * 100));
}

void testGrid() {
    double startLow = 1e9, startHigh = -1e9, drift = 0;
    int n = 0;
    for (const int sr : {44100, 48000}) {
        for (int k = 0; k < 14; ++k) {
            // The last two are almost round, and must not be rounded.
            const double bpm = k == 12 ? 120.02 : k == 13 ? 97.98 : 86.0 + 7.313 * k + (k % 3 == 0 ? 0.0 : 0.271 * k), offset = 0.05 + 0.1237 * k, seconds = k % 4 == 1 || k > 11 ? 200 : 60;
            const auto a = analyseSong(house(bpm, seconds, offset, sr, k));
            if (a->anchors.empty()) continue;
            // Half or double is a matter of taste, and of another test: here only the alignment counts.
            const double fpb = 60.0 / bpm * sr * std::exp2(std::round(std::log2(a->anchors[0].framesPerBeat * bpm / 60.0 / sr))), err = wrapCentered((a->anchors[0].frame - offset * sr) / fpb) * 60000.0 / bpm;
            const double slip = (a->anchors[0].framesPerBeat - fpb) / fpb * seconds * 1000;
            if (std::getenv("RILLE_VERBOSE")) std::printf("      %.3f BPM at %d: %+.3f ms at the start, %+.3f more after %.0f s\n", bpm, sr, err, slip, seconds);
            startLow = std::min(startLow, err);
            startHigh = std::max(startHigh, err);
            drift = std::max(drift, std::fabs(slip));
            ++n;
        }
    }
    check(n == 28 && startLow > -0.6 && startHigh < 0.6 && drift < 0.7, "grid across tempos", fmt("start from %+.2f to %+.2f ms, drift by the end %.2f ms", startLow, startHigh, drift));
}

void testSync() {
    const int sr = 48000;
    for (const auto& [ba, bb] : {std::pair{124.0, 131.5}, std::pair{128.0, 125.37}, std::pair{174.0, 87.4}}) {
        Engine e;
        e.setSampleRate(sr);
        const Song a = clicks(ba, 90, 44100, 0), b = clicks(bb, 90, 48000, 1);
        e.loadTrack(0, toPcm(a), std::make_shared<BeatGrid>(std::vector<BeatGrid::Anchor>{{0, 0, 60.0 / ba * 44100}}), beatOnsets(ba, 90, 44100), 0);
        e.loadTrack(1, toPcm(b), std::make_shared<BeatGrid>(std::vector<BeatGrid::Anchor>{{0, 0, 60.0 / bb * 48000}}), beatOnsets(bb, 90, 48000), 0);
        e.decks[0].tempo = 0.031f;
        e.command(Op::Play, 0);
        run(e, 3.21, sr);
        e.command(Op::Sync, 1, 0, 0, 1);
        e.command(Op::Play, 1);
        run(e, 0.5, sr);
        const auto out = run(e, 25, sr);
        e.decks[0].tempo = -0.05f;  // the follower must track a fader move
        const auto moved = run(e, 15, sr);
        double worst = 0, sum = 0;
        int count = 0, doubles = 0;
        for (const auto* o : {&out, &moved}) {
            for (int ch = 0; ch < 2; ++ch) {
                const auto fine = attacks(*o, ch, 0.05f, sr / 40);
                for (size_t i = 1; i < fine.size(); ++i) doubles += fine[i] - fine[i - 1] < sr / 5;
            }
            const auto l = attacks(*o, 0, 0.05f, sr / 8), r = attacks(*o, 1, 0.05f, sr / 8);
            const auto& few = l.size() < r.size() ? l : r;
            const auto& many = l.size() < r.size() ? r : l;
            for (int x : few) {
                int best = 1 << 30;
                for (int y : many) best = std::abs(y - x) < std::abs(best) ? y - x : best;
                worst = std::max(worst, std::fabs(best * 1000.0 / sr));
                sum += std::fabs(best * 1000.0 / sr);
                ++count;
            }
        }
        check(count > 40 && worst < 0.15 && doubles == 0, "two decks in sync", fmt("%.0f/%.0f BPM: mean %.3f ms, worst %.3f ms over %d beats, %d double hits", ba, bb, sum / std::max(1, count), worst, count, doubles));
    }
}

// Whatever the moment play is pressed, downbeat falls on downbeat; a hot cue only snaps to the beat.
void testBars() {
    const int sr = 48000;
    for (const auto& [ba, bb] : {std::pair{124.0, 128.0}, std::pair{174.0, 87.0}, std::pair{87.0, 174.0}}) {
        double worst = 0, moved = 0;
        bool near = true;
        for (int k = 0; k < 9; ++k) {
            Engine e;
            e.setSampleRate(sr);
            const Song a = clicks(ba, 30, sr, 0), b = clicks(bb, 30, sr, 1);
            const double fa = 60.0 / ba * sr, fb = 60.0 / bb * sr;
            e.loadTrack(0, toPcm(a), std::make_shared<BeatGrid>(std::vector<BeatGrid::Anchor>{{0, 0, fa}}), nullptr, 0);
            e.loadTrack(1, toPcm(b), std::make_shared<BeatGrid>(std::vector<BeatGrid::Anchor>{{0, 0, fb}}), nullptr, fb * 16);
            e.command(Op::Sync, 1, 0, 0, 1);
            e.command(Op::Play, 0);
            run(e, 1.0 + k * 0.23, sr);
            e.command(Op::Play, 1);
            run(e, 0.01, sr);
            moved = std::max(moved, std::fabs(e.decks[1].position() / fb - 16));
            run(e, 4.0, sr);
            const double la = e.decks[0].position() / fa, lb = e.decks[1].position() / fb, mul = e.decks[1].syncMultiplier();
            worst = std::max(worst, std::fabs(wrapCentered(la * mul - lb, 4 * std::min(1.0, mul))) * 60000 / bb);
            Engine h;
            h.setSampleRate(sr);
            h.loadTrack(0, toPcm(a), std::make_shared<BeatGrid>(std::vector<BeatGrid::Anchor>{{0, 0, fa}}), nullptr, 0);
            h.loadTrack(1, toPcm(b), std::make_shared<BeatGrid>(std::vector<BeatGrid::Anchor>{{0, 0, fb}}), nullptr, fb * 16);
            h.command(Op::Sync, 1, 0, 0, 1);
            h.command(Op::Play, 0);
            run(h, 1.0 + k * 0.23, sr);
            h.command(Op::Play, 1, 0, 0, 1);
            run(h, 0.004, sr);
            near = near && std::fabs(h.decks[1].position() / fb - 16) < 0.52;
        }
        check(worst < 1.0 && moved <= 2.05, "bars in sync", fmt("%.0f/%.0f BPM: worst %.3f ms, start moved %.2f beats at most", ba, bb, worst, moved));
        check(near, "hot cue keeps its place", fmt("%.0f/%.0f BPM", ba, bb));
    }
}

// Beats that become known while the track is already on air, and a change of leader.
void testLate() {
    const int sr = 48000;
    double worst = 0, tempo = 0, moved = 0;
    int leads = 0;
    for (int k = 0; k < 8; ++k) {
        Engine e;
        e.setSampleRate(sr);
        const Song a = clicks(126, 40, sr, 0), b = clicks(139, 40, sr, 1);
        const double fa = 60.0 / 126 * sr, fb = 60.0 / 139 * sr;
        e.loadTrack(0, toPcm(a), nullptr, nullptr, 0);
        e.loadTrack(1, toPcm(b), std::make_shared<BeatGrid>(std::vector<BeatGrid::Anchor>{{0, 0, fb}}), nullptr, 0);
        e.command(Op::Sync, 0, 0, 0, 1);
        e.command(Op::Sync, 1, 0, 0, 1);
        e.command(Op::Play, 0);
        run(e, 1.1 + k * 0.071, sr);
        e.command(Op::Play, 1);
        run(e, 1.0, sr);
        const double before = e.decks[0].position();
        e.setGrid(0, std::make_shared<BeatGrid>(std::vector<BeatGrid::Anchor>{{0, 0, fa}}));
        run(e, 0.1, sr);
        moved = std::max(moved, std::fabs(e.decks[0].position() - before - 0.1 * sr) * 1000 / sr);
        run(e, 0.4, sr);
        worst = std::max(worst, std::fabs(wrapCentered(e.decks[0].position() / fa - e.decks[1].position() / fb, 1.0)) * 60000 / 126);
        tempo = std::max(tempo, std::fabs(e.decks[1].cruiseRate() - 126.0 / 139));
        leads += e.decks[0].cruiseRate() == 1.0;
    }
    check(worst < 1.0 && moved < 1.0 && tempo < 1e-6 && leads == 8, "beats found on air", fmt("half a second later %.3f ms apart; first track moved %.2f ms", worst, moved));

    // Nudged 40 ms by ear, then the lead changes hands: the correction has to survive.
    Engine e;
    e.setSampleRate(sr);
    const Song a = clicks(124, 40, sr, 0), b = clicks(128, 40, sr, 1);
    const double fa = 60.0 / 124 * sr, fb = 60.0 / 128 * sr;
    e.loadTrack(0, toPcm(a), std::make_shared<BeatGrid>(std::vector<BeatGrid::Anchor>{{0, 0, fa}}), nullptr, 0);
    e.loadTrack(1, toPcm(b), std::make_shared<BeatGrid>(std::vector<BeatGrid::Anchor>{{0, 0, fb}}), nullptr, 0);
    e.command(Op::Sync, 0, 0, 0, 1);
    e.command(Op::Sync, 1, 0, 0, 1);
    e.command(Op::Play, 0);
    run(e, 0.5, sr);
    e.command(Op::Play, 1);
    run(e, 1.0, sr);
    e.decks[1].bend = 0.04f;
    run(e, 1.0, sr);
    e.decks[1].bend = 0.0f;
    run(e, 1.0, sr);
    const auto apart = [&] { return wrapCentered(e.decks[1].position() / fb - e.decks[0].position() / fa, 1.0) * 60000 / 124; };
    const double was = apart();
    e.pinnedLeader = 1;
    run(e, 0.02, sr);
    const double soon = apart();
    run(e, 5.0, sr);
    check(std::fabs(was - 40) < 3 && std::fabs(soon - was) < 0.5 && std::fabs(apart() - was) < 0.5, "correction survives a new leader", fmt("%.2f ms, then %.2f and %.2f ms", was, soon, apart()));
}

void testLoop() {
    const int sr = 48000;
    Engine e;
    e.setSampleRate(sr);
    const Song a = clicks(125.0, 40, sr, 0);
    e.loadTrack(0, toPcm(a), std::make_shared<BeatGrid>(std::vector<BeatGrid::Anchor>{{0, 0, 23040}}), beatOnsets(125, 40, sr), 0);
    e.command(Op::Play, 0);
    run(e, 2.0, sr);
    e.command(Op::AutoLoop, 0, 1.0);
    const auto out = run(e, 60, sr);  // longer than the track: it has to be looping
    const auto at = attacks(out, 0, 0.1f, sr / 10);
    int worst = 0;
    for (size_t i = 1; i < at.size(); ++i) worst = std::max(worst, std::abs(at[i] - at[i - 1] - 23040));
    check(at.size() > 120 && worst <= 1, "one-beat loop", fmt("%zu repeats, worst error %d samples", at.size(), worst));
    for (const float tempo : {-0.06f, 0.08f}) {
        e.decks[0].tempo = tempo;
        run(e, 1.0, sr);
        const auto slow = attacks(run(e, 30, sr), 0, 0.1f, sr / 40);
        double off = 0;
        for (size_t i = 1; i < slow.size(); ++i) off = std::max(off, std::fabs(slow[i] - slow[i - 1] - 23040 / (1.0 + tempo)));
        check(slow.size() > 55 && off < sr * 0.0012, "loop with key lock", fmt("%+.0f %%: %zu repeats, worst error %.2f ms", tempo * 100, slow.size(), off * 1000 / sr));
    }
}

void testKeylock() {
    const int sr = 48000;
    // With hits listed but none in the music, every return to the beat is laid bare.
    for (const auto& [tempo, hits] : {std::pair{0.06f, false}, std::pair{-0.08f, false}, std::pair{0.16f, false}, std::pair{0.06f, true}, std::pair{-0.08f, true}}) {
        Engine e;
        e.setSampleRate(sr);
        Song s{sr, std::vector<float>(static_cast<size_t>(sr * 40) * 2), 0};
        const double notes[4] = {110.0, 220.0, 277.18, 329.63};
        for (int i = 0; i < sr * 40; ++i) {
            double v = 0;
            for (double hz : notes) v += 0.12 * std::sin(2 * kPiD * hz * i / sr);
            s.x[2 * i] = s.x[2 * i + 1] = static_cast<float>(v);
        }
        e.loadTrack(0, toPcm(s), nullptr, hits ? beatOnsets(248, 40, sr) : nullptr, 0);
        e.decks[0].tempo = tempo;
        e.command(Op::Play, 0);
        run(e, 1.0, sr);
        const double p0 = e.decks[0].position();
        const auto out = run(e, 8.0, sr);
        const double speed = (e.decks[0].position() - p0) / (8.0 * sr);
        RealFft fft(1 << 18);
        std::vector<float> x(1 << 18), re(fft.bins()), im(fft.bins());
        for (int i = 0; i < (1 << 18); ++i) x[i] = out[i * 2] * static_cast<float>(0.5 - 0.5 * std::cos(2 * kPiD * i / (1 << 18)));
        fft.forward(x.data(), re.data(), im.data());
        double cents = 0, tone = 0, all = 0;
        for (int k = 200; k < 40000; ++k) all += re[k] * re[k] + im[k] * im[k];
        for (double hz : notes) {
            const int c = static_cast<int>(std::lround(hz * (1 << 18) / sr));
            int best = c;
            for (int k = c - 60; k <= c + 60; ++k)
                if (std::hypot(re[k], im[k]) > std::hypot(re[best], im[best])) best = k;
            cents = std::max(cents, std::fabs(1200 * std::log2(static_cast<double>(best) * sr / (1 << 18) / hz)));
            for (int k = best - 30; k <= best + 30; ++k) tone += re[k] * re[k] + im[k] * im[k];
        }
        const double thd = 10 * std::log10(std::max(1e-12, (all - tone) / all));
        check(std::fabs(speed - 1 - tempo) < 1e-4 && (hits ? thd < -9 : cents < 4 && thd < -12), "key lock", fmt("%+.0f %%%s: pitch error %.1f cents, artefacts %.1f dB", tempo * 100, hits ? ", eight hits a bar" : "", cents, thd));
    }
}

void testTransparency() {
    const int sr = 48000;
    Engine e;
    e.setSampleRate(sr);
    const Song s = house(128, 20, 0, sr);
    const auto pcm = toPcm(s);
    e.loadTrack(0, pcm, nullptr, nullptr, 0);
    StereoBlock b;
    // Straight from the deck, before the mixer.
    run(e, 0.01, sr);
    e.decks[0].play({});
    double worst = 0;
    for (int blk = 0; blk < 4000; ++blk) {
        const auto at = static_cast<int64_t>(e.decks[0].position());
        e.decks[0].render(kBlock, nullptr, b);
        if (blk < 4) continue;
        for (int i = 0; i < kBlock; ++i) worst = std::max(worst, std::fabs(static_cast<double>(b.l[i]) - pcm->view().data[(at + i) * 2] / 32768.0));
    }
    check(worst < 2e-4, "bit-transparent at 0 %", fmt("largest deviation %.6f", worst));
}

void testLimiter() {
    const int sr = 48000;
    Engine e;
    e.setSampleRate(sr);
    const auto pcm = toPcm(house(128, 30, 0, sr, 9, false));
    for (int d = 0; d < 4; ++d) {
        e.loadTrack(d, pcm, nullptr, nullptr, d * 1000);
        e.strips[d].trim = 4.0f;
        e.command(Op::Play, d);
    }
    const auto out = run(e, 10, sr);
    float pk = 0;
    for (float v : out) pk = std::max(pk, std::fabs(v));
    check(pk <= 0.967f && pk > 0.8f, "limiter holds the ceiling", fmt("peak %.3f with four hot decks", pk));
}

void testScratch() {
    const int sr = 48000;
    Engine e;
    e.setSampleRate(sr);
    e.loadTrack(0, toPcm(house(120, 30, 0, sr)), nullptr, nullptr, sr * 5);
    run(e, 0.01, sr);
    e.command(Op::PlatterDown, 0, 0, 0, 7);
    // A 3 Hz back-and-forth sampled at 120 Hz, in real time.
    const double t0 = nowSec();
    double sent = 0;
    std::vector<double> off;
    int64_t rendered = 0;
    std::vector<float> buf(192 * 2);
    float pk = 0;
    while (nowSec() - t0 < 1.5) {
        const double t = nowSec() - t0;
        if (t - sent >= 1.0 / 120) {
            sent = t;
            e.decks[0].jog.push({monotonicNs(), 6000 * std::sin(2 * kPiD * 3 * t), 7});
        }
        while (rendered < static_cast<int64_t>(t * sr)) {
            e.render(buf.data(), 192, 2);
            rendered += 192;
            for (float v : buf) pk = std::max(pk, std::fabs(v));
        }
        if (t > 0.3) {
            const double want = sr * 5 + 6000 * std::sin(2 * kPiD * 3 * (t - 0.016));
            off.push_back(std::fabs(e.decks[0].position() - want) * 1000 / sr);
        }
        usleep(1500);
    }
    // The clock is real, so a thread that is put aside for a moment shows up as lag: judge the usual case.
    std::sort(off.begin(), off.end());
    const double usual = off[off.size() * 9 / 10];
    check(usual < 22 && pk > 0.02f, "platter follows the finger", fmt("nine out of ten within %.1f ms of audio, worst %.1f, peak %.2f", usual, off.back(), pk));
}

void testSpeed() {
    const int sr = 48000;
    Engine e;
    e.setSampleRate(sr);
    const Song s = house(126, 60, 0, 44100);
    const auto a = analyseSong(s);
    const auto pcm = toPcm(s);
    for (int d = 0; d < 4; ++d) {
        e.loadTrack(d, pcm, std::make_shared<BeatGrid>(a->anchors), std::make_shared<OnsetList>(a->onsets), 0);
        e.decks[d].tempo = 0.04f;
        e.command(Op::Play, d);
        if (d) e.command(Op::Sync, d, 0, 0, 1);
    }
    e.fx[0].type = static_cast<int>(FxType::Reverb);
    e.fx[0].on = true;
    e.fx[0].mask = 3;
    e.fx[1].type = static_cast<int>(FxType::Echo);
    e.fx[1].on = true;
    e.fx[1].mask = 12;
    const double t0 = nowSec();
    run(e, 20, sr);
    const double load = (nowSec() - t0) / 20 * 100;
    check(load < 25, "cost of a full mix", fmt("%.1f %% of one core: 4 decks, key lock, EQ, reverb and echo", load));

    const Song big = house(126, 300, 0, 44100);
    const double t1 = nowSec();
    analyseSong(big);
    check(true, "analysis of a five-minute track", fmt("%.2f s", nowSec() - t1));
}

void testStorage() {
    const auto a = analyseSong(house(125, 60, 0.2, 44100));
    const std::string path = "/data/local/tmp/rille.an";
    const bool ok = a->save(path);
    const auto b = Analysis::load(path);
    check(ok && b && b->bpm == a->bpm && b->wave == a->wave && b->onsets == a->onsets && b->anchors.size() == a->anchors.size(), "analysis file round trip", fmt("%zu columns", a->wave.size() / 3));
}

int analyseFiles(int argc, char** argv) {
    static const char* names[] = {"C", "Db", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B"};
    static const char* kinds[] = {"intro", "verse", "build", "drop", "break", "outro"};
    Engine e;
    Loader l(e, "/data/local/tmp");
    for (int i = 2; i < argc; ++i) {
        const int fd = open(argv[i], O_RDONLY);
        std::atomic<bool> never{false};
        std::string err;
        const double t0 = nowSec();
        const auto a = fd < 0 ? nullptr : l.analyse(fd, 0, 0, 0, 0, never, &err);
        if (!a) {
            std::printf("%s: %s\n", argv[i], err.c_str());
            continue;
        }
        std::printf("%s\t%.2f\t%s\t%s%s\t%.2f\t%.1f LUFS\t%.0f s\tfirst beat %.3f\tin %.2f s\t", argv[i], a->bpm, a->steady ? "steady" : "varying",
                    a->key < 0 ? "?" : names[a->key % 12], a->key >= 12 ? "m" : "", a->keyConfidence, a->lufs,
                    static_cast<double>(a->frames) / a->sampleRate, a->anchors.empty() ? 0 : a->anchors[0].frame / a->sampleRate, nowSec() - t0);
        for (const auto& s : a->sections) std::printf("%s@%.0f ", kinds[s.kind], s.beat / 4);
        std::printf("\n");
        std::fflush(stdout);
    }
    return 0;
}

}  // namespace

int main(int argc, char** argv) {
    if (argc > 2 && std::string(argv[1]) == "analyse") return analyseFiles(argc, argv);
    struct Test {
        const char* name;
        void (*run)();
    };
    static const Test tests[] = {{"transparency", testTransparency}, {"grid", testGrid}, {"piano", testPiano}, {"sync", testSync}, {"bars", testBars}, {"late", testLate}, {"loop", testLoop},
                                 {"keylock", testKeylock}, {"limiter", testLimiter}, {"scratch", testScratch},
                                 {"analysis", testAnalysis}, {"storage", testStorage}, {"speed", testSpeed}};
    for (const Test& t : tests) {
        bool wanted = argc < 2;
        for (int i = 1; i < argc; ++i) wanted |= std::string(argv[i]) == t.name;
        if (wanted) t.run();
    }
    std::printf(failures ? "%d checks failed\n" : "all checks passed\n", failures);
    return failures ? 1 : 0;
}
