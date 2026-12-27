package app.rille.dj.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

object Source {
    const val DEVICE = 0
    const val FOLDER = 1
    const val DEMO = 2
    const val AUDIUS = 3
    const val FILE = 4
}

@Entity(tableName = "tracks", indices = [Index("uri", unique = true)])
class Track(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uri: String,
    val source: Int,
    val title: String,
    val artist: String = "",
    val album: String = "",
    val genre: String = "",
    val folder: String = "",
    val art: String = "",
    val durationMs: Long = 0,
    val size: Long = 0,
    val addedAt: Long = 0,
    val modifiedAt: Long = 0,
    val bpm: Float = 0f,
    val steady: Boolean = true,
    val key: Int = -1,
    val lufs: Float = 0f,
    val peak: Float = 0f,
    /** 0 pending, 1 done, 2 could not be read */
    val analysed: Int = 0,
    val overview: ByteArray? = null,
    val rating: Int = 0,
    val plays: Int = 0,
    val playedAt: Long = 0,
    /** Tidied "artist title": two files of the same song share it. */
    val match: String = "",
) {
    override fun equals(other: Any?) = other is Track && other.id == id && other.uri == uri && other.title == title &&
        other.artist == artist && other.album == album && other.genre == genre && other.folder == folder &&
        other.bpm == bpm && other.steady == steady && other.key == key && other.analysed == analysed &&
        other.rating == rating && other.plays == plays && other.playedAt == playedAt && other.durationMs == durationMs &&
        other.size == size && other.lufs == lufs && other.art == art &&
        (other.overview == null && overview == null || other.overview != null && overview != null && other.overview.contentEquals(overview))

    override fun hashCode() = 31 * id.hashCode() + uri.hashCode()

    fun with(
        id: Long = this.id, uri: String = this.uri, title: String = this.title, artist: String = this.artist, album: String = this.album,
        genre: String = this.genre, folder: String = this.folder, art: String = this.art, durationMs: Long = this.durationMs,
        size: Long = this.size, modifiedAt: Long = this.modifiedAt, analysed: Int = this.analysed, match: String = this.match,
    ) = Track(
        id, uri, source, title, artist, album, genre, folder, art, durationMs, size, addedAt, modifiedAt, bpm, steady, key,
        lufs, peak, analysed, overview, rating, plays, playedAt, match,
    )
}

/** Slot -1 is the main cue. [loopEnd] above zero makes it a stored loop. */
@Entity(
    tableName = "cues", primaryKeys = ["trackId", "slot"],
    foreignKeys = [ForeignKey(entity = Track::class, parentColumns = ["id"], childColumns = ["trackId"], onDelete = ForeignKey.CASCADE)],
)
data class Cue(val trackId: Long, val slot: Int, val frame: Double, val loopEnd: Double = 0.0, val name: String = "", val colour: Int = 0)

@Entity(tableName = "playlists")
data class Playlist(@PrimaryKey(autoGenerate = true) val id: Long = 0, val name: String, val createdAt: Long)

