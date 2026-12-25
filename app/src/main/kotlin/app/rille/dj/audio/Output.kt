package app.rille.dj.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.rille.dj.data.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** The stream to the speakers: which device, how many channels, how big a buffer. */
class Output(context: Context, private val settings: Settings, private val scope: CoroutineScope) {
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val info = IntArray(8)

    var micOn by mutableStateOf(false)
        private set
    /** 0 follows the system. Not stored: ids change every time something is plugged in. */
    var device by mutableStateOf(0)
        private set
    /** Streams open and close in the order they were asked for, away from the main thread. */
    private val queue = Dispatchers.IO.limitedParallelism(1)
    private var wanted = false

    fun nativeFormat(): Pair<Int, Int> =
        (audio.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 0) to (audio.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 0)

    fun ensure() {
        if (!wanted) start()
    }

    fun start() {
        val channels = if (settings.phonesMode == 3) 4 else 2
        wanted = true
        scope.launch(queue) { Native.startOutput(device, channels, settings.bursts) }
    }

    fun stop() {
        wanted = false
        scope.launch(queue) { Native.stopOutput() }
    }

    /** Frees what the audio thread is done with and brings the stream back if it died. */
    fun tend() {
        scope.launch(queue) { Native.housekeeping() }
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
                if (!Native.startMic(0)) micOn = false
            } else {
                Native.stopMic()
            }
        }
    }

    class Report(val running: Boolean, val rate: Int, val channels: Int, val buffer: Int, val burst: Int, val dropouts: Int, val latencyMs: Float, val fast: Boolean, val aaudio: Boolean)

    fun report(): Report {
        Native.outputInfo(info)
        return Report(info[0] != 0, info[1], info[2], info[3], info[4], info[5], info[6] / 1000f, info[7] and 1 != 0, info[7] and 2 != 0)
    }

    private companion object {
        val USABLE: Set<Int> = if (Build.VERSION.SDK_INT < 23) emptySet() else setOf(
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL,
            AudioDeviceInfo.TYPE_DOCK, AudioDeviceInfo.TYPE_AUX_LINE, 22 /* USB headset */, 26 /* BLE headset */, 27 /* BLE speaker */,
        )
    }
}
