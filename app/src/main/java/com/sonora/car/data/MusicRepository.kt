package com.sonora.car.data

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
import com.sonora.car.model.Track
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

data class DiscoverSnapshot(
    val dailyTracks: List<Track> = emptyList(),
    val fmTracks: List<Track> = emptyList(),
    val recPlaylists: List<Playlist> = emptyList(),
    val charts: List<ChartItem> = emptyList()
)

class MusicRepository(private val store: SonoraStore) {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    val netease = NeteaseProvider(httpClient)
    val qq = QQMusicProvider(httpClient)

    // In-memory cache so theme recreate() renders Discover instantaneously without losing state
    @Volatile
    var cachedDiscover: DiscoverSnapshot? = null
        private set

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

    fun logout(source: MusicSource) {
        store.clearAccount(source)
    }

    suspend fun getCachedMergedPlaylists(): List<Playlist> {
        val ne = store.getCachedPlaylists(MusicSource.NETEASE)
        val q = store.getCachedPlaylists(MusicSource.QQ)
        return (ne + q).sortedByDescending { it.isUserLiked }
    }

    suspend fun syncAllUserPlaylists(): List<Playlist> = coroutineScope {
        val neAcc = store.getAccount(MusicSource.NETEASE)
        val qqAcc = store.getAccount(MusicSource.QQ)

        val neJob = async {
            if (neAcc.loggedIn) {
                val list = netease.fetchUserPlaylists(neAcc.userId, neAcc.cookie)
                if (list.isNotEmpty()) store.saveCachedPlaylists(MusicSource.NETEASE, list)
                list
            } else emptyList()
        }
        val qqJob = async {
            if (qqAcc.loggedIn) {
                val list = qq.fetchUserPlaylists(qqAcc.cookie)
                if (list.isNotEmpty()) store.saveCachedPlaylists(MusicSource.QQ, list)
                list
            } else emptyList()
        }

        val merged = (neJob.await() + qqJob.await()).sortedByDescending { it.isUserLiked }
        merged.ifEmpty { getCachedMergedPlaylists() }
    }

    suspend fun loadDiscoverSnapshot(forceRefresh: Boolean = false): DiscoverSnapshot = coroutineScope {
        val existing = cachedDiscover
        if (!forceRefresh && existing != null && existing.recPlaylists.isNotEmpty()) {
            return@coroutineScope existing
        }
        val recJob = async { fetchRecommendedPlaylists() }
        val chartJob = async { fetchTopLists() }
        val dailyJob = async { fetchDailyRecommend() }
        val fmJob = async { fetchPersonalFm() }

        val snap = DiscoverSnapshot(
            dailyTracks = dailyJob.await(),
            fmTracks = fmJob.await(),
            recPlaylists = recJob.await(),
            charts = chartJob.await()
        )
        cachedDiscover = snap
        snap
    }

    suspend fun fetchPlaylistTracks(playlist: Playlist): List<Track> {
        val cookie = store.getAccount(playlist.source).cookie
        return when (playlist.source) {
            MusicSource.NETEASE -> netease.fetchPlaylistTracks(playlist.id, cookie)
            MusicSource.QQ -> qq.fetchPlaylistTracks(playlist.id, cookie)
        }
    }

    suspend fun fetchChartTracks(chart: ChartItem): List<Track> {
        val cookie = store.getAccount(chart.source).cookie
        return when (chart.source) {
            MusicSource.NETEASE -> netease.fetchPlaylistTracks(chart.id, cookie)
            MusicSource.QQ -> qq.fetchChartTracks(chart.id, cookie)
        }
    }

    suspend fun fetchDailyRecommend(): List<Track> {
        val neAcc = store.getAccount(MusicSource.NETEASE)
        if (neAcc.loggedIn) {
            val daily = netease.fetchDailyRecommend(neAcc.cookie)
            if (daily.isNotEmpty()) return daily
        }
        val charts = fetchTopLists()
        val first = charts.firstOrNull() ?: return emptyList()
        return fetchChartTracks(first).take(30)
    }

    suspend fun fetchPersonalFm(): List<Track> {
        val neAcc = store.getAccount(MusicSource.NETEASE)
        if (neAcc.loggedIn) {
            val fm = netease.fetchPersonalFm(neAcc.cookie)
            if (fm.isNotEmpty()) return fm
        }
        return fetchDailyRecommend().shuffled()
    }

