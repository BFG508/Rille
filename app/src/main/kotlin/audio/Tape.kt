package app.rille.dj.audio

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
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
import androidx.core.net.toUri
import app.rille.dj.data.Recording
import app.rille.dj.data.Track
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Records the master to Music/Rille (WAV or AAC/M4A encoded in Kotlin) and writes down what was playing. */
class Tape(private val console: Console) {
    private val context = console.context
    private val mutex = Mutex()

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

    private var writer: Writer? = null

    private interface Writer {
        fun start(): Boolean
        fun stop(): Boolean
    }

    fun toggle() = if (rolling) stop() else start()

    private fun start() {
        failed = false
        rolling = true
        seconds = 0
        notes.setLength(0)
        startedAt = System.currentTimeMillis()
        val m4a = console.settings.recordFormat == 1
        name = "Rille " + SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.US).format(Date(startedAt)) + if (m4a) ".m4a" else ".wav"
        val initialTracks = console.decks.filter { it.playing }.mapNotNull { it.track }
        console.aboutToPlay()
        console.scope.launch {
            val ok = mutex.withLock {
                withContext(Dispatchers.IO) {
                    var pfd: ParcelFileDescriptor? = null
                    val started = runCatching {
                        pfd = open(if (m4a) "audio/mp4" else "audio/x-wav")
                        val fd = pfd ?: return@runCatching false
                        val sr = console.frame.sampleRate.takeIf { it in 8_000..192_000 } ?: 48_000
                        val w = if (m4a) {
                            M4aWriter(fd, file, sr)
                        } else {
                            WavWriter(fd, sr)
                        }
                        if (!w.start()) return@runCatching false
                        if (!Native.recordStart()) {
                            w.stop()
                            return@runCatching false
                        }
                        pfd = null
                        writer = w
                        true
                    }.getOrDefault(false)
                    if (!started) {
                        runCatching { pfd?.close() }
                        Native.recordStop()
                        discard()
                    }
                    started
                }
            }
            if (!ok) {
                rolling = false
                failed = true
            } else {
                initialTracks.forEach(::note)
            }
        }
    }

    private fun open(mime: String): ParcelFileDescriptor? {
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
            return context.contentResolver.openFileDescriptor(uri, "rw")
        }
        val shared = ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        val base = if (shared) @Suppress("DEPRECATION") Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC) else null
        val dir = base?.let { File(it, "Rille") }?.takeIf { it.mkdirs() || it.isDirectory } ?: File(context.getExternalFilesDir(null) ?: context.filesDir, "recordings").apply { mkdirs() }
        val f = File(dir, name)
        file = f
        target = null
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE)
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
        val takeName = name.substringBeforeLast('.')
        val takeStarted = startedAt
        val tracklist = notes.toString().trim()
        console.scope.launch {
            val saved = mutex.withLock {
                withContext(Dispatchers.IO) {
                    Native.recordStop()
                    val w = writer
                    writer = null
                    val ok = w?.stop() ?: false
                    val uri = target
                    val f = file
                    if (!ok) {
                        discard()
                        return@withContext false
                    }
                    target = null
                    file = null
                    var size = 0L
                    val stored = runCatching {
                        if (uri != null) {
                            context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
                            context.contentResolver.openFileDescriptor(uri, "r")?.use { size = it.statSize }
                            uri.toString()
                        } else {
                            f ?: return@runCatching null
                            size = f.length()
                            MediaScannerConnection.scanFile(context, arrayOf(f.path), null, null)
                            Uri.fromFile(f).toString()
                        }
                    }.getOrNull() ?: return@withContext false
                    console.db.recordings().add(
                        Recording(uri = stored, name = takeName, startedAt = takeStarted, durationMs = length * 1000L, size = size, tracklist = tracklist),
                    )
                    true
                }
            }
            if (!saved) failed = true
        }
    }

    /** Adds a line to the tracklist of the take in progress. */
    fun note(t: Track) {
        if (!rolling) return
        val line = "${t.title}\t${t.artist}"
        val already = notes.lineSequence().any { it.substringAfter('\t', "") == line }
        if (!already) notes.append((System.currentTimeMillis() - startedAt - if (notes.isEmpty()) 0 else 20_000).coerceAtLeast(0)).append('\t').append(line).append('\n')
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
        val u = r.uri.toUri()
        return if (u.scheme == "file") FileProvider.getUriForFile(context, context.packageName + ".files", File(u.path!!)) else u
    }

    suspend fun delete(r: Recording) = withContext(Dispatchers.IO) {
        val u = r.uri.toUri()
        runCatching { if (u.scheme == "file") File(u.path!!).delete() else context.contentResolver.delete(u, null, null) }
        console.db.recordings().remove(r.id)
    }

    private class WavWriter(private val pfd: ParcelFileDescriptor, private val sr: Int) : Writer {
        private val run = AtomicBoolean(false)
        private val ok = AtomicBoolean(true)
        private var thread: Thread? = null

        override fun start(): Boolean {
            run.set(true)
            thread = Thread(::loop, "rille-rec-wav").also { it.start() }
            return true
        }

        private fun loop() {
            var rng = 0x1234_5678
            fun dither(): Float {
                rng = rng xor (rng shl 13)
                rng = rng xor (rng ushr 17)
                rng = rng xor (rng shl 5)
                val a = (rng and 0xffff) / 65536f
                rng = rng xor (rng shl 13)
                rng = rng xor (rng ushr 17)
                rng = rng xor (rng shl 5)
                val b = (rng and 0xffff) / 65536f
                return (a - b) * (1f / 32768f)
            }

            try {
                FileOutputStream(pfd.fileDescriptor).use { fos ->
                    val channel = fos.channel
                    var dataBytes = 0L
                    writeHeader(channel, sr, 0L)
                    channel.position(44L)
                    val floats = FloatArray(8192)
                    val bytes = ByteArray(floats.size * 2)
                    val bb = ByteBuffer.wrap(bytes)
                    var lastPatch = System.nanoTime()

                    while (true) {
                        val got = Native.recordPull(floats)
                        if (got > 0) {
                            val maxAdd = ((0xffff_ffffL - 36L) - dataBytes).coerceAtLeast(0L)
                            val count = (got.toLong() * 2L).coerceAtMost(maxAdd).toInt() / 2
                            if (count > 0) {
                                for (i in 0 until count) {
                                    val s = (floats[i] + dither()).coerceIn(-1f, 1f)
                                    val v = (s * 32767f).toInt()
                                    bytes[i * 2] = (v and 0xff).toByte()
                                    bytes[i * 2 + 1] = ((v ushr 8) and 0xff).toByte()
                                }
                                bb.clear()
                                bb.limit(count * 2)
                                while (bb.hasRemaining()) channel.write(bb)
                                dataBytes += count * 2L
                            }
                            val now = System.nanoTime()
                            if (now - lastPatch >= 2_000_000_000L) {
                                lastPatch = now
                                writeHeader(channel, sr, dataBytes)
                            }
                        } else if (!run.get()) {
                            break
                        } else {
                            Thread.sleep(10)
                        }
                    }

                    writeHeader(channel, sr, dataBytes)
                    runCatching { fos.fd.sync() }
                }
            } catch (_: Exception) {
                ok.set(false)
            } finally {
                runCatching { pfd.close() }
            }
        }

        private fun writeHeader(channel: java.nio.channels.FileChannel, sr: Int, dataBytes: Long) {
            val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            val data = dataBytes.coerceIn(0L, 0xffff_ffffL - 36L).toInt()
            h.put("RIFF".toByteArray(Charsets.US_ASCII))
            h.putInt(36 + data)
            h.put("WAVE".toByteArray(Charsets.US_ASCII))
            h.put("fmt ".toByteArray(Charsets.US_ASCII))
            h.putInt(16)
            h.putShort(1) // PCM
            h.putShort(2) // stereo
            h.putInt(sr)
            h.putInt(sr * 4)
            h.putShort(4)
            h.putShort(16)
            h.put("data".toByteArray(Charsets.US_ASCII))
            h.putInt(data)
            h.flip()
            channel.write(h, 0L)
        }

        override fun stop(): Boolean {
            run.set(false)
            thread?.let { runCatching { it.join(5000) } }
            return ok.get()
        }
    }

    private class M4aWriter(
        private val pfd: ParcelFileDescriptor,
        private val file: File?,
        private val sr: Int,
    ) : Writer {
        private val run = AtomicBoolean(false)
        private val ok = AtomicBoolean(true)
        private var codec: MediaCodec? = null
        private var muxer: MediaMuxer? = null
        private var thread: Thread? = null

        override fun start(): Boolean {
            return runCatching {
                val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sr, 2).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 256_000)
                }
                val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                c.start()
                val m = if (Build.VERSION.SDK_INT >= 26) {
                    MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                } else {
                    val path = file?.path ?: error("file path required on API < 26")
                    runCatching { pfd.close() }
                    MediaMuxer(path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                }
                codec = c
                muxer = m
                run.set(true)
                thread = Thread(::loop, "rille-rec-m4a").also { it.start() }
                true
            }.getOrElse {
                cleanup()
                false
            }
        }

        private fun loop() {
            val c = codec ?: return
            val m = muxer ?: return
            val info = MediaCodec.BufferInfo()
            val floats = FloatArray(4096)
            val pcm = ByteArray(floats.size * 2)
            var trackIdx = -1
            var muxStarted = false
            var totalFrames = 0L
            var pendingOff = 0
            var pendingLen = 0
            var sentEos = false
            var done = false

            try {
                while (!done) {
                    if (pendingLen == 0 && !sentEos) {
                        val got = Native.recordPull(floats)
                        if (got > 0) {
                            val pairs = got / 2
                            for (i in 0 until pairs * 2) {
                                val v = (floats[i].coerceIn(-1f, 1f) * 32767f).toInt()
                                pcm[i * 2] = (v and 0xff).toByte()
                                pcm[i * 2 + 1] = ((v ushr 8) and 0xff).toByte()
                            }
                            pendingOff = 0
                            pendingLen = pairs * 4
                        } else if (!run.get()) {
                            val idx = c.dequeueInputBuffer(10_000)
                            if (idx >= 0) {
                                c.queueInputBuffer(idx, 0, 0, (totalFrames * 1_000_000L) / sr, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                sentEos = true
                            }
                        } else {
                            Thread.sleep(10)
                        }
                    }

                    if (pendingLen > 0) {
                        val idx = c.dequeueInputBuffer(10_000)
                        if (idx >= 0) {
                            val buf = c.getInputBuffer(idx)
                            if (buf != null) {
                                buf.clear()
                                val take = pendingLen.coerceAtMost(buf.remaining())
                                val aligned = take - (take % 4)
                                if (aligned > 0) {
                                    buf.put(pcm, pendingOff, aligned)
                                    val pts = (totalFrames * 1_000_000L) / sr
                                    c.queueInputBuffer(idx, 0, aligned, pts, 0)
                                    totalFrames += aligned / 4
                                    pendingOff += aligned
                                    pendingLen -= aligned
                                }
                            }
                        }
                    }

                    while (true) {
                        val outIdx = c.dequeueOutputBuffer(info, if (sentEos) 10_000 else 0)
                        when {
                            outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                if (!muxStarted) {
                                    trackIdx = m.addTrack(c.outputFormat)
                                    m.start()
                                    muxStarted = true
                                }
                            }
                            outIdx >= 0 -> {
                                val outBuf = c.getOutputBuffer(outIdx)
                                if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxStarted) {
                                    outBuf.position(info.offset)
                                    outBuf.limit(info.offset + info.size)
                                    m.writeSampleData(trackIdx, outBuf, info)
                                }
                                c.releaseOutputBuffer(outIdx, false)
                                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                    done = true
                                    break
                                }
                            }
                        }
                    }
                }
                if (muxStarted) runCatching { m.stop() }
                else ok.set(false)
            } catch (_: Exception) {
                ok.set(false)
            } finally {
                cleanup()
            }
        }

        private fun cleanup() {
            codec?.let { c ->
                runCatching { c.stop() }
                runCatching { c.release() }
            }
            codec = null
            muxer?.let { m -> runCatching { m.release() } }
            muxer = null
            runCatching { pfd.close() }
        }

        override fun stop(): Boolean {
            run.set(false)
            thread?.let { runCatching { it.join(8000) } }
            return ok.get()
        }
    }
}
