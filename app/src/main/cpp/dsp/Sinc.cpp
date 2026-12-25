#include "Sinc.h"

namespace rille {

namespace {

double besselI0(double x) {
    double sum = 1.0, term = 1.0;
    for (int k = 1; k < 32; ++k) {
        const double h = x / (2.0 * k);
        term *= h * h;
        sum += term;
        if (term < sum * 1e-12) break;
    }
    return sum;
}

template <int Taps>
inline void convolve(const int16_t* __restrict src, const float* __restrict a, const float* __restrict b, float f,
                     float& outL, float& outR) {
    float l = 0.0f, r = 0.0f;
    for (int t = 0; t < Taps; ++t) {
        const float c = a[t] + (b[t] - a[t]) * f;
        l += c * static_cast<float>(src[2 * t]);
        r += c * static_cast<float>(src[2 * t + 1]);
    }
    outL = l * (1.0f / 32768.0f);
    outR = r * (1.0f / 32768.0f);
}

inline void convolveN(int taps, const int16_t* __restrict src, const float* __restrict a, const float* __restrict b,
                      float f, float& outL, float& outR) {
    float l = 0.0f, r = 0.0f;
    for (int t = 0; t < taps; ++t) {
        const float c = a[t] + (b[t] - a[t]) * f;
        l += c * static_cast<float>(src[2 * t]);
        r += c * static_cast<float>(src[2 * t + 1]);
    }
    outL = l * (1.0f / 32768.0f);
    outR = r * (1.0f / 32768.0f);
}

}  // namespace

const SincBank& SincBank::get() {
    static const SincBank bank;
    return bank;
}

SincBank::SincBank() {
    // Built while the app starts, so every sine and Bessel function saved counts: half the Kaiser window comes
    // from a fine table and the sines from turning a vector one step per tap.
    constexpr double beta = 8.0;
    constexpr int fine = 4096;
    const double norm = 1.0 / besselI0(beta);
    std::vector<double> window(fine + 2, 0.0);
    for (int i = 0; i < fine; ++i) window[i] = besselI0(beta * std::sqrt(1.0 - static_cast<double>(i) * i / (static_cast<double>(fine) * fine))) * norm;
    window[fine] = norm;
    for (int i = 0; i < kTables; ++i) {
        const double ratio = std::pow(2.0, i / 4.0);
        const double cutoff = i == 0 ? 1.0 : 0.96 / ratio;
        int taps = static_cast<int>(std::lround(24.0 * ratio / 8.0)) * 8;
        taps = std::min(taps, kMaxTaps);
        Table& t = t_[i];
        t.taps = taps;
        t.c.resize(static_cast<size_t>(kPhases + 1) * taps);
        const double scale = fine / (taps * 0.5);
        const double turnC = std::cos(kPiD * cutoff), turnS = std::sin(kPiD * cutoff);
        for (int p = 0; p <= kPhases; ++p) {
            const double frac = static_cast<double>(p) / kPhases;
            double sum = 0.0;
            float* row = t.c.data() + static_cast<size_t>(p) * taps;
            const double a0 = kPiD * cutoff * (-(taps / 2 - 1) - frac);
            double si = std::sin(a0), co = std::cos(a0);
            for (int k = 0; k < taps; ++k) {
                const double x = (k - (taps / 2 - 1)) - frac;
                const double w = std::fabs(x) * scale;
                const int wi = static_cast<int>(w);
                const double win = wi >= fine ? 0.0 : window[wi] + (window[wi + 1] - window[wi]) * (w - wi);
                const double s = std::fabs(x) < 1e-9 ? cutoff : si / (kPiD * x);
                row[k] = static_cast<float>(s * win);
                sum += s * win;
                const double next = si * turnC + co * turnS;
                co = co * turnC - si * turnS;
                si = next;
            }
            // Unity DC gain on every phase: otherwise the kernel ripples at the phase rate.
            for (int k = 0; k < taps; ++k) row[k] = static_cast<float>(row[k] / sum);
        }
    }
}

double readVarispeed(const PcmView& pcm, double pos, double rate0, double rateStep, float* l, float* r, int n) {
    if (!pcm.data || n <= 0) {
        if (n > 0) {
            std::memset(l, 0, sizeof(float) * n);
            std::memset(r, 0, sizeof(float) * n);
        }
        return pos;
    }
    const double rateEnd = rate0 + rateStep * n;
    const double maxRate = std::max(std::fabs(rate0), std::fabs(rateEnd));
    const SincBank::Table& tab = SincBank::get().forRate(maxRate);
    const int taps = tab.taps;
    const int back = taps / 2 - 1;

    const double span = maxRate * n + taps + 2;
    const bool safe = pos - span > -PcmView::kGuard && pos + span < static_cast<double>(pcm.frames) + PcmView::kGuard;

    double rate = rate0;
    for (int i = 0; i < n; ++i) {
        const double fl = std::floor(pos);
        const int64_t idx = static_cast<int64_t>(fl);
        const double ph = (pos - fl) * SincBank::kPhases;
        const int p = static_cast<int>(ph);
        const float f = static_cast<float>(ph - p);
        const int64_t first = idx - back;
        if (safe || (first >= -PcmView::kGuard && first + taps <= pcm.frames + PcmView::kGuard)) {
            const int16_t* src = pcm.data + first * 2;
            const float* a = tab.row(p);
            const float* b = a + taps;
            if (taps == 24) convolve<24>(src, a, b, f, l[i], r[i]);
            else convolveN(taps, src, a, b, f, l[i], r[i]);
        } else {
            l[i] = 0.0f;
            r[i] = 0.0f;
        }
        rate += rateStep;
        pos += rate;
    }
    return pos;
}

}  // namespace rille
