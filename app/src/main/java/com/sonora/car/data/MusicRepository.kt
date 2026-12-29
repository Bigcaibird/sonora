package com.sonora.car.data

import android.util.Log
import com.sonora.car.data.provider.KugouProvider
import com.sonora.car.data.provider.KugouQrSession
import com.sonora.car.data.provider.KuwoProvider
import com.sonora.car.data.provider.KuwoQrSession
import com.sonora.car.data.provider.NeteaseProvider
import com.sonora.car.data.provider.QQMusicProvider
import com.sonora.car.data.provider.QQQrSession
import com.sonora.car.model.AccountInfo
import com.sonora.car.model.ChartItem
import com.sonora.car.model.LyricLine
import com.sonora.car.model.MusicSource
import com.sonora.car.model.Playlist
import com.sonora.car.model.QrPollResult
import com.sonora.car.model.QrSession
import com.sonora.car.model.SourceRoutingMode
import com.sonora.car.model.Track
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

data class TrackFeedResult(
    val tracks: List<Track> = emptyList(),
    val source: MusicSource? = null,
    val personalized: Boolean = false
)

data class DiscoverSnapshot(
    val dailyTracks: List<Track> = emptyList(),
    val dailySource: MusicSource? = null,
    val dailyPersonalized: Boolean = false,
    val fmTracks: List<Track> = emptyList(),
    val fmSource: MusicSource? = null,
    val fmPersonalized: Boolean = false,
    val recPlaylists: List<Playlist> = emptyList(),
    val charts: List<ChartItem> = emptyList()
)

data class ResolvedStream(
    val url: String,
    val actualSource: MusicSource,
    val matchedTrack: Track
)

class MusicRepository(private val store: SonoraStore) {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    val netease = NeteaseProvider(httpClient)
    val qq = QQMusicProvider(httpClient)
    val kugou = KugouProvider(httpClient)
    val kuwo = KuwoProvider(httpClient)

    // In-memory cache so theme recreate() renders Discover instantaneously without losing state
    @Volatile
    var cachedDiscover: DiscoverSnapshot? = null
        private set

    fun invalidateDiscoverCache() {
        cachedDiscover = null
    }

    private val cloudLikedKeys = MusicSource.entries.associateWith {
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    }
    private val cloudLikedSyncedUid = java.util.concurrent.ConcurrentHashMap<MusicSource, String>()
    @Volatile
    private var kugouLikedListId: Int = 2
    @Volatile
    private var kuwoLikedPlaylistId: String = ""

    fun getAccount(source: MusicSource): AccountInfo = store.getAccount(source)

    suspend fun startNeteaseQrLogin(): QrSession? = netease.createQrSession()

    suspend fun pollNeteaseQr(key: String): QrPollResult = netease.pollQrStatus(key)

    suspend fun completeNeteaseLogin(cookie: String): AccountInfo? {
        val info = netease.fetchAccountInfo(cookie) ?: return null
        store.saveAccount(info)
        return info
    }

    suspend fun startQQWxQrLogin(): QQQrSession? = qq.createWxQrSession()

    suspend fun pollQQWxQr(uuid: String): QrPollResult = qq.pollWxQrStatus(uuid)

    suspend fun startQQQrLogin(): QQQrSession? = qq.createQrSession()

    suspend fun pollQQQr(qrsig: String): QrPollResult = qq.pollQrStatus(qrsig)

    suspend fun completeQQCookieLogin(cookie: String): AccountInfo? {
        val info = qq.verifyCookie(cookie) ?: return null
        store.saveAccount(info)
        return info
    }

    suspend fun startKugouQrLogin(): KugouQrSession? = kugou.createQrSession()

    suspend fun pollKugouQr(qrcodeKey: String): QrPollResult = kugou.pollQrStatus(qrcodeKey)

    fun completeKugouLogin(cookie: String): AccountInfo? {
        val info = kugou.buildAccountFromCookie(cookie) ?: return null
        store.saveAccount(info)
        return info
    }

    suspend fun startKuwoWxQrLogin(): KuwoQrSession? = kuwo.createWxQrSession()

    suspend fun pollKuwoWxQr(uuid: String): QrPollResult = kuwo.pollWxQrStatus(uuid)

