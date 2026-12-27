package app.rille.dj.ui

import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.rille.dj.R
import app.rille.dj.RilleApp
import app.rille.dj.audio.Deck
import app.rille.dj.data.Track

enum class Place { Booth, Library, Menu, Automix, Settings, Recordings, Midi, Help, Welcome }

enum class Shelf { Tracks, Playlists, Folders, Audius, Queue, History }

/** Where the user is. A handful of places does not need a navigation library. */
class Nav(private val app: RilleApp) {
    var place by mutableStateOf(if (app.settings.welcomed) Place.Booth else Place.Welcome)
        private set
    var deckSheet by mutableStateOf<Deck?>(null)
        private set
    var trackSheet by mutableStateOf<Track?>(null)
    var tab by mutableStateOf(Tab.Mix)
    var editing by mutableStateOf(false)

    // What the library was showing survives closing it.
    var shelf by mutableStateOf(Shelf.Tracks)
    var query by mutableStateOf("")
    var playlist by mutableStateOf<Long?>(null)
    var folder by mutableStateOf<String?>(null)
    var blending by mutableStateOf(false)
    var genre by mutableStateOf("")
    var target by mutableStateOf<Deck?>(null)
        private set

    fun go(p: Place) {
        place = p
        if (p != Place.Library) target = null
    }

    fun back() {
        if (place == Place.Booth) return
        if (place == Place.Library && (playlist != null || folder != null)) {
            playlist = null
            folder = null
            return
        }
        go(Place.Booth)
    }

    fun browse(d: Deck?) {
        place = Place.Library
        target = d
    }

    fun open(d: Deck?) {
        deckSheet = d
    }

    fun loaded() {
        if (place == Place.Library) go(Place.Booth)
        trackSheet = null
    }

    /** Opens the shelf [s] at its top level. */
    fun show(s: Shelf) {
        shelf = s
        playlist = null
        folder = null
    }
}

/** System file picker for one audio file. */
@Composable
fun rememberAudioPicker(onPick: (Uri, String) -> Unit): () -> Unit {
    val context = LocalContext.current
    val done by rememberUpdatedState(onPick)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        var name = context.getString(R.string.app_name)
        runCatching { context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) name = it.getString(0) ?: name } }
        done(uri, name)
    }
    return {
        runCatching { launcher.launch(arrayOf("audio/*", "application/ogg")) }
            .onFailure { Toast.makeText(context, R.string.no_file_picker, Toast.LENGTH_LONG).show() }
    }
}
