#include "Deck.h"

#include <ctime>

namespace rille {

namespace {
constexpr double kSpliceMs = 5.0;        // crossfade before a drum hit or loop point
constexpr double kDriftFadeMs = 9.0;     // crossfade between hits
constexpr double kDriftMinMs = 6.0;      // start looking for a splice
constexpr double kDriftMaxMs = 15.0;     // splice no matter what
constexpr double kHoldMs = 45.0;         // leave the body of a hit untouched
constexpr double kMatchMs = 14.0;        // correlation window
constexpr int64_t kJogDelayNs = 14'000'000;
constexpr double kPlatterOmega = 2.0 * kPiD * 38.0;
}  // namespace

int64_t monotonicNs() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1'000'000'000LL + ts.tv_nsec;
}

void Deck::setup(float sampleRate) {
    sr_ = sampleRate;
    if (pcm_) srRatio_ = static_cast<double>(pcm_->sampleRate()) / sr_;
    for (auto& t : tails_) t.on = false;
    inI_ = inLen_ = 0;
    rate_ = 0;
}

void Deck::swapTrack(std::shared_ptr<PcmBuffer>& pcm, std::shared_ptr<const BeatGrid>& grid,
                     std::shared_ptr<const OnsetList>& onsets, double startFrame) {
    std::swap(pcm_, pcm);
    std::swap(grid_, grid);
    std::swap(onsets_, onsets);
    srRatio_ = pcm_ ? static_cast<double>(pcm_->sampleRate()) / sr_ : 1.0;
    playing_ = moving_ = cuePreview_ = false;
    held_ = coasting_ = diverted_ = false;
    loop_ = rolling_ = loopOpen_ = false;
    loopIn_ = loopOut_ = loopBeats_ = 0;
    motor_ = 0;
    dir_ = 1;
    censor_ = false;
    lock_ = false;
    starved_ = false;
    pos_ = voice_ = slipPos_ = cue_ = startFrame;
    rate_ = 0;
    cruise_ = 1.0 + tempo.load(std::memory_order_relaxed);
    voiceRate_ = srRatio_;
    lastOnset_ = holdUntil_ = -1;
    phaseOffset_ = phaseError_ = 0;
    for (auto& t : tails_) t.on = false;
    inI_ = inLen_ = 0;
    speedGain_ = 1;
    clickEnv_ = 0;
}

int64_t Deck::trackEnd() const {
    return pcm_->complete.load(std::memory_order_acquire) ? pcm_->total.load(std::memory_order_relaxed) : INT64_MAX;
}

double Deck::quantised(double frame, double beats) const {
    if (!grid_ || !quantize.load(std::memory_order_relaxed)) return frame;
    return grid_->frameAt(std::round(grid_->beatAt(frame) / beats) * beats);
}

LeaderClock Deck::clock() const {
    LeaderClock c;
    if (!grid_ || !pcm_ || !playing() || motor_ < 1.0 || dir_ < 0) return c;
    const double p = slipPosition();
    const double r = diverted_ || held_ || coasting_ ? cruise_ * srRatio_ : rate_;
    c.valid = r > 0.0;
    c.beat = grid_->beatAt(p);
    c.beatsPerFrame = r / grid_->framesPerBeat(p);
    return c;
}

// --- voices --------------------------------------------------------------------------------------

float Deck::fadeInGain() const {
    if (inI_ >= inLen_) return 1.0f;
    float w = (static_cast<float>(inI_) + 0.5f) / static_cast<float>(inLen_);
    w = w * w * (3.0f - 2.0f * w);
    return w / std::sqrt(w * w + (1 - w) * (1 - w) + 2 * inRho_ * w * (1 - w));
}

void Deck::pushTail(int fadeFrames, float rho) {
    Tail* slot = &tails_[0];
    for (auto& t : tails_) {
        if (!t.on) {
            slot = &t;
            break;
        }
        if (t.len - t.i < slot->len - slot->i) slot = &t;
    }
    slot->on = true;
    slot->pos = voice_;
    slot->rate = voiceRate_;
    slot->i = 0;
    slot->len = std::max(8, fadeFrames);
    slot->rho = rho;
    slot->g0 = fadeInGain() * speedGain_;
}

// Fades the old voice into one that starts at newVoicePos. `rho` is how alike both signals are, which
// sets the crossfade law anywhere between equal gain and equal power.
void Deck::splice(double newVoicePos, int fadeFrames, float rho) {
    pushTail(fadeFrames, rho);
    voice_ = newVoicePos;
    inI_ = 0;
    inLen_ = std::max(8, fadeFrames);
    inRho_ = rho;
    probe_ = 0;
}

void Deck::silenceVoice() {
    if (moving_) pushTail(static_cast<int>(0.005f * sr_), 1.0f);
    moving_ = false;
    inI_ = inLen_ = 0;
    rate_ = 0;
    lock_ = false;
}

