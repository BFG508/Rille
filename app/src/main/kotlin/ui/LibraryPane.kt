package app.rille.dj.ui

import android.app.Activity
import android.graphics.Paint
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.zIndex
import androidx.core.app.ActivityCompat
import androidx.core.net.toUri
import app.rille.dj.R
import app.rille.dj.audio.Deck
import app.rille.dj.audio.Match
import app.rille.dj.data.Key as MusicKey
import app.rille.dj.data.Playlist
import app.rille.dj.data.Source
import app.rille.dj.data.Tidy
import app.rille.dj.data.Track
import app.rille.dj.data.rememberArt
import app.rille.dj.data.Audius
import app.rille.dj.data.HttpError
import java.text.DateFormat
import java.util.Date
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val SHELVES = mapOf(
    Shelf.Tracks to (R.string.shelf_tracks to Icons.disc), Shelf.Playlists to (R.string.shelf_lists to Icons.list), Shelf.Folders to (R.string.shelf_folders to Icons.folder),
    Shelf.Audius to (R.string.shelf_audius to Icons.cloud), Shelf.Queue to (R.string.shelf_queue to Icons.queue),
    Shelf.History to (R.string.shelf_history to Icons.clock),
)

enum class Sort(val title: Int) {
    Title(R.string.sort_title), Artist(R.string.sort_artist), Bpm(R.string.sort_bpm), Key(R.string.sort_key), Length(R.string.sort_length), Added(R.string.sort_added), Played(R.string.sort_played), Rating(R.string.sort_rating),
}

/** Full-screen library for phones, with both decks still in sight on top. */
@Composable
fun LibraryScreen(nav: Nav) = Column(Modifier.fillMaxSize().background(Ink.lacquer).windowInsetsPadding(WindowInsets.safeDrawing)) {
    val console = LocalApp.current.console
    Row(Modifier.fillMaxWidth().height(48.dp).padding(end = 8.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        IconButton(Icons.back, tr(R.string.back), { nav.back() })
        for (d in console.shown()) MiniDeck(d, Modifier.weight(1f).padding(vertical = 4.dp))
    }
    LibraryPane(nav, Modifier.weight(1f).fillMaxWidth(), docked = false)
}

@Composable
private fun MiniDeck(deck: Deck, modifier: Modifier) {
    val app = LocalApp.current
    val console = app.console
    // On the narrowest decks the name matters more than the clock; the line below still shows how far along it is.
    Sized(modifier.clip(Corner).background(Ink.panel).fillMaxHeight()) { maxWidth, _ ->
        val showClock = maxWidth >= 190.dp
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(22.dp).fillMaxHeight().background(DECKS[deck.index].main), Alignment.Center) { Label(deck.letter, style = Type.label, color = DECKS[deck.index].on) }
            Column(Modifier.weight(1f).padding(horizontal = 7.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Label(deck.track?.title ?: tr(R.string.deck_empty), Modifier.weight(1f), Type.small, if (deck.track == null) Ink.faint else Ink.text)
                    if (deck.loaded && showClock) LiveText(Modifier.width(38.dp).height(15.dp), 12.sp, { if (deck.ending) Ink.red else Ink.soft }, Paint.Align.RIGHT) {
                        val f = console.frame
                        val rate = deck.sampleRate * (1.0 + deck.tempo)
                        val at = f.heard(deck.index, console.clock.longValue)
                        if (app.settings.remaining) put('−').time(((f.total(deck.index) - at) / rate).coerceAtLeast(0.0), false) else time((at / rate).coerceAtLeast(0.0), false)
                    }
                }
                Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                    val now = console.clock.longValue
                    drawRect(Ink.raised)
                    val total = console.frame.total(deck.index)
                    if (total > 0 && deck.loaded) drawRect(DECKS[deck.index].main, size = size.copy(width = size.width * (console.frame.heard(deck.index, now) / total).toFloat().coerceIn(0f, 1f)))
                }
            }
            if (deck.loaded) IconButton(if (deck.playing) Icons.pause else Icons.play, tr(if (deck.playing) R.string.pause_deck else R.string.play_deck, deck.letter), deck::toggle, Modifier.width(40.dp), size = 16.dp)
        }
    }
}

