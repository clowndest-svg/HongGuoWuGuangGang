// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.content.SharedPreferences
import com.hongguotv.core.PlaybackSpeed
import com.hongguotv.core.Series
import com.hongguotv.core.VideoFrameMode
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject

internal enum class CasSharpenLevel(val label: String, val intensity: Float) {
    OFF("关闭", 0f),
    LIGHT("轻度", 0.35f),
    STANDARD("标准", 0.65f),
}

internal enum class AudioEnhancerLevel(val label: String, val gainMb: Int) {
    OFF("关闭", 0),
    SOFT("柔和 (+4dB)", 400),
    CLEAR("夜间人声 (+8dB)", 800),
}

internal data class SeriesPlaybackOverride(
    val skipIntroSeconds: Int? = null,
    val skipOutroSeconds: Int? = null,
    val speed: Float? = null,
    val frameMode: VideoFrameMode? = null,
)

internal data class EpisodeBookmark(
    val series: Series,
    val episodeIndex: Int,
    val episodeId: String,
    val positionMs: Long,
    val createdAt: Long,
) {
    fun resolve(episodes: List<String>): Int? =
        episodes.indexOf(episodeId).takeIf { it >= 0 }
}

/**
 * 独立扩展设置与轻量化状态存储（native-extras-v1）：与主片库及 ViewingPreferences 隔离，
 * 确保扩展功能不增大主片库同步负担，也不影响既有片库与设置测试契约。
 */
