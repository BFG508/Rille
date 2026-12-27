package app.rille.dj.audio

import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.rille.dj.data.Opened
import app.rille.dj.data.Pad
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The 32 sampler pads: what each one holds and which are sounding. */
class SamplerBank(private val console: Console) {
    val pads = mutableStateListOf<Pad?>().apply { repeat(SLOTS) { add(null) } }
    var active by mutableLongStateOf(0L)
        private set
    var quantize by mutableStateOf(true)
        private set

    fun start() {
        console.scope.launch {
            val dao = console.db.pads()
            var stored = withContext(Dispatchers.IO) { dao.all() }
            if (stored.isEmpty()) {
                stored = FACTORY
                withContext(Dispatchers.IO) { dao.put(stored) }
            }
            for (p in stored) pads[p.slot] = p
            for (p in stored) load(p)
        }
    }

    private suspend fun load(p: Pad): Boolean = withContext(Dispatchers.IO) {
        try {
            val o = when {
                p.uri.startsWith("asset:") -> console.library.asset(p.uri.substring(6))
                else -> ParcelFileDescriptor.open(File(p.uri), ParcelFileDescriptor.MODE_READ_ONLY).use(::whole)
            }
            Native.padParam(p.slot, PadParam.GAIN, p.gain)
            Native.padParam(p.slot, PadParam.MODE, p.mode.toFloat())
            Native.padParam(p.slot, PadParam.BPM, p.bpm)
            AudioLoader.loadPad(p.slot, o)
        } catch (_: Exception) {
            false
        }
    }

    private fun whole(p: ParcelFileDescriptor) = p.statSize.let { Opened(p.detachFd(), 0, it) }

    fun down(slot: Int) {
        if (pads[slot] == null) return
        console.aboutToPlay()
        Native.command(Op.PAD_DOWN, slot, 0.0, 0.0, 0)
    }

    fun up(slot: Int) = Native.command(Op.PAD_UP, slot, 0.0, 0.0, 0)
    fun stop() = Native.command(Op.PADS_STOP, 0, 0.0, 0.0, 0)

    fun toggleQuantize() {
        quantize = !quantize
        Native.mixParam(MixParam.SAMPLER_QUANTIZE, if (quantize) 1f else 0f)
    }

    /** Copies the chosen sound into the app so it survives the original being moved. */
    fun assign(slot: Int, uri: Uri, name: String) {
        console.scope.launch {
            val file = File(File(console.context.filesDir, "pads").apply { mkdirs() }, "$slot-${System.currentTimeMillis()}")
            val ok = withContext(Dispatchers.IO) {
                runCatching { console.context.contentResolver.openInputStream(uri)!!.use { i -> file.outputStream().use { o -> i.copyTo(o) } } }.isSuccess
            }
            if (!ok) {
                file.delete()
                return@launch
            }
            put(Pad(slot, file.path, name.substringBeforeLast('.').take(24)))
        }
    }

    fun put(p: Pad, reload: Boolean = true) {
        val prev = pads[p.slot]
        pads[p.slot] = p
        console.scope.launch {
            withContext(Dispatchers.IO) {
                console.db.pads().put(p)
                if (prev != null && prev.uri != p.uri && !prev.uri.startsWith("asset:")) File(prev.uri).delete()
            }
            if (reload) {
                if (!load(p) && pads[p.slot] === p) remove(p.slot)
            } else {
                Native.padParam(p.slot, PadParam.GAIN, p.gain)
                Native.padParam(p.slot, PadParam.MODE, p.mode.toFloat())
                Native.padParam(p.slot, PadParam.BPM, p.bpm)
            }
        }
    }

    fun remove(slot: Int) {
        val p = pads[slot] ?: return
        pads[slot] = null
        Native.clearPad(slot)
        console.scope.launch(Dispatchers.IO) {
            console.db.pads().remove(slot)
            if (!p.uri.startsWith("asset:")) File(p.uri).delete()
        }
    }

    fun mirror(f: EngineFrame) {
        val m = f.pads
        if (m != active) active = m
    }

    companion object {
        const val SLOTS = 32
        private val NAMES = listOf(
            "01-horn" to 0, "02-siren" to 1, "03-laser" to 0, "04-riser" to 0, "05-drop" to 0, "06-impact" to 0, "07-scratch" to 0, "08-rewind" to 0,
            "09-kick" to 0, "10-kick-808" to 0, "11-snare" to 0, "12-clap" to 0, "13-hat" to 0, "14-open-hat" to 0, "15-crash" to 0, "16-tom" to 0,
            "17-loop-hats" to 2, "18-loop-shaker" to 2, "19-loop-congas" to 2, "20-loop-drums" to 2, "21-loop-bass" to 2, "22-loop-chords" to 2,
            "23-loop-ambience" to 2, "24-loop-roll" to 2,
        )

        /** Long one-shots. Everything that has to land on the beat stays lossless. */
        private val COMPRESSED = setOf("01-horn", "02-siren", "04-riser", "05-drop", "06-impact", "15-crash")

        /** Factory pads carry no name of their own: the UI translates them by slot. */
        val FACTORY = NAMES.mapIndexed { i, (file, mode) -> Pad(i, "asset:kit/$file.${if (file in COMPRESSED) "mp3" else "flac"}", "", mode, 1f, if (mode == 2) 125f else 0f) }
    }
}
