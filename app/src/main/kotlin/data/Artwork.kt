package app.rille.dj.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.util.Size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.scale
import androidx.core.net.toUri
import java.io.File
import java.util.Collections
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Cover art from tags, the system or the web, kept as small JPEGs. */
class Artwork(private val context: Context) {
    private val dir = File(context.cacheDir, "art").apply { mkdirs() }
    private val memory = object : LruCache<String, ImageBitmap>((Runtime.getRuntime().maxMemory() / 24).toInt()) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }
    private val missing: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val worker = Dispatchers.IO.limitedParallelism(3)

    fun cached(key: String, size: Int): ImageBitmap? = memory.get("$key@$size")

    private fun key(t: Track) = if (t.source == Source.DEVICE || t.source == Source.FOLDER || t.source == Source.FILE) t.uri else t.art

    suspend fun of(t: Track, size: Int): ImageBitmap? {
        val key = key(t)
        if (key.isEmpty() || t.source == Source.DEMO) return null
        return load(key, size) {
            when {
                key.startsWith("http") -> remote(key)
                else -> local(t)
            }
        }
    }

    suspend fun of(url: String, size: Int): ImageBitmap? = if (url.isEmpty()) null else load(url, size) { remote(url) }

    private suspend fun load(key: String, size: Int, fetch: suspend () -> Bitmap?): ImageBitmap? {
        val id = "$key@$size"
        memory.get(id)?.let { return it }
        if (key in missing) return null
        return withContext(worker) {
            memory.get(id)?.let { return@withContext it }
            val file = File(dir, "${key.hashCode().toUInt().toString(16)}-${key.length}.jpg")
            var full = if (file.exists()) BitmapFactory.decodeFile(file.path) else null
            if (full == null) {
                full = runCatching { fetch() }.getOrNull()?.let { shrink(it, 480) }
                if (full == null) {
                    if (missing.size > 512) missing.clear()
                    missing += key
                    return@withContext null
                }
                val tmp = File(dir, "${file.name}.tmp")
                runCatching {
                    tmp.outputStream().use { full.compress(Bitmap.CompressFormat.JPEG, 86, it) }
                    if (!tmp.renameTo(file)) tmp.delete()
                }
            }
            val image = shrink(full, size).asImageBitmap()
            memory.put(id, image)
            image
        }
    }

    private suspend fun remote(url: String): Bitmap? = Http.bytes(url).let { decodeSampled(it, 480) }

    private fun decodeSampled(bytes: ByteArray, target: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        o.inSampleSize = max(1, Integer.highestOneBit(max(1, max(o.outWidth, o.outHeight) / target)))
        o.inJustDecodeBounds = false
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
    }

    private fun local(t: Track): Bitmap? {
        val uri = t.uri.toUri()
        if (Build.VERSION.SDK_INT >= 29 && t.source == Source.DEVICE) {
            runCatching { return context.contentResolver.loadThumbnail(uri, Size(480, 480), null) }
        }
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, uri)
            r.embeddedPicture?.let { bytes ->
                decodeSampled(bytes, 480)?.let { return it }
            }
        } catch (_: Exception) {
            // Falls through to the album cover.
        } finally {
            runCatching { r.release() }
        }
        if (t.art.startsWith("content:")) {
            runCatching { context.contentResolver.openInputStream(t.art.toUri())?.use { return decodeSampled(it.readBytes(), 480) } }
        }
        return null
    }

    private fun shrink(b: Bitmap, size: Int): Bitmap {
        val side = minOf(b.width, b.height)
        if (side <= 0) return b
        val square = if (b.width == b.height) b else Bitmap.createBitmap(b, (b.width - side) / 2, (b.height - side) / 2, side, side)
        val out = if (side <= size) square else square.scale(size, size)
        if (square !== b && out !== square) square.recycle()
        return out
    }
}

@Composable
fun rememberArt(artwork: Artwork, track: Track?, size: Int): State<ImageBitmap?> {
    val key = track?.let { if (it.source == Source.DEVICE || it.source == Source.FOLDER || it.source == Source.FILE) it.uri else it.art }.orEmpty()
    return produceState(if (key.isEmpty()) null else artwork.cached(key, size), track?.id, track?.uri, size) {
        if (track == null) {
            value = null
            return@produceState
        }
        if (value == null) {
            // Rows flying past during a fling should not cost a decode.
            delay(40)
            value = artwork.of(track, size)
        }
    }
}

@Composable
fun rememberArt(artwork: Artwork, url: String, size: Int): State<ImageBitmap?> = produceState(artwork.cached(url, size), url, size) {
    if (value == null && url.isNotEmpty()) {
        delay(40)
        value = artwork.of(url, size)
    }
}
