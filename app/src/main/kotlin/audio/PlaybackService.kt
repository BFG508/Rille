package app.rille.dj.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.core.content.ContextCompat
import app.rille.dj.MainActivity
import app.rille.dj.R
import app.rille.dj.RilleApp
import app.rille.dj.data.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Asks other apps for silence and hands it back. */
class Focus(context: Context, private val console: Console) : AudioManager.OnAudioFocusChangeListener {
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var held = false
    private var resume = emptyList<Deck>()

    private val request = if (Build.VERSION.SDK_INT >= 26) {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener(this)
            .build()
    } else {
        null
    }

    @Suppress("DEPRECATION")
    fun take() {
        if (held || console.settings.shareAudio) return
        val r = if (Build.VERSION.SDK_INT >= 26) audio.requestAudioFocus(request!!) else audio.requestAudioFocus(this, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        held = r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    @Suppress("DEPRECATION")
    fun give() {
        if (!held) return
        held = false
        if (Build.VERSION.SDK_INT >= 26) audio.abandonAudioFocusRequest(request!!) else audio.abandonAudioFocus(this)
    }

    override fun onAudioFocusChange(change: Int) {
        when (change) {
            // Calls and alarms: stop, then pick up where we were.
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                resume = console.decks.filter { it.playing }
                console.stopAll()
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                held = false
                resume = emptyList()
                console.stopAll()
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (!console.settings.shareAudio) resume.forEach { it.play() }
                resume = emptyList()
            }
            // A notification ping is no reason to touch the mix.
            else -> Unit
        }
    }
}

/** Keeps the music alive with the screen off and puts it on the lock screen. */
class PlaybackService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var session: MediaSession
    private lateinit var app: RilleApp
    private var wake: PowerManager.WakeLock? = null
    private var foreground = false
    private var lastStartId = 0

    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (app.settings.pauseOnUnplug) app.console.stopAll()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        app = application as RilleApp
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL, getString(R.string.channel_playback), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        session = MediaSession(this, "Rille").apply {
            @Suppress("DEPRECATION")
            setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = resume()
                override fun onPause() = halt()
                override fun onSkipToNext() = app.console.automix.mixNow()
                override fun onStop() = halt()
            })
            setSessionActivity(open())
            isActive = true
        }
        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rille:playback").apply { setReferenceCounted(false) }
        ContextCompat.registerReceiver(this, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
        running = true
        if (!show(null, null, true)) {
            stopSelf()
            return
        }
        scope.launch {
            snapshotFlow { Triple(audible()?.track, app.console.audible, app.console.recorder.rolling) }.collectLatest { (track, playing, rolling) ->
                publish(track, playing)
                show(track, null, playing)
                track?.let { t -> app.artwork.of(t, 320)?.asAndroidBitmap()?.let { show(t, it, playing) } }
                if (playing || rolling) {
                    @Suppress("WakelockTimeout")
                    wake?.acquire()
                } else {
                    wake?.release()
                    delay(3 * 60_000L)
                    app.console.onIdle()
                    stopSelfResult(lastStartId)
                }
            }
        }
    }

    private var stoppedByUs = emptyList<Deck>()

    private fun halt() {
        stoppedByUs = app.console.decks.filter { it.playing }
        app.console.stopAll()
    }

    private fun resume() {
        (stoppedByUs.ifEmpty { listOfNotNull(app.console.decks.firstOrNull { it.loaded }) }).forEach { it.play() }
        stoppedByUs = emptyList()
    }

    private fun audible(): Deck? {
        val x = app.console.mixer.crossfader
        return app.console.decks.filter { it.playing }.maxByOrNull { it.fader + it.side * x } ?: app.console.decks.firstOrNull { it.loaded }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            TOGGLE -> if (app.console.audible) halt() else resume()
            MIX -> app.console.automix.mixNow()
        }
        return START_NOT_STICKY
    }

    private fun immutableFlag() = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0

    private fun open(): PendingIntent =
        PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag())

    private fun action(name: String, code: Int): PendingIntent =
        PendingIntent.getService(this, code, Intent(this, PlaybackService::class.java).setAction(name), PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag())

    private fun publish(track: Track?, playing: Boolean) {
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_STOP)
                .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (playing) 1f else 0f)
                .build(),
        )
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, track?.title ?: getString(R.string.app_name))
                .putString(MediaMetadata.METADATA_KEY_ARTIST, track?.artist.orEmpty())
                .putLong(MediaMetadata.METADATA_KEY_DURATION, track?.durationMs ?: 0L)
                .build(),
        )
    }

    private fun show(track: Track?, art: Bitmap?, playing: Boolean): Boolean {
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        fun add(icon: Int, label: Int, intent: PendingIntent) {
            @Suppress("DEPRECATION")
            b.addAction(if (Build.VERSION.SDK_INT >= 23) Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, icon), getString(label), intent).build() else Notification.Action.Builder(icon, getString(label), intent).build())
        }
        b.setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(track?.title ?: getString(R.string.app_name))
            .setContentText(track?.artist.orEmpty())
            .setContentIntent(open())
            .setOngoing(playing)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setColor(0xFFFF6A3D.toInt())
        if (art != null) b.setLargeIcon(art)
        if (playing) add(R.drawable.ic_pause, R.string.pause, action(TOGGLE, 1)) else add(R.drawable.ic_play, R.string.play, action(TOGGLE, 1))
        add(R.drawable.ic_mix, R.string.mix_now, action(MIX, 2))
        b.style = Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1)
        val notification = b.build()
        if (!foreground) {
            return try {
                if (Build.VERSION.SDK_INT >= 29) startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) else startForeground(1, notification)
                foreground = true
                true
            } catch (_: IllegalStateException) {
                false
            }
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(1, notification)
        return true
    }

    override fun onDestroy() {
        running = false
        foreground = false
        scope.cancel()
        runCatching { unregisterReceiver(noisy) }
        session.release()
        wake?.release()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!app.console.audible && !app.console.recorder.rolling) stopSelf()
    }

    companion object {
        private const val CHANNEL = "playback"
        private const val TOGGLE = "toggle"
        private const val MIX = "mix"
        @Volatile private var running = false

        fun start(context: Context) {
            if (running) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, PlaybackService::class.java))
            } catch (_: IllegalStateException) {
                // Not allowed right now (app in the background); playback itself does not depend on it.
            }
        }
    }
}
