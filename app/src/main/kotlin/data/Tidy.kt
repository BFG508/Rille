package app.rille.dj.data

import java.text.Normalizer

/** Cleans up what file names and catalogues put around a song's real name. */
object Tidy {
    private val junk = Regex(
        """[(\[][^)\]]*\b(official|oficial|video|v[ií]deo|audio|lyrics?|letra|visuali[sz]er|hd|hq|4k|mv|m/v|explicit|free download|320 ?kbps?)\b[^)\]]*[)\]]""",
        RegexOption.IGNORE_CASE,
    )
    private val trackNumber = Regex("""^\d{1,3}\s*[-._)]\s*(?=\D)""")
    private val spaces = Regex("""\s+""")
    private val marks = Regex("""\p{Mn}+""")
    private val symbols = Regex("""[^\p{L}\p{N}]+""")
    private val credits = Regex("""\b(feat|ft|featuring|with|con|prod)\b.*""")
    private val artistJoiners = Regex("""\b(feat|ft|vs|x)\b.*""", RegexOption.IGNORE_CASE)
    private val versions = Regex("""\b(original mix|extended mix|extended|radio edit|remaster(ed)?|\d{4} remaster(ed)?|album version|single version)\b""")

    /** Splits "Artist - Title (Official Video)" when the tags say nothing useful. */
    fun name(title: String?, artist: String?, file: String): Pair<String, String> {
        val stem = file.substringBeforeLast('.')
        val known = artist?.trim().orEmpty().takeUnless { it.equals("<unknown>", true) || it.equals("unknown artist", true) }.orEmpty()
        val given = title?.trim().orEmpty()
        val tagged = given.isNotEmpty() && given != stem
        if (known.isNotEmpty() && given.isNotEmpty()) return clean(given) to known
        val raw = clean(trackNumber.replace((if (tagged) given else stem).replace('_', ' '), ""))
        val cut = raw.indexOf(" - ")
        return if (known.isEmpty() && cut in 1 until raw.length - 3) raw.substring(cut + 3).trim() to raw.substring(0, cut).trim() else raw to known
    }

    private fun clean(s: String): String {
        val out = spaces.replace(junk.replace(s, " "), " ").trim(' ', '-', '_')
        return out.ifEmpty { s }
    }

    /** Lower case, no accents, no punctuation. */
    fun plain(s: String): String {
        if (s.all { it.code < 128 }) return symbols.replace(s.lowercase(), " ").trim()
        return symbols.replace(marks.replace(Normalizer.normalize(s, Normalizer.Form.NFD), "").lowercase(), " ").trim()
    }

    /** Comparable form of a song: same recording, same string, whoever wrote the tags. */
    fun match(title: String, artist: String): String {
        val lead = plain(artist.split(',', '&', ';').first().replace(artistJoiners, ""))
        val bare = versions.replace(credits.replace(plain(title), ""), "")
        return spaces.replace("$lead|$bare", " ").trim()
    }
}