@Composable
fun LibraryPane(nav: Nav, modifier: Modifier, docked: Boolean) = Sized(modifier) { maxWidth, _ ->
    val wide = maxWidth >= 720.dp
    if (wide) Row(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.width(150.dp).fillMaxHeight(), contentPadding = PaddingValues(4.dp)) {
            items(Shelf.entries, key = { it.name }) { s ->
                val (title, glyph) = SHELVES.getValue(s)
                val on = nav.shelf == s
                Row(
                    Modifier.fillMaxWidth().heightIn(min = if (docked) 42.dp else 48.dp).clip(Corner).background(if (on) Ink.raised else Color.Transparent)
                        .clickable(remember { MutableInteractionSource() }, PressTint, role = Role.Tab) { nav.show(s) }
                        .semantics { selected = on }
                        .padding(horizontal = 12.dp),
                    Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
                ) {
                    Icon(glyph, null, tint = if (on) Ink.text else Ink.soft, size = 18.dp)
                    Label(tr(title), style = Type.label, color = if (on) Ink.text else Ink.soft)
                }
            }
        }
        Box(Modifier.width(1.dp).fillMaxHeight().background(Ink.line))
        Column(Modifier.weight(1f).fillMaxHeight()) { ShelfContent(nav, wide = true) }
    } else Column(Modifier.fillMaxSize()) {
        val waiting = LocalApp.current.console.automix.queue.size
        // Spread over the whole width when they fit, sideways scroll when they do not.
        Row(Modifier.fillMaxWidth().height(44.dp).horizontalScroll(rememberScrollState()).widthIn(min = maxWidth).padding(horizontal = 4.dp), Arrangement.SpaceBetween) {
            for (s in Shelf.entries) {
                val on = nav.shelf == s
                Box(
                    Modifier.fillMaxHeight().clip(Corner)
                        .clickable(remember { MutableInteractionSource() }, PressTint, role = Role.Tab) { nav.show(s) }
                        .semantics { selected = on }
                        .padding(horizontal = 9.dp),
                    Alignment.Center,
                ) {
                    val name = tr(SHELVES.getValue(s).first)
                    Label(if (s == Shelf.Queue && waiting > 0) "$name $waiting" else name, style = Type.strong, color = if (on) Ink.text else Ink.faint)
                    if (on) Box(Modifier.align(Alignment.BottomCenter).width(26.dp).height(2.dp).background(Ink.text))
                }
            }
        }
        ShelfContent(nav, wide = false)
    }
    nav.trackSheet?.let { TrackSheet(nav, it) }
}

@Composable
private fun ShelfContent(nav: Nav, wide: Boolean) {
    val app = LocalApp.current
    if (app.analyses.running && nav.shelf == Shelf.Tracks) Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Label(tr(R.string.analysing, app.analyses.pending), style = Type.small, color = Ink.soft)
        Busy(Modifier.weight(1f))
    }
    when (nav.shelf) {
        Shelf.Tracks -> TracksShelf(nav, wide)
        Shelf.Playlists -> ListsShelf(nav, wide)
        Shelf.Folders -> FoldersShelf(nav, wide)
        Shelf.Audius -> AudiusShelf(nav, wide)
        Shelf.Queue -> QueueShelf(nav, wide)
        Shelf.History -> HistoryShelf(nav, wide)
    }
}

// --- tracks --------------------------------------------------------------------------------------

private fun order(list: List<Track>, sort: Sort, down: Boolean): List<Track> {
    val out = when (sort) {
        Sort.Title -> list.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title })
        Sort.Artist -> list.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.artist.ifEmpty { "\uffff" } })
        Sort.Bpm -> list.sortedBy { if (it.bpm > 0) it.bpm else 999f }
        Sort.Key -> list.sortedBy { if (it.key >= 0) MusicKey.hour(it.key) * 2 + if (MusicKey.isMinor(it.key)) 0 else 1 else 99 }
        Sort.Length -> list.sortedBy { it.durationMs }
        Sort.Added -> list.sortedByDescending { it.addedAt }
        Sort.Played -> list.sortedByDescending { it.playedAt }
        Sort.Rating -> list.sortedByDescending { it.rating }
    }
    return if (down) out.asReversed() else out
}

/** Search box with the two tools that matter while mixing: order, and "what goes with this". */
@Composable
private fun Tools(nav: Nav, hint: String, sorting: Boolean = true) {
    val app = LocalApp.current
    val keyboard = LocalSoftwareKeyboardController.current
    var choosing by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 5.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        Field(nav.query, { nav.query = it }, hint, Modifier.weight(1f), Icons.search, action = ImeAction.Search, onAction = { keyboard?.hide() }, height = 44.dp)
        if (sorting) {
            if (app.console.reference(null) != null) IconKey(Icons.fits, tr(R.string.only_matching), { nav.blending = !nav.blending }, Modifier.size(44.dp), nav.blending, Ink.go, base = Ink.panel, size = 20.dp)
            IconKey(Icons.sort, tr(R.string.sort), { choosing = true }, Modifier.size(44.dp), base = Ink.panel, size = 20.dp)
        }
    }
    if (choosing) Sheet({ choosing = false }, tr(R.string.sort)) {
        val s = app.settings
        for (o in Sort.entries) SheetRow(tr(o.title), { if (s.sort == o.ordinal) s.sortDescending = !s.sortDescending else { s.sort = o.ordinal; s.sortDescending = false } }, trailing = {
            if (s.sort == o.ordinal) Icon(if (s.sortDescending) Icons.up else Icons.down, null, size = 16.dp)
        })
    }
}

/** Filters, matches and sorts away from the main thread. */
@Composable
private fun arranged(nav: Nav, base: List<Track>?): List<Track>? {
    val app = LocalApp.current
    val catalogue by app.library.catalogue.collectAsState()
    val ref = app.console.reference(null)
    val bpm = if (nav.blending) ref?.bpm ?: 0f else 0f
    val key = if (nav.blending) ref?.soundingKey ?: -1 else -1
    val sort = Sort.entries[app.settings.sort.coerceIn(Sort.entries.indices)]
    val down = app.settings.sortDescending
    val rows by produceState<List<Track>?>(null, catalogue, base, nav.query, sort, down, nav.blending, (bpm * 2).roundToInt(), key) {
        if (nav.query.isNotEmpty() && value != null) delay(60)
        value = withContext(Dispatchers.Default) {
            val now = System.currentTimeMillis()
            var list = if (base == null) catalogue.search(nav.query) else if (nav.query.isBlank()) base else {
                val words = Tidy.plain(nav.query).split(' ')
                base.filter { t -> Tidy.plain("${t.title} ${t.artist} ${t.album}").let { x -> words.all { it in x } } }
            }
            if (nav.blending && ref != null) {
                list = list.filter { t -> t.id != ref.track?.id && Match.stretch(t.bpm, bpm).let { !it.isNaN() && abs(it) <= 0.07f } && (key < 0 || MusicKey.distance(t.key, key) <= 1) }
                    .sortedBy { Match.cost(it, bpm, key, now) }
                list
            } else if (base != null) list else order(list, sort, down)
        }
    }
    return rows
}