void Deck::jumpTo(double frame) {
    if (moving_) {
        pushTail(static_cast<int>(0.005f * sr_), 1.0f);
        inI_ = 0;
        inLen_ = static_cast<int>(0.001f * sr_);
        inRho_ = 1.0f;
    }
    pos_ = voice_ = frame;
    lastOnset_ = holdUntil_ = -1;
    if (loop_ && (frame < loopIn_ - 1.0 || frame >= loopOut_)) {
        loop_ = rolling_ = false;
        events_ |= 1u << static_cast<int>(DeckEvent::LoopChanged);
    }
}

// --- transport -----------------------------------------------------------------------------------

double Deck::phaseErrorAt(double frame, const LeaderClock& leader, int beats) const {
    const double period = std::min(1.0, syncMul_) * beats;
    return wrapCentered(leader.beat * syncMul_ + phaseOffset_ - grid_->beatAt(frame), period);
}

void Deck::play(const LeaderClock& leader, bool anyBeat) {
    if (!pcm_) return;
    if (cuePreview_) {
        cuePreview_ = false;
        return;
    }
    if (playing_) return;
    if (pos_ >= static_cast<double>(trackEnd()) - 1) pos_ = cue_ < static_cast<double>(trackEnd()) - 1 ? cue_ : 0;
    if (sync_ && leader.valid && grid_) {
        chooseSyncMultiplier(leader);
        phaseOffset_ = 0;
        pos_ += phaseErrorAt(pos_, leader, anyBeat ? 1 : syncBeats.load(std::memory_order_relaxed)) * grid_->framesPerBeat(pos_);
    }
    playing_ = true;
    if (!held_) {
        coasting_ = false;
        voice_ = pos_;
        if (startSec.load(std::memory_order_relaxed) <= 0.0f) motor_ = 1.0;
        if (!moving_) {
            rate_ = 0;
            inI_ = 0;
            inLen_ = static_cast<int>(0.0007f * sr_);
            inRho_ = 1.0f;
            speedGain_ = 1.0f;
        }
        moving_ = true;
    }
}

void Deck::pause() {
    if (!pcm_) return;
    cuePreview_ = false;
    if (!playing_) return;
    playing_ = false;
    if (diverted_ && !held_) {
        // A loop stays armed but the hidden slip clock stops with the platter.
        slipPos_ = pos_;
        if (!loop_) diverted_ = false;
    }
    if (held_) return;
    if (brakeSec.load(std::memory_order_relaxed) <= 0.0f) {
        motor_ = 0;
        silenceVoice();
        voice_ = pos_;
    }
}

void Deck::cueDown() {
    if (!pcm_) return;
    if (playing_ && !cuePreview_) {
        playing_ = false;
        motor_ = 0;
        coasting_ = false;
        diverted_ = false;
        if (loop_ && (cue_ < loopIn_ - 1 || cue_ >= loopOut_)) {
            loop_ = rolling_ = false;
            events_ |= 1u << static_cast<int>(DeckEvent::LoopChanged);
        }
        silenceVoice();
        pos_ = voice_ = cue_;
        return;
    }
    if (std::fabs(pos_ - cue_) > 0.004 * pcm_->sampleRate()) {
        cue_ = clampT(quantised(pos_, 1.0), 0.0, 1e15);
        pos_ = voice_ = cue_;
        events_ |= 1u << static_cast<int>(DeckEvent::CueMoved);
        return;
    }
    cuePreview_ = true;
    playing_ = true;
    motor_ = 1.0;
    pos_ = voice_ = cue_;
    rate_ = 0;
    inI_ = 0;
    inLen_ = static_cast<int>(0.0007f * sr_);
    inRho_ = 1.0f;
    speedGain_ = 1.0f;
    moving_ = true;
}

void Deck::cueUp() {
    if (!cuePreview_) return;
    cuePreview_ = false;
    playing_ = false;
    motor_ = 0;
    silenceVoice();
    pos_ = voice_ = cue_;
}

void Deck::seek(double frame, int keep) {
    if (!pcm_) return;
    const bool keepPhase = keep != 0;
    const double unit = keep == 2 ? 4.0 : 1.0;
    if (keepPhase && playing_ && grid_ && quantize.load(std::memory_order_relaxed)) {
        const double tgt = grid_->beatAt(frame);
        frame = grid_->frameAt(tgt + unit * wrapCentered((grid_->beatAt(slipPosition()) - tgt) / unit));
    }
    if (slip.load(std::memory_order_relaxed) && playing_ && keepPhase) divert();
    if (!playing_ && !held_) {
        // Stopped but still braking or spinning down: it lands there at rest, not a little further on.
        motor_ = 0;
        coasting_ = false;
        silenceVoice();
    }
    jumpTo(frame);
    if (!(slip.load(std::memory_order_relaxed) && keepPhase) && !loop_) diverted_ = false;
}

void Deck::beatJump(double beats) {
    if (!pcm_) return;
    if (loop_ && !rolling_) {
        loopMove(beats);
        return;
    }
    const double to = grid_ ? grid_->frameAt(grid_->beatAt(pos_) + beats) : pos_ + beats * 0.5 * pcm_->sampleRate();
    jumpTo(clampT(to, 0.0, static_cast<double>(std::max<int64_t>(0, pcm_->ready.load() - 1))));
}