@Entity(
    tableName = "playlist_tracks", indices = [Index("playlistId"), Index("trackId")],
    foreignKeys = [
        ForeignKey(entity = Playlist::class, parentColumns = ["id"], childColumns = ["playlistId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = Track::class, parentColumns = ["id"], childColumns = ["trackId"], onDelete = ForeignKey.CASCADE),
    ],
)
data class PlaylistTrack(@PrimaryKey(autoGenerate = true) val id: Long = 0, val playlistId: Long, val trackId: Long, val position: Int)

data class PlaylistInfo(val id: Long, val name: String, val tracks: Int, val durationMs: Long)

@Entity(
    tableName = "history", indices = [Index("trackId"), Index("playedAt")],
    foreignKeys = [ForeignKey(entity = Track::class, parentColumns = ["id"], childColumns = ["trackId"], onDelete = ForeignKey.CASCADE)],
)
data class Played(@PrimaryKey(autoGenerate = true) val id: Long = 0, val trackId: Long, val playedAt: Long, val deck: Int)

@Entity(tableName = "pads")
data class Pad(
    @PrimaryKey val slot: Int, val uri: String, val name: String,
    /** 0 one-shot, 1 while held, 2 loop */
    val mode: Int = 0, val gain: Float = 1f, val bpm: Float = 0f,
)

@Entity(tableName = "recordings")
data class Recording(
    @PrimaryKey(autoGenerate = true) val id: Long = 0, val uri: String, val name: String, val startedAt: Long,
    val durationMs: Long, val size: Long, /** "ms<TAB>title<TAB>artist" per line */ val tracklist: String,
)

@Dao
interface TrackDao {
    @Query("SELECT * FROM tracks") fun all(): Flow<List<Track>>
    @Query("SELECT * FROM tracks WHERE id = :id") suspend fun get(id: Long): Track?
    @Query("SELECT * FROM tracks WHERE uri = :uri") suspend fun byUri(uri: String): Track?
    @Query("SELECT * FROM tracks WHERE source = :source") suspend fun bySource(source: Int): List<Track>
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insert(tracks: List<Track>): List<Long>
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insert(track: Track): Long
    @Update suspend fun update(tracks: List<Track>)
    @Query("DELETE FROM tracks WHERE id IN (:ids)") suspend fun delete(ids: List<Long>)
    @Query("SELECT * FROM tracks WHERE analysed = 0 AND source != 3 ORDER BY playedAt DESC, addedAt DESC LIMIT :n") suspend fun pending(n: Int): List<Track>
    @Query("SELECT COUNT(*) FROM tracks WHERE analysed = 0 AND source != 3") fun pendingCount(): Flow<Int>
    @Query("UPDATE tracks SET analysed = 0 WHERE analysed != 0") suspend fun forgetAnalysis()
    @Query(
        "UPDATE tracks SET bpm = :bpm, steady = :steady, `key` = :key, lufs = :lufs, peak = :peak, analysed = 1, overview = :overview, " +
            "durationMs = CASE WHEN durationMs > 0 THEN durationMs ELSE :durationMs END WHERE id = :id",
    )
    suspend fun analysed(id: Long, bpm: Float, steady: Boolean, key: Int, lufs: Float, peak: Float, overview: ByteArray, durationMs: Long)
    @Query("UPDATE tracks SET analysed = 2 WHERE id = :id") suspend fun unreadable(id: Long)
    @Query("UPDATE tracks SET rating = :rating WHERE id = :id") suspend fun rate(id: Long, rating: Int)
    @Query("UPDATE tracks SET plays = plays + 1, playedAt = :at WHERE id = :id") suspend fun played(id: Long, at: Long)
}

@Dao
interface CueDao {
    @Query("SELECT * FROM cues WHERE trackId = :id") suspend fun of(id: Long): List<Cue>
    @Upsert suspend fun put(cue: Cue)
    @Query("DELETE FROM cues WHERE trackId = :id AND slot = :slot") suspend fun remove(id: Long, slot: Int)
}

@Dao
interface ListDao {
    @Query(
        "SELECT p.id, p.name, COUNT(t.id) AS tracks, COALESCE(SUM(t.durationMs), 0) AS durationMs FROM playlists p " +
            "LEFT JOIN playlist_tracks pt ON pt.playlistId = p.id LEFT JOIN tracks t ON t.id = pt.trackId GROUP BY p.id ORDER BY p.name COLLATE NOCASE",
    )
    fun playlists(): Flow<List<PlaylistInfo>>
    @Query("SELECT trackId FROM playlist_tracks WHERE playlistId = :id ORDER BY position, id") fun trackIds(id: Long): Flow<List<Long>>
    @Insert suspend fun create(p: Playlist): Long
    @Query("UPDATE playlists SET name = :name WHERE id = :id") suspend fun rename(id: Long, name: String)
    @Query("DELETE FROM playlists WHERE id = :id") suspend fun delete(id: Long)
    @Query("SELECT COALESCE(MAX(position), -1) + 1 FROM playlist_tracks WHERE playlistId = :id") suspend fun next(id: Long): Int
    @Insert suspend fun add(rows: List<PlaylistTrack>)
    @Query("DELETE FROM playlist_tracks WHERE playlistId = :id AND trackId = :track") suspend fun remove(id: Long, track: Long)

    @Transaction
    suspend fun append(playlist: Long, tracks: List<Long>) {
        val at = next(playlist)
        add(tracks.mapIndexed { i, t -> PlaylistTrack(playlistId = playlist, trackId = t, position = at + i) })
    }

    /** Rewrites the running order of a playlist. */
    @Transaction
    suspend fun arrange(playlist: Long, tracks: List<Long>) {
        empty(playlist)
        add(tracks.mapIndexed { i, t -> PlaylistTrack(playlistId = playlist, trackId = t, position = i) })
    }

    @Query("DELETE FROM playlist_tracks WHERE playlistId = :id") suspend fun empty(id: Long)

    @Insert suspend fun log(p: Played)
    @Query("SELECT * FROM history ORDER BY playedAt DESC LIMIT 500") fun history(): Flow<List<Played>>
    @Query("DELETE FROM history") suspend fun clearHistory()
}

@Dao
interface PadDao {
    @Query("SELECT * FROM pads") suspend fun all(): List<Pad>
    @Upsert suspend fun put(pad: Pad)
    @Upsert suspend fun put(pads: List<Pad>)
    @Query("DELETE FROM pads WHERE slot = :slot") suspend fun remove(slot: Int)
}

@Dao
interface RecordingDao {
    @Query("SELECT * FROM recordings ORDER BY startedAt DESC") fun all(): Flow<List<Recording>>
    @Insert suspend fun add(r: Recording): Long
    @Query("DELETE FROM recordings WHERE id = :id") suspend fun remove(id: Long)
}

@Database(
    entities = [Track::class, Cue::class, Playlist::class, PlaylistTrack::class, Played::class, Pad::class, Recording::class],
    version = 2, exportSchema = true,
)
abstract class Db : RoomDatabase() {
    abstract fun tracks(): TrackDao
    abstract fun cues(): CueDao
    abstract fun lists(): ListDao
    abstract fun pads(): PadDao
    abstract fun recordings(): RecordingDao

    companion object {
        fun open(context: Context) = Room.databaseBuilder(context, Db::class.java, "rille.db").addMigrations(BETTER_GRIDS).build()

        /** 1.2.0 measures the beat more finely, so every track is measured again. Some factory sounds changed format. */
        private val BETTER_GRIDS = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("UPDATE tracks SET analysed = 0 WHERE analysed = 1")
                for (name in listOf("01-horn", "02-siren", "04-riser", "05-drop", "06-impact", "15-crash"))
                    db.execSQL("UPDATE pads SET uri = 'asset:kit/$name.mp3' WHERE uri = 'asset:kit/$name.flac'")
            }
        }
    }
}
