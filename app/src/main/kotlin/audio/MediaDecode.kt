package app.rille.dj.audio

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.annotation.Keep
import app.rille.dj.data.Opened
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Random-access byte source passed to Rust's safe `JniSource` (Symphonia).
 * Borrows [pfd] for the lifetime of the load/analysis call.
 */
@Keep
class ByteSource(
    private val pfd: ParcelFileDescriptor,
    private val offset: Long,
    private val length: Long,
) : Closeable {
    private val dup = pfd.dup()
    private val stream = FileInputStream(dup.fileDescriptor)
    private val channel: FileChannel = stream.channel

    @Keep
    fun length(): Long = length

    @Keep
    fun read(buf: ByteArray, pos: Long, len: Int): Int {
        if (len <= 0 || pos < 0) return 0
        val remaining = if (length > 0) (length - pos).coerceAtLeast(0) else len.toLong()
        val want = len.toLong().coerceAtMost(remaining).toInt()
        if (want <= 0) return 0
        val dst = ByteBuffer.wrap(buf, 0, want)
        val n = channel.read(dst, offset + pos)
        return if (n < 0) 0 else n
    }

    override fun close() {
        runCatching { stream.close() }
        runCatching { dup.close() }
    }
}

/**
 * Platform decoder fallback using `MediaExtractor` + `MediaCodec` (AAC/M4A, OGG/Vorbis, Opus, etc.)
 * streaming decoded interleaved `f32` PCM into the safe Rust engine.
 */
object PlatformDecoder {
    private const val TIMEOUT_US = 10_000L

    fun decode(
        pfd: ParcelFileDescriptor,
        offset: Long,
        length: Long,
        startStream: (sampleRate: Int, channels: Int, estimatedFrames: Long) -> Long,
        finishStream: (handle: Long) -> Unit,
    ): Boolean {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var handle = 0L
        var finished = false
        try {
            extractor.setDataSource(pfd.fileDescriptor, offset, length)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = f
                    break
                }
            }
            if (trackIndex < 0 || format == null) return false
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return false
            extractor.selectTrack(trackIndex)

            var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44_100
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            var pcmEncoding = readEncoding(format)
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            val estimatedFrames = if (durationUs > 0 && sampleRate > 0) durationUs * sampleRate / 1_000_000L else 0L

            val dec = MediaCodec.createDecoderByType(mime)
            codec = dec
            dec.configure(format, null, null, 0)
            dec.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var idleAfterEos = 0
            var floatBuf = FloatArray(0)
            var byteBuf = ByteArray(0)
            var keepGoing = true

            while (!outputDone && keepGoing) {
                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = dec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val size = extractor.readSampleData(inBuf, 0)
                            if (size < 0) {
                                dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                dec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = dec.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (inputDone && ++idleAfterEos > 200) outputDone = true
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        idleAfterEos = 0
                        val outFmt = dec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        pcmEncoding = readEncoding(outFmt)
                    }
                    outIdx >= 0 -> {
                        idleAfterEos = 0
                        if (info.size > 0) {
                            if (handle == 0L) {
                                handle = startStream(sampleRate, channels.coerceAtLeast(1), estimatedFrames)
                                if (handle == 0L) {
                                    dec.releaseOutputBuffer(outIdx, false)
                                    return false
                                }
                            }
                            val outBuf = dec.getOutputBuffer(outIdx)
                            if (outBuf != null) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val ch = channels.coerceAtLeast(1)
                                if (byteBuf.size < info.size) byteBuf = ByteArray(info.size)
                                outBuf.get(byteBuf, 0, info.size)
                                val sampleCount = bytesToSamples(byteBuf, info.size, pcmEncoding)
                                if (sampleCount > 0) {
                                    if (floatBuf.size < sampleCount) floatBuf = FloatArray(sampleCount)
                                    decodeToFloat(byteBuf, info.size, pcmEncoding, floatBuf, sampleCount)
                                    val frames = sampleCount / ch
                                    if (frames > 0) {
                                        keepGoing = Native.streamFeed(handle, floatBuf, frames)
                                    }
                                }
                            }
                        }
                        dec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            if (handle == 0L) return false
            finished = true
            finishStream(handle)
            return true
        } catch (_: Exception) {
            return false
        } finally {
            if (handle != 0L && !finished) {
                Native.streamCancel(handle)
            }
            codec?.let { c ->
                runCatching { c.stop() }
                runCatching { c.release() }
            }
            runCatching { extractor.release() }
        }
    }

    private fun readEncoding(format: MediaFormat): Int =
        if (Build.VERSION.SDK_INT >= 24 && format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        } else {
            AudioFormat.ENCODING_PCM_16BIT
        }

    private fun bytesToSamples(bytes: ByteArray, size: Int, encoding: Int): Int = when (encoding) {
        AudioFormat.ENCODING_PCM_FLOAT -> size / 4
        AudioFormat.ENCODING_PCM_8BIT -> size
        21 /* ENCODING_PCM_24BIT_PACKED */ -> size / 3
        22 /* ENCODING_PCM_32BIT */ -> size / 4
        else -> size / 2
    }.coerceAtMost(bytes.size)

    private fun decodeToFloat(src: ByteArray, size: Int, encoding: Int, out: FloatArray, count: Int) {
        when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val fb = ByteBuffer.wrap(src, 0, size).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                fb.get(out, 0, count)
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                for (i in 0 until count) {
                    out[i] = ((src[i].toInt() and 0xff) - 128) / 128f
                }
            }
            21 /* ENCODING_PCM_24BIT_PACKED */ -> {
                for (i in 0 until count) {
                    val o = i * 3
                    val v = (src[o].toInt() and 0xff) or
                        ((src[o + 1].toInt() and 0xff) shl 8) or
                        (src[o + 2].toInt() shl 16)
                    out[i] = v / 8_388_608f
                }
            }
            22 /* ENCODING_PCM_32BIT */ -> {
                for (i in 0 until count) {
                    val o = i * 4
                    val v = (src[o].toInt() and 0xff) or
                        ((src[o + 1].toInt() and 0xff) shl 8) or
                        ((src[o + 2].toInt() and 0xff) shl 16) or
                        (src[o + 3].toInt() shl 24)
                    out[i] = (v / 2_147_483_648.0).toFloat()
                }
            }
            else -> {
                for (i in 0 until count) {
                    val o = i * 2
                    val v = (src[o].toInt() and 0xff) or (src[o + 1].toInt() shl 8)
                    out[i] = v.toShort() / 32_768f
                }
            }
        }
    }
}

