#include <android/log.h>
#include <jni.h>

#include <mutex>

#include "../engine/AudioIo.h"
#include "../engine/Loader.h"

using namespace rille;

namespace {

struct App {
    Engine engine;
    AudioIo io{engine};
    Loader loader;
    std::atomic<bool> stopBatch{false};
    explicit App(std::string cache) : loader(engine, std::move(cache)) {}
};

App* g = nullptr;

using AnalysisPtr = std::shared_ptr<const Analysis>;

jlong box(AnalysisPtr a) { return a ? reinterpret_cast<jlong>(new AnalysisPtr(std::move(a))) : 0; }
AnalysisPtr unbox(jlong h) { return h ? *reinterpret_cast<AnalysisPtr*>(h) : nullptr; }

std::string str(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string out(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

bool deckOk(jint d) { return g && d >= 0 && d <= kDecks; }
bool stripOk(jint d) { return g && d >= 0 && d < kDecks; }

}  // namespace

#define FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_app_rille_dj_audio_Native_##name

FN(void, init)(JNIEnv* env, jobject, jstring cache, jint sampleRate, jint burst) {
    if (g) return;
    if (sampleRate > 0) oboe::DefaultStreamValues::SampleRate = sampleRate;
    if (burst > 0) oboe::DefaultStreamValues::FramesPerBurst = burst;
    g = new App(str(env, cache));
}

// --- streams -------------------------------------------------------------------------------------

FN(jboolean, startOutput)(JNIEnv*, jobject, jint device, jint channels, jint bursts) {
    return g && g->io.start({device, channels, bursts});
}
FN(void, stopOutput)(JNIEnv*, jobject) { if (g) g->io.stop(); }
FN(jboolean, startMic)(JNIEnv*, jobject, jint device) { return g && g->io.startMic(device); }
FN(void, stopMic)(JNIEnv*, jobject) { if (g) g->io.stopMic(); }
FN(void, outputInfo)(JNIEnv* env, jobject, jintArray out) {
    if (!g) return;
    const jint v[8] = {g->io.running(), g->engine.sampleRate(), g->io.channels(), g->io.bufferFrames(), g->io.burstFrames(),
                       g->io.xruns(), static_cast<jint>(g->engine.outputLatencyNs.load() / 1000),
                       (g->io.lowLatency() ? 1 : 0) | (g->io.aaudio() ? 2 : 0)};
    env->SetIntArrayRegion(out, 0, 8, v);
}

// --- commands and parameters ---------------------------------------------------------------------

FN(void, command)(JNIEnv*, jobject, jint op, jint target, jdouble a, jdouble b, jlong i) {
    if (g && op >= 0 && op <= static_cast<int>(Op::KeysStop)) g->engine.command(static_cast<Op>(op), target, a, b, i);
}
FN(void, jog)(JNIEnv*, jobject, jint deck, jlong timeNs, jdouble frames, jint session) {
    if (deckOk(deck)) g->engine.decks[deck].jog.push({timeNs, frames, static_cast<uint32_t>(session)});
}
FN(void, deckParam)(JNIEnv*, jobject, jint deck, jint what, jfloat v) {
    if (!deckOk(deck)) return;
    Deck& d = g->engine.decks[deck];
    switch (what) {
        case 0: d.tempo = v; return;
        case 1: d.keyShift = v; return;
        case 2: d.bend = v; return;
        case 3: d.startSec = v; return;
        case 4: d.brakeSec = v; return;
        case 5: d.keylock = v > 0.5f; return;
        case 6: d.slip = v > 0.5f; return;
        case 7: d.quantize = v > 0.5f; return;
        case 8: d.click = v > 0.5f; return;
        case 9: d.syncBeats = std::max(1, static_cast<int>(v)); return;
        default: break;
    }
    if (!stripOk(deck)) return;
    Strip& s = g->engine.strips[deck];
    switch (what) {
        case 20: s.trim = v; break;
        case 21: s.autoGain = v; break;
        case 22: s.low = v; break;
        case 23: s.mid = v; break;
        case 24: s.high = v; break;
        case 25: s.filter = v; break;
        case 26: s.fader = v; break;
        case 27: s.side = static_cast<int>(v); break;
        case 28: s.pfl = v > 0.5f; break;
        case 29: s.sweep.setResonance(v); break;
        default: break;
    }
}
FN(void, mixParam)(JNIEnv*, jobject, jint what, jfloat v) {
    if (!g) return;
    Engine& e = g->engine;
    switch (what) {
        case 0: e.crossfader = v; break;
        case 1: e.crossfaderCurve = static_cast<int>(v); break;
        case 2: e.masterGain = v; break;
        case 3: e.samplerGain = v; break;
        case 4: e.samplerPfl = v > 0.5f; break;
        case 5: e.phonesMode = static_cast<int>(v); break;
        case 6: e.phonesGain = v; break;
        case 7: e.phonesMix = v; break;
        case 8: e.pinnedLeader = static_cast<int>(v); break;
        case 9: e.micGain = v; break;
        case 10: e.micDuck = v; break;
        case 11: e.sampler.quantize = v > 0.5f; break;
        case 12: e.pianoGain = v; break;
        case 13: e.piano.sound = static_cast<int>(v); break;
        case 14: e.piano.sustain = v > 0.5f; break;
        default: break;
    }
}
FN(void, fxParam)(JNIEnv*, jobject, jint unit, jint what, jfloat v) {
    if (!g || unit < 0 || unit > 1) return;
    FxUnit& u = g->engine.fx[unit];
    switch (what) {
        case 0: u.type = static_cast<int>(v); break;
        case 1: u.on = v > 0.5f; break;
        case 2: u.amount = v; break;
        case 3: u.wet = v; break;
        case 4: u.beats = v; break;
        case 5: u.mask = static_cast<uint32_t>(v); break;
        default: break;
    }
}
FN(void, padParam)(JNIEnv*, jobject, jint slot, jint what, jfloat v) {
    if (!g || slot < 0 || slot >= Sampler::kSlots) return;
    Sampler::Slot& s = g->engine.sampler.slots[slot];
    switch (what) {
        case 0: s.gain = v; break;
        case 1: s.mode = static_cast<int>(v); break;
        case 2: s.bpm = v; break;
        default: break;
    }
}

// Layout documented next to its reader in EngineFrame.kt.
FN(void, snapshot)(JNIEnv* env, jobject, jobject buffer) {
    if (!g) return;
    auto* out = static_cast<double*>(env->GetDirectBufferAddress(buffer));
    if (!out) return;
    const EngineView v = g->engine.view();
    out[0] = static_cast<double>(monotonicNs());
    out[1] = v.masterL;
    out[2] = v.masterR;
    out[3] = v.limiter;
    out[4] = v.leader;
    out[5] = v.masterBpm;
    out[6] = v.masterBeat;
    out[7] = v.pads;
    out[8] = v.load;
    out[9] = v.sampleRate;
    out[10] = v.micLevel;
    out[11] = g->engine.recorder.active() ? static_cast<double>(g->engine.recorder.frames()) : -1.0;
    for (int i = 0; i <= kDecks; ++i) {
        const DeckView& d = v.decks[i];
        double* o = out + 16 + i * 24;
        o[0] = d.flags;
        o[1] = d.pos;
        o[2] = d.framesPerSecond;
        o[3] = static_cast<double>(d.heardAtNs);
        o[4] = d.loopIn;
        o[5] = d.loopOut;
        o[6] = d.slipPos;
        o[7] = d.cue;
        o[8] = d.bpm;
        o[9] = d.trackBpm;
        o[10] = d.beat;
        o[11] = d.levelL;
        o[12] = d.levelR;
        o[13] = d.ready;
        o[14] = d.total;
        o[15] = d.tempo;
        o[16] = d.phaseError;
        o[17] = d.endedCount;
        o[18] = d.sourceRate;
        o[19] = d.ticket;
    }
}
FN(void, housekeeping)(JNIEnv*, jobject) {
    if (!g) return;
    g->engine.collectGarbage();
    g->io.watch();
}

// --- tracks --------------------------------------------------------------------------------------

FN(jlong, load)(JNIEnv* env, jobject, jint deck, jint ticket, jint fd, jlong off, jlong len, jdouble start, jlong known, jfloat lo,
                jfloat hi, jlong budget, jobjectArray error) {
    if (!deckOk(deck)) return 0;
    Loader::Request r;
    r.deck = deck;
    r.ticket = ticket;
    r.fd = fd;
    r.offset = off;
    r.length = len;
    r.startSeconds = start;
    r.known = unbox(known);
    r.bpmLow = lo;
    r.bpmHigh = hi;
    r.ramBudget = budget;
    std::string err;
    const auto a = g->loader.load(r, &err);
    if (!a && error) env->SetObjectArrayElement(error, 0, env->NewStringUTF(err.c_str()));
    return box(a);
}
FN(void, cancelLoad)(JNIEnv*, jobject, jint deck) { if (deckOk(deck)) g->loader.cancel(deck); }
FN(void, unload)(JNIEnv*, jobject, jint deck) { if (deckOk(deck)) g->loader.unload(deck); }
FN(jint, liveWave)(JNIEnv* env, jobject, jint deck, jint from, jbyteArray out, jint outColumn, jint maxColumns) {
    if (!deckOk(deck)) return 0;
    std::vector<uint8_t> tmp(static_cast<size_t>(maxColumns) * 3);
    const int n = g->loader.liveWave(deck, from, tmp.data(), maxColumns);
    if (n > 0) env->SetByteArrayRegion(out, outColumn * 3, n * 3, reinterpret_cast<const jbyte*>(tmp.data()));
    return n;
}
FN(void, setGrid)(JNIEnv* env, jobject, jint deck, jdoubleArray anchors) {
    if (!deckOk(deck)) return;
    const jsize n = env->GetArrayLength(anchors) / 3;
    if (n == 0) {
        g->engine.setGrid(deck, nullptr);
        return;
    }
    std::vector<double> v(static_cast<size_t>(n) * 3);
    env->GetDoubleArrayRegion(anchors, 0, n * 3, v.data());
    std::vector<BeatGrid::Anchor> a;
    for (jsize i = 0; i < n; ++i) a.push_back({v[i * 3], v[i * 3 + 1], v[i * 3 + 2]});
    g->engine.setGrid(deck, std::make_shared<BeatGrid>(std::move(a)));
}
FN(jboolean, loadPad)(JNIEnv*, jobject, jint slot, jint fd, jlong off, jlong len) {
    if (!g || slot < 0 || slot >= Sampler::kSlots) return false;
    std::string err;
    auto pcm = g->loader.decodeAll(fd, off, len, 60, &err);
    if (!pcm) return false;
    g->engine.loadPad(slot, std::move(pcm));
    return true;
}
FN(void, clearPad)(JNIEnv*, jobject, jint slot) { if (g && slot >= 0 && slot < Sampler::kSlots) g->engine.loadPad(slot, nullptr); }

// --- analysis ------------------------------------------------------------------------------------

FN(jlong, analyse)(JNIEnv*, jobject, jint fd, jlong off, jlong len, jfloat lo, jfloat hi) {
    if (!g) return 0;
    std::string err;
    return box(g->loader.analyse(fd, off, len, lo, hi, g->stopBatch, &err));
}
FN(void, stopAnalysis)(JNIEnv*, jobject, jboolean stop) { if (g) g->stopBatch = stop; }
FN(jlong, analysisLoad)(JNIEnv* env, jobject, jstring path) { return box(Analysis::load(str(env, path))); }
FN(jboolean, analysisSave)(JNIEnv* env, jobject, jlong h, jstring path) {
    const auto a = unbox(h);
    return a && a->save(str(env, path));
}
FN(void, analysisFree)(JNIEnv*, jobject, jlong h) { delete reinterpret_cast<AnalysisPtr*>(h); }
FN(jdoubleArray, analysisInfo)(JNIEnv* env, jobject, jlong h) {
    const auto a = unbox(h);
    if (!a) return nullptr;
    const jdouble v[12] = {a->bpm, a->steady ? 1.0 : 0.0, a->beatConfidence, static_cast<double>(a->key), a->keyConfidence, a->lufs,
                           a->peak, static_cast<double>(a->sampleRate), static_cast<double>(a->frames),
                           static_cast<double>(a->firstSound), static_cast<double>(a->lastSound), 0.0};
    jdoubleArray out = env->NewDoubleArray(12);
    if (out) env->SetDoubleArrayRegion(out, 0, 12, v);
    return out;
}
FN(jdoubleArray, analysisGrid)(JNIEnv* env, jobject, jlong h) {
    const auto a = unbox(h);
    if (!a) return nullptr;
    std::vector<double> v;
    for (const auto& k : a->anchors) v.insert(v.end(), {k.frame, k.beat, k.framesPerBeat});
    jdoubleArray out = env->NewDoubleArray(static_cast<jsize>(v.size()));
    if (out) env->SetDoubleArrayRegion(out, 0, static_cast<jsize>(v.size()), v.data());
    return out;
}
// A copy of the analysis with a hand-corrected grid; sections keep their beats.
FN(jlong, analysisRegrid)(JNIEnv* env, jobject, jlong h, jdoubleArray anchors) {
    const auto a = unbox(h);
    const jsize n = env->GetArrayLength(anchors) / 3;
    if (!a || n == 0) return 0;
    std::vector<double> v(static_cast<size_t>(n) * 3);
    env->GetDoubleArrayRegion(anchors, 0, n * 3, v.data());
    auto b = std::make_shared<Analysis>(*a);
    b->anchors.clear();
    for (jsize i = 0; i < n; ++i) b->anchors.push_back({v[i * 3], v[i * 3 + 1], v[i * 3 + 2]});
    b->steady = n == 1;
    if (n == 1) b->bpm = 60.0 * a->sampleRate / b->anchors[0].framesPerBeat;
    b->beatConfidence = 1.0f;
    return box(std::move(b));
}
FN(jdoubleArray, analysisSections)(JNIEnv* env, jobject, jlong h) {
    const auto a = unbox(h);
    if (!a) return nullptr;
    std::vector<double> v;
    for (const auto& s : a->sections) v.insert(v.end(), {s.beat, static_cast<double>(s.kind), s.energy / 255.0});
    jdoubleArray out = env->NewDoubleArray(static_cast<jsize>(v.size()));
    if (out) env->SetDoubleArrayRegion(out, 0, static_cast<jsize>(v.size()), v.data());
    return out;
}
FN(jbyteArray, analysisWave)(JNIEnv* env, jobject, jlong h) {
    const auto a = unbox(h);
    if (!a) return nullptr;
    jbyteArray out = env->NewByteArray(static_cast<jsize>(a->wave.size()));
    if (out) env->SetByteArrayRegion(out, 0, static_cast<jsize>(a->wave.size()), reinterpret_cast<const jbyte*>(a->wave.data()));
    return out;
}

// --- recording -----------------------------------------------------------------------------------

FN(jboolean, recordStart)(JNIEnv*, jobject, jint fd, jint format) {
    return g && g->engine.recorder.start(fd, static_cast<Recorder::Format>(format), g->engine.sampleRate());
}
FN(jboolean, recordStop)(JNIEnv*, jobject) { return g && g->engine.recorder.stop(); }
