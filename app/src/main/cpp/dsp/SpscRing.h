#pragma once

#include <atomic>
#include <cstddef>
#include <vector>

namespace rille {

// Single-producer / single-consumer lock-free ring. Capacity is rounded up to a power of two.
template <typename T>
class SpscRing {
public:
    explicit SpscRing(size_t capacity) {
        size_t c = 1;
        while (c < capacity) c <<= 1;
        buf_.resize(c);
        mask_ = c - 1;
    }

    bool push(const T& v) {
        const size_t w = write_.load(std::memory_order_relaxed);
        if (w - read_.load(std::memory_order_acquire) > mask_) return false;
        buf_[w & mask_] = v;
        write_.store(w + 1, std::memory_order_release);
        return true;
    }

    bool pop(T& out) {
        const size_t r = read_.load(std::memory_order_relaxed);
        if (r == write_.load(std::memory_order_acquire)) return false;
        out = buf_[r & mask_];
        read_.store(r + 1, std::memory_order_release);
        return true;
    }

    size_t pushMany(const T* src, size_t n) {
        const size_t w = write_.load(std::memory_order_relaxed);
        const size_t space = mask_ + 1 - (w - read_.load(std::memory_order_acquire));
        if (n > space) n = space;
        for (size_t i = 0; i < n; ++i) buf_[(w + i) & mask_] = src[i];
        write_.store(w + n, std::memory_order_release);
        return n;
    }

    size_t popMany(T* dst, size_t n) {
        const size_t r = read_.load(std::memory_order_relaxed);
        const size_t avail = write_.load(std::memory_order_acquire) - r;
        if (n > avail) n = avail;
        for (size_t i = 0; i < n; ++i) dst[i] = buf_[(r + i) & mask_];
        read_.store(r + n, std::memory_order_release);
        return n;
    }

    size_t available() const {
        return write_.load(std::memory_order_acquire) - read_.load(std::memory_order_acquire);
    }

    void discard() { read_.store(write_.load(std::memory_order_acquire), std::memory_order_release); }

private:
    std::vector<T> buf_;
    size_t mask_ = 0;
    alignas(64) std::atomic<size_t> write_{0};
    alignas(64) std::atomic<size_t> read_{0};
};

}  // namespace rille
