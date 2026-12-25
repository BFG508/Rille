#pragma once

#include <mutex>
#include <string>

#include "Engine.h"

namespace rille {

// Decodes tracks into decks. Loading is progressive: the deck can play as soon as the first fraction
// of a second is in memory, while the rest decodes and is analysed in the same pass.
class Loader {
public:
    Loader(Engine& e, std::string cacheDir) : engine_(e), cacheDir_(std::move(cacheDir)) {}

    struct Request {
        int deck = 0;
        int ticket = 0;  // comes back in the deck view once this very track is in place
        int fd = -1;
        int64_t offset = 0, length = 0;
        double startSeconds = 0;
        std::shared_ptr<const Analysis> known;  // cached analysis, if any
        float bpmLow = 0, bpmHigh = 0;
        int64_t ramBudget = 512ll << 20;  // decoded tracks bigger than this live in a temporary file
    };
    // Blocks until the track is fully decoded. Returns the analysis (cached or fresh), or null.
    std::shared_ptr<const Analysis> load(const Request& r, std::string* error);
    void cancel(int deck);
    void unload(int deck);

    // Analyses without playing. Used for the library.
    std::shared_ptr<const Analysis> analyse(int fd, int64_t offset, int64_t length, float bpmLow, float bpmHigh,
                                            const std::atomic<bool>& cancel, std::string* error);
    std::shared_ptr<PcmBuffer> decodeAll(int fd, int64_t offset, int64_t length, int maxSeconds, std::string* error);

    // Copies waveform columns [from, ...) that are already available for the deck.
    int liveWave(int deck, int from, uint8_t* out, int maxColumns);

private:
    struct Slot {
        std::mutex lock;
        std::shared_ptr<std::atomic<bool>> cancel;
        std::shared_ptr<Analyzer> analyzer;
    };
    Engine& engine_;
    std::string cacheDir_;
    std::array<Slot, kDecks + 1> slots_;
};

void toInt16(const float* in, int16_t* out, int samples);

}  // namespace rille
