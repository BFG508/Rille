package app.rille.dj

import app.rille.dj.audio.Match
import app.rille.dj.data.Source
import app.rille.dj.data.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MatchTest {
    @Test fun `tempo distance allows half and double time`() {
        assertEquals(0.1032f, Match.stretch(126f, 139f), 1e-3f)
        assertEquals(0f, Match.stretch(87f, 174f), 1e-6f)
        assertEquals(0f, Match.stretch(174f, 87f), 1e-6f)
        assertEquals(-0.0313f, Match.stretch(128f, 124f), 1e-3f)
        assertTrue(Match.stretch(0f, 124f).isNaN())
        assertTrue(Match.stretch(Float.POSITIVE_INFINITY, 124f).isNaN())
        assertTrue(Match.stretch(128f, Float.NaN).isNaN())
    }

    @Test fun `cost prefers compatible bpm and key and penalises recent plays`() {
        val now = 10_000_000_000L
        val good = Track(uri = "a", source = Source.DEMO, title = "A", bpm = 128f, key = 0, playedAt = 0L)
        val clash = Track(uri = "b", source = Source.DEMO, title = "B", bpm = 136f, key = 6, playedAt = 0L)
        val recent = Track(uri = "c", source = Source.DEMO, title = "C", bpm = 128f, key = 0, playedAt = now - 60_000L)
        assertTrue(Match.cost(good, 128f, 0, now) < Match.cost(clash, 128f, 0, now))
        assertTrue(Match.cost(good, 128f, 0, now) < Match.cost(recent, 128f, 0, now))
    }
}
