package com.sonora.car.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.sonora.car.model.AccountInfo
import com.sonora.car.model.MusicSource
import com.sonora.car.model.Playlist
import com.sonora.car.model.QualityPref
import com.sonora.car.model.SourceRoutingMode
import com.sonora.car.model.ThemePolicy
import com.sonora.car.model.Track
import com.sonora.car.model.UserPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class LastPlaybackSnapshot(
    val queue: List<Track>,
    val index: Int,
    val positionMs: Long
)

/**
 * Local persistence with Android Keystore AES-GCM encryption for session cookies
 * and off-main-thread file I/O for playlists, recent tracks, and playback resume state.
 */
class SonoraStore(private val context: Context) {

    private val prefs = context.getSharedPreferences("sonora_prefs", Context.MODE_PRIVATE)
    private val cacheDir = File(context.filesDir, "sonora_cache").apply { mkdirs() }

    companion object {
        private const val KEYSTORE_ALIAS = "sonora_cookie_aes_key"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val GCM_TAG_BITS = 128

        fun sanitizeCookie(raw: String): String {
            return raw
                .replace("\r", "")
                .replace("\n", "")
                .filter { it.code in 0x20..0x7E }
                .trim()
        }
    }

    private fun getOrCreateKey(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey
        if (existing != null) return@runCatching existing

        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEYSTORE_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        gen.generateKey()
    }.getOrNull()

