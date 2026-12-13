// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import com.hongguotv.core.AccountCredentials
import com.hongguotv.core.CloudAccountClient
import com.hongguotv.core.CloudProfile
import com.hongguotv.core.CloudProgress
import com.hongguotv.core.CloudReservation
import com.hongguotv.core.RelatedWork
import com.hongguotv.core.RequestScope
import com.hongguotv.core.WebLogin
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.Executors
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
    private val cloudPool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "hg-cloud-sync").apply { isDaemon = true }
    }
    private val accountFile = directory.resolve("account.json")
    // Core 的账号调用直接执行 OkHttp，请求期限需覆盖多次串行访问。
    private val accountHttp = http.newBuilder().addInterceptor { chain ->
        RequestScope.ensureActive()
        val limit = RequestScope.deadlineAtMost(System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(45))
        chain.call().timeout().deadlineNanoTime(limit)
        chain.proceed(chain.request())
    }.build()
    private val client = CloudAccountClient(accountHttp)

    @Volatile private var currentCredentials: AccountCredentials? = loadSaved()
    @Volatile private var currentProfile: CloudProfile? = null
    private class Attempt(val login: WebLogin, val qr: Boolean) {
        val id = newToken()
        var busy = true
        var expires = Long.MAX_VALUE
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
        if (!qr && System.nanoTime() < smsAfter) throw HttpFailure(429, "请稍后重新发送验证码", "SMS_WAIT")
        if (!qr && activeLogin?.let { !it.qr && it.busy } == true)
            throw HttpFailure(409, "短信请求正在处理", "LOGIN_BUSY")
        activeLogin?.login?.cancel()
        return Attempt(WebLogin(accountHttp), qr).also { activeLogin = it }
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
            val qr = attempt.login.qr()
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
            if (attempt.login.poll()) return bindAndSave(attempt, attempt.login.credentials())
            synchronized(this) { checkAttempt(attempt) }
            return json("signedIn" to false)
        } finally {
            synchronized(this) { attempt.busy = false }
        }
    }

    fun smsSend(body: JSONObject): JSONObject {
        val mobile = body.getString("mobile").trim()
        require(mobile.matches(Regex("[+0-9 -]{6,24}")))
        val attempt = begin(false)
        try {
            val sent = attempt.login.send(mobile)
            synchronized(this) {
                checkAttempt(attempt)
                smsAfter = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(sent.retrySeconds.toLong())
                attempt.busy = false
            }
            return json("maskedMobile" to sent.maskedMobile, "retrySeconds" to sent.retrySeconds, "loginId" to attempt.id)
        } catch (failure: Exception) {
            cancelLogin(attempt.id)
            throw failure
        }
    }

    fun smsVerify(body: JSONObject): JSONObject {
        val code = body.getString("code").trim()
        require(code.matches(Regex("[0-9]{4,8}")))
        val attempt = acquire(false, body.optString("loginId").takeIf { it.isNotBlank() })
        try {
            return bindAndSave(attempt, attempt.login.verify(code))
        } finally {
            synchronized(this) { attempt.busy = false }
        }
    }

    @Synchronized
    fun cancelLogin(id: String? = null): JSONObject {
        if (id == null || activeLogin?.id == id) {
            activeLogin?.login?.cancel()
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

    fun cloud(): JSONObject {
        val creds = credentials() ?: throw HttpFailure(401, "请先登录红果账号")
        val deadline = RequestScope.deadlineAtMost(System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(45))
        fun <T> task(block: () -> T) = cloudPool.submit(Callable {
            RequestScope.withDeadline(deadline) {
                runCatching { block() }.getOrNull()
            }
        })
        val favFuture = task { client.favorites(creds) }
        val histFuture = task { client.history(creds) }
        val onlineFuture = task { client.reservationsPage(creds, online = true, offset = 0, limit = 30) }
        val pendingFuture = task { client.reservationsPage(creds, online = false, offset = 0, limit = 30) }
        try {
            val favs = favFuture.get()
            val hist = histFuture.get()
            val online = onlineFuture.get()
            val pending = pendingFuture.get()
            verifyOwner(creds)
            val merged = ((online?.rows.orEmpty()) + (pending?.rows.orEmpty())).distinctBy { it.series.id }
            val hasMore = (online?.hasMore == true) || (pending?.hasMore == true)
            return json(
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
                "newlyOnlineIds" to JSONArray(),
            )
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw java.io.InterruptedIOException("云端同步已取消")
        } finally {
            listOf(favFuture, histFuture, onlineFuture, pendingFuture).forEach { if (!it.isDone) it.cancel(true) }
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
        } else {
            client.setFavorite(creds, s.id, add)
            verifyOwner(creds)
        }
        return json("ok" to true)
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
        verifyOwner(creds)
        return json("ok" to true)
    }

    fun unreserve(body: JSONObject): JSONObject {
        val creds = credentials() ?: throw HttpFailure(401, "请先登录红果账号")
        client.unreserve(creds, body.id("seriesId"))
        verifyOwner(creds)
        return json("ok" to true)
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
    )

    override fun close() {
        cancelLogin()
        cloudPool.shutdownNow()
    }
}
