package app.rille.dj

import app.rille.dj.data.Audius
import org.junit.Assert.assertEquals
import org.junit.Test

class OnlineTest {
    @Test fun `audius key parsing supports words, sharps and flats`() {
        assertEquals(0, Audius.parseKey("C major"))
        assertEquals(12, Audius.parseKey("C minor"))
        assertEquals(13, Audius.parseKey("C# minor"))
        assertEquals(10, Audius.parseKey("Bb major"))
        assertEquals(6, Audius.parseKey("F# major"))
        assertEquals(18, Audius.parseKey("G flat minor"))
        assertEquals(-1, Audius.parseKey(""))
        assertEquals(-1, Audius.parseKey("null"))
    }
}
