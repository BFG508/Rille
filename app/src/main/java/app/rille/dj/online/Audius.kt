package app.rille.dj.online

import android.content.Context
import app.rille.dj.data.Source
import app.rille.dj.data.Tidy
import app.rille.dj.data.Track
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
        return (0 until data.length()).mapNotNull { parse(data.getJSONObject(it)) }
    }

    private fun parse(o: JSONObject): Track? {
        if (o.optBoolean("is_delete") || !o.optBoolean("is_streamable", true) || o.optBoolean("is_stream_gated")) return null
        val id = o.optString("id").ifEmpty { return null }
        val title = o.optString("title").trim()
        val artist = o.optJSONObject("user")?.optString("name").orEmpty().trim()
        val art = o.optJSONObject("artwork")?.run { optString("480x480").ifEmpty { optString("150x150") } }.orEmpty()
        return Track(
            uri = "audius:$id", source = Source.AUDIUS, title = title, artist = artist, genre = o.optString("genre").takeUnless { it == "null" }.orEmpty(),
            art = art.takeUnless { it == "null" }.orEmpty(), durationMs = o.optLong("duration") * 1000, addedAt = System.currentTimeMillis(),
            bpm = o.optDouble("bpm", 0.0).let { if (it.isNaN()) 0f else it.toFloat() }, key = key(o.optString("musical_key")), match = Tidy.match(title, artist),
        )
    }

    private fun key(name: String): Int {
        val root = ROOTS[name.substringBeforeLast(' ').trim().lowercase()] ?: return -1
        return if (name.endsWith("minor", true)) root + 12 else root
    }

    fun cached(id: String) = File(dir, "$id.mp3").exists()

    suspend fun fetch(id: String, progress: (Float) -> Unit): File {
        val file = File(dir, "$id.mp3")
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
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.forEach {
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
            "c" to 0, "d flat" to 1, "c sharp" to 1, "d" to 2, "e flat" to 3, "d sharp" to 3, "e" to 4, "f" to 5, "g flat" to 6, "f sharp" to 6,
            "g" to 7, "a flat" to 8, "g sharp" to 8, "a" to 9, "b flat" to 10, "a sharp" to 10, "b" to 11,
        )
    }
}
