#include "Decoder.h"

#include <fcntl.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaExtractor.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cmath>
#include <cstring>
#include <memory>
#include <vector>

#include "../dsp/Common.h"

#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Weverything"
#define DR_MP3_NO_STDIO
#define DR_FLAC_NO_STDIO
#define DR_WAV_NO_STDIO
#include "../third_party/dr_libs/dr_flac.h"
#include "../third_party/dr_libs/dr_mp3.h"
#include "../third_party/dr_libs/dr_wav.h"
#pragma clang diagnostic pop

namespace rille {

namespace {

struct FdStream {
    int fd = -1;
    int64_t base = 0, size = 0, pos = 0;
    std::vector<uint8_t> buf = std::vector<uint8_t>(1 << 16);
    int64_t bufAt = 0, bufLen = 0;

    size_t read(void* out, size_t n) {
        auto* dst = static_cast<uint8_t*>(out);
        size_t done = 0;
        while (done < n && pos < size) {
            if (pos >= bufAt && pos < bufAt + bufLen) {
                const size_t k = std::min<size_t>(n - done, static_cast<size_t>(bufAt + bufLen - pos));
                std::memcpy(dst + done, buf.data() + (pos - bufAt), k);
                done += k;
                pos += static_cast<int64_t>(k);
                continue;
            }
            const size_t want = std::min<size_t>(buf.size(), static_cast<size_t>(size - pos));
            const ssize_t got = pread64(fd, buf.data(), want, base + pos);
            if (got <= 0) break;
            bufAt = pos;
            bufLen = got;
        }
        return done;
    }
    bool seek(int64_t to) {
        if (to < 0 || to > size) return false;
        pos = to;
        return true;
    }
};

// Halves the sample rate with a 31-tap half-band filter.
class Halver {
public:
    Halver() {
        double sum = 0;
        for (int i = 0; i < kTaps; ++i) {
            const double x = i - (kTaps - 1) / 2;
            const double s = x == 0 ? 0.5 : std::sin(kPiD * x * 0.5) / (kPiD * x);
            const double w = 0.42 - 0.5 * std::cos(2 * kPiD * i / (kTaps - 1)) + 0.08 * std::cos(4 * kPiD * i / (kTaps - 1));
            c_[i] = static_cast<float>(s * w);
            sum += s * w;
        }
        for (float& c : c_) c = static_cast<float>(c / sum);
        hist_.assign((kTaps - 1) * 2, 0.0f);
    }
    // Returns the number of frames written back to `x`.
    int process(std::vector<float>& x, int frames) {
        hist_.insert(hist_.end(), x.begin(), x.begin() + frames * 2);
        const int have = static_cast<int>(hist_.size() / 2);
        int out = 0, at = phase_;
        for (; at + kTaps <= have; at += 2, ++out) {
            float l = 0, r = 0;
            const float* s = hist_.data() + at * 2;
            for (int k = 0; k < kTaps; ++k) {
                l += s[2 * k] * c_[k];
                r += s[2 * k + 1] * c_[k];
            }
            x[out * 2] = l;
            x[out * 2 + 1] = r;
        }
        hist_.erase(hist_.begin(), hist_.begin() + std::min(at, have) * 2);
        phase_ = std::max(0, at - have);
        return out;
    }

private:
    static constexpr int kTaps = 31;
    float c_[kTaps] = {};
    std::vector<float> hist_;
    int phase_ = 0;
};

// Folds channels to stereo and high sample rates down, then hands audio to the sink.
class Pipeline {
public:
    explicit Pipeline(const DecodeSink& s) : sink_(s) {}

