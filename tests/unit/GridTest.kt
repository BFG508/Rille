package app.rille.dj

import app.rille.dj.data.Grid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GridTest {
    private val steady = Grid.constant(1000.0, 22050.0)
    private val drifting = Grid(doubleArrayOf(0.0, 0.0, 20000.0, 80000.0, 4.0, 21000.0, 164000.0, 8.0, 21000.0))

    @Test fun `beats and frames are inverse`() {
        for (g in listOf(steady, drifting)) for (b in listOf(-3.0, 0.0, 0.25, 3.999, 4.0, 5.5, 8.0, 31.0)) assertEquals(b, g.beatAt(g.frameAt(b)), 1e-9)
    }

    @Test fun `tempo follows the anchors`() {
        assertTrue(steady.steady)
        assertTrue(!drifting.steady)
        assertEquals(20000.0, drifting.framesPerBeat(10.0), 1e-9)
        assertEquals(21000.0, drifting.framesPerBeat(90000.0), 1e-9)
    }

    @Test fun `nearest beat and nearest bar`() {
        assertEquals(1000.0 + 22050 * 3, steady.nearest(1000.0 + 22050 * 3.4), 1e-6)
        assertEquals(1000.0 + 22050 * 4, steady.nearest(1000.0 + 22050 * 3.4, 4.0), 1e-6)
    }

    @Test fun `halving and doubling keep the beat under the needle`() {
        val at = 1000.0 + 22050 * 16
        for (f in doubleArrayOf(2.0, 0.5)) {
            val g = steady.scaled(f, at)
            assertEquals(16 * f, g.beatAt(at), 1e-9)
            assertEquals(22050 / f, g.framesPerBeat(at), 1e-9)
        }
        val fine = steady.scaled(1.01, at)
        assertEquals(at, fine.nearest(at), 1e-6)
    }

    @Test fun `moving and renumbering`() {
        assertEquals(0.0, steady.shifted(500.0).beatAt(1500.0), 1e-9)
        assertEquals(1.0, steady.renumbered(1.0).beatAt(1000.0), 1e-9)
    }

    @Test fun `halving on an odd beat preserves integer beat parity`() {
        val atOdd = 1000.0 + 22050 * 15
        val g = steady.scaled(0.5, atOdd)
        val b = g.beatAt(1000.0)
        assertEquals(Math.round(b).toDouble(), b, 1e-9)
        assertEquals(44100.0, g.framesPerBeat(atOdd), 1e-9)
    }

    @Test fun `scaling a drifting grid preserves pivot beat`() {
        val pivot = 80000.0
        val before = drifting.beatAt(pivot)
        val doubled = drifting.scaled(2.0, pivot)
        assertEquals(before * 2.0, doubled.beatAt(pivot), 1e-9)
        assertEquals(10000.0, doubled.framesPerBeat(10.0), 1e-9)
    }

    @Test fun `empty triples fall back safely`() {
        val g = Grid(doubleArrayOf())
        assertTrue(g.steady)
        assertEquals(0.0, g.beatAt(0.0), 1e-9)
    }
}
