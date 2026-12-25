package com.sonora.car.player

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.sonora.car.data.MusicRepository
import com.sonora.car.data.SonoraStore
import com.sonora.car.model.LyricLine
import com.sonora.car.model.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class PlaybackUiState(
    val currentTrack: Track? = null,
    val queue: List<Track> = emptyList(),
    val currentIndex: Int = -1,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val lyrics: List<LyricLine> = emptyList(),
    val errorMessage: String? = null,
    val repeatMode: Int = Player.REPEAT_MODE_ALL
)

class PlaybackController(
    private val context: Context,
    private val repository: MusicRepository,
    private val store: SonoraStore
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private var resolveJob: Job? = null
    private var pendingPlay: Triple<Int, Long, Boolean>? = null
    private var resumeAttempted = false

    private val _state = MutableStateFlow(PlaybackUiState())
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _state.value = _state.value.copy(isPlaying = isPlaying)
            if (!isPlaying) persistCurrentSnapshot()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val buffering = playbackState == Player.STATE_BUFFERING
            _state.value = _state.value.copy(isBuffering = buffering)
            if (playbackState == Player.STATE_ENDED) {
                val st = _state.value
                when (st.repeatMode) {
                    Player.REPEAT_MODE_ONE -> playAtIndex(st.currentIndex)
                    Player.REPEAT_MODE_OFF -> {
                        if (st.currentIndex < st.queue.lastIndex) {
                            playAtIndex(st.currentIndex + 1)
                        } else {
                            _state.value = st.copy(isPlaying = false, isBuffering = false)
                        }
                    }
                    else -> playNext()
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.w("SonoraPlayer", "Player error: ${error.errorCodeName}", error)
            _state.value = _state.value.copy(
                isBuffering = false,
                isPlaying = false,
                errorMessage = "音频流加载失败 (${error.errorCodeName})，可点击下一曲"
            )
        }
    }

    fun connect() {
        SonoraPlaybackBridge.onNextRequested = { playNext() }
        SonoraPlaybackBridge.onPreviousRequested = { playPrevious() }
        SonoraPlaybackBridge.onPlayWhenEmptyRequested = { resumeOrStartDefault() }

        if (controllerFuture != null) return
        val token = SessionToken(context, ComponentName(context, SonoraPlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        controllerFuture = future
        future.addListener({
            runCatching {
                val ctrl = future.get()
                mediaController = ctrl
                ctrl.addListener(playerListener)
                startProgressLoop()

                val pending = pendingPlay
                if (pending != null) {
                    pendingPlay = null
                    playAtIndex(pending.first, pending.second, pending.third)
                } else if (!resumeAttempted && store.getUserPrefs().autoResume) {
                    resumeAttempted = true
                    restoreLastPlaybackIfAvailable()
                }
            }.onFailure {
                Log.e("SonoraPlayer", "Failed to connect MediaController", it)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun restoreLastPlaybackIfAvailable() {
        scope.launch {
            val snap = store.getLastPlayback() ?: return@launch
            if (_state.value.currentTrack != null) return@launch
            _state.value = _state.value.copy(
                queue = snap.queue,
                currentIndex = snap.index,
                currentTrack = snap.queue[snap.index],
                positionMs = snap.positionMs,
                durationMs = snap.queue[snap.index].durationMs
            )
            // Prepare without auto-blasting audio until user presses play or resumes
            playAtIndex(snap.index, snap.positionMs, autoStart = false)
        }
    }

    private fun startProgressLoop() {
        scope.launch {
            var tick = 0
            while (isActive) {
                val ctrl = mediaController
                if (ctrl != null) {
                    val pos = ctrl.currentPosition.coerceAtLeast(0L)
                    val dur = ctrl.duration.takeIf { it > 0L } ?: _state.value.currentTrack?.durationMs ?: 0L
                    _state.value = _state.value.copy(
                        positionMs = pos,
                        durationMs = dur,
                        isPlaying = ctrl.isPlaying
                    )
                    if (++tick % 15 == 0 && ctrl.isPlaying) {
                        persistCurrentSnapshot()
                    }
                }
                delay(400L)
            }
        }
    }

    private fun persistCurrentSnapshot() {
        val st = _state.value
        if (st.queue.isEmpty() || st.currentIndex !in st.queue.indices) return
        scope.launch {
            store.saveLastPlayback(st.queue, st.currentIndex, st.positionMs)
        }
    }

    fun playQueue(tracks: List<Track>, startIndex: Int = 0) {
        if (tracks.isEmpty()) return
        resumeAttempted = true
        val safeIdx = startIndex.coerceIn(0, tracks.lastIndex)
        _state.value = _state.value.copy(
            queue = tracks,
            currentIndex = safeIdx,
            errorMessage = null
        )
        playAtIndex(safeIdx)
    }

    fun playTrack(track: Track) {
        val currentQueue = _state.value.queue
        val existingIdx = currentQueue.indexOfFirst { it.uniqueKey == track.uniqueKey }
        if (existingIdx >= 0) {
            playAtIndex(existingIdx)
        } else {
            val newQueue = listOf(track) + currentQueue.take(49)
            playQueue(newQueue, 0)
        }
    }

    private fun playAtIndex(
        index: Int,
        startPositionMs: Long = 0L,
        autoStart: Boolean = true,
        autoSkipAttempts: Int = 0
    ) {
        val q = _state.value.queue
        if (index !in q.indices) return
        val track = q[index]

        resolveJob?.cancel()
        _state.value = _state.value.copy(
            currentTrack = track,
            currentIndex = index,
            isBuffering = autoStart,
            positionMs = startPositionMs,
            durationMs = track.durationMs,
            lyrics = emptyList(),
            errorMessage = null
        )

        val ctrl = mediaController
        if (ctrl == null) {
            pendingPlay = Triple(index, startPositionMs, autoStart)
            return
        }

        resolveJob = scope.launch {
            if (autoStart) {
                store.addRecentTrack(track)
                store.saveLastPlayback(q, index, startPositionMs)
            }

            val resolvedUrl = repository.resolvePlayableUrl(track)
            if (resolvedUrl.isNullOrBlank()) {
                if (autoStart && autoSkipAttempts > 0 && q.size > 1) {
                    val nextIdx = (index + 1) % q.size
                    if (nextIdx != index) {
                        Log.i("SonoraPlayer", "Skip unplayable track ${track.title}, trying next index=$nextIdx")
                        playAtIndex(nextIdx, 0L, autoStart = true, autoSkipAttempts = autoSkipAttempts - 1)
                        return@launch
                    }
                }
                _state.value = _state.value.copy(
                    isBuffering = false,
                    isPlaying = false,
                    errorMessage = "当前歌曲暂无可播音源（请在设置中登录对应平台 VIP 账号）"
                )
                return@launch
            }

            val metadata = MediaMetadata.Builder()
                .setTitle(track.title)
                .setArtist(track.artist)
                .setAlbumTitle(track.album)
                .apply {
                    if (track.coverUrl.isNotBlank()) {
                        setArtworkUri(Uri.parse(track.coverUrl))
                    }
                }
                .build()

            val mediaItem = MediaItem.Builder()
                .setMediaId(track.uniqueKey)
                .setUri(resolvedUrl)
                .setMediaMetadata(metadata)
                .build()

            ctrl.setMediaItem(mediaItem, startPositionMs)
            ctrl.prepare()
            if (autoStart) ctrl.play() else ctrl.pause()

            val lrc = repository.fetchLyrics(track)
            if (_state.value.currentTrack?.uniqueKey == track.uniqueKey) {
                _state.value = _state.value.copy(lyrics = lrc)
            }
        }
    }

    fun togglePlayPause() {
        val ctrl = mediaController ?: return
        if (ctrl.isPlaying) {
            ctrl.pause()
        } else if (ctrl.mediaItemCount > 0) {
            ctrl.play()
        } else {
            val idx = _state.value.currentIndex
            if (idx in _state.value.queue.indices) playAtIndex(idx)
            else resumeOrStartDefault()
        }
    }

    /** 语音唤起播放 / 空队列冷启动起播：优先恢复当前或上次队列，其次最近播放，最后拉取每日推荐/热榜。 */
    fun resumeOrStartDefault() {
        resumeAttempted = true
        connect()
        val ctrl = mediaController
        if (ctrl != null && ctrl.isPlaying) return
        if (ctrl != null && ctrl.mediaItemCount > 0) {
            ctrl.play()
            return
        }
        val st = _state.value
        if (st.queue.isNotEmpty() && st.currentIndex in st.queue.indices) {
            playAtIndex(st.currentIndex, st.positionMs, autoStart = true, autoSkipAttempts = 3)
            return
        }
        resolveJob?.cancel()
        resolveJob = scope.launch {
            val snap = store.getLastPlayback()
            if (snap != null && snap.queue.isNotEmpty()) {
                val safeIdx = snap.index.coerceIn(0, snap.queue.lastIndex)
                _state.value = _state.value.copy(queue = snap.queue, currentIndex = safeIdx, errorMessage = null)
                playAtIndex(safeIdx, snap.positionMs, autoStart = true, autoSkipAttempts = 3)
                return@launch
            }
            val recent = store.getRecentTracks()
            if (recent.isNotEmpty()) {
                _state.value = _state.value.copy(queue = recent, currentIndex = 0, errorMessage = null)
                playAtIndex(0, 0L, autoStart = true, autoSkipAttempts = 3)
                return@launch
            }
            val daily = runCatching { repository.fetchDailyRecommend() }.getOrDefault(emptyList())
            if (daily.isNotEmpty()) {
                _state.value = _state.value.copy(queue = daily, currentIndex = 0, errorMessage = null)
                playAtIndex(0, 0L, autoStart = true, autoSkipAttempts = 3)
            }
        }
    }

    /** 语音点播指定歌曲：全源聚合搜索网易云 & QQ 并自动跳过不可播曲目直接起播。 */
    fun playBySearch(keyword: String) {
        val kw = keyword.trim()
        if (kw.isEmpty()) {
            resumeOrStartDefault()
            return
        }
        resumeAttempted = true
        connect()
        resolveJob?.cancel()
        resolveJob = scope.launch {
            Log.i("SonoraPlayer", "Voice search & play: $kw")
            val results = runCatching { repository.searchAll(kw) }.getOrDefault(emptyList())
            if (results.isEmpty()) {
                _state.value = _state.value.copy(
                    isBuffering = false,
                    errorMessage = "未找到「$kw」相关歌曲"
                )
                return@launch
            }
            _state.value = _state.value.copy(queue = results, currentIndex = 0, errorMessage = null)
            playAtIndex(0, 0L, autoStart = true, autoSkipAttempts = 4)
        }
    }

    /** 语音播放收藏音乐：优先播放已登录账号的「我喜欢」歌单，未登录时回落最近播放或每日推荐。 */
    fun playFavorites() {
        resumeAttempted = true
        connect()
        resolveJob?.cancel()
        resolveJob = scope.launch {
            Log.i("SonoraPlayer", "Voice play favorites")
            val cached = runCatching { repository.getCachedMergedPlaylists() }.getOrDefault(emptyList())
            var liked = cached.firstOrNull { it.isUserLiked }
            if (liked == null) {
                val synced = runCatching { repository.syncAllUserPlaylists() }.getOrDefault(emptyList())
                liked = synced.firstOrNull { it.isUserLiked }
            }
            val tracks = if (liked != null) {
                runCatching { repository.fetchPlaylistTracks(liked) }.getOrDefault(emptyList())
            } else emptyList()

            val queue = when {
                tracks.isNotEmpty() -> tracks
                else -> {
                    val recent = store.getRecentTracks()
                    if (recent.isNotEmpty()) recent
                    else runCatching { repository.fetchDailyRecommend() }.getOrDefault(emptyList())
                }
            }
            if (queue.isNotEmpty()) {
                _state.value = _state.value.copy(queue = queue, currentIndex = 0, errorMessage = null)
                playAtIndex(0, 0L, autoStart = true, autoSkipAttempts = 4)
            }
        }
    }

    fun playNext() {
        val q = _state.value.queue
        if (q.isEmpty()) return
        val next = (_state.value.currentIndex + 1) % q.size
        playAtIndex(next)
    }

    fun playPrevious() {
        val q = _state.value.queue
        if (q.isEmpty()) return
        val prev = (_state.value.currentIndex - 1 + q.size) % q.size
        playAtIndex(prev)
    }

    fun seekTo(positionMs: Long) {
        mediaController?.seekTo(positionMs.coerceAtLeast(0L))
    }

    fun cycleRepeatMode(): Int {
        val next = when (_state.value.repeatMode) {
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_OFF
            else -> Player.REPEAT_MODE_ALL
        }
        _state.value = _state.value.copy(repeatMode = next)
        return next
    }
}