// --- slip ----------------------------------------------------------------------------------------

void Deck::divert() {
    if (diverted_) return;
    diverted_ = true;
    slipPos_ = pos_;
}

void Deck::rejoin(bool align) {
    if (!diverted_) return;
    diverted_ = false;
    if (!playing_) return;
    if (slip.load(std::memory_order_relaxed) || rolling_ || censor_) {
        jumpTo(slipPos_);
        return;
    }
    if (align && grid_) {
        const double b = grid_->beatAt(pos_);
        const double e = wrapCentered(grid_->beatAt(slipPos_) - b);
        if (std::fabs(e) > 0.003) jumpTo(grid_->frameAt(b + e));
    }
}

// --- loops ---------------------------------------------------------------------------------------

void Deck::setLoop(double in, double out, bool active) {
    if (!pcm_ || out - in < 32.0) return;
    loopIn_ = in;
    loopOut_ = out;
    loopBeats_ = grid_ ? grid_->beatAt(out) - grid_->beatAt(in) : 0.0;
    loopOpen_ = false;
    if (active && !loop_) divert();
    if (!active && loop_) {
        loopExit();
        return;
    }
    loop_ = active;
    events_ |= 1u << static_cast<int>(DeckEvent::LoopChanged);
}

void Deck::autoLoop(double beats) {
    if (!pcm_) return;
    if (loop_ && std::fabs(loopBeats_ - beats) < 1e-4) {
        loopExit();
        return;
    }
    double in = loopIn_, out;
    if (grid_) {
        if (!loop_) {
            const double b = grid_->beatAt(pos_), unit = std::min(1.0, beats);
            // Slightly early presses belong to the next beat.
            in = quantize.load(std::memory_order_relaxed) ? grid_->frameAt(std::floor(b / unit + 0.15) * unit) : pos_;
        }
        out = grid_->frameAt(grid_->beatAt(in) + beats);
    } else {
        if (!loop_) in = pos_;
        out = in + beats * 0.5 * pcm_->sampleRate();
    }
    setLoop(in, out, true);
    if (!grid_) loopBeats_ = beats;
}

void Deck::loopIn() {
    if (!pcm_) return;
    if (loop_) loopExit();
    loopIn_ = quantised(pos_, 1.0);
    loopOut_ = 0;
    loopOpen_ = true;
    events_ |= 1u << static_cast<int>(DeckEvent::LoopChanged);
}

void Deck::loopOut() {
    if (!pcm_ || loop_ || !loopOpen_) return;
    double out = quantised(pos_, 1.0);
    if (out <= loopIn_ && grid_) out = grid_->frameAt(grid_->beatAt(loopIn_) + 1.0);
    if (out <= loopIn_) return;
    setLoop(loopIn_, out, true);
}

void Deck::loopExit() {
    if (!loop_) return;
    loop_ = false;
    rejoin(true);
    rolling_ = false;
    events_ |= 1u << static_cast<int>(DeckEvent::LoopChanged);
}

void Deck::loopResize(double factor) {
    if (!pcm_ || loopOut_ <= loopIn_) return;
    const double len = (loopOut_ - loopIn_) * factor;
    const double unit = grid_ ? grid_->framesPerBeat(loopIn_) : 0.5 * pcm_->sampleRate();
    if (len < unit / 64.0 - 1 || len > unit * 512.0 + 1) return;
    loopOut_ = loopIn_ + len;
    loopBeats_ *= factor;
    events_ |= 1u << static_cast<int>(DeckEvent::LoopChanged);
}

void Deck::loopMove(double beats) {
    if (!pcm_ || loopOut_ <= loopIn_) return;
    const double len = loopOut_ - loopIn_;
    const double in = grid_ ? grid_->frameAt(grid_->beatAt(loopIn_) + beats) : loopIn_ + beats * 0.5 * pcm_->sampleRate();
    if (in < 0) return;
    const double shift = in - loopIn_;
    loopIn_ = in;
    loopOut_ = in + len;
    if (loop_ && pos_ >= in - shift) jumpTo(pos_ + shift);
    events_ |= 1u << static_cast<int>(DeckEvent::LoopChanged);
}

void Deck::reloop() {
    if (!pcm_ || loopOut_ <= loopIn_) return;
    if (loop_) {
        loopExit();
        return;
    }
    divert();
    double to = loopIn_;
    if (playing_ && grid_ && quantize.load(std::memory_order_relaxed)) {
        const double tgt = grid_->beatAt(loopIn_);
        to = grid_->frameAt(tgt + wrapCentered(grid_->beatAt(slipPos_) - tgt));
    }
    jumpTo(to);
    loop_ = true;
    events_ |= 1u << static_cast<int>(DeckEvent::LoopChanged);
}

