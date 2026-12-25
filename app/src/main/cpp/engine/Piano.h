#pragma once

#include "../dsp/Common.h"

#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>

namespace rille {

enum class PianoSound : int { Grand, Electric, Organ, Synth, Count };

// A digital piano without samples: every note is a bank of damped oscillators, two per harmonic, like the paired
// strings of the real thing. Nothing is loaded or allocated, and pitch is exact at any sample rate.
class Piano {
public:
    static constexpr int kLow = 21, kHigh = 108;  // the 88 keys, as MIDI notes
    static constexpr int kVoices = 16;

    std::atomic<int> sound{0};
    std::atomic<bool> sustain{false};

    void setup(float sampleRate) {
        sr_ = sampleRate;
        for (Voice& v : voices_) v.on = false;
    }

    void down(int note, float velocity) {
        if (note < kLow || note > kHigh) return;
        int busy = 0;
        Voice* oldest = nullptr;
        for (Voice& v : voices_) {
            if (!v.on) continue;
            if (v.note == note) damp(v, 0.03f);  // struck again: the old sound hides under the new one
            if (v.dying) continue;
            ++busy;
            if (!oldest || v.born < oldest->born) oldest = &v;
        }
        if (busy >= kVoices - 4 && oldest) damp(*oldest, 0.02f);
        Voice* free = nullptr;
        for (Voice& v : voices_) {
            if (!v.on) {
                free = &v;
                break;
            }
            if (!free || v.level < free->level) free = &v;
        }
        strike(*free, note, clampT(velocity, 0.05f, 1.0f));
    }
    void up(int note) {
        for (Voice& v : voices_)
            if (v.on && v.note == note) v.held = false;
    }
    void stopAll() {
        for (Voice& v : voices_)
            if (v.on) damp(v, 0.03f);
    }

    // Adds to `out`. False when there was nothing to add.
    bool process(StereoBlock& out, int n) {
        const bool pedal = sustain.load(std::memory_order_relaxed);
        bool any = false;
        for (Voice& v : voices_) {
            if (!v.on) continue;
            any = true;
            render(v, pedal, out, n);
        }
        return any;
    }

private:
    static constexpr int kPartials = 64;

    struct Voice {
        alignas(16) float re[kPartials], im[kPartials], c[kPartials], s[kPartials], l[kPartials], r[kPartials];
        int count = 0, note = 0;
        uint32_t born = 0, seed = 1;
        PianoSound sound = PianoSound::Grand;
        bool on = false, held = false, dying = false;
        float level = 0, rise = 1, release = 1;  // the damper, moved once per block
        float knock = 0, knockFall = 0, knockLow = 0, knockTone = 0;
        float recent = 0;  // how loud it has been lately
    };

    void damp(Voice& v, float seconds) {
        v.dying = true;
        v.held = false;
        v.release = std::exp(-6.9f * kBlock / (seconds * sr_));
    }

    void add(Voice& v, double hz, double amp, double tau, double pan) {
        if (v.count >= kPartials || hz > std::min(sr_ * 0.45, 14000.0) || amp <= 0) return;
        const double w = 2.0 * kPiD * hz / sr_, fall = tau > 0 ? std::exp(-1.0 / (tau * sr_)) : 1.0;
        const int k = v.count++;
        v.re[k] = 1;
        v.im[k] = 0;
        v.c[k] = static_cast<float>(std::cos(w) * fall);
        v.s[k] = static_cast<float>(std::sin(w) * fall);
        v.l[k] = static_cast<float>(amp * std::sqrt(0.5 - 0.5 * pan));
        v.r[k] = static_cast<float>(amp * std::sqrt(0.5 + 0.5 * pan));
    }

