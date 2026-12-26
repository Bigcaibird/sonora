package com.sonora.car.data.provider

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import com.sonora.car.data.SonoraStore
import com.sonora.car.model.AccountInfo
import com.sonora.car.model.ChartItem
import com.sonora.car.model.LyricLine
import com.sonora.car.model.MusicSource
import com.sonora.car.model.Playlist
import com.sonora.car.model.QrPollResult
import com.sonora.car.model.QrPollStatus
import com.sonora.car.model.QualityPref
import com.sonora.car.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest

data class KugouQrSession(
    val qrcodeKey: String,
    val qrBitmap: Bitmap
)

/**
 * Direct Kugou Music provider:
 * - Official Kugou App QR login via `login-user.kugou.com/v2/qrcode` + `v2/get_userinfo_qrcode`
 * - Search, top charts, recommended playlists, user playlists, LRC lyrics & audio URL resolution
 */
class KugouProvider(private val client: OkHttpClient) {

    companion object {
        private const val TAG = "KugouProvider"
        private const val WEB_SALT = "NVPh5oo715z5DIWAeQlhMDsWXXQV4hwt"
        private const val APP_SALT = "LnT6xpN3khm36zse0QzvmgTZ3waWdRSA"
        private const val MID = "286974383886022203545511837994020015101"
        private const val UUID_STR = "-"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }

