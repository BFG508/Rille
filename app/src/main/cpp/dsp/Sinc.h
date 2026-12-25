#pragma once

#include "Common.h"

namespace rille {

// Polyphase windowed-sinc kernels. Table 0 has its cutoff exactly at Nyquist, so playback at the
// original speed and sample rate is bit-transparent; the others narrow the band in quarter-octave
// steps to keep fast playback and scratching free of aliasing.
class SincBank {
public:
    static constexpr int kPhases = 256;
    static constexpr int kTables = 13;  // 1x .. 8x in quarter octaves
    static constexpr int kMaxTaps = 96;

    struct Table {
        int taps = 0;
        std::vector<float> c;  // (kPhases + 1) rows of `taps`
        const float* row(int p) const { return c.data() + static_cast<size_t>(p) * taps; }
    };

    static const SincBank& get();

    const Table& forRate(double absRate) const {
        if (absRate <= 1.06) return t_[0];
        const int i = static_cast<int>(std::ceil(std::log2(absRate) * 4.0 - 1e-6));
        return t_[clampT(i, 1, kTables - 1)];
    }

private:
    SincBank();
    std::array<Table, kTables> t_;
};

// View over interleaved 16-bit stereo PCM with zeroed guard frames on both sides.
struct PcmView {
    const int16_t* data = nullptr;  // frame 0
    int64_t frames = 0;             // readable frames
    static constexpr int kGuard = 128;
};

// Reads `n` frames starting at `pos`, moving by a rate that ramps from rate0 by rateStep per frame.
// Returns the position after the last frame.
double readVarispeed(const PcmView& pcm, double pos, double rate0, double rateStep, float* l, float* r, int n);

}  // namespace rille
