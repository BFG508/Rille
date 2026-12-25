package app.rille.dj

import app.rille.dj.data.Key
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class KeyTest {
    private val aMinor = 21
    private val cMajor = 0

    @Test fun `labels in the three notations`() {
        assertEquals("8A", Key.label(aMinor, 0))
        assertEquals("Am", Key.label(aMinor, 1))
        assertEquals("1m", Key.label(aMinor, 2))
        assertEquals("8B", Key.label(cMajor, 0))
        assertEquals("1d", Key.label(cMajor, 2))
        assertEquals("", Key.label(-1, 0))
    }

    @Test fun `the wheel has every hour once per mode`() {
        assertEquals((1..12).toSet(), (0..11).map(Key::hour).toSet())
        assertEquals((1..12).toSet(), (12..23).map(Key::hour).toSet())
    }

    @Test fun `relatives and neighbours blend, the rest do not`() {
        assertEquals(0, Key.distance(aMinor, cMajor))
        val eMinor = 16
        assertEquals(1, Key.distance(aMinor, eMinor))
        assertTrue(Key.blends(aMinor, eMinor))
        assertTrue(!Key.blends(aMinor, Key.shift(aMinor, 1)))
        assertEquals(99, Key.distance(-1, aMinor))
    }

    @Test fun `a fifth up is one hour on`() {
        for (k in 0..23) assertEquals(Key.hour(k) % 12 + 1, Key.hour(Key.shift(k, 7)))
    }

    @Test fun `matching keys moves as little as possible`() {
        for (a in 0..23) for (b in 0..23) {
            val s = Key.shiftTo(a, b)!!
            val d = Key.distance(Key.shift(a, s), b)
            assertTrue(abs(s) <= 2 && d <= if (Key.isMinor(a) == Key.isMinor(b)) 1 else 2)
            if (Key.blends(a, b)) assertEquals(0, s)
        }
        assertNull(Key.shiftTo(-1, 3))
    }

    @Test fun `a key has its own seven notes`() {
        fun notes(key: Int) = (0..11).filter { Key.has(key, it) }
        assertEquals(listOf(0, 2, 4, 5, 7, 9, 11), notes(0))
        for (k in 0..11) assertEquals(notes(k), notes(12 + (k + 9) % 12)) // the relative minor
        assertEquals(12, notes(-1).size)
    }
}
