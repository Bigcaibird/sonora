package com.sonora.car.model

import org.json.JSONArray
import org.json.JSONObject

enum class MusicSource(val id: String, val displayName: String) {
    NETEASE("netease", "网易云"),
    QQ("qq", "QQ音乐"),
    KUGOU("kugou", "酷狗"),
    KUWO("kuwo", "酷我");

    companion object {
        val DEFAULT_PRIORITY: List<MusicSource> = listOf(NETEASE, QQ, KUGOU, KUWO)

        fun fromId(id: String?): MusicSource =
            entries.firstOrNull { it.id == id } ?: NETEASE

        fun normalizePriority(raw: List<MusicSource>): List<MusicSource> {
            val out = LinkedHashSet<MusicSource>(entries.size)
            raw.forEach { out.add(it) }
            DEFAULT_PRIORITY.forEach { out.add(it) }
            return out.toList()
        }

        fun parsePriorityString(raw: String?): List<MusicSource> {
            if (raw.isNullOrBlank()) return DEFAULT_PRIORITY
            val parsed = raw.split(",")
                .map { it.trim() }
                .mapNotNull { id -> entries.firstOrNull { it.id == id } }
            return normalizePriority(parsed)
        }
    }
}

enum class SourceRoutingMode(val id: String, val label: String) {
    PRIORITY_FALLBACK("priority_fallback", "优先级兜底"),
    ONLY_ACTIVE("only_active", "仅用当前音源");

    companion object {
        fun fromId(id: String?): SourceRoutingMode =
            entries.firstOrNull { it.id == id } ?: PRIORITY_FALLBACK
    }
}

data class Track(
    val id: String,
    val source: MusicSource,
    val title: String,
    val artist: String,
    val album: String = "",
    val coverUrl: String = "",
    val durationMs: Long = 0L,
    val quality: String = "HQ",
    val streamUrl: String = "",
    val mid: String = "", // QQ Music songmid
    val mediaMid: String = "" // QQ Music file.media_mid (differs from songmid on many tracks!)
) {
    val uniqueKey: String get() = "${source.id}:$id"

    fun formatDuration(): String {
        if (durationMs <= 0L) return "--:--"
        val sec = (durationMs / 1000L).toInt()
        return String.format("%02d:%02d", sec / 60, sec % 60)
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("source", source.id)
        put("title", title)
        put("artist", artist)
        put("album", album)
        put("coverUrl", coverUrl)
        put("durationMs", durationMs)
        put("quality", quality)
        put("mid", mid)
        put("mediaMid", mediaMid)
    }

    companion object {
        fun fromJson(obj: JSONObject): Track = Track(
            id = obj.optString("id"),
            source = MusicSource.fromId(obj.optString("source")),
            title = obj.optString("title"),
            artist = obj.optString("artist"),
            album = obj.optString("album"),
            coverUrl = obj.optString("coverUrl"),
            durationMs = obj.optLong("durationMs", 0L),
            quality = obj.optString("quality", "HQ"),
            mid = obj.optString("mid"),
            mediaMid = obj.optString("mediaMid")
        )
    }
}

data class Playlist(
    val id: String,
    val source: MusicSource,
    val title: String,
    val description: String = "",
    val coverUrl: String = "",
    val trackCount: Int = 0,
    val playCountText: String = "",
    val tracks: List<Track> = emptyList(),
    val isUserLiked: Boolean = false,
    val isCollected: Boolean = false
) {
    val uniqueKey: String get() = "${source.id}:$id"

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("source", source.id)
        put("title", title)
        put("description", description)
        put("coverUrl", coverUrl)
        put("trackCount", trackCount)
        put("playCountText", playCountText)
        put("isUserLiked", isUserLiked)
        put("isCollected", isCollected)
        put("tracks", JSONArray().apply { tracks.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(obj: JSONObject): Playlist {
            val arr = obj.optJSONArray("tracks")
            val list = mutableListOf<Track>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    list.add(Track.fromJson(arr.getJSONObject(i)))
                }
            }
            return Playlist(
                id = obj.optString("id"),
                source = MusicSource.fromId(obj.optString("source")),
                title = obj.optString("title"),
                description = obj.optString("description"),
                coverUrl = obj.optString("coverUrl"),
                trackCount = obj.optInt("trackCount", list.size),
                playCountText = obj.optString("playCountText"),
                tracks = list,
                isUserLiked = obj.optBoolean("isUserLiked", false),
                isCollected = obj.optBoolean("isCollected", false)
            )
        }
    }
}

