package app.rille.dj.data

import kotlin.math.abs
import kotlin.math.min

/** Musical keys: 0..11 are major from C, 12..23 minor from C, -1 unknown. */
object Key {
    private val MAJOR = intArrayOf(8, 3, 10, 5, 12, 7, 2, 9, 4, 11, 6, 1)
    private val MINOR = intArrayOf(5, 12, 7, 2, 9, 4, 11, 6, 1, 8, 3, 10)
    private val NAMES = arrayOf("C", "Db", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B")

    fun isMinor(key: Int) = key >= 12

    /** Whether [note], counted in semitones from any C, belongs to [key]. */
    fun has(key: Int, note: Int): Boolean {
        if (key !in 0..23) return true
        // A minor key has the notes of the major one three semitones up.
        val root = if (isMinor(key)) key - 12 + 3 else key
        return 0b101010110101 shr (note - root).mod(12) and 1 == 1
    }

    /** Position on the Camelot wheel, 1..12. */
    fun hour(key: Int) = if (isMinor(key)) MINOR[key - 12] else MAJOR[key]

    fun shift(key: Int, semitones: Int): Int {
        if (key < 0) return key
        val base = if (isMinor(key)) 12 else 0
        return base + (key - base + semitones).mod(12)
    }

    /** @param notation 0 Camelot, 1 note names, 2 Open Key */
    fun label(key: Int, notation: Int): String = when {
        key !in 0..23 -> ""
        notation == 1 -> NAMES[key % 12] + if (isMinor(key)) "m" else ""
        notation == 2 -> "${(hour(key) + 4) % 12 + 1}${if (isMinor(key)) "m" else "d"}"
        else -> "${hour(key)}${if (isMinor(key)) "A" else "B"}"
    }

    /** Steps apart on the wheel: 0 same notes, 1 blends well, 2+ clashes. */
    fun distance(a: Int, b: Int): Int {
        if (a !in 0..23 || b !in 0..23) return 99
        val d = abs(hour(a) - hour(b)).let { min(it, 12 - it) }
        return if (isMinor(a) == isMinor(b)) d else d + if (d == 0) 0 else 1
    }

    fun blends(a: Int, b: Int) = distance(a, b) <= 1

    /**
     * The smallest pitch shift that lets [key] blend with [target]; 0 when it already does. Two semitones
     * reach every key of the same mode; between major and minor they come at least within a diagonal step.
     */
    fun shiftTo(key: Int, target: Int): Int? {
        if (key !in 0..23 || target !in 0..23) return null
        return intArrayOf(0, 1, -1, 2, -2).minByOrNull { s -> abs(s) * 2 + CLASH[min(distance(shift(key, s), target), 3)] }
    }

    private val CLASH = intArrayOf(0, 1, 5, 100)
}