void Deck::rollStart(double beats) {
    if (!pcm_ || !playing_) return;
    if (loop_ && !rolling_) loopExit();
    const bool resize = rolling_;
    divert();
    rolling_ = true;
    double in = loopIn_;
    if (!resize) {
        if (grid_ && quantize.load(std::memory_order_relaxed)) {
            const double unit = std::min(1.0, beats);
            in = grid_->frameAt(std::floor(grid_->beatAt(pos_) / unit + 0.15) * unit);
        } else {
            in = pos_;
        }
    }
    const double unitFrames = grid_ ? grid_->framesPerBeat(in) : 0.5 * pcm_->sampleRate();
    loopIn_ = in;
    loopOut_ = in + beats * unitFrames;
    loopBeats_ = beats;
    loop_ = true;
    loopOpen_ = false;
    events_ |= 1u << static_cast<int>(DeckEvent::LoopChanged);
}

void Deck::rollEnd() {
    if (!rolling_) return;
    loop_ = false;
    rejoin(false);
    rolling_ = false;
    loopIn_ = loopOut_ = loopBeats_ = 0;
    events_ |= 1u << static_cast<int>(DeckEvent::LoopChanged);
}

void Deck::reverse(bool on, bool censor) {
    if (!pcm_ || (dir_ < 0) == on) return;
    if (on) {
        divert();
        censor_ = censor;
        dir_ = -1;
        if (moving_) splice(pos_, static_cast<int>(0.004f * sr_), 0.0f);
    } else {
        dir_ = 1;
        const bool jumps = censor_ || slip.load(std::memory_order_relaxed);
        if (moving_ && !jumps) splice(pos_, static_cast<int>(0.004f * sr_), 0.0f);
        rejoin(true);
        censor_ = false;
    }
    rate_ = 0;
}

void Deck::spinback() {
    if (!pcm_ || !moving_) return;
    playing_ = cuePreview_ = false;
    diverted_ = false;
    if (loop_) {
        loop_ = rolling_ = false;
        events_ |= 1u << static_cast<int>(DeckEvent::LoopChanged);
    }
    motor_ = 0;
    if (voice_ != pos_) splice(pos_, static_cast<int>(0.004f * sr_), 0.5f);
    coasting_ = true;
    coastTau_ = 0.33;
    vel_ = rate_ = -6.5 * srRatio_;
}

// --- platter -------------------------------------------------------------------------------------

void Deck::platterDown(uint32_t session) {
    if (!pcm_) return;
    jogSession_ = session;
    const int64_t now = monotonicNs() - kJogDelayNs;
    jogA_ = jogB_ = {now, 0.0, session};
    jogClock_ = now;
    if (!held_) {
        if (playing_) divert();
        held_ = true;
        coasting_ = false;
        vel_ = moving_ ? rate_ : 0.0;
        if (moving_ && voice_ != pos_) splice(pos_, static_cast<int>(0.004f * sr_), 0.6f);
        if (!moving_) {
            voice_ = pos_;
            speedGain_ = 0;
            inI_ = inLen_ = 0;
        }
        moving_ = true;
    }
    jogBase_ = pos_;
}

void Deck::platterUp() {
    if (!held_) return;
    held_ = false;
    coasting_ = true;
    if (playing_) {
        coastTau_ = 0.045;
        motor_ = 1.0;
        const bool snap = slip.load(std::memory_order_relaxed) || ((sync_ || anchored_) && grid_ && dir_ > 0);
        if (snap && diverted_) {
            const bool keep = loop_;
            rejoin(true);
            diverted_ = keep;
            coasting_ = false;
            vel_ = rate_ = cruise_ * srRatio_ * dir_;
        } else if (!loop_) {
            diverted_ = false;
        }
    } else {
        coastTau_ = 0.20;
        diverted_ = loop_;
    }
}

void Deck::trackPlatter(int n) {
    jogClock_ += static_cast<int64_t>(n * 1e9 / sr_);
    // Follow the real clock softly; callbacks arrive in bursts.
    const int64_t real = monotonicNs() - kJogDelayNs;
    const int64_t err = real - jogClock_;
    if (err > 40'000'000 || err < -40'000'000) jogClock_ = real;
    else jogClock_ += err / 64;

    while (jogB_.timeNs <= jogClock_) {
        JogEvent e{};
        if (!jog.pop(e)) break;
        if (e.session != jogSession_) continue;
        jogA_ = jogB_;
        jogB_ = e;
        // A finger at rest sends nothing, so the last known sample may be ancient.
        if (jogB_.timeNs - jogA_.timeNs > 24'000'000) jogA_.timeNs = jogB_.timeNs - 12'000'000;
    }
    double target = jogB_.frames, speed = 0.0;
    if (jogClock_ < jogB_.timeNs && jogB_.timeNs > jogA_.timeNs) {
        const double span = static_cast<double>(jogB_.timeNs - jogA_.timeNs);
        const double w = clampT(static_cast<double>(jogClock_ - jogA_.timeNs) / span, 0.0, 1.0);
        target = jogA_.frames + (jogB_.frames - jogA_.frames) * w;
        speed = (jogB_.frames - jogA_.frames) / (span * 1e-9);
    }
    const double dt = n / static_cast<double>(sr_);
    double v = vel_ * sr_;
    v += dt * (kPlatterOmega * kPlatterOmega * (jogBase_ + target - pos_) + 2.0 * kPlatterOmega * (speed - v));
    vel_ = clampT(v / sr_, -24.0 * srRatio_, 24.0 * srRatio_);
}

