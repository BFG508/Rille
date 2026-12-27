package app.rille.dj

import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.content.ContentValues
import android.os.Build
import android.provider.MediaStore
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.rille.dj.audio.Deck
import app.rille.dj.audio.Effect
import app.rille.dj.audio.EngineFrame
import app.rille.dj.audio.MixStyle
import app.rille.dj.audio.Piano
import app.rille.dj.audio.Stage
import app.rille.dj.data.Cue
import app.rille.dj.data.Recording
import app.rille.dj.data.Source
import app.rille.dj.data.Track
import app.rille.dj.Act
import app.rille.dj.Target
import java.io.File
import kotlin.math.abs
import kotlin.math.round
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Drives the real console on a real device: engine, database, files and automatic mixing together. */
@RunWith(AndroidJUnit4::class)
class StageTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RilleApp
    private val console = app.console
    private val a = console.decks[0]
    private val b = console.decks[1]
    private lateinit var screen: ActivityScenario<MainActivity>

    private fun <T> main(block: suspend () -> T): T = runBlocking(Dispatchers.Main) { block() }

    private fun until(what: String, seconds: Double = 12.0, test: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + (seconds * 1000).toLong()
        while (!main { test() }) {
            assertTrue("$what: still waiting after $seconds s", SystemClock.elapsedRealtime() < end)
            Thread.sleep(25)
        }
    }

    private fun wait(seconds: Double) = Thread.sleep((seconds * 1000).toLong())

    private fun tracks(): List<Track> = app.library.catalogue.value.tracks.sortedBy { it.id }
    private fun demo(n: Int) = tracks().filter { it.source == Source.DEMO }[n]

    private fun at(d: Deck): Double = main {
        console.frame.refresh()
        console.frame.position(d.index)
    }

    /** Distance between two decks in beats, folded to the nearest bar. */
    private fun apart(x: Deck, y: Deck): Double = main {
        console.frame.refresh()
        val d = x.grid!!.beatAt(console.frame.position(x.index)) - y.grid!!.beatAt(console.frame.position(y.index))
        d - round(d / 4) * 4
    }

    private fun load(d: Deck, t: Track) {
        main { d.load(t) }
        until("deck ${d.letter} ready", 60.0) { d.stage == Stage.Ready }
    }

    private fun both() {
        load(a, demo(0))
        load(b, demo(1))
    }

    @Before
    fun quiet() {
        screen = ActivityScenario.launch(MainActivity::class.java)
        until("demos", 30.0) { app.library.catalogue.value.tracks.count { it.source == Source.DEMO } == 2 }
        main {
            app.settings.welcomed = true
            app.settings.mixBeats = 16
            app.settings.brakeSec = 0f
            app.settings.startSec = 0f
            console.decks.forEach { it.ramps() }
            app.analyses.pause()
            if (console.automix.auto) console.automix.toggleAuto()
            console.automix.cancel()
            console.automix.queue.clear()
            console.stopAll()
            console.mixer.moveCrossfader(0f)
            for (d in console.decks) {
                d.flattenEq()
                d.moveFader(1f)
                if (!d.synced) d.toggleSync()
            }
            for (e in console.effects) {
                e.latch(false)
                e.hold(false)
            }
        }
        until("silence") { console.decks.none { it.playing } }
    }

    @After
    fun close() {
        main { console.stopAll() }
        screen.close()
    }

    @Test
    fun playsAtTheRightSpeed() {
        load(a, demo(0))
        main { a.play() }
        until("playing") { a.playing }
        wait(0.4)
        val t0 = SystemClock.elapsedRealtimeNanos()
        val p0 = at(a)
        wait(2.0)
        val heard = (at(a) - p0) / a.sampleRate
        val took = (SystemClock.elapsedRealtimeNanos() - t0) * 1e-9
        assertEquals("seconds of music per second", 1.0, heard / took, 0.05)
        assertTrue("level", main { console.frame.masterL } > 0.01f)
        main { a.pause() }
        until("paused") { !a.playing }
    }

    @Test
    fun syncLinesUpBars() {
        both()
        main { a.play() }
        wait(1.3)
        main { b.play() }
        until("both playing") { a.playing && b.playing }
        wait(1.0)
        for (i in 1..5) {
            assertEquals("bars apart", 0.0, apart(a, b), 0.004)
            wait(0.3)
        }
        // The follower holds on while the leader changes speed, and through a jump and a seek.
        main { console.decks.first { it.leader }.changeTempo(0.05f) }
        wait(0.6)
        assertEquals("after a tempo change", 0.0, apart(a, b), 0.004)
        assertEquals("same tempo", a.bpm, b.bpm, 0.02f)
        main { b.jump(16.0) }
        wait(0.6)
        assertEquals("after a beat jump", 0.0, apart(a, b), 0.004)
        main { b.seek(at0(60.37), bars = true) }
        wait(0.8)
        assertEquals("after a seek", 0.0, apart(a, b), 0.004)
    }

    private fun at0(seconds: Double) = seconds * 44100

    @Test
    fun playPressedWhileOpening() {
        main {
            a.eject()
            a.load(demo(0))
            a.toggle()
        }
        until("starts by itself", 20.0) { a.playing }
    }

    @Test
    fun loopsRepeatExactly() {
        load(a, demo(0))
        main {
            a.seek(at0(30.0))
            a.play()
        }
        wait(0.5)
        main { a.loop(1.0) }
        until("looping") { a.looping }
        val (i, o) = main { console.frame.loopIn(0) to console.frame.loopOut(0) }
        assertEquals("one beat", 1.0, a.grid!!.beatAt(o) - a.grid!!.beatAt(i), 0.001)
        // The nearest beat may still be a moment ahead.
        until("reaches the loop") { console.frame.position(0) >= i }
        repeat(30) {
            val p = at(a)
            // The seam is a short crossfade that ends exactly on the loop point, so it starts a few milliseconds before.
            assertTrue("inside the loop: $i $p $o", p >= i - a.sampleRate * 0.01 && p <= o + 1)
            wait(0.05)
        }
        main { a.loopScale(4.0) }
        until("four beats") { abs(a.loopBeats - 4) < 0.01 }
        main { a.loopToggle() }
        until("out") { !a.looping }
        wait(2.5)
        assertTrue("moves on", at(a) > o)
        main { a.loopToggle() }
        until("back in") { a.looping }
        main { a.loopToggle() }
        until("out again") { !a.looping }

        // A roll gives the track back where it would have been: the other deck keeps the time.
        load(b, demo(1))
        main { b.play() }
        until("both") { a.playing && b.playing }
        wait(0.8)
        main { a.roll(0.5) }
        until("rolling") { a.rolling }
        wait(1.2)
        main { a.rollEnd() }
        until("rolled out") { !a.rolling }
        wait(0.2)
        assertEquals("track went on underneath", 0.0, apart(a, b), 0.01)
    }

    @Test
    fun cuesJumpAndPersist() {
        load(a, demo(0))
        main {
            for (s in 0 until Deck.CUES) a.cueDelete(s)
            a.seek(at0(20.0))
        }
        wait(0.3)
        main { a.cuePress(2) }
        val set = main { a.cues[2]!!.frame }
        assertEquals("on a beat", 0.0, a.grid!!.beatAt(set).let { it - round(it) }, 0.001)
        main {
            a.seek(at0(70.0))
        }
        wait(0.3)
        main {
            // Even with a slow brake set, letting go of a cue stops dead.
            app.settings.brakeSec = 0.8f
            a.ramps()
            a.cuePress(2)
        }
        until("auditioning") { a.playing }
        wait(0.4)
        main { a.cueRelease(2) }
        until("stops on release") { !a.playing }
        wait(0.2)
        assertEquals("back on the cue", set, at(a), 2.0)
        main {
            app.settings.brakeSec = 0f
            a.ramps()
            a.play()
        }
        wait(3.0)
        main { a.cuePress(2) }
        wait(0.3)
        assertEquals("jumped", set / a.sampleRate, at(a) / a.sampleRate, 1.2)
        val id = a.track!!.id
        until("stored") { runBlocking(Dispatchers.IO) { app.db.cues().of(id) }.any { it.slot == 2 } }
        load(a, demo(0))
        assertEquals("still there after loading again", set, main { a.cues[2]!!.frame }, 0.001)
        main { a.cueDelete(2) }
        main { a.cueParts { "$it" } }
        assertTrue("parts marked", main { a.cues.count { it != null } } >= 3)
        main { for (s in 0 until Deck.CUES) a.cueDelete(s) }
    }

    @Test
    fun platterTricks() {
        both()
        main {
            a.seek(at0(40.0))
            a.play()
        }
        wait(0.5)
        val from = at(a)
        main { a.grab() }
        until("under the hand") { a.scratching }
        // A slow pull of half a second of record, 60 touches a second.
        repeat(45) { i ->
            main { a.drag(System.nanoTime(), -22050.0 * (i + 1) / 45) }
            Thread.sleep(16)
        }
        wait(0.15)
        assertEquals("follows the hand", -0.5, (at(a) - from) / a.sampleRate, 0.12)
        main { a.letGo() }
        until("let go") { !a.scratching }
        wait(0.4)
        assertTrue("still playing", main { a.playing })

        main { a.reverse(true) }
        wait(0.3)
        val r = at(a)
        wait(0.5)
        assertTrue("backwards", at(a) < r)
        main { a.reverse(false) }
        main { b.play() }
        until("both") { a.playing && b.playing }
        wait(0.8)
        main { a.censor(true) }
        wait(0.8)
        main { a.censor(false) }
        wait(0.3)
        assertEquals("censor returns to time", 0.0, apart(a, b), 0.01)
        main { b.pause() }
        main { a.brake() }
        until("brakes to a stop", 4.0) { !a.playing }
        main { a.play() }
        wait(0.5)
        main { a.spinback() }
        until("spins back and stops", 5.0) { !a.playing }
    }

    private fun recordings(): List<Recording> = runBlocking(Dispatchers.IO) { app.db.recordings().all().first() }

    private fun record(format: Int, mime: String) {
        app.settings.recordFormat = format
        both()
        main { a.play() }
        wait(0.6)
        val known = recordings().map { it.id }
        main { console.recorder.toggle() }
        until("recording") { console.recorder.rolling && console.recorder.seconds >= 1 }
        main { b.play() }
        until("six seconds", 14.0) { console.recorder.seconds >= 6 }
        main { console.recorder.toggle() }
        until("written", 15.0) { recordings().any { it.id !in known } }
        assertTrue("no failure", !console.recorder.failed)
        val r = recordings().first { it.id !in known }
        val x = MediaExtractor()
        x.setDataSource(app, Uri.parse(r.uri), null)
        val f = x.getTrackFormat(0)
        assertEquals(mime, f.getString(MediaFormat.KEY_MIME))
        assertEquals("length", 6.4, f.getLong(MediaFormat.KEY_DURATION) / 1e6, 1.0)
        assertEquals("stereo", 2, f.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
        x.release()
        // Only what was on air at the start: the second track has not been heard for long enough to count.
        assertEquals("tracklist", 1, r.tracklist.lines().size)
        Log.i("StageTest", "take ${r.uri} ${r.size} bytes")
        if (InstrumentationRegistry.getArguments().getString("keep") == null) main { console.recorder.delete(r) }
    }

    @Test
    fun recordsWav() = record(0, "audio/raw")

    @Test
    fun recordsM4a() = record(1, "audio/mp4a-latm")

    private fun transition(style: MixStyle) {
        app.settings.mixStyle = style.ordinal
        both()
        main {
            console.mixer.moveCrossfader(-1f)
            a.moveFader(0.8f)
            a.seek(at0(60.0))
            a.play()
        }
        wait(0.6)
        main { console.automix.mixNow() }
        until("$style: B comes in") { b.playing }
        if (style != MixStyle.Echo) {
            wait(0.8)
            if (a.playing) assertEquals("$style: bars apart while both sound", 0.0, apart(a, b), 0.004)
        }
        until("$style: done", 25.0) { console.automix.progress < 0 }
        until("$style: A stops", 2.0) { !a.playing && b.playing }
        assertEquals("$style: crossfader", 1f, console.mixer.crossfader, 0.001f)
        assertEquals("$style: same level as before", 0.8f, b.fader, 0.001f)
        assertEquals("$style: bass back", 0f, b.low, 0.001f)
        assertEquals("$style: filter open", 0f, b.filter, 0.001f)
        assertTrue("$style: effect off", !console.effects[0].on)
    }

    @Test
    fun mixesByBlend() = transition(MixStyle.Blend)

    @Test
    fun mixesByFilter() = transition(MixStyle.Filter)

    @Test
    fun mixesByEcho() = transition(MixStyle.Echo)

    @Test
    fun mixesByCut() = transition(MixStyle.Cut)

    @Test
    fun handsOnStopsTheAutomaticMix() {
        app.settings.mixStyle = MixStyle.Blend.ordinal
        both()
        main {
            console.mixer.moveCrossfader(-1f)
            a.seek(at0(60.0))
            a.play()
        }
        wait(0.5)
        main { console.automix.mixNow() }
        until("under way") { console.automix.progress > 0.15f }
        main { console.mixer.moveCrossfader(0.4f) }
        until("steps aside", 3.0) { console.automix.progress < 0 }
        wait(0.5)
        assertEquals("crossfader where the hand left it", 0.4f, console.mixer.crossfader, 0.001f)
        assertTrue("both still playing", main { a.playing && b.playing })
    }

    @Test
    fun playsAQueue() {
        app.settings.mixStyle = MixStyle.Blend.ordinal
        load(a, demo(0))
        main {
            b.eject()
            a.play()
        }
        until("first one plays") { a.playing }
        main {
            console.automix.enqueue(demo(1))
            console.automix.toggleAuto()
        }
        until("next one waiting", 40.0) { b.stage == Stage.Ready && b.track?.id == demo(1).id }
        main { a.seek(a.grid!!.frameAt(a.grid!!.beatAt(console.frame.total(0)) - 26)) }
        until("next one comes in", 25.0) { b.playing }
        until("and stays", 25.0) { !a.playing }
        // The deck that is free takes whatever fits best.
        until("a third is chosen", 60.0) { a.stage == Stage.Ready && a.track?.id != demo(0).id || tracks().size < 3 }
        until("glides back to its own tempo", 75.0) { abs(b.tempo) < 0.0005f }
        main { console.automix.toggleAuto() }
    }

    @Test
    fun mixingTwiceMovesOn() {
        if (tracks().size < 3) return
        app.settings.mixStyle = MixStyle.Cut.ordinal
        both()
        main {
            console.mixer.moveCrossfader(-1f)
            a.play()
        }
        wait(0.5)
        main { console.automix.mixNow() }
        until("first mix", 20.0) { console.automix.progress < 0 && b.playing && !a.playing }
        main { console.automix.mixNow() }
        until("a new track, not the one before", 60.0) { a.track?.id != demo(0).id && a.playing }
        until("second mix", 40.0) { console.automix.progress < 0 }
    }

    @Test
    fun samplerPads() {
        until("kit loaded") { console.sampler.pads.count { it != null } >= 24 }
        until("sounds") {
            console.sampler.down(8)
            console.sampler.active != 0L
        }
        until("one shot ends by itself", 5.0) { console.sampler.active == 0L }
        wait(2.0)
        main { console.sampler.down(19) }
        until("loop runs") { console.sampler.active and (1L shl 19) != 0L }
        wait(3.0)
        assertTrue("still running", console.sampler.active and (1L shl 19) != 0L)
        main { console.sampler.down(19) }
        until("second touch stops it", 5.0) { console.sampler.active == 0L }
    }

    @Test
    fun pianoPlays() {
        val piano = console.piano
        for (sound in 0 until Piano.SOUNDS) {
            main {
                piano.choose(sound)
                for (n in intArrayOf(60, 64, 67)) piano.down(n, 0.9f)
            }
            until("sound $sound is heard") { console.frame.masterL > 0.02f }
            main { for (n in intArrayOf(60, 64, 67)) piano.up(n) }
            assertTrue(piano.held.isEmpty())
            until("sound $sound ends", 5.0) { console.frame.masterL < 0.002f }
        }
        main {
            piano.pedal(true)
            piano.choose(2)
            piano.down(60, 0.9f)
            piano.up(60)
        }
        wait(1.0)
        assertTrue("the pedal holds it", console.frame.masterL > 0.02f)
        main { piano.pedal(false) }
        until("and lets it go", 3.0) { console.frame.masterL < 0.002f }
        main { piano.choose(0) }
    }

    @Test
    fun everyEffectStaysInBounds() {
        load(a, demo(0))
        main {
            a.seek(at0(60.0))
            a.play()
        }
        val fx = console.effects[0]
        val masked = fx.routing
        for (type in 0 until Effect.COUNT) for (x in floatArrayOf(0f, 1f)) {
            main {
                fx.choose(type)
                fx.move(x, 1f)
                fx.hold(true)
            }
            repeat(8) {
                wait(0.05)
                val l = main { console.frame.refresh(); console.frame.masterL }
                assertTrue("effect $type at $x: level $l", l.isFinite() && l < 1.05f)
            }
            main { fx.hold(false) }
        }
        main { fx.choose(Effect.ECHO) }
        assertEquals(masked, fx.routing)
        wait(1.0)
        val l = main { console.frame.refresh(); console.frame.masterL }
        assertTrue("sound comes back: $l", l.isFinite() && l > 0.001f)
    }

    @Test
    fun previewIsSeparate() {
        load(a, demo(0))
        main { console.preview.toggle(demo(1)) }
        until("sounds") { console.preview.sounding }
        assertTrue("decks untouched", main { console.decks.none { it.playing } })
        main { console.preview.toggle(demo(1)) }
        until("stops") { !console.preview.sounding }
    }

    @Test
    fun fourDecksInTime() {
        app.settings.fourDecks = true
        val c = console.decks[2]
        val d = console.decks[3]
        try {
            both()
            load(c, demo(1))
            load(d, demo(0))
            for (x in listOf(a, b, c, d)) {
                main {
                    x.seek(at0(30.0 + x.index * 7))
                    x.play()
                }
                wait(0.37)
            }
            until("all playing") { console.decks.all { it.playing } }
            wait(0.8)
            for (x in listOf(b, c, d)) assertEquals("deck ${x.letter}", 0.0, apart(a, x), 0.004)
            assertEquals("no dropouts of its own making", 1, main { console.frame.refresh(); console.decks.count { it.leader } })
        } finally {
            main {
                c.eject()
                d.eject()
                app.settings.fourDecks = false
            }
        }
    }

    @Test
    fun findsTheDecksAsTheyWere() {
        both()
        val stored = app.settings.lastDecks
        assertEquals(listOf(demo(0).id, demo(1).id), stored.split(',').take(2).map { it.toLong() })
        main {
            a.eject()
            b.eject()
            app.settings.lastDecks = stored
            console.recall()
        }
        until("both back") { a.stage == Stage.Ready && b.stage == Stage.Ready }
        assertEquals(demo(1).id, b.track!!.id)
        assertTrue("stopped", main { !a.playing && !b.playing })
    }

    @Test
    fun opensFilesFromOtherApps() {
        val copy = File(app.cacheDir, "Prueba - Archivo de fuera.mp3")
        app.assets.open("demo/counterpoint.mp3").use { i -> copy.outputStream().use { i.copyTo(it) } }
        var imported: Track? = null
        try {
            val t = main { app.library.import(Uri.fromFile(copy)) }
            imported = t
            assertNotNull(t)
            assertEquals("size", copy.length(), t!!.size)
            val again = main { app.library.import(Uri.fromFile(copy)) }
            assertEquals("not copied twice", t.id, again!!.id)
            copy.delete()
            load(a, t)
            assertTrue("measured", a.track!!.bpm > 0)
        } finally {
            copy.delete()
            main { a.eject() }
            imported?.let { t ->
                runBlocking(Dispatchers.IO) { app.db.tracks().delete(listOf(t.id)) }
                Uri.parse(t.uri).path?.let { File(it).delete() }
            }
        }
    }

    /** Moving or renaming a file gives it a new address: cues and playlists must follow it. */
    @Test
    fun movedFilesKeepTheirCues() {
        if (Build.VERSION.SDK_INT < 30) return
        val media = app.contentResolver
        fun publish(name: String, folder: String): Uri {
            val row = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, name)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/mpeg")
                put(MediaStore.Audio.Media.RELATIVE_PATH, "Music/$folder")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val uri = media.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), row)!!
            media.openOutputStream(uri)!!.use { o -> app.assets.open("demo/counterpoint.mp3").use { it.copyTo(o) } }
            media.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
            return uri
        }
        fun row(uri: Uri): Track? = runBlocking { app.library.scan(); app.db.tracks().bySource(Source.DEVICE).firstOrNull { it.uri.substringAfterLast('/') == uri.lastPathSegment } }
        val first = publish("before the move.mp3", "Before")
        var second: Uri? = null
        try {
            val old = row(first)!!
            runBlocking { app.db.cues().put(Cue(old.id, 2, 12_345.0, name = "kept")) }
            media.delete(first, null, null)
            second = publish("after the move.mp3", "After")
            val now = row(second)!!
            assertEquals("same row", old.id, now.id)
            assertEquals("After", now.folder)
            assertEquals("kept", runBlocking { app.db.cues().of(now.id) }.single { it.slot == 2 }.name)
        } finally {
            runCatching { media.delete(first, null, null) }
            second?.let { media.delete(it, null, null) }
            runBlocking { app.library.scan() }
        }
    }

    @Test
    fun controllersLearnAndPlay() {
        load(a, demo(0))
        val midi = app.midi
        val kept = app.settings.midiMap
        try {
            main {
                midi.learning = Target(Act.Play, 0)
                midi.handle(0x90, 11, 127)
                midi.handle(0x80, 11, 0)
            }
            assertEquals("learnt", null, main { midi.learning })
            main { midi.handle(0x90, 11, 127) }
            until("button plays") { a.playing }
            main {
                midi.learning = Target(Act.Crossfader, 0)
                midi.handle(0xb0, 20, 64)
                // Passing the centre picks the crossfader up; from there it follows.
                for (v in 60..127 step 3) midi.handle(0xb0, 20, v)
                midi.handle(0xb0, 20, 127)
            }
            assertEquals("fader follows", 1f, console.mixer.crossfader, 0.02f)
            main { midi.handle(0x90, 11, 127) }
            until("button stops") { !a.playing }
        } finally {
            main {
                midi.learning = null
                midi.forget(Target(Act.Play, 0))
                midi.forget(Target(Act.Crossfader, 0))
                app.settings.midiMap = kept
            }
        }
    }

    @Test
    fun keyAndTempo() {
        load(a, demo(0))
        val own = a.track!!.bpm
        try {
            main {
                if (a.synced) a.toggleSync()
                a.play()
            }
            until("on its own") { a.playing && !a.synced }
            main { a.changeBpm(own * 1.06f) }
            wait(0.5)
            assertEquals("speed", own * 1.06f, a.bpm, 0.05f)
            main { a.transpose(3) }
            wait(0.4)
            // An emulator may stall for a moment and spoil one reading. A wrong speed would spoil them all.
            val speeds = List(3) {
                val p0 = at(a)
                val t0 = SystemClock.elapsedRealtimeNanos()
                wait(1.5)
                (at(a) - p0) / a.sampleRate / ((SystemClock.elapsedRealtimeNanos() - t0) * 1e-9)
            }
            assertTrue("tempo is untouched by the key: $speeds", speeds.any { abs(it - 1.06) < 0.02 })
            assertTrue("limiter idle on one track", main { console.frame.refresh(); console.frame.limiter } > 0.7f)
            assertTrue("engine keeps up", main { console.frame.load } < 0.9f)
            assertTrue("not starving", main { !console.frame.has(0, EngineFrame.BUFFERING) })
        } finally {
            main {
                a.transpose(0)
                a.changeTempo(0f)
                if (!a.synced) a.toggleSync()
            }
        }
    }
}
