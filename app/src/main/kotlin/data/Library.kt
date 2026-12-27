package app.rille.dj.data

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** A descriptor whose ownership passes to the engine. */
class Opened(val fd: Int, val offset: Long, val length: Long)

/** Every known track, with the text that searches run on already prepared. */
class Catalogue(val tracks: List<Track>) {
    val byId: Map<Long, Track> = HashMap<Long, Track>(tracks.size * 2).also { m -> tracks.forEach { m[it.id] = it } }
    val text = Array(tracks.size) { i -> tracks[i].run { Tidy.plain("$title $artist $album $genre $folder") } }

    fun search(query: String): List<Track> {
        val words = Tidy.plain(query).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return tracks
        return tracks.filterIndexed { i, _ -> words.all { text[i].contains(it) } }
    }
}

class Library(
    private val context: Context,
    private val db: Db,
    private val settings: Settings,
    private val audius: Audius,
    private val scope: CoroutineScope,
) {
    private val resolver = context.contentResolver
    private val dao = db.tracks()
    private val lock = Mutex()

    val catalogue: StateFlow<Catalogue> =
        dao.all().transform {
            emit(Catalogue(it))
            delay(it.size / 8L) // every analysed track is a change: with thousands of rows, read them back in batches
        }.flowOn(Dispatchers.Default).stateIn(scope, SharingStarted.Eagerly, Catalogue(emptyList()))

    var scanning by mutableStateOf(false)
        private set
    var permitted by mutableStateOf(hasPermission())
        private set

    private var pendingScan: Job? = null

    fun start() {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                // Copying an album fires dozens of these.
                pendingScan?.cancel()
                pendingScan = scope.launch {
                    delay(2500)
                    scan()
                }
            }
        }
        runCatching { resolver.registerContentObserver(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, observer) }
        scope.launch {
            if (settings.seeded < 1) seedDemos()
            scan()
        }
    }

    fun permission() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE

    private fun hasPermission() = ContextCompat.checkSelfPermission(context, permission()) == PackageManager.PERMISSION_GRANTED

    fun permissionChanged() {
        permitted = hasPermission()
        if (permitted) scope.launch { scan() }
    }

    private suspend fun seedDemos() {
        val demos = listOf(
            Triple("asset:demo/first-turn.mp3", "Primera vuelta", 179_264L),
            Triple("asset:demo/counterpoint.mp3", "Contrapunto", 181_200L),
        )
        dao.insert(
            demos.map { (uri, title, ms) ->
                Track(uri = uri, source = Source.DEMO, title = title, artist = "Rille", album = "Rille", durationMs = ms, addedAt = System.currentTimeMillis())
            },
        )
        settings.seeded = 1
    }

    // --- device and folders ------------------------------------------------------------------------

    suspend fun scan() = lock.withLock {
        permitted = hasPermission()
        scanning = true
        try {
            withContext(Dispatchers.IO) {
                if (permitted) runCatching { scanMediaStore() }
                for (tree in folders()) runCatching { scanTree(tree) }
            }
        } finally {
            scanning = false
        }
    }

    fun folders(): List<Uri> = settings.folders.split('\n').filter { it.isNotEmpty() }.map { it.toUri() }

    private fun treePrefix(tree: Uri): String = tree.toString().trimEnd('/') + "/"

    fun addFolder(tree: Uri) {
        runCatching { resolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        settings.folders = (folders().map { it.toString() } + tree.toString()).distinct().joinToString("\n")
        scope.launch { scan() }
    }

    fun removeFolder(tree: Uri) {
        settings.folders = folders().filter { it != tree }.joinToString("\n") { it.toString() }
        val prefix = treePrefix(tree)
        val exact = tree.toString()
        scope.launch(Dispatchers.IO) {
            dao.bySource(Source.FOLDER).filter { it.uri == exact || it.uri.startsWith(prefix) }.map { it.id }.chunked(500).forEach { dao.delete(it) }
            runCatching { resolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }

    private suspend fun scanMediaStore() {
        val base = if (Build.VERSION.SDK_INT >= 29) MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL) else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val columns = mutableListOf(
            MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.DURATION, MediaStore.Audio.Media.SIZE, MediaStore.Audio.Media.DATE_ADDED, MediaStore.Audio.Media.DATE_MODIFIED,
            MediaStore.Audio.Media.DISPLAY_NAME,
        )
        columns += if (Build.VERSION.SDK_INT >= 29) MediaStore.Audio.Media.RELATIVE_PATH else @Suppress("DEPRECATION") MediaStore.Audio.Media.DATA
        if (Build.VERSION.SDK_INT >= 30) columns += MediaStore.Audio.Media.GENRE
        val known = dao.bySource(Source.DEVICE).associateBy { it.uri }
        val seen = HashSet<String>()
        val fresh = ArrayList<Track>()
        val changed = ArrayList<Track>()
        val cursor = resolver.query(base, columns.toTypedArray(), "${MediaStore.Audio.Media.IS_MUSIC} != 0", null, null) ?: return
        cursor.use { c ->
            while (c.moveToNext()) {
                val ms = c.getLong(5)
                if (ms in 1 until settings.minSeconds * 1000L) continue
                val uri = ContentUris.withAppendedId(base, c.getLong(0)).toString()
                seen += uri
                val modified = c.getLong(8)
                val old = known[uri]
                if (old != null && old.modifiedAt == modified) continue
                val file = c.getString(9).orEmpty()
                val (title, artist) = Tidy.name(c.getString(1), c.getString(2), file)
                val path = c.getString(10).orEmpty().trimEnd('/')
                val folder = (if (Build.VERSION.SDK_INT >= 29) path else path.substringBeforeLast('/')).substringAfterLast('/')
                val album = c.getString(3).orEmpty().takeUnless { it.equals("<unknown>", true) || it == folder }.orEmpty()
                val genre = if (Build.VERSION.SDK_INT >= 30) c.getString(11).orEmpty() else ""
                val art = "content://media/external/audio/albumart/${c.getLong(4)}"
                val match = Tidy.match(title, artist)
                if (old == null) {
                    fresh += Track(
                        uri = uri, source = Source.DEVICE, title = title, artist = artist, album = album, genre = genre, folder = folder, art = art,
                        durationMs = ms, size = c.getLong(6), addedAt = c.getLong(7) * 1000, modifiedAt = modified, match = match,
                    )
                } else {
                    // Same row, new contents: whatever was measured no longer holds if the size moved.
                    val size = c.getLong(6)
                    changed += old.with(
                        title = title, artist = artist, album = album, genre = genre, folder = folder, art = art, durationMs = ms, size = size,
                        modifiedAt = modified, analysed = if (size == old.size) old.analysed else 0, match = match,
                    )
                }
            }
        }
        // Right after a restart the media index can come back empty for a moment. That is not a deleted library.
        if (seen.isEmpty() && known.size > 20) return
        val gone = Gone(known.values.filter { it.uri !in seen })
        val new = ArrayList<Track>()
        for (f in fresh) {
            val old = gone.claim(f)
            if (old == null) new += f
            else changed += old.with(
                uri = f.uri, title = f.title, artist = f.artist, album = f.album, genre = f.genre, folder = f.folder, art = f.art, durationMs = f.durationMs,
                modifiedAt = f.modifiedAt, match = f.match,
            )
        }
        changed.chunked(500).forEach { dao.update(it) }
        new.chunked(500).forEach { dao.insert(it) }
        gone.ids().chunked(500).forEach { dao.delete(it) }
    }

    /** Rows whose file is no longer where it was. A moved or renamed file claims its old row, and with it its cues and playlists. */
    private class Gone(rows: List<Track>) {
        private val bySize = HashMap<Long, MutableList<Track>>().also { m -> for (t in rows) m.getOrPut(t.size) { ArrayList(1) } += t }

        fun claim(t: Track): Track? {
            if (t.size <= 0) return null
            val same = bySize[t.size] ?: return null
            val hit = same.firstOrNull { it.title == t.title || it.modifiedAt == t.modifiedAt || it.durationMs > 0 && it.durationMs == t.durationMs } ?: return null
            same -= hit
            return hit
        }

        fun ids() = bySize.values.flatMap { l -> l.map { it.id } }
    }

    private suspend fun scanTree(tree: Uri) = coroutineScope {
        val prefix = treePrefix(tree)
        val exact = tree.toString()
        val known = dao.bySource(Source.FOLDER).filter { it.uri == exact || it.uri.startsWith(prefix) }.associateBy { it.uri }
        val seen = HashSet<String>()
        val visited = HashSet<String>()
        val fresh = ArrayList<Track>()
        val changed = ArrayList<Track>()
        // With one folder unreadable, what is missing says nothing about what was deleted.
        var whole = true
        val queue = ArrayDeque<Pair<String, String>>()
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        visited += rootId
        queue.add(rootId to (tree.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':') ?: ""))
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        while (queue.isNotEmpty()) {
            val (id, folder) = queue.removeAt(0)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
            val cursor = runCatching { resolver.query(children, columns, null, null, null) }.getOrNull()
            if (cursor == null) {
                whole = false
                continue
            }
            cursor.use { c ->
                while (c.moveToNext()) {
                    val doc = c.getString(0)
                    val name = c.getString(1).orEmpty()
                    val mime = c.getString(2).orEmpty()
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (visited.add(doc)) queue.add(doc to name)
                        continue
                    }
                    if (!mime.startsWith("audio/") && name.substringAfterLast('.', "").lowercase() !in EXTENSIONS) continue
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, doc).toString()
                    seen += uri
                    val size = c.getLong(3)
                    val modified = c.getLong(4)
                    val old = known[uri]
                    if (old != null) {
                        if (old.modifiedAt != modified) changed += old.with(size = size, modifiedAt = modified, analysed = if (size == old.size) old.analysed else 0)
                        continue
                    }
                    val (title, artist) = Tidy.name(null, null, name)
                    fresh += Track(
                        uri = uri, source = Source.FOLDER, title = title, artist = artist, folder = folder, size = size,
                        addedAt = System.currentTimeMillis(), modifiedAt = modified, match = Tidy.match(title, artist),
                    )
                }
            }
        }
        val gone = Gone(known.values.filter { it.uri !in seen })
        val new = ArrayList<Track>()
        for (f in fresh) {
            val old = gone.claim(f)
            if (old == null) new += f else changed += old.with(uri = f.uri, folder = f.folder, modifiedAt = f.modifiedAt)
        }
        changed.chunked(500).forEach { dao.update(it) }
        // Names first so the list fills at once, then real tags as they are read.
        new.chunked(500).forEach { dao.insert(it) }
        if (whole) gone.ids().chunked(500).forEach { dao.delete(it) }
        for (group in (new + changed).chunked(4)) {
            val tagged = group.map { t -> async(Dispatchers.IO) { dao.byUri(t.uri)?.let { row -> readTags(row) } } }.awaitAll().filterNotNull()
            if (tagged.isNotEmpty()) dao.update(tagged)
        }
    }

    private fun readTags(t: Track): Track? = retrieve(t.uri.toUri()) { r ->
        val file = t.title + ".x"
        val tagTitle = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
        val tagArtist = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
        val (title, artist) = if (tagTitle.isNullOrBlank()) t.title to (tagArtist?.takeIf { it.isNotBlank() } ?: t.artist) else Tidy.name(tagTitle, tagArtist, file)
        t.with(
            title = title, artist = artist.ifEmpty { t.artist },
            album = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM).orEmpty(),
            genre = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE).orEmpty(),
            durationMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0,
            match = Tidy.match(title, artist),
        )
    }

    private fun <T> retrieve(uri: Uri, block: (MediaMetadataRetriever) -> T): T? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(context, uri)
            block(r)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { r.release() }
        }
    }

    // --- single files ------------------------------------------------------------------------------

    /** Copies a file handed over by another app: its permission dies with that app's intent. */
    suspend fun import(uri: Uri): Track? = withContext(Dispatchers.IO) {
        dao.byUri(uri.toString())?.let { return@withContext it }
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "audio"
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) name = c.getString(0) ?: name }
        }
        val safe = name.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_").takeLast(120)
        val file = File(File(context.filesDir, "imported").apply { mkdirs() }, "${System.currentTimeMillis()}-$safe")
        try {
            (resolver.openInputStream(uri) ?: return@withContext null).use { i -> file.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
        } catch (_: Exception) {
            file.delete()
            return@withContext null
        }
        // Opened before: keep the first copy, with its cues.
        dao.bySource(Source.FILE).firstOrNull { it.size == file.length() && it.uri.endsWith(Uri.encode("-$safe")) }?.let {
            file.delete()
            return@withContext it
        }
        val (title, artist) = Tidy.name(null, null, name)
        val row = Track(uri = Uri.fromFile(file).toString(), source = Source.FILE, title = title, artist = artist, size = file.length(), addedAt = System.currentTimeMillis())
        val id = dao.insert(row)
        if (id <= 0L) {
            file.delete()
            return@withContext dao.byUri(row.uri)
        }
        val saved = row.with(id = id, match = Tidy.match(title, artist))
        val tagged = readTags(saved) ?: saved
        dao.update(listOf(tagged))
        tagged
    }

    /** Makes sure an online track has a row of its own, so cues and analysis can hang from it. */
    suspend fun adopt(t: Track): Track {
        if (t.id != 0L) return t
        dao.byUri(t.uri)?.let { return it }
        val id = dao.insert(t)
        return if (id > 0) t.with(id = id) else dao.byUri(t.uri) ?: t
    }

    // --- opening -----------------------------------------------------------------------------------

    suspend fun open(t: Track, progress: (Float) -> Unit = {}): Opened = withContext(Dispatchers.IO) {
        val uri = t.uri
        when {
            uri.startsWith("asset:") -> asset(uri.substring(6))
            uri.startsWith("audius:") -> file(audius.fetch(uri.substring(7), progress))
            uri.startsWith("file:") -> file(File(uri.toUri().path ?: throw FileNotFoundException(uri)))
            else -> content(uri.toUri())
        }
    }

    fun asset(path: String): Opened {
        val a = context.assets.openFd(path)
        return Opened(a.parcelFileDescriptor.detachFd(), a.startOffset, a.length)
    }

    private fun file(f: File): Opened = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { Opened(it.detachFd(), 0, f.length()) }

    private fun content(uri: Uri): Opened {
        val p = resolver.openFileDescriptor(uri, "r") ?: throw FileNotFoundException(uri.toString())
        val seekable = runCatching { Os.lseek(p.fileDescriptor, 0, OsConstants.SEEK_CUR) }.isSuccess
        if (seekable) {
            return try {
                val length = p.statSize.takeIf { it > 0 } ?: Os.fstat(p.fileDescriptor).st_size
                Opened(p.detachFd(), 0, length)
            } catch (e: Exception) {
                runCatching { p.close() }
                throw e
            }
        }
        // Cloud providers hand out pipes; the decoder needs to seek.
        val copy = try {
            File.createTempFile("stream", null, context.cacheDir)
        } catch (e: Exception) {
            runCatching { p.close() }
            throw e
        }
        return try {
            ParcelFileDescriptor.AutoCloseInputStream(p).use { i -> copy.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
            file(copy)
        } finally {
            copy.delete()
        }
    }

    private companion object {
        val EXTENSIONS = setOf("mp3", "flac", "wav", "m4a", "aac", "ogg", "opus", "oga", "mp4", "wma", "aif", "aiff", "amr", "mka")
    }
}
