package app.rille.dj.audio

/**
 * The safe Rust audio engine (`#![forbid(unsafe_code)]`).
 * Signatures mirror `rust/src/jni.rs`.
 */
object Native {
    init {
        System.loadLibrary("rille")
    }

    /** Loads the library if nobody has needed it yet. */
    fun warm() = Unit

    external fun init(cache: String, nowNs: Long)
    external fun setSampleRate(sampleRate: Int)
    external fun setOutputLatencyNs(ns: Long)
    external fun setMicOn(on: Boolean)
    external fun render(out: FloatArray, frames: Int, channels: Int)
    external fun pushMic(samples: FloatArray, count: Int)

    external fun command(op: Int, target: Int, a: Double, b: Double, i: Long)
    external fun jog(deck: Int, timeNs: Long, frames: Double, session: Int)
    external fun deckParam(deck: Int, what: Int, value: Float)
    external fun mixParam(what: Int, value: Float)
    external fun fxParam(unit: Int, what: Int, value: Float)
    external fun padParam(slot: Int, what: Int, value: Float)
    external fun snapshot(out: DoubleArray)
    external fun housekeeping()

    /**
     * Decodes via Symphonia using [source]. Returns a positive analysis handle on success,
     * `-1` when Symphonia does not support the container (use [PlatformDecoder]), or `0` on failure.
     */
    external fun load(
        deck: Int, ticket: Int, source: ByteSource, startSeconds: Double, known: Long,
        bpmLow: Float, bpmHigh: Float, ramBudget: Long, error: Array<String?>,
    ): Long

    external fun analyse(source: ByteSource, bpmLow: Float, bpmHigh: Float): Long
    /** Returns `1` on success, `-1` to fall back to [PlatformDecoder], or `0` on failure. */
    external fun loadPad(slot: Int, source: ByteSource): Int

    external fun streamLoadStart(
        deck: Int, ticket: Int, sampleRate: Int, channels: Int, estimatedFrames: Long,
        startSeconds: Double, known: Long, bpmLow: Float, bpmHigh: Float, ramBudget: Long,
    ): Long
    external fun streamAnalyseStart(bpmLow: Float, bpmHigh: Float, sampleRate: Int, channels: Int, estimatedFrames: Long): Long
    external fun streamPadStart(slot: Int, sampleRate: Int, channels: Int, estimatedFrames: Long): Long
    external fun streamFeed(handle: Long, samples: FloatArray, frames: Int): Boolean
    external fun streamLoadFinish(handle: Long, error: Array<String?>): Long
    external fun streamAnalyseFinish(handle: Long): Long
    external fun streamPadFinish(handle: Long): Boolean
    external fun streamCancel(handle: Long)

    external fun cancelLoad(deck: Int)
    external fun unload(deck: Int)
    external fun liveWave(deck: Int, from: Int, out: ByteArray, outColumn: Int, maxColumns: Int): Int
    external fun setGrid(deck: Int, anchors: DoubleArray)
    external fun clearPad(slot: Int)

    external fun stopAnalysis(stop: Boolean)
    external fun analysisLoad(path: String): Long
    external fun analysisSave(handle: Long, path: String): Boolean
    external fun analysisFree(handle: Long)
    external fun analysisInfo(handle: Long): DoubleArray?
    external fun analysisGrid(handle: Long): DoubleArray?
    external fun analysisRegrid(handle: Long, anchors: DoubleArray): Long
    external fun analysisSections(handle: Long): DoubleArray?
    external fun analysisWave(handle: Long): ByteArray?

    external fun recordStart(): Boolean
    external fun recordStop()
    external fun recordPull(out: FloatArray): Int
}