/**
 * Coordinates Symphonia (in safe Rust) and the Kotlin `MediaCodec` fallback.
 * Always takes ownership of [Opened] and closes its descriptor cleanly.
 */
object AudioLoader {
    fun load(
        deck: Int,
        ticket: Int,
        opened: Opened,
        startSeconds: Double,
        known: Long,
        bpmLow: Float,
        bpmHigh: Float,
        ramBudget: Long,
        error: Array<String?>,
    ): Long {
        ParcelFileDescriptor.adoptFd(opened.fd).use { pfd ->
            val h = ByteSource(pfd, opened.offset, opened.length).use { src ->
                Native.load(deck, ticket, src, startSeconds, known, bpmLow, bpmHigh, ramBudget, error)
            }
            if (h != -1L) return h
            var result = 0L
            PlatformDecoder.decode(
                pfd = pfd,
                offset = opened.offset,
                length = opened.length,
                startStream = { sr, ch, est ->
                    Native.streamLoadStart(deck, ticket, sr, ch, est, startSeconds, known, bpmLow, bpmHigh, ramBudget)
                },
                finishStream = { handle ->
                    result = Native.streamLoadFinish(handle, error)
                },
            )
            return result
        }
    }

    fun analyse(opened: Opened, bpmLow: Float, bpmHigh: Float): Long {
        ParcelFileDescriptor.adoptFd(opened.fd).use { pfd ->
            val h = ByteSource(pfd, opened.offset, opened.length).use { src ->
                Native.analyse(src, bpmLow, bpmHigh)
            }
            if (h != -1L) return h
            var result = 0L
            PlatformDecoder.decode(
                pfd = pfd,
                offset = opened.offset,
                length = opened.length,
                startStream = { sr, ch, est -> Native.streamAnalyseStart(bpmLow, bpmHigh, sr, ch, est) },
                finishStream = { handle -> result = Native.streamAnalyseFinish(handle) },
            )
            return result
        }
    }

    fun loadPad(slot: Int, opened: Opened): Boolean {
        ParcelFileDescriptor.adoptFd(opened.fd).use { pfd ->
            val r = ByteSource(pfd, opened.offset, opened.length).use { src ->
                Native.loadPad(slot, src)
            }
            if (r != -1) return r == 1
            var ok = false
            PlatformDecoder.decode(
                pfd = pfd,
                offset = opened.offset,
                length = opened.length,
                startStream = { sr, ch, est -> Native.streamPadStart(slot, sr, ch, est) },
                finishStream = { handle -> ok = Native.streamPadFinish(handle) },
            )
            return ok
        }
    }
}
