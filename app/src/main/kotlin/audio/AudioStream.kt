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
import androidx.annotation.RequiresApi
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Kotlin-owned Android audio I/O (`AudioTrack` output + optional dual-device cue `AudioTrack`
 * + `AudioRecord` mic input), feeding the safe Rust audio engine over JNI. Supports API 21–36.
 */
class AudioStream(private val audio: AudioManager) {
    private val lock = Any()
    private val wanted = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private val dualActive = AtomicBoolean(false)
    private val micWanted = AtomicBoolean(false)
    private val micRunning = AtomicBoolean(false)

    @Volatile private var track: AudioTrack? = null
    @Volatile private var cueTrack: AudioTrack? = null
    private var outputThread: Thread? = null
    private var cueThread: Thread? = null
    private var cueRing: CueRing? = null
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
    private var lastCueDeviceId = 0
    private var lastChannels = 2
    private var lastBursts = 2
    private var failedDualPair: Pair<Int, Int>? = null

    /**
     * Starts audio output. When [cueDevice] is provided on API 23+, tries opening a second
     * stereo `AudioTrack` routed to [cueDevice]. If the device refuses or collapses routing
     * onto the same output, stops the cue track cleanly and invokes [onDualFallback] without forcing.
     * Returns whether the primary output started.
     */
    fun start(
        deviceId: Int,
        channels: Int,
        bursts: Int,
        preferredDevice: Any?,
        cueDevice: Any? = null,
        onDualFallback: (() -> Unit)? = null,
    ): Boolean {
        synchronized(lock) {
            stopLocked()
            val prefId = if (Build.VERSION.SDK_INT >= 23) Api23.deviceId(preferredDevice) else 0
            val cueId = if (Build.VERSION.SDK_INT >= 23) Api23.deviceId(cueDevice) else 0
            lastDeviceId = deviceId
            lastCueDeviceId = cueId
            lastChannels = channels
            lastBursts = bursts
            wanted.set(true)

            val nativeRate = audio.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()?.takeIf { it in 8_000..192_000 } ?: 48_000
            val nativeBurst = audio.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull()?.takeIf { it in 32..4096 } ?: 256

            val wantDual = Build.VERSION.SDK_INT >= 23 &&
                cueId != 0 &&
                (prefId == 0 || cueId != prefId) &&
                failedDualPair != (deviceId to cueId)

            val ch = if (wantDual) 2 else if (channels >= 4) 4 else 2

            val opened = (openTrack(nativeRate, ch, nativeBurst, bursts, preferredDevice, lowLatency = true)
                ?: if (ch == 4) openTrack(nativeRate, 2, nativeBurst, bursts, preferredDevice, lowLatency = true) else null)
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

            var openedCue: OpenedTrack? = null
            var ring: CueRing? = null
            if (wantDual) {
                // Keep the cue track out of the fast-mixer slot so master stays low-latency.
                val candidate = openTrack(sr, 2, burst, bursts.coerceAtLeast(4), cueDevice, lowLatency = false, requirePreferred = true)
                if (candidate != null) {
                    openedCue = candidate
                    ring = CueRing(16, burst * 2)
                    cueTrack = candidate.track
                    cueRing = ring
                    dualActive.set(true)
                } else {
                    failedDualPair = deviceId to lastCueDeviceId
                    dualActive.set(false)
                    onDualFallback?.invoke()
                }
            } else {
                dualActive.set(false)
                if (lastCueDeviceId != 0 && failedDualPair == (deviceId to lastCueDeviceId)) {
                    onDualFallback?.invoke()
                }
            }

            running.set(true)
            val fallbackHandler: () -> Unit = {
                if (dualActive.compareAndSet(true, false)) {
                    failedDualPair = lastDeviceId to lastCueDeviceId
                    cueRing?.wakeAll()
                    onDualFallback?.invoke()
                }
            }

            if (openedCue != null && ring != null) {
                val cThread = Thread({
                    runCueLoop(openedCue.track, openedCue.isFloat, ring, fallbackHandler)
                }, "rille-audio-cue")
                cueThread = cThread
                cThread.start()
            }

            val t = Thread({
                runOutputLoop(opened.track, openedCue?.track, sr, actualCh, burst, opened.isFloat, ring, fallbackHandler)
            }, "rille-audio-out")
            outputThread = t
            t.start()
            return true
        }
    }