    private fun encryptSecret(plain: String): String {
        if (plain.isBlank()) return ""
        val key = getOrCreateKey() ?: return ""
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val enc = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(1 + iv.size + enc.size)
            combined[0] = iv.size.toByte()
            System.arraycopy(iv, 0, combined, 1, iv.size)
            System.arraycopy(enc, 0, combined, 1 + iv.size, enc.size)
            "enc:" + Base64.encodeToString(combined, Base64.NO_WRAP)
        }.getOrDefault("")
    }

    private fun decryptSecret(stored: String): String {
        if (stored.isBlank()) return ""
        if (!stored.startsWith("enc:")) return "" // Reject legacy plaintext
        val key = getOrCreateKey() ?: return ""
        return runCatching {
            val combined = Base64.decode(stored.removePrefix("enc:"), Base64.NO_WRAP)
            val ivLen = combined[0].toInt() and 0xFF
            val iv = combined.copyOfRange(1, 1 + ivLen)
            val enc = combined.copyOfRange(1 + ivLen, combined.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(enc), Charsets.UTF_8)
        }.getOrDefault("")
    }

    fun getUserPrefs(): UserPrefs {
        val crossFallback = prefs.getBoolean("cross_fallback", true)
        val rawMode = prefs.getString("source_routing_mode", null)
        val mode = if (rawMode != null) {
            SourceRoutingMode.fromId(rawMode)
        } else if (crossFallback) {
            SourceRoutingMode.PRIORITY_FALLBACK
        } else {
            SourceRoutingMode.ONLY_ACTIVE
        }
        val priority = MusicSource.parsePriorityString(prefs.getString("source_priority", null))
        val active = prefs.getString("active_source", null)
            ?.let { MusicSource.fromId(it) }
            ?: priority.first()
        val alignedPriority = listOf(active) + priority.filter { it != active }
        return UserPrefs(
            themePolicy = ThemePolicy.fromId(prefs.getString("theme_policy", ThemePolicy.NIGHT.id)),
            qualityPref = QualityPref.fromId(prefs.getString("quality_pref", QualityPref.SQ.id)),
            crossFallback = mode == SourceRoutingMode.PRIORITY_FALLBACK,
            autoResume = prefs.getBoolean("auto_resume", true),
            duckOnNav = prefs.getBoolean("duck_on_nav", true),
            lyricSizeSp = prefs.getFloat("lyric_size_sp", 26f),
            cacheLimitMb = prefs.getInt("cache_limit_mb", 2048),
            autoSyncOnBoot = prefs.getBoolean("auto_sync_boot", true),
            sourceMode = mode,
            activeSource = active,
            sourcePriority = alignedPriority
        )
    }

    fun saveUserPrefs(p: UserPrefs) {
        val normalized = p.normalizedPriority()
        val effectiveCross = p.sourceMode == SourceRoutingMode.PRIORITY_FALLBACK
        prefs.edit()
            .putString("theme_policy", p.themePolicy.id)
            .putString("quality_pref", p.qualityPref.id)
            .putBoolean("cross_fallback", effectiveCross)
            .putBoolean("auto_resume", p.autoResume)
            .putBoolean("duck_on_nav", p.duckOnNav)
            .putFloat("lyric_size_sp", p.lyricSizeSp)
            .putInt("cache_limit_mb", p.cacheLimitMb)
            .putBoolean("auto_sync_boot", p.autoSyncOnBoot)
            .putString("source_routing_mode", p.sourceMode.id)
            .putString("active_source", normalized.first().id)
            .putString("source_priority", normalized.joinToString(",") { it.id })
            .apply()
    }

    fun getAccount(source: MusicSource): AccountInfo {
        val prefix = "acc_${source.id}_"
        val encCookie = prefs.getString("${prefix}cookie_enc", "").orEmpty()
        val cookie = decryptSecret(encCookie)
        return AccountInfo(
            source = source,
            loggedIn = cookie.isNotBlank(),
            userId = prefs.getString("${prefix}uid", "").orEmpty(),
            nickname = prefs.getString("${prefix}nick", "").orEmpty(),
            vipLabel = prefs.getString("${prefix}vip", "").orEmpty(),
            cookie = cookie,
            lastSyncTime = prefs.getLong("${prefix}sync", 0L)
        )
    }

    fun saveAccount(info: AccountInfo) {
        val prefix = "acc_${info.source.id}_"
        val cleanCookie = sanitizeCookie(info.cookie)
        val encCookie = encryptSecret(cleanCookie)
        prefs.edit()
            .remove("${prefix}cookie") // Purge any legacy plaintext key
            .putString("${prefix}uid", info.userId)
            .putString("${prefix}nick", info.nickname)
            .putString("${prefix}vip", info.vipLabel)
            .putString("${prefix}cookie_enc", encCookie)
            .putLong("${prefix}sync", info.lastSyncTime)
            .apply()
    }

    fun clearAccount(source: MusicSource) {
        saveAccount(AccountInfo(source = source, loggedIn = false))
    }

    suspend fun getCachedPlaylists(source: MusicSource): List<Playlist> = withContext(Dispatchers.IO) {
        val f = File(cacheDir, "playlists_${source.id}.json")
        if (!f.exists()) return@withContext emptyList()
        runCatching {
            val arr = JSONArray(f.readText())
            List(arr.length()) { Playlist.fromJson(arr.getJSONObject(it)) }
        }.getOrDefault(emptyList())
    }

    suspend fun saveCachedPlaylists(source: MusicSource, list: List<Playlist>) = withContext(Dispatchers.IO) {
        runCatching {
            val arr = JSONArray().apply { list.forEach { put(it.toJson()) } }
            File(cacheDir, "playlists_${source.id}.json").writeText(arr.toString())
        }
    }

    suspend fun getRecentTracks(): List<Track> = withContext(Dispatchers.IO) {
        val f = File(cacheDir, "recent_tracks.json")
        if (!f.exists()) return@withContext emptyList()
        runCatching {
            val arr = JSONArray(f.readText())
            List(arr.length()) { Track.fromJson(arr.getJSONObject(it)) }
        }.getOrDefault(emptyList())
    }

    suspend fun addRecentTrack(track: Track) = withContext(Dispatchers.IO) {
        val current = getRecentTracks().toMutableList()
        current.removeAll { it.uniqueKey == track.uniqueKey }
        current.add(0, track)
        val trimmed = current.take(50)
        runCatching {
            val arr = JSONArray().apply { trimmed.forEach { put(it.toJson()) } }
            File(cacheDir, "recent_tracks.json").writeText(arr.toString())
        }
    }

    suspend fun saveLastPlayback(queue: List<Track>, index: Int, positionMs: Long) = withContext(Dispatchers.IO) {
        runCatching {
            val obj = JSONObject()
                .put("index", index)
                .put("positionMs", positionMs)
                .put("queue", JSONArray().apply { queue.take(50).forEach { put(it.toJson()) } })
            File(cacheDir, "last_playback.json").writeText(obj.toString())
        }
    }

    suspend fun getLastPlayback(): LastPlaybackSnapshot? = withContext(Dispatchers.IO) {
        val f = File(cacheDir, "last_playback.json")
        if (!f.exists()) return@withContext null
        runCatching {
            val obj = JSONObject(f.readText())
            val arr = obj.optJSONArray("queue") ?: return@runCatching null
            val list = List(arr.length()) { Track.fromJson(arr.getJSONObject(it)) }
            if (list.isEmpty()) return@runCatching null
            LastPlaybackSnapshot(
                queue = list,
                index = obj.optInt("index", 0).coerceIn(0, list.lastIndex),
                positionMs = obj.optLong("positionMs", 0L).coerceAtLeast(0L)
            )
        }.getOrNull()
    }

    suspend fun getAudioCacheSizeMb(): Int = withContext(Dispatchers.IO) {
        val exoDir = File(context.cacheDir, "sonora_audio_cache")
        if (!exoDir.exists()) return@withContext 0
        val bytes = exoDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        (bytes / (1024L * 1024L)).toInt()
    }

    fun isLocalLiked(uniqueKey: String): Boolean {
        if (uniqueKey.isBlank()) return false
        return prefs.getStringSet("local_liked_keys", emptySet())?.contains(uniqueKey) == true
    }

    fun setLocalLiked(uniqueKey: String, liked: Boolean) {
        if (uniqueKey.isBlank()) return
        val current = prefs.getStringSet("local_liked_keys", emptySet())?.toMutableSet() ?: mutableSetOf()
        if (liked) current.add(uniqueKey) else current.remove(uniqueKey)
        prefs.edit().putStringSet("local_liked_keys", current).apply()
    }

    fun getRepeatMode(defaultMode: Int): Int = prefs.getInt("play_repeat_mode", defaultMode)

    fun getShuffleMode(): Boolean = prefs.getBoolean("play_shuffle_mode", false)

    fun savePlayMode(repeatMode: Int, shuffleEnabled: Boolean) {
        prefs.edit()
            .putInt("play_repeat_mode", repeatMode)
            .putBoolean("play_shuffle_mode", shuffleEnabled)
            .apply()
    }
}