@Composable
private fun TracksShelf(nav: Nav, wide: Boolean) {
    val app = LocalApp.current
    val library = app.library
    val catalogue by library.catalogue.collectAsState()
    Tools(nav, tr(R.string.search_tracks, catalogue.tracks.size))
    val rows = arranged(nav, null)
    if (!library.permitted) AccessNotice()
    when {
        rows == null -> Unit
        rows.isEmpty() && nav.blending -> Empty(tr(R.string.no_match_title), tr(R.string.no_match_detail)) { TextButton(tr(R.string.show_all), { nav.blending = false }) }
        rows.isEmpty() && nav.query.isNotBlank() -> Empty(tr(R.string.no_result_title, nav.query), tr(R.string.no_result_detail)) { TextButton(tr(R.string.search_audius), { nav.show(Shelf.Audius) }, glyph = Icons.cloud) }
        rows.isEmpty() -> Empty(tr(R.string.library_empty_title), tr(R.string.library_empty_detail)) { AddFolder() }
        else -> TrackList(rows, nav, wide, letters = !nav.blending && app.settings.sort <= 1)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AccessNotice() {
    val app = LocalApp.current
    val context = LocalContext.current
    var refused by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        app.library.permissionChanged()
        val act = context as? Activity
        refused = !ok && (act == null || !ActivityCompat.shouldShowRequestPermissionRationale(act, app.library.permission()))
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp).clip(BigCorner).background(Ink.panel).padding(16.dp), Arrangement.spacedBy(10.dp)) {
        Label(tr(R.string.access_title), style = Type.heading, lines = 2)
        Label(tr(if (refused) R.string.access_refused else R.string.access_detail), style = Type.body, color = Ink.soft, lines = 5)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (refused) TextButton(tr(R.string.open_settings), {
                runCatching { context.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", context.packageName, null))) }
            }, primary = true)
            else TextButton(tr(R.string.access_give), { ask.launch(app.library.permission()) }, primary = true)
            AddFolder()
        }
    }
}

@Composable
private fun AddFolder() {
    val app = LocalApp.current
    val context = LocalContext.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(app.library::addFolder) }
    TextButton(tr(R.string.add_folder), {
        runCatching { pick.launch(null) }
            .onFailure { Toast.makeText(context, R.string.no_file_picker, Toast.LENGTH_LONG).show() }
    }, glyph = Icons.folder)
}

@Composable
fun TrackList(rows: List<Track>, nav: Nav, wide: Boolean, letters: Boolean = false, header: (@Composable () -> Unit)? = null, onMove: ((Int, Int) -> Unit)? = null, onDrop: () -> Unit = {}, tail: (@Composable (Int, Track) -> Unit)? = null) {
    val state = rememberLazyListState()
    val drag = remember { Drag() }
    val move by rememberUpdatedState(onMove)
    val drop by rememberUpdatedState(onDrop)
    val last by rememberUpdatedState(rows.lastIndex)
    val app = LocalApp.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    // A controller's browse wheel walks this list.
    var picked by remember { mutableIntStateOf(-1) }
    val scope = rememberCoroutineScope()
    DisposableEffect(rows) {
        app.midi.onBrowse = { n ->
            picked = (picked + n).coerceIn(0, rows.lastIndex.coerceAtLeast(0))
            scope.launch { state.scrollToItem((picked - 2).coerceAtLeast(0)) }
        }
        app.midi.onLoad = { d ->
            rows.getOrNull(picked)?.let {
                app.console.decks[d].load(it)
                nav.loaded()
            }
        }
        onDispose {
            app.midi.onBrowse = null
            app.midi.onLoad = null
        }
    }
    Box(Modifier.fillMaxSize()) {
        val grab = if (onMove == null) Modifier else Modifier.pointerInput(rtl) { reorder(state, drag, rtl, { last }, { a, b -> move?.invoke(a, b) }) { drop() } }
        LazyColumn(Modifier.fillMaxSize().then(grab), state, contentPadding = PaddingValues(bottom = 16.dp)) {
            if (header != null) item(key = "header") { header() }
            itemsIndexed(rows, key = { i, t -> "${t.id}:${t.uri}#$i" }, contentType = { _, _ -> 0 }) { i, t ->
                val held = drag.index == i
                Box(if (held) Modifier.zIndex(1f).graphicsLayer { translationY = drag.lift }.background(Ink.raised) else Modifier) {
                    TrackRow(t, nav, wide, i == picked, tail?.let { { it(i, t) } })
                }
            }
        }
        if (rows.size > 60 && onMove == null) FastScroll(state, rows, letters, Modifier.align(Alignment.CenterEnd))
    }
}

