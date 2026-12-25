#pragma once

#include "../dsp/Filters.h"

namespace rille {

enum class FxType : int { Echo, PingPong, Dub, Reverb, Flanger, Phaser, Sweep, Gate, Roll, Crush, Drive, Noise, Count };

struct FxClock {
    double beat = 0.0;  // at the first frame of the block
    double beatsPerFrame = 120.0 / 60.0 / 48000.0;
};

struct FxParams {
    FxType type = FxType::Echo;
    bool on = false;
    float amount = 0.5f;  // the X axis of the pad: feedback, resonance, duty...
    float wet = 0.5f;     // the Y axis
    double beats = 0.5;
};

// One effect instance on one channel. Echo-type effects keep ringing after they are switched off.
class FxVoice {
public:
    void setup(float sampleRate);
    void process(const FxParams& p, const FxClock& c, StereoBlock& b, int n);
    bool idle() const { return !running_; }

private:
    static constexpr int kSize = 1 << 17;
    static constexpr int kMask = kSize - 1;

    void restart(FxType type);
    void delayFx(const FxParams& p, const FxClock& c, StereoBlock& b, int n);
    void reverb(const FxParams& p, StereoBlock& b, int n);
    void flanger(const FxParams& p, const FxClock& c, StereoBlock& b, int n);
    void phaser(const FxParams& p, const FxClock& c, StereoBlock& b, int n);
    void sweep(const FxParams& p, const FxClock& c, StereoBlock& b, int n);
    void gate(const FxParams& p, const FxClock& c, StereoBlock& b, int n);
    void roll(const FxParams& p, const FxClock& c, StereoBlock& b, int n);
    void crush(const FxParams& p, StereoBlock& b, int n);
    void drive(const FxParams& p, StereoBlock& b, int n);
    void noise(const FxParams& p, StereoBlock& b, int n);
    float read(const float* line, double delay) const;

    struct FreeDeleter {
        void operator()(float* p) const { std::free(p); }
    };
    std::unique_ptr<float[], FreeDeleter> l_, r_;
    float sr_ = 48000.0f;
    FxType type_ = FxType::Count;
    bool running_ = false;
    int w_ = 0;
    int64_t written_ = 0;
    Smooth send_{0, 0, 5}, wet_{0, 0, 12}, amount_{0, 0, 20};
    double tapA_ = 0, tapB_ = 0;
    float tapMix_ = 1.0f;
    float loL_ = 0, loR_ = 0, hiL_ = 0, hiR_ = 0;
    float quiet_ = 0;
    float ap_[2][6] = {};
    float fb_[2] = {};
    float svf_[2][2] = {};
    float damp_[8] = {};
    int fdnW_ = 0;
    float gateEnv_ = 1.0f;
    double rollLen_ = 0, rollPos_ = 0;
    int64_t rollRec_ = 0;
    float holdL_ = 0, holdR_ = 0, holdPhase_ = 1.0f;
    Xorshift rng_;
    double wow_ = 0;
};

class FxUnit {
public:
    static constexpr int kChannels = 6;  // four decks, sampler, master
    std::atomic<int> type{0};
    std::atomic<bool> on{false};
    std::atomic<float> amount{0.5f};
    std::atomic<float> wet{0.5f};
    std::atomic<float> beats{0.5f};
    std::atomic<uint32_t> mask{0};

    void setup(float sampleRate) {
        for (auto& v : voices_) v.setup(sampleRate);
    }
    FxParams params() const {
        FxParams p;
        p.type = static_cast<FxType>(clampT(type.load(std::memory_order_relaxed), 0, static_cast<int>(FxType::Count) - 1));
        p.on = on.load(std::memory_order_relaxed);
        p.amount = amount.load(std::memory_order_relaxed);
        p.wet = wet.load(std::memory_order_relaxed);
        p.beats = beats.load(std::memory_order_relaxed);
        return p;
    }
    void process(int channel, const FxClock& c, StereoBlock& b, int n) {
        FxParams p = params();
        p.on = p.on && (mask.load(std::memory_order_relaxed) >> channel & 1u);
        FxVoice& v = voices_[channel];
        if (!p.on && v.idle()) return;
        v.process(p, c, b, n);
    }

private:
    std::array<FxVoice, kChannels> voices_;
};

}  // namespace rille
