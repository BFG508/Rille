package app.rille.dj.data

import kotlin.math.max
import kotlin.math.round

/** Same mapping as cpp/engine/BeatGrid.h. Beats divisible by four are downbeats. */
class Grid(triples: DoubleArray) {
    private val n = max(1, triples.size / 3)
    private val frame = DoubleArray(n) { if (triples.size >= 3) triples[it * 3] else 0.0 }
    private val beat = DoubleArray(n) { if (triples.size >= 3) triples[it * 3 + 1] else 0.0 }
    private val length = DoubleArray(n) { i ->
        if (triples.size < 3) 24000.0
        else if (i + 1 < n) max(1.0, (triples[i * 3 + 3] - triples[i * 3]) / max(1e-9, triples[i * 3 + 4] - triples[i * 3 + 1]))
        else max(1.0, triples[i * 3 + 2])
    }

    val steady get() = n == 1

    private fun find(a: DoubleArray, v: Double): Int {
        var lo = 0
        var hi = n
        while (hi - lo > 1) {
            val m = (lo + hi) ushr 1
            if (a[m] <= v) lo = m else hi = m
        }
        return lo
    }

    fun beatAt(f: Double): Double = find(frame, f).let { beat[it] + (f - frame[it]) / length[it] }
    fun frameAt(b: Double): Double = find(beat, b).let { frame[it] + (b - beat[it]) * length[it] }
    fun framesPerBeat(f: Double): Double = length[find(frame, f)]
    fun nearest(f: Double, unit: Double = 1.0): Double = frameAt(round(beatAt(f) / unit) * unit)

    fun triples() = DoubleArray(n * 3) { i ->
        when (i % 3) {
            0 -> frame[i / 3]
            1 -> beat[i / 3]
            else -> length[i / 3]
        }
    }

    fun shifted(frames: Double) = Grid(triples().also { for (i in it.indices step 3) it[i] += frames })
    fun renumbered(beats: Double) = Grid(triples().also { for (i in 1 until it.size step 3) it[i] += beats })

    /** Changes the tempo while the beat nearest to [pivot] stays where it is. */
    fun scaled(factor: Double, pivot: Double): Grid {
        if (factor <= 0.0 || !factor.isFinite()) return this
        val pBeat = round(beatAt(pivot))
        if (n == 1) {
            // When halving, keep integer beat parity by snapping the pivot to the nearest even beat.
            val anchorBeat = if (factor == 0.5) round(pBeat / 2.0) * 2.0 else pBeat
            val newBeat = if (factor == 2.0 || factor == 0.5) anchorBeat * factor else anchorBeat
            return Grid(doubleArrayOf(frameAt(anchorBeat), newBeat, length[0] / factor))
        }
        val anchorBeat = if (factor == 0.5) round(pBeat / 2.0) * 2.0 else pBeat
        return Grid(triples().also {
            for (i in it.indices step 3) {
                it[i + 1] = anchorBeat * factor + (it[i + 1] - anchorBeat) * factor
                it[i + 2] /= factor
            }
        })
    }

    companion object {
        fun constant(downbeat: Double, framesPerBeat: Double) = Grid(doubleArrayOf(downbeat, 0.0, framesPerBeat))
    }
}

/** @property kind 0 intro, 1 verse, 2 build, 3 drop, 4 break, 5 outro */
class Section(val beat: Double, val kind: Int, val energy: Float)

/** Three-band envelope, 150 columns per second. Grows while the track decodes. */
class Wave(val bytes: ByteArray, @Volatile var columns: Int, @Volatile var complete: Boolean) {
    val capacity get() = bytes.size / 3

    companion object {
        const val RATE = 150
    }
}
