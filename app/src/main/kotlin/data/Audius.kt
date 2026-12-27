package app.rille.dj.data

import android.content.Context
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Open catalogue: real audio files that may be mixed, no account needed. */
class Audius(context: Context) {
    private val dir = File(context.cacheDir, "audius").apply { mkdirs() }

    suspend fun trending(genre: String, week: Boolean = true): List<Track> =
        list("$API/tracks/trending?" + Http.query("app_name" to APP, "genre" to genre.ifEmpty { null }, "time" to if (week) "week" else "month", "limit" to 60))

    suspend fun search(query: String): List<Track> = list("$API/tracks/search?" + Http.query("query" to query, "app_name" to APP, "limit" to 40))

    private suspend fun list(url: String): List<Track> {
        val data = JSONObject(Http.text(url)).optJSONArray("data") ?: JSONArray()
        return (0 until data.length()).mapNotNull { data.optJSONObject(it)?.let(::parse) }
    }

    private fun JSONObject.str(key: String): String = optString(key).takeUnless { it == "null" }.orEmpty().trim()

    private fun parse(o: JSONObject): Track? {
        if (o.optBoolean("is_delete") || !o.optBoolean("is_streamable", true) || o.optBoolean("is_stream_gated")) return null
        val id = o.str("id").ifEmpty { return null }
        val title = o.str("title")
        val artist = o.optJSONObject("user")?.str("name").orEmpty()
        val art = o.optJSONObject("artwork")?.run { str("480x480").ifEmpty { str("150x150") } }.orEmpty()
        return Track(
            uri = "audius:$id", source = Source.AUDIUS, title = title, artist = artist, genre = o.str("genre"),
            art = art, durationMs = o.optLong("duration") * 1000, addedAt = System.currentTimeMillis(),
            bpm = o.optDouble("bpm", 0.0).let { if (it.isNaN()) 0f else it.toFloat() }, key = key(o.str("musical_key")), match = Tidy.match(title, artist),
        )
    }

    internal fun key(name: String): Int = parseKey(name)

    suspend fun fetch(id: String, progress: (Float) -> Unit): File {
        val safe = id.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val file = File(dir, "$safe.mp3")
        if (file.exists()) {
            file.setLastModified(System.currentTimeMillis())
            return file
        }
        trim()
        Http.download("$API/tracks/$id/stream?" + Http.query("app_name" to APP), file, progress)
        return file
    }

    /** Keeps the newest downloads within half a gigabyte. */
    private fun trim() {
        var room = 512L shl 20
        dir.listFiles()?.filter { !it.name.endsWith(".part") }?.sortedByDescending { it.lastModified() }?.forEach {
            room -= it.length()
            if (room < 0) it.delete()
        }
    }

    companion object {
        private const val API = "https://api.audius.co/v1"
        private const val APP = "rille"
        val GENRES = listOf(
            "", "House", "Tech House", "Techno", "Deep House", "Disco", "Trance", "Progressive House", "Drum & Bass", "Dubstep", "Electro",
            "Hip-Hop/Rap", "Trap", "R&B/Soul", "Latin", "Pop", "Funk", "Ambient", "Downtempo", "Jungle",
        )
        private val ROOTS = mapOf(
            "c" to 0, "c#" to 1, "db" to 1, "d flat" to 1, "c sharp" to 1,
            "d" to 2, "d#" to 3, "eb" to 3, "e flat" to 3, "d sharp" to 3,
            "e" to 4, "f" to 5, "f#" to 6, "gb" to 6, "g flat" to 6, "f sharp" to 6,
            "g" to 7, "g#" to 8, "ab" to 8, "a flat" to 8, "g sharp" to 8,
            "a" to 9, "a#" to 10, "bb" to 10, "b flat" to 10, "a sharp" to 10, "b" to 11,
        )

        internal fun parseKey(name: String): Int {
            val trimmed = name.trim()
            if (trimmed.isEmpty()) return -1
            val root = ROOTS[trimmed.substringBeforeLast(' ').trim().lowercase()] ?: return -1
            return if (trimmed.endsWith("minor", true) || trimmed.endsWith("m", false)) root + 12 else root
        }
    }
}
