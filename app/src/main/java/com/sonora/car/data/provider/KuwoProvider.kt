package com.sonora.car.data.provider

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.UUID

data class KuwoQrSession(
    val uuid: String,
    val qrBitmap: Bitmap
)

/**
 * Direct Kuwo Music provider:
 * - Search via `search.kuwo.cn/r.s`
 * - Top charts via `kbangserver.kuwo.cn/ksong.s`
 * - Recommended & user playlists via `wapi.kuwo.cn` / `nplserver.kuwo.cn`
 * - Structured lyrics via `www.kuwo.cn/openapi/v1/www/lyric/getlyric`
 * - Direct audio stream via `mobi.kuwo.cn/mobi.s` + `antiserver.kuwo.cn/anti.s` fallback
 */
class KuwoProvider(private val client: OkHttpClient) {

    companion object {
        private const val TAG = "KuwoProvider"
        private const val WX_APPID = "wx41c1275bb3e28427"
        private const val WX_CALLBACK =
            "http://i.kuwo.cn/US/platform/WeixinCallback.jsp?f=web&callbackUrl=https%3A%2F%2Fwww.kuwo.cn%2Fcallback"
        private const val QQ_CLIENT_ID = "100243533"
        private const val QQ_CALLBACK =
            "http://i.kuwo.cn/US/platform/qq.jsp?f=web&callbackUrl=https%3A%2F%2Fwww.kuwo.cn%2Fcallback"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        private val DEFAULT_CHARTS = listOf(
            Triple("93", "酷我飙升榜", "每日更新"),
            Triple("17", "酷我新歌榜", "每日更新"),
            Triple("16", "酷我热歌榜", "每日更新"),
            Triple("158", "酷我抖音热歌榜", "每日更新")
        )
    }

    private fun parseUidAndSid(cookie: String): Pair<String, String> {
        val clean = SonoraStore.sanitizeCookie(cookie)
        val uid = Regex("(?:^|;\\s*)(?:loginUid|userid|uid)=([^;]+)", RegexOption.IGNORE_CASE)
            .find(clean)?.groupValues?.getOrNull(1).orEmpty()
        val sid = Regex("(?:^|;\\s*)(?:loginSid|websid|sid)=([^;]+)", RegexOption.IGNORE_CASE)
            .find(clean)?.groupValues?.getOrNull(1).orEmpty()
        return uid to sid
    }

    private fun getText(url: String, headers: Map<String, String> = emptyMap()): String {
        return runCatching {
            val builder = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
            headers.forEach { (k, v) -> builder.header(k, v) }
            client.newCall(builder.build()).execute().use { resp ->
                resp.body?.string().orEmpty()
            }
        }.onFailure {
            Log.w(TAG, "getText failed: $url", it)
        }.getOrDefault("")
    }

    private fun normalizeCover(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val trimmed = raw.trim()
        return when {
            trimmed.startsWith("http://") -> trimmed.replace("http://", "https://")
            trimmed.startsWith("https://") -> trimmed
            else -> "https://img4.kuwo.cn/star/albumcover/$trimmed"
        }
    }

    private fun cleanHtml(raw: String): String =
        raw.replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .trim()

    suspend fun createWxQrSession(): KuwoQrSession? = withContext(Dispatchers.IO) {
        runCatching {
            val encodedCb = URLEncoder.encode(WX_CALLBACK, "UTF-8")
            val pageUrl =
                "https://open.weixin.qq.com/connect/qrconnect?appid=$WX_APPID" +
                    "&response_type=code&scope=snsapi_login&redirect_uri=$encodedCb#wechat_redirect"
            val html = getText(pageUrl, mapOf("Referer" to "https://www.kuwo.cn/"))
            val uuid = Regex("/connect/qrcode/([A-Za-z0-9_-]+)").find(html)?.groupValues?.getOrNull(1).orEmpty()
            if (uuid.isBlank()) return@runCatching null

            val imgReq = Request.Builder()
                .url("https://open.weixin.qq.com/connect/qrcode/$uuid")
                .header("User-Agent", UA)
                .header("Referer", "https://open.weixin.qq.com/")
                .get()
                .build()
            client.newCall(imgReq).execute().use { resp ->
                val bytes = resp.body?.bytes() ?: return@use null
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@use null
                KuwoQrSession(uuid = uuid, qrBitmap = bmp)
            }
        }.onFailure {
            Log.w(TAG, "createWxQrSession failed", it)
        }.getOrNull()
    }