// --- sync ----------------------------------------------------------------------------------------

void Deck::chooseSyncMultiplier(const LeaderClock& leader) {
    const double mine = grid_->framesPerBeat(pos_) / srRatio_;  // output frames per beat at original speed
    const double ratio = leader.beatsPerFrame * mine;
    double best = 1e9;
    for (const double mul : {1.0, 0.5, 2.0}) {
        const double d = std::fabs(std::log2(ratio * mul)) + (mul == 1.0 ? 0.0 : 0.05);
        if (d < best) {
            best = d;
            syncMul_ = mul;
        }
    }
}

void Deck::setSync(bool on, const LeaderClock& leader) {
    if (on == sync_ && !on) return;
    if (!on) {
        sync_ = false;
        tempo.store(static_cast<float>(cruise_ - 1.0));
        events_ |= 1u << static_cast<int>(DeckEvent::SyncChanged);
        return;
    }
    sync_ = true;
    phaseOffset_ = 0;
    if (leader.valid && grid_ && pcm_) {
        chooseSyncMultiplier(leader);
        if (playing_ && !held_) {
            const double e = phaseErrorAt(slipPosition(), leader, syncBeats.load(std::memory_order_relaxed));
            if (std::fabs(e) > 0.004) skipBeats(e);
        }
    }
    events_ |= 1u << static_cast<int>(DeckEvent::SyncChanged);
}

// Moves by part of a bar without dropping out of a loop.
void Deck::skipBeats(double beats) {
    const double by = beats * grid_->framesPerBeat(pos_);
    if (diverted_) slipPos_ += by;
    const bool looping = loop_;
    loop_ = false;
    jumpTo(pos_ + by);
    loop_ = looping;
}

void Deck::catchUp(const LeaderClock& leader) {
    if (!sync_ || !leader.valid || !grid_ || !pcm_ || !playing_ || held_ || coasting_ || dir_ < 0) return;
    chooseSyncMultiplier(leader);
    const double e = phaseErrorAt(slipPosition(), leader);
    if (std::fabs(e) > 0.06) skipBeats(e);
}

void Deck::becomeLeader() {
    phaseOffset_ = 0;
    if (sync_) tempo.store(static_cast<float>(cruise_ - 1.0));
    seenTempo_ = tempo.load();
}

void Deck::refreshSync() {
    phaseOffset_ = 0;
    loopBeats_ = grid_ && loopOut_ > loopIn_ ? grid_->beatAt(loopOut_) - grid_->beatAt(loopIn_) : loopBeats_;
}

// --- per block -----------------------------------------------------------------------------------

void Deck::updateSpeed(int n, const LeaderClock* leader) {
    const double nudge = bend.load(std::memory_order_relaxed);
    double r;
    if (sync_ && leader && leader->valid && grid_) {
        const double p = slipPosition();
        const double fpb = grid_->framesPerBeat(p);
        r = leader->beatsPerFrame * syncMul_ * fpb;
        cruise_ = r / srRatio_;
        const bool steady = playing() && motor_ >= 1.0 && !held_ && !coasting_ && dir_ > 0;
        if (nudge != 0.0) {
            r *= 1.0 + nudge;
            if (steady)
                phaseOffset_ = wrapCentered(grid_->beatAt(p + r * n) - leader->beat * syncMul_, std::min(1.0, syncMul_));
        } else if (steady) {
            const double e = phaseErrorAt(p + r * n, *leader);
            phaseError_ = e;
            r += clampT(e * fpb / (n * 40.0), -0.03 * r, 0.03 * r);
        }
    } else {
        // Without a usable leader a synced deck keeps the tempo it had until its fader moves; the leader
        // itself obeys its fader.
        const float fader = tempo.load(std::memory_order_relaxed);
        if (!(sync_ && leader) || fader != seenTempo_) cruise_ = 1.0 + fader;
        r = cruise_ * srRatio_ * (1.0 + nudge);
    }

    seenTempo_ = tempo.load(std::memory_order_relaxed);

    if (playing_) {
        if (motor_ < 1.0) {
            const float s = startSec.load(std::memory_order_relaxed);
            motor_ = s > 0.0f ? std::min(1.0, motor_ + n / (s * static_cast<double>(sr_))) : 1.0;
        }
    } else if (motor_ > 0.0) {
        const float s = brakeSec.load(std::memory_order_relaxed);
        motor_ = s > 0.0f ? std::max(0.0, motor_ - n / (s * static_cast<double>(sr_))) : 0.0;
        if (motor_ <= 0.0 && !held_ && !coasting_) moving_ = false;
    }
    const double free = r * motor_ * dir_;

    if (diverted_ && playing_) slipPos_ += r * n;

    if (held_) {
        trackPlatter(n);
    } else if (coasting_) {
        vel_ = free + (vel_ - free) * std::exp(-n / (coastTau_ * sr_));
        if (std::fabs(vel_ - free) < 0.004 * srRatio_) {
            coasting_ = false;
            vel_ = free;
            if (!playing_ && motor_ <= 0.0) moving_ = false;
        }
    } else {
        vel_ = free;
    }
}