    bool format(int sampleRate, int channels, int64_t frames) {
        if (sampleRate < 4000 || channels < 1) return false;
        channels_ = channels;
        int rate = sampleRate;
        while (rate > 50000) {
            halvers_.emplace_back();
            rate /= 2;
            frames /= 2;
        }
        ready_ = true;
        return sink_.onFormat(rate, frames);
    }
    bool ready() const { return ready_; }
    bool audio(const float* in, int frames) {
        if (frames <= 0) return true;
        buf_.resize(static_cast<size_t>(frames) * 2);
        if (channels_ == 1) {
            for (int i = 0; i < frames; ++i) buf_[2 * i] = buf_[2 * i + 1] = in[i];
        } else if (channels_ == 2) {
            std::memcpy(buf_.data(), in, sizeof(float) * 2 * static_cast<size_t>(frames));
        } else {
            for (int i = 0; i < frames; ++i) {
                const float* f = in + static_cast<size_t>(i) * channels_;
                float l = f[0] + 0.707f * f[2], r = f[1] + 0.707f * f[2];
                if (channels_ >= 6) {
                    l += 0.707f * f[4];
                    r += 0.707f * f[5];
                }
                buf_[2 * i] = l * 0.6f;
                buf_[2 * i + 1] = r * 0.6f;
            }
        }
        for (Halver& h : halvers_) frames = h.process(buf_, frames);
        return frames == 0 || sink_.onAudio(buf_.data(), frames);
    }
    bool audio16(const int16_t* in, int frames) {
        conv_.resize(static_cast<size_t>(frames) * channels_);
        for (size_t i = 0; i < conv_.size(); ++i) conv_[i] = static_cast<float>(in[i]) * (1.0f / 32768.0f);
        return audio(conv_.data(), frames);
    }

private:
    const DecodeSink& sink_;
    int channels_ = 2;
    bool ready_ = false;
    std::vector<Halver> halvers_;
    std::vector<float> buf_, conv_;
};

constexpr int kChunk = 4096;

size_t readCb(void* u, void* out, size_t n) { return static_cast<FdStream*>(u)->read(out, n); }

template <typename Origin>
int seekImpl(FdStream* s, int offset, Origin origin, Origin set, Origin end) {
    const int64_t base = origin == set ? 0 : (origin == end ? s->size : s->pos);
    return s->seek(base + offset) ? 1 : 0;
}

bool decodeMp3(FdStream& s, Pipeline& p, const std::atomic<bool>& cancel) {
    auto mp3 = std::make_unique<drmp3>();
    const auto seek = [](void* u, int o, drmp3_seek_origin w) -> drmp3_bool32 {
        return seekImpl(static_cast<FdStream*>(u), o, w, DRMP3_SEEK_SET, DRMP3_SEEK_END);
    };
    const auto tell = [](void* u, drmp3_int64* c) -> drmp3_bool32 {
        *c = static_cast<FdStream*>(u)->pos;
        return 1;
    };
    if (!drmp3_init(mp3.get(), readCb, seek, tell, nullptr, &s, nullptr)) return false;
    const int64_t frames = static_cast<int64_t>(drmp3_get_pcm_frame_count(mp3.get()));
    bool ok = frames > 0 && p.format(static_cast<int>(mp3->sampleRate), static_cast<int>(mp3->channels), frames);
    std::vector<float> buf(static_cast<size_t>(kChunk) * mp3->channels);
    while (ok && !cancel.load(std::memory_order_relaxed)) {
        const auto got = static_cast<int>(drmp3_read_pcm_frames_f32(mp3.get(), kChunk, buf.data()));
        if (got <= 0) break;
        ok = p.audio(buf.data(), got);
    }
    drmp3_uninit(mp3.get());
    return ok;
}

bool decodeFlac(FdStream& s, Pipeline& p, const std::atomic<bool>& cancel) {
    const auto seek = [](void* u, int o, drflac_seek_origin w) -> drflac_bool32 {
        return seekImpl(static_cast<FdStream*>(u), o, w, DRFLAC_SEEK_SET, DRFLAC_SEEK_END);
    };
    const auto tell = [](void* u, drflac_int64* c) -> drflac_bool32 {
        *c = static_cast<FdStream*>(u)->pos;
        return 1;
    };
    drflac* f = drflac_open(readCb, seek, tell, &s, nullptr);
    if (!f) return false;
    bool ok = p.format(static_cast<int>(f->sampleRate), f->channels, static_cast<int64_t>(f->totalPCMFrameCount));
    std::vector<float> buf(static_cast<size_t>(kChunk) * f->channels);
    while (ok && !cancel.load(std::memory_order_relaxed)) {
        const auto got = static_cast<int>(drflac_read_pcm_frames_f32(f, kChunk, buf.data()));
        if (got <= 0) break;
        ok = p.audio(buf.data(), got);
    }
    drflac_close(f);
    return ok;
}

bool decodeWav(FdStream& s, Pipeline& p, const std::atomic<bool>& cancel) {
    auto wav = std::make_unique<drwav>();
    const auto seek = [](void* u, int o, drwav_seek_origin w) -> drwav_bool32 {
        return seekImpl(static_cast<FdStream*>(u), o, w, DRWAV_SEEK_SET, DRWAV_SEEK_END);
    };
    const auto tell = [](void* u, drwav_int64* c) -> drwav_bool32 {
        *c = static_cast<FdStream*>(u)->pos;
        return 1;
    };
    if (!drwav_init(wav.get(), readCb, seek, tell, &s, nullptr)) return false;
    bool ok = p.format(static_cast<int>(wav->sampleRate), wav->channels, static_cast<int64_t>(wav->totalPCMFrameCount));
    std::vector<float> buf(static_cast<size_t>(kChunk) * wav->channels);
    while (ok && !cancel.load(std::memory_order_relaxed)) {
        const auto got = static_cast<int>(drwav_read_pcm_frames_f32(wav.get(), kChunk, buf.data()));
        if (got <= 0) break;
        ok = p.audio(buf.data(), got);
    }
    drwav_uninit(wav.get());
    return ok;
}

bool decodePlatform(const FdStream& s, Pipeline& p, const std::atomic<bool>& cancel, std::string* error) {
    std::unique_ptr<AMediaExtractor, decltype(&AMediaExtractor_delete)> ex(AMediaExtractor_new(), AMediaExtractor_delete);
    if (AMediaExtractor_setDataSourceFd(ex.get(), s.fd, s.base, s.size) != AMEDIA_OK) {
        if (error) *error = "unsupported";
        return false;
    }
    std::unique_ptr<AMediaCodec, decltype(&AMediaCodec_delete)> codec(nullptr, AMediaCodec_delete);
    int64_t durationUs = 0;
    for (size_t i = 0; i < AMediaExtractor_getTrackCount(ex.get()) && !codec; ++i) {
        std::unique_ptr<AMediaFormat, decltype(&AMediaFormat_delete)> f(AMediaExtractor_getTrackFormat(ex.get(), i),
                                                                       AMediaFormat_delete);
        const char* mime = nullptr;
        if (!AMediaFormat_getString(f.get(), AMEDIAFORMAT_KEY_MIME, &mime) || std::strncmp(mime, "audio/", 6) != 0) continue;
        AMediaFormat_getInt64(f.get(), AMEDIAFORMAT_KEY_DURATION, &durationUs);
        AMediaExtractor_selectTrack(ex.get(), i);
        codec.reset(AMediaCodec_createDecoderByType(mime));
        if (!codec || AMediaCodec_configure(codec.get(), f.get(), nullptr, nullptr, 0) != AMEDIA_OK ||
            AMediaCodec_start(codec.get()) != AMEDIA_OK) {
            if (error) *error = std::string("codec ") + mime;
            return false;
        }
    }
    if (!codec) {
        if (error) *error = "no audio";
        return false;
    }

    int channels = 0, encoding = 2, idle = 0;
    bool inputDone = false, ok = true;
    std::vector<float> f32;
    while (ok && !cancel.load(std::memory_order_relaxed)) {
        if (!inputDone) {
            const ssize_t in = AMediaCodec_dequeueInputBuffer(codec.get(), 4000);
            if (in >= 0) {
                size_t cap = 0;
                uint8_t* dst = AMediaCodec_getInputBuffer(codec.get(), static_cast<size_t>(in), &cap);
                const ssize_t n = dst ? AMediaExtractor_readSampleData(ex.get(), dst, cap) : -1;
                if (n < 0) {
                    inputDone = true;
                    AMediaCodec_queueInputBuffer(codec.get(), static_cast<size_t>(in), 0, 0, 0,
                                                 AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM);
                } else {
                    AMediaCodec_queueInputBuffer(codec.get(), static_cast<size_t>(in), 0, static_cast<size_t>(n),
                                                 static_cast<uint64_t>(std::max<int64_t>(0, AMediaExtractor_getSampleTime(ex.get()))), 0);
                    AMediaExtractor_advance(ex.get());
                }
            }
        }
        AMediaCodecBufferInfo info;
        const ssize_t out = AMediaCodec_dequeueOutputBuffer(codec.get(), &info, 4000);
        if (out >= 0) {
            idle = 0;
            if (info.size > 0) {
                if (!p.ready()) {
                    std::unique_ptr<AMediaFormat, decltype(&AMediaFormat_delete)> f(AMediaCodec_getOutputFormat(codec.get()),
                                                                                   AMediaFormat_delete);
                    int sr = 44100;
                    channels = 2;
                    AMediaFormat_getInt32(f.get(), AMEDIAFORMAT_KEY_SAMPLE_RATE, &sr);
                    AMediaFormat_getInt32(f.get(), AMEDIAFORMAT_KEY_CHANNEL_COUNT, &channels);
                    AMediaFormat_getInt32(f.get(), "pcm-encoding", &encoding);
                    ok = p.format(sr, channels, static_cast<int64_t>(durationUs * 1e-6 * sr));
                }
                size_t cap = 0;
                const uint8_t* src = AMediaCodec_getOutputBuffer(codec.get(), static_cast<size_t>(out), &cap);
                if (ok && src) {
                    src += info.offset;
                    if (encoding == 4) {
                        const int frames = info.size / static_cast<int>(sizeof(float)) / channels;
                        f32.resize(static_cast<size_t>(frames) * channels);
                        std::memcpy(f32.data(), src, f32.size() * sizeof(float));
                        ok = p.audio(f32.data(), frames);
                    } else {
                        ok = p.audio16(reinterpret_cast<const int16_t*>(src), info.size / 2 / channels);
                    }
                }
            }
            AMediaCodec_releaseOutputBuffer(codec.get(), static_cast<size_t>(out), false);
            if (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) break;
        } else if (inputDone && ++idle > 500) {
            break;  // a decoder that never signals the end
        }
    }
    AMediaCodec_stop(codec.get());
    return ok && p.ready();
}

}  // namespace

bool decodeFile(int fd, int64_t offset, int64_t length, const DecodeSink& sink, const std::atomic<bool>& cancel,
                std::string* error) {
    struct Closer {
        int fd;
        ~Closer() { close(fd); }
    } closer{fd};

    struct stat64 st {};
    if (fstat64(fd, &st) != 0) {
        if (error) *error = "io";
        return false;
    }
    FdStream s;
    s.fd = fd;
    s.base = std::max<int64_t>(0, offset);
    s.size = length > 0 ? length : st.st_size - s.base;
    if (s.size < 16) {
        if (error) *error = "empty";
        return false;
    }

    uint8_t h[12] = {};
    s.read(h, sizeof(h));
    int64_t audioAt = 0;
    if (std::memcmp(h, "ID3", 3) == 0) {
        // Skip the tag to see what is really behind it.
        audioAt = 10 + ((h[6] & 0x7f) << 21 | (h[7] & 0x7f) << 14 | (h[8] & 0x7f) << 7 | (h[9] & 0x7f)) + ((h[5] & 0x10) ? 10 : 0);
        s.seek(std::min(audioAt, s.size));
        uint8_t g[12] = {};
        s.read(g, sizeof(g));
        std::memcpy(h, g, sizeof(h));
    }
    s.seek(0);

    const bool sync = h[0] == 0xFF && (h[1] & 0xE0) == 0xE0;
    const bool adts = sync && (h[1] & 0x06) == 0;
    bool handled = false, ok = false;
    {
        Pipeline p(sink);
        if (std::memcmp(h, "fLaC", 4) == 0) {
            s.seek(audioAt);
            ok = decodeFlac(s, p, cancel);
        } else if (std::memcmp(h, "RIFF", 4) == 0 || std::memcmp(h, "RIFX", 4) == 0 || std::memcmp(h, "RF64", 4) == 0 ||
                   std::memcmp(h, "FORM", 4) == 0) {
            ok = decodeWav(s, p, cancel);
        } else if ((sync && !adts) || (audioAt > 0 && !adts)) {
            ok = decodeMp3(s, p, cancel);
        }
        handled = p.ready();
    }
    if (!handled && !ok && !cancel.load(std::memory_order_relaxed)) {
        Pipeline p(sink);
        ok = decodePlatform(s, p, cancel, error);
    }
    if (!ok && error && error->empty()) *error = "unsupported";
    return ok && !cancel.load(std::memory_order_relaxed);
}

}  // namespace rille
