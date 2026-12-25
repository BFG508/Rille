package app.rille.dj.audio

import java.nio.ByteBuffer

/** The C++ engine. Signatures mirror cpp/jni/Bridge.cpp. */
object Native {
    init {
        System.loadLibrary("rille")
    }

    /** Loads the library if nobody has needed it yet. */
    fun warm() = Unit

    external fun init(cache: String, sampleRate: Int, burst: Int)

    external fun startOutput(device: Int, channels: Int, bursts: Int): Boolean
    external fun stopOutput()
    external fun startMic(device: Int): Boolean
    external fun stopMic()
    external fun outputInfo(out: IntArray)

    external fun command(op: Int, target: Int, a: Double, b: Double, i: Long)
    external fun jog(deck: Int, timeNs: Long, frames: Double, session: Int)
    external fun deckParam(deck: Int, what: Int, value: Float)
    external fun mixParam(what: Int, value: Float)
    external fun fxParam(unit: Int, what: Int, value: Float)
    external fun padParam(slot: Int, what: Int, value: Float)
    external fun snapshot(buffer: ByteBuffer)
    external fun housekeeping()

    /** Blocks while decoding. [ticket] shows up in the frame once this track is on the deck. Owns [fd]. Returns an analysis handle, or 0 with a reason in [error]. */
    external fun load(
        deck: Int, ticket: Int, fd: Int, offset: Long, length: Long, startSeconds: Double, known: Long,
        bpmLow: Float, bpmHigh: Float, ramBudget: Long, error: Array<String?>,
    ): Long

    external fun cancelLoad(deck: Int)
    external fun unload(deck: Int)
    external fun liveWave(deck: Int, from: Int, out: ByteArray, outColumn: Int, maxColumns: Int): Int
    external fun setGrid(deck: Int, anchors: DoubleArray)
    external fun loadPad(slot: Int, fd: Int, offset: Long, length: Long): Boolean
    external fun clearPad(slot: Int)

    external fun analyse(fd: Int, offset: Long, length: Long, bpmLow: Float, bpmHigh: Float): Long
    external fun stopAnalysis(stop: Boolean)
    external fun analysisLoad(path: String): Long
    external fun analysisSave(handle: Long, path: String): Boolean
    external fun analysisFree(handle: Long)
    external fun analysisInfo(handle: Long): DoubleArray?
    external fun analysisGrid(handle: Long): DoubleArray?
    external fun analysisRegrid(handle: Long, anchors: DoubleArray): Long
    external fun analysisSections(handle: Long): DoubleArray?
    external fun analysisWave(handle: Long): ByteArray?

    external fun recordStart(fd: Int, format: Int): Boolean
    external fun recordStop(): Boolean
}
