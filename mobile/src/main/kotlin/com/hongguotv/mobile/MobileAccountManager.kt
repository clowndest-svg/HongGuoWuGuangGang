// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import com.hongguotv.core.ReservationPage
import android.os.Handler
import android.os.Looper
import com.hongguotv.core.AccountCredentials
import com.hongguotv.core.CloudAccountClient
import com.hongguotv.core.CloudFavorite
import com.hongguotv.core.CloudProfile
import com.hongguotv.core.CloudProgress
import com.hongguotv.core.CloudReservation
import com.hongguotv.core.PhoneLogin
import com.hongguotv.core.RelatedWork
import com.hongguotv.core.Series
import com.hongguotv.core.WebLogin
import java.util.concurrent.Executors
import okhttp3.OkHttpClient

internal data class MobileReservationState(
    val rows: List<CloudReservation> = emptyList(),
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val hasMore: Boolean = false,
    val message: String = "尚未读取预约记录",
)

/**
 * 手机与平板端账号及云端追剧管理器：支持手机短信验证码与二维码/App 授权登录，
 * 管理云端历史、收藏与分页预约，并自动检测预约新季上线通知。
 */
internal class MobileAccountManager(
    context: android.content.Context,
    private val http: OkHttpClient,
    private val prefsStore: MobilePrefsStore,
) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hg-mobile-account").apply { isDaemon = true }
    }
    private val store = MobileAccountStore(context)
    // 取消账号请求时不得影响共享连接池中的播放、图片或 Feed。
    private val dispatcher = okhttp3.Dispatcher()
    private val phoneDispatcher = okhttp3.Dispatcher()
    private val client = CloudAccountClient(http.newBuilder().dispatcher(dispatcher)
        .cookieJar(okhttp3.CookieJar.NO_COOKIES).build())
    // 官方 App Passport 短信登录需启用默认重定向，避免被 Web 无重定向策略干扰。
    private val phoneHttp = http.newBuilder().dispatcher(phoneDispatcher)
        .followRedirects(true)
        .followSslRedirects(true)
        .cookieJar(okhttp3.CookieJar.NO_COOKIES)
        .build()
    val phoneRetryGate = PhoneLogin.RetryGate { android.os.SystemClock.elapsedRealtime() }

    @Volatile var credentials: AccountCredentials? = null
        private set
    @Volatile var profile: CloudProfile? = null
        private set
    @Volatile var favorites: List<CloudFavorite> = emptyList()
        private set
    @Volatile var history: List<CloudProgress> = emptyList()
        private set
    @Volatile var reservationState: MobileReservationState = MobileReservationState()
        private set
    @Volatile var newlyOnlineIds: Set<String> = emptySet()
        private set

    var onChanged: (() -> Unit)? = null

    val signedIn: Boolean get() = credentials != null

    // 所有账号快照只在主线程提交。网络返回及已排队操作均须匹配原会话。
    @Volatile private var epoch = 0L
    private var loginAttempt = 0L
    private var online = ReservationStream()
    private var pending = ReservationStream()
    private val pendingReserveIds = mutableSetOf<String>()
    private val acceptedReservations = LinkedHashMap<String, CloudReservation>()
    private val recentUnreservedUntil = mutableMapOf<String, Long>()
    private val uploads = Executors.newSingleThreadExecutor { Thread(it, "hg-mobile-progress").apply { isDaemon = true } }
    private val latest = object : LinkedHashMap<String, CloudProgress>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CloudProgress>?) = size > 120
    }

    internal data class ReservationStream(
        val rows: List<CloudReservation> = emptyList(),
        val offset: Int = 0,
        val more: Boolean = true,
    ) {
        fun accept(page: ReservationPage, append: Boolean) = ReservationStream(
            ((if (append) rows else emptyList()) + page.rows).distinctBy { it.series.id },
            (if (append) offset else 0) + page.rows.size,
            page.hasMore && page.rows.isNotEmpty(),
        )
    }

    fun init() {
        val token = epoch
        worker.execute {
            val saved = store.read() ?: return@execute
            main.post {
                if (token == epoch) {
                    credentials = saved
                    refreshCloud(silent = true)
                }
            }
        }
    }

    fun newLogin() = WebLogin(http)

    fun newPhoneLogin() = PhoneLogin(phoneHttp, phoneRetryGate)

    fun cancelPhoneLogin() = phoneDispatcher.cancelAll()

    fun applyCredentials(next: AccountCredentials, valid: () -> Boolean = { true }, callback: (Result<CloudProfile>) -> Unit) {
        val attempt = ++loginAttempt
        worker.execute {
            val result = runCatching {
                val reg = if (next.deviceId.isBlank() || next.installId.isBlank()) client.registerDevice() else null
                val creds = if (reg == null) next else next.copy(deviceId = reg.deviceId, installId = reg.installId)
                Triple(creds, client.profile(creds), store.encrypt(creds))
            }
            main.post {
                if (attempt != loginAttempt || !valid()) return@post
                result.onSuccess { (creds, p, encrypted) ->
                    reset()
                    store.save(encrypted)
                    credentials = creds
                    profile = p
                    refreshCloud(silent = true)
                }
                callback(result.map { it.second })
            }
        }
    }

    private fun reset() {
        epoch++
        dispatcher.cancelAll()
        loginAttempt++
        credentials = null
        profile = null
        favorites = emptyList()
        history = emptyList()
        online = ReservationStream()
        pending = ReservationStream()
        pendingReserveIds.clear()
        acceptedReservations.clear()
        recentUnreservedUntil.clear()
        reservationState = MobileReservationState()
        newlyOnlineIds = emptySet()
        latest.clear()
    }

    fun signOut() {
        reset()
        store.clear()
        onChanged?.invoke()
    }

    fun refreshCloud(silent: Boolean = false, onDone: ((String?) -> Unit)? = null) =
        sync(false, silent, onDone)

    fun loadMoreReservations(onDone: ((String?) -> Unit)? = null) = sync(true, false, onDone)

    private fun sync(append: Boolean, silent: Boolean, done: ((String?) -> Unit)?) {
        val creds = credentials ?: run {
            done?.invoke("请先登录红果账号")
            return
        }
        if (reservationState.loading || (append && !reservationState.hasMore)) {
            done?.invoke(if (reservationState.loading) "正在同步，请稍候" else "已加载全部预约")
            return
        }
        val token = epoch
        val oldOnline = online
        val oldPending = pending
        reservationState = reservationState.copy(loading = true, message = if (silent) reservationState.message else "同步中…")
        onChanged?.invoke()
        worker.execute {
            var failures = 0
            var calls = 0
            fun <T> fetch(action: () -> T): T? {
                if (token != epoch) return null
                calls++
                return runCatching(action).onFailure { failures++ }.getOrNull()
            }
            val p = if (append) null else fetch { client.profile(creds) }
            val fav = if (append) null else fetch { client.favorites(creds) }
            val hist = if (append) null else fetch { client.history(creds) }
            fun page(old: ReservationStream, live: Boolean): ReservationStream {
                if (append && !old.more) return old
                val page = fetch { client.reservationsPage(creds, live, if (append) old.offset else 0, 30) }
                return if (page == null) old else old.accept(page, append)
            }
            val nextOnline = page(oldOnline, true)
            val nextPending = page(oldPending, false)
            main.post {
                if (token != epoch || credentials !== creds) return@post
                if (p != null) profile = p
                if (fav != null) favorites = fav
                if (hist != null) history = hist
                online = nextOnline
                pending = nextPending
                val merged = mergeReservations(online.rows, pending.rows)
                profile?.id?.takeIf { it.isNotBlank() }?.let { owner ->
                    newlyOnlineIds = newlyOnlineIds + prefsStore.updateReservations(owner,
                        pending.rows.map { it.series.id }.toSet(), online.rows.map { it.series.id }.toSet())
                }
                val error = syncError(calls, failures)
                reservationState = MobileReservationState(merged, false,
                    reservationState.loaded || nextOnline !== oldOnline || nextPending !== oldPending,
                    online.more || pending.more,
                    error ?: if (merged.isEmpty()) "暂无预约记录" else "已加载 ${merged.size} 部预约作品")
                onChanged?.invoke()
                done?.invoke(error)
            }
        }
    }

    internal fun syncError(calls: Int, failures: Int): String? = when {
        failures == 0 -> null
        failures == calls -> "同步失败，已保留原记录"
        else -> "部分同步失败，已保留未更新的记录"
    }

    private fun normalizeReservationKey(id: String) = id.removePrefix("reservation:").trim()

    private fun pruneRecentUnreserved(nowMs: Long = System.currentTimeMillis()) {
        recentUnreservedUntil.entries.removeAll { it.value <= nowMs }
    }

    private fun isRecentlyUnreserved(row: CloudReservation, nowMs: Long = System.currentTimeMillis()): Boolean {
        val seriesKey = normalizeReservationKey(row.series.id)
        val itemKey = normalizeReservationKey(row.itemId)
        val sExp = recentUnreservedUntil[seriesKey]
        val iExp = if (itemKey.isNotEmpty()) recentUnreservedUntil[itemKey] else null
        return (sExp != null && sExp > nowMs) || (iExp != null && iExp > nowMs)
    }

    private fun mergeReservations(onlineRows: List<CloudReservation>, pendingRows: List<CloudReservation>): List<CloudReservation> {
        val nowMs = System.currentTimeMillis()
        pruneRecentUnreserved(nowMs)
        val serverOnline = onlineRows.filterNot { isRecentlyUnreserved(it, nowMs) }
        val serverPending = pendingRows.filterNot { isRecentlyUnreserved(it, nowMs) }
        val serverCombined = (serverOnline + serverPending)
        // 若云端已真实返回新预约条目，则清理本地乐观占位；若已彻底消失，则清理取消保护期。
        val returnedKeys = serverCombined.flatMap { row ->
            listOf(normalizeReservationKey(row.series.id), normalizeReservationKey(row.itemId)).filter { it.isNotEmpty() }
        }.toSet()
        acceptedReservations.keys.removeAll { it in returnedKeys }
        recentUnreservedUntil.keys.removeAll { it !in returnedKeys }
        val optimistic = acceptedReservations.values.filterNot { row ->
            isRecentlyUnreserved(row, nowMs) || serverCombined.any { CloudAccountClient.reservationMatches(it, row.series.id) }
        }
        return (serverOnline + optimistic + serverPending).distinctBy { normalizeReservationKey(it.series.id) }
    }

    fun isReserved(seriesId: String): Boolean {
        if (!signedIn) return false
        val key = normalizeReservationKey(seriesId)
        if (key.isEmpty()) return false
        if (key in acceptedReservations) return true
        return reservationState.rows.any { CloudAccountClient.reservationMatches(it, key) }
    }

    fun isReserving(seriesId: String): Boolean = normalizeReservationKey(seriesId) in pendingReserveIds

    fun reservationLabel(work: RelatedWork): String = when {
        !signedIn -> "登录后预约"
        isReserved(work.series.id) -> "已预约"
        isReserving(work.series.id) -> "预约中…"
        else -> "预约"
    }

    private fun <T> submit(action: (AccountCredentials) -> T, callback: (Result<T>) -> Unit) {
        val creds = credentials ?: return callback(Result.failure(IllegalStateException("请先登录红果账号")))
        val token = epoch
        worker.execute {
            if (token != epoch) return@execute
            val result = runCatching { action(creds) }
            main.post { if (token == epoch && credentials === creds) callback(result) }
        }
    }

    fun isCloudFavorite(seriesId: String) = favorites.any { it.series.id == seriesId }

    fun toggleFavorite(series: Series, onResult: (Boolean, String) -> Unit) {
        if (!signedIn) {
            val token = epoch
            worker.execute {
                if (token != epoch) return@execute
                val added = prefsStore.toggleLocalFavorite(series)
                main.post {
                    if (epoch == token) {
                        onChanged?.invoke()
                        onResult(added, if (added) "已加入本地追剧" else "已取消本地追剧")
                    }
                }
            }
            return
        }
        val add = !isCloudFavorite(series.id)
        submit({ creds ->
            client.setFavorite(creds, series.id, add)
            // 云端收藏存在最终一致性延迟，最多回读两次确认生效。
            var latestRows = runCatching { client.favorites(creds) }.getOrNull()
            if (latestRows == null || latestRows.any { it.series.id == series.id } != add) {
                Thread.sleep(750)
                latestRows = runCatching { client.favorites(creds) }.getOrNull() ?: latestRows
            }
            latestRows
        }) { result ->
            result.onSuccess { rows ->
                if (rows != null) {
                    val confirmed = rows.any { it.series.id == series.id } == add
                    favorites = if (confirmed) rows else if (add) {
                        (listOf(CloudFavorite(series, System.currentTimeMillis())) + rows).distinctBy { it.series.id }
                    } else {
                        rows.filterNot { it.series.id == series.id }
                    }
                } else {
                    favorites = if (add) {
                        (listOf(CloudFavorite(series, System.currentTimeMillis())) + favorites).distinctBy { it.series.id }
                    } else {
                        favorites.filterNot { it.series.id == series.id }
                    }
                }
                onChanged?.invoke()
                onResult(add, if (add) "已加入云端追剧" else "已移出云端追剧")
            }.onFailure { onResult(!add, "操作失败，请重试") }
        }
    }

    fun reserveWork(work: RelatedWork, onResult: (Result<String>) -> Unit) {
        val key = normalizeReservationKey(work.series.id)
        if (!signedIn) {
            onResult(Result.failure(IllegalStateException("请先登录红果账号")))
            return
        }
        if (isReserved(key)) {
            onResult(Result.success("《${work.series.title}》已预约，上线后自动提醒"))
            return
        }
        if (key in pendingReserveIds) {
            onResult(Result.success("正在预约《${work.series.title}》，请稍候"))
            return
        }
        pendingReserveIds += key
        onChanged?.invoke()
        submit({ creds ->
            client.reserve(creds, work)
            var page: ReservationPage? = null
            for (attempt in 0..1) {
                if (attempt > 0) Thread.sleep(750)
                page = runCatching { client.reservationsPage(creds, online = false, offset = 0, limit = 30) }.getOrNull() ?: page
                if (page != null && page.rows.any { CloudAccountClient.reservationMatches(it, key) }) break
            }
            page
        }) { result ->
            pendingReserveIds -= key
            result.onSuccess { page ->
                recentUnreservedUntil.remove(key)
                if (page != null) pending = ReservationStream().accept(page, false)
                val confirmed = page?.rows.orEmpty().any { CloudAccountClient.reservationMatches(it, key) }
                if (!confirmed) {
                    acceptedReservations[key] = CloudReservation(
                        series = work.series.copy(badge = "待上线"),
                        online = false,
                        publishAt = 0L,
                        publishText = "待上线 · 已预约",
                        itemId = key,
                        itemType = 3,
                    )
                } else {
                    acceptedReservations.remove(key)
                }
                val merged = mergeReservations(online.rows, pending.rows)
                reservationState = MobileReservationState(
                    rows = merged,
                    loading = false,
                    loaded = true,
                    hasMore = online.more || pending.more,
                    message = if (merged.isEmpty()) "暂无预约记录" else "已加载 ${merged.size} 部预约作品",
                )
            }
            onChanged?.invoke()
            onResult(result.map { "已成功预约《${work.series.title}》上线提醒" })
        }
    }

    fun unreserveSeries(series: Series, onResult: (Result<String>) -> Unit) {
        val cleanSeries = normalizeReservationKey(series.id)
        val existing = (online.rows + pending.rows + reservationState.rows)
            .firstOrNull { CloudAccountClient.reservationMatches(it, series.id) }
        val itemId = existing?.itemId?.takeIf { it.matches(Regex("[0-9]{1,19}")) }.orEmpty()
        val itemType = existing?.itemType?.takeIf { it > 0 } ?: 3
        val primaryId = itemId.ifEmpty { series.id }
        val alternateId = if (itemId.isNotEmpty() && itemId != cleanSeries) cleanSeries else ""
        submit({ creds ->
            client.unreserve(creds, primaryId, itemType)
            fun fetchBoth() =
                runCatching { client.reservationsPage(creds, online = true, offset = 0, limit = 30) }.getOrNull() to
                    runCatching { client.reservationsPage(creds, online = false, offset = 0, limit = 30) }.getOrNull()
            fun stillPresent(pages: Pair<ReservationPage?, ReservationPage?>): Boolean {
                val all = pages.first?.rows.orEmpty() + pages.second?.rows.orEmpty()
                return all.any { row ->
                    CloudAccountClient.reservationMatches(row, series.id) ||
                        (itemId.isNotEmpty() && CloudAccountClient.reservationMatches(row, itemId))
                }
            }
            var pages = fetchBoth()
            if (stillPresent(pages)) {
                if (alternateId.isNotEmpty()) runCatching { client.unreserve(creds, alternateId, 3) }
                Thread.sleep(750)
                pages = fetchBoth()
            }
            pages
        }) { result ->
            result.onSuccess { (nextOnlinePage, nextPendingPage) ->
                val expireAt = System.currentTimeMillis() + 15_000L
                if (cleanSeries.isNotEmpty()) recentUnreservedUntil[cleanSeries] = expireAt
                if (itemId.isNotEmpty()) recentUnreservedUntil[itemId] = expireAt
                acceptedReservations.remove(cleanSeries)
                if (itemId.isNotEmpty()) acceptedReservations.remove(itemId)
                if (nextOnlinePage != null) online = ReservationStream().accept(nextOnlinePage, false)
                else online = online.copy(rows = online.rows.filterNot { CloudAccountClient.reservationMatches(it, series.id) })
                if (nextPendingPage != null) pending = ReservationStream().accept(nextPendingPage, false)
                else pending = pending.copy(rows = pending.rows.filterNot { CloudAccountClient.reservationMatches(it, series.id) })
                newlyOnlineIds = newlyOnlineIds - series.id - cleanSeries
                profile?.id?.let { prefsStore.forgetReservation(it, series.id) }
                val merged = mergeReservations(online.rows, pending.rows)
                reservationState = MobileReservationState(
                    rows = merged,
                    loading = false,
                    loaded = true,
                    hasMore = online.more || pending.more,
                    message = if (merged.isEmpty()) "暂无预约记录" else "已加载 ${merged.size} 部预约作品",
                )
                onChanged?.invoke()
            }
            onResult(result.map { "已取消预约《${series.title}》" })
        }
    }

    fun markNewlyOnlineSeen() {
        val owner = profile?.id ?: return
        if (newlyOnlineIds.isEmpty()) return
        prefsStore.markOnlineReservationsSeen(newlyOnlineIds, owner)
        newlyOnlineIds = emptySet()
        main.post { onChanged?.invoke() }
    }

    fun uploadProgress(series: Series, episodeId: String, episodeIndex: Int, positionMs: Long, durationMs: Long, episodeCount: Int) {
        val creds = credentials ?: return
        val token = epoch
        val item = CloudProgress(series, episodeId, episodeIndex, positionMs, durationMs, System.currentTimeMillis(), episodeCount)
        if (latest[series.id]?.let { it.episodeId == episodeId && it.position == positionMs } == true) return
        latest[series.id] = item
        uploads.execute {
            if (token != epoch) return@execute
            runCatching { client.upload(creds, item, episodeCount) }.onFailure {
                main.post { if (latest[series.id] === item) latest.remove(series.id) }
            }
        }
    }

    fun shutdown() {
        reset()
        onChanged = null
        main.removeCallbacksAndMessages(null)
        dispatcher.executorService.shutdownNow()
        phoneDispatcher.executorService.shutdownNow()
        uploads.shutdownNow()
        worker.shutdownNow()
    }
}
