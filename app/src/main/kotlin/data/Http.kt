package app.rille.dj.data

import app.rille.dj.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class HttpError(val code: Int) : IOException("HTTP $code")

/** The platform client is enough here: a handful of JSON calls, covers and downloads. */
object Http {
    private val AGENT = "Rille/${BuildConfig.VERSION_NAME} (Android)"

    fun query(vararg p: Pair<String, Any?>): String =
        p.filter { it.second != null }.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v.toString(), "UTF-8")}" }

    private fun open(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 20_000
        c.setRequestProperty("User-Agent", AGENT)
        return c
    }

    /** @throws HttpError for anything but 2xx, after waiting out up to two rate limits. */
    suspend fun text(url: String): String = withContext(Dispatchers.IO) {
        var tries = 0
        while (true) {
            val c = open(url)
            try {
                val code = c.responseCode
                if (code in 200..299) return@withContext c.inputStream.use { it.readBytes().decodeToString() }
                val wait = c.getHeaderField("Retry-After")?.toLongOrNull() ?: 2L
                if (code != 429 || tries++ >= 2 || wait > 10) throw HttpError(code)
                delay(wait * 1000)
            } finally {
                c.disconnect()
            }
        }
        error("unreachable")
    }

    suspend fun bytes(url: String, limit: Int = 8 shl 20): ByteArray = withContext(Dispatchers.IO) {
        val c = open(url)
        try {
            if (c.responseCode !in 200..299) throw HttpError(c.responseCode)
            val out = ByteArrayOutputStream(maxOf(4096, c.contentLength.coerceAtMost(limit)))
            c.inputStream.use { copy(it, limit.toLong()) { b, n -> out.write(b, 0, n) } }
            out.toByteArray()
        } finally {
            c.disconnect()
        }
    }

    /** Downloads next to [target] and renames, so a broken transfer never looks complete. */
    suspend fun download(url: String, target: File, progress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        val part = File(target.path + ".part")
        var tries = 0
        try {
            while (true) {
                val c = open(url)
                try {
                    val code = c.responseCode
                    if (code == 429 && tries++ < 2) {
                        val wait = c.getHeaderField("Retry-After")?.toLongOrNull() ?: 2L
                        if (wait <= 10) {
                            c.disconnect()
                            delay(wait * 1000)
                            continue
                        }
                    }
                    if (code !in 200..299) throw HttpError(code)
                    val total = c.contentLength.toLong()
                    var got = 0L
                    part.outputStream().use { o ->
                        c.inputStream.use { i ->
                            copy(i, Long.MAX_VALUE) { b, n ->
                                o.write(b, 0, n)
                                got += n
                                if (total > 0) progress(got.toFloat() / total)
                            }
                        }
                    }
                    if (total > 0 && got < total) throw IOException("short read")
                    if (!part.renameTo(target)) throw IOException("rename")
                    return@withContext
                } finally {
                    c.disconnect()
                }
            }
        } finally {
            part.delete()
        }
    }

    private suspend fun copy(i: InputStream, limit: Long, sink: (ByteArray, Int) -> Unit) {
        val buffer = ByteArray(1 shl 16)
        var total = 0L
        while (true) {
            coroutineContext.ensureActive()
            val n = i.read(buffer)
            if (n < 0) return
            total += n
            if (total > limit) throw IOException("too large")
            sink(buffer, n)
        }
    }
}