    @Volatile
    private var cachedDfid: String = "-"
    private val hashToFileId = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun ensureDfid(): String {
        val cur = cachedDfid
        if (cur.isNotBlank() && cur != "-") return cur
        val ts = (System.currentTimeMillis() / 1000L).toString()
        val params = linkedMapOf(
            "appid" to "3116",
            "clientver" to "11440",
            "clienttime" to ts,
            "mid" to MID,
            "uuid" to UUID_STR,
            "dfid" to "-",
            "platid" to "4"
        )
        val bodyStr = JSONObject()
            .put("mid", MID)
            .put("uuid", UUID_STR)
            .put("appid", "3116")
            .put("userid", "0")
            .toString()
        params["signature"] = signApp(params, bodyStr)
        val req = Request.Builder()
            .url("https://userservice.kugou.com/risk/v3/r_register_dev?${buildQuery(params)}")
            .header("User-Agent", UA)
            .post(bodyStr.toRequestBody(JSON_MEDIA))
            .build()
        runCatching {
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val dfid = JSONObject(text).optJSONObject("data")?.optString("dfid").orEmpty()
                if (dfid.isNotBlank() && dfid != "-") cachedDfid = dfid
            }
        }
        return cachedDfid
    }

    private fun Request.Builder.withKugouClientHeaders(dfid: String, ts: String): Request.Builder = this
        .header("User-Agent", UA)
        .header("kg-rc", "1")
        .header("kg-thash", "5d816a0")
        .header("kg-rec", "1")
        .header("kg-rf", "B9EDA08A64250DEFFBCADDEE00F8F25F")
        .header("dfid", dfid)
        .header("mid", MID)
        .header("clienttime", ts)

    private fun md5(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun signWeb(params: Map<String, String>): String {
        val body = params.entries.sortedBy { it.key }.joinToString("") { "${it.key}=${it.value}" }
        return md5(WEB_SALT + body + WEB_SALT).uppercase()
    }

    private fun signApp(params: Map<String, String>, jsonBody: String = ""): String {
        val body = params.entries.sortedBy { it.key }.joinToString("") { "${it.key}=${it.value}" }
        return md5(APP_SALT + body + jsonBody + APP_SALT)
    }

    private fun buildQuery(params: Map<String, String>): String =
        params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }

    private fun parseTokenAndUid(cookie: String): Pair<String, String> {
        val clean = SonoraStore.sanitizeCookie(cookie)
        val token = Regex("(?:^|;\\s*)token=([^;]+)").find(clean)?.groupValues?.getOrNull(1).orEmpty()
        val uid = Regex("(?:^|;\\s*)(?:userid|KugooID)=([^;]+)").find(clean)?.groupValues?.getOrNull(1).orEmpty()
        return token to uid
    }

    private fun normalizeCover(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.replace("{size}", "400").replace("http://", "https://")
    }

    private fun getJson(url: String, headers: Map<String, String> = emptyMap()): JSONObject? {
        return runCatching {
            val builder = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
            headers.forEach { (k, v) -> builder.header(k, v) }
            client.newCall(builder.build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (text.isBlank()) null else JSONObject(text)
            }
        }.onFailure {
            Log.w(TAG, "getJson failed: $url", it)
        }.getOrNull()
    }

    suspend fun createQrSession(): KugouQrSession? = withContext(Dispatchers.IO) {
        val ts = System.currentTimeMillis().toString()
        val params = linkedMapOf(
            "appid" to "1001",
            "clientver" to "1000",
            "clienttime" to ts,
            "mid" to MID,
            "uuid" to UUID_STR,
            "dfid" to "-",
            "plat" to "4",
            "type" to "1",
            "srcappid" to "2919",
            "qrcode_txt" to "https://h5.kugou.com/apps/loginQRCode/html/index.html?appid=3116&"
        )
        params["signature"] = signWeb(params)
        val json = getJson("https://login-user.kugou.com/v2/qrcode?${buildQuery(params)}") ?: return@withContext null
        val data = json.optJSONObject("data") ?: return@withContext null
        val key = data.optString("qrcode")
        val imgB64 = data.optString("qrcode_img").substringAfter("base64,", "")
        if (key.isBlank() || imgB64.isBlank()) return@withContext null
        val bytes = runCatching { Base64.decode(imgB64, Base64.DEFAULT) }.getOrNull() ?: return@withContext null
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@withContext null
        KugouQrSession(qrcodeKey = key, qrBitmap = bmp)
    }

    suspend fun pollQrStatus(qrcodeKey: String): QrPollResult = withContext(Dispatchers.IO) {
        val ts = System.currentTimeMillis().toString()
        val params = linkedMapOf(
            "appid" to "3116",
            "clientver" to "1000",
            "clienttime" to ts,
            "mid" to MID,
            "uuid" to UUID_STR,
            "dfid" to "-",
            "plat" to "4",
            "srcappid" to "2919",
            "qrcode" to qrcodeKey
        )
        params["signature"] = signWeb(params)
        val json = getJson("https://login-user.kugou.com/v2/get_userinfo_qrcode?${buildQuery(params)}")
            ?: return@withContext QrPollResult(QrPollStatus.ERROR, message = "网络异常，正在重试")
        val data = json.optJSONObject("data")
            ?: return@withContext QrPollResult(QrPollStatus.WAITING, message = "请使用酷狗音乐 App 扫码登录")
        when (data.optInt("status", -1)) {
            0 -> QrPollResult(QrPollStatus.EXPIRED, message = "二维码已过期，请刷新")
            1 -> QrPollResult(QrPollStatus.WAITING, message = "请使用酷狗音乐 App 扫码登录")
            2 -> QrPollResult(QrPollStatus.SCANNED, message = "已扫码，请在手机端确认")
            4 -> {
                val token = data.optString("token")
                val uid = data.optString("userid")
                val nickname = data.optString("nickname", "酷狗用户")
                val vipType = data.optInt("vip_type", 0)
                if (token.isBlank() || uid.isBlank()) {
                    QrPollResult(QrPollStatus.ERROR, message = "登录凭据不完整")
                } else {
                    val cookie = "token=$token; userid=$uid; nickname=$nickname; vip_type=$vipType"
                    QrPollResult(QrPollStatus.CONFIRMED, cookie = cookie, message = "登录成功")
                }
            }
            else -> QrPollResult(QrPollStatus.WAITING, message = "等待酷狗 App 扫码...")
        }
    }

    fun buildAccountFromCookie(cookie: String): AccountInfo? {
        val clean = SonoraStore.sanitizeCookie(cookie)
        val (token, uid) = parseTokenAndUid(clean)
        if (token.isBlank() || uid.isBlank()) return null
        val nick = Regex("(?:^|;\\s*)nickname=([^;]+)").find(clean)?.groupValues?.getOrNull(1)
            ?.takeIf { it.isNotBlank() } ?: "酷狗用户 $uid"
        val vipType = Regex("(?:^|;\\s*)vip_type=(\\d+)").find(clean)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        return AccountInfo(
            source = MusicSource.KUGOU,
            loggedIn = true,
            userId = uid,
            nickname = nick,
            vipLabel = if (vipType > 0) "酷狗 VIP" else "酷狗账号",
            cookie = clean
        )
    }

    suspend fun fetchUserPlaylists(userId: String, cookie: String): List<Playlist> = withContext(Dispatchers.IO) {
        val (token, uid) = parseTokenAndUid(cookie)
        val realUid = userId.ifBlank { uid }
        if (token.isBlank() || realUid.isBlank()) return@withContext emptyList()
        val ts = (System.currentTimeMillis() / 1000L).toString()
        val dfid = ensureDfid()
        val params = linkedMapOf(
            "appid" to "3116",
            "clientver" to "11440",
            "clienttime" to ts,
            "mid" to MID,
            "uuid" to UUID_STR,
            "dfid" to dfid,
            "plat" to "1",
            "userid" to realUid,
            "token" to token
        )
        val bodyObj = JSONObject()
            .put("userid", realUid.toLongOrNull() ?: 0L)
            .put("token", token)
            .put("total_ver", 979)
            .put("type", 2)
            .put("page", 1)
            .put("pagesize", 50)
        val bodyStr = bodyObj.toString()
        params["signature"] = signApp(params, bodyStr)
        val req = Request.Builder()
            .url("https://gateway.kugou.com/v7/get_all_list?${buildQuery(params)}")
            .withKugouClientHeaders(dfid, ts)
            .header("x-router", "cloudlist.service.kugou.com")
            .post(bodyStr.toRequestBody(JSON_MEDIA))
            .build()
        val out = mutableListOf<Playlist>()
        runCatching {
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                Log.i(TAG, "fetchUserPlaylists http=${resp.code} body=${text.take(300)}")
                if (text.isBlank()) return@use
                val info = JSONObject(text).optJSONObject("data")?.optJSONArray("info") ?: return@use
                for (i in 0 until info.length()) {
                    val o = info.optJSONObject(i) ?: continue
                    val listId = o.optString("global_collection_id").ifBlank { o.optString("listid") }
                    val name = o.optString("name")
                    if (listId.isBlank() || name.isBlank()) continue
                    val isLiked = name.contains("我喜欢") || o.optInt("type") == 2
                    out.add(
                        Playlist(
                            id = "user:$listId",
                            source = MusicSource.KUGOU,
                            title = name,
                            coverUrl = normalizeCover(o.optString("pic")),
                            trackCount = o.optInt("count", 0),
                            isUserLiked = isLiked
                        )
                    )
                }
            }
        }
        out
    }

    /** 拉取酷狗「我喜欢」歌单的全部曲目 Hash（小写）集合，返回 Pair(listId, hashSet)；失败返回 null 以保留本地收藏。 */
    suspend fun fetchLikedTrackKeys(userId: String, cookie: String): Pair<Int, Set<String>>? = withContext(Dispatchers.IO) {
        val (token, uid) = parseTokenAndUid(cookie)
        val realUid = userId.ifBlank { uid }
        if (token.isBlank() || realUid.isBlank()) return@withContext null
        val playlists = fetchUserPlaylists(realUid, cookie)
        if (playlists.isEmpty()) return@withContext null
        val liked = playlists.firstOrNull { it.isUserLiked } ?: return@withContext null
        val tracks = fetchPlaylistTracks(liked.id, cookie)
        val set = HashSet<String>(tracks.size)
        for (t in tracks) {
            if (t.id.isNotBlank()) set.add(t.id.lowercase())
        }
        val listId = liked.id.removePrefix("user:").toIntOrNull() ?: 2
        listId to set
    }

    /** 云端收藏 / 取消收藏酷狗曲目到「我喜欢」歌单。 */
    suspend fun likeTrack(
        track: Track,
        like: Boolean,
        userId: String,
        cookie: String,
        likedListId: Int = 2
    ): Boolean = withContext(Dispatchers.IO) {
        val (token, uid) = parseTokenAndUid(cookie)
        val realUid = userId.ifBlank { uid }
        if (token.isBlank() || realUid.isBlank() || track.id.isBlank()) return@withContext false
        val ts = (System.currentTimeMillis() / 1000L).toString()
        val dfid = ensureDfid()
        val hashUpper = track.id.uppercase()
        val hashLower = track.id.lowercase()

        if (like) {
            val params = linkedMapOf(
                "appid" to "3116",
                "clientver" to "11440",
                "clienttime" to ts,
                "mid" to MID,
                "uuid" to UUID_STR,
                "dfid" to dfid,
                "userid" to realUid,
                "token" to token,
                "last_time" to ts,
                "last_area" to "gztx"
            )
            val songName = if (track.artist.isNotBlank()) "${track.artist} - ${track.title}" else track.title
            val songItem = JSONObject()
                .put("number", 1)
                .put("name", songName)
                .put("hash", hashUpper)
                .put("size", 0)
                .put("sort", 0)
                .put("timelen", track.durationMs)
                .put("bitrate", 0)
                .put("album_id", track.mid)
                .put("mixsongid", track.mediaMid.toLongOrNull() ?: 0L)
            val bodyObj = JSONObject()
                .put("userid", realUid.toLongOrNull() ?: 0L)
                .put("token", token)
                .put("listid", likedListId)
                .put("list_ver", 0)
                .put("type", 0)
                .put("slow_upload", 1)
                .put("scene", "false;null")
                .put("data", org.json.JSONArray().put(songItem))
            val bodyStr = bodyObj.toString()
            params["signature"] = signApp(params, bodyStr)
            val req = Request.Builder()
                .url("https://gateway.kugou.com/cloudlist.service/v6/add_song?${buildQuery(params)}")
                .withKugouClientHeaders(dfid, ts)
                .post(bodyStr.toRequestBody(JSON_MEDIA))
                .build()
            return@withContext runCatching {
                client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    Log.i(TAG, "likeTrack v6/add_song hash=$hashLower listId=$likedListId http=${resp.code} body=${text.take(220)}")
                    if (text.isBlank()) return@use false
                    val json = JSONObject(text)
                    val ok = json.optInt("status", 0) == 1 || json.optInt("error_code", -1) == 0
                    if (ok) {
                        val fileId = json.optJSONArray("data")?.optJSONObject(0)?.optLong("fileid", 0L)
                            ?: json.optJSONObject("data")?.optJSONArray("info")?.optJSONObject(0)?.optLong("fileid", 0L)
                            ?: 0L
                        if (fileId > 0L) hashToFileId[hashLower] = fileId
                    }
                    ok
                }
            }.getOrDefault(false)
        } else {
            val fileId = hashToFileId[hashLower] ?: 0L
            if (fileId <= 0L) {
                Log.i(TAG, "likeTrack v4/delete_songs skipped: missing fileid for hash=$hashLower")
                return@withContext false
            }
            val params = linkedMapOf(
                "appid" to "3116",
                "clientver" to "11440",
                "clienttime" to ts,
                "mid" to MID,
                "uuid" to UUID_STR,
                "dfid" to dfid,
                "userid" to realUid,
                "token" to token
            )
            val bodyObj = JSONObject()
                .put("userid", realUid.toLongOrNull() ?: 0L)
                .put("token", token)
                .put("listid", likedListId)
                .put("type", 0)
                .put("data", org.json.JSONArray().put(JSONObject().put("fileid", fileId)))
            val bodyStr = bodyObj.toString()
            params["signature"] = signApp(params, bodyStr)
            val req = Request.Builder()
                .url("https://gateway.kugou.com/v4/delete_songs?${buildQuery(params)}")
                .withKugouClientHeaders(dfid, ts)
                .header("x-router", "cloudlist.service.kugou.com")
                .post(bodyStr.toRequestBody(JSON_MEDIA))
                .build()
            return@withContext runCatching {
                client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    Log.i(TAG, "likeTrack v4/delete_songs hash=$hashLower fileId=$fileId listId=$likedListId http=${resp.code} body=${text.take(220)}")
                    if (text.isBlank()) return@use false
                    val json = JSONObject(text)
                    val ok = json.optInt("status", 0) == 1 || json.optInt("error_code", -1) == 0
                    if (ok) hashToFileId.remove(hashLower)
                    ok
                }
            }.getOrDefault(false)
        }
    }

    /** 拉取酷狗已登录账号的「每日推荐」（`everydayrec.service.kugou.com/everyday_song_recommend`）。 */
    suspend fun fetchDailyRecommend(userId: String, cookie: String): List<Track> = withContext(Dispatchers.IO) {
        val (token, uid) = parseTokenAndUid(cookie)
        val realUid = userId.ifBlank { uid }
        if (token.isBlank() || realUid.isBlank()) return@withContext emptyList()
        val ts = (System.currentTimeMillis() / 1000L).toString()
        val dfid = ensureDfid()
        val params = linkedMapOf(
            "appid" to "3116",
            "clientver" to "11440",
            "clienttime" to ts,
            "mid" to MID,
            "uuid" to UUID_STR,
            "dfid" to dfid,
            "userid" to realUid,
            "token" to token,
            "platform" to "android"
        )
        params["signature"] = signApp(params)
        val json = getJson(
            "https://gateway.kugou.com/everydayrec.service/everyday_song_recommend?${buildQuery(params)}",
            mapOf(
                "kg-rc" to "1",
                "kg-thash" to "5d816a0",
                "kg-rec" to "1",
                "kg-rf" to "B9EDA08A64250DEFFBCADDEE00F8F25F",
                "dfid" to dfid,
                "mid" to MID,
                "clienttime" to ts
            )
        )
        val list = json?.optJSONObject("data")?.optJSONArray("song_list")
            ?: json?.optJSONObject("data")?.optJSONArray("info")
        if (list != null && list.length() > 0) {
            val tracks = parseTrackArray(list)
            Log.i(TAG, "fetchDailyRecommend count=${tracks.size}")
            return@withContext tracks
        }
        emptyList()
    }

    /** 拉取酷狗已登录账号的「猜你喜欢 / 私人 FM」。 */
    suspend fun fetchPersonalFm(userId: String, cookie: String): List<Track> = withContext(Dispatchers.IO) {
        val (token, uid) = parseTokenAndUid(cookie)
        val realUid = userId.ifBlank { uid }
        if (token.isBlank() || realUid.isBlank()) return@withContext emptyList()
        val ts = (System.currentTimeMillis() / 1000L).toString()
        val dfid = ensureDfid()
        val params = linkedMapOf(
            "appid" to "3116",
            "clientver" to "11440",
            "clienttime" to ts,
            "mid" to MID,
            "uuid" to UUID_STR,
            "dfid" to dfid,
            "userid" to realUid,
            "token" to token,
            "action" to "play",
            "song_pool_id" to "0",
            "pagesize" to "20"
        )
        params["signature"] = signApp(params)
        val json = getJson(
            "https://gateway.kugou.com/v1/personal_recommend?${buildQuery(params)}",
            mapOf(
                "x-router" to "persongrec.service.kugou.com",
                "kg-rc" to "1",
                "kg-thash" to "5d816a0",
                "kg-rec" to "1",
                "kg-rf" to "B9EDA08A64250DEFFBCADDEE00F8F25F",
                "dfid" to dfid,
                "mid" to MID,
                "clienttime" to ts
            )
        )
        val list = json?.optJSONObject("data")?.optJSONArray("song_list")
            ?: json?.optJSONObject("data")?.optJSONArray("info")
        if (list != null && list.length() > 0) {
            val tracks = parseTrackArray(list)
            Log.i(TAG, "fetchPersonalFm count=${tracks.size}")
            return@withContext tracks
        }
        emptyList()
    }

    suspend fun fetchRecommendedPlaylists(): List<Playlist> = withContext(Dispatchers.IO) {
        val url = "http://mobilecdnbj.kugou.com/api/v5/special/recommend" +
            "?recommend_expire=0&sign=52186982747e1404d426fa3f2a1e8ee4&plat=0&uid=0" +
            "&version=9108&page=1&area_code=1&appid=1005&mid=286974383886022203545511837994020015101&_t=1545746286"
        val json = getJson(url) ?: return@withContext emptyList()
        val list = json.optJSONObject("data")?.optJSONArray("list") ?: return@withContext emptyList()
        val out = mutableListOf<Playlist>()
        for (i in 0 until minOf(list.length(), 10)) {
            val o = list.optJSONObject(i) ?: continue
            val id = o.optString("specialid")
            val name = o.optString("specialname")
            if (id.isBlank() || name.isBlank()) continue
            val playCount = o.optLong("playcount", 0L)
            out.add(
                Playlist(
                    id = id,
                    source = MusicSource.KUGOU,
                    title = name,
                    description = o.optString("reason"),
                    coverUrl = normalizeCover(o.optString("imgurl")),
                    trackCount = o.optInt("songcount", 0),
                    playCountText = formatPlayCount(playCount)
                )
            )
        }
        out
    }

    suspend fun fetchTopLists(): List<ChartItem> = withContext(Dispatchers.IO) {
        val url = "http://mobilecdnbj.kugou.com/api/v3/rank/list" +
            "?version=9108&plat=0&showtype=2&parentid=0&apiver=6&area_code=1&withsong=0&with_res_tag=0"
        val json = getJson(url) ?: return@withContext emptyList()
        val info = json.optJSONObject("data")?.optJSONArray("info") ?: return@withContext emptyList()
        val out = mutableListOf<ChartItem>()
        for (i in 0 until minOf(info.length(), 6)) {
            val o = info.optJSONObject(i) ?: continue
            val id = o.optString("rankid")
            val name = o.optString("rankname")
            if (id.isBlank() || name.isBlank()) continue
            out.add(
                ChartItem(
                    id = id,
                    source = MusicSource.KUGOU,
                    title = name,
                    updateFrequency = o.optString("update_frequency", "每日更新"),
                    coverUrl = normalizeCover(o.optString("imgurl").ifBlank { o.optString("banner7url") })
                )
            )
        }
        out
    }

    suspend fun fetchChartTracks(rankId: String): List<Track> = withContext(Dispatchers.IO) {
        val url = "http://mobilecdnbj.kugou.com/api/v3/rank/song" +
            "?version=9108&ranktype=1&plat=0&pagesize=40&area_code=1&page=1&rankid=$rankId&with_res_tag=0"
        val json = getJson(url) ?: return@withContext emptyList()
        val info = json.optJSONObject("data")?.optJSONArray("info") ?: return@withContext emptyList()
        parseTrackArray(info)
    }

    suspend fun fetchPlaylistTracks(playlistId: String, cookie: String = ""): List<Track> = withContext(Dispatchers.IO) {
        if (playlistId.startsWith("user:")) {
            val gid = playlistId.removePrefix("user:")
            val (token, uid) = parseTokenAndUid(cookie)
            if (token.isNotBlank() && uid.isNotBlank() && gid.isNotBlank()) {
                val ts = (System.currentTimeMillis() / 1000L).toString()
                val dfid = ensureDfid()
                val params = linkedMapOf(
                    "appid" to "3116",
                    "clientver" to "11440",
                    "clienttime" to ts,
                    "mid" to MID,
                    "uuid" to UUID_STR,
                    "dfid" to dfid,
                    "userid" to uid,
                    "token" to token,
                    "global_collection_id" to gid,
                    "page" to "1",
                    "pagesize" to "100",
                    "area_code" to "1"
                )
                params["signature"] = signApp(params)
                val gwJson = getJson(
                    "https://gateway.kugou.com/pubsongs/v2/get_other_list_file_nofilt?${buildQuery(params)}",
                    mapOf(
                        "kg-rc" to "1",
                        "kg-thash" to "5d816a0",
                        "kg-rec" to "1",
                        "kg-rf" to "B9EDA08A64250DEFFBCADDEE00F8F25F",
                        "dfid" to dfid,
                        "mid" to MID,
                        "clienttime" to ts
                    )
                )
                val songs = gwJson?.optJSONObject("data")?.optJSONArray("songs")
                    ?: gwJson?.optJSONObject("data")?.optJSONArray("info")
                if (songs != null && songs.length() > 0) {
                    for (i in 0 until songs.length()) {
                        val o = songs.optJSONObject(i) ?: continue
                        val h = o.optString("hash").lowercase()
                        val fid = o.optLong("fileid", 0L)
                        if (h.isNotBlank() && fid > 0L) hashToFileId[h] = fid
                    }
                    return@withContext parseTrackArray(songs)
                }
            }
            return@withContext emptyList()
        }
        val url = "http://mobilecdnbj.kugou.com/api/v3/special/song" +
            "?version=9108&specialid=$playlistId&plat=0&pagesize=50&area_code=1&page=1&with_res_tag=0"
        val json = getJson(url) ?: return@withContext emptyList()
        val info = json.optJSONObject("data")?.optJSONArray("info") ?: return@withContext emptyList()
        parseTrackArray(info)
    }

    suspend fun search(keyword: String): List<Track> = withContext(Dispatchers.IO) {
        val kw = URLEncoder.encode(keyword.trim(), "UTF-8")
        val url = "http://mobilecdn.kugou.com/api/v3/search/song?format=json&keyword=$kw&page=1&pagesize=25&showtype=1"
        val json = getJson(url) ?: return@withContext emptyList()
        val info = json.optJSONObject("data")?.optJSONArray("info") ?: return@withContext emptyList()
        parseTrackArray(info)
    }

    private fun parseTrackArray(arr: org.json.JSONArray): List<Track> {
        val out = mutableListOf<Track>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val hash = o.optString("hash")
            if (hash.isBlank()) continue
            val filename = o.optString("filename")
            val songName = o.optString("songname").ifBlank {
                if (filename.contains(" - ")) filename.substringAfter(" - ") else filename
            }
            val artist = o.optString("singername").ifBlank {
                if (filename.contains(" - ")) filename.substringBefore(" - ") else "未知歌手"
            }
            val albumId = o.optString("album_id")
            val sqHash = o.optString("sqhash")
            val hqHash = o.optString("320hash")
            val cover = normalizeCover(
                o.optString("trans_param").let { "" }
                    .ifBlank { o.optJSONObject("trans_param")?.optString("union_cover").orEmpty() }
            )
            out.add(
                Track(
                    id = hash,
                    source = MusicSource.KUGOU,
                    title = songName.ifBlank { "未知曲目" },
                    artist = artist,
                    album = o.optString("album_name"),
                    coverUrl = cover,
                    durationMs = o.optLong("duration", 0L) * 1000L,
                    quality = when {
                        sqHash.isNotBlank() -> "SQ"
                        hqHash.isNotBlank() -> "HQ"
                        else -> "标准"
                    },
                    mid = albumId,
                    mediaMid = hqHash.ifBlank { sqHash }
                )
            )
        }
        return out
    }

    suspend fun resolveSongUrl(
        hash: String,
        albumId: String,
        hqHash: String,
        quality: QualityPref,
        cookie: String
    ): String? = withContext(Dispatchers.IO) {
        val (token, uid) = parseTokenAndUid(cookie)
        val targetHash = when {
            token.isNotBlank() && quality != QualityPref.STD && hqHash.isNotBlank() -> hqHash
            else -> hash
        }

        // 1. Authenticated Kugou v5 URL gateway (uses user's VIP token when logged in)
        if (token.isNotBlank() && uid.isNotBlank()) {
            val ts = (System.currentTimeMillis() / 1000L).toString()
            val key = md5("${targetHash.lowercase()}57ae12eb6890223e355ccfcb74edf70d3116$MID$uid")
            val params = linkedMapOf(
                "album_id" to albumId.ifBlank { "0" },
                "userid" to uid,
                "area_code" to "1",
                "hash" to targetHash.lowercase(),
                "mid" to MID,
                "appid" to "3116",
                "ssa_flag" to "is_fromtrack",
                "clientver" to "11440",
                "token" to token,
                "album_audio_id" to "0",
                "behavior" to "play",
                "clienttime" to ts,
                "pid" to "411",
                "key" to key,
                "dfid" to "-",
                "pidversion" to "3001"
            )
            params["signature"] = signApp(params)
            val gwJson = getJson(
                "https://gateway.kugou.com/v5/url?${buildQuery(params)}",
                mapOf("x-router" to "trackercdn.kugou.com")
            )
            val urls = gwJson?.optJSONArray("url")
            val first = urls?.optString(0).orEmpty()
            if (first.startsWith("http")) return@withContext first
        }

        // 2. Public playInfo endpoint (free / preview tracks)
        val infoJson = getJson("https://m.kugou.com/app/i/getSongInfo.php?cmd=playInfo&hash=$hash")
        val directUrl = infoJson?.optString("url").orEmpty()
        if (directUrl.startsWith("http")) return@withContext directUrl
        val backup = infoJson?.optJSONArray("backup_url")?.optString(0).orEmpty()
        if (backup.startsWith("http")) return@withContext backup
        null
    }

    suspend fun fetchLyrics(hash: String, title: String, durationMs: Long): List<LyricLine> =
        withContext(Dispatchers.IO) {
            val searchUrl = if (hash.isNotBlank()) {
                "https://krcs.kugou.com/search?ver=1&man=yes&client=mobi&hash=$hash"
            } else {
                val kw = URLEncoder.encode(title, "UTF-8")
                "https://krcs.kugou.com/search?ver=1&man=yes&client=mobi&keyword=$kw&duration=$durationMs"
            }
            val searchJson = getJson(searchUrl) ?: return@withContext emptyList()
            val candidate = searchJson.optJSONArray("candidates")?.optJSONObject(0)
                ?: return@withContext emptyList()
            val id = candidate.optString("id")
            val key = candidate.optString("accesskey")
            if (id.isBlank() || key.isBlank()) return@withContext emptyList()
            val dlJson = getJson(
                "https://lyrics.kugou.com/download?ver=1&client=pc&id=$id&accesskey=$key&fmt=lrc&charset=utf8"
            ) ?: return@withContext emptyList()
            val b64 = dlJson.optString("content")
            if (b64.isBlank()) return@withContext emptyList()
            val rawLrc = runCatching {
                String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
            }.getOrDefault("")
            parseLrc(rawLrc)
        }

    private fun parseLrc(raw: String): List<LyricLine> {
        if (raw.isBlank()) return emptyList()
        val pattern = Regex("\\[(\\d{1,3}):(\\d{2})(?:\\.(\\d{1,3}))?]")
        val result = mutableListOf<LyricLine>()
        raw.lineSequence().forEach { line ->
            val matches = pattern.findAll(line).toList()
            if (matches.isEmpty()) return@forEach
            val text = line.replace(pattern, "").trim()
            if (text.isBlank()) return@forEach
            for (m in matches) {
                val min = m.groupValues[1].toLongOrNull() ?: 0L
                val sec = m.groupValues[2].toLongOrNull() ?: 0L
                val frac = m.groupValues[3]
                val ms = when (frac.length) {
                    1 -> (frac.toLongOrNull() ?: 0L) * 100L
                    2 -> (frac.toLongOrNull() ?: 0L) * 10L
                    3 -> frac.toLongOrNull() ?: 0L
                    else -> 0L
                }
                result.add(LyricLine(min * 60_000L + sec * 1000L + ms, text))
            }
        }
        return result.sortedBy { it.timeMs }
    }

    private fun formatPlayCount(count: Long): String = when {
        count >= 100_000_000L -> String.format("%.1f亿", count / 1e8)
        count >= 10_000L -> "${count / 10_000L}万"
        count > 0L -> count.toString()
        else -> ""
    }
}
