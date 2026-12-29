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
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.HeartRating
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Rating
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
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.sonora.car.data.SonoraStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

object SonoraPlaybackBridge {
    const val ACTION_SET_PLAY_MODE = "com.cardesk.action.SET_PLAY_MODE"
    const val EXTRA_PLAY_MODE = "play_mode"
    const val EXTRA_REPEAT_MODE = "repeat_mode"
    const val EXTRA_SHUFFLE_MODE = "shuffle_mode"
    const val METADATA_KEY_LYRIC = "android.media.metadata.LYRIC"

    @Volatile
    var onNextRequested: (() -> Unit)? = null

    @Volatile
    var onPreviousRequested: (() -> Unit)? = null

    @Volatile
    var onPlayWhenEmptyRequested: (() -> Unit)? = null

    @Volatile
    var onSetFavoriteRequested: ((Boolean) -> Unit)? = null

    @Volatile
    var onSetPlayModeRequested: ((repeatMode: Int, shuffleEnabled: Boolean) -> Unit)? = null

    @Volatile
    var onSyncToService: ((liked: Boolean, lyricLrc: String, repeatMode: Int, shuffleEnabled: Boolean) -> Unit)? = null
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
        const val EXTRA_SOURCE = "com.sonora.car.extra.SOURCE"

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

        // Wrap ExoPlayer so steering-wheel KEYCODE_MEDIA_NEXT/PREVIOUS, OEM desktop skip buttons,
        // favorite heart rating, play mode (repeat/shuffle), and exact LRC lyrics are all exposed
        // and routed through standard MediaSession without disrupting ExoPlayer's single-item stream.
        val externalListeners = CopyOnWriteArraySet<Player.Listener>()
        var managedRepeatMode = store.getRepeatMode(Player.REPEAT_MODE_ALL)
        var managedShuffleEnabled = store.getShuffleMode()
        var managedLiked = false
        var managedLyricLrc = ""