/** The row being carried, and how far it is from its slot. */
private class Drag {
    var index by mutableIntStateOf(-1)
    var lift by mutableFloatStateOf(0f)
}

/** Drag by the grip on the trailing edge. It listens on the whole list because rows change slots under the finger. */
private suspend fun PointerInputScope.reorder(state: LazyListState, drag: Drag, rtl: Boolean, last: () -> Int, move: (Int, Int) -> Unit, drop: () -> Unit) = awaitEachGesture {
    val down = awaitFirstDown(pass = PointerEventPass.Initial)
    val onGrip = if (rtl) down.position.x <= 52.dp.toPx() else down.position.x >= size.width - 52.dp.toPx()
    if (!onGrip) return@awaitEachGesture
    val row = state.layoutInfo.visibleItemsInfo.firstOrNull { down.position.y.toInt() in it.offset until it.offset + it.size } ?: return@awaitEachGesture
    down.consume()
    drag.index = row.index
    drag.lift = 0f
    try {
        while (true) {
            val c = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
            if (!c.pressed) break
            drag.lift += c.positionChange()
            c.consume()
            val edge = if (c.position.y < row.size) -14f else if (c.position.y > size.height - row.size) 14f else 0f
            if (edge != 0f) drag.lift += state.dispatchRawDelta(edge)
            while (drag.lift > row.size / 2 && drag.index < last()) {
                move(drag.index, ++drag.index)
                drag.lift -= row.size
            }
            while (drag.lift < -row.size / 2 && drag.index > 0) {
                move(drag.index, --drag.index)
                drag.lift += row.size
            }
        }
    } finally {
        drag.index = -1
        drop()
    }
}

private fun PointerInputChange.positionChange() = position.y - previousPosition.y

/** Handle of a row that can be carried. Screen readers get the same as two actions. */
@Composable
private fun Grip(i: Int, last: Int, move: (Int, Int) -> Unit) {
    val up = tr(R.string.move_up)
    val down = tr(R.string.move_down)
    val name = tr(R.string.reorder)
    Box(
        Modifier.size(44.dp, 48.dp).semantics {
            contentDescription = name
            customActions = listOfNotNull(
                if (i > 0) CustomAccessibilityAction(up) { move(i, i - 1); true } else null,
                if (i < last) CustomAccessibilityAction(down) { move(i, i + 1); true } else null,
            )
        },
        Alignment.Center,
    ) { Icon(Icons.grip, null, tint = Ink.soft, size = 20.dp) }
}

/** Grab the trailing edge to cross a long library in one move. */
@Composable
private fun FastScroll(state: LazyListState, rows: List<Track>, letters: Boolean, modifier: Modifier) = Sized(modifier.width(26.dp).fillMaxHeight()) { _, maxHeight ->
    val scope = rememberCoroutineScope()
    var dragging by remember { mutableStateOf(false) }
    val firstIndex by remember { derivedStateOf { state.firstVisibleItemIndex } }
    val at by remember(rows) { derivedStateOf { firstIndex.toFloat() / (rows.size - state.layoutInfo.visibleItemsInfo.size).coerceAtLeast(1) } }
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val run = with(density) { (maxHeight - 44.dp).toPx() }
    Box(
        Modifier.fillMaxSize().pointerInput(rows, run) {
            awaitEachGesture {
                val down = awaitFirstDown()
                down.consume()
                dragging = true
                try {
                    fun go(y: Float) {
                        if (run <= 0f) return
                        val t = ((y - 22 * density.density) / run).coerceIn(0f, 1f)
                        scope.launch { state.scrollToItem((t * (rows.size - 1)).roundToInt().coerceIn(0, (rows.size - 1).coerceAtLeast(0))) }
                    }
                    go(down.position.y)
                    while (true) {
                        val c = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!c.pressed) break
                        c.consume()
                        go(c.position.y)
                    }
                } finally {
                    dragging = false
                }
            }
        },
    )
    val thumbY = (run.coerceAtLeast(0f) * at.coerceIn(0f, 1f)).roundToInt()
    Box(Modifier.align(Alignment.TopEnd).offset { IntOffset(0, thumbY) }.padding(end = 3.dp).width(if (dragging) 6.dp else 4.dp).height(44.dp).clip(Corner).background(if (dragging) Ink.text else Ink.pressed))
    if (dragging && letters) rows.getOrNull(firstIndex)?.let { t ->
        val c = (if (LocalApp.current.settings.sort == 1) t.artist else t.title).firstOrNull()?.uppercase() ?: "#"
        val bx = with(density) { 40.dp.roundToPx() } * if (rtl) 1 else -1
        Box(Modifier.align(Alignment.TopEnd).offset { IntOffset(bx, thumbY) }.size(48.dp).clip(Corner).background(Ink.text), Alignment.Center) {
            Label(c, style = Type.title, color = Ink.lacquer)
        }
    }
}

