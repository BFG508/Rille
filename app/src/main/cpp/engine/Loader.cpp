#include "Loader.h"

#include "../decode/Decoder.h"

namespace rille {

void toInt16(const float* __restrict in, int16_t* __restrict out, int samples) {
    for (int i = 0; i < samples; ++i) {
        const float v = clampT(in[i] * 32768.0f, -32768.0f, 32767.0f);
        out[i] = static_cast<int16_t>(v + (v < 0 ? -0.5f : 0.5f));
    }
}

void Loader::cancel(int deck) {
    Slot& s = slots_[deck];
    std::lock_guard<std::mutex> g(s.lock);
    if (s.cancel) s.cancel->store(true);
}

void Loader::unload(int deck) {
    cancel(deck);
    engine_.loadTrack(deck, nullptr, nullptr, nullptr, 0);
}

std::shared_ptr<const Analysis> Loader::load(const Request& r, std::string* error) {
    Slot& slot = slots_[r.deck];
    auto cancel = std::make_shared<std::atomic<bool>>(false);
    {
        std::lock_guard<std::mutex> g(slot.lock);
        if (slot.cancel) slot.cancel->store(true);
        slot.cancel = cancel;
        slot.analyzer.reset();
    }

    std::shared_ptr<PcmBuffer> pcm;
    std::shared_ptr<Analyzer> analyzer;
    std::shared_ptr<const BeatGrid> grid;
    std::shared_ptr<const OnsetList> onsets;
    if (r.known) {
        if (!r.known->anchors.empty()) grid = std::make_shared<BeatGrid>(r.known->anchors);
        onsets = std::make_shared<OnsetList>(r.known->onsets);
    }
    bool posted = false;
    double startFrame = 0;
    int rate = 0;
    std::vector<int16_t> conv;

    DecodeSink sink;
    sink.onFormat = [&](int sampleRate, int64_t estimate) {
        rate = sampleRate;
        // Durations in headers lie. Pages are only committed when written, so reserve generously.
        const int64_t unknown = static_cast<int64_t>(sampleRate) * 60 * (sizeof(void*) == 8 ? 240 : 30);
        const int64_t margin = static_cast<int64_t>(sampleRate) * 20;
        const int64_t cap = estimate > 0 ? estimate + std::max(margin, estimate / 20) : unknown;
        pcm = PcmBuffer::create(cap, sampleRate, cacheDir_, estimate * 4 > r.ramBudget);
        if (!pcm) return false;
        pcm->total.store(estimate > 0 ? estimate : 0);
        startFrame = r.startSeconds * sampleRate;
        // Offline work happens at the stored rate; a cached grid from another decode rate would not fit.
        if (r.known && r.known->sampleRate != sampleRate) {
            grid.reset();
            onsets.reset();
        }
        if (!r.known || r.known->sampleRate != sampleRate) {
            analyzer = std::make_shared<Analyzer>(sampleRate, cap, r.bpmLow, r.bpmHigh);
            std::lock_guard<std::mutex> g(slot.lock);
            slot.analyzer = analyzer;
        }
        return true;
    };
    sink.onAudio = [&](const float* x, int frames) {
        conv.resize(static_cast<size_t>(frames) * 2);
        toInt16(x, conv.data(), frames * 2);
        pcm->append(conv.data(), frames);
        if (analyzer) analyzer->feed(x, frames);
        const int64_t ready = pcm->ready.load(std::memory_order_relaxed);
        if (!posted && static_cast<double>(ready) > startFrame + rate * 0.35) {
            posted = true;
            if (!cancel->load()) engine_.loadTrack(r.deck, pcm, grid, onsets, startFrame, r.ticket);
        }
        return ready < pcm->capacity();
    };

    const bool ok = decodeFile(r.fd, r.offset, r.length, sink, *cancel, error);
    if (cancel->load()) {
        if (error) *error = "cancelled";
        return nullptr;
    }
    if (!pcm || pcm->ready.load() < 1024) {
        if (error && error->empty()) *error = "unsupported";
        return nullptr;
    }
    // A damaged tail still leaves a playable track.
    (void)ok;
    pcm->finish();
    if (!posted) engine_.loadTrack(r.deck, pcm, grid, onsets, std::min(startFrame, static_cast<double>(pcm->ready.load())), r.ticket);

    if (!analyzer) return r.known;
    auto a = analyzer->finish(cancel.get());
    if (!a || cancel->load()) return nullptr;
    if (!a->anchors.empty()) engine_.setGrid(r.deck, std::make_shared<BeatGrid>(a->anchors));
    engine_.setOnsets(r.deck, std::make_shared<OnsetList>(a->onsets));
    return a;
}

std::shared_ptr<const Analysis> Loader::analyse(int fd, int64_t offset, int64_t length, float bpmLow, float bpmHigh,
                                                const std::atomic<bool>& cancel, std::string* error) {
    std::unique_ptr<Analyzer> an;
    int64_t seen = 0, limit = 0;
    DecodeSink sink;
    sink.onFormat = [&](int sampleRate, int64_t estimate) {
        an = std::make_unique<Analyzer>(sampleRate, estimate > 0 ? estimate : sampleRate * 600ll, bpmLow, bpmHigh);
        limit = static_cast<int64_t>(sampleRate) * 60 * 240;
        return true;
    };
    sink.onAudio = [&](const float* x, int frames) {
        an->feed(x, frames);
        seen += frames;
        return seen < limit;
    };
    decodeFile(fd, offset, length, sink, cancel, error);
    if (!an || seen < 4096 || cancel.load()) return nullptr;
    return an->finish(&cancel);
}

std::shared_ptr<PcmBuffer> Loader::decodeAll(int fd, int64_t offset, int64_t length, int maxSeconds, std::string* error) {
    std::shared_ptr<PcmBuffer> pcm;
    std::vector<int16_t> conv;
    const std::atomic<bool> never{false};
    DecodeSink sink;
    sink.onFormat = [&](int sampleRate, int64_t) {
        pcm = PcmBuffer::create(static_cast<int64_t>(sampleRate) * maxSeconds, sampleRate, cacheDir_, false);
        return pcm != nullptr;
    };
    sink.onAudio = [&](const float* x, int frames) {
        conv.resize(static_cast<size_t>(frames) * 2);
        toInt16(x, conv.data(), frames * 2);
        pcm->append(conv.data(), frames);
        return pcm->ready.load(std::memory_order_relaxed) < pcm->capacity();
    };
    decodeFile(fd, offset, length, sink, never, error);
    if (!pcm || pcm->ready.load() < 32) return nullptr;
    pcm->finish();
    return pcm;
}

int Loader::liveWave(int deck, int from, uint8_t* out, int maxColumns) {
    std::shared_ptr<Analyzer> a;
    {
        Slot& s = slots_[deck];
        std::lock_guard<std::mutex> g(s.lock);
        a = s.analyzer;
    }
    if (!a) return 0;
    const int n = clampT(a->waveColumns() - from, 0, maxColumns);
    if (n > 0) std::memcpy(out, a->waveData() + static_cast<size_t>(from) * 3, static_cast<size_t>(n) * 3);
    return n;
}

}  // namespace rille
