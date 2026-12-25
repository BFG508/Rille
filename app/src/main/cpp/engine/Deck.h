#pragma once

#include "../dsp/SpscRing.h"
#include "BeatGrid.h"
#include "PcmBuffer.h"

namespace rille {

using OnsetList = std::vector<int32_t>;

struct LeaderClock {
    bool valid = false;
    double beat = 0.0;           // at the end of the current block
    double beatsPerFrame = 0.0;  // output frames
};

struct JogEvent {
    int64_t timeNs;
    double frames;     // cumulative platter travel since touch-down, in source frames
    uint32_t session;  // one per touch, so late samples of a previous touch are ignored
};

enum class DeckEvent : int { Ended = 1, CueMoved = 2, LoopChanged = 3, SyncChanged = 4 };

// One player. Everything below "audio thread" is only ever touched from the audio callback; the
// atomics are written by whoever moves a control.
class Deck {
public:
    // --- continuous parameters -------------------------------------------------------------------
    std::atomic<float> tempo{0.0f};     // fader, e.g. 0.04 = +4 %
    std::atomic<float> keyShift{0.0f};  // semitones
    std::atomic<float> bend{0.0f};      // temporary speed offset (ratio)
    std::atomic<float> startSec{0.0f};
    std::atomic<float> brakeSec{0.0f};
    std::atomic<bool> keylock{true};
    std::atomic<bool> slip{false};
    std::atomic<bool> quantize{true};
    std::atomic<bool> click{false};
    std::atomic<int> syncBeats{4};  // what sync lines up when a deck starts: 1 = beats, 4 = whole bars

    void setup(float sampleRate);

    // --- audio thread ----------------------------------------------------------------------------
    void swapTrack(std::shared_ptr<PcmBuffer>& pcm, std::shared_ptr<const BeatGrid>& grid,
                   std::shared_ptr<const OnsetList>& onsets, double startFrame);
    void swapGrid(std::shared_ptr<const BeatGrid>& grid) { std::swap(grid_, grid); refreshSync(); }
    void swapOnsets(std::shared_ptr<const OnsetList>& onsets) {
        std::swap(onsets_, onsets);
        lastOnset_ = -1;
    }

    // `anyBeat` skips bar alignment: a hot cue has to sound where the finger put it.
    void play(const LeaderClock& leader, bool anyBeat = false);
    void pause();
    void cueDown();
    void cueUp();
    void setCue(double frame) { cue_ = frame; }
    void seek(double frame, int keep);  // keep: 0 exactly there, 1 on the beat, 2 on the same beat of the bar
    void beatJump(double beats);
    void autoLoop(double beats);
    void setLoop(double in, double out, bool active);
    void loopIn();
    void loopOut();
    void loopExit();
    void loopResize(double factor);
    void loopMove(double beats);
    void reloop();
    void rollStart(double beats);
    void rollEnd();
    void reverse(bool on, bool censor);
    void spinback();
    void platterDown(uint32_t session);
    void platterUp();
    void setSync(bool on, const LeaderClock& leader);
    void slipRelease() { rejoin(false); }
    void becomeLeader();
    // Called when another deck takes the lead: what was corrected by ear between two decks stays corrected.
    void rebase(bool led, double offset, double mul) { phaseOffset_ = led ? -offset / mul : phaseOffset_ - offset * syncMul_ / mul; }
    // After the leader or a grid changed: takes the nearest beat at once when far off, glides when close.
    void catchUp(const LeaderClock& leader);
    // True while another deck is locked to this one: scratches must land back on the beat.
    void setAnchored(bool v) { anchored_ = v; }

    // Computes this block's speed, then renders it.
    void render(int n, const LeaderClock* leader, StereoBlock& out);

    SpscRing<JogEvent> jog{256};

