#pragma once

#include <mutex>

#include "../analysis/Analyzer.h"
#include "Deck.h"
#include "Fx.h"
#include "Recorder.h"
#include "Piano.h"
#include "Sampler.h"

namespace rille {

enum class Op : int {
    Play, Pause, Toggle, CueDown, CueUp, SetCue, Seek, BeatJump, AutoLoop, SetLoop, LoopIn, LoopOut, LoopExit,
    LoopResize, LoopMove, Reloop, RollStart, RollEnd, Reverse, Censor, Spinback, PlatterDown, PlatterUp, Sync,
    SlipRelease, PadDown, PadUp, PadStopAll, KeyDown, KeyUp, KeysStop,
    // Internal: carry a heap payload that goes back to the control side for deletion.
    LoadTrack, SetGrid, SetOnsets, LoadPad
};

struct Strip {
    std::atomic<float> trim{1.0f}, autoGain{1.0f};
    std::atomic<float> low{1.0f}, mid{1.0f}, high{1.0f};
    std::atomic<float> filter{0.0f};
    std::atomic<float> fader{1.0f};
    std::atomic<int> side{0};  // -1 left of the crossfader, +1 right, 0 straight through
    std::atomic<bool> pfl{false};

    Isolator eq;
    SweepFilter sweep;
    Smooth gain{1, 1, 8}, volume{1, 1, 5};
    float level[2] = {0, 0};
    int hang = 0;
};

enum class PhonesMode : int { Off, SplitCueLeft, SplitCueRight, SecondPair };

// Everything the UI needs to draw a frame, published once per audio callback.
struct DeckView {
    int64_t heardAtNs = 0;  // when `pos` reaches the speaker
    double pos = 0, slipPos = 0, cue = 0, loopIn = 0, loopOut = 0;
    double framesPerSecond = 0;  // signed playback speed
    double beat = 0;
    double bpm = 0, trackBpm = 0;
    double ready = 0, total = 0;
    double sourceRate = 0;  // sample rate positions are counted in
    float levelL = 0, levelR = 0;
    float tempo = 0, phaseError = 0;
    uint32_t flags = 0;
    uint32_t endedCount = 0;
    int ticket = 0;  // which load put this track here
};

struct EngineView {
    std::array<DeckView, kDecks + 1> decks;
    float masterL = 0, masterR = 0, limiter = 1, micLevel = 0;
    int leader = -1;
    double masterBpm = 0, masterBeat = 0;
    uint32_t pads = 0;
    float load = 0;
    int sampleRate = 48000;
};

enum DeckFlag : uint32_t {
    kLoaded = 1u << 0, kPlaying = 1u << 1, kCueing = 1u << 2, kLooping = 1u << 3, kRolling = 1u << 4,
    kSynced = 1u << 5, kLeader = 1u << 6, kScratching = 1u << 7, kReversed = 1u << 8, kBuffering = 1u << 9,
    kDecoding = 1u << 10, kHasGrid = 1u << 11, kMoving = 1u << 12
};

class Engine {
public:
    static constexpr int kPreview = kDecks;  // extra player for listening to library tracks

    Engine();
    ~Engine();

    // --- control side (any thread) ---------------------------------------------------------------
    void setSampleRate(int sr);  // only while no stream is running
    int sampleRate() const { return sampleRate_.load(std::memory_order_relaxed); }
    void command(Op op, int target, double a = 0, double b = 0, int64_t i = 0);
    void loadTrack(int deck, std::shared_ptr<PcmBuffer> pcm, std::shared_ptr<const BeatGrid> grid,
                   std::shared_ptr<const OnsetList> onsets, double startFrame, int ticket = 0);
    void setGrid(int deck, std::shared_ptr<const BeatGrid> grid);
    void setOnsets(int deck, std::shared_ptr<const OnsetList> onsets);
    void loadPad(int slot, std::shared_ptr<PcmBuffer> pcm);
    void collectGarbage();
    EngineView view() const;

    std::array<Deck, kDecks + 1> decks;
    std::array<Strip, kDecks> strips;
    std::array<FxUnit, 2> fx;
    Sampler sampler;
    Piano piano;
    Recorder recorder;

    std::atomic<float> crossfader{0.0f};  // -1 .. 1
    std::atomic<int> crossfaderCurve{0};  // 0 smooth, 1 open centre, 2 cut
    std::atomic<float> masterGain{1.0f};
    std::atomic<float> samplerGain{0.8f};
    std::atomic<float> pianoGain{0.8f};
    std::atomic<bool> samplerPfl{false};
    std::atomic<int> phonesMode{0};
    std::atomic<float> phonesGain{0.9f};
    std::atomic<float> phonesMix{0.0f};  // 0 = cue only, 1 = master only
    std::atomic<int> pinnedLeader{-1};
    std::atomic<float> micGain{0.0f};
    std::atomic<float> micDuck{0.5f};
    std::atomic<int64_t> outputLatencyNs{20'000'000};
    SpscRing<float> mic{1 << 14};
    std::atomic<bool> micOn{false};

    // --- audio thread ----------------------------------------------------------------------------
    void render(float* out, int frames, int channels);

private:
    struct Cmd {
        Op op;
        int target;
        double a, b;
        int64_t i;
        void* payload;
    };
    struct Trash {
        void* p;
        void (*del)(void*);
    };
    struct TrackPayload {
        std::shared_ptr<PcmBuffer> pcm;
        std::shared_ptr<const BeatGrid> grid;
        std::shared_ptr<const OnsetList> onsets;
        double start;
    };

    void post(const Cmd& c);
    void drain();
    void execute(const Cmd& c);
    template <typename T>
    void retire(T* p) {
        trash_.push({p, [](void* q) { delete static_cast<T*>(q); }});
    }
    void block(int n);
    void pickLeader();
    void lead(int deck);
    LeaderClock leaderClockFor(int deck) const;
    void processStrip(int d, StereoBlock& b, bool live, int n);
    void publish(int frames, int64_t startNs);

    std::atomic<int> sampleRate_{48000};
    float sr_ = 48000.0f;
    std::mutex producer_;
    SpscRing<Cmd> cmds_{1024};
    SpscRing<Trash> trash_{1024};

    std::array<StereoBlock, kDecks + 1> deckOut_;
    StereoBlock master_, phones_, samplerOut_, pianoOut_;
    Limiter limiter_, phonesLimiter_;
    Smooth masterSmooth_{1, 1, 10}, samplerSmooth_{0.8f, 0.8f, 10}, pianoSmooth_{0.8f, 0.8f, 10}, duck_{1, 1, 60}, micSmooth_{0, 0, 20};
    int leader_ = -1;
    bool realign_ = false;  // followers check their beat once the new leader has moved
    LeaderClock leaderClock_;
    double freeBeat_ = 0, freeBps_ = 2.0;  // keeps effects in time when nothing plays
    float masterLevel_[2] = {0, 0}, micLevel_ = 0;
    std::array<uint32_t, kDecks + 1> ended_{};
    std::array<int, kDecks + 1> tickets_{};
    float recBuf_[kBlock * 2] = {};

    double clockNs_ = 0;
    float load_ = 0;
    mutable std::atomic<uint32_t> seq_{0};
    EngineView view_;
};

}  // namespace rille
