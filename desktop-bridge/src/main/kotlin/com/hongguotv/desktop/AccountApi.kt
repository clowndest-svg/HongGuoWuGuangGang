// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import com.hongguotv.core.AccountCredentials
import com.hongguotv.core.CloudAccountClient
import com.hongguotv.core.CloudProfile
import com.hongguotv.core.CloudProgress
import com.hongguotv.core.CloudReservation
import com.hongguotv.core.PhoneLogin
import com.hongguotv.core.RelatedWork
import com.hongguotv.core.RequestScope
import com.hongguotv.core.WebLogin
import com.hongguotv.core.normalizeReservationKey
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

/**
 * 桌面端账号与云端数据管理器：凭证由 Windows 用户范围 DPAPI 保护，
 * 覆盖二维码登录、短信登录、收藏/历史/分页预约与进度同步。
 */
internal class AccountApi(
    directory: Path,
    http: OkHttpClient,
    private val local: LocalState,
) : Closeable {
    private class CallGroup {
        @Volatile var isCancelled: Boolean = false
            private set
        private val calls = mutableSetOf<Call>()

        fun track(call: Call) {
            val reject = synchronized(this) {
                if (isCancelled) true else {
                    calls += call
                    false
                }
            }
            if (reject) runCatching { call.cancel() }
        }

        fun untrack(call: Call) {
            synchronized(this) { calls -= call }
        }

        fun cancelAll() {
            val snapshot = synchronized(this) {
                isCancelled = true
                calls.toList().also { calls.clear() }
            }
            snapshot.forEach { runCatching { it.cancel() } }
        }
    }

    private val activeCallGroup = ThreadLocal<CallGroup>()

    private fun <T> withCallGroup(group: CallGroup, action: () -> T): T {
        val previous = activeCallGroup.get()
        activeCallGroup.set(group)
        return try {
            action()
        } finally {
            if (previous == null) activeCallGroup.remove() else activeCallGroup.set(previous)
        }
    }

    private val cloudPool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "hg-cloud-sync").apply { isDaemon = true }
    }
    private val accountFile = directory.resolve("account.json")
    // Core 的账号调用直接执行 OkHttp，请求期限与父级 RequestScope 取消信号需覆盖全生命周期（含正文读取）。
    private val accountHttp = http.newBuilder()
        .eventListenerFactory(object : EventListener.Factory {
            override fun create(target: Call): EventListener {
                val group = activeCallGroup.get() ?: return EventListener.NONE
                return object : EventListener() {
                    override fun callStart(call: Call) = group.track(call)
                    override fun callEnd(call: Call) = group.untrack(call)
                    override fun callFailed(call: Call, ioe: IOException) = group.untrack(call)
                    override fun canceled(call: Call) = group.untrack(call)
                }
            }
        })
        .addInterceptor { chain ->
            RequestScope.ensureActive()
            val call = chain.call()
            val limit = RequestScope.deadlineAtMost(System.nanoTime() + TimeUnit.SECONDS.toNanos(45))
            call.timeout().deadlineNanoTime(limit)
            withScopeCancelHook({ call.cancel() }) {
                chain.proceed(chain.request())
            }
        }
        .build()
    private val phoneDispatcher = okhttp3.Dispatcher()
    // 官方 App Passport 短信通道需启用默认重定向，避免被 WebLogin 的无重定向限制干扰。
    private val phoneHttp = accountHttp.newBuilder()
        .dispatcher(phoneDispatcher)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
    private val phoneRetryGate = PhoneLogin.RetryGate()
    private val client = CloudAccountClient(accountHttp)

    @Volatile private var currentCredentials: AccountCredentials? = loadSaved()
    @Volatile private var currentProfile: CloudProfile? = null
    private class Attempt(
        val webLogin: WebLogin?,
        val phoneLogin: PhoneLogin?,
        val qr: Boolean,
        private val onPhoneCancel: () -> Unit,
    ) {
        val id = newToken()
        var busy = true
        var expires = Long.MAX_VALUE
        fun cancel() {
            webLogin?.cancel()
            if (phoneLogin != null) onPhoneCancel()
        }
    }
    private var activeLogin: Attempt? = null
    private var smsAfter = 0L

    private fun loadSaved(): AccountCredentials? = runCatching {
        if (!Files.exists(accountFile)) return null
        val saved = recoverJson(accountFile)
        if (saved.has("protected")) AccountCredentials.fromJson(UserSecrets.reveal(saved.getString("protected")))
        else AccountCredentials.fromJson(saved.toString()).also {
            replaceFile(accountFile, protectedJson(it))
        }
    }.onFailure { System.err.println("账号凭据读取或迁移失败，已保留原件") }.getOrNull()

    private fun protectedJson(creds: AccountCredentials) =
        json("protected" to UserSecrets.protect(creds.toJson())).toString()

    fun credentials(): AccountCredentials? = currentCredentials

    private fun verifyOwner(creds: AccountCredentials?) {
        RequestScope.ensureActive()
        if (creds !== currentCredentials) throw HttpFailure(409, "账号已切换", "STALE_ACCOUNT")
    }

    fun status(): JSONObject {
        val creds = credentials()
        val fetched = if (creds != null && currentProfile == null)
            runCatching { client.profile(creds) }.getOrNull() else null
        return synchronized(this) {
            verifyOwner(creds)
            if (fetched != null) currentProfile = fetched
            loginStatus()
        }
    }

    private fun loginStatus() = json(
        "signedIn" to (currentCredentials != null),
        "profile" to currentProfile?.let { json("id" to it.id, "nickname" to it.nickname) },
    )

    @Synchronized
    private fun begin(qr: Boolean): Attempt {
        if (!qr) {
            val now = System.nanoTime()
            val localLeft = if (now < smsAfter) ((smsAfter - now + 999_999_999L) / 1_000_000_000L).toInt() else 0
            val waitSeconds = maxOf(localLeft, phoneRetryGate.remainingSeconds())
            if (waitSeconds > 0) {
                throw HttpFailure(429, "请 ${waitSeconds} 秒后重试发送验证码", "SMS_WAIT", retrySeconds = waitSeconds)
            }
        }
        if (!qr && activeLogin?.let { !it.qr && it.busy } == true)
            throw HttpFailure(409, "短信请求正在处理", "LOGIN_BUSY")
        activeLogin?.cancel()
        val attempt = if (qr) {
            Attempt(WebLogin(accountHttp), null, true) { phoneDispatcher.cancelAll() }
        } else {
            Attempt(null, PhoneLogin(phoneHttp, phoneRetryGate), false) { phoneDispatcher.cancelAll() }
        }
        return attempt.also { activeLogin = it }
    }

    private fun checkAttempt(attempt: Attempt) {
        RequestScope.ensureActive()
        if (attempt !== activeLogin) throw HttpFailure(409, "登录请求已取消", "STALE_LOGIN")
        if (System.nanoTime() >= attempt.expires) throw HttpFailure(410, "登录已过期，请重新获取", "LOGIN_EXPIRED")
    }

    @Synchronized
    private fun acquire(qr: Boolean, id: String?): Attempt {
        val current = activeLogin?.takeIf { it.qr == qr && (id == null || it.id == id) }
            ?: throw HttpFailure(409, "请重新发起登录", "STALE_LOGIN")
        checkAttempt(current)
        if (current.busy) throw HttpFailure(409, "登录正在处理", "LOGIN_BUSY")
        current.busy = true
        return current
    }

    fun qrStart(): JSONObject {
        val attempt = begin(true)
        try {
            val qr = attempt.webLogin!!.qr()
            val dataUrl = "data:image/png;base64," + Base64.getEncoder().encodeToString(qr.image)
            synchronized(this) {
                checkAttempt(attempt)
                attempt.expires = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(qr.expiresIn.toLong())
                attempt.busy = false
            }
            return json("image" to dataUrl, "expiresIn" to qr.expiresIn, "appUrl" to qr.appUrl, "loginId" to attempt.id)
        } catch (failure: Exception) {
            cancelLogin(attempt.id)
            throw failure
        }
    }

    fun qrPoll(id: String? = null): JSONObject {
        val attempt = acquire(true, id)
        try {
            val web = attempt.webLogin ?: throw HttpFailure(409, "请重新发起扫码登录", "STALE_LOGIN")
            if (web.poll()) return bindAndSave(attempt, web.credentials())
            synchronized(this) { checkAttempt(attempt) }
            return json("signedIn" to false)
        } finally {
            synchronized(this) { attempt.busy = false }
        }
    }

    fun smsSend(body: JSONObject): JSONObject {
        val rawMobile = body.optString("mobile", "").trim()
        val normalized = try {
            PhoneLogin.parse(rawMobile)
        } catch (e: IllegalArgumentException) {
            throw HttpFailure(400, e.message ?: "请输入正确的手机号", "INVALID_MOBILE")
        }
        val attempt = begin(false)
        try {
            val sent = attempt.phoneLogin!!.send(normalized)
            synchronized(this) {
                checkAttempt(attempt)
                smsAfter = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(sent.retrySeconds.toLong())
                attempt.busy = false
            }
            return json("maskedMobile" to sent.maskedMobile, "retrySeconds" to sent.retrySeconds, "loginId" to attempt.id)
        } catch (failure: PhoneLogin.Failure) {
            if (failure.retrySeconds > 0) {
                synchronized(this) {
                    smsAfter = maxOf(
                        smsAfter,
                        System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(failure.retrySeconds.toLong()),
                    )
                }
            }
            cancelLogin(attempt.id)
            throw failure
        } catch (failure: Exception) {
            cancelLogin(attempt.id)
            throw failure
        }
    }

    fun smsVerify(body: JSONObject): JSONObject {
        val code = body.optString("code", "").trim()
        if (!code.matches(Regex("[0-9]{4,8}"))) {
            throw HttpFailure(400, "请输入 4—8 位短信验证码", "INVALID_CODE")
        }
        val attempt = acquire(false, body.optString("loginId").takeIf { it.isNotBlank() })
        try {
            val phone = attempt.phoneLogin ?: throw HttpFailure(409, "请先发送短信验证码", "STALE_LOGIN")
            return bindAndSave(attempt, phone.verify(code))
        } catch (failure: PhoneLogin.Failure) {
            synchronized(this) {
                if (failure.retrySeconds > 0) {
                    smsAfter = maxOf(
                        smsAfter,
                        System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(failure.retrySeconds.toLong()),
                    )
                }
                if (!failure.canRetryCode && activeLogin === attempt) {
                    activeLogin = null
                }
            }
            throw failure
        } finally {
            synchronized(this) { attempt.busy = false }
        }
    }

    @Synchronized
    fun cancelLogin(id: String? = null): JSONObject {
        if (id == null || activeLogin?.id == id) {
            activeLogin?.cancel()
            activeLogin = null
        }
        return json("ok" to true)
    }

    @Synchronized
    fun logout(): JSONObject {
        cancelLogin()
        Files.deleteIfExists(accountFile)
        currentCredentials = null
        currentProfile = null
        return json("ok" to true)
    }

    /** 网络和 DPAPI 操作不持有账号锁，提交时再次校验登录归属。 */
    private fun bindAndSave(attempt: Attempt, raw: AccountCredentials): JSONObject {
        synchronized(this) { checkAttempt(attempt) }
        val bound = if (raw.deviceId.isBlank() || raw.installId.isBlank()) {
            val reg = client.registerDevice()
            if (reg != null) raw.copy(deviceId = reg.deviceId, installId = reg.installId) else raw
        } else raw
        val profile = client.profile(bound)
        val encrypted = protectedJson(bound)
        return synchronized(this) {
            checkAttempt(attempt)
            replaceFile(accountFile, encrypted)
            currentCredentials = bound
            currentProfile = profile
            activeLogin = null
            loginStatus().put("deviceReady", bound.deviceId.isNotBlank())
        }
    }

    private fun sleepWithScope(delayMs: Long) {
        RequestScope.ensureActive()
        if (delayMs <= 0L) return
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMs)
        while (true) {
            RequestScope.ensureActive()
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime())
            if (remainingMs <= 0L) break
            try {
                Thread.sleep(minOf(remainingMs, 50L))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("请求已取消")
            }
        }
        RequestScope.ensureActive()
    }

    fun cloud(): JSONObject {
        val creds = credentials() ?: throw HttpFailure(401, "请先登录红果账号")
        RequestScope.ensureActive()
        val deadline = RequestScope.deadlineAtMost(System.nanoTime() + TimeUnit.SECONDS.toNanos(45))
        val childScope = RequestScope()
        val childCalls = CallGroup()
        val futures = mutableListOf<Future<*>>()

        fun cancelChildren() {
            childScope.cancel()
            childCalls.cancelAll()
            synchronized(futures) {
                futures.forEach { if (!it.isDone) it.cancel(true) }
            }
        }

        fun <T> awaitChild(future: Future<T?>): T? {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) throw TimeoutException()
            return try {
                future.get(remaining, TimeUnit.NANOSECONDS)
            } catch (e: ExecutionException) {
                RequestScope.ensureActive()
                if (childCalls.isCancelled) throw InterruptedIOException("云端同步已取消")
                val cause = e.cause
                if (cause is InterruptedIOException) throw cause
                null
            }
        }

        return withScopeCancelHook(::cancelChildren) {
            fun <T> task(block: () -> T): Future<T?> {
                val future = cloudPool.submit(Callable {
                    childScope.run {
                        RequestScope.withDeadline(deadline) {
                            withCallGroup(childCalls) {
                                runCatching { block() }.getOrNull()
                            }
                        }
                    }
                })
                synchronized(futures) {
                    if (childCalls.isCancelled) future.cancel(true) else futures += future
                }
                return future
            }

            val favFuture = task { client.favorites(creds) }
            val histFuture = task { client.history(creds) }
            val onlineFuture = task { client.reservationsPage(creds, online = true, offset = 0, limit = 30) }
            val pendingFuture = task { client.reservationsPage(creds, online = false, offset = 0, limit = 30) }
            try {
                val favs = awaitChild(favFuture)
                val hist = awaitChild(histFuture)
                val online = awaitChild(onlineFuture)
                val pending = awaitChild(pendingFuture)
                RequestScope.ensureActive()
                if (childCalls.isCancelled) throw InterruptedIOException("云端同步已取消")
                verifyOwner(creds)
                val merged = ((online?.rows.orEmpty()) + (pending?.rows.orEmpty())).distinctBy { it.series.id }
                val hasMore = (online?.hasMore == true) || (pending?.hasMore == true)
                json(
                    "favorites" to JSONArray(favs.orEmpty().map { it.series.toJson() }),
                    "history" to JSONArray(hist.orEmpty().map {
                        json(
                            "series" to it.series.toJson(),
                            "episodeIndex" to it.episodeIndex,
                            "episodeId" to it.episodeId,
                            "positionMs" to it.position,
                            "updatedAt" to it.updatedAt,
                        )
                    }),
                    "reservations" to JSONArray(merged.map(::reservationJson)),
                    "reservationsHasMore" to hasMore,
                    "onlineOffset" to online?.rows.orEmpty().size, "pendingOffset" to pending?.rows.orEmpty().size,
                    "partial" to (favs == null || hist == null || online == null || pending == null),
                    "favoritesOk" to (favs != null),
                    "historyOk" to (hist != null),
                    "onlineReservationsOk" to (online != null),
                    "pendingReservationsOk" to (pending != null),
                    "newlyOnlineIds" to JSONArray(),
                )
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("云端同步已取消")
            } catch (_: CancellationException) {
                throw InterruptedIOException("云端同步已取消")
            } catch (_: TimeoutException) {
                throw InterruptedIOException("云端同步超时")
            } finally {
                cancelChildren()
            }
        }
    }

    fun reservationsPage(query: Map<String, String>): JSONObject {
        val creds = credentials() ?: throw HttpFailure(401, "请先登录红果账号")
        val onlineOffset = query.number("onlineOffset", 0, 0..Int.MAX_VALUE)
        val pendingOffset = query.number("pendingOffset", 0, 0..Int.MAX_VALUE)
        val nextOnline = client.reservationsPage(creds, online = true, offset = onlineOffset, limit = 30)
        val nextPending = client.reservationsPage(creds, online = false, offset = pendingOffset, limit = 30)
        verifyOwner(creds)
        val merged = (nextOnline.rows + nextPending.rows).distinctBy { it.series.id }
        return json(
            "rows" to JSONArray(merged.map(::reservationJson)),
            "onlineOffset" to onlineOffset + nextOnline.rows.size, "pendingOffset" to pendingOffset + nextPending.rows.size,
            "hasMore" to (nextOnline.hasMore || nextPending.hasMore),
        )
    }

    fun favorite(body: JSONObject): JSONObject {
        val s = series(body.getJSONObject("series"))
        val add = body.optBoolean("add", true)
        val creds = credentials()
        if (creds == null) {
            local.set("localFavorites", s.id, if (add) s.toJson() else null)
            return json("ok" to true, "confirmed" to true)
        }
        client.setFavorite(creds, s.id, add)
        // 云端收藏列表存在最终一致性延迟，回读确认最多等待一次退避重试。
        var rows: List<com.hongguotv.core.CloudFavorite>? = null
        var confirmed = false
        for (attempt in 0..1) {
            if (attempt > 0) sleepWithScope(750L)
            rows = runCatching { client.favorites(creds) }.getOrNull() ?: rows
            if (rows != null && rows.any { it.series.id == s.id } == add) {
                confirmed = true
                break
            }
        }
        verifyOwner(creds)
        return json("ok" to true, "confirmed" to confirmed).apply {
            if (rows != null) put("favorites", JSONArray(rows.map { it.series.toJson() }))
        }
    }

    fun reserve(body: JSONObject): JSONObject {
        val creds = credentials() ?: throw HttpFailure(401, "请先登录红果账号")
        val w = body.getJSONObject("work")
        val work = RelatedWork(
            series = series(w.getJSONObject("series")),
            season = w.optString("season"),
            upcoming = w.optBoolean("upcoming", true),
            seasonIndex = w.optInt("seasonIndex", 0),
            rawTag = w.optString("rawTag"),
        )
        client.reserve(creds, work)
        // 预约写入后做有界回读确认，避免前端立刻刷新读到旧列表导致新预约不可见。
        var pending: com.hongguotv.core.ReservationPage? = null
        var confirmed = false
        for (attempt in 0..1) {
            if (attempt > 0) sleepWithScope(750L)
            pending = runCatching { client.reservationsPage(creds, online = false, offset = 0, limit = 30) }.getOrNull() ?: pending
            if (pending != null && pending.rows.any { CloudAccountClient.reservationMatches(it, work.series.id) }) {
                confirmed = true
                break
            }
        }
        verifyOwner(creds)
        return json("ok" to true, "confirmed" to confirmed, "seriesId" to work.series.id).apply {
            if (pending != null) put("pendingReservations", JSONArray(pending.rows.map(::reservationJson)))
        }
    }

    fun unreserve(body: JSONObject): JSONObject {
        val creds = credentials() ?: throw HttpFailure(401, "请先登录红果账号")
        val seriesId = body.reservationId("seriesId")
        val cleanSeries = normalizeReservationKey(seriesId)
        val itemId = normalizeReservationKey(body.optString("itemId"))
            .takeIf { it.matches(Regex("[0-9]{1,19}")) }
            .orEmpty()
        val itemType = body.optInt("itemType", 3).takeIf { it > 0 } ?: 3
        val primaryId = itemId.ifEmpty { cleanSeries }
        val alternateId = cleanSeries.takeIf { itemId.isNotEmpty() && itemId != cleanSeries }

        val result = client.unreserveWithReadback(
            credentials = creds,
            seriesId = primaryId,
            alternateId = alternateId,
            itemType = itemType,
            limit = 30,
            readbackDelayMs = 750L,
            onSleep = ::sleepWithScope,
        )
        verifyOwner(creds)
        return json("ok" to true, "confirmed" to result.confirmed, "seriesId" to seriesId)
    }

    fun progress(body: JSONObject): JSONObject {
        val s = series(body.getJSONObject("series"))
        val epId = body.id("episodeId")
        val epIndex = body.optInt("episodeIndex", 0).coerceAtLeast(0)
        val posMs = body.optLong("positionMs", 0L).coerceAtLeast(0L)
        val durMs = body.optLong("durationMs", 0L).coerceAtLeast(0L)
        val epCount = body.optInt("episodeCount", 0).coerceAtLeast(0)

        val creds = credentials()
        local.set(
            "localHistory",
            s.id,
            json(
                "series" to s.toJson(),
                "episodeIndex" to epIndex,
                "episodeId" to epId,
                "positionMs" to posMs,
                "updatedAt" to System.currentTimeMillis(),
            ),
        )
        verifyOwner(creds)
        if (creds != null) {
            runCatching {
                client.upload(
                    creds,
                    CloudProgress(s, epId, epIndex, posMs, durMs, System.currentTimeMillis(), epCount),
                    epCount,
                )
            }
        }
        return json("ok" to true)
    }

    private fun reservationJson(row: CloudReservation) = json(
        "series" to row.series.toJson(),
        "online" to row.online,
        "publishAt" to row.publishAt,
        "publishText" to row.publishText,
        "itemId" to row.itemId,
        "itemType" to row.itemType,
    )

    internal fun isPhoneDispatcherShutdown(): Boolean = phoneDispatcher.executorService.isShutdown

    override fun close() {
        cancelLogin()
        phoneDispatcher.cancelAll()
        phoneDispatcher.executorService.shutdownNow()
        cloudPool.shutdownNow()
    }
}
