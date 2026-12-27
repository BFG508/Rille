package app.rille.dj.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Kotlin-owned Android audio I/O (`AudioTrack` output + `AudioRecord` mic input),
 * feeding the 100% safe Rust audio engine over JNI. Supports API 21 through API 36.
 */
class AudioStream(private val audio: AudioManager) {
    private val lock = Any()
    private val wanted = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private val micWanted = AtomicBoolean(false)
    private val micRunning = AtomicBoolean(false)

    @Volatile private var track: AudioTrack? = null
    private var outputThread: Thread? = null
    private var micThread: Thread? = null
    @Volatile private var micRecord: AudioRecord? = null

    private val activeRate = AtomicInteger(48_000)
    private val activeChannels = AtomicInteger(2)
    private val activeBufferFrames = AtomicInteger(0)
    private val activeBurstFrames = AtomicInteger(256)
    private val activeXruns = AtomicInteger(0)
    private val activeLatencyUs = AtomicLong(20_000)
    private val lowLatencyFlag = AtomicBoolean(false)

    private var lastDeviceId = 0
    private var lastChannels = 2
    private var lastBursts = 2

    fun start(deviceId: Int, channels: Int, bursts: Int, preferredDevice: AudioDeviceInfo?): Boolean {
        synchronized(lock) {
            stopLocked()
            lastDeviceId = deviceId
            lastChannels = channels
            lastBursts = bursts
            wanted.set(true)

            val nativeRate = audio.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()?.takeIf { it in 8_000..192_000 } ?: 48_000
            val nativeBurst = audio.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull()?.takeIf { it in 32..4096 } ?: 256
            val ch = if (channels >= 4) 4 else 2

            val opened = (openTrack(nativeRate, ch, nativeBurst, bursts, preferredDevice)
                ?: if (ch == 4) openTrack(nativeRate, 2, nativeBurst, bursts, preferredDevice) else null)
                ?: return false

            track = opened.track
            val sr = opened.sampleRate
            val actualCh = opened.channels
            val burst = nativeBurst.coerceIn(64, 1024)
            activeRate.set(sr)
            activeChannels.set(actualCh)
            activeBufferFrames.set(opened.bufferFrames)
            activeBurstFrames.set(burst)
            activeXruns.set(0)
            activeLatencyUs.set((opened.bufferFrames * 1_000_000L) / sr.coerceAtLeast(1))
            lowLatencyFlag.set(opened.lowLatency)

            Native.setSampleRate(sr)
            Native.setOutputLatencyNs(activeLatencyUs.get() * 1000L)

            val runFlag = AtomicBoolean(true)
            running.set(true)
            val t = Thread({
                runOutputLoop(opened.track, sr, actualCh, burst, opened.isFloat, runFlag)
            }, "rille-audio-out")
            outputThread = t
            t.start()
            return true
        }
    }

    fun stop() {
        synchronized(lock) {
            wanted.set(false)
            stopLocked()
        }
    }

