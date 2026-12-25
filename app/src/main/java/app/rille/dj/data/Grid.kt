package app.rille.dj.data

import kotlin.math.max
import kotlin.math.round

/** Same mapping as cpp/engine/BeatGrid.h. Beats divisible by four are downbeats. */
class Grid(triples: DoubleArray) {
    private val n = triples.size / 3
    private val frame = DoubleArray(n) { triples[it * 3] }
    private val beat = DoubleArray(n) { triples[it * 3 + 1] }
    private val length = DoubleArray(n) { i ->
        if (i + 1 < n) (triples[i * 3 + 3] - triples[i * 3]) / max(1e-9, triples[i * 3 + 4] - triples[i * 3 + 1]) else triples[i * 3 + 2]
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
        if (n == 1) {
            val b = round(beatAt(pivot))
            return Grid(doubleArrayOf(frameAt(b), b * factor.let { if (it == 2.0 || it == 0.5) it else 1.0 }, length[0] / factor))
        }
        return Grid(triples().also {
            for (i in it.indices step 3) {
                it[i + 1] *= factor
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
