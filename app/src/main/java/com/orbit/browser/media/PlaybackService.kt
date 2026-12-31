package com.orbit.browser.media

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.orbit.browser.R
import com.orbit.browser.browser.PopupGuard
import com.orbit.browser.net.Doh
import com.orbit.browser.newpipe.NewPipeBackend
import com.orbit.browser.newpipe.NewPipeSources
import com.orbit.browser.newpipe.NpStream
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/** What to play. [page] is set when the streams came from the extractor (so a 403 can be retried). */
class PlayRequest(
    val title: String,
    val video: StreamResolver.Stream?,
    val audio: StreamResolver.Stream?,
    val muxed: Boolean,
    val audioOnly: Boolean,
    val key: String,
    val page: String? = null,
    val tier: Int = 0,
    val startMs: Long = 0L,
    val live: Boolean = false,
    /** Everything the page offered, so quality can be changed while playing. */
    val resolved: StreamResolver.Resolved? = null
) {
    companion object {
        /** The place a video's position is remembered under: its id, whatever else the address carries. */
        fun keyFor(page: String): String =
            NewPipeBackend.videoId(page)?.let { "yt_$it" } ?: ("p_" + page.hashCode())

        /** Picks the streams for the remembered quality (see [PlayerSettings]). */
        fun of(r: StreamResolver.Resolved, title: String, page: String, audioOnly: Boolean, tier: Int, startMs: Long): PlayRequest {
            val v = StreamResolver.pickVideo(r, PlayerSettings.videoHeight)
            val muxed = r.muxed || v?.hasAudio == true
            val a = if (audioOnly || !muxed) StreamResolver.pickAudio(r, PlayerSettings.audioLevel, v) else r.audio
            return PlayRequest(
                title.ifEmpty { r.title }, v, a, muxed, audioOnly,
                keyFor(page), page, tier, startMs, r.live, r
            )
        }
    }
}

/** What the media session and the notification may offer: no next / previous, a single item plays. */
@androidx.annotation.OptIn(UnstableApi::class)
private class SingleItemPlayer(p: Player) : ForwardingPlayer(p) {
    private val hidden = intArrayOf(
        Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_PREVIOUS,
        Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
    )

    override fun getAvailableCommands(): Player.Commands =
        super.getAvailableCommands().buildUpon().removeAll(*hidden).build()

    override fun isCommandAvailable(command: Int): Boolean =
        command !in hidden && super.isCommandAvailable(command)
}