    suspend fun startKuwoQqQrLogin(): KuwoQrSession? = kuwo.createQqQrSession()

    suspend fun pollKuwoQqQr(qrsig: String): QrPollResult = kuwo.pollQqQrStatus(qrsig)

    fun completeKuwoLogin(cookie: String): AccountInfo? {
        val info = kuwo.buildAccountFromCookie(cookie) ?: return null
        store.saveAccount(info)
        return info
    }

    fun logout(source: MusicSource) {
        cloudLikedKeys[source]?.clear()
        cloudLikedSyncedUid.remove(source)
        if (source == MusicSource.KUGOU) kugouLikedListId = 2
        if (source == MusicSource.KUWO) kuwoLikedPlaylistId = ""
        store.clearAccount(source)
    }

    suspend fun getCachedMergedPlaylists(): List<Playlist> {
        val all = MusicSource.entries.flatMap { store.getCachedPlaylists(it) }
        return all.sortedByDescending { it.isUserLiked }
    }

    suspend fun syncAllUserPlaylists(): List<Playlist> = coroutineScope {
        val neAcc = store.getAccount(MusicSource.NETEASE)
        val qqAcc = store.getAccount(MusicSource.QQ)
        val kgAcc = store.getAccount(MusicSource.KUGOU)
        val kwAcc = store.getAccount(MusicSource.KUWO)

        val neJob = async {
            if (neAcc.loggedIn) {
                val list = netease.fetchUserPlaylists(neAcc.userId, neAcc.cookie)
                if (list.isNotEmpty()) store.saveCachedPlaylists(MusicSource.NETEASE, list)
                list
            } else emptyList()
        }
        val qqJob = async {
            if (qqAcc.loggedIn) {
                val freshCookie = ensureFreshQQCookie()
                val list = qq.fetchUserPlaylists(freshCookie)
                if (list.isNotEmpty()) store.saveCachedPlaylists(MusicSource.QQ, list)
                list
            } else emptyList()
        }
        val kgJob = async {
            if (kgAcc.loggedIn) {
                val list = kugou.fetchUserPlaylists(kgAcc.userId, kgAcc.cookie)
                if (list.isNotEmpty()) store.saveCachedPlaylists(MusicSource.KUGOU, list)
                list
            } else emptyList()
        }
        val kwJob = async {
            if (kwAcc.loggedIn) {
                val list = kuwo.fetchUserPlaylists(kwAcc.userId, kwAcc.cookie)
                if (list.isNotEmpty()) store.saveCachedPlaylists(MusicSource.KUWO, list)
                list
            } else emptyList()
        }

        val merged = (neJob.await() + qqJob.await() + kgJob.await() + kwJob.await())
            .sortedByDescending { it.isUserLiked }
        merged.ifEmpty { getCachedMergedPlaylists() }
    }

    suspend fun loadDiscoverSnapshot(forceRefresh: Boolean = false): DiscoverSnapshot = coroutineScope {
        val existing = cachedDiscover
        if (!forceRefresh && existing != null && existing.recPlaylists.isNotEmpty()) {
            return@coroutineScope existing
        }
        val recJob = async { fetchRecommendedPlaylists() }
        val chartJob = async { fetchTopLists() }
        val dailyJob = async { fetchDailyRecommendWithMeta() }
        val fmJob = async { fetchPersonalFmWithMeta() }

        val daily = dailyJob.await()
        val fm = fmJob.await()
        val snap = DiscoverSnapshot(
            dailyTracks = daily.tracks,
            dailySource = daily.source,
            dailyPersonalized = daily.personalized,
            fmTracks = fm.tracks,
            fmSource = fm.source,
            fmPersonalized = fm.personalized,
            recPlaylists = recJob.await(),
            charts = chartJob.await()
        )
        cachedDiscover = snap
        snap
    }

    suspend fun fetchPlaylistTracks(playlist: Playlist): List<Track> {
        val cookie = if (playlist.source == MusicSource.QQ) {
            ensureFreshQQCookie()
        } else {
            store.getAccount(playlist.source).cookie
        }
        return when (playlist.source) {
            MusicSource.NETEASE -> netease.fetchPlaylistTracks(playlist.id, cookie)
            MusicSource.QQ -> qq.fetchPlaylistTracks(playlist.id, cookie)
            MusicSource.KUGOU -> kugou.fetchPlaylistTracks(playlist.id, cookie)
            MusicSource.KUWO -> kuwo.fetchPlaylistTracks(playlist.id)
        }
    }

