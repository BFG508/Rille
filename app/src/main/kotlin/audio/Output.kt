package app.rille.dj.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.rille.dj.data.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The stream to the speakers: which device(s), how many channels, how big a buffer. */
class Output(context: Context, private val settings: Settings, private val scope: CoroutineScope) {
    enum class DualStatus { Off, Active, Fallback }

    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val stream = AudioStream(audio)
    private val info = IntArray(8)

    var micOn by mutableStateOf(false)
        private set
    /** 0 follows the system. Not stored: ids change every time something is plugged in. */
    var device by mutableIntStateOf(0)
        private set
    /** Secondary device used for headphone cue in dual-device mode (API 23+). */
    var cueDevice by mutableIntStateOf(0)
        private set
    var dualStatus by mutableStateOf(DualStatus.Off)
        private set
    /** Bumped whenever audio outputs are plugged in or removed. */
    var devicesTick by mutableIntStateOf(0)
        private set
    /** Streams open and close in the order they were asked for, away from the main thread. */
    private val queue = Dispatchers.IO.limitedParallelism(1)
    private var wanted = false

    init {
        if (Build.VERSION.SDK_INT >= 23) {
            audio.registerAudioDeviceCallback(object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    if (dualStatus == DualStatus.Fallback) {
                        stream.resetDualFallback()
                        dualStatus = DualStatus.Off
                    }
                    devicesTick++
                }
                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    var changed = false
                    if (device != 0 && removedDevices?.any { it.id == device } == true) {
                        device = 0
                        changed = true
                    }
                    if (cueDevice != 0 && removedDevices?.any { it.id == cueDevice } == true) {
                        cueDevice = 0
                        changed = true
                    }
                    devicesTick++
                    if (settings.phonesMode == 4 && !canDualRoute()) {
                        dualStatus = DualStatus.Off
                        Native.mixParam(MixParam.PHONES_MODE, 0f)
                        if (wanted) start()
                    } else if (changed && wanted) {
                        start()
                    }
                }
            }, Handler(Looper.getMainLooper()))
        }
    }

    fun nativeFormat(): Pair<Int, Int> =
        (audio.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 0) to (audio.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 0)

    fun ensure() {
        if (!wanted) start()
    }

    private fun pickCueDevice(all: List<AudioDeviceInfo>, master: AudioDeviceInfo?): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT < 23) return null
        val candidates = all.filter { master == null || it.id != master.id }
        candidates.firstOrNull { it.id == cueDevice }?.let { return it }
        return candidates.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_LINE_ANALOG
        } ?: candidates.firstOrNull()
    }

    private fun onDualFallback() {
        // Switch engine back to normal single-bus output immediately without interrupting playback.
        Native.mixParam(MixParam.PHONES_MODE, 0f)
        scope.launch(Dispatchers.Main.immediate) {
            dualStatus = DualStatus.Fallback
        }
    }

    fun start() {
        val mode = settings.phonesMode
        val targetId = device
        val bursts = settings.bursts
        wanted = true
        scope.launch(queue) {
            if (mode == 4 && Build.VERSION.SDK_INT >= 23) {
                val (preferred, cue, cueId) = Api23.resolveDual(this@Output, targetId, cueDevice)
                if (cue != null) {
                    withContext(Dispatchers.Main.immediate) { cueDevice = cueId }
                    Native.mixParam(MixParam.PHONES_MODE, 4f)
                    val ok = stream.start(targetId, 2, bursts, preferred, cue, ::onDualFallback)
                    withContext(Dispatchers.Main.immediate) {
                        if (!ok) {
                            wanted = false
                            dualStatus = DualStatus.Off
                        } else if (stream.isDualActive()) {
                            dualStatus = DualStatus.Active
                        } else {
                            Native.mixParam(MixParam.PHONES_MODE, 0f)
                            dualStatus = DualStatus.Fallback
                        }
                    }
                    return@launch
                } else {
                    Native.mixParam(MixParam.PHONES_MODE, 0f)
                    withContext(Dispatchers.Main.immediate) { dualStatus = DualStatus.Off }
                }
            } else {
                Native.mixParam(MixParam.PHONES_MODE, mode.toFloat())
                withContext(Dispatchers.Main.immediate) { dualStatus = DualStatus.Off }
            }
            val preferred: Any? = if (Build.VERSION.SDK_INT >= 23 && targetId != 0) Api23.find(this@Output, targetId) else null
            val channels = if (mode == 3) 4 else 2
            val ok = stream.start(targetId, channels, bursts, preferred)
            if (!ok) withContext(Dispatchers.Main.immediate) { wanted = false }
        }
    }

    fun stop() {
        wanted = false
        scope.launch(queue) { stream.stop() }
    }

    /** Frees what the audio thread is done with and brings the stream back if it died. */
    fun tend() {
        val targetId = device
        val mode = settings.phonesMode
        scope.launch(queue) {
            Native.housekeeping()
            if (Build.VERSION.SDK_INT >= 23) {
                val (preferred, cue, _) = Api23.resolveDual(this@Output, targetId, if (mode == 4) cueDevice else -1)
                stream.watch(preferred, if (mode == 4) cue else null, ::onDualFallback)
            } else {
                stream.watch(null, null, ::onDualFallback)
            }
        }
    }

    fun choose(id: Int) {
        device = id
        if (cueDevice == id) cueDevice = 0
        stream.resetDualFallback()
        dualStatus = DualStatus.Off
        start()
    }

    fun chooseCue(id: Int) {
        cueDevice = id
        stream.resetDualFallback()
        dualStatus = DualStatus.Off
        start()
    }

    fun devices(): List<AudioDeviceInfo> = if (Build.VERSION.SDK_INT < 23) emptyList() else audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.type in USABLE }

    /** Whether some connected interface can carry master and headphones on separate pairs. */
    fun hasFourChannels() = Build.VERSION.SDK_INT >= 23 && devices().any { d -> d.channelCounts.any { it >= 4 } && d.type != AudioDeviceInfo.TYPE_HDMI }

    /** Whether Android 6+ exposes at least two distinct outputs to attempt dual-device routing. */
    fun canDualRoute() = Build.VERSION.SDK_INT >= 23 && devices().size >= 2

    fun mic(on: Boolean) {
        micOn = on
        scope.launch(queue) {
            if (on) {
                if (!stream.startMic()) withContext(Dispatchers.Main.immediate) { micOn = false }
            } else {
                stream.stopMic()
            }
        }
    }

    class Report(
        val running: Boolean,
        val rate: Int,
        val buffer: Int,
        val dropouts: Int,
        val latencyMs: Float,
        val lowLatency: Boolean,
        val dual: Boolean = false,
    )

    fun report(): Report {
        stream.outputInfo(info)
        return Report(info[0] != 0, info[1], info[3], info[5], info[6] / 1000f, info[7] and 1 != 0, info[7] and 4 != 0)
    }

    /** Isolates `AudioDeviceInfo` so Android 5.0/5.1 (API 21–22) never resolves the class. */
    @RequiresApi(23)
    private object Api23 {
        fun find(output: Output, id: Int): Any? = output.devices().firstOrNull { it.id == id }

        fun resolveDual(output: Output, masterId: Int, cueId: Int): Triple<Any?, Any?, Int> {
            val all = output.devices()
            val master = if (masterId != 0) all.firstOrNull { it.id == masterId } else null
            if (cueId < 0) return Triple(master, null, 0)
            val cue = output.pickCueDevice(all, master)
            return Triple(master, cue, cue?.id ?: 0)
        }
    }

    private companion object {
        val USABLE: Set<Int> = if (Build.VERSION.SDK_INT < 23) emptySet() else setOf(
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL,
            AudioDeviceInfo.TYPE_DOCK, AudioDeviceInfo.TYPE_AUX_LINE, 22 /* USB headset */, 23 /* hearing aid */, 26 /* BLE headset */, 27 /* BLE speaker */,
            29 /* HDMI eARC */, 30 /* BLE broadcast */,
        )
    }
}
