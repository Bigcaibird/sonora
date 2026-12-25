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
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.UUID

data class QQQrSession(
    val qrsig: String,
    val qrBitmap: Bitmap
)

/**
 * Direct QQ Music provider using `u.y.qq.com/cgi-bin/musicu.fcg` and `c.y.qq.com`.
 */
class QQMusicProvider(private val client: OkHttpClient) {

    companion object {
        private const val TAG = "QQMusicProvider"
        private const val MUSICU = "https://u.y.qq.com/cgi-bin/musicu.fcg"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }

    private fun extractUin(cookie: String): String {
        val clean = SonoraStore.sanitizeCookie(cookie)
        val m = Regex("(?:^|;\\s*)(?:uin|o_cookie|p_uin)=o?(\\d+)").find(clean)
        return m?.groupValues?.getOrNull(1) ?: "0"
    }

    private fun postMusicu(payload: JSONObject, cookie: String = ""): JSONObject? {
        return runCatching {
            val cleanCookie = SonoraStore.sanitizeCookie(cookie)
            val req = Request.Builder()
                .url(MUSICU)
                .header("User-Agent", UA)
                .header("Referer", "https://y.qq.com/")
                .header("Origin", "https://y.qq.com")
                .apply { if (cleanCookie.isNotBlank()) header("Cookie", cleanCookie) }
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()

            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (text.isBlank()) null else JSONObject(text)
            }
        }.onFailure {
            Log.w(TAG, "postMusicu failed", it)
        }.getOrNull()
    }

    private fun buildComm(cookie: String): JSONObject = JSONObject()
        .put("ct", 24)
        .put("cv", 0)
        .put("uin", extractUin(cookie))

    private fun hash33(str: String): Int {
        var e = 0
        for (c in str) {
            e += (e shl 5) + c.code
        }
        return e and 0x7fffffff
    }

    private fun calcGtk(pSkey: String): Int {
        var h = 5381
        for (c in pSkey) {
            h += (h shl 5) + c.code
        }
        return h and 0x7fffffff
    }

    suspend fun createWxQrSession(): QQQrSession? = withContext(Dispatchers.IO) {
        runCatching {
            val pageUrl =
                "https://open.weixin.qq.com/connect/qrconnect?appid=wx48db31d50e334801" +
                    "&redirect_uri=https%3A%2F%2Fy.qq.com%2Fportal%2Fwx_redirect.html%3Flogin_type%3D2%26surl%3Dhttps%3A%2F%2Fy.qq.com%2F" +
                    "&response_type=code&scope=snsapi_login&state=STATE#wechat_redirect"
            val req = Request.Builder()
                .url(pageUrl)
                .header("User-Agent", UA)
                .header("Referer", "https://y.qq.com/")
                .get()
                .build()
            val html = client.newCall(req).execute().use { it.body?.string().orEmpty() }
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
                QQQrSession(qrsig = uuid, qrBitmap = bmp)
            }
        }.onFailure {
            Log.w(TAG, "createWxQrSession failed", it)
        }.getOrNull()
    }

    suspend fun pollWxQrStatus(uuid: String): QrPollResult = withContext(Dispatchers.IO) {
        runCatching {
            val longPollClient = client.newBuilder()
                .readTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            val pollUrl =
                "https://lp.open.weixin.qq.com/connect/l/qrconnect?uuid=$uuid&_=${System.currentTimeMillis()}"
            val req = Request.Builder()
                .url(pollUrl)
                .header("User-Agent", UA)
                .header("Referer", "https://open.weixin.qq.com/")
                .get()
                .build()
            val body = longPollClient.newCall(req).execute().use { it.body?.string().orEmpty() }
            val errCode = Regex("wx_errcode=(\\d+)").find(body)?.groupValues?.getOrNull(1).orEmpty()
            val wxCode = Regex("wx_code='([^']*)'").find(body)?.groupValues?.getOrNull(1).orEmpty()

            when (errCode) {
                "408" -> QrPollResult(QrPollStatus.WAITING, message = "请打开手机「微信」扫一扫登录")
                "404" -> QrPollResult(QrPollStatus.SCANNED, message = "微信已扫码，请在手机确认登录")
                "402", "403" -> QrPollResult(QrPollStatus.EXPIRED, message = "二维码已过期，请点击刷新")
                "405" -> {
                    val cookie = exchangeWxCodeForMusicCookie(wxCode)
                    if (cookie.isNotBlank()) {
                        QrPollResult(QrPollStatus.CONFIRMED, cookie = cookie, message = "微信登录成功")
                    } else {
                        QrPollResult(QrPollStatus.ERROR, message = "微信授权换取凭据失败，请重试")
                    }
                }
                else -> QrPollResult(QrPollStatus.WAITING, message = "请打开手机「微信」扫一扫登录")
            }
        }.onFailure {
            Log.w(TAG, "pollWxQrStatus failed", it)
        }.getOrElse {
            QrPollResult(QrPollStatus.WAITING, message = "等待微信扫码...")
        }
    }

    private fun exchangeWxCodeForMusicCookie(wxCode: String): String {
        if (wxCode.isBlank()) return ""
        val cookieMap = linkedMapOf<String, String>()
        val payload = JSONObject()
            .put(
                "comm",
                JSONObject()
                    .put("tmeAppID", "qqmusic")
                    .put("tmeLoginType", 1)
                    .put("ct", 24)
                    .put("cv", 0)
            )
            .put(
                "req",
                JSONObject()
                    .put("module", "music.login.LoginServer")
                    .put("method", "Login")
                    .put(
                        "param",
                        JSONObject()
                            .put("code", wxCode)
                            .put("strAppid", "wx48db31d50e334801")
                            .put("login_type", 1)
                    )
            )
        val req = Request.Builder()
            .url(MUSICU)
            .header("User-Agent", UA)
            .header("Referer", "https://y.qq.com/")
            .header("Origin", "https://y.qq.com")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        runCatching {
            client.newCall(req).execute().use { resp ->
                resp.headers("Set-Cookie").forEach { raw ->
                    val pair = raw.substringBefore(";")
                    val idx = pair.indexOf('=')
                    if (idx > 0) {
                        val k = pair.substring(0, idx).trim()
                        val v = pair.substring(idx + 1).trim()
                        if (v.isNotEmpty()) cookieMap[k] = v
                    }
                }
                val text = resp.body?.string().orEmpty()
                val data = JSONObject(text).optJSONObject("req")?.optJSONObject("data")
                if (data != null) {
                    val mKey = data.optString("musickey").ifBlank { data.optString("qm_keyst") }
                    val mId = data.optLong("musicid", 0L).takeIf { it > 0L }?.toString()
                        ?: data.optString("uin")
                    val wxUnion = data.optString("wxunionid")
                    if (mKey.isNotBlank()) {
                        cookieMap["qm_keyst"] = mKey
                        cookieMap["qqmusic_key"] = mKey
                    }
                    if (mId.isNotBlank()) {
                        cookieMap["uin"] = mId
                    }
                    if (wxUnion.isNotBlank()) {
                        cookieMap["wxunionid"] = wxUnion
                    }
                    cookieMap["login_type"] = "2"
                }
            }
        }
        return cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    suspend fun createQrSession(): QQQrSession? = withContext(Dispatchers.IO) {
        runCatching {
            val t = Math.random()
            val url =
                "https://ssl.ptlogin2.qq.com/ptqrshow?appid=716027609&e=2&l=M&s=3&d=72&v=4&t=$t&daid=383&pt_3rd_aid=100497308"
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
                QQQrSession(qrsig = qrsig, qrBitmap = bmp)
            }
        }.onFailure {
            Log.w(TAG, "createQrSession failed", it)
        }.getOrNull()
    }

    suspend fun pollQrStatus(qrsig: String): QrPollResult = withContext(Dispatchers.IO) {
        runCatching {
            val token = hash33(qrsig)
            val pollUrl = "https://ssl.ptlogin2.qq.com/ptqrlogin?" +
                "u1=https%3A%2F%2Fgraph.qq.com%2Foauth2.0%2Flogin_jump" +
                "&ptqrtoken=$token&ptredirect=0&h=1&t=1&g=1&from_ui=1&ptlang=2052" +
                "&action=0-0-${System.currentTimeMillis()}&js_ver=20102616&js_type=1" +
                "&pt_uistyle=40&aid=716027609&daid=383&pt_3rd_aid=100497308&"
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
                "66" -> QrPollResult(QrPollStatus.WAITING, message = "请打开手机 QQ 扫一扫登录")
                "67" -> QrPollResult(QrPollStatus.SCANNED, message = "已扫码，请在手机 QQ 确认登录")
                "65" -> QrPollResult(QrPollStatus.EXPIRED, message = "二维码已过期，请点击刷新")
                "0" -> {
                    val cookie = exchangeCheckSigForMusicCookie(checkSigUrl)
                    if (cookie.isNotBlank()) {
                        QrPollResult(QrPollStatus.CONFIRMED, cookie = cookie, message = "登录成功")
                    } else {
                        QrPollResult(QrPollStatus.ERROR, message = "授权换取凭据失败，请重试")
                    }
                }
                else -> QrPollResult(QrPollStatus.ERROR, message = msg.ifBlank { "状态异常 ($code)" })
            }
        }.onFailure {
            Log.w(TAG, "pollQrStatus failed", it)
        }.getOrElse {
            QrPollResult(QrPollStatus.ERROR, message = "网络异常")
        }
    }

    private fun exchangeCheckSigForMusicCookie(checkSigUrl: String): String {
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

        // Step 1: Follow check_sig redirects to gather p_skey / p_uin / uin / skey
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
        if (pSkey.isBlank()) return cookieHeader()

        // Step 2: Authorize QQ Music OAuth app (100497308) to obtain `code`
        val gtk = calcGtk(pSkey)
        val form = FormBody.Builder()
            .add("response_type", "code")
            .add("client_id", "100497308")
            .add("redirect_uri", "https://y.qq.com/portal/wx_redirect.html?login_type=1&surl=https://y.qq.com/")
            .add("scope", "get_user_info,get_app_friends")
            .add("state", "state")
            .add("switch", "")
            .add("from_ptlogin", "1")
            .add("src", "1")
            .add("update_auth", "1")
            .add("openapi", "1010_1030")
            .add("g_tk", gtk.toString())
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

        var oauthCode = ""
        noRedirectClient.newCall(authReq).execute().use { resp ->
            absorb(resp.headers("Set-Cookie"))
            val loc = resp.header("Location").orEmpty()
            oauthCode = Regex("[?&]code=([^&]+)").find(loc)?.groupValues?.getOrNull(1).orEmpty()
        }

        if (oauthCode.isBlank()) return cookieHeader()

        // Step 3: Exchange OAuth code for QQ Music `musickey` (qm_keyst) & `musicid` (uin)
        val loginPayload = JSONObject()
            .put("comm", JSONObject().put("g_tk", 5381).put("platform", "yqq").put("ct", 24).put("cv", 0))
            .put(
                "req",
                JSONObject()
                    .put("module", "QQConnectLogin.LoginServer")
                    .put("method", "QQLogin")
                    .put("param", JSONObject().put("code", oauthCode))
            )

        val loginReq = Request.Builder()
            .url(MUSICU)
            .header("User-Agent", UA)
            .header("Referer", "https://y.qq.com/")
            .header("Origin", "https://y.qq.com")
            .header("Cookie", cookieHeader())
            .post(loginPayload.toString().toRequestBody(JSON_MEDIA))
            .build()

        runCatching {
            noRedirectClient.newCall(loginReq).execute().use { resp ->
                absorb(resp.headers("Set-Cookie"))
                val text = resp.body?.string().orEmpty()
                val data = JSONObject(text).optJSONObject("req")?.optJSONObject("data")
                if (data != null) {
                    val mKey = data.optString("musickey").ifBlank { data.optString("qm_keyst") }
                    val mId = data.optLong("musicid", 0L).takeIf { it > 0L }?.toString()
                        ?: data.optString("uin")
                    if (mKey.isNotBlank()) {
                        cookieMap["qm_keyst"] = mKey
                        cookieMap["qqmusic_key"] = mKey
                    }
                    if (mId.isNotBlank()) {
                        cookieMap["uin"] = mId
                    }
                }
            }
        }
        return cookieHeader()
    }

    suspend fun verifyCookie(cookie: String): AccountInfo? = withContext(Dispatchers.IO) {
        val clean = SonoraStore.sanitizeCookie(cookie)
        if (clean.isBlank()) return@withContext null
        val uin = extractUin(clean)
        if (uin == "0") return@withContext null
        val nick = runCatching {
            val req = Request.Builder()
                .url("https://c.y.qq.com/rsc/fcgi-bin/fcg_get_profile_homepage.fcg?format=json&cid=205360838&userid=$uin&reqfrom=1")
                .header("User-Agent", UA)
                .header("Referer", "https://y.qq.com/")
                .header("Cookie", clean)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val obj = JSONObject(resp.body?.string().orEmpty())
                obj.optJSONObject("data")?.optJSONObject("creator")?.optString("nick").orEmpty()
            }
        }.getOrDefault("")
        AccountInfo(
            source = MusicSource.QQ,
            loggedIn = true,
            userId = uin,
            nickname = nick.ifBlank { "QQ音乐 ($uin)" },
            vipLabel = "已接入账号",
            cookie = clean,
            lastSyncTime = System.currentTimeMillis()
        )
    }

    suspend fun fetchUserPlaylists(cookie: String): List<Playlist> = withContext(Dispatchers.IO) {
        val clean = SonoraStore.sanitizeCookie(cookie)
        val uin = extractUin(clean)
        if (uin == "0") return@withContext emptyList()
        val result = mutableListOf<Playlist>()
        runCatching {
            val req = Request.Builder()
                .url("https://c.y.qq.com/rsc/fcgi-bin/fcg_get_profile_homepage.fcg?format=json&cid=205360838&userid=$uin&reqfrom=1")
                .header("User-Agent", UA)
                .header("Referer", "https://y.qq.com/")
                .header("Cookie", clean)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data") ?: return@use
                val myMusic = data.optJSONArray("mymusic")
                if (myMusic != null && myMusic.length() > 0) {
                    val liked = myMusic.getJSONObject(0)
                    val id = liked.optString("id")
                    if (id.isNotBlank() && id != "0") {
                        result.add(
                            Playlist(
                                id = id,
                                source = MusicSource.QQ,
                                title = liked.optString("title", "我喜欢"),
                                description = "QQ 音乐红心歌单",
                                coverUrl = liked.optString("laypic").replace("http://", "https://"),
                                trackCount = liked.optInt("num0", 0),
                                isUserLiked = true
                            )
                        )
                    }
                }
                val dissList = data.optJSONObject("mydiss")?.optJSONArray("list")
                if (dissList != null) {
                    for (i in 0 until dissList.length()) {
                        val d = dissList.getJSONObject(i)
                        val id = d.optString("dissid")
                        if (id.isBlank()) continue
                        result.add(
                            Playlist(
                                id = id,
                                source = MusicSource.QQ,
                                title = d.optString("title"),
                                description = d.optString("subtitle", "QQ 自建歌单"),
                                coverUrl = d.optString("picurl").replace("http://", "https://"),
                                trackCount = d.optInt("song_cnt", 0)
                            )
                        )
                    }
                }
            }
        }.onFailure { Log.w(TAG, "fetchUserPlaylists failed", it) }
        result
    }

    suspend fun fetchPlaylistTracks(dissId: String, cookie: String): List<Track> = withContext(Dispatchers.IO) {
        runCatching {
            val clean = SonoraStore.sanitizeCookie(cookie)
            val url = "https://c.y.qq.com/qzone/fcg-bin/fcg_ucc_getcdinfo_byids_cp.fcg?type=1&json=1&utf8=1&onlysong=0&disstid=$dissId&format=json"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Referer", "https://y.qq.com/n/yqq/playlist/$dissId.html")
                .apply { if (clean.isNotBlank()) header("Cookie", clean) }
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val obj = JSONObject(resp.body?.string().orEmpty())
                val cd = obj.optJSONArray("cdlist")?.optJSONObject(0) ?: return@use emptyList()
                val songs = cd.optJSONArray("songlist") ?: return@use emptyList()
                parseLegacySongList(songs)
            }
        }.getOrDefault(emptyList())
    }

    suspend fun fetchTopLists(cookie: String): List<ChartItem> = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("comm", buildComm(cookie))
            .put(
                "topList",
                JSONObject()
                    .put("module", "musicToplist.ToplistInfoServer")
                    .put("method", "GetAll")
                    .put("param", JSONObject())
            )
        val json = postMusicu(payload, cookie) ?: return@withContext emptyList()
        val groups = json.optJSONObject("topList")?.optJSONObject("data")?.optJSONArray("group")
            ?: return@withContext emptyList()
        val out = mutableListOf<ChartItem>()
        for (g in 0 until groups.length()) {
            val list = groups.getJSONObject(g).optJSONArray("toplist") ?: continue
            for (i in 0 until list.length()) {
                val o = list.getJSONObject(i)
                val songs = o.optJSONArray("song")
                val top = mutableListOf<String>()
                if (songs != null) {
                    for (j in 0 until minOf(songs.length(), 3)) {
                        val s = songs.getJSONObject(j)
                        top.add("${s.optString("title")} - ${s.optString("singerName")}")
                    }
                }
                val pic = o.optString("frontPicUrl").ifBlank { o.optString("headPicUrl") }
                out.add(
                    ChartItem(
                        id = o.optInt("topId").toString(),
                        source = MusicSource.QQ,
                        title = o.optString("title"),
                        updateFrequency = o.optString("updateTips", "每日更新"),
                        coverUrl = pic.replace("http://", "https://"),
                        topTracks = top
                    )
                )
                if (out.size >= 8) return@withContext out
            }
        }
        out
    }

    suspend fun fetchChartTracks(topId: String, cookie: String): List<Track> = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("comm", buildComm(cookie))
            .put(
                "detail",
                JSONObject()
                    .put("module", "musicToplist.ToplistInfoServer")
                    .put("method", "GetDetail")
                    .put(
                        "param",
                        JSONObject()
                            .put("topId", topId.toIntOrNull() ?: 26)
                            .put("offset", 0)
                            .put("num", 50)
                    )
            )
        val json = postMusicu(payload, cookie) ?: return@withContext emptyList()
        val arr = json.optJSONObject("detail")?.optJSONObject("data")?.optJSONArray("songInfoList")
            ?: return@withContext emptyList()
        parseMusicuSongs(arr)
    }

    suspend fun fetchRecommendedPlaylists(cookie: String): List<Playlist> = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("comm", buildComm(cookie))
            .put(
                "recomPlaylist",
                JSONObject()
                    .put("method", "get_hot_recommend")
                    .put("param", JSONObject().put("async", 1).put("cmd", 2))
                    .put("module", "playlist.HotRecommendServer")
            )
        val json = postMusicu(payload, cookie) ?: return@withContext emptyList()
        val arr = json.optJSONObject("recomPlaylist")?.optJSONObject("data")?.optJSONArray("v_hot")
            ?: return@withContext emptyList()
        val out = mutableListOf<Playlist>()
        for (i in 0 until minOf(arr.length(), 10)) {
            val o = arr.getJSONObject(i)
            out.add(
                Playlist(
                    id = o.optLong("content_id").toString(),
                    source = MusicSource.QQ,
                    title = o.optString("title"),
                    description = o.optString("username", "QQ 音乐推荐"),
                    coverUrl = o.optString("cover").replace("http://", "https://"),
                    trackCount = 0,
                    playCountText = formatCount(o.optLong("listen_num", 0L))
                )
            )
        }
        out
    }

    /**
     * Uses c.y.qq.com/soso/fcgi-bin/client_search_cp (reliable both logged-in and logged-out).
     */
    suspend fun search(keyword: String, cookie: String): List<Track> = withContext(Dispatchers.IO) {
        if (keyword.isBlank()) return@withContext emptyList()
        runCatching {
            val clean = SonoraStore.sanitizeCookie(cookie)
            val enc = URLEncoder.encode(keyword, "UTF-8")
            val url = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?p=1&n=25&w=$enc&format=json&new_json=1"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Referer", "https://y.qq.com/")
                .apply { if (clean.isNotBlank()) header("Cookie", clean) }
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val list = JSONObject(resp.body?.string().orEmpty())
                    .optJSONObject("data")
                    ?.optJSONObject("song")
                    ?.optJSONArray("list") ?: return@use emptyList()
                parseMusicuSongs(list)
            }
        }.onFailure {
            Log.w(TAG, "QQ search failed for $keyword", it)
        }.getOrDefault(emptyList())
    }

    suspend fun resolveSongUrl(
        songMid: String,
        mediaMid: String,
        quality: QualityPref,
        cookie: String
    ): String? =
        withContext(Dispatchers.IO) {
            if (songMid.isBlank()) return@withContext null
            val fileMid = mediaMid.ifBlank { songMid }
            val candidates = when (quality) {
                QualityPref.SQ -> listOf(
                    "F000$fileMid.flac",
                    "M800$fileMid.mp3",
                    "M500$fileMid.mp3",
                    "C400$fileMid.m4a"
                )
                QualityPref.HQ -> listOf(
                    "M800$fileMid.mp3",
                    "M500$fileMid.mp3",
                    "C400$fileMid.m4a"
                )
                QualityPref.STD -> listOf(
                    "M500$fileMid.mp3",
                    "C400$fileMid.m4a"
                )
            }
            for (filename in candidates) {
                val payload = JSONObject()
                    .put("comm", buildComm(cookie))
                    .put(
                        "req_0",
                        JSONObject()
                            .put("module", "vkey.GetVkeyServer")
                            .put("method", "CgiGetVkey")
                            .put(
                                "param",
                                JSONObject()
                                    .put("guid", "10000")
                                    .put("songmid", JSONArray().put(songMid))
                                    .put("filename", JSONArray().put(filename))
                                    .put("songtype", JSONArray().put(0))
                                    .put("uin", extractUin(cookie))
                                    .put("loginflag", 1)
                                    .put("platform", "20")
                            )
                    )
                val json = postMusicu(payload, cookie) ?: continue
                val data = json.optJSONObject("req_0")?.optJSONObject("data") ?: continue
                val purl = data.optJSONArray("midurlinfo")?.optJSONObject(0)?.optString("purl").orEmpty()
                if (purl.isNotBlank()) {
                    val sip = data.optJSONArray("sip")?.optString(0).orEmpty()
                        .ifBlank { "http://aqqmusic.tc.qq.com/" }
                    val candidateUrl = if (purl.startsWith("http")) purl else sip + purl
                    if (isUrlReachable(candidateUrl)) {
                        return@withContext candidateUrl
                    }
                }
            }
            null
        }

    private fun isUrlReachable(url: String): Boolean = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Range", "bytes=0-1")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            resp.code in 200..299
        }
    }.getOrDefault(false)

    suspend fun fetchLyrics(songMid: String, cookie: String): List<LyricLine> = withContext(Dispatchers.IO) {
        if (songMid.isBlank()) return@withContext emptyList()
        runCatching {
            val clean = SonoraStore.sanitizeCookie(cookie)
            val req = Request.Builder()
                .url("https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=$songMid&format=json&nobase64=0")
                .header("User-Agent", UA)
                .header("Referer", "https://y.qq.com/")
                .apply { if (clean.isNotBlank()) header("Cookie", clean) }
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val b64 = JSONObject(resp.body?.string().orEmpty()).optString("lyric")
                if (b64.isBlank()) return@use emptyList()
                val raw = String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
                LrcParser.parse(raw)
            }
        }.getOrDefault(emptyList())
    }

    private fun parseMusicuSongs(arr: JSONArray): List<Track> {
        val out = mutableListOf<Track>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val mid = o.optString("mid")
            val mediaMid = o.optJSONObject("file")?.optString("media_mid").orEmpty().ifBlank { mid }
            val album = o.optJSONObject("album")
            val albumMid = album?.optString("mid").orEmpty()
            val singers = o.optJSONArray("singer")
            val artist = buildSingers(singers)
            val cover = if (albumMid.isNotBlank()) {
                "https://y.gtimg.cn/music/photo_new/T002R300x300M000$albumMid.jpg"
            } else ""
            out.add(
                Track(
                    id = o.optLong("id").toString(),
                    source = MusicSource.QQ,
                    title = o.optString("name", o.optString("title")),
                    artist = artist,
                    album = album?.optString("name").orEmpty(),
                    coverUrl = cover,
                    durationMs = o.optLong("interval", 0L) * 1000L,
                    quality = "HQ",
                    mid = mid,
                    mediaMid = mediaMid
                )
            )
        }
        return out
    }

    private fun parseLegacySongList(arr: JSONArray): List<Track> {
        val out = mutableListOf<Track>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val mid = o.optString("songmid")
            val mediaMid = o.optString("strMediaMid").ifBlank { mid }
            val albumMid = o.optString("albummid")
            val cover = if (albumMid.isNotBlank()) {
                "https://y.gtimg.cn/music/photo_new/T002R300x300M000$albumMid.jpg"
            } else ""
            out.add(
                Track(
                    id = o.optLong("songid").toString(),
                    source = MusicSource.QQ,
                    title = o.optString("songname"),
                    artist = buildSingers(o.optJSONArray("singer")),
                    album = o.optString("albumname"),
                    coverUrl = cover,
                    durationMs = o.optLong("interval", 0L) * 1000L,
                    quality = "HQ",
                    mid = mid,
                    mediaMid = mediaMid
                )
            )
        }
        return out
    }

    private fun buildSingers(arr: JSONArray?): String {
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
