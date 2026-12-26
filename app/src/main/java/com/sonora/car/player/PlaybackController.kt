package com.sonora.car.player

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.common.HeartRating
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
import com.sonora.car.model.MusicSource
import com.sonora.car.model.SourceRoutingMode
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
import kotlin.random.Random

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
    val repeatMode: Int = Player.REPEAT_MODE_ALL,
    val shuffleModeEnabled: Boolean = false,
    val isCurrentTrackLiked: Boolean = false,
    val actualPlaySource: MusicSource? = null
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
    private var persistJob: Job? = null
    private var pendingPlay: Triple<Int, Long, Boolean>? = null
    private var resumeAttempted = false

    private val _state = MutableStateFlow(
        PlaybackUiState(
            repeatMode = store.getRepeatMode(Player.REPEAT_MODE_ALL),
            shuffleModeEnabled = store.getShuffleMode()
        )
    )
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()
    private var currentLyricLrc: String = ""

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
                when {
                    st.shuffleModeEnabled -> playNext()
                    st.repeatMode == Player.REPEAT_MODE_ONE -> playAtIndex(st.currentIndex)
                    st.repeatMode == Player.REPEAT_MODE_OFF -> {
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
        SonoraPlaybackBridge.onSetFavoriteRequested = { desired -> setCurrentTrackLiked(desired) }
        SonoraPlaybackBridge.onSetPlayModeRequested = { repeatMode, shuffleEnabled ->
            setPlayMode(repeatMode, shuffleEnabled, pushToService = false)
        }
        syncStateToService()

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
        if (resolveJob?.isActive == true) return
        resolveJob = scope.launch {
            val snap = store.getLastPlayback() ?: return@launch
            if (_state.value.currentTrack != null || _state.value.queue.isNotEmpty()) return@launch
            val safeIdx = snap.index.coerceIn(0, snap.queue.lastIndex)
            _state.value = _state.value.copy(
                queue = snap.queue,
                currentIndex = safeIdx,
                currentTrack = snap.queue[safeIdx],
                positionMs = snap.positionMs,
                durationMs = snap.queue[safeIdx].durationMs
            )
            // Prepare without auto-blasting audio until user presses play or resumes
            playAtIndex(safeIdx, snap.positionMs, autoStart = false)
        }
    }

    private fun startProgressLoop() {
        scope.launch {
            var tick = 0
            while (isActive) {
                val ctrl = mediaController
                val playing = ctrl?.isPlaying == true
                if (ctrl != null) {
                    val cur = _state.value
                    val pos = ctrl.currentPosition.coerceAtLeast(0L)
                    val dur = ctrl.duration.takeIf { it > 0L } ?: cur.currentTrack?.durationMs ?: 0L
                    if (pos != cur.positionMs || dur != cur.durationMs || playing != cur.isPlaying) {
                        _state.value = cur.copy(
                            positionMs = pos,
                            durationMs = dur,
                            isPlaying = playing
                        )
                    }
                    if (++tick % 15 == 0 && playing) {
                        persistCurrentSnapshot()
                    }
                }
                delay(if (playing) 400L else 1000L)
            }
        }
    }

    private fun persistCurrentSnapshot() {
        val st = _state.value
        val snapshotQueue = st.queue
        val snapshotIndex = if (snapshotQueue.isEmpty()) 0 else st.currentIndex.coerceIn(0, snapshotQueue.lastIndex)
        val snapshotPos = if (snapshotQueue.isEmpty()) 0L else st.positionMs
        persistJob?.cancel()
        persistJob = scope.launch {
            store.saveLastPlayback(snapshotQueue, snapshotIndex, snapshotPos)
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

    /** 播放当前队列中指定下标的歌曲。 */
    fun playQueueIndex(index: Int) {
        val st = _state.value
        if (index !in st.queue.indices) return
        val targetTrack = st.queue[index]
        val ctrl = mediaController
        val isSameLoaded = index == st.currentIndex &&
            st.errorMessage == null &&
            ctrl != null &&
            ctrl.mediaItemCount > 0 &&
            ctrl.currentMediaItem?.mediaId == targetTrack.uniqueKey
        if (isSameLoaded) {
            if (!st.isPlaying) ctrl?.play()
            return
        }
        playAtIndex(index)
    }

    /** 从当前播放列表中移除指定下标歌曲，自动维护当前播放索引与衔接播放。 */
    fun removeFromQueue(index: Int) {
        val st = _state.value
        if (index !in st.queue.indices) return
        val mutable = st.queue.toMutableList()
        mutable.removeAt(index)
        if (mutable.isEmpty()) {
            clearQueue()
            return
        }
        when {
            index < st.currentIndex -> {
                val newIdx = st.currentIndex - 1
                _state.value = st.copy(queue = mutable, currentIndex = newIdx)
                persistCurrentSnapshot()
            }
            index > st.currentIndex -> {
                _state.value = st.copy(queue = mutable)
                persistCurrentSnapshot()
            }
            else -> {
                val nextIdx = index.coerceAtMost(mutable.lastIndex)
                val shouldAutoStart = st.isPlaying || st.isBuffering
                _state.value = st.copy(queue = mutable, currentIndex = nextIdx)
                if (!shouldAutoStart) persistCurrentSnapshot()
                playAtIndex(nextIdx, 0L, autoStart = shouldAutoStart)
            }
        }
    }

    /** 清空当前播放列表并停止播放。 */
    fun clearQueue() {
        resolveJob?.cancel()
        pendingPlay = null
        currentLyricLrc = ""
        _state.value = _state.value.copy(
            currentTrack = null,
            queue = emptyList(),
            currentIndex = -1,
            isPlaying = false,
            isBuffering = false,
            positionMs = 0L,
            durationMs = 0L,
            lyrics = emptyList(),
            errorMessage = null,
            isCurrentTrackLiked = false,
            actualPlaySource = null
        )
        mediaController?.let {
            it.stop()
            it.clearMediaItems()
        }
        syncStateToService()
        persistCurrentSnapshot()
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
        val initialLiked = repository.isTrackLiked(track)
        currentLyricLrc = ""
        _state.value = _state.value.copy(
            currentTrack = track,
            currentIndex = index,
            isBuffering = autoStart,
            positionMs = startPositionMs,
            durationMs = track.durationMs,
            lyrics = emptyList(),
            errorMessage = null,
            isCurrentTrackLiked = initialLiked,
            actualPlaySource = null
        )
        syncStateToService()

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

            val resolved = repository.resolvePlayableStream(track)
            if (resolved == null) {
                if (autoStart && autoSkipAttempts > 0 && q.size > 1) {
                    val nextIdx = (index + 1) % q.size
                    if (nextIdx != index) {
                        Log.i("SonoraPlayer", "Skip unplayable track ${track.title}, trying next index=$nextIdx")
                        playAtIndex(nextIdx, 0L, autoStart = true, autoSkipAttempts = autoSkipAttempts - 1)
                        return@launch
                    }
                }
                val prefs = store.getUserPrefs()
                val errMsg = if (prefs.sourceMode == SourceRoutingMode.ONLY_ACTIVE) {
                    "当前限定音源（${prefs.activeSource.displayName}）暂无可播音源，可在设置中切换音源或开启优先级兜底"
                } else {
                    "当前歌曲暂无可播音源（请在设置中登录对应平台 VIP 账号）"
                }
                _state.value = _state.value.copy(
                    isBuffering = false,
                    isPlaying = false,
                    errorMessage = errMsg
                )
                return@launch
            }

            if (_state.value.currentTrack?.uniqueKey == track.uniqueKey) {
                _state.value = _state.value.copy(actualPlaySource = resolved.actualSource)
            }

            val metadata = MediaMetadata.Builder()
                .setTitle(track.title)
                .setArtist(track.artist)
                .setAlbumTitle(track.album)
                .setUserRating(HeartRating(initialLiked))
                .apply {
                    if (track.coverUrl.isNotBlank()) {
                        setArtworkUri(Uri.parse(track.coverUrl))
                    }
                }
                .build()

            val mediaItem = MediaItem.Builder()
                .setMediaId(track.uniqueKey)
                .setUri(resolved.url)
                .setMediaMetadata(metadata)
                .build()

            ctrl.setMediaItem(mediaItem, startPositionMs)
            ctrl.prepare()
            if (autoStart) ctrl.play() else ctrl.pause()

            // Sync cloud liked list in background for current track source if logged in
            runCatching { repository.ensureLikedIdsSynced(track.source) }
            if (!isActive) return@launch
            if (_state.value.currentTrack?.uniqueKey == track.uniqueKey) {
                val syncedLiked = repository.isTrackLiked(track)
                if (syncedLiked != _state.value.isCurrentTrackLiked) {
                    _state.value = _state.value.copy(isCurrentTrackLiked = syncedLiked)
                    syncStateToService()
                }
            }

            val lrc = repository.fetchLyrics(resolved.matchedTrack).ifEmpty {
                if (resolved.matchedTrack.uniqueKey != track.uniqueKey) repository.fetchLyrics(track) else emptyList()
            }
            if (_state.value.currentTrack?.uniqueKey == track.uniqueKey) {
                currentLyricLrc = formatLrc(lrc)
                _state.value = _state.value.copy(lyrics = lrc)
                syncStateToService()
            }
        }
    }

    /** 按最新音源/音质配置重新解析并从当前进度续播当前歌曲。 */
    fun replayCurrentTrack() {
        val st = _state.value
        if (st.currentIndex !in st.queue.indices) return
        playAtIndex(st.currentIndex, st.positionMs, autoStart = st.isPlaying || st.isBuffering || st.errorMessage != null)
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

    /** 语音点播指定歌曲：支持按音源过滤或全源聚合搜索并自动跳过不可播曲目直接起播。 */
    fun playBySearch(keyword: String, sourceFilter: com.sonora.car.model.MusicSource? = null) {
        val kw = keyword.trim()
        if (kw.isEmpty()) {
            resumeOrStartDefault()
            return
        }
        resumeAttempted = true
        connect()
        resolveJob?.cancel()
        resolveJob = scope.launch {
            Log.i("SonoraPlayer", "Voice search & play: $kw source=${sourceFilter?.id ?: "all"}")
            val results = runCatching { repository.searchAll(kw, sourceFilter) }.getOrDefault(emptyList())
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
        val cur = _state.value.currentIndex
        val next = if (_state.value.shuffleModeEnabled && q.size > 1) {
            var pick = Random.nextInt(q.size)
            if (pick == cur) pick = (pick + 1) % q.size
            pick
        } else {
            (cur + 1) % q.size
        }
        playAtIndex(next)
    }

    fun playPrevious() {
        val q = _state.value.queue
        if (q.isEmpty()) return
        val cur = _state.value.currentIndex
        val prev = if (_state.value.shuffleModeEnabled && q.size > 1) {
            var pick = Random.nextInt(q.size)
            if (pick == cur) pick = (pick + q.size - 1) % q.size
            pick
        } else {
            (cur - 1 + q.size) % q.size
        }
        playAtIndex(prev)
    }

    fun seekTo(positionMs: Long) {
        mediaController?.seekTo(positionMs.coerceAtLeast(0L))
    }

    fun setPlayMode(repeatMode: Int, shuffleEnabled: Boolean, pushToService: Boolean = true) {
        val normalizedRepeat = when (repeatMode) {
            Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_ONE
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_OFF
            else -> Player.REPEAT_MODE_ALL
        }
        val cur = _state.value
        if (cur.repeatMode != normalizedRepeat || cur.shuffleModeEnabled != shuffleEnabled) {
            _state.value = cur.copy(
                repeatMode = normalizedRepeat,
                shuffleModeEnabled = shuffleEnabled
            )
            store.savePlayMode(normalizedRepeat, shuffleEnabled)
        }
        if (pushToService) syncStateToService()
    }

    /** 三态循环：列表循环 → 单曲循环 → 随机播放 → 列表循环（与增强桌面一致）。 */
    fun cycleRepeatMode(): Pair<Int, Boolean> {
        val st = _state.value
        val (nextRepeat, nextShuffle) = when {
            st.shuffleModeEnabled -> Player.REPEAT_MODE_ALL to false
            st.repeatMode == Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_ALL to true
            else -> Player.REPEAT_MODE_ONE to false
        }
        setPlayMode(nextRepeat, nextShuffle)
        return nextRepeat to nextShuffle
    }

    fun setCurrentTrackLiked(
        desired: Boolean,
        onResult: ((ok: Boolean, cloudSynced: Boolean, finalLiked: Boolean) -> Unit)? = null
    ) {
        val track = _state.value.currentTrack ?: run {
            onResult?.invoke(false, false, false)
            return
        }
        scope.launch {
            val (ok, cloudSynced) = repository.setTrackLiked(track, desired)
            val currentNow = _state.value.currentTrack
            if (currentNow?.uniqueKey == track.uniqueKey) {
                val finalLiked = if (ok) desired else repository.isTrackLiked(track)
                _state.value = _state.value.copy(isCurrentTrackLiked = finalLiked)
                syncStateToService()
                onResult?.invoke(ok, cloudSynced, finalLiked)
            } else {
                onResult?.invoke(ok, cloudSynced, desired)
            }
        }
    }

    fun toggleCurrentTrackLiked(
        onResult: ((ok: Boolean, cloudSynced: Boolean, finalLiked: Boolean) -> Unit)? = null
    ) {
        setCurrentTrackLiked(!_state.value.isCurrentTrackLiked, onResult)
    }

    private fun syncStateToService() {
        val st = _state.value
        SonoraPlaybackBridge.onSyncToService?.invoke(
            st.isCurrentTrackLiked,
            currentLyricLrc,
            st.repeatMode,
            st.shuffleModeEnabled
        )
    }

    private fun formatLrc(lines: List<LyricLine>): String {
        if (lines.isEmpty()) return ""
        val sb = StringBuilder(lines.size * 24)
        for (line in lines) {
            val text = line.text.trim()
            if (text.isEmpty()) continue
            val ms = line.timeMs.coerceAtLeast(0L)
            val min = ms / 60_000L
            val sec = (ms % 60_000L) / 1000L
            val cs = (ms % 1000L) / 10L
            sb.append('[')
            if (min < 10) sb.append('0')
            sb.append(min).append(':')
            if (sec < 10) sb.append('0')
            sb.append(sec).append('.')
            if (cs < 10) sb.append('0')
            sb.append(cs).append(']').append(text).append('\n')
            if (sb.length >= 60_000) break
        }
        return sb.toString()
    }
}