internal class LocalExtrasStore(context: Context, private val defaultSeekPreview: Boolean = true) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("native-extras-v1", Context.MODE_PRIVATE)

    companion object {
        val overscanOptions = listOf(0, 2, 4, 5)
        private const val MAX_BOOKMARKS = 100
    }

    var overscanPercent: Int
        get() = prefs.getInt("overscan_percent", 0).takeIf { it in overscanOptions } ?: 0
        set(value) {
            val normalized = value.takeIf { it in overscanOptions } ?: 0
            prefs.edit().putInt("overscan_percent", normalized).apply()
        }

    var casSharpenLevel: CasSharpenLevel
        get() = prefs.getString("cas_sharpen", null)?.let { name ->
            CasSharpenLevel.entries.firstOrNull { it.name == name }
        } ?: CasSharpenLevel.OFF
        set(value) = prefs.edit().putString("cas_sharpen", value.name).apply()

    var audioEnhancerLevel: AudioEnhancerLevel
        get() = prefs.getString("audio_enhancer", null)?.let { name ->
            AudioEnhancerLevel.entries.firstOrNull { it.name == name }
        } ?: AudioEnhancerLevel.OFF
        set(value) = prefs.edit().putString("audio_enhancer", value.name).apply()

    var seekPreviewEnabled: Boolean
        get() = if (prefs.contains("seek_preview")) prefs.getBoolean("seek_preview", defaultSeekPreview)
        else defaultSeekPreview
        set(value) = prefs.edit().putBoolean("seek_preview", value).apply()

    /** 防拉伸兼容渲染：强制使用 TextureView，绕开部分电视底层硬件覆盖层强行拉伸问题。 */
    var compatTextureRender: Boolean
        get() = prefs.getBoolean("compat_texture_render", false)
        set(value) = prefs.edit().putBoolean("compat_texture_render", value).apply()

    var promptedUpdateVersionCode: Long
        get() = prefs.getLong("prompted_update_vc", 0L)
        set(value) = prefs.edit().putLong("prompted_update_vc", value).apply()

    private var overrideSource: String? = null
    private var overrideRoot = JSONObject()
    private val resolved = mutableMapOf<String, SeriesPlaybackOverride>()

    @Synchronized
    fun seriesOverride(seriesId: String): SeriesPlaybackOverride? {
        if (seriesId.isBlank()) return null
        val snapshot = readOverridesJson()
        resolved[seriesId]?.let { return it }
        val root = snapshot.optJSONObject(seriesId) ?: return null
        val intro = if (root.has("intro")) root.optInt("intro").takeIf { it in ViewingPreferences.skipOptions } else null
        val outro = if (root.has("outro")) root.optInt("outro").takeIf { it in ViewingPreferences.skipOptions } else null
        val speed = if (root.has("speed")) PlaybackSpeed.normalize(root.optDouble("speed", 1.0).toFloat()) else null
        val frame = if (root.has("frameMode")) VideoFrameMode.fromStoredOrNull(root.optString("frameMode")) else null
        return SeriesPlaybackOverride(intro, outro, speed, frame).takeIf {
            it.skipIntroSeconds != null || it.skipOutroSeconds != null || it.speed != null || it.frameMode != null
        }?.also { resolved[seriesId] = it }
    }

    @Synchronized
    fun saveSeriesOverride(seriesId: String, value: SeriesPlaybackOverride?) {
        if (seriesId.isBlank()) return
        val root = readOverridesJson()
        if (
            value == null ||
            (value.skipIntroSeconds == null &&
                value.skipOutroSeconds == null &&
                value.speed == null &&
                value.frameMode == null)
        ) {
            root.remove(seriesId)
        } else {
            val row = JSONObject()
            value.skipIntroSeconds?.let { row.put("intro", it) }
            value.skipOutroSeconds?.let { row.put("outro", it) }
            value.speed?.let { row.put("speed", PlaybackSpeed.normalize(it).toDouble()) }
            value.frameMode?.let { row.put("frameMode", it.name) }
            root.put(seriesId, row)
        }
        overrideSource = root.toString()
        resolved.remove(seriesId)
        prefs.edit().putString("series_overrides", overrideSource).apply()
    }

    // SharedPreferences 内存快照也可被导入流程替换，只有原文变化时才重新解析。
    private fun readOverridesJson(): JSONObject {
        val raw = prefs.getString("series_overrides", null)
        if (raw != overrideSource) {
            overrideSource = raw
            overrideRoot = runCatching { JSONObject(raw ?: "{}") }.getOrElse { JSONObject() }
            resolved.clear()
        }
        return overrideRoot
    }

    fun clearBookmarks() = prefs.edit().remove("bookmarks").apply()

    fun bookmarks(): List<EpisodeBookmark> {
        val raw = prefs.getString("bookmarks", null) ?: return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val id = o.optString("seriesId")
                val title = o.optString("title")
                val epId = o.optString("episodeId")
                if (id.isBlank() || title.isBlank() || epId.isBlank()) continue
                add(
                    EpisodeBookmark(
                        Series(id, title, o.optString("cover"), badge = o.optString("badge")),
                        o.optInt("episodeIndex", 0).coerceAtLeast(0),
                        epId,
                        o.optLong("positionMs", 0L).coerceAtLeast(0L),
                        o.optLong("createdAt", 0L).coerceAtLeast(0L),
                    )
                )
            }
        }.sortedByDescending { it.createdAt }
    }

    fun addBookmark(bookmark: EpisodeBookmark) {
        val existing = bookmarks().filterNot {
            it.series.id == bookmark.series.id &&
                it.episodeId == bookmark.episodeId &&
                abs(it.positionMs - bookmark.positionMs) <= 5_000L
        }
        saveBookmarks((listOf(bookmark) + existing).take(MAX_BOOKMARKS))
    }

    fun removeBookmark(bookmark: EpisodeBookmark) {
        saveBookmarks(
            bookmarks().filterNot {
                it.series.id == bookmark.series.id &&
                    it.episodeId == bookmark.episodeId &&
                    it.positionMs == bookmark.positionMs &&
                    it.createdAt == bookmark.createdAt
            }
        )
    }

    private fun saveBookmarks(rows: List<EpisodeBookmark>) {
        val array = JSONArray()
        rows.forEach { b ->
            array.put(
                JSONObject()
                    .put("seriesId", b.series.id)
                    .put("title", b.series.title)
                    .put("cover", b.series.cover)
                    .put("badge", b.series.badge)
                    .put("episodeIndex", b.episodeIndex)
                    .put("episodeId", b.episodeId)
                    .put("positionMs", b.positionMs)
                    .put("createdAt", b.createdAt)
            )
        }
        prefs.edit().putString("bookmarks", array.toString()).apply()
    }

    fun trackPendingReservations(pendingIds: Set<String>) {
        if (pendingIds.isEmpty()) return
        val known = (prefs.getStringSet("tracked_pending_reserves", null) ?: emptySet()) + pendingIds
        prefs.edit().putStringSet("tracked_pending_reserves", known).apply()
    }

    fun detectNewlyOnlineReservations(onlineIds: Set<String>): Set<String> {
        val tracked = prefs.getStringSet("tracked_pending_reserves", null) ?: emptySet()
        val freshlyOnline = tracked.intersect(onlineIds)
        val notified = prefs.getStringSet("notified_online_reserves", null) ?: emptySet()
        return freshlyOnline + notified.intersect(onlineIds)
    }

    fun markOnlineReservationsSeen(onlineIds: Set<String>) {
        if (onlineIds.isEmpty()) return
        val tracked = (prefs.getStringSet("tracked_pending_reserves", null) ?: emptySet()) - onlineIds
        val notified = (prefs.getStringSet("notified_online_reserves", null) ?: emptySet()) + onlineIds
        prefs.edit()
            .putStringSet("tracked_pending_reserves", tracked)
            .putStringSet("notified_online_reserves", notified)
            .apply()
    }
}