    suspend fun fetchRecommendedPlaylists(): List<Playlist> = coroutineScope {
        val neCookie = store.getAccount(MusicSource.NETEASE).cookie
        val qqCookie = store.getAccount(MusicSource.QQ).cookie
        val neJob = async { netease.fetchRecommendedPlaylists(neCookie) }
        val qqJob = async { qq.fetchRecommendedPlaylists(qqCookie) }
        interleave(neJob.await(), qqJob.await())
    }

    suspend fun fetchCategoryPlaylists(category: String): List<Playlist> {
        val neCookie = store.getAccount(MusicSource.NETEASE).cookie
        return netease.fetchCategoryPlaylists(category, neCookie)
    }

    suspend fun fetchTopLists(): List<ChartItem> = coroutineScope {
        val neCookie = store.getAccount(MusicSource.NETEASE).cookie
        val qqCookie = store.getAccount(MusicSource.QQ).cookie
        val neJob = async { netease.fetchTopLists(neCookie) }
        val qqJob = async { qq.fetchTopLists(qqCookie) }
        interleave(neJob.await(), qqJob.await())
    }

    suspend fun searchAll(keyword: String, filter: MusicSource? = null): List<Track> = coroutineScope {
        val neCookie = store.getAccount(MusicSource.NETEASE).cookie
        val qqCookie = store.getAccount(MusicSource.QQ).cookie
        val neJob = async {
            if (filter == null || filter == MusicSource.NETEASE) netease.search(keyword, neCookie)
            else emptyList()
        }
        val qqJob = async {
            if (filter == null || filter == MusicSource.QQ) qq.search(keyword, qqCookie)
            else emptyList()
        }
        interleave(neJob.await(), qqJob.await())
    }

    suspend fun resolvePlayableUrl(track: Track): String? {
        if (track.streamUrl.startsWith("http")) return track.streamUrl
        val prefs = store.getUserPrefs()
        val primaryCookie = store.getAccount(track.source).cookie

        val primaryUrl = when (track.source) {
            MusicSource.NETEASE -> netease.resolveSongUrl(track.id, prefs.qualityPref, primaryCookie)
            MusicSource.QQ -> qq.resolveSongUrl(
                track.mid.ifBlank { track.id },
                track.mediaMid,
                prefs.qualityPref,
                primaryCookie
            )
        }
        if (!primaryUrl.isNullOrBlank()) return primaryUrl

        if (!prefs.crossFallback) return null

        val altSource = if (track.source == MusicSource.NETEASE) MusicSource.QQ else MusicSource.NETEASE
        val altCookie = store.getAccount(altSource).cookie
        val query = "${track.title} ${track.artist.substringBefore("/")}".trim()
        val candidates = when (altSource) {
            MusicSource.NETEASE -> netease.search(query, altCookie)
            MusicSource.QQ -> qq.search(query, altCookie)
        }
        val matched = candidates.firstOrNull() ?: return null
        return when (altSource) {
            MusicSource.NETEASE -> netease.resolveSongUrl(matched.id, prefs.qualityPref, altCookie)
            MusicSource.QQ -> qq.resolveSongUrl(
                matched.mid.ifBlank { matched.id },
                matched.mediaMid,
                prefs.qualityPref,
                altCookie
            )
        }
    }

    suspend fun fetchLyrics(track: Track): List<LyricLine> {
        val cookie = store.getAccount(track.source).cookie
        return when (track.source) {
            MusicSource.NETEASE -> netease.fetchLyrics(track.id, cookie)
            MusicSource.QQ -> qq.fetchLyrics(track.mid.ifBlank { track.id }, cookie)
        }
    }

    suspend fun likeTrack(track: Track, like: Boolean): Boolean {
        val cookie = store.getAccount(track.source).cookie
        return if (track.source == MusicSource.NETEASE) {
            netease.likeTrack(track.id, like, cookie)
        } else {
            false
        }
    }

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

    private fun <T> interleave(a: List<T>, b: List<T>): List<T> {
        val out = mutableListOf<T>()
        val max = maxOf(a.size, b.size)
        for (i in 0 until max) {
            if (i < a.size) out.add(a[i])
            if (i < b.size) out.add(b[i])
        }
        return out
    }
}
