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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

data class QQSongUrlResult(
    val url: String?,
    val authRejected: Boolean = false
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

    private fun extractCookieValue(cookie: String, vararg keys: String): String {
        val clean = SonoraStore.sanitizeCookie(cookie)
        for (key in keys) {
            val m = Regex("(?:^|;\\s*)$key=([^;]+)").find(clean)
            val v = m?.groupValues?.getOrNull(1)?.trim().orEmpty()
            if (v.isNotBlank()) return v
        }
        return ""
    }

    private fun isWxCookie(clean: String): Boolean {
        val key = extractCookieValue(clean, "qm_keyst", "qqmusic_key")
        return extractCookieValue(clean, "wxunionid", "unionid").isNotBlank() ||
            extractCookieValue(clean, "login_type") == "2" ||
            key.startsWith("W_X")
    }

    private fun buildAuthComm(cookie: String, gtk: Int): JSONObject {
        val clean = SonoraStore.sanitizeCookie(cookie)
        val uin = extractUin(clean)
        val authst = extractCookieValue(clean, "qm_keyst", "qqmusic_key")
        val isWx = isWxCookie(clean)
        return JSONObject()
            .put("ct", 24)
            .put("cv", 4747474)
            .put("format", "json")
            .put("platform", "yqq.json")
            .put("uin", uin)
            .put("g_tk", gtk)
            .put("tmeAppID", "qqmusic")
            .put("tmeLoginType", if (isWx) 1 else 2)
            .apply {
                if (authst.isNotBlank()) put("authst", authst)
            }
    }

    private fun resolveNumericSongId(track: Track, cookie: String, gtk: Int): Long {
        track.id.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
        val mid = track.mid.ifBlank { track.id }
        if (mid.isBlank()) return 0L
        val payload = JSONObject()
            .put("comm", buildAuthComm(cookie, gtk))
            .put(
                "detail",
                JSONObject()
                    .put("module", "music.pf_song_detail_svr")
                    .put("method", "get_song_detail_yqq")
                    .put("param", JSONObject().put("song_mid", mid))
            )
        val json = postMusicu(payload, cookie) ?: return 0L
        return json.optJSONObject("detail")
            ?.optJSONObject("data")
            ?.optJSONObject("track_info")
            ?.optLong("id", 0L) ?: 0L
    }

    @Volatile
    private var cachedLikedTid: Long = 0L

    private val refreshMutex = Mutex()
    @Volatile
    private var lastRefreshSuccessMs: Long = 0L
    @Volatile
    private var lastRefreshFailMs: Long = 0L

    private fun absorbLoginDataToCookies(
        data: JSONObject,
        cookieMap: MutableMap<String, String>,
        isWx: Boolean
    ) {
        val mKey = data.optNonNullString("musickey", "qm_keyst")
        val mId = data.optLong("musicid", 0L).takeIf { it > 0L }?.toString()
            ?: data.optNonNullString("str_musicid", "uin")
        val wxUnion = data.optNonNullString("wxunionid", "unionid")
        val openId = data.optNonNullString("openid", "wxopenid")
        val refreshKey = data.optNonNullString("refresh_key")
        val refreshToken = data.optNonNullString("refresh_token")
        val accessToken = data.optNonNullString("access_token")
        val encUin = data.optNonNullString("encryptUin", "encrypt_uin")
        val expiresIn = data.optLong("keyExpiresIn", 0L)
        val createTime = data.optLong("musickeyCreateTime", 0L)
            .takeIf { it > 0L } ?: (System.currentTimeMillis() / 1000L)
        val expiredAt = data.optLong("expired_at", data.optLong("expired_in", 0L))

        if (mKey.isNotBlank()) {
            cookieMap["qm_keyst"] = mKey
            cookieMap["qqmusic_key"] = mKey
            cookieMap["qm_key_ctime"] = createTime.toString()
        }
        if (mId.isNotBlank()) cookieMap["uin"] = mId
        if (wxUnion.isNotBlank()) cookieMap["wxunionid"] = wxUnion
        if (openId.isNotBlank()) cookieMap["qm_openid"] = openId
        if (refreshKey.isNotBlank()) cookieMap["qm_refresh_key"] = refreshKey
        if (refreshToken.isNotBlank()) cookieMap["qm_refresh_token"] = refreshToken
        if (accessToken.isNotBlank()) cookieMap["qm_access_token"] = accessToken
        if (encUin.isNotBlank()) cookieMap["euin"] = encUin
        if (expiresIn > 0L) cookieMap["qm_key_expires_in"] = expiresIn.toString()
        if (expiredAt > 0L) cookieMap["qm_expired_at"] = expiredAt.toString()
        cookieMap["login_type"] = if (isWx) "2" else "1"
    }

    fun hasRefreshCredentials(cookie: String): Boolean {
        val clean = SonoraStore.sanitizeCookie(cookie)
        return extractCookieValue(clean, "qm_refresh_key", "refresh_key").isNotBlank() ||
            extractCookieValue(clean, "qm_refresh_token", "refresh_token").isNotBlank()
    }

    /** 判断 QQ 音乐 musickey 是否临近或已经过期（提前 6 小时或四分之一有效期触发续期）。 */
    fun isCookieNearExpiry(cookie: String): Boolean {
        val clean = SonoraStore.sanitizeCookie(cookie)
        val ctime = extractCookieValue(clean, "qm_key_ctime").toLongOrNull() ?: return false
        val expiresIn = extractCookieValue(clean, "qm_key_expires_in").toLongOrNull() ?: return false
        if (ctime <= 0L || expiresIn <= 0L) return false
        val leadSec = minOf(6L * 3600L, expiresIn / 4L)
        val nowSec = System.currentTimeMillis() / 1000L
        return nowSec >= ctime + expiresIn - leadSec
    }

    /**
     * 使用保存的 refresh_key / refresh_token 无感刷新 QQ 音乐 musickey（`music.login.LoginServer / Login`，`loginMode=2`）。
     * 成功返回更新后的完整 Cookie 字符串，失败或无刷新凭据返回 null。
     */
    suspend fun refreshCookie(cookie: String, force: Boolean = false): String? = withContext(Dispatchers.IO) {
        val clean = SonoraStore.sanitizeCookie(cookie)
        if (clean.isBlank() || !hasRefreshCredentials(clean)) return@withContext null
        refreshMutex.withLock {
            val now = System.currentTimeMillis()
            if (now - lastRefreshSuccessMs < 60_000L) return@withLock null
            val failCooldown = if (force) 5_000L else 15_000L
            if (now - lastRefreshFailMs < failCooldown) return@withLock null

            val cookieMap = linkedMapOf<String, String>()
            clean.split(";").forEach { part ->
                val idx = part.indexOf('=')
                if (idx > 0) {
                    val k = part.substring(0, idx).trim()
                    val v = part.substring(idx + 1).trim()
                    if (k.isNotEmpty() && v.isNotEmpty()) cookieMap[k] = v
                }
            }
            val uin = extractUin(clean)
            val musickey = extractCookieValue(clean, "qm_keyst", "qqmusic_key")
            val openId = extractCookieValue(clean, "qm_openid", "openid")
            val refreshKey = extractCookieValue(clean, "qm_refresh_key", "refresh_key")
            val refreshToken = extractCookieValue(clean, "qm_refresh_token", "refresh_token")
            val accessToken = extractCookieValue(clean, "qm_access_token", "access_token")
            val unionId = extractCookieValue(clean, "wxunionid", "unionid")
            val expiredAt = extractCookieValue(clean, "qm_expired_at").toLongOrNull() ?: 0L
            val isWx = isWxCookie(clean)

            val keyForGtk = extractCookieValue(clean, "qm_keyst", "qqmusic_key", "p_skey", "skey")
            val gtk = if (keyForGtk.isNotBlank()) calcGtk(keyForGtk) else 5381

            val param = JSONObject()
                .put("openid", openId)
                .put("refresh_token", refreshToken)
                .put("musickey", musickey)
                .put("refresh_key", refreshKey)
                .put("loginMode", 2)
                .apply {
                    if (isWx) {
                        put("str_musicid", uin)
                        put("unionid", unionId)
                    } else {
                        put("access_token", accessToken)
                        put("expired_in", expiredAt)
                        put("musicid", uin.toLongOrNull() ?: 0L)
                    }
                }

            val payload = JSONObject()
                .put("comm", buildAuthComm(clean, gtk))
                .put(
                    "req",
                    JSONObject()
                        .put("module", "music.login.LoginServer")
                        .put("method", "Login")
                        .put("param", param)
                )
            val json = postMusicu(payload, clean)
            val reqObj = json?.optJSONObject("req")
            val reqCode = reqObj?.optInt("code", -1) ?: -1
            val data = reqObj?.optJSONObject("data")
            val newKey = data?.optNonNullString("musickey", "qm_keyst").orEmpty()
            if (reqCode != 0 || data == null || newKey.isBlank()) {
                lastRefreshFailMs = System.currentTimeMillis()
                Log.w(TAG, "refreshCookie failed reqCode=$reqCode isWx=$isWx force=$force")
                return@withLock null
            }
            lastRefreshSuccessMs = System.currentTimeMillis()
            absorbLoginDataToCookies(data, cookieMap, isWx)
            Log.i(TAG, "refreshCookie succeeded isWx=$isWx uin=$uin force=$force")
            cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
        }
    }

    /** 拉取 QQ 音乐「我喜欢」歌单的全部歌曲标识（同时包含 songId 与 songMid）。 */
    suspend fun fetchLikedTrackKeys(cookie: String): Set<String>? = withContext(Dispatchers.IO) {
        val clean = SonoraStore.sanitizeCookie(cookie)
        if (clean.isBlank() || extractUin(clean) == "0") return@withContext null
        val playlists = fetchUserPlaylists(clean, includeCollected = false)
        val liked = playlists.firstOrNull { it.isUserLiked } ?: return@withContext emptySet()
        liked.id.toLongOrNull()?.takeIf { it > 0L }?.let { cachedLikedTid = it }
        val tracks = fetchPlaylistTracks(liked.id, clean)
        val keys = HashSet<String>(tracks.size * 2)
        for (t in tracks) {
            if (t.id.isNotBlank()) keys.add(t.id)
            if (t.mid.isNotBlank()) keys.add(t.mid)
        }
        keys
    }

    private fun calcZzcSign(payload: String): String {
        val md = java.security.MessageDigest.getInstance("SHA-1")
        val hashBytes = md.digest(payload.toByteArray(Charsets.UTF_8))
        val hex = hashBytes.joinToString("") { "%02X".format(it) }
        val part1Idx = intArrayOf(23, 14, 6, 36, 16, 40, 7, 19)
        val part2Idx = intArrayOf(16, 1, 32, 12, 19, 27, 8, 5)
        val scramble = intArrayOf(
            89, 39, 179, 150, 218, 82, 58, 252, 177, 52,
            186, 123, 120, 64, 242, 133, 143, 161, 121, 179
        )
        val part1 = buildString { for (i in part1Idx) if (i < hex.length) append(hex[i]) }
        val part2 = buildString { for (i in part2Idx) if (i < hex.length) append(hex[i]) }
        val scrambled = ByteArray(20) { i ->
            ((hashBytes[i].toInt() and 0xFF) xor scramble[i]).toByte()
        }
        val b64 = android.util.Base64.encodeToString(scrambled, android.util.Base64.NO_WRAP)
            .replace("+", "")
            .replace("/", "")
            .replace("=", "")
        return ("zzc$part1$b64$part2").lowercase()
    }

    private fun postSignedMusicu(payload: JSONObject, cookie: String = ""): JSONObject? {
        return runCatching {
            val cleanCookie = SonoraStore.sanitizeCookie(cookie)
            val bodyStr = payload.toString()
            val sign = calcZzcSign(bodyStr)
            val req = Request.Builder()
                .url("https://u.y.qq.com/cgi-bin/musics.fcg?sign=$sign&_=${System.currentTimeMillis()}")
                .header("User-Agent", UA)
                .header("Referer", "https://y.qq.com/")
                .header("Origin", "https://y.qq.com")
                .apply { if (cleanCookie.isNotBlank()) header("Cookie", cleanCookie) }
                .post(bodyStr.toRequestBody(JSON_MEDIA))
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (text.isBlank()) null else JSONObject(text)
            }
        }.onFailure {
            Log.w(TAG, "postSignedMusicu failed", it)
        }.getOrNull()
    }

    /** 云端收藏 / 取消收藏 QQ 音乐歌曲（写入「我喜欢」歌单 dirId=201）。 */
    suspend fun likeTrack(track: Track, like: Boolean, cookie: String): Boolean = withContext(Dispatchers.IO) {
        val clean = SonoraStore.sanitizeCookie(cookie)
        val uin = extractUin(clean)
        if (clean.isBlank() || uin == "0") {
            Log.w(TAG, "likeTrack aborted: missing cookie or uin")
            return@withContext false
        }

        val keyForGtk = extractCookieValue(clean, "qm_keyst", "qqmusic_key", "p_skey", "skey")
        val gtk = if (keyForGtk.isNotBlank()) calcGtk(keyForGtk) else 5381
        val songIdLong = resolveNumericSongId(track, clean, gtk)
        var tid = cachedLikedTid
        if (tid <= 0L) {
            tid = fetchUserPlaylists(clean, includeCollected = false)
                .firstOrNull { it.isUserLiked }
                ?.id?.toLongOrNull() ?: 0L
            if (tid > 0L) cachedLikedTid = tid
        }

        // 1) 主通道：musics.fcg (带 zzc 签名) -> music.musicasset.PlaylistDetailWrite (AddSonglist / DelSonglist)
        if (songIdLong > 0L) {
            val method = if (like) "AddSonglist" else "DelSonglist"
            val songObj = JSONObject()
                .put("songType", 0)
                .put("songId", songIdLong)
            val paramObj = JSONObject()
                .put("dirId", 201)
                .put("bFmtUtf8", true)
                .put("v_songInfo", JSONArray().put(songObj))
                .apply { if (tid > 0L) put("tid", tid) }
            val payload = JSONObject()
                .put("comm", buildAuthComm(clean, gtk))
                .put(
                    "req",
                    JSONObject()
                        .put("module", "music.musicasset.PlaylistDetailWrite")
                        .put("method", method)
                        .put("param", paramObj)
                )
            val json = postSignedMusicu(payload, clean)
            val topCode = json?.optInt("code", -1) ?: -1
            val reqObj = json?.optJSONObject("req")
            val reqCode = reqObj?.optInt("code", -1) ?: -1
            val retCode = reqObj?.optJSONObject("data")?.optInt("retCode", 0) ?: 0
            Log.i(TAG, "likeTrack musics.fcg PlaylistDetailWrite.$method songId=$songIdLong tid=$tid top=$topCode req=$reqCode ret=$retCode body=${reqObj?.toString()?.take(200)}")
            if (topCode == 0 && reqCode == 0 && retCode == 0) return@withContext true
        } else {
            Log.w(TAG, "likeTrack: unable to resolve numeric songId for id=${track.id} mid=${track.mid}")
        }

        // 2) 回退经典网页写接口
        val songMid = track.mid.ifBlank { track.id }
        val fallbackId = if (songIdLong > 0L) songIdLong.toString() else track.id
        runCatching {
            val req = if (like) {
                val form = FormBody.Builder()
                    .add("loginUin", uin)
                    .add("hostUin", "0")
                    .add("format", "json")
                    .add("inCharset", "utf8")
                    .add("outCharset", "utf-8")
                    .add("platform", "yqq.post")
                    .add("g_tk", gtk.toString())
                    .add("midlist", songMid)
                    .add("typelist", "13")
                    .add("dirid", "201")
                    .add("addtype", "")
                    .add("formsender", "4")
                    .add("source", "153")
                    .add("r2", "0")
                    .add("r3", "1")
                    .add("utf8", "1")
                    .build()
                Request.Builder()
                    .url("https://c.y.qq.com/splcloud/fcgi-bin/fcg_music_add2songdir.fcg?g_tk=$gtk")
                    .header("User-Agent", UA)
                    .header("Referer", "https://y.qq.com/")
                    .header("Cookie", clean)
                    .post(form)
                    .build()
            } else {
                val form = FormBody.Builder()
                    .add("uin", uin)
                    .add("loginUin", uin)
                    .add("hostUin", "0")
                    .add("format", "json")
                    .add("inCharset", "utf8")
                    .add("outCharset", "utf-8")
                    .add("platform", "yqq.post")
                    .add("g_tk", gtk.toString())
                    .add("g_tk_new_20200303", gtk.toString())
                    .add("ids", fallbackId)
                    .add("types", "3")
                    .add("dirid", "201")
                    .add("from", "1")
                    .add("formsender", "4")
                    .add("source", "153")
                    .add("utf8", "1")
                    .build()
                Request.Builder()
                    .url("https://c.y.qq.com/qzone/fcg-bin/fcg_music_delbatchsong.fcg?g_tk=$gtk&g_tk_new_20200303=$gtk")
                    .header("User-Agent", UA)
                    .header("Referer", "https://y.qq.com/portal/profile.html")
                    .header("Origin", "https://y.qq.com")
                    .header("Cookie", clean)
                    .post(form)
                    .build()
            }
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                Log.i(TAG, "likeTrack legacy like=$like resp=${text.take(200)}")
                if (text.isBlank()) return@use false
                val obj = JSONObject(text)
                obj.optInt("code", -1) == 0
            }
        }.getOrDefault(false)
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
                    absorbLoginDataToCookies(data, cookieMap, isWx = true)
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
                    absorbLoginDataToCookies(data, cookieMap, isWx = false)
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

    suspend fun fetchUserPlaylists(
        cookie: String,
        includeCollected: Boolean = true
    ): List<Playlist> = withContext(Dispatchers.IO) {
        val clean = SonoraStore.sanitizeCookie(cookie)
        val uin = extractUin(clean)
        if (uin == "0") return@withContext emptyList()
        val result = mutableListOf<Playlist>()
        val seenIds = HashSet<String>()
        var profileEuin = ""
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
                val creator = data.optJSONObject("creator")
                if (creator != null) {
                    profileEuin = creator.optString("encrypt_uin")
                        .ifBlank { creator.optString("encryptUin") }
                }
                val myMusic = data.optJSONArray("mymusic")
                if (myMusic != null && myMusic.length() > 0) {
                    val liked = myMusic.getJSONObject(0)
                    val id = liked.optString("id")
                    if (id.isNotBlank() && id != "0" && seenIds.add(id)) {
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
                        if (id.isBlank() || id == "0" || !seenIds.add(id)) continue
                        val subtitle = d.optNonNullString("subtitle").ifBlank { "QQ 自建歌单" }
                        val songCnt = d.optInt("song_cnt", 0).takeIf { it > 0 }
                            ?: d.optInt("songnum", 0).takeIf { it > 0 }
                            ?: Regex("(\\d+)\\s*首").find(subtitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
                            ?: 0
                        result.add(
                            Playlist(
                                id = id,
                                source = MusicSource.QQ,
                                title = d.optString("title"),
                                description = subtitle,
                                coverUrl = d.optString("picurl").replace("http://", "https://"),
                                trackCount = songCnt
                            )
                        )
                    }
                }
            }
        }.onFailure { Log.w(TAG, "fetchUserPlaylists homepage failed", it) }

        if (includeCollected) {
            var euin = profileEuin.ifBlank {
                extractCookieValue(clean, "euin", "encrypt_uin", "encryptUin")
            }
            if (euin.isBlank()) {
                for (own in result.take(3)) {
                    euin = resolveEuinFromPlaylist(own.id, clean)
                    if (euin.isNotBlank()) break
                }
            }
            val collected = fetchCollectedPlaylists(clean, uin, euin)
            var addedCollected = 0
            for (pl in collected) {
                if (seenIds.add(pl.id)) {
                    result.add(pl)
                    addedCollected++
                }
            }
            Log.i(TAG, "fetchUserPlaylists uin=$uin total=${result.size} collected=$addedCollected hasEuin=${euin.isNotBlank()}")
        }
        result
    }

    private fun JSONObject.optNonNullString(vararg keys: String): String {
        for (k in keys) {
            if (!isNull(k)) {
                val v = optString(k, "").trim()
                if (v.isNotBlank()) return v
            }
        }
        return ""
    }

    /** 通过自建歌单详情（song_num=0）补查当前账号的 encrypt_uin，兼容旧登录态 Cookie 无 euin 的情况。 */
    private fun resolveEuinFromPlaylist(dissId: String, cleanCookie: String): String {
        val tid = dissId.toLongOrNull() ?: return ""
        if (tid <= 0L) return ""
        val keyForGtk = extractCookieValue(cleanCookie, "qm_keyst", "qqmusic_key", "p_skey", "skey")
        val gtk = if (keyForGtk.isNotBlank()) calcGtk(keyForGtk) else 5381
        val payload = JSONObject()
            .put("comm", buildAuthComm(cleanCookie, gtk))
            .put(
                "req",
                JSONObject()
                    .put("module", "music.srfDissInfo.DissInfo")
                    .put("method", "CgiGetDiss")
                    .put(
                        "param",
                        JSONObject()
                            .put("disstid", tid)
                            .put("dirid", 0)
                            .put("song_begin", 0)
                            .put("song_num", 0)
                            .put("userinfo", true)
                            .put("orderlist", true)
                            .put("onlysonglist", false)
                    )
            )
        val dirInfo = postMusicu(payload, cleanCookie)
            ?.optJSONObject("req")
            ?.optJSONObject("data")
            ?.optJSONObject("dirinfo")
            ?: return ""
        return dirInfo.optNonNullString("encrypt_uin", "encryptUin")
            .ifBlank { dirInfo.optJSONObject("creator")?.optNonNullString("encrypt_uin", "encryptUin").orEmpty() }
    }

    /**
     * 拉取 QQ 音乐用户收藏的他人歌单（双通道）：
     * 1) 主通道：u.y.qq.com/cgi-bin/musicu.fcg -> music.musicasset.PlaylistFavRead / CgiGetPlaylistFavInfo（QQ/微信登录均适用）
     * 2) 回退通道：c.y.qq.com/fav/fcgi-bin/fcg_get_profile_order_asset.fcg?reqtype=3（无需 euin）
     */
    private fun fetchCollectedPlaylists(
        cleanCookie: String,
        uin: String,
        euin: String
    ): List<Playlist> {
        val keyForGtk = extractCookieValue(cleanCookie, "qm_keyst", "qqmusic_key", "p_skey", "skey")
        val gtk = if (keyForGtk.isNotBlank()) calcGtk(keyForGtk) else 5381

        // 1) 主通道：新版 musicu.fcg RPC
        if (euin.isNotBlank()) {
            val rpcList = fetchCollectedPlaylistsViaMusicu(cleanCookie, gtk, euin)
            if (rpcList.isNotEmpty()) return rpcList
        }

        // 2) 回退通道：经典 Web CGI
        return fetchCollectedPlaylistsViaLegacyCgi(cleanCookie, uin, gtk)
    }

    private fun fetchCollectedPlaylistsViaMusicu(
        cleanCookie: String,
        gtk: Int,
        euin: String
    ): List<Playlist> {
        val out = mutableListOf<Playlist>()
        val seen = HashSet<String>()
        val pageSize = 50
        var offset = 0
        for (page in 0 until 5) {
            val payload = JSONObject()
                .put("comm", buildAuthComm(cleanCookie, gtk))
                .put(
                    "req",
                    JSONObject()
                        .put("module", "music.musicasset.PlaylistFavRead")
                        .put("method", "CgiGetPlaylistFavInfo")
                        .put(
                            "param",
                            JSONObject()
                                .put("uin", euin)
                                .put("offset", offset)
                                .put("size", pageSize)
                        )
                )
            val json = postMusicu(payload, cleanCookie) ?: break
            val reqObj = json.optJSONObject("req") ?: break
            val reqCode = reqObj.optInt("code", -1)
            val data = reqObj.optJSONObject("data")
            if (reqCode != 0 || data == null) {
                Log.w(TAG, "fetchCollectedPlaylistsViaMusicu page=$page reqCode=$reqCode")
                break
            }
            val delIds = HashSet<String>()
            val delArr = data.optJSONArray("v_delTids")
            if (delArr != null) {
                for (i in 0 until delArr.length()) {
                    val v = delArr.optLong(i, 0L)
                    if (v > 0L) delIds.add(v.toString())
                }
            }
            val list = data.optJSONArray("v_list") ?: break
            if (list.length() == 0) break
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                val id = item.optLong("tid", 0L).takeIf { it > 0L }?.toString()
                    ?: item.optNonNullString("tid", "id", "dissid")
                if (id.isBlank() || id == "0" || id in delIds || !seen.add(id)) continue
                val title = item.optNonNullString("name", "title", "dirName", "dissname")
                if (title.isBlank()) continue
                val cover = item.optNonNullString("logo", "picurl", "albumPicUrl")
                    .replace("http://", "https://")
                val songNum = item.optInt("songnum", item.optInt("songNum", 0))
                val creatorNick = item.optNonNullString("nickname")
                val desc = if (creatorNick.isNotBlank()) "QQ 收藏歌单 · $creatorNick" else "QQ 收藏歌单"
                out.add(
                    Playlist(
                        id = id,
                        source = MusicSource.QQ,
                        title = title,
                        description = desc,
                        coverUrl = cover,
                        trackCount = songNum,
                        isCollected = true
                    )
                )
            }
            val hasMore = data.optInt("hasmore", 0) == 1
            offset += list.length()
            if (!hasMore) break
        }
        Log.i(TAG, "fetchCollectedPlaylistsViaMusicu count=${out.size}")
        return out
    }

    private fun fetchCollectedPlaylistsViaLegacyCgi(
        cleanCookie: String,
        uin: String,
        gtk: Int
    ): List<Playlist> {
        val out = mutableListOf<Playlist>()
        val seen = HashSet<String>()
        val pageSize = 50
        var sin = 0
        for (page in 0 until 8) {
            val ein = sin + pageSize - 1
            val nextSin = runCatching {
                val url =
                    "https://c.y.qq.com/fav/fcgi-bin/fcg_get_profile_order_asset.fcg?" +
                        "ct=20&cid=205360956&userid=$uin&reqtype=3&sin=$sin&ein=$ein&format=json&g_tk=$gtk"
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", UA)
                    .header("Referer", "https://y.qq.com/")
                    .header("Cookie", cleanCookie)
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    val root = JSONObject(resp.body?.string().orEmpty())
                    val code = root.optInt("code", -1)
                    val data = root.optJSONObject("data")
                    if (code != 0 || data == null) {
                        Log.w(TAG, "fetchCollectedPlaylistsViaLegacyCgi page=$page code=$code msg=${root.optString("msg")}")
                        return@use -1
                    }
                    val totalDiss = data.optInt("totaldiss", 0)
                    val cdList = data.optJSONArray("cdlist") ?: return@use -1
                    if (cdList.length() == 0) return@use -1
                    for (i in 0 until cdList.length()) {
                        val d = cdList.optJSONObject(i) ?: continue
                        val id = d.optLong("dissid", 0L).takeIf { it > 0L }?.toString()
                            ?: d.optNonNullString("dissid", "tid")
                        if (id.isBlank() || id == "0" || !seen.add(id)) continue
                        val title = d.optNonNullString("dissname", "title", "name")
                        if (title.isBlank()) continue
                        val cover = d.optNonNullString("logo", "picurl")
                            .replace("http://", "https://")
                        val songNum = d.optInt("songnum", d.optInt("song_cnt", 0))
                        val creatorNick = d.optNonNullString("nickname")
                        val desc = if (creatorNick.isNotBlank()) "QQ 收藏歌单 · $creatorNick" else "QQ 收藏歌单"
                        out.add(
                            Playlist(
                                id = id,
                                source = MusicSource.QQ,
                                title = title,
                                description = desc,
                                coverUrl = cover,
                                trackCount = songNum,
                                isCollected = true
                            )
                        )
                    }
                    val advanced = sin + cdList.length()
                    if (advanced < totalDiss) advanced else -1
                }
            }.onFailure {
                Log.w(TAG, "fetchCollectedPlaylistsViaLegacyCgi page=$page failed", it)
            }.getOrDefault(-1)
            if (nextSin <= sin) break
            sin = nextSin
        }
        Log.i(TAG, "fetchCollectedPlaylistsViaLegacyCgi count=${out.size}")
        return out
    }

    suspend fun fetchPlaylistTracks(dissId: String, cookie: String): List<Track> = withContext(Dispatchers.IO) {
        val clean = SonoraStore.sanitizeCookie(cookie)
        val legacy = runCatching {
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
        if (legacy.isNotEmpty()) return@withContext legacy

        // 回退新版 musicu.fcg CgiGetDiss（部分收藏歌单/新版歌单旧接口可能返回空）
        val tid = dissId.toLongOrNull() ?: return@withContext emptyList()
        if (tid <= 0L) return@withContext emptyList()
        val keyForGtk = extractCookieValue(clean, "qm_keyst", "qqmusic_key", "p_skey", "skey")
        val gtk = if (keyForGtk.isNotBlank()) calcGtk(keyForGtk) else 5381
        val comm = if (clean.isNotBlank() && extractUin(clean) != "0") buildAuthComm(clean, gtk) else buildComm(clean)
        val payload = JSONObject()
            .put("comm", comm)
            .put(
                "req",
                JSONObject()
                    .put("module", "music.srfDissInfo.DissInfo")
                    .put("method", "CgiGetDiss")
                    .put(
                        "param",
                        JSONObject()
                            .put("disstid", tid)
                            .put("dirid", 0)
                            .put("song_begin", 0)
                            .put("song_num", 300)
                            .put("userinfo", true)
                            .put("orderlist", true)
                            .put("onlysonglist", false)
                    )
            )
        val songArr = postMusicu(payload, clean)
            ?.optJSONObject("req")
            ?.optJSONObject("data")
            ?.optJSONArray("songlist")
            ?: return@withContext emptyList()
        parseMusicuSongs(songArr)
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

    /**
     * 拉取 QQ 音乐已登录账号的「每日 30 首」个性化日推（`music.recommend.RecommendFeed.get_recommend_feed`）。
     * 未登录或接口失败返回空列表，交由上层按优先级降级或回落公共歌单。
     */
    suspend fun fetchDailyRecommend(cookie: String): List<Track> = withContext(Dispatchers.IO) {
        val clean = SonoraStore.sanitizeCookie(cookie)
        if (clean.isBlank() || extractUin(clean) == "0") return@withContext emptyList()
        val keyForGtk = extractCookieValue(clean, "qm_keyst", "qqmusic_key", "p_skey", "skey")
        val gtk = if (keyForGtk.isNotBlank()) calcGtk(keyForGtk) else 5381
        val payload = JSONObject()
            .put("comm", buildAuthComm(clean, gtk))
            .put(
                "feed",
                JSONObject()
                    .put("module", "music.recommend.RecommendFeed")
                    .put("method", "get_recommend_feed")
                    .put(
                        "param",
                        JSONObject()
                            .put("direction", 0)
                            .put("page", 1)
                            .put("v_cache", JSONArray())
                            .put("v_uniq", JSONArray())
                            .put("s_num", 0)
                    )
            )
        val json = postMusicu(payload, clean)
        val shelves = json?.optJSONObject("feed")
            ?.optJSONObject("data")
            ?.optJSONArray("v_shelf")
        var dailyDissId = ""
        if (shelves != null) {
            outer@ for (s in 0 until shelves.length()) {
                val niches = shelves.optJSONObject(s)?.optJSONArray("v_niche") ?: continue
                for (n in 0 until niches.length()) {
                    val cards = niches.optJSONObject(n)?.optJSONArray("v_card") ?: continue
                    for (c in 0 until cards.length()) {
                        val card = cards.optJSONObject(c) ?: continue
                        val title = card.optString("title")
                        val sub = card.optString("sub_title")
                        val id = card.optString("id")
                        if (id.isNotBlank() &&
                            (title.contains("每日30首") || title.contains("每日推荐") || sub.contains("每日30首"))
                        ) {
                            dailyDissId = id
                            break@outer
                        }
                    }
                }
            }
        }
        if (dailyDissId.isNotBlank()) {
            val tracks = fetchPlaylistTracks(dailyDissId, clean)
            Log.i(TAG, "fetchDailyRecommend feed dailyDissId=$dailyDissId count=${tracks.size}")
            if (tracks.isNotEmpty()) return@withContext tracks.take(30)
        }
        emptyList()
    }

    /**
     * 拉取 QQ 音乐「猜你喜欢」个性电台（`pf.radiosvr / GetRadiosonglist`，`id = 99`）。
     * 未登录返回空列表，交由上层按优先级降级或回落公共歌单。
     */
    suspend fun fetchPersonalFm(cookie: String): List<Track> = withContext(Dispatchers.IO) {
        val clean = SonoraStore.sanitizeCookie(cookie)
        if (clean.isBlank() || extractUin(clean) == "0") return@withContext emptyList()
        val keyForGtk = extractCookieValue(clean, "qm_keyst", "qqmusic_key", "p_skey", "skey")
        val gtk = if (keyForGtk.isNotBlank()) calcGtk(keyForGtk) else 5381
        val payload = JSONObject()
            .put("comm", buildAuthComm(clean, gtk))
            .put(
                "radio",
                JSONObject()
                    .put("module", "pf.radiosvr")
                    .put("method", "GetRadiosonglist")
                    .put(
                        "param",
                        JSONObject()
                            .put("id", 99)
                            .put("firstplay", 1)
                            .put("num", 20)
                    )
            )
        val json = postMusicu(payload, clean)
        val trackList = json?.optJSONObject("radio")
            ?.optJSONObject("data")
            ?.optJSONArray("track_list")
        if (trackList != null && trackList.length() > 0) {
            val parsed = parseMusicuSongs(trackList)
            Log.i(TAG, "fetchPersonalFm radio99 count=${parsed.size}")
            if (parsed.isNotEmpty()) return@withContext parsed
        }
        emptyList()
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
    ): String? = resolveSongUrlWithDetail(songMid, mediaMid, quality, cookie).url

    /**
     * 解析 QQ 音乐可播音频流地址（带鉴权、批量多音质单次 RPC、多 CDN 镜像探活与旧接口兜底）：
     * 1) 主通道：`music.vkey.GetVkey / UrlGetVkey` + `buildAuthComm`（含 `authst`/`tmeLoginType`/`g_tk`）；
     * 2) 回退通道：`vkey.GetVkeyServer / CgiGetVkey` + `buildAuthComm`；
     * 3) 返回 [QQSongUrlResult.authRejected] 便于上层在 `104003` 时自动触发票据刷新并重试。
     */
    suspend fun resolveSongUrlWithDetail(
        songMid: String,
        mediaMid: String,
        quality: QualityPref,
        cookie: String
    ): QQSongUrlResult = withContext(Dispatchers.IO) {
        if (songMid.isBlank()) return@withContext QQSongUrlResult(null)
        val clean = SonoraStore.sanitizeCookie(cookie)
        val uin = extractUin(clean)
        val authst = extractCookieValue(clean, "qm_keyst", "qqmusic_key")
        val keyForGtk = extractCookieValue(clean, "qm_keyst", "qqmusic_key", "p_skey", "skey")
        val gtk = if (keyForGtk.isNotBlank()) calcGtk(keyForGtk) else 5381
        val comm = if (uin != "0" && authst.isNotBlank()) buildAuthComm(clean, gtk) else buildComm(clean)

        val fileMid = mediaMid.ifBlank { songMid }
        val candidates = when (quality) {
            QualityPref.SQ -> listOf(
                "F000$fileMid.flac",
                "M800$fileMid.mp3",
                "O800$fileMid.ogg",
                "O600$fileMid.ogg",
                "M500$fileMid.mp3",
                "C400$fileMid.m4a"
            )
            QualityPref.HQ -> listOf(
                "M800$fileMid.mp3",
                "O800$fileMid.ogg",
                "O600$fileMid.ogg",
                "M500$fileMid.mp3",
                "C400$fileMid.m4a"
            )
            QualityPref.STD -> listOf(
                "M500$fileMid.mp3",
                "O600$fileMid.ogg",
                "C400$fileMid.m4a"
            )
        }

        val songMidArr = JSONArray().apply { repeat(candidates.size) { put(songMid) } }
        val fileNameArr = JSONArray().apply { candidates.forEach { put(it) } }
        val songTypeArr = JSONArray().apply { repeat(candidates.size) { put(0) } }

        var sawAuthReject = false

        fun queryBatchVkey(module: String, method: String, channelName: String): String? {
            val param = JSONObject()
                .put("guid", "10000")
                .put("songmid", songMidArr)
                .put("filename", fileNameArr)
                .put("songtype", songTypeArr)
                .put("uin", uin)
                .put("loginflag", 1)
                .put("platform", "20")
                .put("ctx", 0)
            val payload = JSONObject()
                .put("comm", comm)
                .put(
                    "req_0",
                    JSONObject()
                        .put("module", module)
                        .put("method", method)
                        .put("param", param)
                )
            val json = postMusicu(payload, clean) ?: return null
            val reqObj = json.optJSONObject("req_0") ?: return null
            if (reqObj.optInt("code", 0) == 104003) sawAuthReject = true
            val data = reqObj.optJSONObject("data") ?: return null
            val infoArr = data.optJSONArray("midurlinfo") ?: return null

            // 构建有序去重的 CDN 镜像列表：优先响应 sip，兜底官方 HTTPS/HTTP 节点
            val mirrors = LinkedHashSet<String>()
            val sipArr = data.optJSONArray("sip")
            if (sipArr != null) {
                for (i in 0 until sipArr.length()) {
                    val s = sipArr.optString(i).trim()
                    if (s.startsWith("http")) mirrors.add(if (s.endsWith("/")) s else "$s/")
                }
            }
            mirrors.add("https://isure.stream.qqmusic.qq.com/")
            mirrors.add("http://aqqmusic.tc.qq.com/")

            // 严格按 candidates 音质优先级顺序匹配（按 filename 建索引，防范服务端返回乱序）
            val byFile = HashMap<String, JSONObject>(infoArr.length())
            for (i in 0 until infoArr.length()) {
                val info = infoArr.optJSONObject(i) ?: continue
                if (info.optInt("result", 0) == 104003) sawAuthReject = true
                val fn = info.optNonNullString("filename")
                if (fn.isNotBlank()) byFile[fn] = info
            }
            for ((idx, wantFn) in candidates.withIndex()) {
                val info = byFile[wantFn] ?: infoArr.optJSONObject(idx) ?: continue
                val purl = info.optNonNullString("purl")
                if (purl.isBlank()) continue
                val fn = info.optNonNullString("filename").ifBlank { wantFn }
                if (purl.startsWith("http")) {
                    if (isUrlReachable(purl)) {
                        Log.i(TAG, "resolveSongUrl hit channel=$channelName mid=$songMid file=$fn direct=true")
                        return purl
                    }
                    continue
                }
                for (sip in mirrors) {
                    val candidateUrl = sip + purl
                    if (isUrlReachable(candidateUrl)) {
                        Log.i(TAG, "resolveSongUrl hit channel=$channelName mid=$songMid file=$fn sip=$sip")
                        return candidateUrl
                    }
                }
            }
            return null
        }

        // 1) 主通道：新版 music.vkey.GetVkey / UrlGetVkey（带 authst/tmeLoginType 单次批量）
        queryBatchVkey("music.vkey.GetVkey", "UrlGetVkey", "UrlGetVkey")?.let {
            return@withContext QQSongUrlResult(it, authRejected = false)
        }

        // 2) 回退通道：经典 vkey.GetVkeyServer / CgiGetVkey（带 authst 单次批量）
        queryBatchVkey("vkey.GetVkeyServer", "CgiGetVkey", "CgiGetVkey")?.let {
            return@withContext QQSongUrlResult(it, authRejected = false)
        }

        Log.w(
            TAG,
            "resolveSongUrl miss mid=$songMid fileMid=$fileMid quality=${quality.id} uin=$uin hasAuth=${authst.isNotBlank()} authRejected=$sawAuthReject"
        )
        QQSongUrlResult(null, authRejected = sawAuthReject)
    }

    private fun isUrlReachable(url: String): Boolean = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Referer", "https://y.qq.com/")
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
            val mid = o.optNonNullString("mid")
            val mediaMid = o.optJSONObject("file")?.optNonNullString("media_mid").orEmpty().ifBlank { mid }
            val album = o.optJSONObject("album")
            val albumMid = album?.optNonNullString("mid").orEmpty()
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
            val mid = o.optNonNullString("songmid")
            val mediaMid = o.optNonNullString("strMediaMid").ifBlank { mid }
            val albumMid = o.optNonNullString("albummid")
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