    private val longPollClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(35, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    suspend fun pollWxQrStatus(uuid: String): QrPollResult = withContext(Dispatchers.IO) {
        val url = "https://lp.open.weixin.qq.com/connect/l/qrconnect?uuid=$uuid&_=${System.currentTimeMillis()}"
        val text = runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Referer", "https://open.weixin.qq.com/")
                .get()
                .build()
            longPollClient.newCall(req).execute().use { it.body?.string().orEmpty() }
        }.getOrDefault("")
        if (text.isBlank()) return@withContext QrPollResult(QrPollStatus.WAITING, message = "请使用微信扫一扫登录酷我")
        val errCode = Regex("wx_errcode=(\\d+)").find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
        val wxCode = Regex("wx_code='([^']*)'").find(text)?.groupValues?.getOrNull(1).orEmpty()
        when (errCode) {
            408 -> QrPollResult(QrPollStatus.WAITING, message = "请使用微信扫一扫登录酷我")
            404 -> QrPollResult(QrPollStatus.SCANNED, message = "已扫码，请在微信点击确认登录")
            402, 403 -> QrPollResult(QrPollStatus.EXPIRED, message = "二维码已过期，请刷新")
            405 -> {
                if (wxCode.isBlank()) {
                    QrPollResult(QrPollStatus.ERROR, message = "微信授权码为空")
                } else {
                    val cookie = exchangeWxCodeForCookie(wxCode)
                    if (cookie.isNotBlank()) {
                        QrPollResult(QrPollStatus.CONFIRMED, cookie = cookie, message = "酷我登录成功")
                    } else {
                        QrPollResult(QrPollStatus.ERROR, message = "酷我回调换取登录态失败，请重试")
                    }
                }
            }
            else -> QrPollResult(QrPollStatus.WAITING, message = "等待微信扫码...")
        }
    }

    private fun exchangeWxCodeForCookie(wxCode: String): String =
        followKuwoCallback("$WX_CALLBACK&code=${URLEncoder.encode(wxCode, "UTF-8")}", "https://open.weixin.qq.com/")

    private fun hash33(str: String): Int {
        var e = 0
        for (c in str) e += (e shl 5) + c.code
        return e and 0x7fffffff
    }

    private fun calcGtk(pSkey: String): Int {
        var h = 5381
        for (c in pSkey) h += (h shl 5) + c.code
        return h and 0x7fffffff
    }

