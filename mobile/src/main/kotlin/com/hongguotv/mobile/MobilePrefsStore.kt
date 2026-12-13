// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.hongguotv.core.AccountCredentials
import com.hongguotv.core.PlaybackSpeed
import com.hongguotv.core.Series
import com.hongguotv.core.VideoFrameMode
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject

internal enum class MobileCasLevel(val label: String, val intensity: Float) {
    OFF("关闭", 0f),
    LIGHT("轻度", 0.35f),
    STANDARD("标准", 0.65f),
}

internal enum class MobileAudioLevel(val label: String, val gainMb: Int) {
    OFF("关闭", 0),
    SOFT("柔和 (+4dB)", 400),
    CLEAR("人声清晰 (+8dB)", 800),
}

internal data class MobileSeriesOverride(
    val skipIntroSeconds: Int? = null,
    val skipOutroSeconds: Int? = null,
    val speed: Float? = null,
    val frameMode: VideoFrameMode? = null,
)

internal data class MobileBookmark(
    val series: Series,
    val episodeIndex: Int,
    val episodeId: String,
    val positionMs: Long,
    val createdAt: Long,
)

internal data class MobileHistoryItem(
    val series: Series,
    val episodeIndex: Int,
    val episodeId: String,
    val positionMs: Long,
    val updatedAt: Long,
)

/**
 * 手机与平板端本地设置、历史、收藏、书签、单剧覆写、隐藏剧集恢复与投屏记忆。
 */
