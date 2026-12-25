#include "Engine.h"

#include <thread>

namespace rille {

Engine::Engine() {
    SincBank::get();
    setSampleRate(48000);
}

Engine::~Engine() {
    recorder.stop();
    drain();
    collectGarbage();
}

void Engine::setSampleRate(int sr) {
    sampleRate_.store(sr);
    sr_ = static_cast<float>(sr);
    for (auto& d : decks) d.setup(sr_);
    for (auto& s : strips) {
        s.eq.setup(sr_);
        s.sweep.setup(sr_);
    }
    for (auto& u : fx) u.setup(sr_);
    sampler.setup(sr_);
    piano.setup(sr_);
    limiter_.setup(sr_);
    phonesLimiter_.setup(sr_);
    clockNs_ = 0;
}

// --- control side --------------------------------------------------------------------------------

void Engine::post(const Cmd& c) {
    std::lock_guard<std::mutex> lock(producer_);
    for (int tries = 0; !cmds_.push(c); ++tries) {
        // Full only when no stream is pulling. Payloads must not leak, commands may be dropped.
        if (tries > 200) {
            if (c.payload) execute(c);
            return;
        }
        std::this_thread::yield();
    }
}

void Engine::command(Op op, int target, double a, double b, int64_t i) { post({op, target, a, b, i, nullptr}); }

void Engine::loadTrack(int deck, std::shared_ptr<PcmBuffer> pcm, std::shared_ptr<const BeatGrid> grid,
                       std::shared_ptr<const OnsetList> onsets, double startFrame, int ticket) {
    post({Op::LoadTrack, deck, 0, 0, ticket, new TrackPayload{std::move(pcm), std::move(grid), std::move(onsets), startFrame}});
}
void Engine::setGrid(int deck, std::shared_ptr<const BeatGrid> grid) {
    post({Op::SetGrid, deck, 0, 0, 0, new std::shared_ptr<const BeatGrid>(std::move(grid))});
}
void Engine::setOnsets(int deck, std::shared_ptr<const OnsetList> onsets) {
    post({Op::SetOnsets, deck, 0, 0, 0, new std::shared_ptr<const OnsetList>(std::move(onsets))});
}
void Engine::loadPad(int slot, std::shared_ptr<PcmBuffer> pcm) {
    post({Op::LoadPad, slot, 0, 0, 0, new std::shared_ptr<PcmBuffer>(std::move(pcm))});
}

void Engine::collectGarbage() {
    std::lock_guard<std::mutex> lock(producer_);
    Trash t{};
    while (trash_.pop(t)) t.del(t.p);
}

EngineView Engine::view() const {
    EngineView v;
    for (int tries = 0; tries < 64; ++tries) {
        const uint32_t a = seq_.load(std::memory_order_acquire);
        if (a & 1u) continue;
        v = view_;
        std::atomic_thread_fence(std::memory_order_acquire);
        if (seq_.load(std::memory_order_relaxed) == a) break;
    }
    return v;
}

// --- audio thread --------------------------------------------------------------------------------

void Engine::drain() {
    Cmd c{};
    while (cmds_.pop(c)) execute(c);
}

LeaderClock Engine::leaderClockFor(int deck) const {
    if (deck == leader_) return {};
    return leaderClock_;
}

void Engine::execute(const Cmd& c) {
    if (c.op == Op::PadDown) {
        sampler.trigger(clampT(c.target, 0, Sampler::kSlots - 1), leaderClock_.valid);
        return;
    }
    if (c.op == Op::PadUp) {
        sampler.release(clampT(c.target, 0, Sampler::kSlots - 1));
        return;
    }
    if (c.op == Op::PadStopAll) {
        sampler.stopAll();
        return;
    }
    if (c.op == Op::KeyDown) {
        piano.down(c.target, static_cast<float>(c.a));
        return;
    }
    if (c.op == Op::KeyUp) {
        piano.up(c.target);
        return;
    }
    if (c.op == Op::KeysStop) {
        piano.stopAll();
        return;
    }
    if (c.op == Op::LoadPad) {
        auto* p = static_cast<std::shared_ptr<PcmBuffer>*>(c.payload);
        sampler.swap(clampT(c.target, 0, Sampler::kSlots - 1), *p);
        retire(p);
        return;
    }
    if (c.target < 0 || c.target > kDecks) return;
    Deck& d = decks[c.target];
    switch (c.op) {
        case Op::Play: d.play(leaderClockFor(c.target), c.i == 1); break;
        case Op::Pause: d.pause(); break;
        case Op::Toggle: d.playing() ? d.pause() : d.play(leaderClockFor(c.target)); break;
        case Op::CueDown: d.cueDown(); break;
        case Op::CueUp: d.cueUp(); break;
        case Op::SetCue: d.setCue(c.a); break;
        case Op::Seek: d.seek(c.a, static_cast<int>(c.i)); break;
        case Op::BeatJump: d.beatJump(c.a); break;
        case Op::AutoLoop: d.autoLoop(c.a); break;
        case Op::SetLoop: d.setLoop(c.a, c.b, c.i != 0); break;
        case Op::LoopIn: d.loopIn(); break;
        case Op::LoopOut: d.loopOut(); break;
        case Op::LoopExit: d.loopExit(); break;
        case Op::LoopResize: d.loopResize(c.a); break;
        case Op::LoopMove: d.loopMove(c.a); break;
        case Op::Reloop: d.reloop(); break;
        case Op::RollStart: d.rollStart(c.a); break;
        case Op::RollEnd: d.rollEnd(); break;
        case Op::Reverse: d.reverse(c.i != 0, false); break;
        case Op::Censor: d.reverse(c.i != 0, true); break;
        case Op::Spinback: d.spinback(); break;
        case Op::PlatterDown: d.platterDown(static_cast<uint32_t>(c.i)); break;
        case Op::PlatterUp: d.platterUp(); break;
        case Op::Sync: d.setSync(c.i != 0, leaderClockFor(c.target)); break;
        case Op::SlipRelease: d.slipRelease(); break;
        case Op::LoadTrack: {
            auto* p = static_cast<TrackPayload*>(c.payload);
            d.swapTrack(p->pcm, p->grid, p->onsets, p->start);
            tickets_[c.target] = static_cast<int>(c.i);
            retire(p);
            break;
        }
        case Op::SetGrid: {
            auto* p = static_cast<std::shared_ptr<const BeatGrid>*>(c.payload);
            const bool first = !d.hasGrid();
            d.swapGrid(*p);
            retire(p);
            // On air since before its beats were known: it was there first, so whoever came later falls in.
            if (first && leader_ >= 0 && leader_ != c.target && pinnedLeader.load(std::memory_order_relaxed) < 0 && d.clock().valid && d.airtime() > decks[leader_].airtime()) {
                for (auto& other : decks) other.rebase(true, 0, 1);
                d.becomeLeader();
                leader_ = c.target;
            }
            realign_ = true;
            break;
        }
        case Op::SetOnsets: {
            auto* p = static_cast<std::shared_ptr<const OnsetList>*>(c.payload);
            d.swapOnsets(*p);
            retire(p);
            break;
        }
        default: break;
    }
}

void Engine::pickLeader() {
    const int pin = pinnedLeader.load(std::memory_order_relaxed);
    int next = leader_;
    if (pin >= 0 && pin < kDecks && decks[pin].clock().valid) next = pin;
    else if (leader_ < 0 || !decks[leader_].playing() || !decks[leader_].hasGrid()) {
        next = -1;
        // A deck that was already locked to the old leader takes over without a tempo change.
        for (int pass = 0; pass < 2 && next < 0; ++pass)
            for (int d = 0; d < kDecks && next < 0; ++d)
                if (decks[d].clock().valid && (pass == 1 || decks[d].synced())) next = d;
    }
    if (next != leader_) lead(next);
}

void Engine::lead(int next) {
    if (next >= 0) {
        const bool locked = leader_ >= 0 && decks[next].synced();
        const double offset = locked ? decks[next].phaseOffset() : 0, mul = locked ? decks[next].syncMultiplier() : 1;
        for (int d = 0; d < kDecks; ++d)
            if (d != next) decks[d].rebase(d == leader_ || !locked, offset, mul);
        decks[next].becomeLeader();
    }
    leader_ = next;
    realign_ = true;
}

void Engine::processStrip(int d, StereoBlock& b, bool live, int n) {
    Strip& s = strips[d];
    if (live) s.hang = static_cast<int>(0.15f * sr_);
    else if (s.hang > 0) s.hang -= n;

    const float x = clampT(crossfader.load(std::memory_order_relaxed), -1.0f, 1.0f);
    const int side = s.side.load(std::memory_order_relaxed);
    float xf = 1.0f;
    if (side != 0) {
        const float t = clampT(side < 0 ? (1.0f - x) * 0.5f : (1.0f + x) * 0.5f, 0.0f, 1.0f);
        switch (crossfaderCurve.load(std::memory_order_relaxed)) {
            case 1: xf = std::min(1.0f, std::sin(std::min(1.0f, t * 2.0f) * kPi * 0.5f)); break;
            case 2: xf = clampT(t * 14.0f, 0.0f, 1.0f); break;
            default: xf = std::sin(t * kPi * 0.5f); break;
        }
    }
    s.gain.target = s.trim.load(std::memory_order_relaxed) * s.autoGain.load(std::memory_order_relaxed);
    s.volume.target = s.fader.load(std::memory_order_relaxed) * xf;
    s.eq.setGains(s.low.load(std::memory_order_relaxed), s.mid.load(std::memory_order_relaxed), s.high.load(std::memory_order_relaxed));
    s.sweep.set(s.filter.load(std::memory_order_relaxed));

    const float fall = std::exp(-static_cast<float>(n) / (0.18f * sr_));
    s.level[0] *= fall;
    s.level[1] *= fall;
    if (!live && s.hang <= 0) {
        s.gain.snap(s.gain.target);
        s.volume.snap(s.volume.target);
        s.eq.snapGains();
        s.eq.reset();
        s.sweep.snap();
        s.sweep.reset();
        b.clear(n);
        return;
    }
    const auto [g0, gs] = s.gain.ramp(n, sr_);
    applyGainRamp(b, g0, gs, n);
    s.eq.process(b, n);
    s.sweep.process(b, n);
    for (int i = 0; i < n; ++i) {
        s.level[0] = std::max(s.level[0], std::fabs(b.l[i]));
        s.level[1] = std::max(s.level[1], std::fabs(b.r[i]));
    }
    if (s.pfl.load(std::memory_order_relaxed)) phones_.add(b, n);
    const auto [v0, vs] = s.volume.ramp(n, sr_);
    applyGainRamp(b, v0, vs, n);
}

void Engine::block(int n) {
    pickLeader();
    bool anySynced = false;
    for (int d = 0; d < kDecks; ++d) anySynced |= d != leader_ && decks[d].synced() && decks[d].playing();

    // The leader goes first: followers then lock to where it ends up in this very block.
    if (leader_ >= 0) {
        decks[leader_].setAnchored(anySynced);
        decks[leader_].render(n, nullptr, deckOut_[leader_]);
        leaderClock_ = decks[leader_].clock();
        if (!leaderClock_.valid) leaderClock_ = {};
    } else {
        leaderClock_ = {};
    }
    for (int d = 0; d < kDecks; ++d) {
        if (d == leader_) continue;
        decks[d].setAnchored(false);
        if (realign_) {
            LeaderClock start = leaderClock_;
            start.beat -= start.beatsPerFrame * n;
            decks[d].catchUp(start);
        }
        decks[d].render(n, &leaderClock_, deckOut_[d]);
    }
    if (leaderClock_.valid) realign_ = false;

    if (leaderClock_.valid) {
        freeBeat_ = leaderClock_.beat - leaderClock_.beatsPerFrame * n;
        freeBps_ = leaderClock_.beatsPerFrame * sr_;
    }
    FxClock common{freeBeat_, freeBps_ / sr_};

    master_.clear(n);
    phones_.clear(n);
    for (int d = 0; d < kDecks; ++d) {
        const bool live = decks[d].loaded() && (decks[d].audible() || decks[d].playing());
        processStrip(d, deckOut_[d], live, n);
        FxClock own = common;
        const LeaderClock mine = decks[d].clock();
        if (mine.valid) own = {mine.beat - mine.beatsPerFrame * n, mine.beatsPerFrame};
        for (auto& u : fx) u.process(d, own, deckOut_[d], n);
        master_.add(deckOut_[d], n);
    }

    const bool pads = sampler.process(common, samplerOut_, n);
    if (!pads) samplerOut_.clear(n);
    samplerSmooth_.target = samplerGain.load(std::memory_order_relaxed);
    const auto [p0, ps] = samplerSmooth_.ramp(n, sr_);
    if (pads) applyGainRamp(samplerOut_, p0, ps, n);
    // The piano shares the sampler's channel, so effects and headphones treat them as one.
    pianoSmooth_.target = pianoGain.load(std::memory_order_relaxed);
    const auto [k0, ks] = pianoSmooth_.ramp(n, sr_);
    pianoOut_.clear(n);
    if (piano.process(pianoOut_, n)) {
        applyGainRamp(pianoOut_, k0, ks, n);
        samplerOut_.add(pianoOut_, n);
    }
    if (samplerPfl.load(std::memory_order_relaxed)) phones_.add(samplerOut_, n);
    for (auto& u : fx) u.process(4, common, samplerOut_, n);
    master_.add(samplerOut_, n);

    for (auto& u : fx) u.process(5, common, master_, n);
    if (!leaderClock_.valid) freeBeat_ += freeBps_ / sr_ * n;

    // Microphone with talk-over.
    micSmooth_.target = micOn.load(std::memory_order_relaxed) ? micGain.load(std::memory_order_relaxed) : 0.0f;
    float micPeak = 0;
    alignas(16) float voice[kBlock] = {};
    if (micOn.load(std::memory_order_relaxed)) {
        // Input and output drift apart: keep a short queue and drop what piles up.
        const size_t have = mic.available();
        if (have > static_cast<size_t>(sr_ * 0.060f)) {
            float junk[kBlock];
            for (size_t k = have - static_cast<size_t>(sr_ * 0.020f); k >= kBlock; k -= kBlock) mic.popMany(junk, kBlock);
        }
        mic.popMany(voice, static_cast<size_t>(n));
        for (int i = 0; i < n; ++i) micPeak = std::max(micPeak, std::fabs(voice[i]));
    }
    micLevel_ = std::max(micPeak, micLevel_ * std::exp(-static_cast<float>(n) / (0.25f * sr_)));
    duck_.target = micLevel_ * micSmooth_.target > 0.03f ? 1.0f - micDuck.load(std::memory_order_relaxed) : 1.0f;
    const auto [d0, ds] = duck_.ramp(n, sr_);
    if (d0 != 1.0f || ds != 0.0f) applyGainRamp(master_, d0, ds, n);
    const auto [m0, ms] = micSmooth_.ramp(n, sr_);
    if (micSmooth_.value > 0 || m0 > 0) {
        for (int i = 0; i < n; ++i) {
            const float v = voice[i] * (m0 + ms * static_cast<float>(i + 1));
            master_.l[i] += v;
            master_.r[i] += v;
        }
    }

    masterSmooth_.target = masterGain.load(std::memory_order_relaxed);
    const auto [g0, gs] = masterSmooth_.ramp(n, sr_);
    applyGainRamp(master_, g0, gs, n);

    const int pm = phonesMode.load(std::memory_order_relaxed);
    const bool previewAudible = decks[kPreview].loaded() && (decks[kPreview].audible() || decks[kPreview].playing());
    decks[kPreview].render(n, nullptr, deckOut_[kPreview]);
    if (previewAudible) (pm == 0 ? master_ : phones_).addScaled(deckOut_[kPreview], 0.7f, n);

    limiter_.process(master_, n, 0.966f);
    const float fall = std::exp(-static_cast<float>(n) / (0.18f * sr_));
    float pk[2] = {masterLevel_[0] * fall, masterLevel_[1] * fall};
    for (int i = 0; i < n; ++i) {
        pk[0] = std::max(pk[0], std::fabs(master_.l[i]));
        pk[1] = std::max(pk[1], std::fabs(master_.r[i]));
    }
    masterLevel_[0] = pk[0];
    masterLevel_[1] = pk[1];

    if (recorder.active()) {
        for (int i = 0; i < n; ++i) {
            recBuf_[2 * i] = master_.l[i];
            recBuf_[2 * i + 1] = master_.r[i];
        }
        recorder.push(recBuf_, n);
    }

    if (pm != 0) {
        const float mix = phonesMix.load(std::memory_order_relaxed), g = phonesGain.load(std::memory_order_relaxed);
        const float a = std::cos(mix * kPi * 0.5f) * g, b = std::sin(mix * kPi * 0.5f) * g;
        for (int i = 0; i < n; ++i) phones_.l[i] = phones_.l[i] * a + master_.l[i] * b;
        for (int i = 0; i < n; ++i) phones_.r[i] = phones_.r[i] * a + master_.r[i] * b;
        phonesLimiter_.process(phones_, n, 0.95f);
    }
}

void Engine::render(float* out, int frames, int channels) {
    const int64_t t0 = monotonicNs();
    enableFlushToZero();
    drain();
    int done = 0;
    while (done < frames) {
        const int n = std::min(kBlock, frames - done);
        block(n);
        float* o = out + static_cast<size_t>(done) * channels;
        const auto mode = static_cast<PhonesMode>(phonesMode.load(std::memory_order_relaxed));
        if (channels >= 4 && mode == PhonesMode::SecondPair) {
            for (int i = 0; i < n; ++i, o += channels) {
                o[0] = master_.l[i];
                o[1] = master_.r[i];
                o[2] = phones_.l[i];
                o[3] = phones_.r[i];
                for (int c = 4; c < channels; ++c) o[c] = 0;
            }
        } else if (mode == PhonesMode::SplitCueLeft || mode == PhonesMode::SplitCueRight) {
            const int cueCh = mode == PhonesMode::SplitCueLeft ? 0 : 1;
            for (int i = 0; i < n; ++i, o += channels) {
                for (int c = 0; c < channels; ++c) o[c] = 0;
                o[cueCh] = 0.5f * (phones_.l[i] + phones_.r[i]);
                o[1 - cueCh] = 0.5f * (master_.l[i] + master_.r[i]);
            }
        } else {
            for (int i = 0; i < n; ++i, o += channels) {
                o[0] = master_.l[i];
                if (channels > 1) o[1] = master_.r[i];
                for (int c = 2; c < channels; ++c) o[c] = 0;
            }
        }
        done += n;
    }
    publish(frames, t0);
}

void Engine::publish(int frames, int64_t startNs) {
    // Callbacks arrive with jitter; the loop filter gives a steady timeline to extrapolate from.
    const double span = frames * 1e9 / sr_;
    const double predicted = clockNs_ + span, err = static_cast<double>(startNs) - predicted;
    clockNs_ = std::fabs(err) > 60e6 ? static_cast<double>(startNs) : predicted + err * 0.03;
    const int64_t heard = static_cast<int64_t>(clockNs_ + span) + outputLatencyNs.load(std::memory_order_relaxed);

    const float used = static_cast<float>(static_cast<double>(monotonicNs() - startNs) / span);
    load_ += (used - load_) * 0.05f;

    seq_.fetch_add(1, std::memory_order_acq_rel);
    std::atomic_thread_fence(std::memory_order_release);
    for (int i = 0; i <= kDecks; ++i) {
        Deck& d = decks[i];
        DeckView& v = view_.decks[i];
        if (d.takeEvents() & (1u << static_cast<int>(DeckEvent::Ended))) ++ended_[i];
        v.heardAtNs = heard;
        v.pos = d.position();
        v.slipPos = d.slipPosition();
        v.cue = d.cue();
        v.loopIn = d.loopInFrame();
        v.loopOut = d.loopOutFrame();
        v.framesPerSecond = d.audible() && !d.buffering() ? d.rate() * sr_ : 0.0;
        const double tb = d.loaded() ? d.trackBpm() : 0.0;
        v.trackBpm = tb;
        v.bpm = tb * d.cruiseRate();
        const LeaderClock c = d.clock();
        v.beat = c.valid ? c.beat : 0.0;
        v.tempo = static_cast<float>(d.synced() ? d.cruiseRate() - 1.0 : d.tempo.load(std::memory_order_relaxed));
        v.phaseError = d.lastPhaseError();
        v.levelL = i < kDecks ? strips[i].level[0] : 0;
        v.levelR = i < kDecks ? strips[i].level[1] : 0;
        v.endedCount = ended_[i];
        v.ticket = tickets_[i];
        uint32_t f = 0;
        if (d.loaded()) f |= kLoaded;
        if (d.playing()) f |= kPlaying;
        if (d.cueing()) f |= kCueing;
        if (d.looping()) f |= kLooping;
        if (d.rolling()) f |= kRolling;
        if (d.synced()) f |= kSynced;
        if (i == leader_) f |= kLeader;
        if (d.scratching()) f |= kScratching;
        if (d.reversed()) f |= kReversed;
        if (d.buffering()) f |= kBuffering;
        if (d.hasGrid()) f |= kHasGrid;
        if (d.audible()) f |= kMoving;
        v.ready = d.readyFrames();
        v.total = d.totalFrames();
        v.sourceRate = d.sourceRatio() * sr_;
        if (d.loaded() && !d.decoded()) f |= kDecoding;
        v.flags = f;
    }
    view_.masterL = masterLevel_[0];
    view_.masterR = masterLevel_[1];
    view_.limiter = limiter_.reduction();
    view_.micLevel = micLevel_;
    view_.leader = leader_;
    view_.masterBpm = freeBps_ * 60.0;
    view_.masterBeat = freeBeat_;
    view_.pads = sampler.activeMask();
    view_.load = load_;
    view_.sampleRate = static_cast<int>(sr_);
    std::atomic_thread_fence(std::memory_order_release);
    seq_.fetch_add(1, std::memory_order_acq_rel);
}

}  // namespace rille
