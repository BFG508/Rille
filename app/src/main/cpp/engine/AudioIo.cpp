#include "AudioIo.h"

namespace rille {

bool AudioIo::open(bool keepRate) {
    oboe::AudioStreamBuilder b;
    b.setDirection(oboe::Direction::Output)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(oboe::SharingMode::Exclusive)
        ->setUsage(oboe::Usage::Media)
        ->setContentType(oboe::ContentType::Music)
        ->setFormat(oboe::AudioFormat::Float)
        ->setFormatConversionAllowed(true)
        ->setChannelCount(config_.channels)
        ->setChannelConversionAllowed(config_.channels <= 2)
        ->setDataCallback(this)
        ->setErrorCallback(this);
    if (config_.deviceId > 0) b.setDeviceId(config_.deviceId);
    // A take in progress and the tracks on air were set up for this rate.
    if (keepRate) b.setSampleRate(engine_.sampleRate())->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::High);
    std::shared_ptr<oboe::AudioStream> s;
    if (b.openStream(s) != oboe::Result::OK) {
        // Some devices refuse the requested routing or channel count.
        b.setDeviceId(oboe::kUnspecified)->setChannelCount(2)->setSharingMode(oboe::SharingMode::Shared);
        if (b.openStream(s) != oboe::Result::OK) return false;
    }
    if (s->getSampleRate() != engine_.sampleRate()) engine_.setSampleRate(s->getSampleRate());
    outChannels_ = s->getChannelCount();
    burst_ = s->getFramesPerBurst();
    s->setBufferSizeInFrames(s->getFramesPerBurst() * std::max(1, config_.bursts));
    bufferFrames_ = s->getBufferSizeInFrames();
    lowLatency_ = s->getPerformanceMode() == oboe::PerformanceMode::LowLatency;
    aaudio_ = s->getAudioApi() == oboe::AudioApi::AAudio;
    s->setPerformanceHintEnabled(true);
    sinceCheck_ = 1 << 30;
    latencyMs_ = 0;
    xruns_ = 0;
    if (s->requestStart() != oboe::Result::OK) {
        s->close();
        return false;
    }
    stream_ = s;
    seen_ = callbacks_.load();
    seenAtNs_ = monotonicNs();
    return true;
}

bool AudioIo::start(const OutputConfig& c) {
    std::lock_guard<std::mutex> g(lock_);
    if (stream_) {
        stream_->stop();
        stream_->close();
        stream_.reset();
    }
    config_ = c;
    wanted_ = true;
    running_ = open();
    return running_;
}

void AudioIo::stop() {
    std::lock_guard<std::mutex> g(lock_);
    wanted_ = false;
    if (stream_) {
        stream_->stop();
        stream_->close();
        stream_.reset();
    }
    running_ = false;
}

void AudioIo::onErrorAfterClose(oboe::AudioStream* dead, oboe::Result) {
    // Headphones unplugged, USB interface gone, Bluetooth connected... reopen on whatever is there now.
    std::lock_guard<std::mutex> g(lock_);
    // A late notice about a stream that was already replaced must not take the new one down.
    if (stream_ && stream_.get() != dead) return;
    stream_.reset();
    running_ = false;
    if (!wanted_) return;
    config_.deviceId = 0;
    running_ = open(true);  // if the audio service is not back yet, watch() insists
}

void AudioIo::watch() {
    if (!wanted_) return;
    std::unique_lock<std::mutex> g(lock_, std::try_to_lock);
    if (!g.owns_lock() || !wanted_) return;
    const uint32_t n = callbacks_.load();
    const int64_t now = monotonicNs();
    if (stream_ && n != seen_) {
        seen_ = n;
        seenAtNs_ = now;
        return;
    }
    if (now - seenAtNs_ < 1'500'000'000) return;
    if (stream_) {
        stream_->stop();
        stream_->close();
        stream_.reset();
    }
    seenAtNs_ = now;
    running_ = open(true);
}

void AudioIo::measureLatency(oboe::AudioStream* s) {
    double ms;
    const auto r = s->calculateLatencyMillis();
    if (r && r.value() > 0.0 && r.value() < 1000.0) {
        ms = r.value();
    } else {
        // OpenSL ES does not report it: queue plus a typical mixer path.
        ms = 1000.0 * (s->getBufferSizeInFrames() + s->getFramesPerBurst()) / s->getSampleRate() + 22.0;
    }
    latencyMs_ = latencyMs_ <= 0 || std::fabs(ms - latencyMs_) > 40 ? ms : latencyMs_ + (ms - latencyMs_) * 0.1;
    engine_.outputLatencyNs.store(static_cast<int64_t>(latencyMs_ * 1e6), std::memory_order_relaxed);
}

oboe::DataCallbackResult AudioIo::onAudioReady(oboe::AudioStream* s, void* data, int32_t frames) {
    callbacks_.fetch_add(1, std::memory_order_relaxed);
    engine_.render(static_cast<float*>(data), frames, s->getChannelCount());
    sinceCheck_ += frames;
    if (sinceCheck_ > s->getSampleRate() / 8) {
        sinceCheck_ = 0;
        measureLatency(s);
        const auto x = s->getXRunCount();
        if (x && x.value() > xruns_.load()) {
            xruns_ = x.value();
            const int size = s->getBufferSizeInFrames() + s->getFramesPerBurst();
            if (size <= s->getFramesPerBurst() * 12) {
                s->setBufferSizeInFrames(size);
                bufferFrames_ = s->getBufferSizeInFrames();
            }
        }
    }
    return oboe::DataCallbackResult::Continue;
}

bool AudioIo::startMic(int deviceId) {
    stopMic();
    std::lock_guard<std::mutex> g(lock_);
    oboe::AudioStreamBuilder b;
    b.setDirection(oboe::Direction::Input)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(oboe::SharingMode::Exclusive)
        ->setInputPreset(oboe::InputPreset::Unprocessed)
        ->setFormat(oboe::AudioFormat::Float)
        ->setFormatConversionAllowed(true)
        ->setChannelCount(1)
        ->setChannelConversionAllowed(true)
        ->setSampleRate(engine_.sampleRate())
        ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
        ->setDataCallback(&micSink_);
    if (deviceId > 0) b.setDeviceId(deviceId);
    if (b.openStream(micStream_) != oboe::Result::OK) {
        b.setInputPreset(oboe::InputPreset::Generic)->setSharingMode(oboe::SharingMode::Shared);
        if (b.openStream(micStream_) != oboe::Result::OK) return false;
    }
    if (micStream_->requestStart() != oboe::Result::OK) {
        micStream_->close();
        micStream_.reset();
        return false;
    }
    engine_.micOn = true;
    return true;
}

void AudioIo::stopMic() {
    std::lock_guard<std::mutex> g(lock_);
    engine_.micOn = false;
    if (micStream_) {
        micStream_->stop();
        micStream_->close();
        micStream_.reset();
    }
}

}  // namespace rille