@Composable
fun Cover(t: Track, size: Dp, modifier: Modifier = Modifier) {
    val app = LocalApp.current
    val console = app.console
    val art by rememberArt(app.artwork, t, 128)
    val on = console.preview.uri == t.uri
    // Listening out loud while the room is dancing would be a disaster: only through a cue bus.
    val allowed = !console.playing || app.settings.phonesMode != 0
    Box(
        modifier.size(size).clip(Corner).background(Ink.raised)
            .then(if (allowed || on) Modifier.clickable(remember { MutableInteractionSource() }, PressTint, onClickLabel = tr(R.string.listen)) { console.preview.toggle(t) } else Modifier),
        Alignment.Center,
    ) {
        val a = art
        if (a != null) Image(a, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else if (!on) MiniWave(t.overview, Modifier.fillMaxSize().padding(horizontal = 5.dp, vertical = 9.dp), Ink.faint)
        if (on) Box(Modifier.fillMaxSize().background(Ink.lacquer.copy(alpha = 0.6f)), Alignment.Center) { Icon(if (console.preview.sounding) Icons.stop else Icons.clock, null, size = 18.dp) }
    }
}

@Composable
fun TrackRow(t: Track, nav: Nav, wide: Boolean, picked: Boolean = false, tail: (@Composable () -> Unit)? = null) {
    val app = LocalApp.current
    val console = app.console
    val on = console.decks.firstOrNull { it.track?.uri == t.uri }
    val ref = console.reference(null)
    val close = ref != null && ref.track?.uri != t.uri
    val stretch = if (close) Match.stretch(t.bpm, ref.bpm) else Float.NaN
    val bpmInk = if (stretch.isNaN() || abs(stretch) <= 0.06f) Ink.text else Ink.faint
    val keyInk = if (close && t.key >= 0 && MusicKey.blends(t.key, ref.soundingKey)) Ink.go else Ink.soft
    Row(
        Modifier.fillMaxWidth().heightIn(min = if (wide) 54.dp else 58.dp)
            .background(if (picked) Ink.raised else Color.Transparent)
            .clickable(remember { MutableInteractionSource() }, PressTint, onClickLabel = tr(R.string.track_options)) { nav.trackSheet = t }
            .padding(end = if (wide) 28.dp else 8.dp, top = 4.dp, bottom = 4.dp),
        Arrangement.spacedBy(9.dp), Alignment.CenterVertically,
    ) {
        Box(Modifier.width(3.dp).fillMaxHeight().padding(vertical = 6.dp).background(if (on != null) DECKS[on.index].main else Color.Transparent))
        Cover(t, if (wide) 42.dp else 40.dp)
        Column(Modifier.weight(1f)) {
            Label(t.title, style = Type.strong, color = if (t.analysed == 2) Ink.faint else Ink.text)
            Label(if (t.analysed == 2) tr(R.string.fault_unreadable) else t.artist.ifEmpty { t.folder }, style = Type.small, color = Ink.faint)
        }
        if (wide) {
            MiniWave(t.overview, Modifier.width(120.dp).height(28.dp))
            Label(clockText((t.durationMs / 1000).toInt()), Modifier.width(44.dp), Type.label, Ink.soft, align = TextAlign.End)
        }
        Column(Modifier.width(if (wide) 50.dp else 40.dp), horizontalAlignment = Alignment.End) {
            Label(if (t.bpm > 0) "%.1f".format(java.util.Locale.US, t.bpm) else "–", style = Type.label, color = bpmInk)
            Label(MusicKey.label(t.key, app.settings.keyNotation).ifEmpty { " " }, style = Type.small, color = keyInk)
        }
        if (tail != null) tail() else Loaders(t, nav)
    }
}

@Composable
fun Loaders(t: Track, nav: Nav) {
    val app = LocalApp.current
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        val decks = if (app.settings.fourDecks) listOf(app.console.decks[app.console.left], app.console.decks[app.console.right]) else app.console.decks.take(2)
        for (d in decks) LoadKey(d, t, nav, Modifier.size(40.dp, 44.dp))
    }
}

/** Loads on a deck. If that deck is sounding, asks for a second tap instead of cutting the music. */
@Composable
fun LoadKey(deck: Deck, t: Track, nav: Nav, modifier: Modifier = Modifier) {
    var armed by remember(t.uri) { mutableStateOf(false) }
    LaunchedEffect(armed) {
        if (armed) {
            delay(2600)
            armed = false
        }
    }
    val ink = DECKS[deck.index]
    val here = deck.track?.uri == t.uri
    val target = nav.target === deck
    val label = if (armed) tr(R.string.cut) else deck.letter
    Box(
        modifier.clip(Corner).background(if (armed) Ink.red else if (here || target) ink.main else ink.dim)
            .clickable(remember { MutableInteractionSource() }, PressTint, onClickLabel = tr(R.string.load_on, deck.letter), role = Role.Button) {
                if (deck.playing && !deck.cueing && deck.fader > 0.02f && !armed) armed = true
                else {
                    armed = false
                    deck.load(t)
                    nav.loaded()
                }
            }
            .semantics { contentDescription = label },
        Alignment.Center,
    ) {
        if (armed) Label(tr(R.string.cut), style = Type.small, color = Ink.lacquer) else Label(deck.letter, style = Type.heading, color = if (here || target) ink.on else ink.main)
    }
}

// --- playlists, folders, history, queue ----------------------------------------------------------