/**
 * Owns the ExoPlayer, so playback survives the player screen: Home or screen-off keeps the sound
 * (video track off) with a media notification (play / pause); PiP and the screen attach to the same player.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    lateinit var player: ExoPlayer
        private set
    private var session: MediaSession? = null
    private var req: PlayRequest? = null
    private val main = Handler(Looper.getMainLooper())
    private val store by lazy { getSharedPreferences("orbit_player", MODE_PRIVATE) }
    private var ioRetries = 0

    /** Speed before a press-and-hold boost (0 = no boost running). The boost is never remembered. */
    private var holdBefore = 0f

    /** Hold the screen: 2x while held, the earlier speed again on release (as in Litube). */
    fun speedHold(on: Boolean) {
        if (on) {
            if (holdBefore != 0f) return
            holdBefore = player.playbackParameters.speed
            player.setPlaybackSpeed(HOLD_SPEED)
        } else {
            if (holdBefore == 0f) return
            val back = holdBefore
            holdBefore = 0f
            player.setPlaybackSpeed(back)
        }
    }

    private var audioOnlyMode = false

    /** True when the user asked for audio only: playback then also continues after the screen closes. */
    val audioOnly: Boolean get() = audioOnlyMode

    private var sleepAt = 0L
    private val sleepRun = Runnable {
        sleepAt = 0L
        player.pause()
    }

    /** Writes the position down every few seconds while playing, so closing or a kill loses little. */
    private val saver = object : Runnable {
        override fun run() {
            saveResume()
            main.postDelayed(this, 5_000)
        }
    }

    /** [minutes] > 0: pause after that long; 0: off; -1: pause when the video ends. */
    fun setSleepTimer(minutes: Int) {
        main.removeCallbacks(sleepRun)
        sleepAt = 0L
        player.pauseAtEndOfMediaItems = minutes < 0
        if (minutes > 0) {
            sleepAt = SystemClock.elapsedRealtime() + minutes * 60_000L
            main.postDelayed(sleepRun, minutes * 60_000L)
        }
    }

    /** Time left on the sleep timer in ms; 0 = no timer. */
    fun sleepLeftMs(): Long =
        if (sleepAt == 0L) 0L else (sleepAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L)

    val sleepAtEnd: Boolean get() = player.pauseAtEndOfMediaItems

    fun setAudioOnly(on: Boolean) {
        audioOnlyMode = on
        setVideoEnabled(!on)
    }

    /** Caption files of what is playing; drawn by [SubtitleOverlay], never by the player. */
    val subtitles: List<StreamResolver.Subtitle> get() = req?.resolved?.subtitles.orEmpty()
    val playingKey: String? get() = req?.key

    // ------------------------------------------------------------------ quality

    /** The qualities on offer for what is playing now (video sizes, or audio bitrates in audio-only mode). */
    fun qualityOptions(): List<StreamResolver.Stream> {
        val r = req?.resolved ?: return emptyList()
        return if (audioOnlyMode) r.audios else r.videos
    }

    fun currentQuality(): StreamResolver.Stream? {
        val r = req ?: return null
        return if (audioOnlyMode) r.audio else r.video
    }

    /** Switches to [s] at the same position and remembers the choice. */
    fun selectQuality(s: StreamResolver.Stream) {
        val r = req ?: return
        val res = r.resolved ?: return
        val at = player.currentPosition
        val next = if (audioOnlyMode) {
            PlayerSettings.setAudioLevel(StreamResolver.audioLevelOf(res.audios, s))
            PlayRequest(r.title, r.video, s, r.muxed, true, r.key, r.page, r.tier, at, r.live, res)
        } else {
            PlayerSettings.setVideoHeight(s.height)
            val muxed = res.muxed || s.hasAudio
            val a = if (muxed) r.audio else StreamResolver.pickAudio(res, PlayerSettings.audioLevel, s)
            PlayRequest(r.title, s, a, muxed, false, r.key, r.page, r.tier, at, r.live, res)
        }
        load(next)
    }

    // ------------------------------------------------------------------ network

    private val v4First = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val all = Doh.lookup(hostname)
            return all.filterIsInstance<Inet4Address>().ifEmpty { all }
        }
    }

    private val baseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(v4First)
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate() {
        super.onCreate()
        PlayerSettings.init(this)
        createChannel()
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setNotificationId(NOTIF_ID)
                .setChannelId(CHANNEL)
                .setChannelName(R.string.player_channel)
                .build()
        )
        player = ExoPlayer.Builder(
            this,
            DefaultRenderersFactory(this)
                .setEnableDecoderFallback(true)
                .forceEnableMediaCodecAsynchronousQueueing()
        )
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                val r = req
                val cause = error.cause
                if (r?.page != null && r.tier < 2 &&
                    cause is HttpDataSource.InvalidResponseCodeException && cause.responseCode == 403
                ) {
                    retry(r)
                    return
                }
                // A dropped connection (screen off, network change) is not the end: try the same place again.
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    player.seekToDefaultPosition()
                    player.prepare()
                    return
                }
                if (error.errorCode in 2000..2999 && ioRetries < 3) {
                    ioRetries++
                    val at = player.currentPosition
                    main.postDelayed({
                        if (player.mediaItemCount > 0) {
                            player.seekTo(at)
                            player.prepare()
                        }
                    }, 1_500L * ioRetries)
                    return
                }
                toast(getString(R.string.player_error))
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) ioRetries = 0
                if (state == Player.STATE_ENDED) req?.let { store.edit().remove(it.key).apply() }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                main.removeCallbacks(saver)
                if (isPlaying) main.postDelayed(saver, 5_000) else saveResume()
            }

            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                if (holdBefore == 0f) PlayerSettings.setSpeed(playbackParameters.speed)
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                PlayerSettings.setRepeatOne(repeatMode == Player.REPEAT_MODE_ONE)
            }
        })
        // Android 8 has no draggable bar in notifications, so jumps of 10 s sit beside play / pause.
        val jumps = listOf(
            CommandButton.Builder(CommandButton.ICON_SKIP_BACK_10)
                .setDisplayName("-10 s")
                .setPlayerCommand(Player.COMMAND_SEEK_BACK)
                .setSlots(CommandButton.SLOT_BACK)
                .build(),
            CommandButton.Builder(CommandButton.ICON_SKIP_FORWARD_10)
                .setDisplayName("+10 s")
                .setPlayerCommand(Player.COMMAND_SEEK_FORWARD)
                .setSlots(CommandButton.SLOT_FORWARD)
                .build()
        )
        val made = MediaSession.Builder(this, SingleItemPlayer(player))
            .setMediaButtonPreferences(jumps)
            .build()
        session = made
        // Nothing connects a controller here, so the session is registered by hand; without this the
        // media notification is never built and "Preparing…" stays.
        addSession(made)
        instance = this
        val cbs = ArrayList(waiting)
        waiting.clear()
        cbs.forEach { it(this) }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Started with startForegroundService(): be in the foreground at once, or the system stops the
        // sound a minute after the screen closes. Media3 then replaces this note with the media one.
        ensureForeground()
        pending?.let {
            pending = null
            load(it)
        }
        return super.onStartCommand(intent, flags, startId)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.player_channel), NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun ensureForeground() {
        try {
            val n = NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_play)
                .setContentTitle(req?.title.orEmpty().ifEmpty { getString(R.string.app_name) })
                .setContentText(getString(R.string.media_preparing))
                .setOngoing(true)
                .setSilent(true)
                .build()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIF_ID, n)
            }
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(saver)
        saveResume()
        instance = null
        session?.release()
        session = null
        player.release()
        super.onDestroy()
    }

    fun setVideoEnabled(enabled: Boolean) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !enabled).build()
    }

    fun stopPlayback() {
        main.removeCallbacks(saver)
        saveResume()
        player.stop()
        player.clearMediaItems()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Remembers the position (forgets it near the end), keyed by video. */
    private fun saveResume() {
        val r = req ?: return
        if (r.live || player.isCurrentMediaItemLive || player.mediaItemCount == 0) return
        val dur = player.duration
        if (dur <= 0) return
        val pos = player.currentPosition
        if (player.playbackState == Player.STATE_ENDED || pos > dur - 10_000) {
            store.edit().remove(r.key).apply()
        } else if (pos > 5_000) {
            store.edit().putLong(r.key, pos).apply()
        }
    }

    fun load(r: PlayRequest) {
        try {
            loadInternal(r)
        } catch (_: Throwable) {
            // Building the media source (DASH manifest, itag, delivery method) can throw; a bad
            // quality pick must show the player error, not force-close the app.
            toast(getString(R.string.player_error))
        }
    }

    private fun loadInternal(r: PlayRequest) {
        saveResume()
        req = r
        ioRetries = 0
        audioOnlyMode = r.audioOnly
        val md = MediaMetadata.Builder().setTitle(r.title.ifEmpty { null }).build()
        val v = r.video
        val a = r.audio
        val parts = ArrayList<MediaSource>()
        when {
            r.audioOnly && a != null -> parts.add(make(a, md))
            v == null && a != null -> parts.add(make(a, md))
            v != null && (r.muxed || a == null) -> parts.add(make(v, md))
            v != null && a != null -> {
                parts.add(make(v, md))
                parts.add(make(a, MediaMetadata.EMPTY))
            }
            else -> return
        }
        val source: MediaSource = if (parts.size == 1) parts[0] else MergingMediaSource(*parts.toTypedArray())
        val resume = if (r.live) 0L else if (r.startMs > 0) r.startMs else store.getLong(r.key, 0L)
        player.setMediaSource(source, if (resume > 5_000) resume else 0L)
        setVideoEnabled(!r.audioOnly)
        player.setPlaybackSpeed(PlayerSettings.speed)
        player.repeatMode = if (PlayerSettings.repeatOne) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        player.prepare()
        player.playWhenReady = true
    }

    /** A signed link was refused (403): look the page up again with another set of YouTube clients. */
    private fun retry(r: PlayRequest) {
        val page = r.page ?: return
        val at = player.currentPosition
        Thread {
            try {
                val res = StreamResolver.resolve(this, page, r.tier + 1)
                main.post {
                    try {
                        load(PlayRequest.of(res, r.title, page, audioOnlyMode, r.tier + 1, at))
                    } catch (_: Throwable) {
                        toast(getString(R.string.player_error))
                    }
                }
            } catch (_: Throwable) {
                toast(getString(R.string.player_error))
            }
        }.start()
    }

    private fun make(s: StreamResolver.Stream, md: MediaMetadata): MediaSource {
        (s.extra as? NpStream)?.let { if (it.youtube) return NewPipeSources.create(it, md) }
        val home = PopupGuard.shared.registrable(runCatching { java.net.URI(s.url).host }.getOrNull().orEmpty())
        // A Cookie belongs to the media host's site only: dropped when a redirect leaves it.
        val client = baseClient.newBuilder().addNetworkInterceptor(Interceptor { chain ->
            val r = chain.request()
            if (r.header("Cookie") != null && PopupGuard.shared.registrable(r.url.host.lowercase()) != home) {
                chain.proceed(r.newBuilder().removeHeader("Cookie").build())
            } else chain.proceed(r)
        }).build()
        val headers = HashMap(s.headers)
        val uaKey = headers.keys.firstOrNull { it.equals("User-Agent", true) }
        val ua = uaKey?.let { headers.remove(it) }
        val http = OkHttpDataSource.Factory(client).setDefaultRequestProperties(headers)
        if (!ua.isNullOrEmpty()) http.setUserAgent(ua)
        val item = MediaItem.Builder().setUri(s.url).setMediaMetadata(md).apply {
            if (s.hls) setMimeType(MimeTypes.APPLICATION_M3U8)
        }.build()
        return DefaultMediaSourceFactory(this).setDataSourceFactory(http).createMediaSource(item)
    }

    private fun toast(text: String) {
        main.post { Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show() }
    }

    companion object {
        private const val NOTIF_ID = 1001
        private const val HOLD_SPEED = 2f
        private const val CHANNEL = "orbit_playback"

        @Volatile
        var instance: PlaybackService? = null
            private set

        @Volatile
        private var pending: PlayRequest? = null

        /** Main thread only. */
        private val waiting = ArrayList<(PlaybackService) -> Unit>()

        fun play(context: Context, r: PlayRequest) {
            val app = context.applicationContext
            PlayerSettings.init(app)
            val i = instance
            if (i != null) {
                i.load(r)
            } else {
                pending = r
            }
            ContextCompat.startForegroundService(app, Intent(app, PlaybackService::class.java))
        }

        fun whenReady(cb: (PlaybackService) -> Unit) {
            val i = instance
            if (i != null) cb(i) else waiting.add(cb)
        }

        fun cancelWaiting(cb: (PlaybackService) -> Unit) {
            waiting.remove(cb)
        }
    }
}
