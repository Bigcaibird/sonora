package com.sonora.car.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes as PlatformAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.sonora.car.data.SonoraStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

object SonoraPlaybackBridge {
    @Volatile
    var onNextRequested: (() -> Unit)? = null

    @Volatile
    var onPreviousRequested: (() -> Unit)? = null

    @Volatile
    var onPlayWhenEmptyRequested: (() -> Unit)? = null
}

/**
 * Standard AndroidX Media3 MediaSessionService.
 * - Exposes standard MediaSession & hardware media button handling (KEYCODE_MEDIA_NEXT / PREVIOUS)
 *   via ForwardingPlayer delegating to the app's full multi-platform queue.
 * - Wires user `duckOnNav` preference directly to Android AudioFocus duck vs pause behavior.
 * - Provides safe in-process SimpleCache eviction without deleting live cache files.
 */
@OptIn(UnstableApi::class)
class SonoraPlaybackService : MediaSessionService() {

    companion object {
        const val ACTION_VOICE_PLAY = "com.sonora.car.action.VOICE_PLAY"
        const val EXTRA_QUERY = "com.sonora.car.extra.QUERY"
        const val EXTRA_FAVORITE = "com.sonora.car.extra.FAVORITE"

        @Volatile
        private var activeCache: SimpleCache? = null

        suspend fun clearCacheSafely() = withContext(Dispatchers.IO) {
            val cache = activeCache ?: return@withContext
            runCatching {
                cache.keys.toList().forEach { key ->
                    cache.removeResource(key)
                }
            }
        }
    }

    private var mediaSession: MediaSession? = null
    private var exoPlayer: ExoPlayer? = null
    private var simpleCache: SimpleCache? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private var pausedByTransientFocus = false
    private lateinit var store: SonoraStore
    private val mainHandler = Handler(Looper.getMainLooper())

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        val player = exoPlayer ?: return@OnAudioFocusChangeListener
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                pausedByTransientFocus = false
                player.pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (player.isPlaying) {
                    pausedByTransientFocus = true
                    player.pause()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (store.getUserPrefs().duckOnNav) {
                    player.volume = 0.22f
                } else if (player.isPlaying) {
                    pausedByTransientFocus = true
                    player.pause()
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                player.volume = 1.0f
                if (pausedByTransientFocus) {
                    pausedByTransientFocus = false
                    player.play()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        store = SonoraStore(this)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        val prefs = store.getUserPrefs()
        val maxCacheBytes = prefs.cacheLimitMb.toLong().coerceAtLeast(128L) * 1024L * 1024L

        val cacheDir = File(cacheDir, "sonora_audio_cache").apply { mkdirs() }
        val dbProvider = StandaloneDatabaseProvider(this)
        val cache = SimpleCache(cacheDir, LeastRecentlyUsedCacheEvictor(maxCacheBytes), dbProvider)
        simpleCache = cache
        activeCache = cache

        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)
            .setUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")

        val cacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(httpFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(cacheDataSourceFactory))
            .setAudioAttributes(audioAttributes, false) // Managed explicitly via focusListener for duckOnNav
            .setHandleAudioBecomingNoisy(true)
            .build()
        exoPlayer = player

        player.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) {
                    requestFocus()
                }
            }
        })

        // Wrap ExoPlayer so steering-wheel KEYCODE_MEDIA_NEXT/PREVIOUS and OEM desktop skip buttons
        // are always advertised and routed to PlaybackController's full queue.
        val forwardingPlayer = object : ForwardingPlayer(player) {
            override fun getAvailableCommands(): Player.Commands {
                return super.getAvailableCommands().buildUpon()
                    .add(COMMAND_SEEK_TO_NEXT)
                    .add(COMMAND_SEEK_TO_PREVIOUS)
                    .add(COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .build()
            }

            override fun isCommandAvailable(command: Int): Boolean {
                return when (command) {
                    COMMAND_SEEK_TO_NEXT,
                    COMMAND_SEEK_TO_PREVIOUS,
                    COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> true
                    else -> super.isCommandAvailable(command)
                }
            }

            override fun hasNextMediaItem(): Boolean = true
            override fun hasPreviousMediaItem(): Boolean = true

            override fun seekToNext() {
                mainHandler.post { SonoraPlaybackBridge.onNextRequested?.invoke() }
            }

            override fun seekToNextMediaItem() {
                mainHandler.post { SonoraPlaybackBridge.onNextRequested?.invoke() }
            }

            override fun seekToPrevious() {
                mainHandler.post { SonoraPlaybackBridge.onPreviousRequested?.invoke() }
            }

            override fun seekToPreviousMediaItem() {
                mainHandler.post { SonoraPlaybackBridge.onPreviousRequested?.invoke() }
            }

            override fun play() {
                if (player.mediaItemCount == 0) {
                    mainHandler.post { SonoraPlaybackBridge.onPlayWhenEmptyRequested?.invoke() }
                } else {
                    super.play()
                }
            }
        }

        mediaSession = MediaSession.Builder(this, forwardingPlayer)
            .setId("sonora_car_session")
            .build()

        // Ensure PlaybackController bridges are wired even on cold background service launch
        (application as? com.sonora.car.SonoraApp)?.playback?.connect()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_VOICE_PLAY) {
            ensureVoiceForeground()
            val favorite = intent.getBooleanExtra(EXTRA_FAVORITE, false)
            val query = intent.getStringExtra(EXTRA_QUERY)?.trim().orEmpty()
            mainHandler.post {
                val app = application as? com.sonora.car.SonoraApp ?: return@post
                app.playback.connect()
                when {
                    favorite -> app.playback.playFavorites()
                    query.isNotEmpty() -> app.playback.playBySearch(query)
                    else -> app.playback.resumeOrStartDefault()
                }
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    private fun ensureVoiceForeground() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            val channelId = "sonora_voice_playback"
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(channelId) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(channelId, "Sonora 播放服务", NotificationManager.IMPORTANCE_LOW)
                )
            }
            val notif: Notification = NotificationCompat.Builder(this, channelId)
                .setSmallIcon(com.sonora.car.R.mipmap.ic_launcher)
                .setContentTitle("Sonora")
                .setContentText("正在准备播放...")
                .setOngoing(true)
                .build()
            startForeground(1001, notif)
        }
    }

    private fun requestFocus() {
        val am = audioManager ?: return
        val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                PlatformAudioAttributes.Builder()
                    .setUsage(PlatformAudioAttributes.USAGE_MEDIA)
                    .setContentType(PlatformAudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAcceptsDelayedFocusGain(true)
            .setOnAudioFocusChangeListener(focusListener, mainHandler)
            .build()
            .also { focusRequest = it }
        am.requestAudioFocus(req)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = exoPlayer
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        focusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
        mediaSession?.release()
        mediaSession = null
        exoPlayer?.release()
        exoPlayer = null
        if (activeCache === simpleCache) activeCache = null
        runCatching { simpleCache?.release() }
        simpleCache = null
        super.onDestroy()
    }
}