    bool loaded() const { return pcm_ != nullptr; }
    bool playing() const { return playing_ && !cuePreview_; }
    bool audible() const { return moving_; }
    bool synced() const { return sync_; }
    bool hasGrid() const { return grid_ != nullptr; }
    bool looping() const { return loop_; }
    bool rolling() const { return rolling_; }
    bool scratching() const { return held_; }
    bool buffering() const { return starved_; }
    bool cueing() const { return cuePreview_; }
    bool reversed() const { return dir_ < 0; }
    bool locking() const { return lock_; }
    double position() const { return pos_; }
    double slipPosition() const { return diverted_ ? slipPos_ : pos_; }
    double rate() const { return rate_; }            // source frames per output frame
    double sourceRatio() const { return srRatio_; }  // rate at original speed
    double cue() const { return cue_; }
    double loopInFrame() const { return loopIn_; }
    double loopOutFrame() const { return loopOut_; }
    double syncMultiplier() const { return syncMul_; }
    double phaseOffset() const { return phaseOffset_; }
    int64_t airtime() const { return airtime_; }  // output frames since it started
    // Speed the deck runs at when nobody is touching it.
    double cruiseRate() const { return cruise_; }
    double trackBpm() const {
        return grid_ ? 60.0 * pcm_->sampleRate() / grid_->framesPerBeat(clampT(pos_, 0.0, 1e15)) : 0.0;
    }
    LeaderClock clock() const;
    double readyFrames() const { return pcm_ ? static_cast<double>(pcm_->ready.load(std::memory_order_acquire)) : 0.0; }
    double totalFrames() const { return pcm_ ? static_cast<double>(pcm_->total.load(std::memory_order_acquire)) : 0.0; }
    bool decoded() const { return pcm_ && pcm_->complete.load(std::memory_order_acquire); }
    float lastPhaseError() const { return static_cast<float>(phaseError_); }
    uint32_t takeEvents() {
        const uint32_t e = events_;
        events_ = 0;
        return e;
    }

private:
    struct Tail {
        bool on = false;
        double pos = 0, rate = 0;
        int i = 0, len = 1;
        float rho = 0, g0 = 1;
    };

    void updateSpeed(int n, const LeaderClock* leader);
    void trackPlatter(int n);
    void jumpTo(double frame);
    void skipBeats(double beats);
    void splice(double newVoicePos, int fadeFrames, float rho);
    void pushTail(int fadeFrames, float rho);
    void silenceVoice();
    float fadeInGain() const;
    void renderVoices(StereoBlock& out, int at, int n, double r0, double rs, double q0, double qs);
    void handleLoop(int& m, double r, double q);
    void handleStretch(int& m, double r, double q);
    double bestMatch(double lo, double hi, double q, float* rhoOut) const;
    float similarity(double a, double b) const;
    double quantised(double frame, double beats) const;
    void divert();
    void rejoin(bool align);
    void refreshSync();
    void chooseSyncMultiplier(const LeaderClock& leader);
    double phaseErrorAt(double frame, const LeaderClock& leader, int beats = 1) const;
    void clickTrack(StereoBlock& out, int n, double from, double to);
    int64_t trackEnd() const;

    float sr_ = 48000.0f;
    double srRatio_ = 1.0;
    std::shared_ptr<PcmBuffer> pcm_;
    std::shared_ptr<const BeatGrid> grid_;
    std::shared_ptr<const OnsetList> onsets_;

    bool playing_ = false, moving_ = false, cuePreview_ = false;
    double pos_ = 0, slipPos_ = 0, cue_ = 0;
    double voice_ = 0;  // where the audible voice reads; differs from pos_ while key lock stretches
    double rate_ = 0, cruise_ = 1;
    double motor_ = 0;
    float seenTempo_ = 0;
    int dir_ = 1;
    bool censor_ = false;
    float speedGain_ = 1;

    bool lock_ = false;
    double voiceRate_ = 1, lastOnset_ = -1, holdUntil_ = -1;
    int probe_ = 0;

    bool diverted_ = false;
    bool loop_ = false, rolling_ = false;
    double loopIn_ = 0, loopOut_ = 0, loopBeats_ = 0;
    bool loopOpen_ = false;

    bool held_ = false, coasting_ = false;
    double vel_ = 0, coastTau_ = 0.05;
    double jogBase_ = 0;
    JogEvent jogA_{0, 0, 0}, jogB_{0, 0, 0};
    int64_t jogClock_ = 0;
    uint32_t jogSession_ = 0;
    bool anchored_ = false, starved_ = false;

    bool sync_ = false;
    double syncMul_ = 1, phaseOffset_ = 0, phaseError_ = 0;
    int64_t airtime_ = 0;

    std::array<Tail, 3> tails_;
    int inI_ = 0, inLen_ = 0;
    float inRho_ = 0;

    float clickEnv_ = 0, clickPhase_ = 0, clickFreq_ = 0;
    uint32_t events_ = 0;
};

int64_t monotonicNs();

}  // namespace rille