float Deck::similarity(double a, double b) const {
    const int16_t* low = pcm_->low();
    const int64_t have = pcm_->lowFrames();
    const int w = static_cast<int>(kMatchMs * 0.001 * pcm_->sampleRate() / PcmBuffer::kLowDecim);
    const int64_t ia = static_cast<int64_t>(a / PcmBuffer::kLowDecim), ib = static_cast<int64_t>(b / PcmBuffer::kLowDecim);
    if (ia < 0 || ib < 0 || ia + w > have || ib + w > have) return 0.0f;
    float xy = 0, xx = 1, yy = 1;
    for (int k = 0; k < w; ++k) {
        const float x = low[ia + k], y = low[ib + k];
        xy += x * y;
        xx += x * x;
        yy += y * y;
    }
    return clampT(xy / std::sqrt(xx * yy), 0.0f, 1.0f);
}

// Finds the voice position in [lo, hi] whose waveform best continues the current voice.
double Deck::bestMatch(double lo, double hi, double q, float* rhoOut) const {
    (void)q;
    const int d = PcmBuffer::kLowDecim;
    const int16_t* low = pcm_->low();
    const int64_t have = pcm_->lowFrames();
    const int w = static_cast<int>(kMatchMs * 0.001 * pcm_->sampleRate() / d);
    const int64_t ref = static_cast<int64_t>(voice_ / d);
    const int64_t from = std::max<int64_t>(0, static_cast<int64_t>(lo / d));
    const int64_t to = static_cast<int64_t>(hi / d);
    *rhoOut = 0.0f;
    if (ref < 0 || ref + w > have || to + w > have || to < from) return clampT((lo + hi) * 0.5, lo, hi);

    float xx = 1.0f;
    for (int k = 0; k < w; ++k) xx += static_cast<float>(low[ref + k]) * low[ref + k];
    float best = -2.0f;
    int64_t at = from;
    for (int64_t g = from; g <= to; ++g) {
        float xy = 0, yy = 1;
        const int16_t *x = low + ref, *y = low + g;
        for (int k = 0; k < w; ++k) {
            const float fx = x[k], fy = y[k];
            xy += fx * fy;
            yy += fy * fy;
        }
        const float rho = xy / std::sqrt(xx * yy);
        if (rho > best) {
            best = rho;
            at = g;
        }
    }
    *rhoOut = clampT(best, 0.0f, 1.0f);

    // Refine to the sample on the full-rate signal.
    const PcmView v = pcm_->view();
    const int64_t a = static_cast<int64_t>(voice_);
    const int64_t centre = a + (at - ref) * d;
    constexpr int kWin = 288;
    if (a < 0 || centre < d || centre + d + kWin > v.frames || a + kWin > v.frames) return static_cast<double>(centre);
    float bestF = -1e30f;
    int bestLag = 0;
    for (int lag = -d + 1; lag < d; ++lag) {
        const int16_t *x = v.data + a * 2, *y = v.data + (centre + lag) * 2;
        float xy = 0, yy = 1;
        for (int k = 0; k < kWin; ++k) {
            const float fx = static_cast<float>(x[2 * k] + x[2 * k + 1]), fy = static_cast<float>(y[2 * k] + y[2 * k + 1]);
            xy += fx * fy;
            yy += fy * fy;
        }
        const float s = xy / std::sqrt(yy);
        if (s > bestF) {
            bestF = s;
            bestLag = lag;
        }
    }
    return static_cast<double>(centre + bestLag) + (voice_ - std::floor(voice_));
}

void Deck::handleLoop(int& m, double r, double q) {
    const double len = loopOut_ - loopIn_;
    if (len < 16.0) return;
    // The crossfade ends exactly on the loop point, so the hit that opens the loop keeps its attack.
    const double lead = std::min(kSpliceMs * 0.001 * sr_ * std::fabs(r), len * 0.25);
    const int fade = static_cast<int>(lead / std::fabs(r));
    if (r > 0) {
        const double limit = loopOut_ - lead;
        if (pos_ >= limit) {
            const double to = pos_ - len * std::max(1.0, std::floor((pos_ - (loopIn_ - lead)) / len));
            double voice = to;
            if (lock_ && to < loopIn_) voice = loopIn_ - q * (loopIn_ - to) / r;
            splice(voice, fade, similarity(voice_, voice));
            pos_ = to;
            lastOnset_ = to < loopIn_ ? loopIn_ : -1;
            holdUntil_ = loopIn_ + kHoldMs * 0.001 * pcm_->sampleRate();
        } else {
            // Compared as doubles: a record that barely turns is billions of frames away.
            m = static_cast<int>(std::min<double>(m, std::max(1.0, std::ceil((limit - pos_) / r))));
        }
    } else if (r < 0 && pos_ <= loopIn_ + lead) {
        const double to = pos_ + len;
        splice(to, fade, similarity(voice_, to));
        pos_ = to;
    }
}

