#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <memory>
#include <vector>

#if defined(__SSE__)
#include <xmmintrin.h>
#endif

namespace rille {

constexpr int kDecks = 4;
constexpr int kBlock = 64;  // control-rate granularity, in output frames
constexpr double kPiD = 3.14159265358979323846;
constexpr float kPi = static_cast<float>(kPiD);

template <typename T>
inline T clampT(T v, T lo, T hi) { return v < lo ? lo : (v > hi ? hi : v); }

inline float dbToLin(float db) { return std::pow(10.0f, db * 0.05f); }
inline float linToDb(float g) { return 20.0f * std::log10(std::max(g, 1e-9f)); }

// Wraps x into [-p/2, p/2).
inline double wrapCentered(double x, double p = 1.0) { return x - p * std::floor(x / p + 0.5); }

// Denormals make IIR tails crawl on small cores, so the audio thread runs with flush-to-zero.
inline void enableFlushToZero() {
#if defined(__aarch64__)
    uint64_t fpcr;
    asm volatile("mrs %0, fpcr" : "=r"(fpcr));
    asm volatile("msr fpcr, %0" : : "r"(fpcr | (1ull << 24)));
#elif defined(__arm__)
    uint32_t fpscr;
    asm volatile("vmrs %0, fpscr" : "=r"(fpscr));
    asm volatile("vmsr fpscr, %0" : : "r"(fpscr | (1u << 24)));
#elif defined(__SSE__)
    _mm_setcsr(_mm_getcsr() | 0x8040);
#endif
}

struct StereoBlock {
    alignas(16) float l[kBlock];
    alignas(16) float r[kBlock];
    void clear(int n = kBlock) {
        std::memset(l, 0, sizeof(float) * n);
        std::memset(r, 0, sizeof(float) * n);
    }
    void copyFrom(const StereoBlock& o, int n) {
        std::memcpy(l, o.l, sizeof(float) * n);
        std::memcpy(r, o.r, sizeof(float) * n);
    }
    void add(const StereoBlock& o, int n) {
        for (int i = 0; i < n; ++i) l[i] += o.l[i];
        for (int i = 0; i < n; ++i) r[i] += o.r[i];
    }
    void addScaled(const StereoBlock& o, float g, int n) {
        for (int i = 0; i < n; ++i) l[i] += o.l[i] * g;
        for (int i = 0; i < n; ++i) r[i] += o.r[i] * g;
    }
};

// Parameter smoother evaluated once per block, with a linear ramp inside the block.
struct Smooth {
    float value = 0.0f;
    float target = 0.0f;
    float tauMs = 8.0f;

    void snap(float v) { value = target = v; }
    // Advances one block and returns the {start, per-frame step} of the ramp.
    std::pair<float, float> ramp(int n, float sampleRate) {
        const float start = value;
        const float k = 1.0f - std::exp(-static_cast<float>(n) / (tauMs * 0.001f * sampleRate));
        value += (target - value) * k;
        if (std::fabs(target - value) < 1e-5f) value = target;
        return {start, (value - start) / static_cast<float>(n)};
    }
};

inline void applyGainRamp(StereoBlock& b, float start, float step, int n) {
    for (int i = 0; i < n; ++i) {
        const float g = start + step * static_cast<float>(i + 1);
        b.l[i] *= g;
        b.r[i] *= g;
    }
}

struct Xorshift {
    uint32_t s = 0x9E3779B9u;
    uint32_t next() {
        s ^= s << 13;
        s ^= s >> 17;
        s ^= s << 5;
        return s;
    }
    float bipolar() { return static_cast<float>(static_cast<int32_t>(next())) * (1.0f / 2147483648.0f); }
};

}  // namespace rille
