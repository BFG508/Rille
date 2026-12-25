#pragma once

#include <oboe/Oboe.h>

#include <mutex>

#include "Engine.h"

namespace rille {

struct OutputConfig {
    int deviceId = 0;  // 0 = system default
    int channels = 2;
    int bursts = 2;    // buffer size in bursts; grows by itself if the device cannot keep up
};

class AudioIo : public oboe::AudioStreamDataCallback, public oboe::AudioStreamErrorCallback {
public:
    explicit AudioIo(Engine& e) : engine_(e), micSink_(e) {}
    ~AudioIo() override { stop(); }

    bool start(const OutputConfig& c);
    void stop();
    // Called now and then while the app lives: a stream that should be pulling and is not gets reopened.
    void watch();
    bool running() const { return running_.load(); }

    bool startMic(int deviceId);
    void stopMic();

    int channels() const { return outChannels_.load(); }
    int xruns() const { return xruns_.load(); }
    int bufferFrames() const { return bufferFrames_.load(); }
    int burstFrames() const { return burst_.load(); }
    bool lowLatency() const { return lowLatency_.load(); }
    bool aaudio() const { return aaudio_.load(); }

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream* s, void* data, int32_t frames) override;
    void onErrorAfterClose(oboe::AudioStream* s, oboe::Result error) override;

private:
    class MicSink : public oboe::AudioStreamDataCallback {
    public:
        explicit MicSink(Engine& e) : engine_(e) {}
        oboe::DataCallbackResult onAudioReady(oboe::AudioStream*, void* data, int32_t frames) override {
            engine_.mic.pushMany(static_cast<const float*>(data), static_cast<size_t>(frames));
            return oboe::DataCallbackResult::Continue;
        }

    private:
        Engine& engine_;
    };

    bool open(bool keepRate = false);
    void measureLatency(oboe::AudioStream* s);

    Engine& engine_;
    MicSink micSink_;
    std::mutex lock_;
    OutputConfig config_;
    std::shared_ptr<oboe::AudioStream> stream_, micStream_;
    std::atomic<bool> running_{false}, wanted_{false}, lowLatency_{false}, aaudio_{false};
    std::atomic<int> outChannels_{2}, xruns_{0}, bufferFrames_{0}, burst_{0};
    std::atomic<uint32_t> callbacks_{0};
    uint32_t seen_ = 0;
    int64_t seenAtNs_ = 0;
    int sinceCheck_ = 0;
    double latencyMs_ = 0;
};

}  // namespace rille