// Key lock. Two rules keep it tight: right before every drum hit the voice is put back exactly on the
// nominal timeline, so hits play untouched and on time; in between, drift is folded back by jumping
// to the most similar waveform nearby. A voice may never run into a hit early nor jump over one,
// because either would be heard as a double or missing hit.
void Deck::handleStretch(int& m, double r, double q) {
    const double srcSr = pcm_->sampleRate();
    const int fade = static_cast<int>(kSpliceMs * 0.001 * sr_);
    const double guard = 0.0015 * srcSr;

    double next = 1e18;
    if (onsets_ && !onsets_->empty()) {
        auto it = std::lower_bound(onsets_->begin(), onsets_->end(), static_cast<int32_t>(pos_ + 1.0));
        if (it != onsets_->end() && static_cast<double>(*it) == lastOnset_) ++it;
        if (it != onsets_->end()) next = *it;
    }
    if (loop_ && loopOut_ > pos_ && loopOut_ != lastOnset_) next = std::min(next, loopOut_);

    if (next < 1e17) {
        const double nominal = (next - pos_) / r - fade;
        const double early = (next - guard - voice_) / q - fade;
        const double due = std::min(nominal, early);
        if (due <= 0.5) {
            const double k = (next - pos_) / r;  // output frames until the hit
            const double miss = voice_ + q * k - next;
            if (std::fabs(miss) > 0.0002 * srcSr) {
                const double exact = next - q * k, tol = std::min(0.0005 * srcSr, std::fabs(miss) * 0.4);
                float rho = 0;
                const double to = clampT(bestMatch(exact - tol, exact + tol, q, &rho), exact - tol, exact + tol);
                splice(to, clampT(static_cast<int>(k), 24, fade), similarity(voice_, to));
            }
            lastOnset_ = next;
            holdUntil_ = next + kHoldMs * 0.001 * srcSr;
        } else {
            m = std::min(m, std::max(1, static_cast<int>(std::ceil(due))));
        }
    }

    if (inI_ < inLen_) return;
    const double drift = r > q ? pos_ - voice_ : voice_ - pos_;  // positive while falling behind
    const double dMin = kDriftMinMs * 0.001 * srcSr, dMax = kDriftMaxMs * 0.001 * srcSr;
    if (drift < dMin || (pos_ < holdUntil_ && drift < dMax)) return;
    if (drift < dMax && (++probe_ % 3) != 0) return;
    double lo = r > q ? pos_ : pos_ - dMax, hi = r > q ? pos_ + dMax : pos_;
    if (r > q) hi = std::min(hi, next - guard - q * fade * 2.0);
    else if (lastOnset_ >= 0 && lastOnset_ < pos_) lo = std::max(lo, lastOnset_ + 0.030 * srcSr);
    if (hi - lo < 0.001 * srcSr) return;
    float rho = 0;
    const double to = clampT(bestMatch(lo, hi, q, &rho), lo, hi);
    if (rho > 0.88f || drift >= dMax) splice(to, static_cast<int>(kDriftFadeMs * 0.001 * sr_), rho);
}

void Deck::renderVoices(StereoBlock& out, int at, int n, double r0, double rs, double q0, double qs) {
    const PcmView view = pcm_->view();
    float *l = out.l + at, *r = out.r + at;
    voice_ = readVarispeed(view, voice_, q0, qs, l, r, n);
    if (inI_ < inLen_) {
        for (int i = 0; i < n; ++i) {
            const float g = fadeInGain();
            l[i] *= g;
            r[i] *= g;
            if (inI_ < inLen_) ++inI_;
        }
    }
    (void)r0;
    (void)rs;
}

