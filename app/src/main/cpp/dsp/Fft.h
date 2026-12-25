#pragma once

#include "Common.h"

namespace rille {

// Real-input FFT built on a split-array Stockham radix-2 kernel that the compiler can vectorise.
class RealFft {
public:
    explicit RealFft(int size) : n_(size), h_(size / 2) {
        re_.resize(h_);
        im_.resize(h_);
        tr_.resize(h_);
        ti_.resize(h_);
        cosT_.resize(h_);
        sinT_.resize(h_);
        for (int i = 0; i < h_; ++i) {
            cosT_[i] = static_cast<float>(std::cos(2.0 * kPiD * i / n_));
            sinT_[i] = static_cast<float>(-std::sin(2.0 * kPiD * i / n_));
        }
    }
    int size() const { return n_; }
    int bins() const { return h_ + 1; }

    // Writes h+1 bins to re/im.
    void forward(const float* x, float* re, float* im) {
        for (int i = 0; i < h_; ++i) {
            re_[i] = x[2 * i];
            im_[i] = x[2 * i + 1];
        }
        complexFft();
        re[0] = re_[0] + im_[0];
        im[0] = 0.0f;
        re[h_] = re_[0] - im_[0];
        im[h_] = 0.0f;
        for (int k = 1; k < h_; ++k) {
            const int m = h_ - k;
            const float er = 0.5f * (re_[k] + re_[m]), ei = 0.5f * (im_[k] - im_[m]);
            const float dr = 0.5f * (im_[k] + im_[m]), di = -0.5f * (re_[k] - re_[m]);
            const float c = cosT_[k], s = sinT_[k];
            re[k] = er + dr * c - di * s;
            im[k] = ei + dr * s + di * c;
        }
    }

private:
    void complexFft() {
        float *xr = re_.data(), *xi = im_.data(), *yr = tr_.data(), *yi = ti_.data();
        for (int len = h_, stride = 1; len > 1; len >>= 1, stride <<= 1) {
            const int half = len / 2;
            for (int p = 0; p < half; ++p) {
                const int tw = p * (n_ / len);
                const float wr = cosT_[tw], wi = sinT_[tw];
                const float* __restrict ar = xr + stride * p;
                const float* __restrict ai = xi + stride * p;
                const float* __restrict br = xr + stride * (p + half);
                const float* __restrict bi = xi + stride * (p + half);
                float* __restrict cr = yr + stride * 2 * p;
                float* __restrict ci = yi + stride * 2 * p;
                float* __restrict dr = yr + stride * (2 * p + 1);
                float* __restrict di = yi + stride * (2 * p + 1);
                for (int q = 0; q < stride; ++q) {
                    const float sr = ar[q] - br[q], si = ai[q] - bi[q];
                    cr[q] = ar[q] + br[q];
                    ci[q] = ai[q] + bi[q];
                    dr[q] = sr * wr - si * wi;
                    di[q] = sr * wi + si * wr;
                }
            }
            std::swap(xr, yr);
            std::swap(xi, yi);
        }
        if (xr != re_.data()) {
            std::memcpy(re_.data(), xr, sizeof(float) * h_);
            std::memcpy(im_.data(), xi, sizeof(float) * h_);
        }
    }

    int n_, h_;
    std::vector<float> re_, im_, tr_, ti_, cosT_, sinT_;
};

}  // namespace rille