@Composable
private fun GroupRow(title: String, detail: String, glyph: Glyph, onClick: () -> Unit, trailing: (@Composable () -> Unit)? = null) = Row(
    Modifier.fillMaxWidth().heightIn(min = 60.dp).clickable(remember { MutableInteractionSource() }, PressTint, onClick = onClick).padding(horizontal = 14.dp, vertical = 6.dp),
    Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
) {
    Icon(glyph, null, tint = Ink.soft, size = 22.dp)
    Column(Modifier.weight(1f)) {
        Label(title, style = Type.strong)
        Label(detail, style = Type.small, color = Ink.faint)
    }
    trailing?.invoke()
}

@Composable
private fun Crumb(nav: Nav, title: String, actions: @Composable () -> Unit = {}) = Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
    IconButton(Icons.back, tr(R.string.back), { nav.playlist = null; nav.folder = null }, size = 18.dp)
    Label(title, Modifier.weight(1f), Type.heading)
    actions()
}

@Composable
private fun span(ms: Long): String = (ms / 60_000).let { if (it >= 60) tr(R.string.hours_minutes, (it / 60).toInt(), (it % 60).toInt()) else tr(R.string.minutes, it.toInt()) }

@Composable
private fun ListsShelf(nav: Nav, wide: Boolean) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val lists by remember { app.db.lists().playlists() }.collectAsState(null)
    val open = lists?.firstOrNull { it.id == nav.playlist }
    var naming by remember { mutableStateOf(false) }
    if (open == null) {
        LazyColumn(Modifier.fillMaxSize()) {
            item { GroupRow(tr(R.string.new_list), tr(R.string.new_list_detail), Icons.plus, { naming = true }) }
            items(lists.orEmpty(), key = { it.id }) { p -> GroupRow(p.name, tr(R.string.list_detail, p.tracks, span(p.durationMs)), Icons.list, { nav.playlist = p.id }) }
        }
        if (naming) TextSheet(tr(R.string.new_list), "", tr(R.string.list_name_hint), { naming = false }) { name ->
            if (name.isNotBlank()) scope.launch { app.db.lists().create(Playlist(name = name.trim(), createdAt = System.currentTimeMillis())) }
        }
        return
    }
    val ids by remember(open.id) { app.db.lists().trackIds(open.id) }.collectAsState(null)
    val catalogue by app.library.catalogue.collectAsState()
    val base = remember(ids, catalogue) { ids?.mapNotNull { catalogue.byId[it] } }
    var options by remember { mutableStateOf(false) }
    var sorting by remember(open.id) { mutableStateOf(false) }
    Crumb(nav, open.name) {
        if (sorting) TextButton(tr(R.string.done), { sorting = false }, primary = true)
        else IconButton(Icons.more, tr(R.string.list_options), { options = true })
    }
    if (base != null && base.isEmpty()) Empty(tr(R.string.list_empty_title), tr(R.string.list_empty_detail)) { TextButton(tr(R.string.go_to_tracks), { nav.show(Shelf.Tracks) }) }
    else if (base != null && sorting) {
        val order = remember(base) { base.toMutableStateList() }
        val shift = { a: Int, b: Int -> if (a in order.indices && b in order.indices) order.add(b, order.removeAt(a)) }
        TrackList(order.toList(), nav, wide, onMove = shift, onDrop = { val ids = order.map { it.id }; scope.launch { app.db.lists().arrange(open.id, ids) } }) { i, _ -> Grip(i, order.lastIndex, shift) }
    } else if (base != null) TrackList(base, nav, wide)
    if (options) Sheet({ options = false }, open.name) {
        val mix = app.console.automix
        SheetRow(tr(R.string.list_play), {
            options = false
            mix.queue.clear()
            base?.forEach(mix::enqueue)
            if (!mix.auto) mix.toggleAuto()
            nav.go(Place.Booth)
        }, Icons.mix, tr(R.string.list_play_detail), enabled = !base.isNullOrEmpty())
        SheetRow(tr(R.string.reorder), { options = false; sorting = true }, Icons.grip, enabled = (base?.size ?: 0) > 1)
        SheetRow(tr(R.string.send_to_queue), { base?.forEach(app.console.automix::enqueue); options = false; nav.show(Shelf.Queue) }, Icons.queue)
        SheetRow(tr(R.string.rename), { options = false; naming = true }, Icons.edit)
        SheetRow(tr(R.string.delete_list), { options = false; nav.playlist = null; scope.launch { app.db.lists().delete(open.id) } }, Icons.trash, tr(R.string.delete_list_detail), danger = true)
    }
    if (naming) TextSheet(tr(R.string.rename), open.name, tr(R.string.list_name_hint), { naming = false }) { name -> if (name.isNotBlank()) scope.launch { app.db.lists().rename(open.id, name.trim()) } }
}

@Composable
private fun FoldersShelf(nav: Nav, wide: Boolean) {
    val app = LocalApp.current
    val catalogue by app.library.catalogue.collectAsState()
    val folders = remember(catalogue) { catalogue.tracks.filter { it.folder.isNotEmpty() }.groupBy { it.folder }.toSortedMap(String.CASE_INSENSITIVE_ORDER) }
    val open = nav.folder
    if (open != null) {
        Crumb(nav, open)
        TrackList(remember(folders, open) { folders[open].orEmpty().sortedBy { it.title.lowercase() } }, nav, wide)
        return
    }
    LazyColumn(Modifier.fillMaxSize()) {
        item { Row(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) { AddFolder() } }
        items(app.library.folders(), key = { it.toString() }) { uri ->
            GroupRow(android.net.Uri.decode(uri.toString()).substringAfterLast(':').substringAfterLast('/').ifEmpty { tr(R.string.folder) }, tr(R.string.folder_added), Icons.folder, {}) {
                IconButton(Icons.trash, tr(R.string.folder_remove), { app.library.removeFolder(uri) }, tint = Ink.soft, size = 18.dp)
            }
        }
        items(folders.entries.toList(), key = { "f" + it.key }) { (name, tracks) -> GroupRow(name, tr(R.string.track_count, tracks.size), Icons.folder, { nav.folder = name }) }
    }
}

