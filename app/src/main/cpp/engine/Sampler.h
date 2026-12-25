#pragma once

#include "Fx.h"
#include "PcmBuffer.h"

namespace rille {

enum class PadMode : int { OneShot, Hold, Loop };

class Sampler {
public:
    static constexpr int kSlots = 32;

    struct Slot {
        std::shared_ptr<PcmBuffer> pcm;
        std::atomic<float> gain{1.0f};
        std::atomic<int> mode{0};
        std::atomic<float> bpm{0.0f};  // > 0: loops follow the master tempo
        double pos = 0;
        bool on = false, armed = false;
        float env = 0, envTarget = 0;
        double tailPos = 0;
        float tailEnv = 0;
    };

    std::array<Slot, kSlots> slots;
    std::atomic<bool> quantize{true};

    void setup(float sampleRate) { sr_ = sampleRate; }

    void swap(int i, std::shared_ptr<PcmBuffer>& pcm) {
        Slot& s = slots[i];
        std::swap(s.pcm, pcm);
        s.on = s.armed = false;
        s.env = s.tailEnv = 0;
    }

    void trigger(int i, bool clockRunning) {
        Slot& s = slots[i];
        if (!s.pcm) return;
        const auto mode = static_cast<PadMode>(s.mode.load(std::memory_order_relaxed));
        if (mode == PadMode::Loop && (s.on || s.armed)) {
            s.armed = false;
            s.envTarget = 0;
            return;
        }
        if (mode == PadMode::Loop && clockRunning && quantize.load(std::memory_order_relaxed)) {
            s.armed = true;
            return;
        }
        start(s);
    }
    void release(int i) {
        Slot& s = slots[i];
        if (static_cast<PadMode>(s.mode.load(std::memory_order_relaxed)) == PadMode::Hold) s.envTarget = 0;
    }
    void stopAll() {
        for (auto& s : slots) {
            s.armed = false;
            s.envTarget = 0;
        }
    }
    uint32_t activeMask() const {
        uint32_t m = 0;
        for (int i = 0; i < kSlots; ++i)
            if (slots[i].on || slots[i].armed) m |= 1u << i;
        return m;
    }

    bool process(const FxClock& c, StereoBlock& out, int n) {
        bool any = false;
        const bool beat = std::floor(c.beat) != std::floor(c.beat + c.beatsPerFrame * n);
        const float step = 1.0f / (0.004f * sr_);
        for (auto& s : slots) {
            if (s.armed && beat) {
                s.armed = false;
                start(s);
            }
            if (!s.pcm || (!s.on && s.tailEnv <= 0)) continue;
            if (!any) out.clear(n);
            any = true;
            const PcmView v = s.pcm->view();
            const bool loop = static_cast<PadMode>(s.mode.load(std::memory_order_relaxed)) == PadMode::Loop;
            double rate = static_cast<double>(s.pcm->sampleRate()) / sr_;
            const float bpm = s.bpm.load(std::memory_order_relaxed);
            if (loop && bpm > 0) rate *= clampT(c.beatsPerFrame * sr_ * 60.0 / bpm, 0.5, 2.0);
            const float g = s.gain.load(std::memory_order_relaxed);
            alignas(16) float l[kBlock], r[kBlock];
            if (s.on) {
                s.pos = readVarispeed(v, s.pos, rate, 0, l, r, n);
                for (int i = 0; i < n; ++i) {
                    s.env += clampT(s.envTarget - s.env, -step, step * 6);
                    out.l[i] += l[i] * s.env * g;
                    out.r[i] += r[i] * s.env * g;
                }
                if (s.pos >= static_cast<double>(v.frames)) {
                    if (loop) s.pos -= static_cast<double>(v.frames);
                    else s.on = false;
                }
                if (s.envTarget <= 0 && s.env <= 0) s.on = false;
            }
            if (s.tailEnv > 0) {
                s.tailPos = readVarispeed(v, s.tailPos, rate, 0, l, r, n);
                for (int i = 0; i < n; ++i) {
                    s.tailEnv = std::max(0.0f, s.tailEnv - step);
                    out.l[i] += l[i] * s.tailEnv * g;
                    out.r[i] += r[i] * s.tailEnv * g;
                }
            }
        }
        return any;
    }

private:
    static void start(Slot& s) {
        if (s.on) {
            s.tailPos = s.pos;
            s.tailEnv = s.env;
        }
        s.pos = 0;
        s.env = 0;
        s.envTarget = 1;
        s.on = true;
    }
    float sr_ = 48000.0f;
};

}  // namespace rille