    suspend fun fetchChartTracks(chart: ChartItem): List<Track> {
        val cookie = store.getAccount(chart.source).cookie
        return when (chart.source) {
            MusicSource.NETEASE -> netease.fetchPlaylistTracks(chart.id, cookie)
            MusicSource.QQ -> qq.fetchChartTracks(chart.id, cookie)
            MusicSource.KUGOU -> kugou.fetchChartTracks(chart.id)
            MusicSource.KUWO -> kuwo.fetchChartTracks(chart.id)
        }
    }

    /** 拉取单个音源的公共推荐歌单曲目/热榜曲目（用于该音源未登录或个人推荐失败时的公共兜底）。 */
    private suspend fun fetchPublicTracksForSource(src: MusicSource): List<Track> {
        val cookie = store.getAccount(src).cookie
        return runCatching {
            when (src) {
                MusicSource.NETEASE -> {
                    val pl = netease.fetchRecommendedPlaylists(cookie).firstOrNull()
                    if (pl != null) netease.fetchPlaylistTracks(pl.id, cookie).take(30)
                    else netease.fetchTopLists(cookie).firstOrNull()?.let { netease.fetchPlaylistTracks(it.id, cookie).take(30) }.orEmpty()
                }
                MusicSource.QQ -> {
                    val pl = qq.fetchRecommendedPlaylists(cookie).firstOrNull()
                    if (pl != null) qq.fetchPlaylistTracks(pl.id, cookie).take(30)
                    else qq.fetchChartTracks("26", cookie).take(30)
                }
                MusicSource.KUGOU -> {
                    val pl = kugou.fetchRecommendedPlaylists().firstOrNull()
                    if (pl != null) kugou.fetchPlaylistTracks(pl.id, cookie).take(30)
                    else kugou.fetchTopLists().firstOrNull()?.let { kugou.fetchChartTracks(it.id).take(30) }.orEmpty()
                }
                MusicSource.KUWO -> {
                    val pl = kuwo.fetchRecommendedPlaylists().firstOrNull()
                    if (pl != null) kuwo.fetchPlaylistTracks(pl.id).take(30)
                    else kuwo.fetchTopLists().firstOrNull()?.let { kuwo.fetchChartTracks(it.id).take(30) }.orEmpty()
                }
            }
        }.getOrDefault(emptyList())
    }

    /** 拉取单个音源已登录账号的个人每日推荐（未登录或失败返回空）。 */
    private suspend fun fetchPersonalizedDailyForSource(src: MusicSource): List<Track> {
        val acc = store.getAccount(src)
        if (!acc.loggedIn) return emptyList()
        return runCatching {
            when (src) {
                MusicSource.NETEASE -> netease.fetchDailyRecommend(acc.cookie)
                MusicSource.QQ -> qq.fetchDailyRecommend(ensureFreshQQCookie())
                MusicSource.KUGOU -> kugou.fetchDailyRecommend(acc.userId, acc.cookie)
                MusicSource.KUWO -> kuwo.fetchDailyRecommend(acc.userId, acc.cookie)
            }
        }.getOrDefault(emptyList())
    }

    /** 拉取单个音源已登录账号的个人猜你喜欢 / FM（未登录或失败返回空）。 */
    private suspend fun fetchPersonalizedFmForSource(src: MusicSource): List<Track> {
        val acc = store.getAccount(src)
        if (!acc.loggedIn) return emptyList()
        return runCatching {
            when (src) {
                MusicSource.NETEASE -> netease.fetchPersonalFm(acc.cookie)
                MusicSource.QQ -> qq.fetchPersonalFm(ensureFreshQQCookie())
                MusicSource.KUGOU -> kugou.fetchPersonalFm(acc.userId, acc.cookie)
                MusicSource.KUWO -> kuwo.fetchDailyRecommend(acc.userId, acc.cookie).shuffled()
            }
        }.getOrDefault(emptyList())
    }

