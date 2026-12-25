#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <string>

namespace rille {

struct DecodeSink {
    // Called once before any audio. `estimatedFrames` may be 0 when the container does not say.
    std::function<bool(int sampleRate, int64_t estimatedFrames)> onFormat;
    // Interleaved stereo float.
    std::function<bool(const float* stereo, int frames)> onAudio;
};

// Decodes a whole file. MP3, FLAC, WAV and AIFF use built-in decoders; everything else goes through
// the platform codecs. Audio above 50 kHz is brought down to 44.1/48 kHz. Takes ownership of `fd`.
bool decodeFile(int fd, int64_t offset, int64_t length, const DecodeSink& sink, const std::atomic<bool>& cancel,
                std::string* error);

}  // namespace rille
