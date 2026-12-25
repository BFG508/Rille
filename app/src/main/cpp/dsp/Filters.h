#pragma once

#include "Common.h"

namespace rille {

// Transposed direct form II, two channels.
struct Biquad {
    float b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0;
    float z1l = 0, z2l = 0, z1r = 0, z2r = 0;

    void reset() { z1l = z2l = z1r = z2r = 0; }

    void set(double nb0, double nb1, double nb2, double na0, double na1, double na2) {
        const double k = 1.0 / na0;
        b0 = static_cast<float>(nb0 * k);
        b1 = static_cast<float>(nb1 * k);
        b2 = static_cast<float>(nb2 * k);
        a1 = static_cast<float>(na1 * k);
        a2 = static_cast<float>(na2 * k);
    }

    static double omega(double f, double sr) { return 2.0 * kPiD * std::min(f, sr * 0.49) / sr; }

    void lowpass(double f, double q, double sr) {
        const double w = omega(f, sr), c = std::cos(w), al = std::sin(w) / (2 * q);
        set((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + al, -2 * c, 1 - al);
    }
    void highpass(double f, double q, double sr) {
        const double w = omega(f, sr), c = std::cos(w), al = std::sin(w) / (2 * q);
        set((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al);
    }
    void bandpass(double f, double q, double sr) {
        const double w = omega(f, sr), c = std::cos(w), al = std::sin(w) / (2 * q);
        set(al, 0, -al, 1 + al, -2 * c, 1 - al);
    }
    void allpass(double f, double q, double sr) {
        const double w = omega(f, sr), c = std::cos(w), al = std::sin(w) / (2 * q);
        set(1 - al, -2 * c, 1 + al, 1 + al, -2 * c, 1 - al);
    }
    void highshelf(double f, double gainDb, double q, double sr) {
        const double A = std::pow(10.0, gainDb / 40.0), w = omega(f, sr), c = std::cos(w);
        const double al = std::sin(w) / (2 * q), s = 2 * std::sqrt(A) * al;
        set(A * ((A + 1) + (A - 1) * c + s), -2 * A * ((A - 1) + (A + 1) * c), A * ((A + 1) + (A - 1) * c - s),
            (A + 1) - (A - 1) * c + s, 2 * ((A - 1) - (A + 1) * c), (A + 1) - (A - 1) * c - s);
    }

    float tickL(float x) {
        const float y = b0 * x + z1l;
        z1l = b1 * x - a1 * y + z2l;
        z2l = b2 * x - a2 * y;
        return y;
    }
    float tickR(float x) {
        const float y = b0 * x + z1r;
        z1r = b1 * x - a1 * y + z2r;
        z2r = b2 * x - a2 * y;
        return y;
    }
    void process(const float* inL, const float* inR, float* outL, float* outR, int n) {
        for (int i = 0; i < n; ++i) {
            outL[i] = tickL(inL[i]);
            outR[i] = tickR(inR[i]);
        }
    }
};

// Three-band isolator on 4th-order Linkwitz-Riley crossovers: the bands sum flat, and a band turned
// all the way down is really gone.
class Isolator {
public:
    void setup(float sampleRate, float lowHz = 220.0f, float highHz = 2600.0f) {
        sr_ = sampleRate;
        const double q = 0.70710678;
        for (auto& f : lp1_) f.lowpass(lowHz, q, sr_);
        for (auto& f : hp1_) f.highpass(lowHz, q, sr_);
        for (auto& f : lp2_) f.lowpass(highHz, q, sr_);
        for (auto& f : hp2_) f.highpass(highHz, q, sr_);
        ap_.allpass(highHz, q, sr_);
        reset();
    }
    void reset() {
        for (auto* bank : {&lp1_, &hp1_, &lp2_, &hp2_})
            for (auto& f : *bank) f.reset();
        ap_.reset();
    }
    void setGains(float low, float mid, float high) {
        g_[0].target = low;
        g_[1].target = mid;
        g_[2].target = high;
    }
    void snapGains() {
        for (auto& g : g_) g.snap(g.target);
    }
    void process(StereoBlock& b, int n) {
        StereoBlock low, rest, mid;
        lp1_[0].process(b.l, b.r, low.l, low.r, n);
        lp1_[1].process(low.l, low.r, low.l, low.r, n);
        ap_.process(low.l, low.r, low.l, low.r, n);
        hp1_[0].process(b.l, b.r, rest.l, rest.r, n);
        hp1_[1].process(rest.l, rest.r, rest.l, rest.r, n);
        lp2_[0].process(rest.l, rest.r, mid.l, mid.r, n);
        lp2_[1].process(mid.l, mid.r, mid.l, mid.r, n);
        hp2_[0].process(rest.l, rest.r, rest.l, rest.r, n);
        hp2_[1].process(rest.l, rest.r, rest.l, rest.r, n);
        const auto [l0, ls] = g_[0].ramp(n, sr_);
        const auto [m0, ms] = g_[1].ramp(n, sr_);
        const auto [h0, hs] = g_[2].ramp(n, sr_);
        for (int i = 0; i < n; ++i) {
            const float k = static_cast<float>(i + 1);
            const float gl = l0 + ls * k, gm = m0 + ms * k, gh = h0 + hs * k;
            b.l[i] = low.l[i] * gl + mid.l[i] * gm + rest.l[i] * gh;
            b.r[i] = low.r[i] * gl + mid.r[i] * gm + rest.r[i] * gh;
        }
    }

private:
    float sr_ = 48000.0f;
    std::array<Biquad, 2> lp1_, hp1_, lp2_, hp2_;
    Biquad ap_;
    std::array<Smooth, 3> g_{Smooth{1, 1, 6}, Smooth{1, 1, 6}, Smooth{1, 1, 6}};
};

// One knob: left closes a low-pass, right opens a high-pass, centre is out of circuit.
class SweepFilter {
public:
    void setup(float sampleRate) {
        sr_ = sampleRate;
        reset();
    }
    void reset() { std::memset(s_, 0, sizeof(s_)); }
    void set(float x) { x_.target = clampT(x, -1.0f, 1.0f); }
    void setResonance(float q) { res_ = clampT(q, 0.6f, 6.0f); }
    void snap() { x_.snap(x_.target); wet_.snap(std::fabs(x_.value) > 0.015f ? 1.0f : 0.0f); }

    void process(StereoBlock& b, int n) {
        const auto [x0, xs] = x_.ramp(n, sr_);
        wet_.target = std::fabs(x_.value) > 0.015f ? 1.0f : 0.0f;
        if (wet_.value <= 0.0f && wet_.target <= 0.0f) return;
        const auto [w0, ws] = wet_.ramp(n, sr_);
        constexpr int kStep = 16;
        for (int start = 0; start < n; start += kStep) {
            const int m = std::min(kStep, n - start);
            const float x = x0 + xs * static_cast<float>(start + m);
            const bool hp = x > 0.0f;
            const float amt = std::fabs(x);
            const float hz = hp ? 20.0f * std::pow(450.0f, amt) : 20000.0f * std::pow(0.0035f, amt);
            const float g = std::tan(kPi * std::min(hz, sr_ * 0.45f) / sr_);
            // Butterworth pair; the second section carries the resonance.
            const float k1 = 1.0f / 0.5412f, k2 = 1.0f / (1.3066f * res_);
            const Coef c1(g, k1), c2(g, k2);
            for (int i = start; i < start + m; ++i) {
                const float w = w0 + ws * static_cast<float>(i + 1);
                const float l = section(section(b.l[i], c1, k1, s_[0], hp), c2, k2, s_[1], hp);
                const float r = section(section(b.r[i], c1, k1, s_[2], hp), c2, k2, s_[3], hp);
                b.l[i] += (l - b.l[i]) * w;
                b.r[i] += (r - b.r[i]) * w;
            }
        }
        if (wet_.value <= 0.0f) reset();
    }

private:
    struct Coef {
        float a1, a2, a3;
        Coef(float g, float k) {
            a1 = 1.0f / (1.0f + g * (g + k));
            a2 = g * a1;
            a3 = g * a2;
        }
    };
    static float section(float in, const Coef& c, float k, float* s, bool hp) {
        const float v3 = in - s[1];
        const float v1 = c.a1 * s[0] + c.a2 * v3;
        const float v2 = s[1] + c.a2 * s[0] + c.a3 * v3;
        s[0] = 2.0f * v1 - s[0];
        s[1] = 2.0f * v2 - s[1];
        return hp ? in - k * v1 - v2 : v2;
    }

    float sr_ = 48000.0f;
    float res_ = 1.15f;
    Smooth x_{0, 0, 10};
    Smooth wet_{0, 0, 6};
    float s_[4][2] = {};
};

// Look-ahead peak limiter. The gain is the moving average of a sliding minimum of the same length,
// which guarantees the ceiling without overshoot.
class Limiter {
public:
    void setup(float sampleRate) {
        look_ = clampT(static_cast<int>(sampleRate * 0.0016f), 16, kMax);
        rel_ = std::exp(-1.0f / (0.090f * sampleRate));
        reset();
    }
    void reset() {
        dl_.fill(0.0f);
        dr_.fill(0.0f);
        avg_.fill(1.0f);
        minVal_.fill(1.0f);
        minAt_.fill(0);
        w_ = 0;
        head_ = tail_ = 0;
        env_ = 1.0f;
        sum_ = static_cast<double>(look_);
        t_ = 0;
        reduction_ = 1.0f;
    }
    int latency() const { return look_; }
    float reduction() const { return reduction_; }

    void process(StereoBlock& b, int n, float ceiling) {
        float lowest = 1.0f;
        for (int i = 0; i < n; ++i) {
            const float pk = std::max(std::fabs(b.l[i]), std::fabs(b.r[i]));
            float need = pk > ceiling ? ceiling / pk : 1.0f;
            env_ = need < env_ ? need : 1.0f + (env_ - 1.0f) * rel_;
            need = std::min(need, env_);
            while (tail_ != head_ && minVal_[(tail_ - 1) & kMask] >= need) --tail_;
            minVal_[tail_ & kMask] = need;
            minAt_[tail_ & kMask] = t_;
            ++tail_;
            while (t_ - minAt_[head_ & kMask] > static_cast<uint32_t>(look_)) ++head_;
            const float m = minVal_[head_ & kMask];
            sum_ += m - avg_[w_];
            avg_[w_] = m;
            const float g = std::min(1.0f, static_cast<float>(sum_ / look_));
            const float ol = dl_[w_], or_ = dr_[w_];
            dl_[w_] = b.l[i];
            dr_[w_] = b.r[i];
            if (++w_ >= look_) w_ = 0;
            ++t_;
            b.l[i] = clampT(ol * g, -ceiling, ceiling);
            b.r[i] = clampT(or_ * g, -ceiling, ceiling);
            lowest = std::min(lowest, g);
        }
        reduction_ = lowest;
    }

private:
    static constexpr int kMax = 256;
    static constexpr uint32_t kMask = kMax * 2 - 1;
    int look_ = 77;
    float rel_ = 0.999f;
    std::array<float, kMax> dl_{}, dr_{}, avg_{};
    std::array<float, kMax * 2> minVal_{};
    std::array<uint32_t, kMax * 2> minAt_{};
    int w_ = 0;
    uint32_t head_ = 0, tail_ = 0, t_ = 0;
    float env_ = 1.0f;
    double sum_ = 77.0;
    float reduction_ = 1.0f;
};

}  // namespace rille
