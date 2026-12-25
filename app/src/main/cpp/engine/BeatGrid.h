#pragma once

#include "../dsp/Common.h"

namespace rille {

// Maps source frames to beats. One anchor describes a constant tempo; tracks played by humans get an
// anchor every few beats. Beats divisible by four are downbeats.
class BeatGrid {
public:
    struct Anchor {
        double frame;
        double beat;
        double framesPerBeat;
    };

    explicit BeatGrid(std::vector<Anchor> anchors) : a_(std::move(anchors)) {
        for (size_t i = 0; i + 1 < a_.size(); ++i)
            a_[i].framesPerBeat = (a_[i + 1].frame - a_[i].frame) / std::max(1e-9, a_[i + 1].beat - a_[i].beat);
    }

    double beatAt(double frame) const {
        const Anchor& s = a_[byFrame(frame)];
        return s.beat + (frame - s.frame) / s.framesPerBeat;
    }
    double frameAt(double beat) const {
        size_t lo = 0, hi = a_.size();
        while (hi - lo > 1) {
            const size_t m = (lo + hi) / 2;
            (a_[m].beat <= beat ? lo : hi) = m;
        }
        return a_[lo].frame + (beat - a_[lo].beat) * a_[lo].framesPerBeat;
    }
    double framesPerBeat(double frame) const { return a_[byFrame(frame)].framesPerBeat; }
    const std::vector<Anchor>& anchors() const { return a_; }

private:
    size_t byFrame(double frame) const {
        size_t lo = 0, hi = a_.size();
        while (hi - lo > 1) {
            const size_t m = (lo + hi) / 2;
            (a_[m].frame <= frame ? lo : hi) = m;
        }
        return lo;
    }
    std::vector<Anchor> a_;
};

}  // namespace rille