    fun isDualActive(): Boolean = dualActive.get()

    fun stop() {
        synchronized(lock) {
            wanted.set(false)
            stopLocked()
        }
    }

    private fun stopLocked() {
        running.set(false)
        dualActive.set(false)
        val ring = cueRing
        cueRing = null
        ring?.wakeAll()

        val t = outputThread
        outputThread = null
        val ct = cueThread
        cueThread = null

        val tr = track
        track = null
        val ctr = cueTrack
        cueTrack = null

        if (tr != null) {
            runCatching { tr.pause() }
            runCatching { tr.flush() }
            runCatching { tr.stop() }
        }
        if (ctr != null) {
            runCatching { ctr.pause() }
            runCatching { ctr.flush() }
            runCatching { ctr.stop() }
        }
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(400) }
        }
        if (ct != null && ct !== Thread.currentThread()) {
            runCatching { ct.join(400) }
        }
        if (tr != null) {
            runCatching { tr.release() }
        }
        if (ctr != null) {
            runCatching { ctr.release() }
        }
    }

    fun watch(
        preferredDevice: Any?,
        cueDevice: Any? = null,
        onDualFallback: (() -> Unit)? = null,
    ) {
        if (!wanted.get()) return
        val dead = synchronized(lock) { !running.get() || track?.playState != AudioTrack.PLAYSTATE_PLAYING }
        if (dead) {
            val useCue = if (Build.VERSION.SDK_INT >= 23) {
                val cid = Api23.deviceId(cueDevice)
                if (cid != 0 && failedDualPair != (lastDeviceId to cid)) cueDevice else null
            } else null
            start(lastDeviceId, lastChannels, lastBursts, preferredDevice, useCue, onDualFallback)
        }
    }

    fun resetDualFallback() {
        synchronized(lock) {
            failedDualPair = null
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
        out[7] = (if (lowLatencyFlag.get()) 1 else 0) or (if (dualActive.get()) 4 else 0)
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
        preferredDevice: Any?,
        lowLatency: Boolean,
        requirePreferred: Boolean = false,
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
            var requestedLowLatency = false
            val tr = runCatching {
                if (Build.VERSION.SDK_INT >= 26) {
                    requestedLowLatency = lowLatency
                    AudioTrack.Builder()
                        .setAudioAttributes(attrs)
                        .setAudioFormat(fmt)
                        .setBufferSizeInBytes(bufferBytes)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(
                            if (lowLatency) AudioTrack.PERFORMANCE_MODE_LOW_LATENCY else AudioTrack.PERFORMANCE_MODE_NONE,
                        )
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
                val routed = Api23.setPreferred(tr, preferredDevice)
                if (requirePreferred && !routed) {
                    runCatching { tr.release() }
                    return null
                }
            } else if (requirePreferred) {
                runCatching { tr.release() }
                return null
            }
            val actualFrames = if (Build.VERSION.SDK_INT >= 23) tr.bufferSizeInFrames else wantFrames
            val lowLat = requestedLowLatency && Build.VERSION.SDK_INT >= 26 && tr.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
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
        cueTr: AudioTrack?,
        sr: Int,
        channels: Int,
        burst: Int,
        isFloat: Boolean,
        ring: CueRing?,
        onDualFallback: () -> Unit,
    ) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val floats = FloatArray(burst * channels)
        val quad = if (ring != null) FloatArray(burst * 4) else null
        val cueBuf = if (ring != null) FloatArray(burst * 2) else null
        val shorts = if (isFloat) null else ShortArray(burst * channels)
        val ts = AudioTimestamp()
        var writtenFrames = 0L
        var lastUnderruns = if (Build.VERSION.SDK_INT >= 24) runCatching { tr.underrunCount }.getOrDefault(0) else 0
        var lastTsCheck = 0L
        val startNs = System.nanoTime()
        var lastRouteCheck = startNs
        var currentBuf = activeBufferFrames.get()
        val maxBuf = burst * 12

        runCatching { tr.play() }.onFailure {
            running.set(false)
            onDualFallback()
            return
        }

        while (running.get()) {
            val useDual = ring != null && quad != null && cueBuf != null && dualActive.get()
            if (useDual) {
                Native.render(quad, burst, 4)
                for (i in 0 until burst) {
                    val q = i * 4
                    val s = i * 2
                    floats[s] = quad[q]
                    floats[s + 1] = quad[q + 1]
                    cueBuf[s] = quad[q + 2]
                    cueBuf[s + 1] = quad[q + 3]
                }
                ring.offer(cueBuf)
            } else {
                Native.render(floats, burst, channels)
            }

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
            if (useDual && cueTr != null && Build.VERSION.SDK_INT >= 24) {
                val minWait = if (lastRouteCheck == startNs) 350_000_000L else 1_000_000_000L
                if (now - lastRouteCheck >= minWait) {
                    lastRouteCheck = now
                    val mId = runCatching { tr.routedDevice?.id }.getOrNull()
                    val cId = runCatching { cueTr.routedDevice?.id }.getOrNull()
                    val cueAlive = runCatching { cueTr.playState == AudioTrack.PLAYSTATE_PLAYING }.getOrDefault(false)
                    if (!cueAlive || (mId != null && cId != null && mId == cId)) {
                        onDualFallback()
                    }
                }
            }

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

    private fun runCueLoop(
        tr: AudioTrack,
        isFloat: Boolean,
        ring: CueRing,
        onDualFallback: () -> Unit,
    ) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val floats = FloatArray(ring.chunkSize)
        val shorts = if (isFloat) null else ShortArray(ring.chunkSize)
        runCatching { tr.play() }.onFailure {
            onDualFallback()
            return
        }
        try {
            while (running.get() && dualActive.get()) {
                if (!ring.poll(floats, running, dualActive)) continue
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
                    onDualFallback()
                    break
                }
            }
        } finally {
            runCatching { tr.pause() }
            runCatching { tr.flush() }
            runCatching { tr.stop() }
        }
    }

    /** Bounded non-blocking chunk ring so cue DAC clock drift never stalls the master thread. */
    internal class CueRing(capacity: Int, val chunkSize: Int) {
        private val lock = ReentrantLock()
        private val notEmpty = lock.newCondition()
        private val slots = Array(capacity) { FloatArray(chunkSize) }
        private var head = 0
        private var tail = 0
        private var count = 0

        fun offer(src: FloatArray) {
            lock.withLock {
                if (count == slots.size) {
                    head = (head + 1) % slots.size
                    count--
                }
                System.arraycopy(src, 0, slots[tail], 0, chunkSize)
                tail = (tail + 1) % slots.size
                count++
                notEmpty.signal()
            }
        }

        fun poll(dst: FloatArray, running: AtomicBoolean, active: AtomicBoolean): Boolean {
            lock.withLock {
                while (count == 0) {
                    if (!running.get() || !active.get()) return false
                    try {
                        notEmpty.await(20L, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        return false
                    }
                }
                System.arraycopy(slots[head], 0, dst, 0, chunkSize)
                head = (head + 1) % slots.size
                count--
                return true
            }
        }

        fun wakeAll() {
            lock.withLock {
                notEmpty.signalAll()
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

    /** Isolates `AudioDeviceInfo` so Android 5.0/5.1 (API 21–22) never resolves the class. */
    @RequiresApi(23)
    private object Api23 {
        fun deviceId(device: Any?): Int = (device as? AudioDeviceInfo)?.id ?: 0

        fun setPreferred(track: AudioTrack, device: Any?): Boolean {
            val info = device as? AudioDeviceInfo ?: return false
            return runCatching { track.setPreferredDevice(info) }.getOrDefault(false)
        }
    }
}
