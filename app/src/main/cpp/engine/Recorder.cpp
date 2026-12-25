#include "Recorder.h"

#include <media/NdkMediaCodec.h>
#include <media/NdkMediaMuxer.h>
#include <unistd.h>

#include <chrono>
#include <cstring>

#include "../dsp/Common.h"

namespace rille {

namespace {
struct WavHeader {
    char riff[4] = {'R', 'I', 'F', 'F'};
    uint32_t size = 0;
    char wave[4] = {'W', 'A', 'V', 'E'};
    char fmt[4] = {'f', 'm', 't', ' '};
    uint32_t fmtSize = 16;
    uint16_t format = 1, channels = 2;
    uint32_t rate = 48000, byteRate = 192000;
    uint16_t align = 4, bits = 16;
    char data[4] = {'d', 'a', 't', 'a'};
    uint32_t dataSize = 0;
};
static_assert(sizeof(WavHeader) == 44);

// 16-bit with triangular dither.
void quantise(const float* in, int16_t* out, size_t n, Xorshift& rng) {
    for (size_t i = 0; i < n; ++i) {
        const float d = 0.5f * (rng.bipolar() + rng.bipolar());
        out[i] = static_cast<int16_t>(std::lround(clampT(in[i] * 32767.0f + d, -32768.0f, 32767.0f)));
    }
}
}  // namespace

bool Recorder::start(int fd, Format format, int sampleRate) {
    stop();
    if (fd < 0) return false;
    fd_ = fd;
    sampleRate_ = sampleRate;
    frames_ = 0;
    overruns_ = 0;
    failed_ = false;
    quit_ = false;
    ring_.discard();
    thread_ = std::thread([this, format] { format == Format::Wav ? runWav() : runM4a(); });
    active_.store(true, std::memory_order_release);
    return true;
}

bool Recorder::stop() {
    if (!thread_.joinable()) return false;
    active_.store(false, std::memory_order_release);
    quit_.store(true, std::memory_order_release);
    thread_.join();
    if (fd_ >= 0) {
        fsync(fd_);
        close(fd_);
        fd_ = -1;
    }
    return !failed_;
}

bool Recorder::writeAll(const void* p, size_t n) {
    const auto* b = static_cast<const uint8_t*>(p);
    while (n > 0) {
        const ssize_t w = write(fd_, b, n);
        if (w <= 0) return false;
        b += w;
        n -= static_cast<size_t>(w);
    }
    return true;
}

void Recorder::runWav() {
    WavHeader h;
    h.rate = static_cast<uint32_t>(sampleRate_);
    h.byteRate = h.rate * 4;
    lseek(fd_, 0, SEEK_SET);
    bool ok = writeAll(&h, sizeof(h));
    std::vector<float> in(16384);
    std::vector<int16_t> out(16384);
    Xorshift rng;
    uint64_t bytes = 0;
    int sinceHeader = 0;
    const auto patch = [&] {
        h.dataSize = static_cast<uint32_t>(std::min<uint64_t>(bytes, 0xFFFFFF00u));
        h.size = h.dataSize + 36;
        pwrite(fd_, &h, sizeof(h), 0);
    };
    while (ok) {
        const size_t n = ring_.popMany(in.data(), in.size());
        if (n == 0) {
            if (quit_.load(std::memory_order_acquire)) break;
            std::this_thread::sleep_for(std::chrono::milliseconds(30));
            continue;
        }
        quantise(in.data(), out.data(), n, rng);
        ok = writeAll(out.data(), n * sizeof(int16_t));
        bytes += n * sizeof(int16_t);
        // Keep the header honest so a killed process still leaves a playable file.
        if (++sinceHeader >= 64) {
            sinceHeader = 0;
            patch();
        }
    }
    patch();
    if (!ok) failed_ = true;
}

void Recorder::runM4a() {
    AMediaFormat* fmt = AMediaFormat_new();
    AMediaFormat_setString(fmt, AMEDIAFORMAT_KEY_MIME, "audio/mp4a-latm");
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_SAMPLE_RATE, sampleRate_);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_CHANNEL_COUNT, 2);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_BIT_RATE, 256000);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_AAC_PROFILE, 2);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_MAX_INPUT_SIZE, 16384);
    AMediaCodec* codec = AMediaCodec_createEncoderByType("audio/mp4a-latm");
    AMediaMuxer* mux = AMediaMuxer_new(fd_, AMEDIAMUXER_OUTPUT_FORMAT_MPEG_4);
    bool ok = codec && mux &&
              AMediaCodec_configure(codec, fmt, nullptr, nullptr, AMEDIACODEC_CONFIGURE_FLAG_ENCODE) == AMEDIA_OK &&
              AMediaCodec_start(codec) == AMEDIA_OK;
    AMediaFormat_delete(fmt);

    std::vector<float> in(4096);
    Xorshift rng;
    int64_t sent = 0;
    ssize_t track = -1;
    bool eosSent = false, done = !ok;
    while (!done) {
        if (!eosSent) {
            const bool last = quit_.load(std::memory_order_acquire);
            if (ring_.available() >= 2048 || last) {
                const ssize_t ix = AMediaCodec_dequeueInputBuffer(codec, 10000);
                if (ix >= 0) {
                    size_t cap = 0;
                    uint8_t* dst = AMediaCodec_getInputBuffer(codec, static_cast<size_t>(ix), &cap);
                    const size_t room = std::min(in.size(), cap / sizeof(int16_t)) & ~size_t{1};
                    const size_t n = ring_.popMany(in.data(), room);
                    quantise(in.data(), reinterpret_cast<int16_t*>(dst), n, rng);
                    const auto pts = static_cast<uint64_t>(sent * 1'000'000 / sampleRate_);
                    eosSent = last && n == 0;
                    AMediaCodec_queueInputBuffer(codec, static_cast<size_t>(ix), 0, n * sizeof(int16_t), pts,
                                                 eosSent ? AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM : 0);
                    sent += static_cast<int64_t>(n / 2);
                }
            } else {
                std::this_thread::sleep_for(std::chrono::milliseconds(12));
            }
        }
        for (;;) {
            AMediaCodecBufferInfo info;
            const ssize_t ox = AMediaCodec_dequeueOutputBuffer(codec, &info, eosSent ? 20000 : 0);
            if (ox == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
                AMediaFormat* of = AMediaCodec_getOutputFormat(codec);
                track = AMediaMuxer_addTrack(mux, of);
                AMediaFormat_delete(of);
                if (track < 0 || AMediaMuxer_start(mux) != AMEDIA_OK) {
                    ok = false;
                    done = true;
                    break;
                }
                continue;
            }
            if (ox < 0) break;
            size_t cap = 0;
            const uint8_t* src = AMediaCodec_getOutputBuffer(codec, static_cast<size_t>(ox), &cap);
            if (src && track >= 0 && info.size > 0 && !(info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG)) {
                if (AMediaMuxer_writeSampleData(mux, static_cast<size_t>(track), src, &info) != AMEDIA_OK) ok = false;
            }
            AMediaCodec_releaseOutputBuffer(codec, static_cast<size_t>(ox), false);
            if (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) {
                done = true;
                break;
            }
        }
        if (!ok) done = true;
    }
    if (codec) {
        AMediaCodec_stop(codec);
        AMediaCodec_delete(codec);
    }
    if (mux) {
        if (track >= 0) AMediaMuxer_stop(mux);
        AMediaMuxer_delete(mux);
    }
    if (!ok) failed_ = true;
}

}  // namespace rille