    /**
     * 按音源优先级拉取每日推荐（带来源与是否个性化元信息）：
     * - 指定音源（[onlySource] 非空或 `ONLY_ACTIVE` 模式）：只拉该指定音源；已登录先拉个人日推，失败则降级为该音源公共歌单；
     * - 优先级兜底模式：按 `sourcePriority` 高→低依次尝试已登录音源的个人日推，**高优先级拉取成功即直接胜出展示**，失败则降级下一顺位；
     *   若全部已登录音源个人日推均失败（或均未登录），再按优先级降级展示公共歌单。
     */
    suspend fun fetchDailyRecommendWithMeta(onlySource: MusicSource? = null): TrackFeedResult {
        val prefs = store.getUserPrefs()
        val order = when {
            onlySource != null -> listOf(onlySource)
            prefs.sourceMode == SourceRoutingMode.ONLY_ACTIVE -> listOf(prefs.activeSource)
            else -> prefs.normalizedPriority()
        }
        // 阶段一：高优先级已登录账号个人化日推优先，成功即返回，失败降级下一位
        for (src in order) {
            val personal = fetchPersonalizedDailyForSource(src)
            if (personal.isNotEmpty()) {
                Log.i("SonoraDiscover", "daily hit personalized source=${src.id} count=${personal.size} order=${order.joinToString(">") { it.id }}")
                return TrackFeedResult(tracks = personal, source = src, personalized = true)
            }
        }
        // 阶段二：公共歌单兜底（同样按指定音源或优先级顺序降级）
        for (src in order) {
            val pub = fetchPublicTracksForSource(src)
            if (pub.isNotEmpty()) {
                Log.i("SonoraDiscover", "daily fallback public source=${src.id} count=${pub.size}")
                return TrackFeedResult(tracks = pub, source = src, personalized = false)
            }
        }
        return TrackFeedResult()
    }

    suspend fun fetchDailyRecommend(onlySource: MusicSource? = null): List<Track> =
        fetchDailyRecommendWithMeta(onlySource).tracks

    /**
     * 按音源优先级拉取「猜你喜欢 / 私人漫游电台」：
     * - 指定音源：只拉该源个人猜你喜欢，失败回落该源公共歌单；
     * - 优先级模式：高优先级已登录音源拉取成功即直接展示，失败依次向低优先级降级，全失败再按优先级回落公共歌单。
     */
    suspend fun fetchPersonalFmWithMeta(onlySource: MusicSource? = null): TrackFeedResult {
        val prefs = store.getUserPrefs()
        val order = when {
            onlySource != null -> listOf(onlySource)
            prefs.sourceMode == SourceRoutingMode.ONLY_ACTIVE -> listOf(prefs.activeSource)
            else -> prefs.normalizedPriority()
        }
        for (src in order) {
            val personal = fetchPersonalizedFmForSource(src)
            if (personal.isNotEmpty()) {
                Log.i("SonoraDiscover", "fm hit personalized source=${src.id} count=${personal.size} order=${order.joinToString(">") { it.id }}")
                return TrackFeedResult(tracks = personal, source = src, personalized = true)
            }
        }
        for (src in order) {
            val pub = fetchPublicTracksForSource(src).shuffled()
            if (pub.isNotEmpty()) {
                Log.i("SonoraDiscover", "fm fallback public source=${src.id} count=${pub.size}")
                return TrackFeedResult(tracks = pub, source = src, personalized = false)
            }
        }
        return TrackFeedResult()
    }

    suspend fun fetchPersonalFm(onlySource: MusicSource? = null): List<Track> =
        fetchPersonalFmWithMeta(onlySource).tracks

    suspend fun fetchRecommendedPlaylists(): List<Playlist> = coroutineScope {
        val sources = store.getUserPrefs().effectiveSources()
        val neCookie = store.getAccount(MusicSource.NETEASE).cookie
        val qqCookie = store.getAccount(MusicSource.QQ).cookie
        val jobs = sources.map { src ->
            async {
                when (src) {
                    MusicSource.NETEASE -> netease.fetchRecommendedPlaylists(neCookie)
                    MusicSource.QQ -> qq.fetchRecommendedPlaylists(qqCookie)
                    MusicSource.KUGOU -> kugou.fetchRecommendedPlaylists()
                    MusicSource.KUWO -> kuwo.fetchRecommendedPlaylists()
                }
            }
        }
        interleaveAll(*jobs.map { it.await() }.toTypedArray())
    }