    private fun stopLocked() {
        running.set(false)
        val t = outputThread
        outputThread = null
        val tr = track
        track = null
        if (tr != null) {
            runCatching { tr.pause() }
            runCatching { tr.flush() }
            runCatching { tr.stop() }
        }
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(400) }
        }
        if (tr != null) {
            runCatching { tr.release() }
        }
    }

    fun watch(preferredDevice: AudioDeviceInfo?) {
        if (!wanted.get()) return
        val dead = synchronized(lock) { !running.get() || track?.playState != AudioTrack.PLAYSTATE_PLAYING }
        if (dead) {
            start(lastDeviceId, lastChannels, lastBursts, preferredDevice)
        }
    }

    fun outputInfo(out: IntArray) {
        if (out.size < 8) return
        out[0] = if (running.get()) 1 else 0
        out[1] = activeRate.get()
        out[2] = activeChannels.get()
        out[3] = activeBufferFrames.get()
        out[4] = activeBurstFrames.get()
        out[5] = activeXruns.get()
        out[6] = activeLatencyUs.get().toInt()
        out[7] = if (lowLatencyFlag.get()) 1 else 0
    }

    private class OpenedTrack(
        val track: AudioTrack,
        val sampleRate: Int,
        val channels: Int,
        val bufferFrames: Int,
        val isFloat: Boolean,
        val lowLatency: Boolean,
    )

    private fun openTrack(
        rate: Int,
        channels: Int,
        burst: Int,
        bursts: Int,
        preferredDevice: AudioDeviceInfo?,
    ): OpenedTrack? {
        val channelMask = if (channels == 4) AudioFormat.CHANNEL_OUT_QUAD else AudioFormat.CHANNEL_OUT_STEREO
        val attempts = listOf(AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT)
        for (encoding in attempts) {
            val bytesPerSample = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
            val minBytes = AudioTrack.getMinBufferSize(rate, channelMask, encoding)
            if (minBytes <= 0) continue
            val frameSize = channels * bytesPerSample
            val minFrames = (minBytes + frameSize - 1) / frameSize
            val wantFrames = (burst * bursts.coerceIn(2, 12)).coerceAtLeast(minFrames)
            val bufferBytes = wantFrames * frameSize
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val fmt = AudioFormat.Builder()
                .setSampleRate(rate)
                .setChannelMask(channelMask)
                .setEncoding(encoding)
                .build()
            var isLowLatency = false
            val tr = runCatching {
                if (Build.VERSION.SDK_INT >= 26) {
                    isLowLatency = true
                    AudioTrack.Builder()
                        .setAudioAttributes(attrs)
                        .setAudioFormat(fmt)
                        .setBufferSizeInBytes(bufferBytes)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                        .build()
                } else {
                    AudioTrack(attrs, fmt, bufferBytes, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE)
                }
            }.getOrNull() ?: continue
            if (tr.state != AudioTrack.STATE_INITIALIZED) {
                runCatching { tr.release() }
                continue
            }
            if (Build.VERSION.SDK_INT >= 23 && preferredDevice != null) {
                runCatching { tr.setPreferredDevice(preferredDevice) }
            }
            val actualFrames = if (Build.VERSION.SDK_INT >= 23) tr.bufferSizeInFrames else wantFrames
            val lowLat = isLowLatency && Build.VERSION.SDK_INT >= 26 && tr.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
            return OpenedTrack(
                track = tr,
                sampleRate = rate,
                channels = channels,
                bufferFrames = actualFrames.coerceAtLeast(burst),
                isFloat = encoding == AudioFormat.ENCODING_PCM_FLOAT,
                lowLatency = lowLat,
            )
        }
        return null
    }

    private fun runOutputLoop(
        tr: AudioTrack,
        sr: Int,
        channels: Int,
        burst: Int,
        isFloat: Boolean,
        @Suppress("UNUSED_PARAMETER") flag: AtomicBoolean,
    ) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val floats = FloatArray(burst * channels)
        val shorts = if (isFloat) null else ShortArray(burst * channels)
        val ts = AudioTimestamp()
        var writtenFrames = 0L
        var lastUnderruns = if (Build.VERSION.SDK_INT >= 24) runCatching { tr.underrunCount }.getOrDefault(0) else 0
        var lastTsCheck = 0L
        var currentBuf = activeBufferFrames.get()
        val maxBuf = burst * 12

        runCatching { tr.play() }.onFailure {
            running.set(false)
            return
        }

        while (running.get()) {
            Native.render(floats, burst, channels)
            val wrote = if (isFloat) {
                tr.write(floats, 0, floats.size, AudioTrack.WRITE_BLOCKING)
            } else {
                val pcm = shorts!!
                for (i in floats.indices) {
                    val s = floats[i]
                    val clamped = if (s.isFinite()) s.coerceIn(-1f, 1f) else 0f
                    pcm[i] = (clamped * 32767f).toInt().toShort()
                }
                tr.write(pcm, 0, pcm.size)
            }
            if (wrote < 0) {
                running.set(false)
                break
            }
            writtenFrames += wrote / channels

            if (Build.VERSION.SDK_INT >= 24) {
                val u = runCatching { tr.underrunCount }.getOrDefault(lastUnderruns)
                if (u > lastUnderruns) {
                    activeXruns.addAndGet(u - lastUnderruns)
                    lastUnderruns = u
                    if (currentBuf < maxBuf) {
                        val cap = runCatching { tr.bufferCapacityInFrames }.getOrDefault(maxBuf).coerceAtMost(maxBuf)
                        val next = (currentBuf + burst).coerceAtMost(cap)
                        if (next > currentBuf) {
                            val res = runCatching { tr.setBufferSizeInFrames(next) }.getOrDefault(currentBuf)
                            if (res > 0) {
                                currentBuf = res
                                activeBufferFrames.set(res)
                            }
                        }
                    }
                }
            }

            val now = System.nanoTime()
            if (now - lastTsCheck >= 50_000_000L) {
                lastTsCheck = now
                val latNs = if (runCatching { tr.getTimestamp(ts) }.getOrDefault(false)) {
                    val frameDelta = (writtenFrames - ts.framePosition).coerceAtLeast(0)
                    val timeDelta = (now - ts.nanoTime).coerceAtLeast(0)
                    ((frameDelta * 1_000_000_000L) / sr.coerceAtLeast(1) + timeDelta).coerceIn(0L, 500_000_000L)
                } else {
                    (currentBuf * 1_000_000_000L) / sr.coerceAtLeast(1)
                }
                activeLatencyUs.set(latNs / 1000L)
                Native.setOutputLatencyNs(latNs)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun startMic(): Boolean {
        synchronized(lock) {
            stopMicLocked()
            micWanted.set(true)
            val sr = activeRate.get().takeIf { it in 8_000..192_000 } ?: 48_000
            val sources = buildList {
                if (Build.VERSION.SDK_INT >= 24) add(MediaRecorder.AudioSource.UNPROCESSED)
                add(MediaRecorder.AudioSource.MIC)
            }
            val encodings = buildList {
                if (Build.VERSION.SDK_INT >= 23) add(AudioFormat.ENCODING_PCM_FLOAT)
                add(AudioFormat.ENCODING_PCM_16BIT)
            }
            var rec: AudioRecord? = null
            var chosenEnc = AudioFormat.ENCODING_PCM_16BIT
            var bufBytes = 0
            for (src in sources) {
                for (enc in encodings) {
                    val min = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, enc)
                    if (min <= 0) continue
                    val size = min.coerceAtLeast(if (enc == AudioFormat.ENCODING_PCM_FLOAT) 4096 else 2048)
                    val candidate = runCatching {
                        AudioRecord(src, sr, AudioFormat.CHANNEL_IN_MONO, enc, size)
                    }.getOrNull() ?: continue
                    if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                        rec = candidate
                        chosenEnc = enc
                        bufBytes = size
                        break
                    }
                    runCatching { candidate.release() }
                }
                if (rec != null) break
            }
            val opened = rec ?: run {
                micWanted.set(false)
                return false
            }
            micRecord = opened
            micRunning.set(true)
            Native.setMicOn(true)
            val isFloat = chosenEnc == AudioFormat.ENCODING_PCM_FLOAT
            val frames = (bufBytes / if (isFloat) 4 else 2).coerceIn(128, 2048)
            val t = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val fBuf = FloatArray(frames)
                val sBuf = if (isFloat) null else ShortArray(frames)
                runCatching { opened.startRecording() }.onFailure {
                    micRunning.set(false)
                    Native.setMicOn(false)
                    return@Thread
                }
                while (micRunning.get()) {
                    val n = if (isFloat && Build.VERSION.SDK_INT >= 23) {
                        opened.read(fBuf, 0, fBuf.size, AudioRecord.READ_BLOCKING)
                    } else {
                        val s = sBuf!!
                        val got = opened.read(s, 0, s.size)
                        if (got > 0) {
                            for (i in 0 until got) fBuf[i] = s[i] / 32768f
                        }
                        got
                    }
                    if (n > 0) {
                        Native.pushMic(fBuf, n)
                    } else if (n < 0) {
                        break
                    }
                }
            }, "rille-mic-in")
            micThread = t
            t.start()
            return true
        }
    }

    fun stopMic() {
        synchronized(lock) {
            micWanted.set(false)
            stopMicLocked()
        }
    }

    private fun stopMicLocked() {
        micRunning.set(false)
        Native.setMicOn(false)
        val t = micThread
        micThread = null
        val r = micRecord
        micRecord = null
        if (r != null) {
            runCatching { r.stop() }
        }
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(300) }
        }
        if (r != null) {
            runCatching { r.release() }
        }
    }
}