        val forwardingPlayer = object : ForwardingPlayer(player) {
            override fun addListener(listener: Player.Listener) {
                externalListeners.add(listener)
                super.addListener(listener)
            }

            override fun removeListener(listener: Player.Listener) {
                externalListeners.remove(listener)
                super.removeListener(listener)
            }

            override fun getAvailableCommands(): Player.Commands {
                return super.getAvailableCommands().buildUpon()
                    .add(COMMAND_SEEK_TO_NEXT)
                    .add(COMMAND_SEEK_TO_PREVIOUS)
                    .add(COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .add(COMMAND_SET_REPEAT_MODE)
                    .add(COMMAND_SET_SHUFFLE_MODE)
                    .add(COMMAND_GET_CURRENT_MEDIA_ITEM)
                    .add(COMMAND_GET_METADATA)
                    .build()
            }

            override fun isCommandAvailable(command: Int): Boolean {
                return when (command) {
                    COMMAND_SEEK_TO_NEXT,
                    COMMAND_SEEK_TO_PREVIOUS,
                    COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    COMMAND_SET_REPEAT_MODE,
                    COMMAND_SET_SHUFFLE_MODE,
                    COMMAND_GET_CURRENT_MEDIA_ITEM,
                    COMMAND_GET_METADATA -> true
                    else -> super.isCommandAvailable(command)
                }
            }

            override fun hasNextMediaItem(): Boolean = true
            override fun hasPreviousMediaItem(): Boolean = true

            override fun getRepeatMode(): Int = managedRepeatMode

            override fun setRepeatMode(repeatMode: Int) {
                val changed = managedRepeatMode != repeatMode
                managedRepeatMode = repeatMode
                if (changed) {
                    externalListeners.forEach { it.onRepeatModeChanged(repeatMode) }
                }
                mainHandler.post {
                    SonoraPlaybackBridge.onSetPlayModeRequested?.invoke(managedRepeatMode, managedShuffleEnabled)
                }
            }

            override fun getShuffleModeEnabled(): Boolean = managedShuffleEnabled

            override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
                val changed = managedShuffleEnabled != shuffleModeEnabled
                managedShuffleEnabled = shuffleModeEnabled
                if (shuffleModeEnabled && managedRepeatMode != Player.REPEAT_MODE_ALL) {
                    managedRepeatMode = Player.REPEAT_MODE_ALL
                    externalListeners.forEach { it.onRepeatModeChanged(managedRepeatMode) }
                }
                if (changed) {
                    externalListeners.forEach { it.onShuffleModeEnabledChanged(shuffleModeEnabled) }
                }
                mainHandler.post {
                    SonoraPlaybackBridge.onSetPlayModeRequested?.invoke(managedRepeatMode, managedShuffleEnabled)
                }
            }

            override fun getMediaMetadata(): MediaMetadata {
                val base = super.getMediaMetadata()
                val extras = Bundle(base.extras ?: Bundle.EMPTY)
                if (managedLyricLrc.isNotEmpty()) {
                    extras.putString(SonoraPlaybackBridge.METADATA_KEY_LYRIC, managedLyricLrc)
                } else {
                    extras.remove(SonoraPlaybackBridge.METADATA_KEY_LYRIC)
                }
                return base.buildUpon()
                    .setUserRating(HeartRating(managedLiked))
                    .setExtras(extras)
                    .build()
            }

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

        SonoraPlaybackBridge.onSyncToService = { liked, lyricLrc, repeatMode, shuffleEnabled ->
            mainHandler.post {
                val metaChanged = managedLiked != liked || managedLyricLrc != lyricLrc
                val repeatChanged = managedRepeatMode != repeatMode
                val shuffleChanged = managedShuffleEnabled != shuffleEnabled
                managedLiked = liked
                managedLyricLrc = lyricLrc
                managedRepeatMode = repeatMode
                managedShuffleEnabled = shuffleEnabled
                if (metaChanged) {
                    val updatedMeta = forwardingPlayer.mediaMetadata
                    externalListeners.forEach { it.onMediaMetadataChanged(updatedMeta) }
                }
                if (repeatChanged) {
                    externalListeners.forEach { it.onRepeatModeChanged(repeatMode) }
                }
                if (shuffleChanged) {
                    externalListeners.forEach { it.onShuffleModeEnabledChanged(shuffleEnabled) }
                }
            }
        }

        val sessionCallback = object : MediaSession.Callback {
            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
            ): MediaSession.ConnectionResult {
                val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                    .add(SessionCommand(SonoraPlaybackBridge.ACTION_SET_PLAY_MODE, Bundle.EMPTY))
                    .build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(sessionCommands)
                    .setAvailablePlayerCommands(forwardingPlayer.availableCommands)
                    .build()
            }

            override fun onSetRating(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaId: String,
                rating: Rating
            ): ListenableFuture<SessionResult> {
                if (rating is HeartRating) {
                    mainHandler.post {
                        SonoraPlaybackBridge.onSetFavoriteRequested?.invoke(rating.isHeart)
                    }
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                return super.onSetRating(session, controller, mediaId, rating)
            }

            override fun onSetRating(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                rating: Rating
            ): ListenableFuture<SessionResult> {
                if (rating is HeartRating) {
                    mainHandler.post {
                        SonoraPlaybackBridge.onSetFavoriteRequested?.invoke(rating.isHeart)
                    }
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                return super.onSetRating(session, controller, rating)
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle
            ): ListenableFuture<SessionResult> {
                if (customCommand.customAction == SonoraPlaybackBridge.ACTION_SET_PLAY_MODE) {
                    val genericMode = args.getInt(SonoraPlaybackBridge.EXTRA_PLAY_MODE, -1)
                    val (targetRepeat, targetShuffle) = when (genericMode) {
                        1 -> Player.REPEAT_MODE_ALL to false
                        2 -> Player.REPEAT_MODE_ONE to false
                        3 -> Player.REPEAT_MODE_ALL to true
                        else -> {
                            val r = args.getInt(SonoraPlaybackBridge.EXTRA_REPEAT_MODE, managedRepeatMode)
                            val s = args.getInt(SonoraPlaybackBridge.EXTRA_SHUFFLE_MODE, 0) > 0
                            (if (s) Player.REPEAT_MODE_ALL else r) to s
                        }
                    }
                    mainHandler.post {
                        val repeatChanged = managedRepeatMode != targetRepeat
                        val shuffleChanged = managedShuffleEnabled != targetShuffle
                        managedRepeatMode = targetRepeat
                        managedShuffleEnabled = targetShuffle
                        if (repeatChanged) externalListeners.forEach { it.onRepeatModeChanged(targetRepeat) }
                        if (shuffleChanged) externalListeners.forEach { it.onShuffleModeEnabledChanged(targetShuffle) }
                        SonoraPlaybackBridge.onSetPlayModeRequested?.invoke(targetRepeat, targetShuffle)
                    }
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                return super.onCustomCommand(session, controller, customCommand, args)
            }
        }

        mediaSession = MediaSession.Builder(this, forwardingPlayer)
            .setId("sonora_car_session")
            .setCallback(sessionCallback)
            .build()

        // Ensure PlaybackController bridges are wired even on cold background service launch
        (application as? com.sonora.car.SonoraApp)?.playback?.connect()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null && (intent.action == ACTION_VOICE_PLAY || intent.action == Intent.ACTION_MEDIA_BUTTON)) {
            // 语音起播与系统 MediaButtonReceiver 均通过 startForegroundService() 拉起服务，
            // 必须同步履行 startForeground() 契约后立即静默移除，防止 10s 后触发 ANR 强杀。
            satisfyForegroundContractSilently()
        }
        if (intent?.action == ACTION_VOICE_PLAY) {
            val favorite = intent.getBooleanExtra(EXTRA_FAVORITE, false)
            val query = intent.getStringExtra(EXTRA_QUERY)?.trim().orEmpty()
            val sourceId = intent.getStringExtra(EXTRA_SOURCE)?.trim().orEmpty()
            val sourceFilter = if (sourceId.isNotEmpty()) com.sonora.car.model.MusicSource.fromId(sourceId) else null
            mainHandler.post {
                val app = application as? com.sonora.car.SonoraApp ?: return@post
                app.playback.connect()
                when {
                    favorite -> app.playback.playFavorites()
                    query.isNotEmpty() -> app.playback.playBySearch(query, sourceFilter)
                    else -> app.playback.resumeOrStartDefault()
                }
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    private fun satisfyForegroundContractSilently() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            val channelId = "sonora_silent_fgs"
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(channelId) == null) {
                val channel = NotificationChannel(
                    channelId,
                    "Sonora 后台服务",
                    NotificationManager.IMPORTANCE_MIN
                ).apply {
                    setSound(null, null)
                    enableLights(false)
                    enableVibration(false)
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
            val notif: Notification = NotificationCompat.Builder(this, channelId)
                .setSmallIcon(com.sonora.car.R.mipmap.ic_launcher)
                .setContentTitle("Sonora")
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setSilent(true)
                .build()
            startForeground(1001, notif)
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            nm.cancel(1001)
        }
    }

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        // 车机端已有独立媒体卡片与系统状态管理，禁用 Media3 默认播放/暂停系统通知弹窗。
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
        SonoraPlaybackBridge.onSyncToService = null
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