@Composable
private fun QueueShelf(nav: Nav, wide: Boolean) {
    val app = LocalApp.current
    val mix = app.console.automix
    val mixing by remember(mix) { derivedStateOf { mix.progress > 0f } }
    var options by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Label(tr(R.string.automix), style = Type.heading)
            val left = mix.countdown
            Label(if (mixing) tr(R.string.automix_mixing) else if (mix.auto && left >= 0) tr(R.string.automix_in, clockText(left)) else queueNote(mix.queue), style = Type.small, color = Ink.soft)
        }
        IconButton(Icons.more, tr(R.string.queue_options), { options = true })
        Switch(mix.auto, { mix.toggleAuto() }, tr(R.string.automix))
    }
    if (mix.queue.isEmpty()) Empty(tr(R.string.queue_empty_title), tr(R.string.queue_empty_detail)) { TextButton(tr(R.string.go_to_tracks), { nav.show(Shelf.Tracks) }) }
    else {
        val shift = { a: Int, b: Int -> if (a in mix.queue.indices && b in mix.queue.indices) mix.queue.add(b, mix.queue.removeAt(a)) }
        TrackList(mix.queue.toList(), nav, wide, onMove = shift) { i, _ ->
            Row {
                IconButton(Icons.close, tr(R.string.remove_from_queue), { if (i < mix.queue.size) mix.queue.removeAt(i) }, Modifier.width(40.dp), Ink.soft, 16.dp)
                Grip(i, mix.queue.lastIndex, shift)
            }
        }
    }
    if (options) Sheet({ options = false }, tr(R.string.shelf_queue)) {
        val several = mix.queue.size > 1
        SheetRow(tr(R.string.queue_arrange), { mix.arrange(); options = false }, Icons.fits, tr(R.string.queue_arrange_detail), enabled = several)
        SheetRow(tr(R.string.queue_shuffle), { mix.queue.shuffle(); options = false }, Icons.shuffle, enabled = several)
        SheetRow(tr(R.string.queue_clear), { mix.queue.clear(); options = false }, Icons.trash, danger = true, enabled = mix.queue.isNotEmpty())
        Rule(Modifier.padding(vertical = 6.dp))
        SheetRow(tr(R.string.automix_settings), { options = false; nav.go(Place.Automix) }, Icons.sliders)
    }
}

/** How many are waiting and how long they last. */
@Composable
fun queueNote(queue: List<Track>): String = if (queue.isEmpty()) tr(R.string.automix_queue, 0) else tr(R.string.list_detail, queue.size, span(queue.sumOf { it.durationMs }))

@Composable
private fun HistoryShelf(nav: Nav, wide: Boolean) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val log by remember { app.db.lists().history() }.collectAsState(null)
    val catalogue by app.library.catalogue.collectAsState()
    val rows = log ?: return
    if (rows.isEmpty()) {
        Empty(tr(R.string.history_empty_title), tr(R.string.history_empty_detail))
        return
    }
    val day = remember { DateFormat.getDateInstance(DateFormat.FULL, SPANISH) }
    val time = remember { DateFormat.getTimeInstance(DateFormat.SHORT, SPANISH) }
    val grouped = remember(rows) { rows.groupBy { day.format(Date(it.playedAt)) } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        for ((title, plays) in grouped) {
            item(key = title) { Label(title.replaceFirstChar { it.uppercase() }, Modifier.padding(start = 14.dp, top = 14.dp, bottom = 6.dp), Type.label, Ink.soft) }
            items(plays, key = { it.id }) { p ->
                val t = catalogue.byId[p.trackId]
                if (t != null) {
                    val whenText = remember(p.playedAt) { time.format(Date(p.playedAt)) }
                    TrackRow(t, nav, wide) { Label(whenText, Modifier.width(64.dp), Type.label, Ink.soft, align = TextAlign.End) }
                }
            }
        }
        item { Row(Modifier.padding(14.dp)) { TextButton(tr(R.string.history_clear), { scope.launch { app.db.lists().clearHistory() } }, danger = true, confirm = true) } }
    }
}

// --- Audius --------------------------------------------------------------------------------------

