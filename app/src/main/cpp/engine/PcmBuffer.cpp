#include "PcmBuffer.h"

#include <fcntl.h>
#include <sys/mman.h>
#include <unistd.h>

namespace rille {

std::shared_ptr<PcmBuffer> PcmBuffer::create(int64_t capacityFrames, int sampleRate, const std::string& spillDir,
                                             bool spill) {
    auto b = std::shared_ptr<PcmBuffer>(new PcmBuffer());
    b->capacity_ = capacityFrames;
    b->sampleRate_ = sampleRate;
    b->bytes_ = static_cast<size_t>(capacityFrames + PcmView::kGuard * 2) * 2 * sizeof(int16_t);
    b->lowBytes_ = static_cast<size_t>(capacityFrames / kLowDecim + kLowGuard * 2 + 1) * sizeof(int16_t);

    void* mem = MAP_FAILED;
    if (spill && !spillDir.empty()) {
        std::string path = spillDir + "/pcm-XXXXXX";
        const int fd = mkstemp(path.data());
        if (fd >= 0) {
            unlink(path.c_str());
            if (ftruncate64(fd, static_cast<off64_t>(b->bytes_)) == 0)
                mem = mmap(nullptr, b->bytes_, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
            close(fd);
        }
    }
    if (mem == MAP_FAILED)
        mem = mmap(nullptr, b->bytes_, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
    if (mem == MAP_FAILED) return nullptr;
    b->base_ = static_cast<int16_t*>(mem);

    void* low = mmap(nullptr, b->lowBytes_, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
    if (low == MAP_FAILED) return nullptr;
    b->low_ = static_cast<int16_t*>(low);
    return b;
}

PcmBuffer::~PcmBuffer() {
    if (base_) munmap(base_, bytes_);
    if (low_) munmap(low_, lowBytes_);
}

void PcmBuffer::append(const int16_t* in, int frames) {
    const int64_t at = ready.load(std::memory_order_relaxed);
    const int64_t room = capacity_ - at;
    if (room <= 0) return;
    if (frames > room) frames = static_cast<int>(room);
    std::memcpy(base_ + (at + PcmView::kGuard) * 2, in, static_cast<size_t>(frames) * 2 * sizeof(int16_t));
    int16_t* low = low_ + kLowGuard;
    for (int i = 0; i < frames; ++i) {
        lowAcc_ += in[2 * i] + in[2 * i + 1];
        if (++lowCount_ == kLowDecim) {
            low[lowWrite_++] = static_cast<int16_t>(lowAcc_ / (2 * kLowDecim));
            lowAcc_ = 0;
            lowCount_ = 0;
        }
    }
    ready.store(at + frames, std::memory_order_release);
}

void PcmBuffer::finish() {
    total.store(ready.load(std::memory_order_relaxed), std::memory_order_release);
    complete.store(true, std::memory_order_release);
}

}  // namespace rille