    suspend fun fetchCategoryPlaylists(category: String): List<Playlist> {
        val prefs = store.getUserPrefs()
        if (prefs.sourceMode == SourceRoutingMode.ONLY_ACTIVE && prefs.activeSource != MusicSource.NETEASE) {
            return fetchRecommendedPlaylists()
        }
        val neCookie = store.getAccount(MusicSource.NETEASE).cookie
        return netease.fetchCategoryPlaylists(category, neCookie)
    }

    suspend fun fetchTopLists(): List<ChartItem> = coroutineScope {
        val sources = store.getUserPrefs().effectiveSources()
        val neCookie = store.getAccount(MusicSource.NETEASE).cookie
        val qqCookie = store.getAccount(MusicSource.QQ).cookie
        val jobs = sources.map { src ->
            async {
                when (src) {
                    MusicSource.NETEASE -> netease.fetchTopLists(neCookie)
                    MusicSource.QQ -> qq.fetchTopLists(qqCookie)
                    MusicSource.KUGOU -> kugou.fetchTopLists()
                    MusicSource.KUWO -> kuwo.fetchTopLists()
                }
            }
        }
        interleaveAll(*jobs.map { it.await() }.toTypedArray())
    }

    suspend fun searchAll(keyword: String, filter: MusicSource? = null): List<Track> = coroutineScope {
        val prefs = store.getUserPrefs()
        val sources = when {
            prefs.sourceMode == SourceRoutingMode.ONLY_ACTIVE -> listOf(prefs.activeSource)
            filter != null -> listOf(filter)
            else -> prefs.effectiveSources()
        }
        val neCookie = store.getAccount(MusicSource.NETEASE).cookie
        val qqCookie = store.getAccount(MusicSource.QQ).cookie
        val jobs = sources.map { src ->
            async {
                when (src) {
                    MusicSource.NETEASE -> netease.search(keyword, neCookie)
                    MusicSource.QQ -> qq.search(keyword, qqCookie)
                    MusicSource.KUGOU -> kugou.search(keyword)
                    MusicSource.KUWO -> kuwo.search(keyword)
                }
            }
        }
        interleaveAll(*jobs.map { it.await() }.toTypedArray())
    }

    /** 检查并在必要时无感刷新 QQ 音乐 musickey，刷新成功后立即加密落盘；若并发协程刚完成刷新则重读最新存储凭据。 */
    private suspend fun ensureFreshQQCookie(forceRefresh: Boolean = false): String {
        val acc = store.getAccount(MusicSource.QQ)
        if (!acc.loggedIn || acc.cookie.isBlank()) return acc.cookie
        if ((forceRefresh || qq.isCookieNearExpiry(acc.cookie)) && qq.hasRefreshCredentials(acc.cookie)) {
            val refreshed = qq.refreshCookie(acc.cookie, force = forceRefresh)
            if (!refreshed.isNullOrBlank() && refreshed != acc.cookie) {
                store.saveAccount(acc.copy(cookie = refreshed, lastSyncTime = System.currentTimeMillis()))
                Log.i("SonoraSource", "QQ musickey auto-refreshed force=$forceRefresh")
                return refreshed
            }
            return store.getAccount(MusicSource.QQ).cookie.ifBlank { acc.cookie }
        }
        return acc.cookie
    }

    private suspend fun resolveDirectForTrack(track: Track, quality: com.sonora.car.model.QualityPref): String? {
        if (track.source == MusicSource.QQ) {
            val mid = track.mid.ifBlank { track.id }
            val freshCookie = ensureFreshQQCookie()
            val first = qq.resolveSongUrlWithDetail(mid, track.mediaMid, quality, freshCookie)
            if (!first.url.isNullOrBlank()) return first.url
            if (first.authRejected && qq.hasRefreshCredentials(freshCookie)) {
                val refreshed = ensureFreshQQCookie(forceRefresh = true)
                if (refreshed.isNotBlank() && refreshed != freshCookie) {
                    return qq.resolveSongUrlWithDetail(mid, track.mediaMid, quality, refreshed).url
                }
            }
            return null
        }
        val cookie = store.getAccount(track.source).cookie
        return when (track.source) {
            MusicSource.NETEASE -> netease.resolveSongUrl(track.id, quality, cookie)
            MusicSource.QQ -> null
            MusicSource.KUGOU -> kugou.resolveSongUrl(
                track.id,
                track.mid,
                track.mediaMid,
                quality,
                cookie
            )
            MusicSource.KUWO -> kuwo.resolveSongUrl(track.id, quality, cookie)
        }
    }

