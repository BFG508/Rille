#include "Analyzer.h"

#include <cstdio>
#include <numeric>

namespace rille {

namespace {

constexpr double kTwoPi = 2.0 * kPiD;

float percentile(std::vector<float> v, double p) {
    if (v.empty()) return 0;
    const size_t k = std::min(v.size() - 1, static_cast<size_t>(p * static_cast<double>(v.size())));
    std::nth_element(v.begin(), v.begin() + static_cast<long>(k), v.end());
    return v[k];
}

// Subtracts the local mean and keeps what sticks out.
void emphasise(std::vector<float>& x, int radius) {
    const int n = static_cast<int>(x.size());
    if (n == 0) return;
    std::vector<double> cum(n + 1, 0.0);
    for (int i = 0; i < n; ++i) cum[i + 1] = cum[i] + x[i];
    double total = 0;
    for (int i = 0; i < n; ++i) {
        const int a = std::max(0, i - radius), b = std::min(n, i + radius + 1);
        const float m = static_cast<float>((cum[b] - cum[a]) / (b - a));
        x[i] = std::max(0.0f, x[i] - m);
        total += x[i];
    }
    const float k = static_cast<float>(n / std::max(1e-9, total));
    for (float& v : x) v *= k;
}

struct Cpx {
    double re = 0, im = 0;
    double mag() const { return std::hypot(re, im); }
    double phase() const { return std::atan2(im, re); }
};

// Single DTFT bin of x[from, to) at `f` cycles per sample, by phasor recurrence.
Cpx dtft(const std::vector<float>& x, int from, int to, double f) {
    from = std::max(0, from);
    to = std::min(to, static_cast<int>(x.size()));
    Cpx s;
    double c = std::cos(-kTwoPi * f * from), d = std::sin(-kTwoPi * f * from);
    const double cr = std::cos(-kTwoPi * f), ci = std::sin(-kTwoPi * f);
    for (int i = from; i < to; ++i) {
        s.re += x[i] * c;
        s.im += x[i] * d;
        const double nc = c * cr - d * ci;
        d = c * ci + d * cr;
        c = nc;
        if ((i & 1023) == 0) {
            const double k = 1.0 / std::hypot(c, d);
            c *= k;
            d *= k;
        }
    }
    return s;
}

}  // namespace

Analyzer::Analyzer(int sampleRate, int64_t estimatedFrames, float bpmLow, float bpmHigh)
    : sr_(sampleRate), bpmLow_(bpmLow), bpmHigh_(bpmHigh) {
    colLen_ = static_cast<double>(sr_) / Analysis::kWaveRate;
    low_.lowpass(180, 0.707, sr_);
    midHp_.highpass(180, 0.707, sr_);
    midLp_.lowpass(2400, 0.707, sr_);
    highHp_.highpass(2400, 0.707, sr_);
    // A 40 Hz kick crosses zero slower than a column lasts; without a short hold it would draw as a comb.
    lowFall_ = std::exp(-1.0f / (0.045f * sr_));
    midFall_ = std::exp(-1.0f / (0.006f * sr_));
    // The waveform is read by the UI while it grows, so it must never reallocate.
    const int64_t cap = static_cast<int64_t>(static_cast<double>(estimatedFrames) / colLen_ * 1.1) + Analysis::kWaveRate * 60;
    wave_.resize(static_cast<size_t>(cap) * 3);

    kShelf_.highshelf(1681.97, 4.0, 0.7071, sr_);
    kHigh_.highpass(38.13, 0.5003, sr_);
    loudHop_ = sr_ / 10;

    dec_ = std::max(1, static_cast<int>(std::lround(sr_ / 11025.0)));
    fd_ = static_cast<double>(sr_) / dec_;
    const int taps = dec_ * 12 + 1;
    fir_.resize(taps);
    double sum = 0;
    for (int i = 0; i < taps; ++i) {
        const double x = i - (taps - 1) * 0.5, fc = 0.44 / dec_;
        const double s = std::fabs(x) < 1e-9 ? 2 * fc : std::sin(kTwoPi * fc * x) / (kPiD * x);
        const double w = 0.42 - 0.5 * std::cos(kTwoPi * i / (taps - 1)) + 0.08 * std::cos(2 * kTwoPi * i / (taps - 1));
        fir_[i] = static_cast<float>(s * w);
        sum += s * w;
    }
    for (float& c : fir_) c = static_cast<float>(c / sum);
    firBuf_.assign(static_cast<size_t>(taps) * 2, 0.0f);
    mono_.reserve(static_cast<size_t>(estimatedFrames / dec_ + 4096));

    envHop_ = std::max(1, static_cast<int>(std::lround(sr_ * 0.001)));
    envF_.reserve(static_cast<size_t>(estimatedFrames / envHop_ + 4096));
    envL_.reserve(static_cast<size_t>(estimatedFrames / envHop_ + 4096));
}

void Analyzer::closeColumn() {
    const int c = waveCount_.load(std::memory_order_relaxed);
    if (static_cast<size_t>(c + 1) * 3 <= wave_.size()) {
        const auto q = [](float v) { return static_cast<uint8_t>(std::lround(255.0f * std::sqrt(clampT(v, 0.0f, 1.0f)))); };
        wave_[c * 3] = q(colLow_);
        wave_[c * 3 + 1] = q(colMid_);
        wave_[c * 3 + 2] = q(colHigh_);
        waveCount_.store(c + 1, std::memory_order_release);
    }
    colLow_ = colMid_ = colHigh_ = 0;
}

void Analyzer::feed(const float* x, int n) {
    const int taps = static_cast<int>(fir_.size());
    for (int i = 0; i < n; ++i) {
        const float l = x[2 * i], r = x[2 * i + 1], m = 0.5f * (l + r);
        peak_ = std::max(peak_, std::max(std::fabs(l), std::fabs(r)));

        const float lo = low_.tickL(m), mi = midLp_.tickL(midHp_.tickL(m)), hi = highHp_.tickL(m);
        lowHold_ = std::max(std::fabs(lo), lowHold_ * lowFall_);
        midHold_ = std::max(std::fabs(mi), midHold_ * midFall_);
        colLow_ = std::max(colLow_, lowHold_);
        colMid_ = std::max(colMid_, midHold_);
        colHigh_ = std::max(colHigh_, std::fabs(hi));
        colAcc_ += 1.0;
        if (colAcc_ >= colLen_) {
            colAcc_ -= colLen_;
            closeColumn();
        }

        const float kl = kHigh_.tickL(kShelf_.tickL(l)), kr = kHigh_.tickR(kShelf_.tickR(r));
        loudAcc_ += static_cast<double>(kl) * kl + static_cast<double>(kr) * kr;
        if (++loudCount_ >= loudHop_) {
            loud_.push_back(static_cast<float>(loudAcc_ / loudHop_));
            loudAcc_ = 0;
            loudCount_ = 0;
        }

        envFull_ = std::max(envFull_, std::fabs(m));
        envLow_ = std::max(envLow_, std::fabs(lo));
        if (++envCount_ >= envHop_) {
            envF_.push_back(envFull_);
            envL_.push_back(envLow_);
            envFull_ = envLow_ = 0;
            envCount_ = 0;
        }

        firBuf_[firPos_] = firBuf_[firPos_ + taps] = m;
        if (++firPos_ >= taps) firPos_ = 0;
        if (++decPhase_ >= dec_) {
            decPhase_ = 0;
            const float* b = firBuf_.data() + firPos_;
            float s = 0;
            for (int k = 0; k < taps; ++k) s += b[k] * fir_[k];
            mono_.push_back(s);
        }
    }
    frames_ += n;
}

// Spectral flux with a short look-back, split in three regions so kicks can weigh more than hats.
void Analyzer::onsetFunction() {
    fr_ = fd_ / kHop;
    const int n = static_cast<int>(mono_.size());
    if (n < kWin * 2) return;
    RealFft fft(kWin);
    std::vector<float> win(kWin), buf(kWin), re(fft.bins()), im(fft.bins());
    for (int i = 0; i < kWin; ++i) win[i] = static_cast<float>(0.5 - 0.5 * std::cos(kTwoPi * i / kWin));

    constexpr int kBands = 22;
    std::array<int, kBands + 1> edge{};
    for (int b = 0; b <= kBands; ++b) {
        const double hz = 30.0 * std::pow(std::min(5200.0, fd_ * 0.47) / 30.0, static_cast<double>(b) / kBands);
        edge[b] = clampT(static_cast<int>(std::lround(hz * kWin / fd_)), 1, fft.bins() - 1);
    }
    for (int b = 1; b <= kBands; ++b) edge[b] = std::max(edge[b], edge[b - 1] + 1);
    int lowEnd = 0, midEnd = 0;
    for (int b = 0; b < kBands; ++b) {
        const double centre = (edge[b] + edge[b + 1]) * 0.5 * fd_ / kWin;
        if (centre < 170) lowEnd = b + 1;
        if (centre < 1800) midEnd = b + 1;
    }

    const int count = (n - kWin) / kHop;
    odfLow_.assign(count, 0);
    odfMid_.assign(count, 0);
    odfHigh_.assign(count, 0);
    std::array<std::array<float, kBands>, 4> hist{};
    for (int t = 0; t < count; ++t) {
        const float* x = mono_.data() + static_cast<size_t>(t) * kHop;
        for (int i = 0; i < kWin; ++i) buf[i] = x[i] * win[i];
        fft.forward(buf.data(), re.data(), im.data());
        auto& cur = hist[t & 3];
        for (int b = 0; b < kBands; ++b) {
            float e = 0;
            const int hi = std::min(edge[b + 1], fft.bins());
            for (int k = edge[b]; k < hi; ++k) e += re[k] * re[k] + im[k] * im[k];
            cur[b] = std::log(1.0f + 30.0f * std::sqrt(e / static_cast<float>(std::max(1, hi - edge[b]))));
        }
        if (t < 3) continue;
        const auto& old = hist[(t - 3) & 3];
        float s[3] = {0, 0, 0};
        for (int b = 0; b < kBands; ++b) {
            float ref = old[b];
            if (b > 0) ref = std::max(ref, old[b - 1] * 0.95f);
            if (b + 1 < kBands) ref = std::max(ref, old[b + 1] * 0.95f);
            const float d = cur[b] - ref;
            if (d > 0) s[b < lowEnd ? 0 : (b < midEnd ? 1 : 2)] += d;
        }
        odfLow_[t] = s[0] / static_cast<float>(std::max(1, lowEnd));
        odfMid_[t] = s[1] / static_cast<float>(std::max(1, midEnd - lowEnd));
        odfHigh_[t] = s[2] / static_cast<float>(std::max(1, kBands - midEnd));
    }
    const int radius = static_cast<int>(0.35 * fr_);
    emphasise(odfLow_, radius);
    emphasise(odfMid_, radius);
    emphasise(odfHigh_, radius);
    odf_.resize(count);
    for (int t = 0; t < count; ++t) {
        // Cap single events so one crash cymbal does not outvote a hundred kicks.
        const float v = 1.6f * std::min(odfLow_[t], 14.0f) + 1.0f * std::min(odfMid_[t], 14.0f) + 0.5f * std::min(odfHigh_[t], 14.0f);
        odf_[t] = v;
    }
}

Analyzer::Tempo Analyzer::findTempo() {
    Tempo out;
    const int n = static_cast<int>(odf_.size());
    if (n < fr_ * 6) return out;

    // Autocorrelation of the whole onset function.
    int size = 1;
    while (size < n * 2) size <<= 1;
    size = std::min(size, 1 << 19);
    const int used = std::min(n, size / 2);
    RealFft fft(size);
    std::vector<float> pad(size, 0.0f), re(fft.bins()), im(fft.bins());
    double mean = 0;
    for (int i = 0; i < used; ++i) mean += odf_[i];
    mean /= used;
    for (int i = 0; i < used; ++i) pad[i] = static_cast<float>(odf_[i] - mean);
    fft.forward(pad.data(), re.data(), im.data());
    // The power spectrum is real and even, so a second forward transform yields the autocorrelation.
    std::vector<float> pw(size);
    for (int k = 0; k <= size / 2; ++k) {
        pw[k] = re[k] * re[k] + im[k] * im[k];
        if (k > 0 && k < size / 2) pw[size - k] = pw[k];
    }
    fft.forward(pw.data(), re.data(), im.data());
    const int maxLag = std::min(size / 2, static_cast<int>(fr_ * 18));
    std::vector<float> ac(maxLag + 2, 0.0f);
    const float zero = std::max(1e-9f, re[0]);
    for (int k = 0; k <= maxLag; ++k) ac[k] = re[k] / zero * static_cast<float>(used) / static_cast<float>(std::max(used / 4, used - k));
    const auto at = [&](double lag) -> float {
        if (lag >= maxLag) return 0.0f;
        const int i = static_cast<int>(lag);
        const float f = static_cast<float>(lag - i);
        return ac[i] + (ac[i + 1] - ac[i]) * f;
    };

    const bool ranged = bpmLow_ > 0 && bpmHigh_ > bpmLow_;
    double bestBpm = 0, bestScore = -1e9;
    for (double bpm = 55; bpm <= 215; bpm += 0.2) {
        const double lag = 60.0 * fr_ / bpm;
        double s = 0.75 * at(lag) + 0.8 * at(2 * lag) + 1.0 * at(4 * lag) + 0.6 * at(8 * lag) + 0.4 * at(16 * lag);
        // Periodicities at 3/4 or 2/3 of a real beat have nothing half-way between their pulses.
        const float half = at(0.5 * lag);
        s += 0.35 * at(3 * lag) + 0.3 * half;
        if (half < 0) s *= 0.72;
        double prior;
        if (ranged) {
            prior = bpm >= bpmLow_ && bpm < bpmHigh_ ? 1.0 : 0.05;
        } else {
            const double d = std::log2(bpm / 122.0) / 0.55;
            prior = std::exp(-0.5 * d * d);
        }
        s *= prior;
        if (s > bestScore) {
            bestScore = s;
            bestBpm = bpm;
        }
    }
    if (bestBpm <= 0) return out;
    if (!ranged && bestBpm > 76 && bestBpm < 100 && runsDouble(bestBpm / 60.0)) bestBpm *= 2;

    // Sharpen on the Fourier tempogram of the full track.
    double f = bestBpm / 60.0;
    const double total = n / fr_;
    const auto strength = [&](double hz) {
        return dtft(odf_, 0, n, hz / fr_).mag() + 0.6 * dtft(odf_, 0, n, 2 * hz / fr_).mag() + 0.3 * dtft(odf_, 0, n, 4 * hz / fr_).mag();
    };
    {
        const double span = f * 0.006, step = std::max(0.30 / total, span / 40);
        double top = -1, where = f;
        for (double hz = f - span; hz <= f + span; hz += step) {
            const double s = strength(hz);
            if (s > top) {
                top = s;
                where = hz;
            }
        }
        const double a = strength(where - step), c = strength(where + step), den = a - 2 * top + c;
        f = where + (std::fabs(den) > 1e-9 ? clampT(0.5 * (a - c) / den, -1.0, 1.0) * step : 0.0);
    }

    // Phase progression across the track: a straight line means a fixed tempo, and its slope
    // corrects the estimate to a few thousandths of a BPM. Residuals are taken modulo one beat, so a
    // breakdown where the off-beat leads (half a turn away) cannot bend the line.
    const int seg = static_cast<int>(16 * fr_), hop = static_cast<int>(6 * fr_);
    std::vector<double> tm, ph, wt;
    for (int s = 0; s + seg / 2 < n; s += hop) {
        const Cpx c = dtft(odf_, s, s + seg, f / fr_);
        tm.push_back((s + std::min(seg, n - s) * 0.5) / fr_);
        ph.push_back(c.phase() / kTwoPi);
        wt.push_back(c.mag());
    }
    const double wMax = tm.empty() ? 0.0 : *std::max_element(wt.begin(), wt.end());
    for (double& v : wt)
        if (v < 0.25 * wMax) v = 0;
    double slope = 0, inter = 0;
    {
        Cpx sum;
        for (size_t i = 0; i < tm.size(); ++i) {
            sum.re += wt[i] * std::cos(kTwoPi * ph[i]);
            sum.im += wt[i] * std::sin(kTwoPi * ph[i]);
        }
        inter = sum.phase() / kTwoPi;
    }
    for (int pass = 0; pass < 7 && tm.size() >= 3; ++pass) {
        const double gate = pass < 3 ? 0.25 : 0.12;
        double sw = 0, sx = 0, sy = 0, sxx = 0, sxy = 0;
        for (size_t i = 0; i < tm.size(); ++i) {
            const double e = wrapCentered(ph[i] - inter - slope * tm[i]);
            const double w = std::fabs(e) < gate ? wt[i] * wt[i] : 0.0;
            sw += w;
            sx += w * tm[i];
            sy += w * e;
            sxx += w * tm[i] * tm[i];
            sxy += w * tm[i] * e;
        }
        const double den = sw * sxx - sx * sx;
        if (sw <= 0 || std::fabs(den) < 1e-12) break;
        const double d = (sw * sxy - sx * sy) / den;
        slope += d;
        inter += (sy - d * sx) / sw;
    }
    double straight = 0, all = 0;
    for (size_t i = 0; i < tm.size(); ++i) {
        const double e = std::fabs(wrapCentered(ph[i] - inter - slope * tm[i]));
        all += wt[i];
        if (e < 0.10 || e > 0.42) straight += wt[i];
    }
    out.steady = tm.size() < 3 || straight > 0.78 * all;
    f += out.steady ? slope : 0.0;
    out.confidence = clampT(static_cast<float>(bestScore / 2.5), 0.0f, kSureEnough);

    if (out.steady) {
        double bpm = f * 60.0;
        for (const double grid : {1.0, 2.0}) {
            const double r = std::round(bpm * grid) / grid;
            if (std::fabs(r - bpm) / 60.0 * total * 0.5 < 0.018 && std::fabs(r - bpm) < 0.07) {
                bpm = r;
                break;
            }
        }
        f = bpm / 60.0;
        const Cpx c = dtft(odf_, 0, n, f / fr_);
        const double cycles = -c.phase() / kTwoPi;  // peak of the fundamental, in beats
        out.hz = f;
        out.phase = cycles / f + (kWin * 0.5) / fd_;
        const double middle = out.phase + std::round((total * 0.5 - out.phase) * f) / f;
        double period = straighten(1.0 / f, out.phase);
        // Most music is made at a round tempo. Take it when the whole track cannot tell the difference.
        const double fine = 60.0 / period, round = std::round(fine * 2.0) / 2.0;
        if (std::fabs(round / fine - 1.0) * total < 0.002) period = 60.0 / round;
        out.hz = 1.0 / period;
        out.phase = refinePhase(period, middle);
    } else {
        out.hz = f;
        out.beats = trackBeats(f);
        if (out.beats.size() < 8) {
            out.steady = true;
            out.phase = refinePhase(1.0 / f, (kWin * 0.5) / fd_);
            out.beats.clear();
        }
    }
    return out;
}

// Tells 174 from 87: at the fast tempo the snare answers every kick, so at the slow one kicks and
// snares sit in opposite phase and the snare comes back every single beat.
bool Analyzer::runsDouble(double hz) const {
    const int n = static_cast<int>(odfLow_.size());
    const Cpx low = dtft(odfLow_, 0, n, hz / fr_), mid = dtft(odfMid_, 0, n, hz / fr_), low2 = dtft(odfLow_, 0, n, 2 * hz / fr_);
    if (low.mag() < 0.25 * low2.mag()) return true;  // an even kick on every fast beat
    const auto corr = [&](double lag) {
        const int l = static_cast<int>(std::lround(lag));
        double xy = 0, m = 0, xx = 0;
        for (int i = 0; i + l < n; ++i) m += std::min(odfMid_[i], 14.0f);
        m /= std::max(1, n - l);
        for (int i = 0; i + l < n; ++i) {
            const double a = std::min(odfMid_[i], 14.0f) - m, b = std::min(odfMid_[i + l], 14.0f) - m;
            xy += a * b;
            xx += a * a;
        }
        return xy / std::max(1e-9, xx);
    };
    const double one = corr(fr_ / hz), two = corr(2 * fr_ / hz);
    return std::cos(low.phase() - mid.phase()) < -0.2 && one > 0.6 * two;
}

// Ellis-style dynamic programming for music without a fixed tempo.
std::vector<double> Analyzer::trackBeats(double hz) const {
    const int n = static_cast<int>(odf_.size());
    const double period = fr_ / hz;
    std::vector<float> score(n);
    std::vector<int> prev(n, -1);
    const int lo = static_cast<int>(period * 0.55), hi = static_cast<int>(period * 1.8);
    const float dev = percentile(odf_, 0.9) + 1e-6f;
    std::vector<float> penalty(hi + 1, 0.0f);
    for (int d = std::max(1, lo); d <= hi; ++d) {
        const float l = std::log(static_cast<float>(d / period));
        penalty[d] = -320.0f * l * l * 0.5f;
    }
    for (int t = 0; t < n; ++t) {
        float best = 0;
        int arg = -1;
        for (int d = std::max(1, lo); d <= hi && d <= t; ++d) {
            const float s = score[t - d] + penalty[d];
            if (s > best) {
                best = s;
                arg = t - d;
            }
        }
        score[t] = std::min(odf_[t] / dev, 4.0f) + best;
        prev[t] = arg;
    }
    int t = n - 1;
    float top = -1;
    for (int i = std::max(0, n - static_cast<int>(period * 1.5)); i < n; ++i)
        if (score[i] > top) {
            top = score[i];
            t = i;
        }
    std::vector<double> beats;
    while (t >= 0) {
        beats.push_back(t / fr_ + (kWin * 0.5) / fd_);
        t = prev[t];
    }
    std::reverse(beats.begin(), beats.end());
    return beats;
}

// Adds up how fast the 1 ms envelope rises around every beat between two moments. Hundreds of beats average
// into one clean attack. Where a beat falls between two envelope points differs from beat to beat, and that is
// what gives the average its resolution: each point counts for the two places it lies between.
void Analyzer::fold(double period, double phase, double from, double to, Attack& prof) const {
    const double hopSec = static_cast<double>(envHop_) / sr_;
    const int n = static_cast<int>(envF_.size());
    prof.fill(0.0);
    for (double beat = std::max(0.0, std::ceil((from - phase) / period));; ++beat) {
        const double t = phase + beat * period;
        if (t >= to) break;
        const int c = static_cast<int>(std::floor(t / hopSec));
        if (c - kSpan - 4 < 0 || c + kSpan >= n) continue;
        const double part = t / hopSec - c;
        for (int j = -kSpan + 1; j <= kSpan; ++j) {
            const int i = c + j;
            const double full = std::log((envF_[i] + 0.004) / (envF_[i - 3] + 0.004));
            const double low = std::log((envL_[i] + 0.004) / (envL_[i - 4] + 0.004));
            const double v = clampT(full, 0.0, 1.5) + clampT(low, 0.0, 1.5);
            prof[j + kSpan] += v * (1.0 - part);
            prof[j + kSpan - 1] += v * part;
        }
    }
}

// The spectrum gives the tempo to a few hundredths of a BPM, which is still tens of milliseconds by the end of a
// track. Here the attacks of each stretch are laid over each other: with the right period they pile up in one
// place. First every slip that could be is tried, then what is left is read as a straight line. The beat in the
// middle of the track stays where it was.
double Analyzer::straighten(double period, double phase) const {
    const double hopSec = static_cast<double>(envHop_) / sr_, total = static_cast<double>(envF_.size()) * hopSec;
    const int parts = clampT(static_cast<int>(total / 8.0), 4, 48);
    std::vector<Attack> part(parts);
    std::vector<double> where(parts);
    const double middle = phase + std::round((total * 0.5 - phase) / period) * period;
    const auto measure = [&] {
        phase = middle - std::floor(middle / period) * period;
        for (int k = 0; k < parts; ++k) {
            fold(period, phase, total * k / parts, total * (k + 1) / parts, part[k]);
            where[k] = total * (k + 0.5) / parts - middle;
            // Every stretch has a say, but a loud one does not decide alone.
            double mean = 0, power = 1e-6;
            for (double v : part[k]) mean += v / part[k].size();
            for (double v : part[k]) power += (v - mean) * (v - mean);
            const double scale = 1.0 / std::sqrt(std::sqrt(power));
            for (double& v : part[k]) v = (v - mean) * scale;
            // Slightly rounded, so that whole points have no edge over the ones in between.
            for (int pass = 0; pass < 2; ++pass)
                for (int j = 0; j < kSpan * 2; ++j) part[k][j] = 0.5 * (part[k][j] + part[k][j + 1]);
        }
    };
    // All stretches added up as if the track slipped by `slip` points from end to end.
    const auto pile = [&](double slip, Attack& sum) {
        sum.fill(0.0);
        for (int k = 0; k < parts; ++k) {
            const double shift = slip * where[k] / total, whole = std::floor(shift), frac = shift - whole;
            const int s = static_cast<int>(whole);
            for (int j = std::max(0, -s); j < kSpan * 2 && j + s + 1 <= kSpan * 2; ++j)
                if (j + s >= 0) sum[j] += part[k][j + s] * (1.0 - frac) + part[k][j + s + 1] * frac;
        }
        double sharp = 0;
        for (double v : sum) sharp += v * v;
        return sharp;
    };
    Attack sum;
    for (const double reach : {80.0, 12.0, 3.0}) {
        measure();
        const double step = reach / 40.0;
        double best = -1, at = 0;
        for (double slip = -reach; slip <= reach + 1e-9; slip += step) {
            const double s = pile(slip, sum);
            if (s > best) {
                best = s;
                at = slip;
            }
        }
        const double a = pile(at - step, sum), c = pile(at + step, sum), den = a - 2 * best + c;
        if (std::fabs(den) > 1e-12) at += clampT(0.5 * (a - c) / den, -0.5, 0.5) * step;
        // Most music is made at a round tempo: it wins unless the attacks clearly say otherwise.
        if (reach > 50.0) {
            const double fine = 60.0 / (period * (1.0 + at * hopSec / total)), round = std::round(fine);
            const double slip = (60.0 / round / period - 1.0) * total / hopSec;
            if (std::fabs(slip) < reach && pile(slip, sum) > best * 0.75) at = slip;
        }
        period *= 1.0 + at * hopSec / total;
    }
    return period;
}

// The foot of the average attack is where the grid belongs.
double Analyzer::refinePhase(double period, double phase) const {
    const double hopSec = static_cast<double>(envHop_) / sr_;
    phase -= std::floor(phase / period) * period;
    Attack prof, sm{};
    fold(period, phase, 0.0, static_cast<double>(envF_.size()) * hopSec, prof);
    int at = 0;
    double top = -1;
    for (int j = 1; j < kSpan * 2; ++j) sm[j] = 0.25 * prof[j - 1] + 0.5 * prof[j] + 0.25 * prof[j + 1];
    for (int j = 1; j < kSpan * 2; ++j) {
        const double d = std::fabs(j - kSpan) * hopSec;
        const double s = sm[j] * (d < 0.030 ? 1.0 : 0.75);
        if (s > top) {
            top = s;
            at = j;
        }
    }
    int foot = at;
    const double line = 0.35 * sm[at];
    while (foot > 1 && at - foot < 10 && sm[foot - 1] > line) --foot;
    // The attack starts where the profile crosses the line, not at the nearest point after it.
    const double cross = sm[foot] > sm[foot - 1] ? clampT((sm[foot] - line) / (sm[foot] - sm[foot - 1]), 0.0, 1.0) : 0.0;
    double t = phase + (foot - cross - kSpan + 1.5) * hopSec;
    t -= std::floor(t / period) * period;
    return t;
}

int Analyzer::findDownbeat(const Tempo& tp) const {
    // Bars start where harmony, bass and arrangement change; backbeats argue against it.
    std::vector<double> beats = tp.beats;
    if (beats.empty())
        for (double t = tp.phase; t < odf_.size() / fr_; t += 1.0 / tp.hz) beats.push_back(t);
    const int n = static_cast<int>(beats.size());
    if (n < 16) return 0;

    const int size = 2048;
    RealFft fft(size);
    std::vector<float> buf(size), re(fft.bins()), im(fft.bins());
    std::vector<std::array<float, 12>> chroma(n);
    std::vector<float> level(n, 0.0f);
    for (int b = 0; b < n; ++b) {
        chroma[b].fill(0);
        const int64_t from = static_cast<int64_t>((beats[b] + 0.02) * fd_);
        if (from < 0 || from + size > static_cast<int64_t>(mono_.size())) continue;
        for (int i = 0; i < size; ++i)
            buf[i] = mono_[from + i] * static_cast<float>(0.5 - 0.5 * std::cos(kTwoPi * i / size));
        fft.forward(buf.data(), re.data(), im.data());
        float norm = 1e-6f, e = 0;
        for (int k = 8; k < fft.bins(); ++k) {
            const double hz = k * fd_ / size;
            const float m = std::sqrt(re[k] * re[k] + im[k] * im[k]);
            e += m * m;
            if (hz > 1200) continue;
            const int pc = (static_cast<int>(std::lround(12.0 * std::log2(hz / 440.0))) + 9 + 1200) % 12;
            chroma[b][pc] += m;
        }
        for (float v : chroma[b]) norm = std::max(norm, v);
        for (float& v : chroma[b]) v /= norm;
        level[b] = std::log(1e-4f + e);
    }
    const auto odfAt = [&](const std::vector<float>& o, double sec) {
        const int c = static_cast<int>((sec - (kWin * 0.5) / fd_) * fr_);
        float m = 0;
        for (int i = std::max(0, c - 4); i <= c + 7 && i < static_cast<int>(o.size()); ++i) m = std::max(m, o[i]);
        return std::min(m, 12.0f);
    };
    std::array<double, 4> score{};
    for (int b = 4; b + 4 < n; ++b) {
        float change = 0;
        for (int k = 0; k < 12; ++k) change += std::fabs(chroma[b][k] - chroma[b - 1][k]);
        float before = 0, after = 0;
        for (int k = 1; k <= 4; ++k) before += level[b - k];
        for (int k = 0; k < 4; ++k) after += level[b + k];
        const float jump = std::min(6.0f, std::fabs(after - before));
        score[b & 3] += 0.30 * change + 0.9 * jump + 0.05 * odfAt(odfLow_, beats[b]) - 0.045 * odfAt(odfMid_, beats[b]);
    }
    return static_cast<int>(std::max_element(score.begin(), score.end()) - score.begin());
}

void Analyzer::findOnsets(Analysis& a) const {
    const int n = static_cast<int>(odf_.size());
    if (n < 16) return;
    const float strong = percentile(odf_, 0.985) * 0.30f;
    const double hopSec = static_cast<double>(envHop_) / sr_;
    double last = -1;
    for (int t = 3; t + 3 < n; ++t) {
        const float v = odf_[t];
        if (v < strong || v < odf_[t - 1] || v <= odf_[t + 1] || v < odf_[t - 2] || v <= odf_[t + 2]) continue;
        const double sec = t / fr_ + (kWin * 0.5) / fd_;
        const int c = static_cast<int>(sec / hopSec);
        double top = 0;
        int at = -1;
        for (int i = std::max(4, c - 26); i < std::min(static_cast<int>(envF_.size()), c + 24); ++i) {
            const double rise = std::log((envF_[i] + 0.003) / (envF_[i - 2] + 0.003));
            if (rise > top) {
                top = rise;
                at = i;
            }
        }
        if (at < 0 || top < 0.55) continue;
        const double when = (at - 1) * hopSec;
        if (when - last < 0.055) continue;
        last = when;
        a.onsets.push_back(static_cast<int32_t>(when * sr_));
    }
}

void Analyzer::findKey(Analysis& a) const {
    const int size = 8192, hop = 4096, n = static_cast<int>(mono_.size());
    if (n < size * 2) return;
    RealFft fft(size);
    std::vector<float> win(size), buf(size), re(fft.bins()), im(fft.bins()), mag(fft.bins());
    for (int i = 0; i < size; ++i) win[i] = static_cast<float>(0.5 - 0.5 * std::cos(kTwoPi * i / size));
    const int kLo = static_cast<int>(60.0 * size / fd_), kHi = std::min(fft.bins() - 2, static_cast<int>(1900.0 * size / fd_));

    struct Peak {
        float note, weight;
    };
    std::vector<std::vector<Peak>> frames;
    Cpx tuning;
    for (int s = 0; s + size <= n; s += hop) {
        for (int i = 0; i < size; ++i) buf[i] = mono_[s + i] * win[i];
        fft.forward(buf.data(), re.data(), im.data());
        float top = 0;
        for (int k = kLo - 1; k <= kHi + 1; ++k) {
            mag[k] = std::sqrt(re[k] * re[k] + im[k] * im[k]);
            top = std::max(top, mag[k]);
        }
        if (top < 0.5f) continue;
        std::vector<Peak> peaks;
        for (int k = kLo; k <= kHi; ++k) {
            if (mag[k] <= mag[k - 1] || mag[k] < mag[k + 1] || mag[k] < top * 0.02f) continue;
            const float den = mag[k - 1] - 2 * mag[k] + mag[k + 1];
            const double pos = k + (std::fabs(den) > 1e-9f ? 0.5 * (mag[k - 1] - mag[k + 1]) / den : 0.0);
            const double note = 69.0 + 12.0 * std::log2(pos * fd_ / size / 440.0);
            float w = std::sqrt(mag[k] / top);
            // The fifth partial of a bass note is a major third: discount partials of louder notes.
            for (const int h : {3, 5, 6, 7}) {
                const int at = static_cast<int>(std::lround(pos / h));
                if (at < kLo) break;
                if (std::max(mag[at], std::max(mag[at - 1], mag[at + 1])) > mag[k] * 0.8f) {
                    w *= 0.3f;
                    break;
                }
            }
            peaks.push_back({static_cast<float>(note), w});
            tuning.re += w * std::cos(kTwoPi * note);
            tuning.im += w * std::sin(kTwoPi * note);
        }
        frames.push_back(std::move(peaks));
    }
    if (frames.empty()) return;
    const double detune = tuning.phase() / kTwoPi;
    std::array<double, 12> chroma{};
    for (const auto& fr : frames) {
        std::array<double, 12> c{};
        double sum = 1e-9;
        for (const Peak& p : fr) {
            const double note = p.note - detune, near = std::round(note), off = note - near;
            const int pc = ((static_cast<int>(near) % 12) + 12) % 12;
            const double w = p.weight * std::exp(-off * off * 18.0) * (near < 52 ? 1.25 : 1.0);
            c[pc] += w;
            sum += w;
        }
        for (int k = 0; k < 12; ++k) chroma[k] += c[k] / sum;
    }

    // Weighted for club music: minor keys lean on the seventh and share no leading tone.
    static constexpr double kMajor[12] = {6.6, 2.0, 3.5, 2.2, 4.6, 4.0, 2.3, 5.4, 2.3, 3.7, 2.2, 2.9};
    static constexpr double kMinor[12] = {6.7, 2.2, 3.5, 5.2, 2.1, 3.8, 2.2, 5.2, 3.6, 2.3, 3.9, 2.4};
    const double cm = std::accumulate(chroma.begin(), chroma.end(), 0.0) / 12;
    double best = -2, second = -2;
    for (int mode = 0; mode < 2; ++mode) {
        const double* prof = mode ? kMinor : kMajor;
        const double pm = std::accumulate(prof, prof + 12, 0.0) / 12;
        for (int root = 0; root < 12; ++root) {
            double xy = 0, xx = 1e-12, yy = 1e-12;
            for (int k = 0; k < 12; ++k) {
                const double x = chroma[(k + root) % 12] - cm, y = prof[k] - pm;
                xy += x * y;
                xx += x * x;
                yy += y * y;
            }
            // Relative keys share every note; club music is minor far more often than not.
            const double rho = xy / std::sqrt(xx * yy) + (mode ? 0.02 : 0.0);
            if (rho > best) {
                second = best;
                best = rho;
                a.key = mode * 12 + root;
            } else if (rho > second) {
                second = rho;
            }
        }
    }
    a.keyConfidence = clampT(static_cast<float>((best - second) * 6.0 + best * 0.4), 0.0f, 1.0f);
}

void Analyzer::loudness(Analysis& a) const {
    // ITU-R BS.1770 gating on 400 ms blocks with 75 % overlap.
    std::vector<double> blocks;
    for (size_t i = 0; i + 4 <= loud_.size(); ++i)
        blocks.push_back((loud_[i] + loud_[i + 1] + loud_[i + 2] + loud_[i + 3]) / 4.0);
    const auto lufs = [](double e) { return -0.691 + 10.0 * std::log10(std::max(e, 1e-12)); };
    const auto gated = [&](double thr) {
        double s = 0;
        int c = 0;
        for (double e : blocks)
            if (lufs(e) > thr) {
                s += e;
                ++c;
            }
        return c ? lufs(s / c) : -70.0;
    };
    a.lufs = static_cast<float>(gated(gated(-70.0) - 10.0));
    a.peak = peak_;
}

// Splits the track in eight-bar phrases, merges alike neighbours and names them by energy.
void Analyzer::findSections(Analysis& a) const {
    if (a.anchors.empty() || a.bpm <= 0) return;
    const BeatGrid grid(a.anchors);
    const double lastBeat = grid.beatAt(static_cast<double>(a.lastSound));
    const double hopF = envHop_;
    constexpr int kPhrase = 16;
    struct Bar {
        double beat;
        float low, full, busy;
    };
    std::vector<Bar> bars;
    const double first = std::ceil(grid.beatAt(static_cast<double>(a.firstSound)) / 4.0 - 0.3) * 4.0;
    for (double b = first; b + 4 <= lastBeat + 2; b += 4) {
        const int64_t i0 = static_cast<int64_t>(grid.frameAt(b) / hopF), i1 = static_cast<int64_t>(grid.frameAt(b + 4) / hopF);
        double lo = 0, fu = 0;
        int c = 0;
        for (int64_t i = std::max<int64_t>(0, i0); i < i1 && i < static_cast<int64_t>(envF_.size()); ++i, ++c) {
            lo += envL_[i] * envL_[i];
            fu += envF_[i] * envF_[i];
        }
        double busy = 0;
        const int o0 = static_cast<int>(grid.frameAt(b) / sr_ * fr_), o1 = static_cast<int>(grid.frameAt(b + 4) / sr_ * fr_);
        for (int i = std::max(0, o0); i < o1 && i < static_cast<int>(odfHigh_.size()); ++i) busy += std::min(8.0f, odfHigh_[i] + odfLow_[i]);
        c = std::max(1, c);
        bars.push_back({b, static_cast<float>(std::sqrt(lo / c)), static_cast<float>(std::sqrt(fu / c)), static_cast<float>(busy / std::max(1, o1 - o0))});
    }
    if (bars.size() < 8) return;
    const auto norm = [&](float Bar::*f) {
        std::vector<float> v;
        for (const Bar& b : bars) v.push_back(b.*f);
        const float hi = percentile(v, 0.92) + 1e-6f;
        for (Bar& b : bars) b.*f = std::min(1.2f, b.*f / hi);
    };
    norm(&Bar::low);
    norm(&Bar::full);
    norm(&Bar::busy);

    // Phrases of four bars, on the bar offset where changes line up best.
    constexpr int kBars = kPhrase / 4;
    int offset = 0;
    double top = -1;
    for (int o = 0; o < kBars; ++o) {
        double s = 0;
        for (size_t i = o; i < bars.size(); i += kBars) {
            if (i < 2 || i + 2 > bars.size()) continue;
            s += std::fabs(bars[i].low + bars[i + 1 < bars.size() ? i + 1 : i].low - bars[i - 1].low - bars[i - 2].low) +
                 std::fabs(bars[i].full - bars[i - 1].full);
        }
        s /= static_cast<double>((bars.size() - o + kBars - 1) / kBars);
        if (s > top) {
            top = s;
            offset = o;
        }
    }
    struct Part {
        double beat;
        float low, full, busy;
        int bars;
    };
    std::vector<Part> parts;
    for (size_t i = 0; i < bars.size();) {
        const size_t end = i == 0 && offset > 0 ? static_cast<size_t>(offset) : std::min(bars.size(), i + kBars);
        Part p{bars[i].beat, 0, 0, 0, 0};
        for (size_t k = i; k < end; ++k, ++p.bars) {
            p.low += bars[k].low;
            p.full += bars[k].full;
            p.busy += bars[k].busy;
        }
        p.low /= p.bars;
        p.full /= p.bars;
        p.busy /= p.bars;
        if (!parts.empty() && std::fabs(parts.back().low - p.low) < 0.20f && std::fabs(parts.back().full - p.full) < 0.17f &&
            std::fabs(parts.back().busy - p.busy) < 0.26f) {
            Part& q = parts.back();
            const float wa = static_cast<float>(q.bars), wb = static_cast<float>(p.bars), w = wa + wb;
            q.low = (q.low * wa + p.low * wb) / w;
            q.full = (q.full * wa + p.full * wb) / w;
            q.busy = (q.busy * wa + p.busy * wb) / w;
            q.bars += p.bars;
        } else {
            parts.push_back(p);
        }
        i = end;
    }
    for (size_t i = 0; i < parts.size(); ++i) {
        const Part& p = parts[i];
        const float e = clampT(0.45f * p.low + 0.35f * p.full + 0.20f * p.busy, 0.0f, 1.0f);
        SectionKind k;
        if (i == 0 && e < 0.86f) k = SectionKind::Intro;
        else if (i + 1 == parts.size() && e < 0.86f) k = SectionKind::Outro;
        else if (p.low < 0.45f) k = (i + 1 < parts.size() && parts[i + 1].low > 0.75f && p.bars <= 4 && p.busy > 0.5f) ? SectionKind::Build : SectionKind::Break;
        else if (e > 0.82f) k = SectionKind::Drop;
        else k = SectionKind::Verse;
        a.sections.push_back({p.beat, static_cast<uint8_t>(k), static_cast<uint8_t>(std::lround(e * 255))});
    }
}

std::shared_ptr<Analysis> Analyzer::finish(const std::atomic<bool>* cancel) {
    const auto stop = [&] { return cancel && cancel->load(std::memory_order_relaxed); };
    auto a = std::make_shared<Analysis>();
    a->sampleRate = sr_;
    a->frames = frames_;
    a->wave.assign(wave_.begin(), wave_.begin() + static_cast<long>(waveCount_.load()) * 3);
    loudness(*a);

    const float gate = std::max(0.0025f, peak_ * 0.012f);
    size_t i0 = 0, i1 = envF_.size();
    while (i0 < envF_.size() && envF_[i0] < gate) ++i0;
    while (i1 > i0 && envF_[i1 - 1] < gate) --i1;
    a->firstSound = i0 >= envF_.size() ? 0 : static_cast<int64_t>(i0) * envHop_;
    a->lastSound = i1 == 0 ? frames_ : std::min<int64_t>(frames_, static_cast<int64_t>(i1) * envHop_);

    if (stop()) return nullptr;
    onsetFunction();
    if (stop()) return nullptr;
    const Tempo t = findTempo();
    if (t.hz > 0) {
        a->steady = t.steady;
        a->beatConfidence = t.confidence;
        const int down = findDownbeat(t);
        if (t.steady) {
            a->bpm = t.hz * 60.0;
            const double fpb = sr_ / t.hz;
            a->anchors.push_back({t.phase * sr_ + down * fpb, 0.0, fpb});
        } else {
            const int n = static_cast<int>(t.beats.size());
            for (int b = down; b + 4 < n; b += 4) {
                // Snap each bar to the local envelope attack, then average the four beats.
                a->anchors.push_back({t.beats[b] * sr_, static_cast<double>(b - down), 0.0});
            }
            if (a->anchors.size() < 2) {
                const double fpb = sr_ / t.hz;
                a->anchors = {{t.beats.front() * sr_, 0.0, fpb}};
            } else {
                a->anchors.back().framesPerBeat = (a->anchors.back().frame - a->anchors[a->anchors.size() - 2].frame) / 4.0;
            }
            const BeatGrid g(a->anchors);
            a->anchors = g.anchors();
            const auto& front = a->anchors.front();
            const auto& back = a->anchors.back();
            a->bpm = a->anchors.size() > 1 ? 60.0 * sr_ * (back.beat - front.beat) / (back.frame - front.frame) : t.hz * 60.0;
        }
    }
    if (stop()) return nullptr;
    findOnsets(*a);
    findKey(*a);
    if (stop()) return nullptr;
    findSections(*a);
    return a;
}

// --- storage -------------------------------------------------------------------------------------

namespace {
constexpr uint32_t kMagic = 0x31524353;  // "SCR1"
constexpr uint32_t kVersion = 3;

template <typename T>
bool put(FILE* f, const T& v) { return std::fwrite(&v, sizeof(T), 1, f) == 1; }
template <typename T>
bool get(FILE* f, T& v) { return std::fread(&v, sizeof(T), 1, f) == 1; }
template <typename T>
bool putVec(FILE* f, const std::vector<T>& v) {
    const uint32_t n = static_cast<uint32_t>(v.size());
    return put(f, n) && (n == 0 || std::fwrite(v.data(), sizeof(T), n, f) == n);
}
template <typename T>
bool getVec(FILE* f, std::vector<T>& v, uint32_t limit) {
    uint32_t n = 0;
    if (!get(f, n) || n > limit) return false;
    v.resize(n);
    return n == 0 || std::fread(v.data(), sizeof(T), n, f) == n;
}
}  // namespace

bool Analysis::save(const std::string& path) const {
    const std::string tmp = path + ".tmp";
    FILE* f = std::fopen(tmp.c_str(), "wb");
    if (!f) return false;
    bool ok = put(f, kMagic) && put(f, kVersion) && put(f, sampleRate) && put(f, frames) && put(f, bpm) &&
              put(f, static_cast<uint8_t>(steady)) && put(f, beatConfidence) && put(f, key) && put(f, keyConfidence) &&
              put(f, lufs) && put(f, peak) && put(f, firstSound) && put(f, lastSound) && putVec(f, anchors) &&
              putVec(f, onsets) && putVec(f, sections) && putVec(f, wave);
    ok = std::fclose(f) == 0 && ok;
    if (ok) ok = std::rename(tmp.c_str(), path.c_str()) == 0;
    if (!ok) std::remove(tmp.c_str());
    return ok;
}

std::shared_ptr<Analysis> Analysis::load(const std::string& path) {
    FILE* f = std::fopen(path.c_str(), "rb");
    if (!f) return nullptr;
    auto a = std::make_shared<Analysis>();
    uint32_t magic = 0, version = 0;
    uint8_t st = 1;
    const bool ok = get(f, magic) && magic == kMagic && get(f, version) && (version == kVersion || version == 2) && get(f, a->sampleRate) &&
                    get(f, a->frames) && get(f, a->bpm) && get(f, st) && get(f, a->beatConfidence) && get(f, a->key) &&
                    get(f, a->keyConfidence) && get(f, a->lufs) && get(f, a->peak) && get(f, a->firstSound) &&
                    get(f, a->lastSound) && getVec(f, a->anchors, 1u << 20) && getVec(f, a->onsets, 1u << 24) &&
                    getVec(f, a->sections, 1u << 16) && getVec(f, a->wave, 1u << 28);
    std::fclose(f);
    if (!ok) return nullptr;
    // Up to version 2 a measured grid could look like one corrected by hand.
    if (version == 2) a->beatConfidence = std::min(a->beatConfidence, kSureEnough);
    a->steady = st != 0;
    return a;
}

}  // namespace rille
