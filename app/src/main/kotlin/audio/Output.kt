package app.rille.dj.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.rille.dj.data.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The stream to the speakers: which device, how many channels, how big a buffer. */
class Output(context: Context, private val settings: Settings, private val scope: CoroutineScope) {
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val stream = AudioStream(audio)
    private val info = IntArray(8)

    var micOn by mutableStateOf(false)
        private set
    /** 0 follows the system. Not stored: ids change every time something is plugged in. */
    var device by mutableIntStateOf(0)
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
                    devicesTick++
                }
                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    if (device != 0 && removedDevices?.any { it.id == device } == true) device = 0
                    devicesTick++
                }
            }, Handler(Looper.getMainLooper()))
        }
    }

    fun nativeFormat(): Pair<Int, Int> =
        (audio.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 0) to (audio.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 0)

    fun ensure() {
        if (!wanted) start()
    }

    fun start() {
        val channels = if (settings.phonesMode == 3) 4 else 2
        val targetId = device
        val bursts = settings.bursts
        wanted = true
        scope.launch(queue) {
            val preferred = if (Build.VERSION.SDK_INT >= 23 && targetId != 0) devices().firstOrNull { it.id == targetId } else null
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
        scope.launch(queue) {
            Native.housekeeping()
            val preferred = if (Build.VERSION.SDK_INT >= 23 && targetId != 0) devices().firstOrNull { it.id == targetId } else null
            stream.watch(preferred)
        }
    }

    fun choose(id: Int) {
        device = id
        start()
    }

    fun devices(): List<AudioDeviceInfo> = if (Build.VERSION.SDK_INT < 23) emptyList() else audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.type in USABLE }

    /** Whether some connected interface can carry master and headphones on separate pairs. */
    fun hasFourChannels() = Build.VERSION.SDK_INT >= 23 && devices().any { d -> d.channelCounts.any { it >= 4 } && d.type != AudioDeviceInfo.TYPE_HDMI }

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

    class Report(val running: Boolean, val rate: Int, val buffer: Int, val dropouts: Int, val latencyMs: Float, val lowLatency: Boolean)

    fun report(): Report {
        stream.outputInfo(info)
        return Report(info[0] != 0, info[1], info[3], info[5], info[6] / 1000f, info[7] and 1 != 0)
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
