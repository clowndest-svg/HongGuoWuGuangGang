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
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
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
    private val themePrefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(THEME_PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        const val THEME_PREFS_NAME = "hongguo_mobile_theme"
        private const val KEY_DARK_THEME = "bili_dark_theme"
        val qualityOptions = listOf(1080, 720, 480)
        val skipOptions = listOf(0, 5, 10, 15, 20)
        private val mutationLock = Any()
        private val casLock = Any()
        @Volatile private var pendingHidden: Pair<SharedPreferences, List<Series>>? = null
        private const val MAX_BOOKMARKS = 100
        private const val MAX_HISTORY = 120
        internal const val MAX_SERIES_OVERRIDES = 200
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

    var darkTheme: Boolean
        get() {
            if (themePrefs.contains(KEY_DARK_THEME)) {
                return themePrefs.getBoolean(KEY_DARK_THEME, false)
            }
            // 仅首次未写入轻量主题文件时回退读取旧配置并迁移，避免冷启动阻塞在全量 JSON 偏好上。
            val legacy = prefs.getBoolean(KEY_DARK_THEME, false)
            themePrefs.edit().putBoolean(KEY_DARK_THEME, legacy).apply()
            return legacy
        }
        set(value) {
            themePrefs.edit().putBoolean(KEY_DARK_THEME, value).apply()
        }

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

    @Volatile private var overridesCache: Pair<String?, Map<String, MobileSeriesOverride>>? = null
    private val overrideAccessLock = Any()
    private val overrideAccessOrder = LinkedHashMap<String, Unit>(32, 0.75f, true)

    fun seriesOverride(seriesId: String): MobileSeriesOverride? {
        if (seriesId.isBlank()) return null
        val value = readOverridesMap()[seriesId] ?: return null
        synchronized(overrideAccessLock) {
            overrideAccessOrder[seriesId] = Unit
        }
        return value
    }

    fun saveSeriesOverride(seriesId: String, value: MobileSeriesOverride?): Unit = synchronized(mutationLock) {
        if (seriesId.isBlank()) return@synchronized
        val map = LinkedHashMap(readOverridesMap())
        val touchedKeys = synchronized(overrideAccessLock) { overrideAccessOrder.keys.toList() }
        for (key in touchedKeys) {
            val existing = map.remove(key)
            if (existing != null) map[key] = existing
        }
        val normalized = value?.let {
            MobileSeriesOverride(
                skipIntroSeconds = it.skipIntroSeconds?.takeIf { sec -> sec in skipOptions },
                skipOutroSeconds = it.skipOutroSeconds?.takeIf { sec -> sec in skipOptions },
                speed = it.speed?.let(PlaybackSpeed::normalize),
                frameMode = it.frameMode,
            )
        }?.takeIf {
            it.skipIntroSeconds != null || it.skipOutroSeconds != null || it.speed != null || it.frameMode != null
        }
        if (normalized == null) {
            map.remove(seriesId)
            synchronized(overrideAccessLock) { overrideAccessOrder.remove(seriesId) }
        } else {
            map.remove(seriesId)
            map[seriesId] = normalized
            synchronized(overrideAccessLock) { overrideAccessOrder[seriesId] = Unit }
        }
        while (map.size > MAX_SERIES_OVERRIDES) {
            val eldest = map.entries.iterator()
            if (!eldest.hasNext()) break
            val evictedKey = eldest.next().key
            eldest.remove()
            synchronized(overrideAccessLock) { overrideAccessOrder.remove(evictedKey) }
        }
        val root = JSONObject()
        var seq = 1L
        for ((id, item) in map) {
            val row = JSONObject()
            item.skipIntroSeconds?.let { row.put("intro", it) }
            item.skipOutroSeconds?.let { row.put("outro", it) }
            item.speed?.let { row.put("speed", it.toDouble()) }
            item.frameMode?.let { row.put("frameMode", it.name) }
            row.put("seq", seq++)
            root.put(id, row)
        }
        val snapshot = java.util.Collections.unmodifiableMap(LinkedHashMap(map))
        val raw = root.toString()
        synchronized(this) {
            prefs.edit().putString("series_overrides", raw).apply()
            overridesCache = raw to snapshot
        }
    }

    internal fun seriesOverrideCount(): Int = readOverridesMap().size

    private fun readOverridesMap(): Map<String, MobileSeriesOverride> {
        val raw = prefs.getString("series_overrides", null)
        overridesCache?.takeIf { it.first == raw }?.let { return it.second }
        synchronized(this) {
            overridesCache?.takeIf { it.first == raw }?.let { return it.second }
        }
        val parsed = java.util.Collections.unmodifiableMap(parseOverrides(raw))
        synchronized(this) {
            if (prefs.getString("series_overrides", null) == raw) overridesCache = raw to parsed
        }
        return parsed
    }

    private fun parseOverrides(raw: String?): LinkedHashMap<String, MobileSeriesOverride> {
        if (raw.isNullOrBlank()) return LinkedHashMap()
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return LinkedHashMap()
        val entries = mutableListOf<Triple<String, Long, MobileSeriesOverride>>()
        var fallbackOrder = 0L
        val keys = root.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            if (id.isBlank()) continue
            val o = root.optJSONObject(id) ?: continue
            val intro = if (o.has("intro")) o.optInt("intro").takeIf { it in skipOptions } else null
            val outro = if (o.has("outro")) o.optInt("outro").takeIf { it in skipOptions } else null
            val speed = if (o.has("speed")) PlaybackSpeed.normalize(o.optDouble("speed", 1.0).toFloat()) else null
            val frameMode = VideoFrameMode.fromStoredOrNull(o.optString("frameMode").takeIf { it.isNotBlank() })
            val parsed = MobileSeriesOverride(intro, outro, speed, frameMode).takeIf {
                it.skipIntroSeconds != null || it.skipOutroSeconds != null || it.speed != null || it.frameMode != null
            } ?: continue
            val seq = if (o.has("seq")) o.optLong("seq", ++fallbackOrder) else ++fallbackOrder
            entries += Triple(id, seq, parsed)
        }
        entries.sortBy { it.second }
        val keep = if (entries.size > MAX_SERIES_OVERRIDES) {
            entries.subList(entries.size - MAX_SERIES_OVERRIDES, entries.size)
        } else {
            entries
        }
        val result = LinkedHashMap<String, MobileSeriesOverride>(keep.size * 2)
        for ((id, _, item) in keep) {
            result[id] = item
        }
        return result
    }

    @Volatile private var favoriteCache: Pair<String?, List<Series>>? = null
    @Volatile private var hiddenCache: Pair<String?, List<Series>>? = null
    @Volatile private var bookmarksCache: Pair<String?, List<MobileBookmark>>? = null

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
        val raw = prefs.getString("bookmarks", null)
        bookmarksCache?.takeIf { it.first == raw }?.let { return it.second }
        synchronized(this) {
            bookmarksCache?.takeIf { it.first == raw }?.let { return it.second }
        }
        val snapshot = java.util.Collections.unmodifiableList(parseBookmarks(raw))
        synchronized(this) {
            if (prefs.getString("bookmarks", null) == raw) bookmarksCache = raw to snapshot
        }
        return snapshot
    }

    private fun parseBookmarks(raw: String?): List<MobileBookmark> {
        if (raw.isNullOrBlank()) return emptyList()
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
        val snapshot = java.util.Collections.unmodifiableList(list.toList())
        val arr = JSONArray()
        snapshot.forEach { b ->
            arr.put(
                JSONObject()
                    .put("series", b.series.toJson())
                    .put("episodeIndex", b.episodeIndex)
                    .put("episodeId", b.episodeId)
                    .put("positionMs", b.positionMs)
                    .put("createdAt", b.createdAt)
            )
        }
        val raw = arr.toString()
        synchronized(this) {
            prefs.edit().putString("bookmarks", raw).apply()
            bookmarksCache = raw to snapshot
        }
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

    fun detectNewlyOnlineReservations(onlineIds: Set<String>, owner: String = ""): Set<String> =
        synchronized(mutationLock) {
            val pending = prefs.getStringSet("pending_reservations:$owner", emptySet()).orEmpty()
            val seen = prefs.getStringSet("seen_online_reservations:$owner", emptySet()).orEmpty()
            (pending intersect onlineIds) - seen
        }

    fun forgetReservation(owner: String, id: String) = synchronized(mutationLock) {
        val key = "pending_reservations:$owner"
        val next = prefs.getStringSet(key, emptySet()).orEmpty().toHashSet()
        next.remove(id)
        prefs.edit().putStringSet(key, next).apply()
    }

    fun trackPendingReservations(pendingIds: Set<String>, owner: String = "") = synchronized(mutationLock) {
        prefs.edit().putStringSet("pending_reservations:$owner", pendingIds.toHashSet()).apply()
    }

    // 保留尚未翻到的预约和未读提醒，只有明确查看后才消费。
    fun updateReservations(owner: String, pending: Set<String>, online: Set<String>): Set<String> =
        synchronized(mutationLock) {
            val previous = prefs.getStringSet("pending_reservations:$owner", emptySet()).orEmpty()
            val alerts = detectNewlyOnlineReservations(online, owner)
            trackPendingReservations(previous + (pending - online), owner)
            alerts
        }

    fun markOnlineReservationsSeen(onlineIds: Set<String>, owner: String = "") = synchronized(mutationLock) {
        val key = "seen_online_reservations:$owner"
        val pendingKey = "pending_reservations:$owner"
        val nextSeen = prefs.getStringSet(key, emptySet()).orEmpty().toHashSet().apply { addAll(onlineIds) }
        val nextPending = prefs.getStringSet(pendingKey, emptySet()).orEmpty().toHashSet().apply { removeAll(onlineIds) }
        prefs.edit()
            .putStringSet(key, nextSeen)
            .putStringSet(pendingKey, nextPending)
            .apply()
    }
}