void Deck::render(int n, const LeaderClock* leader, StereoBlock& out) {
    if (!pcm_) {
        out.clear(n);
        return;
    }
    const double clickFrom = pos_;
    const bool wasMoving = moving_;
    airtime_ = playing() ? airtime_ + n : 0;
    if (moving_) {
        updateSpeed(n, leader);
    } else if (sync_ && leader) {
        if (leader->valid && grid_) {
            chooseSyncMultiplier(*leader);
            cruise_ = leader->beatsPerFrame * syncMul_ * grid_->framesPerBeat(pos_) / srRatio_;
        }
    } else {
        cruise_ = 1.0 + tempo.load(std::memory_order_relaxed);
    }

    starved_ = false;
    if (moving_ && wasMoving) {
        const bool steady = playing_ && motor_ >= 1.0 && !held_ && !coasting_ && dir_ > 0;
        const float shift = keyShift.load(std::memory_order_relaxed);
        const double pitch = shift == 0.0f ? 1.0 : std::pow(2.0, shift / 12.0);
        const double r1 = vel_;
        double q = r1;
        if (steady) q = (keylock.load(std::memory_order_relaxed) ? srRatio_ : r1) * pitch;
        const bool lock = steady && std::fabs(q - r1) > 1e-7 * srRatio_;
        if (lock_ && !lock && voice_ != pos_) splice(pos_, static_cast<int>(kSpliceMs * 0.001 * sr_), similarity(voice_, pos_));
        lock_ = lock;

        const bool ramp = !lock && rate_ != 0.0;
        double r0 = ramp ? rate_ : r1;
        const double rs = ramp ? (r1 - r0) / n : 0.0;

        const bool complete = pcm_->complete.load(std::memory_order_acquire);
        const double limit = static_cast<double>(pcm_->ready.load(std::memory_order_acquire));
        int done = 0;
        while (done < n) {
            int m = n - done;
            if (loop_ && !held_ && r1 != 0.0) handleLoop(m, r1, q);
            if (lock_) handleStretch(m, r1, q);
            if (!complete && pos_ + std::fabs(r1) * m + 256 > limit) {
                starved_ = true;
                break;
            }
            if (complete && r1 > 0 && pos_ >= limit && !held_) {
                playing_ = cuePreview_ = moving_ = coasting_ = false;
                motor_ = 0;
                pos_ = voice_ = limit;
                events_ |= 1u << static_cast<int>(DeckEvent::Ended);
                break;
            }
            if (r1 < 0 && pos_ < -0.25 * pcm_->sampleRate() && !held_) {
                playing_ = moving_ = coasting_ = false;
                motor_ = 0;
                dir_ = 1;
                diverted_ = censor_ = false;
                pos_ = voice_ = 0;
                break;
            }
            renderVoices(out, done, m, r0, rs, lock ? q : r0, lock ? 0.0 : rs);
            if (lock) pos_ += r1 * m;
            else pos_ = voice_;
            r0 += rs * m;
            done += m;
        }
        if (done < n) {
            std::memset(out.l + done, 0, sizeof(float) * (n - done));
            std::memset(out.r + done, 0, sizeof(float) * (n - done));
        }
        voiceRate_ = lock ? q : r1;
        rate_ = r1;

        // A stopped record is silent: fade towards zero speed instead of holding a DC level.
        const float want = lock || steady ? 1.0f : clampT(static_cast<float>(std::fabs(r1) / srRatio_) * 28.0f, 0.0f, 1.0f);
        if (want < 1.0f || speedGain_ < 1.0f) {
            applyGainRamp(out, speedGain_, (want - speedGain_) / static_cast<float>(n), n);
            speedGain_ = want;
        }
    } else {
        out.clear(n);
        if (!moving_) rate_ = 0;
    }

    const PcmView view = pcm_->view();
    for (auto& t : tails_) {
        if (!t.on) continue;
        alignas(16) float tl[kBlock], tr[kBlock];
        const int m = std::min(n, t.len - t.i);
        t.pos = readVarispeed(view, t.pos, t.rate, 0.0, tl, tr, m);
        for (int i = 0; i < m; ++i) {
            float w = (static_cast<float>(t.i + i) + 0.5f) / static_cast<float>(t.len);
            w = w * w * (3.0f - 2.0f * w);
            const float g = t.g0 * (1 - w) / std::sqrt(w * w + (1 - w) * (1 - w) + 2 * t.rho * w * (1 - w));
            out.l[i] += tl[i] * g;
            out.r[i] += tr[i] * g;
        }
        t.i += m;
        if (t.i >= t.len) t.on = false;
    }

    if (click.load(std::memory_order_relaxed)) clickTrack(out, n, clickFrom, pos_);
}

void Deck::clickTrack(StereoBlock& out, int n, double from, double to) {
    int start = 0;
    if (grid_ && playing_ && to > from) {
        const double b0 = grid_->beatAt(from), b1 = grid_->beatAt(to);
        const double next = std::ceil(b0);
        if (next < b1) {
            start = static_cast<int>((next - b0) / (b1 - b0) * n);
            clickEnv_ = 0.55f;
            clickPhase_ = 0;
            clickFreq_ = (static_cast<int64_t>(next) & 3) == 0 ? 1760.0f : 1175.0f;
        }
    }
    const float decay = std::exp(-1.0f / (0.012f * sr_)), step = 2.0f * kPi * clickFreq_ / sr_;
    for (int i = start; i < n && clickEnv_ > 1e-4f; ++i) {
        const float s = std::sin(clickPhase_) * clickEnv_;
        clickPhase_ += step;
        if (clickPhase_ > 2 * kPi) clickPhase_ -= 2 * kPi;
        clickEnv_ *= decay;
        out.l[i] += s;
        out.r[i] += s;
    }
}

}  // namespace rille