@Composable
private fun AudiusShelf(nav: Nav, wide: Boolean) {
    val app = LocalApp.current
    var rows by remember { mutableStateOf<List<Track>?>(null) }
    var failed by remember { mutableStateOf<Int?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(nav.query, nav.genre, attempt) {
        if (nav.query.isNotBlank()) delay(450)
        failed = null
        rows = null
        try {
            rows = if (nav.query.isBlank()) app.audius.trending(nav.genre) else app.audius.search(nav.query)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed = if (e is HttpError && e.code == 429) R.string.audius_busy else R.string.audius_offline
        }
    }
    Tools(nav, tr(R.string.search_audius), sorting = false)
    if (nav.query.isBlank()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp), Arrangement.spacedBy(4.dp)) {
        for (g in Audius.GENRES) {
            val on = g == nav.genre
            Box(
                Modifier.height(36.dp).clip(Corner).background(if (on) Ink.text else Ink.panel)
                    .clickable(remember { MutableInteractionSource() }, PressTint, role = Role.Tab) { nav.genre = g }
                    .semantics { selected = on }
                    .padding(horizontal = 12.dp),
                Alignment.Center,
            ) { Label(g.ifEmpty { tr(R.string.audius_all) }, style = Type.label, color = if (on) Ink.lacquer else Ink.soft) }
        }
    }
    val list = rows
    when {
        failed != null -> Empty(tr(R.string.audius_error), tr(failed!!)) { TextButton(tr(R.string.retry), { attempt++ }) }
        list == null -> Busy(Modifier.padding(top = 8.dp))
        list.isEmpty() -> Empty(tr(R.string.no_result_title, nav.query), tr(R.string.audius_none))
        else -> TrackList(list, nav, wide, header = { if (nav.query.isBlank()) Label(tr(R.string.audius_about), Modifier.padding(horizontal = 14.dp, vertical = 8.dp), Type.small, Ink.faint, lines = 3) })
    }
}

// --- one track -----------------------------------------------------------------------------------

@Composable
private fun TrackSheet(nav: Nav, t: Track) {
    val app = LocalApp.current
    val console = app.console
    val scope = rememberCoroutineScope()
    val catalogue by app.library.catalogue.collectAsState()
    val live = catalogue.byId[t.id] ?: t
    var picking by remember { mutableStateOf(false) }
    val close = { nav.trackSheet = null }
    if (picking) {
        val lists by remember { app.db.lists().playlists() }.collectAsState(emptyList())
        var naming by remember { mutableStateOf(false) }
        fun add(id: Long) {
            scope.launch {
                val row = app.library.adopt(t)
                app.db.lists().append(id, listOf(row.id))
                close()
            }
        }
        Sheet(close, tr(R.string.add_to_list)) {
            SheetRow(tr(R.string.new_list), { naming = true }, Icons.plus)
            for (p in lists) SheetRow(p.name, { add(p.id) }, Icons.list, tr(R.string.track_count, p.tracks))
        }
        if (naming) TextSheet(tr(R.string.new_list), "", tr(R.string.list_name_hint), { naming = false }) { name ->
            if (name.isNotBlank()) scope.launch { add(app.db.lists().create(Playlist(name = name.trim(), createdAt = System.currentTimeMillis()))) }
        }
        return
    }
    Sheet(close) {
        Row(Modifier.padding(horizontal = 20.dp, vertical = 4.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
            Cover(live, 64.dp)
            Column(Modifier.weight(1f)) {
                Label(live.title, style = Type.heading, lines = 2)
                Label(live.artist.ifEmpty { live.folder }, style = Type.body, color = Ink.soft)
                val facts = listOfNotNull(
                    if (live.bpm > 0) "%.2f BPM".format(java.util.Locale.US, live.bpm) else null, MusicKey.label(live.key, app.settings.keyNotation).ifEmpty { null },
                    if (live.durationMs > 0) clockText((live.durationMs / 1000).toInt()) else null, live.genre.ifEmpty { null },
                )
                Label(facts.joinToString(" · "), style = Type.small, color = Ink.faint)
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
            for (d in if (app.settings.fourDecks) console.decks else console.decks.take(2)) LoadKey(d, live, nav, Modifier.weight(1f).height(52.dp))
        }
        if (live.id != 0L) Row(Modifier.padding(horizontal = 8.dp)) {
            for (i in 1..5) IconButton(if (i <= live.rating) Icons.starred else Icons.star, tr(R.string.rate, i), { scope.launch { app.db.tracks().rate(live.id, if (live.rating == i) 0 else i) } }, tint = if (i <= live.rating) Ink.warn else Ink.faint)
        }
        val listening = console.preview.uri == live.uri
        val canListen = !console.playing || app.settings.phonesMode != 0
        SheetRow(tr(if (listening) R.string.stop_listening else R.string.listen), { console.preview.toggle(live) }, if (listening) Icons.stop else Icons.phones, if (canListen) null else tr(R.string.listen_needs_phones), enabled = canListen || listening)
        SheetRow(tr(R.string.play_next), { console.automix.playNext(live); close() }, Icons.skipNext)
        SheetRow(tr(R.string.send_to_queue), { console.automix.enqueue(live); close() }, Icons.queue)
        SheetRow(tr(R.string.add_to_list), { picking = true }, Icons.list)
        val inList = nav.playlist
        if (inList != null && nav.shelf == Shelf.Playlists) SheetRow(tr(R.string.remove_from_list), { scope.launch { app.db.lists().remove(inList, live.id) }; close() }, Icons.trash)
        if (live.source == Source.AUDIUS) SheetRow(tr(R.string.audius_open), {
            runCatching { app.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, ("https://audius.co/search/" + android.net.Uri.encode(live.title)).toUri()).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }, Icons.share, tr(R.string.audius_credit, live.artist))
        Spacer(Modifier.height(4.dp))
    }
}