data class ChartItem(
    val id: String,
    val source: MusicSource,
    val title: String,
    val updateFrequency: String,
    val coverUrl: String,
    val topTracks: List<String> = emptyList()
)

data class LyricLine(
    val timeMs: Long,
    val text: String
)

data class AccountInfo(
    val source: MusicSource,
    val loggedIn: Boolean = false,
    val userId: String = "",
    val nickname: String = "",
    val vipLabel: String = "",
    val cookie: String = "",
    val lastSyncTime: Long = 0L
)

enum class ThemePolicy(val id: String) {
    AUTO("auto"),
    NIGHT("night"),
    DAY("day");

    companion object {
        fun fromId(id: String?): ThemePolicy = entries.firstOrNull { it.id == id } ?: NIGHT
    }
}

enum class QualityPref(val id: String, val label: String) {
    SQ("sq", "SQ 无损"),
    HQ("hq", "HQ 320k"),
    STD("std", "标准");

    companion object {
        fun fromId(id: String?): QualityPref = entries.firstOrNull { it.id == id } ?: SQ
    }
}

data class UserPrefs(
    val themePolicy: ThemePolicy = ThemePolicy.NIGHT,
    val qualityPref: QualityPref = QualityPref.SQ,
    val crossFallback: Boolean = true,
    val autoResume: Boolean = true,
    val duckOnNav: Boolean = true,
    val lyricSizeSp: Float = 26f,
    val cacheLimitMb: Int = 2048,
    val autoSyncOnBoot: Boolean = true,
    val sourceMode: SourceRoutingMode = SourceRoutingMode.PRIORITY_FALLBACK,
    val activeSource: MusicSource = MusicSource.NETEASE,
    val sourcePriority: List<MusicSource> = MusicSource.DEFAULT_PRIORITY
) {
    /** 规范化后的四源优先级列表（保证主音源 activeSource 位于优先级第 1 位）。 */
    fun normalizedPriority(): List<MusicSource> {
        val base = MusicSource.normalizePriority(sourcePriority)
        return if (base.firstOrNull() == activeSource) {
            base
        } else {
            listOf(activeSource) + base.filter { it != activeSource }
        }
    }

    /** 当前生效的音源顺序：仅用当前音源模式只返回单源，优先级模式按优先级高→低返回全部四源。 */
    fun effectiveSources(): List<MusicSource> = when (sourceMode) {
        SourceRoutingMode.ONLY_ACTIVE -> listOf(activeSource)
        SourceRoutingMode.PRIORITY_FALLBACK -> normalizedPriority()
    }

    /** 切换当前主音源并同步将其置顶为最高优先级。 */
    fun withActiveSource(source: MusicSource): UserPrefs {
        val newOrder = listOf(source) + MusicSource.normalizePriority(sourcePriority).filter { it != source }
        return copy(activeSource = source, sourcePriority = newOrder)
    }

    /** 更新优先级排序并同步将首位设为当前主音源。 */
    fun withSourcePriority(order: List<MusicSource>): UserPrefs {
        val normalized = MusicSource.normalizePriority(order)
        return copy(activeSource = normalized.first(), sourcePriority = normalized)
    }
}

data class QrSession(
    val source: MusicSource,
    val key: String,
    val qrUrl: String,
    val extra: String = ""
)

enum class QrPollStatus {
    WAITING,
    SCANNED,
    CONFIRMED,
    EXPIRED,
    ERROR
}

data class QrPollResult(
    val status: QrPollStatus,
    val cookie: String = "",
    val message: String = ""
)
