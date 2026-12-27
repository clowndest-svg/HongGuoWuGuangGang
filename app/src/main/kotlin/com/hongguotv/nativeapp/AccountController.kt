// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// 账户界面与状态协调：连接登录、云端记录及页面刷新回调。

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.text.InputType
import android.util.Base64
import android.text.Editable
import android.text.TextWatcher
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import com.hongguotv.core.*
import java.security.KeyStore
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

internal interface AccountKeyBackend {
    fun loadOrCreateAesKey(alias: String): SecretKey

    fun loadOrCreateLegacyKey(
        rsaAlias: String,
        wrappedKey: String?,
        saveWrappedKey: (String) -> Unit,
    ): SecretKey

    fun deleteAliases(vararg aliases: String)
}

private class AndroidKeyStoreBackend(private val appContext: Context) : AccountKeyBackend {
    // Android 5 使用 Keystore RSA 包装随机 AES 密钥；磁盘不保存明文密钥。
    @Suppress("DEPRECATION")
    override fun loadOrCreateLegacyKey(
        rsaAlias: String,
        wrappedKey: String?,
        saveWrappedKey: (String) -> Unit,
    ): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(rsaAlias)) {
            check(wrappedKey == null) { "账号加密密钥已丢失，请重新登录" }
            val start = java.util.Calendar.getInstance()
            val end = java.util.Calendar.getInstance().apply { add(java.util.Calendar.YEAR, 30) }
            java.security.KeyPairGenerator.getInstance("RSA", "AndroidKeyStore").apply {
                initialize(
                    android.security.KeyPairGeneratorSpec.Builder(appContext)
                        .setAlias(rsaAlias)
                        .setSubject(javax.security.auth.x500.X500Principal("CN=HongguoTV"))
                        .setSerialNumber(java.math.BigInteger.ONE)
                        .setStartDate(start.time)
                        .setEndDate(end.time)
                        .build()
                )
            }.generateKeyPair()
        }
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        if (wrappedKey != null) {
            val privateKey = store.getKey(rsaAlias, null)
                ?: throw IllegalStateException("账号加密私钥已损坏")
            cipher.init(Cipher.DECRYPT_MODE, privateKey)
            return javax.crypto.spec.SecretKeySpec(
                cipher.doFinal(Base64.decode(wrappedKey, Base64.NO_WRAP)),
                "AES",
            )
        }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val publicKey = store.getCertificate(rsaAlias)?.publicKey
            ?: throw IllegalStateException("账号加密证书已损坏")
        cipher.init(Cipher.ENCRYPT_MODE, publicKey)
        saveWrappedKey(Base64.encodeToString(cipher.doFinal(key.encoded), Base64.NO_WRAP))
        return key
    }

    override fun loadOrCreateAesKey(alias: String): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let {
            return it
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply {
                init(
                    KeyGenParameterSpec.Builder(
                            alias,
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                        )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build()
                )
            }
            .generateKey()
    }

    override fun deleteAliases(vararg aliases: String) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        for (name in aliases) {
            runCatching {
                if (store.containsAlias(name)) store.deleteEntry(name)
            }
        }
    }
}

/** Credentials stay in an Android Keystore encrypted partition, outside library exports. */
internal open class AccountStore(
    context: Context,
    private val sdkInt: Int = android.os.Build.VERSION.SDK_INT,
    private val backend: AccountKeyBackend =
        AndroidKeyStoreBackend(context.applicationContext ?: context),
) {
    private val appContext = context.applicationContext ?: context
    private val prefs = appContext.getSharedPreferences("cloud_account_secure", Context.MODE_PRIVATE)
    private val alias = "hongguotv.cloud.account.v1"

    private fun usesLegacyKey() = sdkInt < 23 || prefs.contains("wrapped_key")

    private fun key(): SecretKey {
        if (usesLegacyKey()) {
            return backend.loadOrCreateLegacyKey(
                rsaAlias = "$alias.rsa",
                wrappedKey = prefs.getString("wrapped_key", null),
            ) { encoded ->
                check(prefs.edit().putString("wrapped_key", encoded).commit()) {
                    "保存账号密钥失败"
                }
            }
        }
        return backend.loadOrCreateAesKey(alias)
    }

    private fun isRecoverableKeyFailure(error: Throwable): Boolean =
        error is java.security.GeneralSecurityException ||
            error is java.security.ProviderException ||
            error is IllegalStateException ||
            error is IllegalArgumentException

    private fun resetCorruptedKeyMaterial() {
        runCatching { backend.deleteAliases(alias, "$alias.rsa") }
        if (!prefs.edit().clear().commit()) {
            android.util.Log.w("HongguoTV", "AccountStore failed to clear corrupted preferences")
        }
    }

    private fun encryptSession(credentials: AccountCredentials): ByteArray =
        AccountCipher.encrypt(
            credentials.toJson().toByteArray(Charsets.UTF_8),
            key(),
            usesLegacyKey(),
        )

    fun read(): AccountCredentials? {
        val raw = prefs.getString("session", null) ?: return null
        val plain = AccountCipher.decrypt(Base64.decode(raw, Base64.NO_WRAP), key(), usesLegacyKey())
        return AccountCredentials.fromJson(String(plain, Charsets.UTF_8))
    }

    fun save(credentials: AccountCredentials) {
        if (sdkInt >= 23 && prefs.contains("wrapped_key")) {
            check(prefs.edit().remove("wrapped_key").commit()) { "清除旧密钥标记失败" }
            runCatching { backend.deleteAliases("$alias.rsa") }
        }
        val raw =
            try {
                encryptSession(credentials)
            } catch (error: Throwable) {
                if (!isRecoverableKeyFailure(error)) throw error
                android.util.Log.w(
                    "HongguoTV",
                    "AccountStore key failure (${error.javaClass.simpleName}), resetting keystore and retrying once",
                )
                resetCorruptedKeyMaterial()
                encryptSession(credentials)
            }
        check(prefs.edit().putString("session", Base64.encodeToString(raw, Base64.NO_WRAP)).commit()) {
            "保存登录态失败"
        }
    }

    open fun clear() {
        check(prefs.edit().clear().commit()) { "清除登录态失败" }
    }
}

internal data class FavoriteState(
    val rows: List<CloudFavorite> = emptyList(),
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val message: String = "尚未读取账户收藏",
)

internal data class ReservationState(
    val rows: List<CloudReservation> = emptyList(),
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val message: String = "尚未读取预约记录",
    val hasMore: Boolean = false,
)

