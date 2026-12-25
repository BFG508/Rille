package app.rille.dj

import app.rille.dj.audio.Match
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
    }
}
