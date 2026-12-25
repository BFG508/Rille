#pragma once

#include <string>

#include "../dsp/Fft.h"
#include "../dsp/Filters.h"
#include "../engine/BeatGrid.h"

namespace rille {

enum class SectionKind : uint8_t { Intro, Verse, Build, Drop, Break, Outro };

struct Section {
    double beat;  // first beat of the section
    uint8_t kind;
    uint8_t energy;  // 0..255
};

// What is measured never claims more. Full confidence is for grids corrected by hand.
constexpr float kSureEnough = 0.99f;

struct Analysis {
    static constexpr int kWaveRate = 150;  // columns per second

    int sampleRate = 0;
    int64_t frames = 0;
    double bpm = 0;
    bool steady = true;
    float beatConfidence = 0;
    std::vector<BeatGrid::Anchor> anchors;
    int key = -1;  // 0..11 major from C, 12..23 minor from C
    float keyConfidence = 0;
    float lufs = -70;
    float peak = 0;
    int64_t firstSound = 0, lastSound = 0;
    std::vector<int32_t> onsets;
    std::vector<Section> sections;
    std::vector<uint8_t> wave;  // low, mid, high per column, square-root scaled

    bool save(const std::string& path) const;
    static std::shared_ptr<Analysis> load(const std::string& path);
};

// Fed while the track decodes; finish() runs once everything has been seen.
class Analyzer {
public:
    Analyzer(int sampleRate, int64_t estimatedFrames, float bpmLow, float bpmHigh);

    void feed(const float* stereo, int frames);
    std::shared_ptr<Analysis> finish(const std::atomic<bool>* cancel = nullptr);

    // Live view of the waveform for the UI while decoding.
    const uint8_t* waveData() const { return wave_.data(); }
    int waveColumns() const { return waveCount_.load(std::memory_order_acquire); }

private:
    struct Tempo {
        double hz = 0;
        double phase = 0;  // seconds of beat zero
        bool steady = true;
        float confidence = 0;
        std::vector<double> beats;  // seconds, only when not steady
    };

    void closeColumn();
    void onsetFunction();
    Tempo findTempo();
    bool runsDouble(double hz) const;
    std::vector<double> trackBeats(double hz) const;
    static constexpr int kSpan = 70;  // envelope points looked at on each side of a beat
    using Attack = std::array<double, kSpan * 2 + 1>;
    void fold(double periodSec, double phaseSec, double from, double to, Attack& prof) const;
    double straighten(double periodSec, double phaseSec) const;
    double refinePhase(double periodSec, double phaseSec) const;
    int findDownbeat(const Tempo& t) const;
    void findOnsets(Analysis& a) const;
    void findKey(Analysis& a) const;
    void findSections(Analysis& a) const;
    void loudness(Analysis& a) const;

    int sr_;
    float bpmLow_, bpmHigh_;
    int64_t frames_ = 0;

    Biquad low_, highHp_, midHp_, midLp_;
    std::vector<uint8_t> wave_;
    std::atomic<int> waveCount_{0};
    double colAcc_ = 0, colLen_;
    float colLow_ = 0, colMid_ = 0, colHigh_ = 0;
    float lowHold_ = 0, midHold_ = 0, lowFall_ = 0, midFall_ = 0;

    Biquad kShelf_, kHigh_;
    double loudAcc_ = 0;
    int loudCount_ = 0, loudHop_;
    std::vector<float> loud_;
    float peak_ = 0;

    int dec_;
    double fd_;
    std::vector<float> fir_, firBuf_;
    int firPos_ = 0, decPhase_ = 0;
    std::vector<float> mono_;

    int envHop_;
    int envCount_ = 0;
    float envFull_ = 0, envLow_ = 0;
    std::vector<float> envF_, envL_;

    static constexpr int kWin = 512, kHop = 64;
    double fr_ = 0;  // onset-function frames per second
    std::vector<float> odf_, odfLow_, odfMid_, odfHigh_;
};

}  // namespace rille