    private val nonOriginalPattern = Regex(
        "(?i)(伴奏|纯音乐|钢琴|piano|cover|翻唱|dj|remix|live|现场|karaoke|ktv|instrumental|消音|铃声|片段|加速|降调|升调|古筝|吉他版|萨克斯|口琴|笛子)"
    )

    private fun normalizeMatchText(s: String): String =
        s.lowercase().replace(Regex("[\\s\\p{Punct}（）()【】\\[\\]·\\-]+"), "")

    /**
     * 跨源候选匹配与严格准入过滤：
     * - 必须歌名命中，且原曲有明确歌手时候选歌手也必须命中（禁止同名不同歌手/纯音乐混播）；
     * - 原曲不含伴奏/纯音乐/翻唱/钢琴/DJ/Live 等标签时，候选带此类标签直接重扣分淘汰；
     * - 仅保留得分 >= 100 的高置信原唱候选，未命中时返回空列表以便正确降级到下一优先级音源。
     */
    private fun rankCrossSourceCandidates(target: Track, candidates: List<Track>): List<Track> {
        if (candidates.isEmpty()) return emptyList()
        val wantTitle = normalizeMatchText(target.title)
        val wantArtists = target.artist
            .split("/", "、", ",", "&", "·")
            .map { normalizeMatchText(it) }
            .filter { it.isNotEmpty() && it != "未知歌手" }
        val targetIsSpecial = nonOriginalPattern.containsMatchIn(target.title) ||
            nonOriginalPattern.containsMatchIn(target.album)

        val scored = candidates.mapNotNull { c ->
            val gt = normalizeMatchText(c.title)
            val ga = normalizeMatchText(c.artist)
            val titleScore = when {
                wantTitle.isEmpty() -> 0
                gt == wantTitle -> 100
                gt.contains(wantTitle) || wantTitle.contains(gt) -> 55
                else -> -100
            }
            if (titleScore <= 0) return@mapNotNull null

            val artistMatched = wantArtists.isEmpty() || wantArtists.any { wa ->
                ga == wa || ga.contains(wa) || wa.contains(ga)
            }
            if (!artistMatched) return@mapNotNull null

            var score = titleScore + if (wantArtists.isNotEmpty()) 60 else 0
            if (!targetIsSpecial) {
                val candSpecial = nonOriginalPattern.containsMatchIn(c.title) ||
                    nonOriginalPattern.containsMatchIn(c.album)
                if (candSpecial) score -= 120
            }
            if (target.durationMs > 0L && c.durationMs > 0L) {
                val diff = kotlin.math.abs(target.durationMs - c.durationMs)
                when {
                    diff <= 5_000L -> score += 25
                    diff <= 15_000L -> score += 10
                    diff > 30_000L -> score -= 50
                }
            }
            if (score >= 100) c to score else null
        }
        return scored.sortedByDescending { it.second }.map { it.first }
    }

