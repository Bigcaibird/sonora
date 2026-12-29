package com.sonora.car.data.provider

import android.util.Log
import com.sonora.car.data.SonoraStore
import com.sonora.car.model.AccountInfo
import com.sonora.car.model.ChartItem
import com.sonora.car.model.LyricLine
import com.sonora.car.model.MusicSource
import com.sonora.car.model.Playlist
import com.sonora.car.model.QrPollResult
import com.sonora.car.model.QrPollStatus
import com.sonora.car.model.QrSession
import com.sonora.car.model.QualityPref
import com.sonora.car.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

class NeteaseProvider(private val client: OkHttpClient) {

    companion object {
        private const val TAG = "NeteaseProvider"
        private const val BASE = "https://music.163.com"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        fun optimizeCover(raw: String?, size: Int = 300): String {
            if (raw.isNullOrBlank()) return ""
            val https = raw.replace("http://", "https://").substringBefore("?")
            return "$https?param=${size}y${size}"
        }
    }

    private fun postWeapi(
        path: String,
        payload: JSONObject,
        cookie: String = ""
    ): Pair<JSONObject?, List<String>> {
        val cleanCookie = SonoraStore.sanitizeCookie(cookie)
        val csrf = Regex("__csrf=([^;]+)").find(cleanCookie)?.groupValues?.getOrNull(1).orEmpty()
        payload.put("csrf_token", csrf)
        val (params, encSecKey) = NeteaseCrypto.weapiEncrypt(payload.toString())

        return runCatching {
            val body = FormBody.Builder()
                .add("params", params)
                .add("encSecKey", encSecKey)
                .build()

            val baseCookie = "os=pc; appver=2.9.7;"
            val fullCookie = if (cleanCookie.isNotBlank()) "$baseCookie $cleanCookie" else baseCookie

            val req = Request.Builder()
                .url("$BASE$path?csrf_token=$csrf")
                .header("User-Agent", UA)
                .header("Referer", "$BASE/")
                .header("Origin", BASE)
                .header("Cookie", fullCookie)
                .post(body)
                .build()

            client.newCall(req).execute().use { resp ->
                val setCookies = resp.headers("Set-Cookie")
                val text = resp.body?.string().orEmpty()
                if (text.isBlank()) null to setCookies
                else JSONObject(text) to setCookies
            }
        }.onFailure {
            Log.w(TAG, "postWeapi failed: $path", it)
        }.getOrDefault(null to emptyList())
    }

    suspend fun createQrSession(): QrSession? = withContext(Dispatchers.IO) {
        val (json, _) = postWeapi(
            "/weapi/login/qrcode/unikey",
            JSONObject().put("type", 1)
        )
        val key = json?.optString("unikey").orEmpty()
        if (key.isBlank()) null
        else QrSession(
            source = MusicSource.NETEASE,
            key = key,
            qrUrl = "https://music.163.com/login?codekey=$key"
        )
    }

    suspend fun pollQrStatus(key: String): QrPollResult = withContext(Dispatchers.IO) {
        val (json, setCookies) = postWeapi(
            "/weapi/login/qrcode/client/login",
            JSONObject().put("type", 1).put("key", key)
        )
        if (json == null) return@withContext QrPollResult(QrPollStatus.ERROR, message = "网络异常")
        when (json.optInt("code", -1)) {
            800 -> QrPollResult(QrPollStatus.EXPIRED, message = "二维码已过期")
            801 -> QrPollResult(QrPollStatus.WAITING, message = "等待手机网易云扫码")
            802 -> QrPollResult(QrPollStatus.SCANNED, message = "已扫码，请在手机确认登录")
            803 -> {
                val mergedCookie = setCookies
                    .map { it.substringBefore(";") }
                    .filter { it.contains("=") }
                    .distinct()
                    .joinToString("; ")
                QrPollResult(QrPollStatus.CONFIRMED, cookie = mergedCookie, message = "登录成功")
            }
            else -> QrPollResult(QrPollStatus.ERROR, message = json.optString("message", "状态异常"))
        }
    }

