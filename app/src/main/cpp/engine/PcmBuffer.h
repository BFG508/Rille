#pragma once

#include <string>

#include "../dsp/Sinc.h"

namespace rille {

// Whole decoded track in memory-mapped storage. The decoder appends while the audio thread is already
// reading, so a deck is playable long before decoding ends. Very long files are backed by an unlinked
// temporary file, which lets the kernel page them out instead of killing the app.
class PcmBuffer {
public:
    static constexpr int kLowDecim = 8;

    static std::shared_ptr<PcmBuffer> create(int64_t capacityFrames, int sampleRate, const std::string& spillDir,
                                             bool spill);
    ~PcmBuffer();

    void append(const int16_t* interleaved, int frames);
    void finish();

    PcmView view() const {
        return {base_ + PcmView::kGuard * 2, ready.load(std::memory_order_acquire)};
    }
    const int16_t* low() const { return low_ + kLowGuard; }  // mono, 1/8 rate, for splice matching
    int64_t lowFrames() const { return ready.load(std::memory_order_acquire) / kLowDecim; }
    int64_t capacity() const { return capacity_; }
    int sampleRate() const { return sampleRate_; }

    std::atomic<int64_t> ready{0};
    std::atomic<int64_t> total{0};  // an estimate until `complete`
    std::atomic<bool> complete{false};

private:
    static constexpr int kLowGuard = 32;
    PcmBuffer() = default;
    int16_t* base_ = nullptr;
    int16_t* low_ = nullptr;
    size_t bytes_ = 0, lowBytes_ = 0;
    int64_t capacity_ = 0;
    int sampleRate_ = 44100;
    int32_t lowAcc_ = 0;
    int lowCount_ = 0;
    int64_t lowWrite_ = 0;
};

}  // namespace rille