    /**
     * 按用户设置的音源策略解析可播音频流：
     * - [SourceRoutingMode.ONLY_ACTIVE]：严格限定只使用 `activeSource`（不跨源兜底）；
     * - [SourceRoutingMode.PRIORITY_FALLBACK]：优先直连该曲所属原平台（如 QQ 歌单内点歌先直连 QQ），
     *   原平台不可播时再按 `sourcePriority` 高→低依次跨源降级兜底。
     */
    suspend fun resolvePlayableStream(track: Track): ResolvedStream? {
        val prefs = store.getUserPrefs()
        val order = when (prefs.sourceMode) {
            SourceRoutingMode.ONLY_ACTIVE -> listOf(prefs.activeSource)
            SourceRoutingMode.PRIORITY_FALLBACK -> {
                val base = prefs.normalizedPriority()
                listOf(track.source) + base.filter { it != track.source }
            }
        }
        if (track.streamUrl.startsWith("http") && order.firstOrNull() == track.source) {
            return ResolvedStream(track.streamUrl, track.source, track)
        }

        val query = "${track.title} ${track.artist.substringBefore("/").substringBefore("·")}".trim()
        Log.i(
            "SonoraSource",
            "resolve title=${track.title} orig=${track.source.id} mode=${prefs.sourceMode.id} order=${order.joinToString(">") { it.id }}"
        )

        for (src in order) {
            if (src == track.source) {
                val directUrl = if (track.streamUrl.startsWith("http")) {
                    track.streamUrl
                } else {
                    resolveDirectForTrack(track, prefs.qualityPref)
                }
                if (!directUrl.isNullOrBlank()) {
                    Log.i("SonoraSource", "hit direct source=${src.id} title=${track.title}")
                    return ResolvedStream(directUrl, src, track)
                }
                continue
            }

            val altCookie = store.getAccount(src).cookie
            val rawCandidates = runCatching {
                when (src) {
                    MusicSource.NETEASE -> netease.search(query, altCookie)
                    MusicSource.QQ -> qq.search(query, altCookie)
                    MusicSource.KUGOU -> kugou.search(query)
                    MusicSource.KUWO -> kuwo.search(query)
                }
            }.getOrDefault(emptyList())
            val ranked = rankCrossSourceCandidates(track, rawCandidates).take(2)
            for (cand in ranked) {
                val url = resolveDirectForTrack(cand, prefs.qualityPref)
                if (!url.isNullOrBlank()) {
                    Log.i(
                        "SonoraSource",
                        "hit routed source=${src.id} (orig=${track.source.id}) title=${track.title} matched=${cand.title}"
                    )
                    return ResolvedStream(url, src, cand)
                }
            }
        }
        Log.w("SonoraSource", "no playable stream for title=${track.title} mode=${prefs.sourceMode.id}")
        return null
    }

    suspend fun resolvePlayableUrl(track: Track): String? = resolvePlayableStream(track)?.url

    suspend fun fetchLyrics(track: Track): List<LyricLine> {
        val cookie = store.getAccount(track.source).cookie
        val direct = when (track.source) {
            MusicSource.NETEASE -> netease.fetchLyrics(track.id, cookie)
            MusicSource.QQ -> qq.fetchLyrics(track.mid.ifBlank { track.id }, cookie)
            MusicSource.KUGOU -> kugou.fetchLyrics(track.id, track.title, track.durationMs)
            MusicSource.KUWO -> kuwo.fetchLyrics(track.id)
        }
        if (direct.isNotEmpty()) return direct
        return kugou.fetchLyrics("", "${track.artist} - ${track.title}", track.durationMs)
    }

    suspend fun ensureLikedIdsSynced(source: MusicSource? = null, force: Boolean = false) {
        val targets = if (source != null) listOf(source) else MusicSource.entries
        for (src in targets) {
            val acc = store.getAccount(src)
            val uidMarker = acc.userId.ifBlank { acc.cookie.hashCode().toString() }
            if (!acc.loggedIn) {
                cloudLikedKeys[src]?.clear()
                cloudLikedSyncedUid.remove(src)
                continue
            }
            if (!force && cloudLikedSyncedUid[src] == uidMarker) continue
            val fetched: Set<String>? = when (src) {
                MusicSource.NETEASE -> runCatching {
                    netease.fetchLikeIds(acc.userId, acc.cookie)
                }.getOrNull()
                MusicSource.QQ -> runCatching {
                    qq.fetchLikedTrackKeys(ensureFreshQQCookie())
                }.getOrNull()
                MusicSource.KUGOU -> runCatching {
                    kugou.fetchLikedTrackKeys(acc.userId, acc.cookie)?.let { (listId, keys) ->
                        kugouLikedListId = listId
                        keys
                    }
                }.getOrNull()
                MusicSource.KUWO -> runCatching {
                    kuwo.fetchLikedTrackKeys(acc.userId, acc.cookie)?.let { (pid, keys) ->
                        kuwoLikedPlaylistId = pid
                        keys
                    }
                }.getOrNull()
            }
            if (fetched != null) {
                val bucket = cloudLikedKeys[src] ?: continue
                bucket.clear()
                bucket.addAll(fetched)
                cloudLikedSyncedUid[src] = uidMarker
                android.util.Log.i("SonoraFav", "syncLiked source=${src.id} count=${fetched.size}")
            } else {
                android.util.Log.w("SonoraFav", "syncLiked source=${src.id} failed/null")
            }
        }
    }