    void strike(Voice& v, int note, float velocity) {
        const double f = 440.0 * std::exp2((note - 69) / 12.0), vel = velocity, place = clampT((note - 64) / 60.0, -0.6, 0.6);
        v.count = 0;
        v.note = note;
        v.born = ++count_;
        v.seed = count_ * 2654435761u | 1u;
        v.sound = static_cast<PianoSound>(clampT(sound.load(std::memory_order_relaxed), 0, static_cast<int>(PianoSound::Count) - 1));
        v.held = v.on = true;
        v.dying = false;
        v.level = 0;
        v.recent = 1;
        v.knock = 0;
        double attack = 0.0015, release = 0.18, loud = 0.2 * std::pow(vel, 1.2);
        switch (v.sound) {
            case PianoSound::Grand: {
                // Stiff strings sound a little sharp the higher the harmonic, and a harder blow wakes more of them.
                const double stiff = 0.00022 * std::exp2(std::max(-1.0, (note - 48) / 9.0));
                const double bright = (900.0 + 3600.0 * vel * vel) * std::exp2((note - 60) / 40.0);
                const double tau = 5.0 * std::exp2((60 - note) / 18.0);
                for (int k = 1; k <= kPartials / 2; ++k) {
                    const double hz = k * f * std::sqrt((1 + stiff * k * k) / (1 + stiff));
                    const double struck = 0.12 + std::fabs(std::sin(k * kPiD / 7.7));
                    const double amp = struck * std::exp(-hz / bright) / std::pow(k, 0.55);
                    const double fade = tau / (1 + 0.22 * (k - 1));
                    add(v, hz * 0.99988, amp, fade * 0.35, place - 0.25);  // speaks first
                    add(v, hz * 1.00012, amp * 0.55, fade, place + 0.25);  // sings on
                }
                v.knock = static_cast<float>(0.10 * vel * vel);
                v.knockFall = static_cast<float>(std::exp(-1.0 / (0.007 * sr_)));
                v.knockTone = static_cast<float>(1 - std::exp(-2 * kPiD * (700 + 1800 * vel) / sr_));
                v.knockLow = 0;
                // The top strings have no dampers.
                release = note > 88 ? 1.2 : 0.16 + 0.12 * std::max(0.0, (60 - note) / 40.0);
                break;
            }
            case PianoSound::Electric: {
                const double tau = 2.6 * std::exp2((60 - note) / 24.0);
                add(v, f * 0.9998, 1.0, tau, place - 0.35);
                add(v, f * 1.0002, 0.8, tau, place + 0.35);
                add(v, f * 2, 0.10 + 0.42 * vel, tau * 0.5, place - 0.3);
                add(v, f * 3, 0.20 * vel * vel, tau * 0.35, place + 0.3);
                add(v, f * 4, 0.12 * vel * vel, tau * 0.3, place);
                add(v, f * 5, 0.06 * vel * vel, tau * 0.25, place);
                add(v, f * 7.03, 0.10 * vel, 0.22, place - 0.4);
                add(v, f * 14.1, 0.16 * vel, 0.09, place + 0.4);
                release = 0.14;
                loud *= 0.95;
                break;
            }
            case PianoSound::Organ: {
                // Drawbars. The pairs beat slowly, like a cabinet turning.
                static constexpr double bars[][2] = {{0.5, 0.8}, {1.5, 0.55}, {1, 1.0}, {2, 0.6}, {3, 0.35}, {4, 0.4}, {6, 0.18}, {8, 0.22}};
                const double turn = std::min(0.42, f * 0.001);
                for (const auto& b : bars) {
                    add(v, f * b[0] - turn, b[1], 0, -0.6);
                    add(v, f * b[0] + turn, b[1], 0, 0.6);
                }
                attack = 0.005;
                release = 0.05;
                loud = 0.15;
                break;
            }
            default: {
                const double top = 700.0 + 3800.0 * vel;
                for (int k = 1; k <= kPartials / 2; ++k) {
                    const double amp = 1.0 / k / (1 + std::pow(k * f / top, 2.0));
                    if (amp < 0.0015) break;
                    add(v, k * f * 0.9972, amp, 0, -0.8);
                    add(v, k * f * 1.0028, amp, 0, 0.8);
                }
                attack = 0.03;
                release = 0.5;
                loud = 0.17 * std::pow(vel, 0.6);
                break;
            }
        }
        double power = 1e-9;
        for (int k = 0; k < v.count; ++k) power += v.l[k] * v.l[k] + v.r[k] * v.r[k];
        const auto g = static_cast<float>(loud / std::sqrt(power));
        for (int k = 0; k < v.count; ++k) {
            v.l[k] *= g;
            v.r[k] *= g;
        }
        // Whole groups of four, so that the inner loop never has a remainder.
        while (v.count % 4) {
            const int k = v.count++;
            v.re[k] = v.im[k] = v.c[k] = v.s[k] = v.l[k] = v.r[k] = 0;
        }
        v.rise = static_cast<float>(kBlock / (attack * sr_));
        v.release = static_cast<float>(std::exp(-6.9 * kBlock / (release * sr_)));
    }

    void render(Voice& v, bool pedal, StereoBlock& out, int n) {
        const float from = v.level;
        const bool let = v.dying || (!v.held && !pedal);
        // Blocks may be shorter than usual, and the envelope has to keep its pace.
        const float share = static_cast<float>(n) / kBlock;
        const float to = let ? from * (n == kBlock ? v.release : std::pow(v.release, share)) : std::min(1.0f, from + v.rise * share);
        const float step = (to - from) / static_cast<float>(n);
        const int count = v.count;
        float most = 0;
        for (int i = 0; i < n; ++i) {
            float l = 0, r = 0;
            for (int k = 0; k < count; ++k) {
                const float a = v.re[k] * v.c[k] - v.im[k] * v.s[k];
                const float b = v.re[k] * v.s[k] + v.im[k] * v.c[k];
                v.re[k] = a;
                v.im[k] = b;
                l += b * v.l[k];
                r += b * v.r[k];
            }
            if (v.knock > 1e-5f) {
                v.seed ^= v.seed << 13;
                v.seed ^= v.seed >> 17;
                v.seed ^= v.seed << 5;
                v.knockLow += (static_cast<float>(static_cast<int32_t>(v.seed)) * 4.6566e-10f * v.knock - v.knockLow) * v.knockTone;
                v.knock *= v.knockFall;
                l += v.knockLow;
                r += v.knockLow;
            }
            const float g = from + step * static_cast<float>(i + 1);
            out.l[i] += l * g;
            out.r[i] += r * g;
            most = std::max(most, std::max(std::fabs(l), std::fabs(r)) * g);
        }
        v.level = to;
        if (v.sound == PianoSound::Organ || v.sound == PianoSound::Synth) {
            // Undamped oscillators would wander off with rounding over a held note.
            for (int k = 0; k < count; ++k) {
                const float fix = 1.5f - 0.5f * (v.re[k] * v.re[k] + v.im[k] * v.im[k]);
                v.re[k] *= fix;
                v.im[k] *= fix;
            }
        }
        // A low note crosses zero between blocks: silence has to last to count.
        v.recent = std::max(most, v.recent * 0.9f);
        if ((let || v.level >= 1.0f) && v.recent < 1e-5f) v.on = false;
    }

    std::array<Voice, kVoices> voices_{};
    uint32_t count_ = 0;
    float sr_ = 48000.0f;
};

}  // namespace rille
