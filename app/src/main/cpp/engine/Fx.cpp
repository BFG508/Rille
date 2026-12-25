#include "Fx.h"

#include <cstdlib>

namespace rille {

namespace {
constexpr int kFdnSize = 8192;  // per line, power of two
constexpr float kFdnMs[8] = {31.7f, 37.3f, 41.9f, 47.1f, 53.9f, 59.3f, 67.1f, 73.7f};

inline float softClip(float x) { return std::tanh(x); }
}  // namespace

void FxVoice::setup(float sampleRate) {
    sr_ = sampleRate;
    // calloc keeps the pages unmapped until an effect is really used.
    if (!l_) l_.reset(static_cast<float*>(std::calloc(kSize, sizeof(float))));
    if (!r_) r_.reset(static_cast<float*>(std::calloc(kSize, sizeof(float))));
    type_ = FxType::Count;
    running_ = false;
}

void FxVoice::restart(FxType type) {
    type_ = type;
    written_ = 0;
    w_ = 0;
    send_.snap(0);
    wet_.snap(0);
    tapA_ = tapB_ = 0;
    tapMix_ = 1.0f;
    loL_ = loR_ = hiL_ = hiR_ = 0;
    quiet_ = 0;
    std::memset(ap_, 0, sizeof(ap_));
    std::memset(fb_, 0, sizeof(fb_));
    std::memset(svf_, 0, sizeof(svf_));
    std::memset(damp_, 0, sizeof(damp_));
    fdnW_ = 0;
    gateEnv_ = 1.0f;
    rollLen_ = rollPos_ = 0;
    rollRec_ = 0;
    holdPhase_ = 1.0f;
    if (type == FxType::Reverb) {
        std::memset(l_.get(), 0, sizeof(float) * kFdnSize * 8);
        std::memset(r_.get(), 0, sizeof(float) * 8192);
    }
}

float FxVoice::read(const float* line, double delay) const {
    if (delay < 2.0) delay = 2.0;
    if (delay + 3.0 > static_cast<double>(written_)) return 0.0f;
    const double at = static_cast<double>(w_) - delay;
    const double fl = std::floor(at);
    const float f = static_cast<float>(at - fl);
    const int i = static_cast<int>(fl);
    const float a = line[(i - 1) & kMask], b = line[i & kMask], c = line[(i + 1) & kMask], d = line[(i + 2) & kMask];
    const float c1 = 0.5f * (c - a), c2 = a - 2.5f * b + 2.0f * c - 0.5f * d, c3 = 0.5f * (d - a) + 1.5f * (b - c);
    return ((c3 * f + c2) * f + c1) * f + b;
}

void FxVoice::process(const FxParams& p, const FxClock& c, StereoBlock& b, int n) {
    if (!l_ || !r_) return;
    if (p.type != type_ || (!running_ && p.on)) {
        if (!p.on && p.type != type_) {
            running_ = false;
            return;
        }
        restart(p.type);
        amount_.snap(p.amount);
        running_ = true;
    }
    send_.target = p.on ? 1.0f : 0.0f;
    amount_.target = p.amount;
    switch (type_) {
        case FxType::Echo:
        case FxType::PingPong:
        case FxType::Dub: delayFx(p, c, b, n); break;
        case FxType::Reverb: reverb(p, b, n); break;
        case FxType::Flanger: flanger(p, c, b, n); break;
        case FxType::Phaser: phaser(p, c, b, n); break;
        case FxType::Sweep: sweep(p, c, b, n); break;
        case FxType::Gate: gate(p, c, b, n); break;
        case FxType::Roll: roll(p, c, b, n); break;
        case FxType::Crush: crush(p, b, n); break;
        case FxType::Drive: drive(p, b, n); break;
        case FxType::Noise: noise(p, b, n); break;
        default: break;
    }
    const bool rings = type_ == FxType::Echo || type_ == FxType::PingPong || type_ == FxType::Dub || type_ == FxType::Reverb;
    if (!p.on && send_.value <= 0.0f && (!rings || quiet_ > 1.6f * sr_)) running_ = false;
}

void FxVoice::delayFx(const FxParams& p, const FxClock& c, StereoBlock& b, int n) {
    double beats = p.beats;
    while (beats / c.beatsPerFrame > kSize - 64) beats *= 0.5;
    const double want = beats / c.beatsPerFrame;
    const bool dub = type_ == FxType::Dub, pong = type_ == FxType::PingPong;
    if (tapB_ <= 0) tapA_ = tapB_ = want;
    if (!dub && tapMix_ >= 1.0f && std::fabs(want - tapB_) > tapB_ * 0.0005) {
        tapA_ = tapB_;
        tapB_ = want;
        tapMix_ = 0.0f;
    }
    wet_.target = p.wet;
    const auto [s0, ss] = send_.ramp(n, sr_);
    const auto [w0, ws] = wet_.ramp(n, sr_);
    const float fb = 0.18f + 0.76f * amount_.ramp(n, sr_).first;
    const float loK = 1.0f - std::exp(-2 * kPi * (dub ? 2400.0f : 7500.0f) / sr_);
    const float hiK = 1.0f - std::exp(-2 * kPi * (dub ? 120.0f : 170.0f) / sr_);
    const float glide = 1.0f - std::exp(-1.0f / (0.09f * sr_));
    const float mixStep = 1.0f / (0.030f * sr_);
    float *dl = l_.get(), *dr = r_.get();
    float energy = 0;
    for (int i = 0; i < n; ++i) {
        const float k = static_cast<float>(i + 1);
        const float send = s0 + ss * k, wet = w0 + ws * k;
        float yl, yr;
        if (dub) {
            tapB_ += (want - tapB_) * glide;
            wow_ += 0.7 / sr_;
            if (wow_ >= 1) wow_ -= 1;
            const double d = tapB_ + std::sin(2 * kPiD * wow_) * 0.0009 * sr_;
            yl = read(dl, d);
            yr = read(dr, d);
        } else if (tapMix_ < 1.0f) {
            yl = read(dl, tapA_) * (1 - tapMix_) + read(dl, tapB_) * tapMix_;
            yr = read(dr, tapA_) * (1 - tapMix_) + read(dr, tapB_) * tapMix_;
            tapMix_ = std::min(1.0f, tapMix_ + mixStep);
        } else {
            yl = read(dl, tapB_);
            yr = read(dr, tapB_);
        }
        loL_ += (yl - loL_) * loK;
        loR_ += (yr - loR_) * loK;
        hiL_ += (loL_ - hiL_) * hiK;
        hiR_ += (loR_ - hiR_) * hiK;
        float fl = (loL_ - hiL_) * fb, fr = (loR_ - hiR_) * fb;
        if (dub) {
            fl = softClip(fl * 1.4f) * 0.76f;
            fr = softClip(fr * 1.4f) * 0.76f;
        }
        const float inL = b.l[i] * send, inR = b.r[i] * send;
        if (pong) {
            dl[w_] = (inL + inR) * 0.6f + fr;
            dr[w_] = fl;
        } else {
            dl[w_] = inL + fl;
            dr[w_] = inR + fr;
        }
        w_ = (w_ + 1) & kMask;
        ++written_;
        b.l[i] += yl * wet;
        b.r[i] += yr * wet;
        energy = std::max(energy, std::fabs(yl) + std::fabs(yr) + std::fabs(inL) + std::fabs(inR));
    }
    quiet_ = energy < 3e-4f ? quiet_ + static_cast<float>(n) : 0.0f;
}

void FxVoice::reverb(const FxParams& p, StereoBlock& b, int n) {
    wet_.target = p.wet;
    const auto [s0, ss] = send_.ramp(n, sr_);
    const auto [w0, ws] = wet_.ramp(n, sr_);
    const float a = amount_.ramp(n, sr_).first;
    const float rt = 0.5f * std::pow(16.0f, a);  // 0.5 s .. 8 s
    const float scale = std::min(1.0f, static_cast<float>(kFdnSize - 64) / (kFdnMs[7] * 0.001f * sr_));
    int len[8];
    float gain[8];
    for (int k = 0; k < 8; ++k) {
        len[k] = static_cast<int>(kFdnMs[k] * 0.001f * sr_ * scale) | 1;
        gain[k] = std::pow(10.0f, -3.0f * static_cast<float>(len[k]) / (rt * sr_));
    }
    const float dampK = 1.0f - std::exp(-2 * kPi * (6500.0f - 2500.0f * a) / sr_);
    const float hiK = 1.0f - std::exp(-2 * kPi * 190.0f / sr_);
    float* mem = l_.get();
    float* dif = r_.get();
    static constexpr int kDif[4] = {229, 397, 631, 953};
    float energy = 0;
    for (int i = 0; i < n; ++i) {
        const float k1 = static_cast<float>(i + 1);
        const float send = s0 + ss * k1, wet = w0 + ws * k1;
        const float inL = b.l[i] * send, inR = b.r[i] * send;
        hiL_ += (inL - hiL_) * hiK;
        hiR_ += (inR - hiR_) * hiK;
        float xl = inL - hiL_, xr = inR - hiR_;
        for (int s = 0; s < 4; ++s) {
            float* line = dif + s * 2048;
            float& x = (s & 1) ? xr : xl;
            const float d = line[(fdnW_ - kDif[s]) & 2047];
            const float v = x - 0.62f * d;
            line[fdnW_ & 2047] = v;
            x = d + 0.62f * v;
        }
        float y[8], sum = 0;
        for (int k = 0; k < 8; ++k) {
            const float d = mem[k * kFdnSize + ((fdnW_ - len[k]) & (kFdnSize - 1))];
            damp_[k] += (d - damp_[k]) * dampK;
            y[k] = damp_[k] * gain[k];
            sum += y[k];
        }
        sum *= 0.25f;  // Householder: I - 2/N
        for (int k = 0; k < 8; ++k)
            mem[k * kFdnSize + (fdnW_ & (kFdnSize - 1))] = y[k] - sum + ((k & 1) ? xr : xl) * 0.42f;
        ++fdnW_;
        const float ol = y[0] - y[2] + y[4] - y[6] + 0.5f * (y[1] - y[5]);
        const float orr = y[1] - y[3] + y[5] - y[7] + 0.5f * (y[2] - y[6]);
        b.l[i] = b.l[i] * (1.0f - 0.35f * wet) + ol * wet * 0.9f;
        b.r[i] = b.r[i] * (1.0f - 0.35f * wet) + orr * wet * 0.9f;
        energy = std::max(energy, std::fabs(ol) + std::fabs(orr) + std::fabs(inL) + std::fabs(inR));
    }
    quiet_ = energy < 3e-4f ? quiet_ + static_cast<float>(n) * 8.0f : 0.0f;
}

void FxVoice::flanger(const FxParams& p, const FxClock& c, StereoBlock& b, int n) {
    wet_.target = p.on ? p.wet : 0.0f;
    send_.ramp(n, sr_);
    const auto [w0, ws] = wet_.ramp(n, sr_);
    const float fb = 0.15f + 0.75f * amount_.ramp(n, sr_).first;
    const double inc = c.beatsPerFrame / p.beats, ph = c.beat / p.beats;
    float *dl = l_.get(), *dr = r_.get();
    for (int i = 0; i < n; ++i) {
        const float wet = w0 + ws * static_cast<float>(i + 1);
        const float lfo = 0.5f - 0.5f * std::cos(2 * kPi * static_cast<float>(ph + inc * i - std::floor(ph + inc * i)));
        const double d = (0.0004 + 0.0068 * lfo * lfo) * sr_;
        const float yl = read(dl, d), yr = read(dr, d);
        dl[w_] = b.l[i] + yl * fb;
        dr[w_] = b.r[i] + yr * fb;
        w_ = (w_ + 1) & kMask;
        ++written_;
        const float norm = 1.0f / (1.0f + 0.45f * wet);
        b.l[i] = (b.l[i] + yl * wet) * norm;
        b.r[i] = (b.r[i] + yr * wet) * norm;
    }
}

void FxVoice::phaser(const FxParams& p, const FxClock& c, StereoBlock& b, int n) {
    wet_.target = p.on ? p.wet : 0.0f;
    send_.ramp(n, sr_);
    const auto [w0, ws] = wet_.ramp(n, sr_);
    const float fb = 0.2f + 0.65f * amount_.ramp(n, sr_).first;
    const float lfo = 0.5f - 0.5f * std::cos(2 * kPi * static_cast<float>(c.beat / p.beats - std::floor(c.beat / p.beats)));
    const float hz = 180.0f * std::pow(22.0f, lfo);
    const float t = std::tan(kPi * std::min(hz, sr_ * 0.45f) / sr_), a = (t - 1) / (t + 1);
    for (int ch = 0; ch < 2; ++ch) {
        float* x = ch ? b.r : b.l;
        for (int i = 0; i < n; ++i) {
            const float wet = w0 + ws * static_cast<float>(i + 1);
            float v = x[i] + fb_[ch] * fb;
            for (float& z : ap_[ch]) {
                const float y = a * v + z;
                z = v - a * y;
                v = y;
            }
            fb_[ch] = v;
            x[i] = x[i] * (1.0f - 0.5f * wet) + v * 0.5f * wet;
        }
    }
}

void FxVoice::sweep(const FxParams& p, const FxClock& c, StereoBlock& b, int n) {
    wet_.target = p.on ? p.wet : 0.0f;
    send_.ramp(n, sr_);
    const auto [w0, ws] = wet_.ramp(n, sr_);
    const float lfo = 0.5f - 0.5f * std::cos(2 * kPi * static_cast<float>(c.beat / p.beats - std::floor(c.beat / p.beats)));
    const float hz = 130.0f * std::pow(75.0f, lfo);
    const float g = std::tan(kPi * std::min(hz, sr_ * 0.45f) / sr_);
    const float k = 1.0f / (0.8f + 5.0f * amount_.ramp(n, sr_).first);
    const float a1 = 1 / (1 + g * (g + k)), a2 = g * a1, a3 = g * a2;
    for (int ch = 0; ch < 2; ++ch) {
        float* x = ch ? b.r : b.l;
        float* s = svf_[ch];
        for (int i = 0; i < n; ++i) {
            const float v3 = x[i] - s[1], v1 = a1 * s[0] + a2 * v3, v2 = s[1] + a2 * s[0] + a3 * v3;
            s[0] = 2 * v1 - s[0];
            s[1] = 2 * v2 - s[1];
            x[i] += (v2 - x[i]) * (w0 + ws * static_cast<float>(i + 1));
        }
    }
}

void FxVoice::gate(const FxParams& p, const FxClock& c, StereoBlock& b, int n) {
    wet_.target = p.on ? p.wet : 0.0f;
    send_.ramp(n, sr_);
    const auto [w0, ws] = wet_.ramp(n, sr_);
    const float duty = 0.85f - 0.70f * amount_.ramp(n, sr_).first;
    const float k = 1.0f - std::exp(-1.0f / (0.0016f * sr_));
    const double inc = c.beatsPerFrame / p.beats, ph = c.beat / p.beats;
    for (int i = 0; i < n; ++i) {
        const double at = ph + inc * i;
        const float open = at - std::floor(at) < duty ? 1.0f : 0.0f;
        gateEnv_ += (open - gateEnv_) * k;
        const float g = 1.0f - (w0 + ws * static_cast<float>(i + 1)) * (1.0f - gateEnv_);
        b.l[i] *= g;
        b.r[i] *= g;
    }
}

void FxVoice::roll(const FxParams& p, const FxClock& c, StereoBlock& b, int n) {
    wet_.target = p.on ? p.wet : 0.0f;
    send_.ramp(n, sr_);
    const auto [w0, ws] = wet_.ramp(n, sr_);
    double beats = p.beats;
    while (beats / c.beatsPerFrame > kSize - 64) beats *= 0.5;
    const double len = beats / c.beatsPerFrame;
    if (rollLen_ <= 0) rollLen_ = len;
    if (std::fabs(len - rollLen_) > 1.0) {
        if (len > static_cast<double>(rollRec_)) rollRec_ = 0;  // longer than what was caught: catch again
        rollLen_ = len;
        rollPos_ = 0;
    }
    const float tone = amount_.ramp(n, sr_).first;
    const float loK = 1.0f - std::exp(-2 * kPi * std::min(18000.0f * std::pow(0.03f, tone), sr_ * 0.45f) / sr_);
    const int L = static_cast<int>(rollLen_), xf = std::min(96, L / 8);
    float *dl = l_.get(), *dr = r_.get();
    for (int i = 0; i < n; ++i) {
        const float wet = w0 + ws * static_cast<float>(i + 1);
        if (rollRec_ < L + xf && rollRec_ < kSize) {
            dl[rollRec_] = b.l[i];
            dr[rollRec_] = b.r[i];
            ++rollRec_;
            if (rollRec_ <= L) continue;
        }
        const int at = static_cast<int>(rollPos_);
        float yl = dl[at], yr = dr[at];
        if (at < xf && rollRec_ >= L + xf) {
            const float g = static_cast<float>(at) / static_cast<float>(xf);
            yl = yl * g + dl[L + at] * (1 - g);
            yr = yr * g + dr[L + at] * (1 - g);
        }
        rollPos_ += 1.0;
        if (rollPos_ >= L) rollPos_ -= L;
        loL_ += (yl - loL_) * loK;
        loR_ += (yr - loR_) * loK;
        if (tone > 0.01f) {
            yl = loL_;
            yr = loR_;
        }
        b.l[i] += (yl - b.l[i]) * wet;
        b.r[i] += (yr - b.r[i]) * wet;
    }
}

void FxVoice::crush(const FxParams& p, StereoBlock& b, int n) {
    wet_.target = p.on ? p.wet : 0.0f;
    send_.ramp(n, sr_);
    const auto [w0, ws] = wet_.ramp(n, sr_);
    const float a = amount_.ramp(n, sr_).first;
    const float rate = std::pow(0.035f, a) * std::min(1.0f, 44100.0f / sr_);
    const float levels = std::pow(2.0f, 14.0f - 10.5f * a);
    for (int i = 0; i < n; ++i) {
        holdPhase_ += rate;
        if (holdPhase_ >= 1.0f) {
            holdPhase_ -= 1.0f;
            holdL_ = std::floor(b.l[i] * levels + 0.5f) / levels;
            holdR_ = std::floor(b.r[i] * levels + 0.5f) / levels;
        }
        const float wet = w0 + ws * static_cast<float>(i + 1);
        b.l[i] += (holdL_ - b.l[i]) * wet;
        b.r[i] += (holdR_ - b.r[i]) * wet;
    }
}

void FxVoice::drive(const FxParams& p, StereoBlock& b, int n) {
    wet_.target = p.on ? p.wet : 0.0f;
    send_.ramp(n, sr_);
    const auto [w0, ws] = wet_.ramp(n, sr_);
    const float a = amount_.ramp(n, sr_).first;
    const float g = std::pow(18.0f, a) * 1.2f, comp = 0.9f / softClip(0.55f * g);
    const float loK = 1.0f - std::exp(-2 * kPi * (12000.0f - 6000.0f * a) / sr_);
    for (int i = 0; i < n; ++i) {
        const float wet = w0 + ws * static_cast<float>(i + 1);
        const float dl = softClip((b.l[i] + 0.06f * a) * g) * comp * 0.55f, dr = softClip((b.r[i] + 0.06f * a) * g) * comp * 0.55f;
        loL_ += (dl - loL_) * loK;
        loR_ += (dr - loR_) * loK;
        hiL_ += (loL_ - hiL_) * 0.002f;  // removes the bias offset
        hiR_ += (loR_ - hiR_) * 0.002f;
        b.l[i] += (loL_ - hiL_ - b.l[i]) * wet;
        b.r[i] += (loR_ - hiR_ - b.r[i]) * wet;
    }
}

void FxVoice::noise(const FxParams& p, StereoBlock& b, int n) {
    wet_.target = p.on ? p.wet : 0.0f;
    send_.ramp(n, sr_);
    const auto [w0, ws] = wet_.ramp(n, sr_);
    const float hz = 180.0f * std::pow(60.0f, amount_.ramp(n, sr_).first);
    const float g = std::tan(kPi * std::min(hz, sr_ * 0.45f) / sr_), k = 0.55f;
    const float a1 = 1 / (1 + g * (g + k)), a2 = g * a1, a3 = g * a2;
    for (int i = 0; i < n; ++i) {
        const float level = (w0 + ws * static_cast<float>(i + 1)) * 0.34f;
        float x[2] = {rng_.bipolar(), rng_.bipolar()};
        for (int ch = 0; ch < 2; ++ch) {
            float* s = svf_[ch];
            const float v3 = x[ch] - s[1], v1 = a1 * s[0] + a2 * v3, v2 = s[1] + a2 * s[0] + a3 * v3;
            s[0] = 2 * v1 - s[0];
            s[1] = 2 * v2 - s[1];
            x[ch] = v1 + v2 * 0.35f;
        }
        b.l[i] += x[0] * level;
        b.r[i] += x[1] * level;
    }
}

}  // namespace rille
