package app.rille.dj.audio

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import app.rille.dj.data.Recording
import app.rille.dj.data.Track
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Records the master to Music/Rille and writes down what was playing. */
class Tape(private val console: Console) {
    private val context = console.context

    var rolling by mutableStateOf(false)
        private set
    var seconds by mutableIntStateOf(0)
        private set
    /** Set when the last take could not be started or written. */
    var failed by mutableStateOf(false)

    private var target: Uri? = null
    private var file: File? = null
    private var name = ""
    private var startedAt = 0L
    private val notes = StringBuilder()

    fun toggle() = if (rolling) stop() else start()

    private fun start() {
        failed = false
        rolling = true
        seconds = 0
        notes.setLength(0)
        startedAt = System.currentTimeMillis()
        val m4a = console.settings.recordFormat == 1
        name = "Rille " + SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.US).format(Date(startedAt)) + if (m4a) ".m4a" else ".wav"
        console.aboutToPlay()
        console.scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { open(if (m4a) "audio/mp4" else "audio/x-wav")?.let { Native.recordStart(it, if (m4a) 1 else 0) } ?: false }.getOrDefault(false) }
            if (!ok) {
                discard()
                rolling = false
                failed = true
            } else {
                console.decks.filter { it.playing }.forEach { d -> d.track?.let(::note) }
            }
        }
    }

    private fun open(mime: String): Int? {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, name)
                put(MediaStore.Audio.Media.TITLE, name.substringBeforeLast('.'))
                put(MediaStore.Audio.Media.ARTIST, "Rille")
                put(MediaStore.Audio.Media.MIME_TYPE, mime)
                put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/Rille")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values) ?: return null
            target = uri
            return context.contentResolver.openFileDescriptor(uri, "rw")?.detachFd()
        }
        val shared = ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        val base = if (shared) @Suppress("DEPRECATION") Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC) else null
        val dir = base?.let { File(it, "Rille") }?.takeIf { it.mkdirs() || it.isDirectory } ?: File(context.getExternalFilesDir(null) ?: context.filesDir, "recordings").apply { mkdirs() }
        val f = File(dir, name)
        file = f
        target = null
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE).detachFd()
    }

    private fun discard() {
        target?.let { runCatching { context.contentResolver.delete(it, null, null) } }
        file?.delete()
        target = null
        file = null
    }

    private fun stop() {
        rolling = false
        val length = seconds
        console.scope.launch(Dispatchers.IO) {
            val ok = Native.recordStop()
            val uri = target
            val f = file
            target = null
            file = null
            if (!ok) {
                failed = true
                return@launch
            }
            var size = 0L
            val stored = if (uri != null) {
                context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
                context.contentResolver.openFileDescriptor(uri, "r")?.use { size = it.statSize }
                uri.toString()
            } else {
                f ?: return@launch
                size = f.length()
                MediaScannerConnection.scanFile(context, arrayOf(f.path), null, null)
                Uri.fromFile(f).toString()
            }
            console.db.recordings().add(
                Recording(uri = stored, name = name.substringBeforeLast('.'), startedAt = startedAt, durationMs = length * 1000L, size = size, tracklist = notes.toString().trim()),
            )
        }
    }

    /** Adds a line to the tracklist of the take in progress. */
    fun note(t: Track) {
        if (!rolling) return
        val line = "${t.title}\t${t.artist}"
        if (!notes.contains(line)) notes.append((System.currentTimeMillis() - startedAt - if (notes.isEmpty()) 0 else 20_000).coerceAtLeast(0)).append('\t').append(line).append('\n')
    }

    fun mirror(f: EngineFrame) {
        if (!rolling) return
        val n = f.recordedFrames
        if (n >= 0) {
            val s = (n / f.sampleRate.coerceAtLeast(1)).toInt()
            if (s != seconds) seconds = s
        }
    }

    /** A link other apps can open. */
    fun shareable(r: Recording): Uri {
        val u = Uri.parse(r.uri)
        return if (u.scheme == "file") FileProvider.getUriForFile(context, context.packageName + ".files", File(u.path!!)) else u
    }

    suspend fun delete(r: Recording) = withContext(Dispatchers.IO) {
        val u = Uri.parse(r.uri)
        runCatching { if (u.scheme == "file") File(u.path!!).delete() else context.contentResolver.delete(u, null, null) }
        console.db.recordings().remove(r.id)
    }
}