    suspend fun createQqQrSession(): KuwoQrSession? = withContext(Dispatchers.IO) {
        runCatching {
            val t = Math.random()
            val url =
                "https://ssl.ptlogin2.qq.com/ptqrshow?appid=716027609&e=2&l=M&s=3&d=72&v=4&t=$t&daid=383&pt_3rd_aid=$QQ_CLIENT_ID"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Referer", "https://xui.ptlogin2.qq.com/")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val bytes = resp.body?.bytes() ?: return@use null
                val qrsig = resp.headers("Set-Cookie")
                    .firstNotNullOfOrNull { Regex("qrsig=([^;]+)").find(it)?.groupValues?.getOrNull(1) }
                    .orEmpty()
                if (qrsig.isBlank() || bytes.isEmpty()) return@use null
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@use null
                KuwoQrSession(uuid = qrsig, qrBitmap = bmp)
            }
        }.onFailure {
            Log.w(TAG, "createQqQrSession failed", it)
        }.getOrNull()
    }

    suspend fun pollQqQrStatus(qrsig: String): QrPollResult = withContext(Dispatchers.IO) {
        runCatching {
            val token = hash33(qrsig)
            val pollUrl = "https://ssl.ptlogin2.qq.com/ptqrlogin?" +
                "u1=https%3A%2F%2Fgraph.qq.com%2Foauth2.0%2Flogin_jump" +
                "&ptqrtoken=$token&ptredirect=0&h=1&t=1&g=1&from_ui=1&ptlang=2052" +
                "&action=0-0-${System.currentTimeMillis()}&js_ver=20102616&js_type=1" +
                "&pt_uistyle=40&aid=716027609&daid=383&pt_3rd_aid=$QQ_CLIENT_ID&"
            val req = Request.Builder()
                .url(pollUrl)
                .header("User-Agent", UA)
                .header("Referer", "https://xui.ptlogin2.qq.com/")
                .header("Cookie", "qrsig=$qrsig")
                .get()
                .build()
            val body = client.newCall(req).execute().use { it.body?.string().orEmpty() }
            val parts = Regex("'([^']*)'").findAll(body).map { it.groupValues[1] }.toList()
            val code = parts.getOrNull(0).orEmpty()
            val checkSigUrl = parts.getOrNull(2).orEmpty()
            val msg = parts.getOrNull(4).orEmpty()

            when (code) {
                "66" -> QrPollResult(QrPollStatus.WAITING, message = "请打开手机 QQ 扫一扫登录酷我")
                "67" -> QrPollResult(QrPollStatus.SCANNED, message = "已扫码，请在手机 QQ 确认登录")
                "65" -> QrPollResult(QrPollStatus.EXPIRED, message = "二维码已过期，请点击刷新")
                "0" -> {
                    val cookie = exchangeQqCheckSigForCookie(checkSigUrl)
                    if (cookie.isNotBlank()) {
                        QrPollResult(QrPollStatus.CONFIRMED, cookie = cookie, message = "酷我登录成功")
                    } else {
                        QrPollResult(QrPollStatus.ERROR, message = "QQ 授权换取酷我凭据失败，请重试")
                    }
                }
                else -> QrPollResult(QrPollStatus.ERROR, message = msg.ifBlank { "状态异常 ($code)" })
            }
        }.onFailure {
            Log.w(TAG, "pollQqQrStatus failed", it)
        }.getOrElse {
            QrPollResult(QrPollStatus.ERROR, message = "网络异常")
        }
    }

    private fun exchangeQqCheckSigForCookie(checkSigUrl: String): String {
        if (checkSigUrl.isBlank()) return ""
        val noRedirectClient = client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        val cookieMap = linkedMapOf<String, String>()
        fun absorb(headers: List<String>) {
            headers.forEach { raw ->
                val pair = raw.substringBefore(";")
                val idx = pair.indexOf('=')
                if (idx > 0) {
                    val k = pair.substring(0, idx).trim()
                    val v = pair.substring(idx + 1).trim()
                    if (v.isNotEmpty()) cookieMap[k] = v
                }
            }
        }
        fun cookieHeader(): String = cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }

        var nextUrl: String? = checkSigUrl
        var hops = 0
        while (!nextUrl.isNullOrBlank() && hops < 5) {
            hops++
            val req = Request.Builder()
                .url(nextUrl)
                .header("User-Agent", UA)
                .apply { if (cookieMap.isNotEmpty()) header("Cookie", cookieHeader()) }
                .get()
                .build()
            noRedirectClient.newCall(req).execute().use { resp ->
                absorb(resp.headers("Set-Cookie"))
                nextUrl = if (resp.code in 300..399) resp.header("Location") else null
            }
        }

        val pSkey = cookieMap["p_skey"].orEmpty()
        if (pSkey.isBlank()) return ""

        val form = FormBody.Builder()
            .add("response_type", "code")
            .add("client_id", QQ_CLIENT_ID)
            .add("redirect_uri", QQ_CALLBACK)
            .add("scope", "get_user_info,add_share")
            .add("state", "")
            .add("switch", "")
            .add("from_ptlogin", "1")
            .add("src", "1")
            .add("update_auth", "1")
            .add("openapi", "1010_1030")
            .add("g_tk", calcGtk(pSkey).toString())
            .add("auth_time", System.currentTimeMillis().toString())
            .add("ui", UUID.randomUUID().toString())
            .build()

        val authReq = Request.Builder()
            .url("https://graph.qq.com/oauth2.0/authorize")
            .header("User-Agent", UA)
            .header("Referer", "https://graph.qq.com/")
            .header("Cookie", cookieHeader())
            .post(form)
            .build()

        val callbackLoc = noRedirectClient.newCall(authReq).execute().use { resp ->
            resp.header("Location").orEmpty()
        }
        if (callbackLoc.isBlank()) return ""
        return followKuwoCallback(callbackLoc, "https://graph.qq.com/")
    }

    private fun followKuwoCallback(startUrl: String, referer: String): String {
        val noRedirectClient = client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        val cookieMap = linkedMapOf<String, String>()
        var nextUrl = startUrl
        for (hop in 0 until 5) {
            val req = Request.Builder()
                .url(nextUrl)
                .header("User-Agent", UA)
                .header("Referer", referer)
                .apply {
                    if (cookieMap.isNotEmpty()) {
                        header("Cookie", cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" })
                    }
                }
                .get()
                .build()
            val location = runCatching {
                noRedirectClient.newCall(req).execute().use { resp ->
                    resp.headers("Set-Cookie").forEach { sc ->
                        val pair = sc.substringBefore(";")
                        val k = pair.substringBefore("=").trim()
                        val v = pair.substringAfter("=", "").trim()
                        if (k.isNotBlank() && v.isNotBlank()) cookieMap[k] = v
                    }
                    val body = resp.body?.string().orEmpty()
                    Regex("(?:userid|loginUid)[\"']?\\s*[:=]\\s*[\"']?(\\d{4,})").find(body)
                        ?.groupValues?.getOrNull(1)?.let { cookieMap["userid"] = it }
                    Regex("(?:websid|loginSid)[\"']?\\s*[:=]\\s*[\"']?([A-Za-z0-9_-]{6,})").find(body)
                        ?.groupValues?.getOrNull(1)?.let { v ->
                            if (v != "0" && v != "1") cookieMap["websid"] = v
                        }
                    resp.header("Location").orEmpty()
                }
            }.getOrDefault("")
            if (location.isBlank()) break
            Regex("(?:^|[?&])(?:userid|uid)=(\\d{4,})").find(location)
                ?.groupValues?.getOrNull(1)?.let { cookieMap["userid"] = it }
            Regex("(?:^|[?&])(?:websid|sid)=([A-Za-z0-9_-]{6,})").find(location)
                ?.groupValues?.getOrNull(1)?.let { v ->
                    if (v != "0" && v != "1") cookieMap["websid"] = v
                }
            nextUrl = if (location.startsWith("http")) location else "https://www.kuwo.cn$location"
        }
        val uid = cookieMap["userid"] ?: cookieMap["loginUid"] ?: ""
        val sid = cookieMap["websid"] ?: cookieMap["loginSid"] ?: ""
        if (uid.isBlank() || sid.isBlank()) return ""
        return cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun buildAccountFromCookie(cookie: String): AccountInfo? {
        val clean = SonoraStore.sanitizeCookie(cookie)
        val (uid, sid) = parseUidAndSid(clean)
        if (uid.isBlank() || sid.isBlank()) return null
        val nick = Regex("(?:^|;\\s*)nickname=([^;]+)").find(clean)?.groupValues?.getOrNull(1)
            ?.takeIf { it.isNotBlank() } ?: "酷我用户 $uid"
        return AccountInfo(
            source = MusicSource.KUWO,
            loggedIn = true,
            userId = uid,
            nickname = nick,
            vipLabel = "酷我账号",
            cookie = clean
        )
    }

    suspend fun fetchUserPlaylists(userId: String, cookie: String): List<Playlist> = withContext(Dispatchers.IO) {
        val (parsedUid, sid) = parseUidAndSid(cookie)
        val uid = userId.ifBlank { parsedUid }
        if (uid.isBlank() || sid.isBlank()) return@withContext emptyList()
        val url = "https://wapi.kuwo.cn/api/www/playlist/getUserPlayList?loginUid=$uid&loginSid=$sid&pn=1&rn=50"
        val cleanCookie = SonoraStore.sanitizeCookie(cookie)
        val headers = mutableMapOf("Referer" to "https://www.kuwo.cn/")
        if (cleanCookie.isNotBlank()) headers["Cookie"] = cleanCookie
        val text = getText(url, headers)
        Log.i(TAG, "fetchUserPlaylists uid=$uid sidLen=${sid.length} body=${text.take(300)}")
        if (text.isBlank()) return@withContext emptyList()
        val out = mutableListOf<Playlist>()
        runCatching {
            val arr = JSONObject(text).optJSONObject("data")?.optJSONArray("data") ?: return@runCatching
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                val name = cleanHtml(o.optString("name"))
                if (id.isBlank() || name.isBlank()) continue
                out.add(
                    Playlist(
                        id = id,
                        source = MusicSource.KUWO,
                        title = name,
                        coverUrl = normalizeCover(o.optString("img")),
                        trackCount = o.optInt("total", 0),
                        isUserLiked = name.contains("我喜欢") || i == 0
                    )
                )
            }
        }
        out
    }

    /** 拉取酷我「我喜欢」歌单及全部曲目 ID 集合；接口不可用时返回 null 以保留本地收藏。 */
    suspend fun fetchLikedTrackKeys(userId: String, cookie: String): Pair<String, Set<String>>? = withContext(Dispatchers.IO) {
        val (parsedUid, sid) = parseUidAndSid(cookie)
        val uid = userId.ifBlank { parsedUid }
        if (uid.isBlank() || sid.length < 6 || sid == "0") return@withContext null
        val playlists = fetchUserPlaylists(uid, cookie)
        if (playlists.isEmpty()) return@withContext null
        val liked = playlists.firstOrNull { it.isUserLiked } ?: return@withContext null
        val tracks = fetchPlaylistTracks(liked.id)
        val set = HashSet<String>(tracks.size)
        for (t in tracks) {
            if (t.id.isNotBlank()) set.add(t.id)
        }
        liked.id to set
    }

    /** 云端收藏 / 取消收藏酷我曲目到「我喜欢」歌单。 */
    suspend fun likeTrack(
        track: Track,
        like: Boolean,
        userId: String,
        cookie: String,
        likedPlaylistId: String
    ): Boolean = withContext(Dispatchers.IO) {
        val (parsedUid, sid) = parseUidAndSid(cookie)
        val uid = userId.ifBlank { parsedUid }
        if (uid.isBlank() || sid.isBlank() || track.id.isBlank()) return@withContext false
        val pid = likedPlaylistId.ifBlank {
            fetchUserPlaylists(uid, cookie).firstOrNull { it.isUserLiked }?.id.orEmpty()
        }
        if (pid.isBlank()) return@withContext false
        val action = if (like) "addMusic" else "deleteMusic"
        val url = "https://wapi.kuwo.cn/api/www/playlist/$action?pid=$pid&mid=${track.id}&loginUid=$uid&loginSid=$sid"
        val cleanCookie = SonoraStore.sanitizeCookie(cookie)
        val headers = mutableMapOf("Referer" to "https://www.kuwo.cn/")
        if (cleanCookie.isNotBlank()) headers["Cookie"] = cleanCookie
        val text = getText(url, headers)
        android.util.Log.i("KuwoProvider", "likeTrack rid=${track.id} like=$like pid=$pid body=${text.take(220)}")
        if (text.isBlank()) return@withContext false
        runCatching {
            val json = JSONObject(text)
            json.optInt("code", -1) == 200 || json.optInt("status", -1) == 200
        }.getOrDefault(false)
    }

    /** 拉取酷我已登录账号的「每日推荐 / 猜你喜欢」（失败返回空列表，由上层降级或回落酷我公共歌单）。 */
    suspend fun fetchDailyRecommend(userId: String, cookie: String): List<Track> = withContext(Dispatchers.IO) {
        val (parsedUid, sid) = parseUidAndSid(cookie)
        val uid = userId.ifBlank { parsedUid }
        if (uid.isBlank() || sid.length < 6 || sid == "0") return@withContext emptyList()
        val url = "https://wapi.kuwo.cn/api/pc/recommend/daily?loginUid=$uid&loginSid=$sid"
        val cleanCookie = SonoraStore.sanitizeCookie(cookie)
        val headers = mutableMapOf("Referer" to "https://www.kuwo.cn/")
        if (cleanCookie.isNotBlank()) headers["Cookie"] = cleanCookie
        val text = getText(url, headers)
        if (text.isBlank()) return@withContext emptyList()
        runCatching {
            val data = JSONObject(text).optJSONObject("data")
            val arr = data?.optJSONArray("musicList") ?: data?.optJSONArray("list") ?: return@runCatching emptyList()
            val out = mutableListOf<Track>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val rid = o.optString("rid", o.optString("id")).removePrefix("MUSIC_")
                if (rid.isBlank()) continue
                out.add(
                    Track(
                        id = rid,
                        source = MusicSource.KUWO,
                        title = cleanHtml(o.optString("name")),
                        artist = cleanHtml(o.optString("artist")),
                        album = cleanHtml(o.optString("album")),
                        coverUrl = normalizeCover(o.optString("pic", o.optString("albumpic"))),
                        durationMs = o.optLong("duration", 0L) * 1000L,
                        quality = "HQ"
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    suspend fun fetchRecommendedPlaylists(): List<Playlist> = withContext(Dispatchers.IO) {
        val url = "https://wapi.kuwo.cn/api/pc/classify/playlist/getRcmPlayList?loginUid=0&loginSid=0&appUid=76039576&pn=1&rn=10&order=hot"
        val text = getText(url)
        if (text.isBlank()) return@withContext emptyList()
        val out = mutableListOf<Playlist>()
        runCatching {
            val arr = JSONObject(text).optJSONObject("data")?.optJSONArray("data") ?: return@runCatching
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                val name = cleanHtml(o.optString("name"))
                if (id.isBlank() || name.isBlank()) continue
                out.add(
                    Playlist(
                        id = id,
                        source = MusicSource.KUWO,
                        title = name,
                        description = cleanHtml(o.optString("info")),
                        coverUrl = normalizeCover(o.optString("img")),
                        trackCount = o.optInt("total", 0),
                        playCountText = formatPlayCount(o.optLong("listencnt", 0L))
                    )
                )
            }
        }
        out
    }

    suspend fun fetchTopLists(): List<ChartItem> = withContext(Dispatchers.IO) {
        DEFAULT_CHARTS.map { (id, title, freq) ->
            ChartItem(
                id = id,
                source = MusicSource.KUWO,
                title = title,
                updateFrequency = freq,
                coverUrl = ""
            )
        }
    }

    suspend fun fetchChartTracks(bangId: String): List<Track> = withContext(Dispatchers.IO) {
        val url = "http://kbangserver.kuwo.cn/ksong.s?from=pc&fmt=json&type=bang&data=content&id=$bangId&pn=0&rn=40"
        val text = getText(url)
        if (text.isBlank()) return@withContext emptyList()
        val out = mutableListOf<Track>()
        runCatching {
            val arr = JSONObject(text).optJSONArray("musiclist") ?: return@runCatching
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val rid = o.optString("id").removePrefix("MUSIC_")
                if (rid.isBlank()) continue
                out.add(
                    Track(
                        id = rid,
                        source = MusicSource.KUWO,
                        title = cleanHtml(o.optString("name")),
                        artist = cleanHtml(o.optString("artist")),
                        album = cleanHtml(o.optString("album")),
                        coverUrl = normalizeCover(o.optString("pic")),
                        durationMs = o.optLong("duration", 0L) * 1000L,
                        quality = "HQ"
                    )
                )
            }
        }
        out
    }

    suspend fun fetchPlaylistTracks(pid: String): List<Track> = withContext(Dispatchers.IO) {
        val url = "http://nplserver.kuwo.cn/pl.svc?op=getlistinfo&pid=$pid&pn=0&rn=50&encode=utf8&keyset=pl2012&identity=kuwo&pcmp4=1&vipver=MUSIC_9.0.5.0_W1&newver=1"
        val text = getText(url)
        if (text.isBlank()) return@withContext emptyList()
        val out = mutableListOf<Track>()
        runCatching {
            val arr = JSONObject(text).optJSONArray("musiclist") ?: return@runCatching
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val rid = o.optString("id").removePrefix("MUSIC_")
                if (rid.isBlank()) continue
                out.add(
                    Track(
                        id = rid,
                        source = MusicSource.KUWO,
                        title = cleanHtml(o.optString("name")),
                        artist = cleanHtml(o.optString("artist")),
                        album = cleanHtml(o.optString("album")),
                        coverUrl = "",
                        durationMs = o.optLong("duration", 0L) * 1000L,
                        quality = "HQ"
                    )
                )
            }
        }
        out
    }

    suspend fun search(keyword: String): List<Track> = withContext(Dispatchers.IO) {
        val kw = URLEncoder.encode(keyword.trim(), "UTF-8")
        val url = "https://search.kuwo.cn/r.s?all=$kw&ft=music&rformat=json&encoding=utf8&rn=25&pn=0&vipver=1"
        val raw = getText(url)
        if (raw.isBlank()) return@withContext emptyList()
        val out = mutableListOf<Track>()
        runCatching {
            // Kuwo search returns single-quoted JSON-like payload; JSONObject handles it cleanly
            val json = JSONObject(raw)
            val arr: JSONArray = json.optJSONArray("abslist") ?: return@runCatching
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val rid = o.optString("DC_TARGETID").ifBlank { o.optString("MUSICRID").removePrefix("MUSIC_") }
                if (rid.isBlank()) continue
                val coverPath = o.optString("web_albumpic_short").ifBlank { o.optString("hts_MVPIC") }
                out.add(
                    Track(
                        id = rid,
                        source = MusicSource.KUWO,
                        title = cleanHtml(o.optString("SONGNAME").ifBlank { o.optString("NAME") }),
                        artist = cleanHtml(o.optString("ARTIST")),
                        album = cleanHtml(o.optString("ALBUM")),
                        coverUrl = normalizeCover(coverPath),
                        durationMs = o.optLong("DURATION", 0L) * 1000L,
                        quality = if (o.optString("MINFO").contains("flac")) "SQ" else "HQ"
                    )
                )
            }
        }
        out
    }

    suspend fun resolveSongUrl(rid: String, quality: QualityPref, cookie: String): String? =
        withContext(Dispatchers.IO) {
            val cleanRid = rid.removePrefix("MUSIC_")
            val (uid, sid) = parseUidAndSid(cookie)
            val br = when (quality) {
                QualityPref.SQ -> "2000kflac"
                QualityPref.HQ -> "320kmp3"
                QualityPref.STD -> "128kmp3"
            }

            // 1. mobi.kuwo.cn with sign (supports account uid/sid when logged in)
            val authQuery = if (uid.isNotBlank() && sid.isNotBlank()) "&uid=$uid&sid=$sid" else ""
            val mobiUrl = "https://mobi.kuwo.cn/mobi.s?f=web&source=kwplayer_ar_5.1.0.0_B_jiakong_vh.apk" +
                "&type=convert_url_with_sign&rid=$cleanRid&br=$br$authQuery"
            val mobiText = getText(mobiUrl)
            if (mobiText.isNotBlank()) {
                val streamUrl = runCatching {
                    JSONObject(mobiText).optJSONObject("data")?.optString("url").orEmpty()
                }.getOrDefault("")
                if (streamUrl.startsWith("http")) return@withContext streamUrl
            }

            // 2. Fallback: antiserver direct mp3 URL
            val antiText = getText("https://antiserver.kuwo.cn/anti.s?type=convert_url&rid=MUSIC_$cleanRid&format=mp3&response=url").trim()
            if (antiText.startsWith("http")) return@withContext antiText
            null
        }

    suspend fun fetchLyrics(rid: String): List<LyricLine> = withContext(Dispatchers.IO) {
        val cleanRid = rid.removePrefix("MUSIC_")
        val text = getText("http://www.kuwo.cn/openapi/v1/www/lyric/getlyric?musicId=$cleanRid")
        if (text.isBlank()) return@withContext emptyList()
        val out = mutableListOf<LyricLine>()
        runCatching {
            val arr = JSONObject(text).optJSONObject("data")?.optJSONArray("lrclist") ?: return@runCatching
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val line = o.optString("lineLyric").trim()
                val sec = o.optString("time").toDoubleOrNull() ?: continue
                if (line.isNotBlank()) {
                    out.add(LyricLine((sec * 1000.0).toLong(), line))
                }
            }
        }
        out.sortedBy { it.timeMs }
    }

    private fun formatPlayCount(count: Long): String = when {
        count >= 100_000_000L -> String.format("%.1f亿", count / 1e8)
        count >= 10_000L -> "${count / 10_000L}万"
        count > 0L -> count.toString()
        else -> ""
    }
}
