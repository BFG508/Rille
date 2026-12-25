#pragma once

#include <string>
#include <thread>

#include "../dsp/SpscRing.h"

namespace rille {

// Records the master bus on its own thread, to lossless WAV or to AAC in an MP4 container.
class Recorder {
public:
    enum class Format : int { Wav = 0, M4a = 1 };

    Recorder() : ring_(1 << 19) {}
    ~Recorder() { stop(); }

    // Takes ownership of `fd`, which must be seekable and open for reading and writing.
    bool start(int fd, Format format, int sampleRate);
    bool stop();
    bool active() const { return active_.load(std::memory_order_acquire); }
    int64_t frames() const { return frames_.load(std::memory_order_relaxed); }
    bool failed() const { return failed_.load(std::memory_order_relaxed); }

    // Audio thread.
    void push(const float* interleaved, int frames) {
        if (!active_.load(std::memory_order_acquire)) return;
        const size_t want = static_cast<size_t>(frames) * 2;
        if (ring_.pushMany(interleaved, want) != want) overruns_.fetch_add(1, std::memory_order_relaxed);
        frames_.fetch_add(frames, std::memory_order_relaxed);
    }

private:
    void runWav();
    void runM4a();
    bool writeAll(const void* p, size_t n);

    SpscRing<float> ring_;
    std::thread thread_;
    std::atomic<bool> active_{false}, quit_{false}, failed_{false};
    std::atomic<int64_t> frames_{0};
    std::atomic<int> overruns_{0};
    int fd_ = -1;
    int sampleRate_ = 48000;
};

}  // namespace rille