    suspend fun fetchAccountInfo(cookie: String): AccountInfo? = withContext(Dispatchers.IO) {
        if (cookie.isBlank()) return@withContext null
        val (json, _) = postWeapi("/weapi/w/nuser/account/get", JSONObject(), cookie)
        val profile = json?.optJSONObject("profile") ?: return@withContext null
        val account = json.optJSONObject("account")
        val uid = profile.optLong("userId", account?.optLong("id", 0L) ?: 0L).toString()
        val nickname = profile.optString("nickname", "网易云用户")
        val vipType = profile.optInt("vipType", 0)
        AccountInfo(
            source = MusicSource.NETEASE,
            loggedIn = uid.isNotBlank() && uid != "0",
            userId = uid,
            nickname = nickname,
            vipLabel = if (vipType > 0) "黑胶 VIP" else "普通账号",
            cookie = SonoraStore.sanitizeCookie(cookie),
            lastSyncTime = System.currentTimeMillis()
        )
    }

    suspend fun fetchUserPlaylists(uid: String, cookie: String): List<Playlist> = withContext(Dispatchers.IO) {
        if (uid.isBlank()) return@withContext emptyList()
        val payload = JSONObject()
            .put("uid", uid)
            .put("limit", 40)
            .put("offset", 0)
            .put("includeVideo", false)
        val (json, _) = postWeapi("/weapi/user/playlist", payload, cookie)
        val arr = json?.optJSONArray("playlist") ?: return@withContext emptyList()
        val result = mutableListOf<Playlist>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            result.add(
                Playlist(
                    id = obj.optLong("id").toString(),
                    source = MusicSource.NETEASE,
                    title = obj.optString("name"),
                    description = obj.optString("description", "").take(60),
                    coverUrl = optimizeCover(obj.optString("coverImgUrl")),
                    trackCount = obj.optInt("trackCount", 0),
                    playCountText = formatCount(obj.optLong("playCount", 0L)),
                    isUserLiked = i == 0,
                    isCollected = obj.optBoolean("subscribed", false)
                )
            )
        }
        result
    }

    suspend fun fetchPlaylistTracks(playlistId: String, cookie: String): List<Track> = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("id", playlistId)
            .put("n", 200)
            .put("s", 0)
        val (json, _) = postWeapi("/weapi/v6/playlist/detail", payload, cookie)
        val pl = json?.optJSONObject("playlist") ?: return@withContext emptyList()
        val tracks = pl.optJSONArray("tracks") ?: return@withContext emptyList()
        parseTracksArray(tracks)
    }

    suspend fun fetchDailyRecommend(cookie: String): List<Track> = withContext(Dispatchers.IO) {
        if (cookie.isBlank()) return@withContext emptyList()
        val (json, _) = postWeapi("/weapi/v3/discovery/recommend/songs", JSONObject(), cookie)
        val arr = json?.optJSONObject("data")?.optJSONArray("dailySongs") ?: return@withContext emptyList()
        parseTracksArray(arr)
    }

    suspend fun fetchPersonalFm(cookie: String): List<Track> = withContext(Dispatchers.IO) {
        if (cookie.isBlank()) return@withContext emptyList()
        val (json, _) = postWeapi("/weapi/v1/radio/get", JSONObject(), cookie)
        val arr = json?.optJSONArray("data") ?: return@withContext emptyList()
        val out = mutableListOf<Track>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val artists = o.optJSONArray("artists")
            val album = o.optJSONObject("album")
            out.add(
                Track(
                    id = o.optLong("id").toString(),
                    source = MusicSource.NETEASE,
                    title = o.optString("name"),
                    artist = buildArtists(artists),
                    album = album?.optString("name").orEmpty(),
                    coverUrl = optimizeCover(album?.optString("picUrl")),
                    durationMs = o.optLong("duration", 0L),
                    quality = "HQ"
                )
            )
        }
        out
    }

    suspend fun fetchRecommendedPlaylists(cookie: String): List<Playlist> = withContext(Dispatchers.IO) {
        val payload = JSONObject().put("limit", 12).put("total", true).put("n", 12)
        val (json, _) = postWeapi("/weapi/personalized/playlist", payload, cookie)
        val arr = json?.optJSONArray("result") ?: return@withContext emptyList()
        val out = mutableListOf<Playlist>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                Playlist(
                    id = o.optLong("id").toString(),
                    source = MusicSource.NETEASE,
                    title = o.optString("name"),
                    description = o.optString("copywriter", "网易云精选"),
                    coverUrl = optimizeCover(o.optString("picUrl")),
                    trackCount = o.optInt("trackCount", 0),
                    playCountText = formatCount(o.optLong("playCount", 0L))
                )
            )
        }
        out
    }

    suspend fun fetchCategoryPlaylists(category: String, cookie: String): List<Playlist> = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("cat", category)
            .put("order", "hot")
            .put("limit", 12)
            .put("offset", 0)
            .put("total", true)
        val (json, _) = postWeapi("/weapi/playlist/list", payload, cookie)
        val arr = json?.optJSONArray("playlists") ?: return@withContext emptyList()
        val out = mutableListOf<Playlist>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                Playlist(
                    id = o.optLong("id").toString(),
                    source = MusicSource.NETEASE,
                    title = o.optString("name"),
                    description = o.optString("copywriter", category),
                    coverUrl = optimizeCover(o.optString("coverImgUrl")),
                    trackCount = o.optInt("trackCount", 0),
                    playCountText = formatCount(o.optLong("playCount", 0L))
                )
            )
        }
        out
    }

    suspend fun fetchTopLists(cookie: String): List<ChartItem> = withContext(Dispatchers.IO) {
        val (json, _) = postWeapi("/weapi/toplist/detail", JSONObject(), cookie)
        val arr = json?.optJSONArray("list") ?: return@withContext emptyList()
        val out = mutableListOf<ChartItem>()
        for (i in 0 until minOf(arr.length(), 10)) {
            val o = arr.getJSONObject(i)
            val topArr = o.optJSONArray("tracks")
            val topLines = mutableListOf<String>()
            if (topArr != null) {
                for (j in 0 until topArr.length()) {
                    val t = topArr.getJSONObject(j)
                    topLines.add("${t.optString("first")} - ${t.optString("second")}")
                }
            }
            out.add(
                ChartItem(
                    id = o.optLong("id").toString(),
                    source = MusicSource.NETEASE,
                    title = o.optString("name"),
                    updateFrequency = o.optString("updateFrequency", "每日更新"),
                    coverUrl = optimizeCover(o.optString("coverImgUrl")),
                    topTracks = topLines
                )
            )
        }
        out
    }

    /**
     * Uses /api/cloudsearch/pc which works reliably both logged-in and logged-out
     * and returns full album artwork (`al.picUrl`).
     */
    suspend fun search(keyword: String, cookie: String): List<Track> = withContext(Dispatchers.IO) {
        if (keyword.isBlank()) return@withContext emptyList()
        runCatching {
            val body = FormBody.Builder()
                .add("s", keyword)
                .add("type", "1")
                .add("limit", "25")
                .add("offset", "0")
                .add("total", "true")
                .build()
            val cleanCookie = SonoraStore.sanitizeCookie(cookie)
            val req = Request.Builder()
                .url("$BASE/api/cloudsearch/pc")
                .header("User-Agent", UA)
                .header("Referer", "$BASE/")
                .apply { if (cleanCookie.isNotBlank()) header("Cookie", cleanCookie) }
                .post(body)
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val songs = JSONObject(text).optJSONObject("result")?.optJSONArray("songs")
                    ?: return@use emptyList()
                parseTracksArray(songs)
            }
        }.onFailure {
            Log.w(TAG, "search failed for $keyword", it)
        }.getOrDefault(emptyList())
    }

    suspend fun resolveSongUrl(trackId: String, quality: QualityPref, cookie: String): String? =
        withContext(Dispatchers.IO) {
            val level = when (quality) {
                QualityPref.SQ -> "lossless"
                QualityPref.HQ -> "exhigh"
                QualityPref.STD -> "standard"
            }
            val payload = JSONObject()
                .put("ids", "[$trackId]")
                .put("level", level)
                .put("encodeType", "flac")
            val (json, _) = postWeapi("/weapi/song/enhance/player/url/v1", payload, cookie)
            val data = json?.optJSONArray("data")
            val url = data?.optJSONObject(0)?.optString("url").orEmpty()
            url.takeIf { it.startsWith("http") }?.replace("http://", "https://")
        }

    suspend fun fetchLyrics(trackId: String, cookie: String): List<LyricLine> = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("id", trackId)
            .put("lv", -1)
            .put("tv", -1)
        val (json, _) = postWeapi("/weapi/song/lyric", payload, cookie)
        val raw = json?.optJSONObject("lrc")?.optString("lyric").orEmpty()
        LrcParser.parse(raw)
    }

    suspend fun likeTrack(trackId: String, like: Boolean, cookie: String): Boolean = withContext(Dispatchers.IO) {
        if (cookie.isBlank()) return@withContext false
        val payload = JSONObject()
            .put("trackId", trackId)
            .put("like", like)
            .put("alg", "itembased")
            .put("time", 3)
        val (json, _) = postWeapi("/weapi/radio/like", payload, cookie)
        val code = json?.optInt("code", -1) ?: -1
        android.util.Log.i("NeteaseProvider", "likeTrack id=$trackId like=$like code=$code body=${json?.toString()?.take(180)}")
        code == 200
    }

    suspend fun fetchLikeIds(uid: String, cookie: String): Set<String>? = withContext(Dispatchers.IO) {
        if (uid.isBlank() || cookie.isBlank()) return@withContext null
        val payload = JSONObject().put("uid", uid)
        val (json, _) = postWeapi("/weapi/song/like/get", payload, cookie)
        if (json?.optInt("code", -1) != 200) return@withContext null
        val arr = json.optJSONArray("ids") ?: return@withContext emptySet()
        val set = HashSet<String>(arr.length())
        for (i in 0 until arr.length()) {
            val id = arr.optLong(i, -1L)
            if (id > 0L) set.add(id.toString())
        }
        set
    }

    private fun parseTracksArray(arr: JSONArray): List<Track> {
        val out = mutableListOf<Track>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val ar = o.optJSONArray("ar") ?: o.optJSONArray("artists")
            val al = o.optJSONObject("al") ?: o.optJSONObject("album")
            out.add(
                Track(
                    id = o.optLong("id").toString(),
                    source = MusicSource.NETEASE,
                    title = o.optString("name"),
                    artist = buildArtists(ar),
                    album = al?.optString("name").orEmpty(),
                    coverUrl = optimizeCover(al?.optString("picUrl")),
                    durationMs = o.optLong("dt", o.optLong("duration", 0L)),
                    quality = if (o.optJSONObject("sq") != null) "SQ" else "HQ"
                )
            )
        }
        return out
    }

    private fun buildArtists(arr: JSONArray?): String {
        if (arr == null || arr.length() == 0) return "未知歌手"
        val names = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val n = arr.optJSONObject(i)?.optString("name").orEmpty()
            if (n.isNotBlank()) names.add(n)
        }
        return names.joinToString(" / ").ifBlank { "未知歌手" }
    }

    private fun formatCount(count: Long): String = when {
        count >= 100_000_000L -> String.format("%.1f亿", count / 100_000_000.0)
        count >= 10_000L -> "${count / 10_000L}万"
        count > 0L -> count.toString()
        else -> ""
    }
}

object LrcParser {
    private val lineRegex = Regex("\\[(\\d{1,2}):(\\d{2})(?:\\.(\\d{1,3}))?](.*)")

    fun parse(raw: String): List<LyricLine> {
        if (raw.isBlank()) return emptyList()
        val lines = mutableListOf<LyricLine>()
        raw.lineSequence().forEach { line ->
            val m = lineRegex.find(line) ?: return@forEach
            val min = m.groupValues[1].toLongOrNull() ?: 0L
            val sec = m.groupValues[2].toLongOrNull() ?: 0L
            val msPart = m.groupValues[3]
            val ms = when (msPart.length) {
                3 -> msPart.toLongOrNull() ?: 0L
                2 -> (msPart.toLongOrNull() ?: 0L) * 10L
                1 -> (msPart.toLongOrNull() ?: 0L) * 100L
                else -> 0L
            }
            val text = m.groupValues[4].trim()
            if (text.isNotBlank()) {
                lines.add(LyricLine(min * 60_000L + sec * 1_000L + ms, text))
            }
        }
        return lines.sortedBy { it.timeMs }
    }
}