    private fun cloudKeysForTrack(track: Track): List<String> = when (track.source) {
        MusicSource.QQ -> listOfNotNull(
            track.id.takeIf { it.isNotBlank() },
            track.mid.takeIf { it.isNotBlank() }
        )
        MusicSource.KUGOU -> listOfNotNull(track.id.takeIf { it.isNotBlank() }?.lowercase())
        else -> listOfNotNull(track.id.takeIf { it.isNotBlank() })
    }

    fun isTrackLiked(track: Track): Boolean {
        val acc = store.getAccount(track.source)
        val uidMarker = acc.userId.ifBlank { acc.cookie.hashCode().toString() }
        if (acc.loggedIn && cloudLikedSyncedUid[track.source] == uidMarker) {
            val bucket = cloudLikedKeys[track.source]
            if (bucket != null) {
                return cloudKeysForTrack(track).any { bucket.contains(it) }
            }
        }
        return store.isLocalLiked(track.uniqueKey)
    }

    /**
     * 全音源收藏 / 取消收藏：
     * - 对应音源已登录：同步写回对应平台云端「我喜欢」并更新本地状态；
     * - 未登录：写入本地收藏集合，保证 Sonora 与桌面双向状态同步。
     * @return Pair(成功与否, 是否尝试同步到云端)
     */
    suspend fun setTrackLiked(track: Track, like: Boolean): Pair<Boolean, Boolean> {
        val acc = store.getAccount(track.source)
        if (acc.loggedIn) {
            val cloudOk = when (track.source) {
                MusicSource.NETEASE -> netease.likeTrack(track.id, like, acc.cookie)
                MusicSource.QQ -> qq.likeTrack(track, like, ensureFreshQQCookie())
                MusicSource.KUGOU -> kugou.likeTrack(track, like, acc.userId, acc.cookie, kugouLikedListId)
                MusicSource.KUWO -> kuwo.likeTrack(track, like, acc.userId, acc.cookie, kuwoLikedPlaylistId)
            }
            if (cloudOk) {
                val bucket = cloudLikedKeys[track.source]
                val keys = cloudKeysForTrack(track)
                if (bucket != null) {
                    if (like) bucket.addAll(keys) else bucket.removeAll(keys.toSet())
                }
                store.setLocalLiked(track.uniqueKey, like)
                return true to true
            }
            // 酷狗/酷我官方云歌单写接口受加密信封/接口下线限制时，优雅回落本地收藏，保证桌面与 Sonora 红心双向同步
            if (track.source == MusicSource.KUGOU || track.source == MusicSource.KUWO) {
                val bucket = cloudLikedKeys[track.source]
                val keys = cloudKeysForTrack(track)
                if (bucket != null) {
                    if (like) bucket.addAll(keys) else bucket.removeAll(keys.toSet())
                }
                store.setLocalLiked(track.uniqueKey, like)
                return true to false
            }
            return false to true
        }
        store.setLocalLiked(track.uniqueKey, like)
        return true to false
    }

    suspend fun likeTrack(track: Track, like: Boolean): Boolean = setTrackLiked(track, like).first

    suspend fun getRecentTracks(): List<Track> = store.getRecentTracks()

    suspend fun getTopLocalArtists(): List<String> {
        val recent = store.getRecentTracks()
        if (recent.isEmpty()) return listOf("周杰伦", "陈奕迅", "林俊杰", "Beyond", "五月天")
        return recent
            .map { it.artist.substringBefore(" / ").trim() }
            .filter { it.isNotBlank() && it != "未知歌手" }
            .groupingBy { it }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .map { it.key }
            .take(5)
    }

    private fun <T> interleaveAll(vararg lists: List<T>): List<T> {
        val out = mutableListOf<T>()
        val max = lists.maxOfOrNull { it.size } ?: 0
        for (i in 0 until max) {
            for (list in lists) {
                if (i < list.size) out.add(list[i])
            }
        }
        return out
    }
}