/** Android Keystore AES-GCM 加密账户存储，不泄露 Cookie 或凭证明文。 */
internal class MobileAccountStore internal constructor(
    context: Context,
    private val keyProvider: KeyProvider = AndroidKeyStoreKeyProvider("hongguotv.mobile.account.v1"),
) {
    internal interface KeyProvider {
        fun getOrCreateKey(): SecretKey
        fun resetKey(): SecretKey
    }

    private class AndroidKeyStoreKeyProvider(private val alias: String) : KeyProvider {
        private fun loadStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

        private fun generateKey(): SecretKey =
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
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

        override fun getOrCreateKey(): SecretKey {
            val store = loadStore()
            (store.getKey(alias, null) as? SecretKey)?.let { return it }
            return generateKey()
        }

        override fun resetKey(): SecretKey {
            runCatching {
                val store = loadStore()
                if (store.containsAlias(alias)) store.deleteEntry(alias)
            }
            return generateKey()
        }
    }

    private val prefs = context.applicationContext.getSharedPreferences("mobile_cloud_account_secure", Context.MODE_PRIVATE)

    fun read(): AccountCredentials? = runCatching {
        val raw = prefs.getString("session", null) ?: return null
        val bytes = Base64.decode(raw, Base64.NO_WRAP)
        require(bytes.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keyProvider.getOrCreateKey(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        val plain = cipher.doFinal(bytes.copyOfRange(12, bytes.size))
        AccountCredentials.fromJson(String(plain, Charsets.UTF_8))
    }.getOrNull()

    private fun encryptWithKey(credentials: AccountCredentials, secretKey: SecretKey): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        val encoded = iv + cipher.doFinal(credentials.toJson().toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(encoded, Base64.NO_WRAP)
    }

    fun encrypt(credentials: AccountCredentials): String {
        return try {
            encryptWithKey(credentials, keyProvider.getOrCreateKey())
        } catch (err: Exception) {
            if (err !is GeneralSecurityException && err !is ProviderException) throw err
            // Keystore 别名失效或损坏时执行一次性删除重建并重试，避免用户被永久锁死在登录外。
            encryptWithKey(credentials, keyProvider.resetKey())
        }
    }

    fun save(encoded: String) {
        prefs.edit().putString("session", encoded).apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }
}