internal class MobilePrefsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("hongguo_mobile_prefs_v1", Context.MODE_PRIVATE)

    companion object {
        val qualityOptions = listOf(1080, 720, 480)
        val skipOptions = listOf(0, 5, 10, 15, 20)
        private val mutationLock = Any()
        private val casLock = Any()
        @Volatile private var pendingHidden: Pair<SharedPreferences, List<Series>>? = null
        private const val MAX_BOOKMARKS = 100
        private const val MAX_HISTORY = 120
        // 跨页面、跨 Store 按提交顺序读写。队列内不等待主线程，也不嵌套排队。
        private val historyWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "hg-mobile-history").apply { isDaemon = true }
        }
        // 只在串行队列内使用。跨 Store 通过原始值识别外部清空和变化。
        private var historyCache: Pair<String, List<MobileHistoryItem>>? = null
        private const val MAX_FAVORITES = 200
    }

    var preferredQuality: Int
        get() = prefs.getInt("preferred_quality", 1080).takeIf { it in qualityOptions } ?: 1080
        set(value) = prefs.edit().putInt("preferred_quality", value.takeIf { it in qualityOptions } ?: 1080).apply()

    // 冷启动不等待偏好文件加载，手动选择和迁移标记一次提交。
    var casLevel: MobileCasLevel
        get() = synchronized(casLock) {
            if (!prefs.getBoolean("cas_default_migrated_v2", false)) {
                casLevel = MobileCasLevel.OFF
                MobileCasLevel.OFF
            } else {
                val level = prefs.getString("cas_level", null)
                MobileCasLevel.entries.firstOrNull { it.name == level } ?: MobileCasLevel.OFF
            }
        }
        set(value) = synchronized(casLock) {
            prefs.edit().putString("cas_level", value.name).putBoolean("cas_default_migrated_v2", true).apply()
        }

    var audioLevel: MobileAudioLevel
        get() = prefs.getString("audio_level", null)?.let { n -> MobileAudioLevel.entries.firstOrNull { it.name == n } } ?: MobileAudioLevel.OFF
        set(value) = prefs.edit().putString("audio_level", value.name).apply()

    var seekPreviewEnabled: Boolean
        get() = prefs.getBoolean("seek_preview", true)
        set(value) = prefs.edit().putBoolean("seek_preview", value).apply()

    var danmakuEnabled: Boolean
        get() = prefs.getBoolean("danmaku_enabled", true)
        set(value) = prefs.edit().putBoolean("danmaku_enabled", value).apply()

    var defaultFrameMode: VideoFrameMode
        get() = VideoFrameMode.fromStored(prefs.getString("default_frame_mode", null))
        set(value) = prefs.edit().putString("default_frame_mode", value.name).apply()

    fun effectiveFrameMode(seriesId: String): VideoFrameMode =
        seriesOverride(seriesId)?.frameMode ?: defaultFrameMode

    var defaultSkipIntroSeconds: Int
        get() = prefs.getInt("skip_intro", 0).takeIf { it in skipOptions } ?: 0
        set(value) = prefs.edit().putInt("skip_intro", value.takeIf { it in skipOptions } ?: 0).apply()

    var defaultSkipOutroSeconds: Int
        get() = prefs.getInt("skip_outro", 0).takeIf { it in skipOptions } ?: 0
        set(value) = prefs.edit().putInt("skip_outro", value.takeIf { it in skipOptions } ?: 0).apply()

    fun saveSkipDefaults(intro: Int, outro: Int) {
        prefs.edit().putInt("skip_intro", intro).putInt("skip_outro", outro).apply()
    }

    var tvConsoleUrl: String
        get() = prefs.getString("tv_console_url", "") ?: ""
        set(value) = prefs.edit().putString("tv_console_url", value.trim()).apply()

    var promptedUpdateVersionCode: Long
        get() = prefs.getLong("prompted_update_vc", 0L)
        set(value) = prefs.edit().putLong("prompted_update_vc", value).apply()

    fun seriesOverride(seriesId: String): MobileSeriesOverride? {
        if (seriesId.isBlank()) return null
        val o = readOverrides().optJSONObject(seriesId) ?: return null
        val intro = if (o.has("intro")) o.optInt("intro").takeIf { it in skipOptions } else null
        val outro = if (o.has("outro")) o.optInt("outro").takeIf { it in skipOptions } else null
        val speed = if (o.has("speed")) PlaybackSpeed.normalize(o.optDouble("speed", 1.0).toFloat()) else null
        val frameMode = VideoFrameMode.fromStoredOrNull(o.optString("frameMode").takeIf { it.isNotBlank() })
        return MobileSeriesOverride(intro, outro, speed, frameMode).takeIf {
            it.skipIntroSeconds != null || it.skipOutroSeconds != null || it.speed != null || it.frameMode != null
        }
    }

    fun saveSeriesOverride(seriesId: String, value: MobileSeriesOverride?): Unit = synchronized(mutationLock) {
        if (seriesId.isBlank()) return@synchronized
        val root = readOverrides()
        if (value == null || (value.skipIntroSeconds == null && value.skipOutroSeconds == null &&
                value.speed == null && value.frameMode == null)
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
        prefs.edit().putString("series_overrides", root.toString()).apply()
    }

    private fun readOverrides(): JSONObject =
        runCatching { JSONObject(prefs.getString("series_overrides", null) ?: "{}") }.getOrDefault(JSONObject())

    @Volatile private var favoriteCache: Pair<String?, List<Series>>? = null
    @Volatile private var hiddenCache: Pair<String?, List<Series>>? = null

    fun localFavorites(): List<Series> {
        val raw = prefs.getString("local_favorites", null)
        favoriteCache?.takeIf { it.first == raw }?.let { return it.second }
        // 写入与发布之间命中的读取只需等快照发布，不在锁内解析 JSON。
        synchronized(this) {
            favoriteCache?.takeIf { it.first == raw }?.let { return it.second }
        }
        val snapshot = java.util.Collections.unmodifiableList(parseSeries(raw))
        // 较早开始的读取不能覆盖写线程刚发布的快照。
        synchronized(this) {
            if (prefs.getString("local_favorites", null) == raw) favoriteCache = raw to snapshot
        }
        return snapshot
    }

    private fun parseSeries(value: String?): List<Series> {
        val raw = value ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { runCatching { Series.fromJson(it) }.getOrNull() }
                ?.takeIf { it.id.isNotBlank() && it.title.isNotBlank() }
        }
    }

    fun isLocalFavorite(seriesId: String): Boolean = localFavorites().any { it.id == seriesId }

    fun toggleLocalFavorite(series: Series): Boolean = synchronized(mutationLock) {
        val list = localFavorites().toMutableList()
        val removed = list.removeAll { it.id == series.id }
        if (!removed) list.add(0, series)
        val snapshot = java.util.Collections.unmodifiableList(list.take(MAX_FAVORITES))
        val raw = JSONArray(snapshot.map { it.toJson() }).toString()
        synchronized(this) {
            prefs.edit().putString("local_favorites", raw).apply()
            favoriteCache = raw to snapshot
        }
        !removed
    }

    data class LibrarySnapshot(
        val history: List<MobileHistoryItem>,
        val favorites: List<Series>,
        val bookmarks: List<MobileBookmark>,
        val hidden: List<Series>,
    ) {
        val progress = history.associateBy { it.series.id }
    }

    // 在写删队列中取一致的历史快照，界面不等待 Future。取消后释放页面引用。
    fun readLibrary(callback: (LibrarySnapshot) -> Unit): () -> Unit {
        val target = java.util.concurrent.atomic.AtomicReference<((LibrarySnapshot) -> Unit)?>(callback)
        val task = historyWorker.submit {
            val snapshot = LibrarySnapshot(readHistory(), localFavorites(), bookmarks(), hiddenSeries())
            android.os.Handler(android.os.Looper.getMainLooper()).post { target.getAndSet(null)?.invoke(snapshot) }
        }
        return { target.set(null); task.cancel(false) }
    }

    fun localHistory(): List<MobileHistoryItem> =
        historyWorker.submit<List<MobileHistoryItem>> { readHistory() }.get()

    private fun readHistory(): List<MobileHistoryItem> {
        val raw = prefs.getString("local_history", null) ?: return emptyList()
        historyCache?.takeIf { it.first == raw }?.let { return it.second }
        return parseHistory(raw).also { historyCache = raw to it }
    }

    private fun parseHistory(raw: String): List<MobileHistoryItem> {
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val seriesObj = o.optJSONObject("series") ?: continue
                val series = runCatching { Series.fromJson(seriesObj) }.getOrNull() ?: continue
                val epId = o.optString("episodeId")
                if (series.id.isBlank() || series.title.isBlank() || epId.isBlank()) continue
                add(
                    MobileHistoryItem(
                        series,
                        o.optInt("episodeIndex", 0).coerceAtLeast(0),
                        epId,
                        o.optLong("positionMs", 0L).coerceAtLeast(0L),
                        o.optLong("updatedAt", 0L),
                    )
                )
            }
        }
    }

    fun progressOf(seriesId: String): MobileHistoryItem? = localHistory().firstOrNull { it.series.id == seriesId }

    fun recordHistory(series: Series, episodeIndex: Int, episodeId: String, positionMs: Long) {
        if (series.id.isBlank() || series.title.isBlank() || episodeId.isBlank()) return
        val entry = MobileHistoryItem(series, episodeIndex, episodeId, positionMs, System.currentTimeMillis())
        historyWorker.execute {
            val others = readHistory().filterNot { it.series.id == series.id }
            writeHistory((listOf(entry) + others).take(MAX_HISTORY))
        }
    }

    fun removeHistory(seriesId: String) {
        historyWorker.execute {
            writeHistory(readHistory().filterNot { it.series.id == seriesId })
        }
    }

    private fun writeHistory(next: List<MobileHistoryItem>) {
        val arr = JSONArray()
        next.forEach { h ->
            arr.put(
                JSONObject()
                    .put("series", h.series.toJson())
                    .put("episodeIndex", h.episodeIndex)
                    .put("episodeId", h.episodeId)
                    .put("positionMs", h.positionMs)
                    .put("updatedAt", h.updatedAt)
            )
        }
        val encoded = arr.toString()
        prefs.edit().putString("local_history", encoded).apply()
        historyCache = encoded to next
    }

    fun bookmarks(): List<MobileBookmark> {
        val raw = prefs.getString("bookmarks", null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val seriesObj = o.optJSONObject("series") ?: continue
                val series = runCatching { Series.fromJson(seriesObj) }.getOrNull() ?: continue
                val epId = o.optString("episodeId")
                if (series.id.isBlank() || epId.isBlank()) continue
                add(
                    MobileBookmark(
                        series,
                        o.optInt("episodeIndex", 0).coerceAtLeast(0),
                        epId,
                        o.optLong("positionMs", 0L).coerceAtLeast(0L),
                        o.optLong("createdAt", 0L),
                    )
                )
            }
        }
    }

    fun addBookmark(bookmark: MobileBookmark) = synchronized(mutationLock) {
        val next = bookmarks().filterNot {
            it.series.id == bookmark.series.id &&
                it.episodeId == bookmark.episodeId &&
                abs(it.positionMs - bookmark.positionMs) < 5000L
        }.toMutableList()
        next.add(0, bookmark)
        saveBookmarks(next.take(MAX_BOOKMARKS))
    }

    fun removeBookmarkAsync(bookmark: MobileBookmark) {
        historyWorker.execute { removeBookmark(bookmark) }
    }

    fun removeBookmark(bookmark: MobileBookmark) = synchronized(mutationLock) {
        saveBookmarks(bookmarks().filterNot { it.createdAt == bookmark.createdAt && it.episodeId == bookmark.episodeId })
    }

    private fun saveBookmarks(list: List<MobileBookmark>) {
        val arr = JSONArray()
        list.forEach { b ->
            arr.put(
                JSONObject()
                    .put("series", b.series.toJson())
                    .put("episodeIndex", b.episodeIndex)
                    .put("episodeId", b.episodeId)
                    .put("positionMs", b.positionMs)
                    .put("createdAt", b.createdAt)
            )
        }
        prefs.edit().putString("bookmarks", arr.toString()).apply()
    }

    fun hiddenSeries(): List<Series> {
        pendingHidden?.takeIf { it.first === prefs }?.let { return it.second }
        val raw = prefs.getString("hidden_series", null)
        hiddenCache?.takeIf { it.first == raw }?.let { return it.second }
        return parseSeries(raw).also { hiddenCache = raw to it }
    }

    // 首屏加载前预读两个集合，滚动绑定只查已解析的列表。
    fun warmLists() {
        historyWorker.execute {
            casLevel
            hiddenSeries()
            localFavorites()
        }
    }

    fun hiddenIds() = hiddenSeries().mapTo(hashSetOf()) { it.id }

    fun isHidden(seriesId: String): Boolean = hiddenSeries().any { it.id == seriesId }

    fun hideSeries(series: Series) = synchronized(mutationLock) {
        val list = hiddenSeries().filterNot { it.id == series.id }.toMutableList()
        list.add(0, series)
        saveHidden(list.take(200))
    }

    fun unhideSeries(seriesId: String) = synchronized(mutationLock) {
        val list = hiddenSeries().filterNot { it.id == seriesId }
        saveHidden(list)
    }

    // 先发布不可变快照，保证跨页面立即可见。连续操作只持久化最新快照。
    private fun saveHidden(list: List<Series>) {
        val snapshot = prefs to list
        pendingHidden = snapshot
        historyWorker.execute {
            if (pendingHidden !== snapshot) return@execute
            val raw = JSONArray(list.map { it.toJson() }).toString()
            prefs.edit().putString("hidden_series", raw).apply()
            hiddenCache = raw to list
            synchronized(mutationLock) {
                if (pendingHidden === snapshot) pendingHidden = null
            }
        }
    }

    fun detectNewlyOnlineReservations(onlineIds: Set<String>, owner: String = ""): Set<String> {
        val pending = prefs.getStringSet("pending_reservations:$owner", emptySet()).orEmpty()
        val seen = prefs.getStringSet("seen_online_reservations:$owner", emptySet()).orEmpty()
        return (pending intersect onlineIds) - seen
    }

    fun forgetReservation(owner: String, id: String) {
        val key = "pending_reservations:$owner"
        prefs.edit().putStringSet(key, prefs.getStringSet(key, emptySet()).orEmpty() - id).apply()
    }

    fun trackPendingReservations(pendingIds: Set<String>, owner: String = "") {
        prefs.edit().putStringSet("pending_reservations:$owner", pendingIds.toSet()).apply()
    }

    // 保留尚未翻到的预约和未读提醒，只有明确查看后才消费。
    fun updateReservations(owner: String, pending: Set<String>, online: Set<String>): Set<String> {
        val previous = prefs.getStringSet("pending_reservations:$owner", emptySet()).orEmpty()
        val alerts = detectNewlyOnlineReservations(online, owner)
        trackPendingReservations(previous + (pending - online), owner)
        return alerts
    }

    fun markOnlineReservationsSeen(onlineIds: Set<String>, owner: String = "") {
        val key = "seen_online_reservations:$owner"
        val pendingKey = "pending_reservations:$owner"
        prefs.edit().putStringSet(key, prefs.getStringSet(key, emptySet()).orEmpty() + onlineIds)
            .putStringSet(pendingKey, prefs.getStringSet(pendingKey, emptySet()).orEmpty() - onlineIds).apply()
    }
}

/** Android Keystore AES-GCM 加密账户存储，不泄露 Cookie 或凭证明文。 */
internal class MobileAccountStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("mobile_cloud_account_secure", Context.MODE_PRIVATE)
    private val alias = "hongguotv.mobile.account.v1"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
        }.generateKey()
    }

    fun read(): AccountCredentials? = runCatching {
        val raw = prefs.getString("session", null) ?: return null
        val bytes = Base64.decode(raw, Base64.NO_WRAP)
        require(bytes.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        val plain = cipher.doFinal(bytes.copyOfRange(12, bytes.size))
        AccountCredentials.fromJson(String(plain, Charsets.UTF_8))
    }.getOrNull()

    fun encrypt(credentials: AccountCredentials): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val encoded = iv + cipher.doFinal(credentials.toJson().toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(encoded, Base64.NO_WRAP)
    }

    fun save(encoded: String) {
        prefs.edit().putString("session", encoded).apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }
}