/**
 * Cloud history is kept separate from guest records; only explicit playback creates local history.
 */
class AccountController(private val activity: Activity, private val play: (CloudProgress) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val http =
        okhttp3.OkHttpClient.Builder()
            .dns(com.hongguotv.core.ResilientDns.shared)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    private val client = CloudAccountClient(http)
    @Volatile private var closed = false
    // passport 短信登录允许同协议重定向，但禁止 HTTPS 降级为明文 HTTP。
    private val phoneHttp =
        okhttp3.OkHttpClient.Builder()
            .dns(com.hongguotv.core.ResilientDns.shared)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                if (closed) throw java.io.InterruptedIOException("登录已取消")
                chain.proceed(chain.request())
            }
            .build()
    private val store = AccountStore(activity)
    private val phoneRetryGate = PhoneLogin.RetryGate { android.os.SystemClock.elapsedRealtime() }
    @Volatile private var generation = 0
    private var reservationEpoch = 0
    private var accountRestored = false
    private var accountRestoreFailed = false
    private var credentials: AccountCredentials? = null
    private var profile: CloudProfile? = null
    private var history = emptyList<CloudProgress>()
    private var historyLoaded = false
    private val acceptedReservations = mutableSetOf<String>()
    private val pendingReservations = mutableSetOf<String>()
    internal var reservationGuard =
        ReservationSuppressionGuard(clockMs = { android.os.SystemClock.elapsedRealtime() })
    private var favorites = FavoriteState()
    private val unconfirmedFavorites = mutableMapOf<String, Boolean>()
    private var reservations = emptyMap<Boolean, ReservationState>()
    internal var status = "未登录"
        private set
    private var busy = false
    private var lastUpload = 0L
    private var lastEpisode = ""
    private var pending: Pair<CloudProgress, Int>? = null
    private var lastProgress: Pair<CloudProgress, Int>? = null
    private var draining = false
    private var dialog: AlertDialog? = null
    var onHistoryChanged: (() -> Unit)? = null
    var onReservationsUpdated: ((pendingIds: Set<String>, onlineIds: Set<String>) -> Unit)? = null

    internal fun recommendationCredentials() = credentials?.takeIf { profile != null }

    internal val recommendationLoading
        get() = !accountRestored || (credentials != null && profile == null && busy)

    // 未确认身份时不能让临时 guest 清空已保存的账号推荐游标。
    internal fun recommendationStartupCache(): FeedStartupCache? =
        if (accountRestored && !accountRestoreFailed && (credentials == null || profile != null))
            FeedStartupCache(activity) else null

    internal val recommendationIdentity
        get() = "$generation:${profile?.id.orEmpty()}:$recommendationLoading:${accountRestored && !accountRestoreFailed}"

    val signedIn
        get() = credentials != null

    val accountLabel
        get() = profile?.nickname ?: if (signedIn) "红果账号" else "未登录"

    val historyStatus
        get() = status

    val historyLoading
        get() = busy

    val historyReady
        get() = signedIn && historyLoaded

    val historyScope
        get() = generation

    fun historyRows(): List<CloudProgress> = if (signedIn) history.toList() else emptyList()

    fun refreshHistory() {
        refresh(false)
    }

    internal fun reservationState(online: Boolean): ReservationState =
        if (signedIn) reservations[online] ?: ReservationState()
        else ReservationState(message = "未登录")

    fun reservationLabel(work: RelatedWork): String {
        val key = normalizeReservationKey(work.series.id)
        return when {
            !signedIn -> "登录后预约"
            reservationState(false).rows.any { CloudAccountClient.reservationMatches(it, key) } ||
                reservationState(true).rows.any { CloudAccountClient.reservationMatches(it, key) } -> "已预约"
            key in pendingReservations -> "预约中…"
            key in acceptedReservations -> "已提交"
            else -> "预约"
        }
    }

    fun reserve(work: RelatedWork, done: (String) -> Unit) {
        val account = credentials ?: run { show(); done("请先登录"); return }
        if (busy || closed) { done("正在处理，请稍候"); return }
        if (reservationLabel(work) == "已预约") { done("已预约"); return }
        val key = normalizeReservationKey(work.series.id)
        val submitted = key in acceptedReservations
        val token = generation
        val epoch = ++reservationEpoch
        pendingReservations += key
        reservationGuard.clear(key, work.series.id)
        task(
            {
                if (!submitted) client.reserve(account, work)
                // Verify automatically, with one bounded retry for eventual consistency.
                var page: ReservationPage? = null
                for (attempt in 0..1) {
                    if (closed || token != generation) break
                    if (attempt > 0) Thread.sleep(750)
                    if (closed || token != generation) break
                    page = runCatching { client.reservationsPage(account, false, offset = 0, limit = 20) }.getOrNull() ?: page
                    if (page?.rows.orEmpty().any { CloudAccountClient.reservationMatches(it, key) }) break
                }
                page
            },
            { page ->
                pendingReservations -= key
                acceptedReservations += key
                if (page != null && epoch == reservationEpoch) {
                    val prev = reservationState(false)
                    val filteredPage = reservationGuard.filterRows(page.rows)
                    val merged =
                        if (prev.rows.size > 20) {
                            val freshIds = filteredPage.map { normalizeReservationKey(it.series.id) }.toSet()
                            filteredPage +
                                reservationGuard.filterRows(prev.rows).filterNot {
                                    normalizeReservationKey(it.series.id) in freshIds
                                }
                        } else {
                            filteredPage
                        }
                    val preservedHasMore = if (prev.rows.size > 20) prev.hasMore else page.hasMore
                    reservations = reservations + (false to ReservationState(
                        rows = merged,
                        loading = false,
                        loaded = true,
                        hasMore = preservedHasMore,
                        message = "已读取 ${merged.size} 部预约记录",
                    ))
                }
                val confirmed = reservationLabel(work) == "已预约"
                if (confirmed) acceptedReservations -= key
                notifyReservationsSnapshot()
                changed()
                done(if (confirmed) "已预约" else "预约已提交")
            },
            {
                reservations = reservations.mapValues { (_, state) -> state.copy(loading = false) }
                pendingReservations -= key
                changed()
                done("预约未完成，请重试")
            },
        )
        changed()
    }

    internal fun favoriteState(): FavoriteState =
        if (signedIn) favorites else FavoriteState(message = "未登录")

    fun accountFavorite(id: String) = signedIn && favorites.rows.any { it.series.id == id }

    fun favoriteNeedsRefresh(id: String) = id in unconfirmedFavorites

    fun favoriteTarget(id: String) = unconfirmedFavorites[id] ?: !accountFavorite(id)

    fun favoriteActionLabel(id: String): String =
        when {
            !signedIn -> "登录后加入账户收藏"
            favorites.loading -> "账户收藏处理中…"
            favoriteNeedsRefresh(id) -> if (favoriteTarget(id)) "收藏待同步" else "取消待同步"
            accountFavorite(id) -> "取消账户收藏"
            else -> "加入账户收藏"
        }

    fun changeFavorite(series: Series, add: Boolean, done: (String) -> Unit) {
        val account = credentials ?: run { show(); done("请先登录"); return }
        if (closed || favorites.loading) { done("正在处理，请稍候"); return }
        val pending = unconfirmedFavorites[series.id]
        if (pending != null && pending != add) { done("上次操作正在同步"); return }
        val token = generation
        favorites = favorites.copy(loading = true, message = "正在更新收藏…")
        changed()
        worker.execute {
            var attempted = false
            var acknowledged = false
            val result = runCatching {
                check(!closed && token == generation)
                var rows = client.favorites(account)
                if (rows.any { it.series.id == series.id } != add) {
                    if (pending == null) {
                        check(!closed && token == generation)
                        attempted = true
                        // A lost response may still have applied the write: only retry reads.
                        acknowledged = runCatching { client.setFavorite(account, series.id, add) }.isSuccess
                    }
                    for (attempt in 0..1) {
                        check(!closed && token == generation)
                        if (attempt > 0) Thread.sleep(750)
                        check(!closed && token == generation)
                        rows = runCatching { client.favorites(account) }.getOrNull() ?: rows
                        if (rows.any { it.series.id == series.id } == add) break
                    }
                }
                rows
            }
            main.post {
                if (closed || token != generation) return@post
                val message = result.fold(
                    { rows ->
                        val confirmed = rows.any { it.series.id == series.id } == add
                        if (confirmed) unconfirmedFavorites.remove(series.id)
                        else unconfirmedFavorites[series.id] = add
                        val text = if (confirmed) if (add) "已收藏" else "已取消收藏"
                            else if (acknowledged) if (add) "收藏已提交" else "取消已提交"
                            else "收藏暂未同步"
                        favorites = FavoriteState(rows, loaded = true, message = text)
                        text
                    },
                    {
                        if (attempted) unconfirmedFavorites[series.id] = add
                        val text = if (attempted || pending != null) "收藏暂未同步" else "收藏未完成，请重试"
                        favorites = favorites.copy(loading = false, message = text)
                        text
                    },
                )
                changed()
                done(message)
            }
        }
    }

    fun refreshFavorites() {
        val account = credentials ?: return
        if (closed || favorites.loading) return
        val token = generation
        favorites = favorites.copy(loading = true, message = "正在读取账户收藏…")
        changed()
        worker.execute {
            if (closed || token != generation) return@execute
            val result = runCatching { client.favorites(account) }
            main.post {
                if (closed || token != generation) return@post
                favorites =
                    result.fold(
                        {
                            val present = it.map { row -> row.series.id }.toSet()
                            unconfirmedFavorites.entries.removeAll { entry -> (entry.key in present) == entry.value }
                            FavoriteState(it, loaded = true, message = "已读取 ${it.size} 部账户收藏")
                        },
                        { favorites.copy(loading = false, message = "读取失败：${safeError(it)}") },
                    )
                changed()
            }
        }
    }

    fun hasMoreReservations(online: Boolean): Boolean =
        signedIn && reservationState(online).hasMore

    fun unreserve(seriesId: String, done: (String) -> Unit) {
        val account = credentials ?: run { show(); done("请先登录"); return }
        if (busy || closed) { done("正在处理，请稍候"); return }
        val cleanId = normalizeReservationKey(seriesId)
        val existing = (reservationState(false).rows + reservationState(true).rows)
            .firstOrNull { CloudAccountClient.reservationMatches(it, seriesId) }
        val itemId = existing?.itemId?.let(::normalizeReservationKey)
            ?.takeIf { it.matches(Regex("[0-9]{1,19}")) }.orEmpty()
        val itemType = existing?.itemType?.takeIf { it > 0 } ?: 3
        val primaryId = itemId.ifEmpty { cleanId.ifEmpty { seriesId } }
        val alternateId = if (itemId.isNotEmpty() && itemId != cleanId) cleanId else null
        val token = generation
        val epoch = ++reservationEpoch
        task(
            {
                client.unreserveWithReadback(
                    credentials = account,
                    seriesId = primaryId,
                    alternateId = alternateId,
                    itemType = itemType,
                    limit = 20,
                    readbackDelayMs = 750L,
                    onSleep = { ms -> if (!closed && token == generation) Thread.sleep(ms) },
                )
            },
            { result ->
                if (closed || token != generation) return@task
                if (epoch != reservationEpoch) return@task
                acceptedReservations -= cleanId
                acceptedReservations -= seriesId
                if (itemId.isNotEmpty()) acceptedReservations -= itemId
                if (itemId.isNotEmpty()) reservationGuard.markUnreserved(cleanId, seriesId, itemId)
                else reservationGuard.markUnreserved(cleanId, seriesId)

                fun matchesTarget(row: CloudReservation): Boolean =
                    CloudAccountClient.reservationMatches(row, seriesId) ||
                        (itemId.isNotEmpty() && CloudAccountClient.reservationMatches(row, itemId))

                fun mergeGroup(prev: ReservationState, page: ReservationPage?): ReservationState {
                    val baseRows =
                        when {
                            page == null -> prev.rows
                            prev.rows.size > 20 -> {
                                val freshIds = page.rows.map { normalizeReservationKey(it.series.id) }.toSet()
                                page.rows + prev.rows.filterNot {
                                    normalizeReservationKey(it.series.id) in freshIds
                                }
                            }
                            else -> page.rows
                        }
                    val filtered = reservationGuard.filterRows(baseRows).filterNot(::matchesTarget)
                    val preservedHasMore =
                        if (page != null && prev.rows.size <= 20) page.hasMore else prev.hasMore
                    return ReservationState(
                        rows = filtered,
                        loading = false,
                        loaded = prev.loaded || page != null,
                        hasMore = preservedHasMore,
                        message = "已读取 ${filtered.size} 部预约记录",
                    )
                }

                val updatedPending = mergeGroup(reservationState(false), result.pending)
                val updatedOnline = mergeGroup(reservationState(true), result.online)
                reservations = reservations + (false to updatedPending) + (true to updatedOnline)
                notifyReservationsSnapshot()
                changed()
                done(if (result.confirmed) "已取消预约" else "取消预约已提交，正在同步")
            },
            {
                reservations = reservations.mapValues { (_, state) -> state.copy(loading = false) }
                changed()
                done("取消预约失败，请重试")
            },
        )
    }

    fun loadMoreReservations(online: Boolean) {
        val account = credentials ?: return
        val current = reservationState(online)
        if (closed || current.loading || !current.hasMore) return
        val token = generation
        val epoch = reservationEpoch
        val offset = current.rows.size
        reservations = reservations + (online to current.copy(loading = true, message = "正在加载更多预约…"))
        changed()
        worker.execute {
            if (closed || token != generation) return@execute
            val result = runCatching { client.reservationsPage(account, online, offset = offset, limit = 20) }
            main.post {
                if (closed || token != generation || epoch != reservationEpoch) return@post
                val before = reservationState(online)
                reservations = reservations + (online to result.fold(
                    { page ->
                        val filteredIncoming = reservationGuard.filterRows(page.rows)
                        val merged = (before.rows + filteredIncoming).distinctBy {
                            normalizeReservationKey(it.series.id)
                        }
                        ReservationState(
                            merged,
                            loaded = true,
                            hasMore = page.hasMore,
                            message = "已读取 ${merged.size} 部预约记录",
                        )
                    },
                    { before.copy(loading = false, message = "加载更多失败：${safeError(it)}") },
                ))
                notifyReservationsSnapshot()
                changed()
            }
        }
    }

    private fun notifyReservationsSnapshot() {
        val onlineState = reservations[true]
        val pendingState = reservations[false]
        if (onlineState?.loaded == true || pendingState?.loaded == true) {
            onReservationsUpdated?.invoke(
                pendingState?.rows?.map { normalizeReservationKey(it.series.id) }?.toSet().orEmpty(),
                onlineState?.rows?.map { normalizeReservationKey(it.series.id) }?.toSet().orEmpty(),
            )
        }
    }

    fun refreshReservations() {
        val account = credentials ?: return
        if (closed || reservations.values.any { it.loading }) return
        val token = generation
        val epoch = ++reservationEpoch
        reservations =
            listOf(true, false).associateWith {
                reservationState(it).copy(loading = true, message = "正在读取预约记录…")
            }
        changed()
        // Independent results: failure in one category must not masquerade as an empty list.
        worker.execute {
            if (closed || token != generation) return@execute
            val onlineResult = runCatching { client.reservationsPage(account, true, offset = 0, limit = 20) }
            if (closed || token != generation) return@execute
            val pendingResult = runCatching { client.reservationsPage(account, false, offset = 0, limit = 20) }
            main.post {
                if (closed || token != generation || epoch != reservationEpoch) return@post
                val onlinePage = onlineResult.getOrNull()
                val pendingPage = pendingResult.getOrNull()
                val (filteredOnline, filteredPending) =
                    if (onlinePage != null && pendingPage != null) {
                        reservationGuard.filterAndReconcile(
                            onlinePage.rows,
                            pendingPage.rows,
                            confirmedFullSnapshot = !onlinePage.hasMore && !pendingPage.hasMore,
                        )
                    } else {
                        onlinePage?.let { reservationGuard.filterRows(it.rows) } to
                            pendingPage?.let { reservationGuard.filterRows(it.rows) }
                    }
                val beforeOnline = reservationState(true)
                val beforePending = reservationState(false)
                val nextOnline =
                    if (onlinePage != null && filteredOnline != null) {
                        ReservationState(
                            filteredOnline,
                            loaded = true,
                            hasMore = onlinePage.hasMore,
                            message = "已读取 ${filteredOnline.size} 部预约记录",
                        )
                    } else {
                        beforeOnline.copy(
                            loading = false,
                            message = "读取失败：${safeError(onlineResult.exceptionOrNull()!!)}",
                        )
                    }
                val nextPending =
                    if (pendingPage != null && filteredPending != null) {
                        ReservationState(
                            filteredPending,
                            loaded = true,
                            hasMore = pendingPage.hasMore,
                            message = "已读取 ${filteredPending.size} 部预约记录",
                        )
                    } else {
                        beforePending.copy(
                            loading = false,
                            message = "读取失败：${safeError(pendingResult.exceptionOrNull()!!)}",
                        )
                    }
                reservations = reservations + (true to nextOnline) + (false to nextPending)
                notifyReservationsSnapshot()
                changed()
            }
        }
    }

    private fun changed() {
        onHistoryChanged?.invoke()
    }

    internal fun dispatchPhoneKey(event: android.view.KeyEvent): Boolean {
        val modal = dialog?.takeIf { it.isShowing } ?: return false
        modal.dispatchKeyEvent(event)
        return true
    }

    val showing
        get() = dialog?.isShowing == true

    init {
        val token = generation
        worker.execute {
            val saved = runCatching { store.read() }
            main.post {
                if (closed || token != generation) return@post
                accountRestored = true
                accountRestoreFailed = saved.isFailure
                credentials = saved.getOrNull()
                status =
                    if (credentials != null) "登录态已恢复，打开账号页面刷新云端记录"
                    else if (saved.isFailure) "登录态无法读取，请重新登录" else "未登录"
                if (credentials != null) refresh(false) else changed()
            }
        }
    }

    private fun toast(value: String) {
        if (!closed) Toast.makeText(activity, value, Toast.LENGTH_LONG).show()
    }

    private fun safeError(error: Throwable) =
        when (error) {
            is java.net.SocketTimeoutException -> "账号接口连接超时，请稍后重试"
            is java.net.UnknownHostException -> "无法连接账号接口，请检查网络"
            else ->
                error.message.orEmpty().replace(Regex("https?://\\S+"), "[地址]").take(150).ifBlank {
                    "账号操作失败"
                }
        }

    fun progress(id: String): CloudProgress? =
        if (credentials != null) history.firstOrNull { it.series.id == id } else null

    private fun showDialog(builder: AlertDialog.Builder) {
        dialog?.dismiss()
        dialog = builder.create().also {
            it.show()
            TvVisual.styleAlertDialog(it)
        }
    }

    fun show() {
        if (closed) return
        if (busy) {
            toast("账号操作进行中，请稍候")
            return
        }
        val signed = credentials != null
        val choices =
            if (signed) arrayOf("云端继续观看（最近 50 部）", "刷新账号和云端记录", "退出红果账号")
            else arrayOf("使用红果 App 扫码登录", "手机号 + 验证码登录")
        showDialog(
            AlertDialog.Builder(activity)
                .setTitle(profile?.let { "红果账号 · ${it.nickname}" } ?: "红果账号")
                .setItems(choices) { _, index ->
                    if (!signed) {
                        if (index == 0) qrLogin() else phone()
                    } else
                        when (index) {
                            0 -> showHistory()
                            1 -> refresh(true)
                            2 -> logout()
                        }
                }
                .setNeutralButton("同步状态") { _, _ ->
                    showDialog(
                        AlertDialog.Builder(activity)
                            .setTitle("账号同步状态")
                            .setMessage(
                                "$status\n\n登录后，电视播放的进度会自动上传。手机记录可从「云端继续观看」打开。平台接口可能变化，首次使用请对照手机核对集数和时间。\n本机历史与云端记录分别保留；退出登录会停止上传。"
                            )
                            .setPositiveButton("关闭", null)
                    )
                }
                .setNegativeButton("关闭", null)
        )
    }

    private fun input(
        title: String,
        numeric: Boolean,
        error: String? = null,
        submit: (String) -> Unit,
    ) {
        val density = activity.resources.displayMetrics.density
        val px = { value: Int -> (value * density).toInt() }
        val field = TvVisual.input(
            activity,
            if (numeric) "输入数字" else "输入手机号",
            if (numeric) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_PHONE,
        )
        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(22), px(10), px(22), px(4))
            addView(field)
        }
        val builder =
            AlertDialog.Builder(activity)
                .setTitle(title)
                .setView(wrap)
                .setNegativeButton("取消", null)
                .setPositiveButton("确认", null)
        if (error != null) builder.setMessage(error)
        showDialog(builder)
        dialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val value = field.text.toString().trim()
            if (value.isBlank()) return@setOnClickListener
            dialog?.dismiss()
            submit(value)
        }
    }

    /**
     * 手机号与验证码放在同一个对话框里：号码输入、「获取验证码」（发送后按钮倒数读秒）、
     * 验证码输入与登录按钮，统一采用红果暗色圆角表单规范。
     */
    private fun phone() {
        val context = activity
        val density = context.resources.displayMetrics.density
        fun px(value: Int) = (value * density).toInt()

        var country = "86"
        val countryButton = TvVisual.button(context, "+86 ▾", primaryAction = false)
        val mobile = TvVisual.input(
            context,
            "手机号（大陆 11 位，境外不填前导 0）",
            InputType.TYPE_CLASS_PHONE,
        )
        val mobileRow =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = px(12) }
                addView(
                    countryButton,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = px(10) },
                )
                addView(
                    mobile,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
            }
        val code = TvVisual.input(context, "4~8 位短信验证码", InputType.TYPE_CLASS_NUMBER)
        val send = TvVisual.button(context, "获取验证码", primaryAction = false)
        val hint =
            TextView(context).apply {
                text = "先点击「获取验证码」，再输入短信里的数字"
                textSize = 13.5f
                setTextColor(TvStyle.muted)
                background = TvStyle.shape(context, TvStyle.background, TvStyle.outline, radius = 10, borderWidthDp = 1)
                setPadding(px(12), px(9), px(12), px(9))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = px(12) }
            }
        val row =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(
                    code,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = px(10)
                    },
                )
                addView(
                    send,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
        val column =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(24), px(14), px(24), px(4))
                addView(mobileRow)
                addView(row)
                addView(hint)
            }

        lateinit var phoneDialog: AlertDialog
        var login: PhoneLogin? = null
        var requestInFlight = false
        var resendAt = 0L
        var countdown: Runnable? = null
        fun stopCountdown() {
            countdown?.let(main::removeCallbacks)
            countdown = null
        }
        fun startCountdown(seconds: Int) {
            stopCountdown()
            resendAt = maxOf(resendAt, android.os.SystemClock.elapsedRealtime() + seconds.toLong() * 1000)
            fun secondsLeft() =
                ((resendAt - android.os.SystemClock.elapsedRealtime() + 999) / 1000).coerceAtLeast(0)
            val tick =
                object : Runnable {
                    override fun run() {
                        if (!phoneDialog.isShowing) return
                        val left = secondsLeft()
                        val limited = phoneRetryGate.remainingSeconds() > 0
                        send.isEnabled = left <= 0 && !limited && !requestInFlight
                        phoneDialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled =
                            !limited && !requestInFlight
                        send.text = if (left > 0) "${left}s 后重发" else "获取验证码"
                        if (left > 0) {
                            main.postDelayed(this, 1000)
                        }
                    }
                }
            countdown = tick
            send.isEnabled = false
            send.text = "${secondsLeft()}s 后重发"
            main.postDelayed(tick, 1000)
        }

        dialog?.dismiss()
        dialog =
            AlertDialog.Builder(context)
                .setTitle("手机号 + 验证码登录")
                .setView(column)
                .setPositiveButton("登录", null)
                .setNegativeButton("取消", null)
                .setOnDismissListener {
                    stopCountdown()
                    if (requestInFlight) {
                        requestInFlight = false
                        phoneHttp.dispatcher.cancelAll()
                    }
                }
                .create()
                .also {
                    phoneDialog = it
                    it.show()
                    TvVisual.styleAlertDialog(it)
                }

        phoneDialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            if (requestInFlight) return@setOnClickListener
            if (busy || closed) {
                hint.text = "账号操作进行中，请稍候"
                return@setOnClickListener
            }
            val current = login
            val value = code.text.toString().trim()
            if (current == null) {
                hint.text = "请先点「获取验证码」"
                return@setOnClickListener
            }
            if (!value.matches(Regex("[0-9]{4,8}"))) {
                hint.text = "请输入 4—8 位验证码"
                return@setOnClickListener
            }
            phoneDialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
            requestInFlight = true
            send.isEnabled = false
            hint.text = "正在登录…"
            task(
                { validatePhoneAccount(current.verify(value)).also { store.save(it.first) } },
                { (next, account) ->
                    requestInFlight = false
                    dialog?.dismiss()
                    acceptAccount(next, account)
                },
                { failure ->
                    if (!phoneDialog.isShowing || dialog !== phoneDialog) return@task
                    requestInFlight = false
                    startCountdown(0)
                    phoneDialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = true
                    hint.text = safeError(failure)
                    if (failure is PhoneLogin.Failure && failure.retrySeconds > 0) {
                        phoneDialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
                        startCountdown(failure.retrySeconds)
                    } else if (failure is PhoneLogin.Failure && !failure.canRetryCode)
                        phoneLoginFailure(failure)
                },
            )
        }

        countryButton.setOnClickListener {
            pickCountryCode(context, country) { picked ->
                country = picked
                countryButton.text = "+$picked ▾"
            }
        }

        send.setOnClickListener {
            if (requestInFlight) return@setOnClickListener
            if (busy || closed) {
                hint.text = "账号操作进行中，请稍候"
                return@setOnClickListener
            }
            val typed = mobile.text.toString().trim()
            val number =
                runCatching {
                        // 直接粘贴完整国际号码时按 +区号 解析，否则用下拉选中的区号拼接。
                        if (typed.startsWith("+")) PhoneLogin.parse(typed)
                        else PhoneLogin.format(country, typed)
                    }
                    .getOrElse {
                        hint.text = safeError(it)
                        return@setOnClickListener
                    }
            val fresh = PhoneLogin(phoneHttp, phoneRetryGate)
            login = null
            requestInFlight = true
            phoneDialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
            stopCountdown()
            send.isEnabled = false
            send.text = "发送中…"
            hint.text = "正在发送验证码…"
            task(
                { fresh.send(number) },
                { sent ->
                    if (!phoneDialog.isShowing || dialog !== phoneDialog) return@task
                    requestInFlight = false
                    phoneDialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = true
                    login = fresh
                    hint.text = "验证码已发送至 ${sent.maskedMobile}"
                    startCountdown(sent.retrySeconds)
                },
                { failure ->
                    if (!phoneDialog.isShowing || dialog !== phoneDialog) return@task
                    requestInFlight = false
                    send.isEnabled = true
                    send.text = "获取验证码"
                    hint.text = safeError(failure)
                    if (failure is PhoneLogin.Failure && failure.retrySeconds > 0)
                        startCountdown(failure.retrySeconds)
                },
            )
        }
        phoneRetryGate.remainingSeconds().takeIf { it > 0 }?.let {
            hint.text = "平台操作频率限制仍在冷却中，请稍后手动重试，或返回账号页改用扫码登录。"
            phoneDialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
            startCountdown(it)
        }
    }

    private data class CountryCode(val code: String, val name: String)

    /** 常用国家/地区区号；电视上先选再输号码，避免记格式。 */
    private val countryCodes =
        listOf(
            CountryCode("86", "中国大陆"),
            CountryCode("852", "中国香港"),
            CountryCode("853", "中国澳门"),
            CountryCode("886", "中国台湾"),
            CountryCode("65", "新加坡"),
            CountryCode("60", "马来西亚"),
            CountryCode("62", "印度尼西亚"),
            CountryCode("63", "菲律宾"),
            CountryCode("66", "泰国"),
            CountryCode("84", "越南"),
            CountryCode("855", "柬埔寨"),
            CountryCode("856", "老挝"),
            CountryCode("95", "缅甸"),
            CountryCode("81", "日本"),
            CountryCode("82", "韩国"),
            CountryCode("850", "朝鲜"),
            CountryCode("91", "印度"),
            CountryCode("92", "巴基斯坦"),
            CountryCode("880", "孟加拉国"),
            CountryCode("94", "斯里兰卡"),
            CountryCode("977", "尼泊尔"),
            CountryCode("1", "美国 / 加拿大"),
            CountryCode("52", "墨西哥"),
            CountryCode("55", "巴西"),
            CountryCode("54", "阿根廷"),
            CountryCode("56", "智利"),
            CountryCode("57", "哥伦比亚"),
            CountryCode("51", "秘鲁"),
            CountryCode("44", "英国"),
            CountryCode("33", "法国"),
            CountryCode("49", "德国"),
            CountryCode("39", "意大利"),
            CountryCode("34", "西班牙"),
            CountryCode("31", "荷兰"),
            CountryCode("32", "比利时"),
            CountryCode("41", "瑞士"),
            CountryCode("43", "奥地利"),
            CountryCode("46", "瑞典"),
            CountryCode("47", "挪威"),
            CountryCode("45", "丹麦"),
            CountryCode("358", "芬兰"),
            CountryCode("48", "波兰"),
            CountryCode("420", "捷克"),
            CountryCode("36", "匈牙利"),
            CountryCode("30", "希腊"),
            CountryCode("351", "葡萄牙"),
            CountryCode("353", "爱尔兰"),
            CountryCode("7", "俄罗斯 / 哈萨克斯坦"),
            CountryCode("380", "乌克兰"),
            CountryCode("90", "土耳其"),
            CountryCode("972", "以色列"),
            CountryCode("971", "阿联酋"),
            CountryCode("966", "沙特阿拉伯"),
            CountryCode("20", "埃及"),
            CountryCode("27", "南非"),
            CountryCode("234", "尼日利亚"),
            CountryCode("254", "肯尼亚"),
            CountryCode("61", "澳大利亚"),
            CountryCode("64", "新西兰"),
        )

    /** 区号选择器：支持按住遥控器在列表里翻页，也能在搜索框按名称或区号过滤。 */
    private fun pickCountryCode(
        context: Context,
        current: String,
        onPick: (String) -> Unit,
    ) {
        val density = context.resources.displayMetrics.density
        fun px(value: Int) = (value * density).toInt()
        val search = TvVisual.input(context, "输入国家/地区名称或区号筛选").apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = px(8) }
        }
        val list = ListView(context)
        fun label(rows: List<CountryCode>) = rows.map { "${it.name}  +${it.code}" }
        fun themedAdapter(rows: List<CountryCode>) =
            object : ArrayAdapter<String>(context, android.R.layout.simple_list_item_1, label(rows)) {
                override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View =
                    (super.getView(position, convertView, parent) as TextView).apply { setTextColor(TvStyle.text) }
            }
        var rows = countryCodes.sortedBy { if (it.code == current) "" else it.name }
        list.adapter = themedAdapter(rows)
        var picker: AlertDialog? = null
        search.addTextChangedListener(
            object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(editable: Editable?) {
                    val query = editable?.toString().orEmpty().trim()
                    rows =
                        countryCodes
                            .filter {
                                query.isEmpty() ||
                                    it.name.contains(query) ||
                                    it.code.startsWith(query.removePrefix("+"))
                            }
                            .sortedBy { if (it.code == current) "" else it.name }
                    list.adapter = themedAdapter(rows)
                }
            }
        )
        list.setOnItemClickListener { _, _, position, _ ->
            rows.getOrNull(position)?.let { onPick(it.code) }
            picker?.dismiss()
        }
        val column =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(20), px(8), px(20), 0)
                addView(search)
                addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(260)))
            }
        picker =
            AlertDialog.Builder(context)
                .setTitle("选择国家/地区区号（当前 +$current）")
                .setView(column)
                .setNegativeButton("取消", null)
                .create()
        picker.show()
        TvVisual.styleAlertDialog(picker)
    }

    /** 需要重新发码或改用扫码时才打断用户；可重试的错误留在面板里显示。 */
    private fun phoneLoginFailure(failure: PhoneLogin.Failure) {
        showDialog(
            AlertDialog.Builder(activity)
                .setTitle("登录未完成")
                .setMessage(safeError(failure))
                .setPositiveButton("返回账号页") { _, _ -> show() }
                .setNeutralButton("改用扫码") { _, _ -> qrLogin() }
        )
    }

    /**
     * App 通道在 passport 阶段已把这台设备写进会话，账号请求必须继续用同一 device_id/iid；
     * 再注册一次新设备会让签名与登录会话不匹配。
     */
    private fun validatePhoneAccount(
        credentials: AccountCredentials
    ): Pair<AccountCredentials, CloudProfile> = credentials to client.profile(credentials)

    private fun validateAccount(web: AccountCredentials): Pair<AccountCredentials, CloudProfile> {
        val device = client.registerDevice() ?: throw java.io.IOException("账号设备初始化失败")
        val next = web.copy(deviceId = device.deviceId, installId = device.installId)
        val account = client.profile(next)
        return next to account
    }

    private fun acceptAccount(next: AccountCredentials, account: CloudProfile, showResult: Boolean = true) {
        accountRestored = true
        accountRestoreFailed = false
        credentials = next
        profile = account
        history = emptyList()
        historyLoaded = false
        favorites = FavoriteState()
        unconfirmedFavorites.clear()
        reservations = emptyMap()
        acceptedReservations.clear()
        pendingReservations.clear()
        reservationGuard.clearAll()
        reservationEpoch++
        generation++
        status = "已登录，正在读取云端记录"
        lastUpload = 0
        lastEpisode = ""
        lastProgress = null
        pending = null
        draining = false
        changed()
        toast("已登录 ${account.nickname}")
        refresh(showResult)
    }

    /** Called on the main thread; credentials never travel back to the phone. */
    internal fun acceptConsoleLogin(web: AccountCredentials, expectedScope: Int) {
        check(expectedScope == historyScope && !busy && !closed) { "账户状态已变化，请重新登录" }
        status = "正在同步手机登录…"
        changed()
        task(
            { validateAccount(web).also { store.save(it.first) } },
            { acceptAccount(it.first, it.second, false) },
            { status = "账户同步失败，请重新登录"; changed() },
        )
    }

    private fun qrLogin() {
        val login = WebLogin(http)
        task(
            { login.qr() },
            { qr ->
                val bitmap =
                    android.graphics.BitmapFactory.decodeByteArray(qr.image, 0, qr.image.size)
                if (bitmap == null) {
                    toast("登录二维码无法显示，请重试")
                    return@task
                }
                val size = (280 * activity.resources.displayMetrics.density).toInt()
                val d = activity.resources.displayMetrics.density
                val image =
                    android.widget.ImageView(activity).apply {
                        setImageBitmap(bitmap)
                        adjustViewBounds = true
                        layoutParams =
                            android.widget.LinearLayout.LayoutParams(size, size)
                    }
                val qrFrame = android.widget.LinearLayout(activity).apply {
                    background = TvStyle.shape(activity, android.graphics.Color.WHITE, radius = 14)
                    setPadding((12 * d).toInt(), (12 * d).toInt(), (12 * d).toInt(), (12 * d).toInt())
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { gravity = android.view.Gravity.CENTER_HORIZONTAL }
                    addView(image)
                }
                val panel =
                    android.widget.LinearLayout(activity).apply {
                        orientation = android.widget.LinearLayout.VERTICAL
                        setPadding((24 * d).toInt(), (16 * d).toInt(), (24 * d).toInt(), (12 * d).toInt())
                        addView(qrFrame)
                        addView(
                            android.widget.TextView(activity).apply {
                                text = "用手机红果 App：我的 → 右上角菜单 → 扫一扫\n扫码后请在手机确认登录"
                                textSize = 16f
                                setTextColor(TvStyle.muted)
                                gravity = android.view.Gravity.CENTER
                                setPadding(0, (14 * d).toInt(), 0, 0)
                            }
                        )
                    }
                showDialog(
                    AlertDialog.Builder(activity)
                        .setTitle("红果官方扫码登录")
                        .setView(panel)
                        .setNegativeButton("取消", null)
                )
                val current = dialog ?: return@task
                val token = generation
                val deadline =
                    android.os.SystemClock.elapsedRealtime() + qr.expiresIn.coerceIn(1, 300) * 1000L
                var cancelled = false
                busy = true
                status = "等待手机确认扫码登录"
                current.setOnDismissListener {
                    cancelled = true
                    login.cancel()
                    if (token == generation) {
                        busy = false
                        status = "已取消扫码登录"
                    }
                }
                // Android dispatches OnDismiss through a Handler. Finish the QR operation now;
                // a delayed dismissal must not keep the save task busy or cancel its successor.
                fun closeQr() {
                    cancelled = true
                    current.setOnDismissListener(null)
                    login.cancel()
                    if (token == generation) busy = false
                    current.dismiss()
                }
                fun poll() {
                    if (cancelled || closed || token != generation) return
                    if (android.os.SystemClock.elapsedRealtime() >= deadline) {
                        closeQr()
                        status = "二维码已过期，请重新扫码"
                        showDialog(
                            AlertDialog.Builder(activity)
                                .setTitle("二维码已过期")
                                .setMessage("请刷新二维码，再用手机红果 App 扫码确认。")
                                .setPositiveButton("刷新二维码") { _, _ -> qrLogin() }
                                .setNegativeButton("取消", null)
                        )
                        return
                    }
                    worker.execute {
                        val result = runCatching {
                            if (login.poll()) validateAccount(login.credentials()) else null
                        }
                        main.post {
                            if (cancelled || closed || token != generation) return@post
                            result
                                .onSuccess { account ->
                                    if (account != null) {
                                        closeQr()
                                        status = "扫码已确认，正在保存登录状态"
                                        task(
                                            {
                                                store.save(account.first)
                                                account
                                            },
                                            { acceptAccount(it.first, it.second) },
                                            { failure ->
                                                showDialog(
                                                    AlertDialog.Builder(activity)
                                                        .setTitle("登录状态保存失败")
                                                        .setMessage(safeError(failure))
                                                        .setPositiveButton("重新扫码") { _, _ ->
                                                            qrLogin()
                                                        }
                                                        .setNegativeButton("返回账号页") { _, _ ->
                                                            show()
                                                        }
                                                )
                                            },
                                        )
                                    } else main.postDelayed({ poll() }, 2000)
                                }
                                .onFailure {
                                    closeQr()
                                    status = safeError(it)
                                    showDialog(
                                        AlertDialog.Builder(activity)
                                            .setTitle("扫码登录未完成")
                                            .setMessage(status)
                                            .setPositiveButton("重新扫码") { _, _ -> qrLogin() }
                                            .setNegativeButton("返回账号页") { _, _ -> show() }
                                    )
                                }
                        }
                    }
                }
                main.postDelayed({ poll() }, 1500)
            },
        )
    }

    private fun <T> task(
        action: () -> T,
        success: (T) -> Unit,
        failure: (Throwable) -> Unit = { toast(safeError(it)) },
    ) {
        if (busy || closed) return
        busy = true
        val token = generation
        worker.execute {
            if (closed || token != generation) return@execute
            val result = runCatching(action)
            main.post {
                if (closed || token != generation) return@post
                busy = false
                result.onSuccess(success).onFailure {
                    status = safeError(it)
                    failure(it)
                }
            }
        }
    }

    private fun refresh(showResult: Boolean, after: (() -> Unit)? = null, failed: (() -> Unit)? = null) {
        val account = credentials ?: return
        if (busy || closed) return
        status = "正在读取账号观看历史…"
        task(
            { client.profile(account) to client.history(account) },
            { (user, rows) ->
                profile = user
                historyLoaded = true
                history =
                    rows.distinctBy { it.series.id }.sortedByDescending { it.updatedAt }.take(50)
                status = "已读取 ${rows.size} 部云端观看记录"
                changed()
                if (reservations[false]?.loaded != true && !reservations.values.any { it.loading }) {
                    refreshReservations()
                }
                if (after != null) after()
                else if (showResult) { toast(status); show() }
            },
            {
                changed()
                if (failed != null) failed() else toast(safeError(it))
            },
        )
        changed()
    }

    private fun showHistory() {
        if (!historyLoaded) {
            if (busy || closed) {
                toast("账号操作进行中，请稍候")
                return
            }
            val expected = generation
            showDialog(AlertDialog.Builder(activity).setTitle("云端继续观看")
                .setMessage("正在读取观看记录…").setNegativeButton("取消", null))
            val loading = dialog
            refresh(false, after = {
                if (generation == expected && dialog === loading && loading?.isShowing == true) showHistory()
            }, failed = {
                if (generation == expected && dialog === loading && loading?.isShowing == true)
                    showDialog(AlertDialog.Builder(activity).setTitle("云端继续观看")
                        .setMessage("暂时无法读取观看记录")
                        .setPositiveButton("重试") { _, _ -> showHistory() }.setNegativeButton("关闭", null))
            })
            return
        }
        if (history.isEmpty()) { toast("暂无观看记录"); dialog?.dismiss(); return }
        val snapshot = history
        showDialog(
            AlertDialog.Builder(activity)
                .setTitle("云端继续观看")
                .setItems(
                    snapshot
                        .map {
                            "${it.series.title} · 第 ${it.episodeIndex+1} 集 · ${it.position/1000} 秒"
                        }
                        .toTypedArray()
                ) { _, index ->
                    play(snapshot[index])
                }
                .setNegativeButton("关闭", null)
        )
    }

    private fun logout() {
        val cleared = runCatching { store.clear() }
        if (cleared.isFailure) {
            status = "清除登录态失败，请重试退出"
            changed()
            toast(status)
            return
        }
        accountRestored = true
        accountRestoreFailed = false
        generation++
        reservationEpoch++
        busy = false
        credentials = null
        profile = null
        history = emptyList()
        historyLoaded = false
        favorites = FavoriteState()
        unconfirmedFavorites.clear()
        reservations = emptyMap()
        acceptedReservations.clear()
        pendingReservations.clear()
        reservationGuard.clearAll()
        pending = null
        lastProgress = null
        draining = false
        http.dispatcher.cancelAll()
        phoneHttp.dispatcher.cancelAll()
        status = "已退出账号，自动同步已停止"
        changed()
        toast(status)
    }

    fun upload(progress: CloudProgress, episodes: Int, force: Boolean) {
        val account = credentials?.takeIf { profile != null } ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && progress.episodeId == lastEpisode && now - lastUpload < 30000) return
        lastUpload = now
        lastEpisode = progress.episodeId
        history =
            (listOf(progress.copy(episodeCount = episodes)) +
                    history.filterNot { it.series.id == progress.series.id })
                .take(50)
        // Saving the final homepage checkpoint can run while its view is being removed.
        // Notify after that transition; a synchronous catalogue rebuild re-enters close().
        val token = generation
        main.post { if (!closed && token == generation) changed() }
        pending = progress to episodes
        lastProgress = pending
        if (draining) return
        draining = true
        drain(account, generation)
    }

    private fun drain(account: AccountCredentials, token: Int) {
        val next = pending
        if (closed || token != generation) return
        if (next == null) {
            draining = false
            return
        }
        pending = null
        worker.execute {
            val result = runCatching {
                if (!closed && token == generation) client.upload(account, next.first, next.second)
            }
            main.post {
                if (closed) return@post
                if (token == generation)
                    status =
                        if (result.isSuccess) "播放进度已上传（请在手机端核对续播）"
                        else "进度上传失败：${safeError(result.exceptionOrNull()!!)}"
                drain(account, token)
            }
        }
    }

    fun destroy() {
        if (closed) return
        val account = credentials
        val final = lastProgress
        onHistoryChanged = null
        closed = true
        generation++
        pending = null
        dialog?.dismiss()
        http.dispatcher.cancelAll()
        phoneHttp.dispatcher.cancelAll()
        worker.execute {
            phoneHttp.connectionPool.evictAll()
            phoneHttp.dispatcher.executorService.shutdown()
            if (account != null && final != null)
                runCatching { client.upload(account, final.first, final.second) }
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdown()
        }
        worker.shutdown()
    }
}
