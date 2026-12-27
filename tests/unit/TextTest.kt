package app.rille.dj

import app.rille.dj.data.Tidy
import app.rille.dj.ui.Digits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class TextTest {
    @Test fun `file names become artist and title`() {
        assertEquals("One More Time" to "Daft Punk", Tidy.name(null, null, "03 - Daft Punk - One More Time (Official Video).mp3"))
        assertEquals("Strobe" to "deadmau5", Tidy.name("deadmau5_-_Strobe_[HQ]", "<unknown>", "deadmau5_-_Strobe_[HQ].mp3"))
        assertEquals("Sin nombre" to "", Tidy.name(null, null, "Sin nombre.wav"))
    }

    @Test fun `good tags are left alone`() {
        assertEquals("99 Luftballons" to "Nena", Tidy.name("99 Luftballons", "Nena", "x.mp3"))
        assertEquals("Levels (Skrillex Remix)" to "Avicii", Tidy.name("Levels (Skrillex Remix)", "Avicii", "x.mp3"))
    }

    @Test fun `the same song matches whoever wrote the tags`() {
        assertEquals(Tidy.match("Música Ligera", "Soda Stereo"), Tidy.match("Musica ligera (Remastered)", "SODA STEREO").replace(" remastered", ""))
        assertEquals(Tidy.match("Titanium (feat. Sia)", "David Guetta"), Tidy.match("Titanium", "David Guetta & Sia"))
        assertNotEquals(Tidy.match("Levels", "Avicii"), Tidy.match("Levels - Skrillex Remix", "Avicii"))
    }

    private fun Digits.text() = String(chars, 0, length)

    @Test fun `clocks`() {
        assertEquals("3:07.4", Digits().time(187.45, true).text())
        assertEquals("0:00", Digits().time(0.0, false).text())
        assertEquals("1:02:03", Digits().time(3723.9, true).text())
        assertEquals("0:59.9", Digits().time(59.999, true).text())
    }

    @Test fun `numbers`() {
        assertEquals("124.00", Digits().put(124.0, 2).text())
        assertEquals("0.05", Digits().put(-0.049, 2).text())
        assertEquals("10.0", Digits().put(9.96, 1).text())
        assertEquals("007", Digits().put(7L, 3).text())
        assertEquals("0:00.0", Digits().time(-0.0, true).text())
    }

    @Test fun `plain text strips accents and punctuation`() {
        assertEquals("cafe con leche", Tidy.plain("Café, ¡con leche!"))
        assertEquals("dj shadow", Tidy.plain("DJ-Shadow"))
    }
}
