// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONException
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.HexFormat
import com.hongguotv.core.RequestScope
import com.hongguotv.core.SearchSessionExpiredException
import com.hongguotv.core.VideoResourceException
import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.PlaybackSourceException
import java.net.BindException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Timeout

internal class HttpFailure(
    val status: Int, override val message: String, val code: String = "HTTP_$status",
    val exitCode: Int? = null,
    val retrySeconds: Int? = null,
    val canRetryCode: Boolean? = null,
) : RuntimeException(message) {
    private val diagnosticId = newToken().take(12)
    fun payload() = json("error" to message, "code" to code, "exitCode" to exitCode,
        "retryable" to (status >= 500 || status in setOf(408, 429) || code == "SOURCE_EXPIRED"),
        "diagnosticId" to diagnosticId).apply {
        if (retrySeconds != null) put("retrySeconds", retrySeconds)
        if (canRetryCode != null) put("canRetryCode", canRetryCode)
    }
}

/** 错误只输出受控文案，不把上游地址、凭证或进程命令带到界面。 */
internal fun bridgeFailure(error: Exception): HttpFailure = when (error) {
    is HttpFailure -> error
    is com.hongguotv.core.PhoneLogin.Failure -> HttpFailure(
        status = if (error.retrySeconds > 0) 429 else 400,
        message = error.message ?: "短信验证码登录失败",
        code = if (error.retrySeconds > 0) "SMS_RATE_LIMIT" else "SMS_FAILED",
        retrySeconds = error.retrySeconds.takeIf { it > 0 },
        canRetryCode = error.canRetryCode,
    )
    is SearchSessionExpiredException -> HttpFailure(409, "搜索已过期，请从第一页刷新", "SEARCH_EXPIRED")
    is RemoteVideo.RangeHttpFailure -> if (error.code in setOf(401, 403, 404, 410))
        HttpFailure(410, "播放地址已失效，请刷新片源", "SOURCE_EXPIRED")
        else HttpFailure(502, "视频分段请求失败", "RANGE_FAILED")
    is VideoResourceException -> HttpFailure(422, "MP4 索引或轨道无效，仅支持前置 moov", "INVALID_MEDIA")
    is PlaybackSourceException -> HttpFailure(422, error.message ?: "没有可用片源", error.reason.name)
    is JSONException -> HttpFailure(400, "JSON 请求格式无效", "INVALID_JSON")
    is IllegalArgumentException -> HttpFailure(400, "请求参数无效", "INVALID_ARGUMENT")
    is java.io.InterruptedIOException, is InterruptedException -> HttpFailure(504, "请求超时或已取消", "TIMEOUT")
    is IOException -> HttpFailure(502, "网络或媒体请求失败", "IO_FAILED")
    else -> HttpFailure(500, "服务处理失败", "INTERNAL_ERROR")
}

internal fun timer(name: String) = ScheduledThreadPoolExecutor(1, java.util.concurrent.ThreadFactory { task ->
    Thread(task, name).apply { isDaemon = true }
}).apply { removeOnCancelPolicy = true }

internal fun json(vararg fields: Pair<String, Any?>): JSONObject = JSONObject().apply {
    fields.forEach { (key, value) -> put(key, value ?: JSONObject.NULL) }
}

internal fun newToken(): String = HexFormat.of().formatHex(ByteArray(24).also(SecureRandom()::nextBytes))

private val CANCEL_HOOK_REQUEST = Request.Builder().url("http://127.0.0.1/").build()
private val CANCEL_HOOK_EMPTY_BODY = object : ResponseBody() {
    override fun contentType(): MediaType? = null
    override fun contentLength(): Long = 0L
    override fun source(): BufferedSource = Buffer()
    override fun close() {}
}

/**
 * 将自定义取消动作挂接到当前线程的 [RequestScope]：
 * 当父级 [RequestScope.cancel] 触发时（例如 HTTP 超时或被更新请求取代），立即触发 [onCancel]。
 */
internal fun <T> withScopeCancelHook(onCancel: () -> Unit, action: () -> T): T {
    RequestScope.ensureActive()
    val cancelled = AtomicBoolean(false)
    val executed = AtomicBoolean(false)
    val hookTimeout = Timeout()
    val hookCall = object : Call {
        override fun request(): Request = CANCEL_HOOK_REQUEST
        override fun execute(): Response {
            executed.set(true)
            return Response.Builder()
                .request(CANCEL_HOOK_REQUEST)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(CANCEL_HOOK_EMPTY_BODY)
                .build()
        }

        override fun enqueue(responseCallback: Callback) {
            throw UnsupportedOperationException("withScopeCancelHook only supports synchronous execution")
        }

        override fun cancel() {
            if (cancelled.compareAndSet(false, true)) {
                runCatching(onCancel)
            }
        }

        override fun isExecuted(): Boolean = executed.get()
        override fun isCanceled(): Boolean = cancelled.get()
        override fun timeout(): Timeout = hookTimeout
        override fun clone(): Call = this
    }
    return try {
        RequestScope.execute(hookCall) {
            if (cancelled.get()) throw InterruptedIOException("请求已取消")
            action()
        }
    } catch (e: IOException) {
        if (e !is InterruptedIOException && (cancelled.get() || e.message == "请求已取消")) {
            throw InterruptedIOException("请求已取消").apply { initCause(e) }
        }
        throw e
    }
}

/** 专用于长时视频流读取的客户端：移除短 callTimeout，保留连接/单次读超时并隔离会话 Cookie。 */
internal fun streamingHttpClient(base: OkHttpClient): OkHttpClient = base.newBuilder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .callTimeout(0, TimeUnit.MILLISECONDS)
    .cookieJar(CookieJar.NO_COOKIES)
    .build()

/** 统一公网地址防 SSRF 守卫：同时拦截私有/回环/链路本地/CGNAT/非公网 IPv6 字面量、DNS 解析与对端套接字地址。 */
internal object PublicAddressGuard {
    fun isPublic(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) return false
        val raw = address.address
        if (address is Inet4Address) {
            val b0 = raw[0].toInt() and 0xFF
            val b1 = raw[1].toInt() and 0xFF
            val b2 = raw[2].toInt() and 0xFF
            return b0 != 0 &&
                b0 != 127 &&
                b0 < 224 &&
                !(b0 == 100 && b1 in 64..127) &&
                !(b0 == 192 && b1 == 0 && b2 == 0) &&
                !(b0 == 192 && b1 == 0 && b2 == 2) &&
                !(b0 == 198 && b1 in 18..19) &&
                !(b0 == 198 && b1 == 51 && b2 == 100) &&
                !(b0 == 203 && b1 == 0 && b2 == 113)
        }
        if (raw.size < 16) return false
        val b0 = raw[0].toInt() and 0xFF
        val b1 = raw[1].toInt() and 0xFF
        val b2 = raw[2].toInt() and 0xFF
        val b3 = raw[3].toInt() and 0xFF
        if (b0 !in 0x20..0x3f) return false
        if (b0 == 0x20 && b1 == 0x02) return false
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return false
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x02) return false
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && (b3 and 0xF0) in setOf(0x10, 0x20)) return false
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0d && b3 == 0xb8) return false
        return true
    }

    fun apply(builder: OkHttpClient.Builder, baseDns: Dns = Dns.SYSTEM): OkHttpClient.Builder = builder
        .proxy(Proxy.NO_PROXY)
        .addInterceptor { chain ->
            val host = chain.request().url.host
            if (host.isNotEmpty() && (':' in host || host.all { it.isDigit() || it == '.' }) && !isPublic(InetAddress.getByName(host))) {
                throw IOException("不允许访问内部地址")
            }
            chain.proceed(chain.request())
        }
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                baseDns.lookup(hostname).filter(::isPublic).ifEmpty {
                    throw UnknownHostException("不允许访问内部地址")
                }
        })
        .addNetworkInterceptor { chain ->
            val address = chain.connection()?.route()?.socketAddress?.address
            if (address == null || !isPublic(address)) throw IOException("不允许访问内部地址")
            chain.proceed(chain.request())
        }
}

internal fun matchesToken(expected: String, actual: String?): Boolean =
    expected.isNotBlank() && actual != null && MessageDigest.isEqual(expected.toByteArray(), actual.toByteArray())

internal fun HttpExchange.query(): Map<String, String> =
    requestURI.rawQuery.orEmpty().split('&').filter(String::isNotBlank).associate { field ->
        URLDecoder.decode(field.substringBefore('='), Charsets.UTF_8) to
            URLDecoder.decode(field.substringAfter('=', ""), Charsets.UTF_8)
    }

internal fun HttpExchange.jsonBody(): JSONObject {
    val bytes = requestBody.readNBytes(64 * 1024 + 1)
    if (bytes.size > 64 * 1024) throw HttpFailure(413, "请求体过大")
    return if (bytes.isEmpty()) JSONObject() else JSONObject(bytes.toString(Charsets.UTF_8))
}

internal fun HttpExchange.reply(value: JSONObject, status: Int = 200) {
    val bytes = value.toString().toByteArray()
    responseHeaders.set("Content-Type", "application/json; charset=utf-8")
    sendResponseHeaders(status, bytes.size.toLong())
    responseBody.write(bytes)
}

internal fun HttpExchange.method(vararg allowed: String) {
    if (requestMethod !in allowed) {
        responseHeaders.set("Allow", allowed.joinToString(", "))
        throw HttpFailure(405, "请求方法不受支持")
    }
}

/** 统一 HTTP 边界，流已开始发送后只关闭连接，避免将错误 JSON 拼到媒体中。 */
internal class HttpEndpoint(host: String, port: Int, private val name: String) : Closeable {
    private val server = try {
        HttpServer.create(InetSocketAddress(host, port), 32)
    } catch (_: BindException) {
        throw HttpFailure(409, "端口 $port 无法绑定，请更换端口或检查网卡", "PORT_IN_USE")
    }
    private val threadCount = AtomicInteger()
    private fun pool(count: Int, pending: Int) = ThreadPoolExecutor(
        count, count, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(pending),
        java.util.concurrent.ThreadFactory { task ->
            Thread(task, "$name-${threadCount.incrementAndGet()}").apply { isDaemon = true }
        },
    )
    private val control = pool(3, 12)
    private val workers = pool(8, 16)
    private val covers = pool(6, 160)
    private val streams = pool(8, 8)
    private val rejectResponder = pool(2, 64)
    private val deadlines = timer("$name-deadline")
    val port: Int get() = server.address.port

    fun start(handler: (HttpExchange) -> Unit) {
        // 分发线程只做有界入队。媒体阻塞时仍保留健康检查和取消能力。
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val target = when {
                path in setOf("/api/health", "/health", "/api/play/close", "/api/play/status",
                    "/api/account/login/cancel", "/api/relay/stop") || exchange.requestMethod == "DELETE" -> control
                name == "ffmpeg-input" || path.startsWith("/api/stream/") || path.startsWith("/hls/") -> streams
                path == "/api/cover" -> covers
                else -> workers
            }
            val scope = RequestScope()
            val timeout = when {
                target === control -> 12L
                target === covers -> 25L
                else -> 50L
            }
            val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout)
            val alarm = if (target === streams) null else try {
                deadlines.schedule({
                    scope.cancel()
                    runCatching { exchange.close() }
                }, timeout, TimeUnit.SECONDS)
            } catch (_: RejectedExecutionException) {
                runCatching { exchange.close() }
                return@createContext
            }
            try {
                target.execute {
                    try {
                        exchange.use {
                            scope.run {
                                if (alarm == null) dispatch(exchange, handler)
                                else RequestScope.withDeadline(limit) { dispatch(exchange, handler) }
                            }
                        }
                    } catch (_: IOException) {
                        // 超时或客户端已断开，不能再写响应。
                    } finally {
                        alarm?.cancel(false)
                    }
                }
            } catch (_: RejectedExecutionException) {
                alarm?.cancel(false)
                replyBusyAsync(exchange)
            }
        }
        server.start()
    }

    /** 队列满载时在独立有界池异步写 503，绝不阻塞单一 HTTP 分发线程。 */
    private fun replyBusyAsync(exchange: HttpExchange) {
        val busyAlarm = runCatching {
            deadlines.schedule({ runCatching { exchange.close() } }, 3L, TimeUnit.SECONDS)
        }.getOrNull()
        try {
            rejectResponder.execute {
                try {
                    exchange.use {
                        it.responseHeaders.set("Cache-Control", "no-store")
                        it.responseHeaders.set("X-Content-Type-Options", "nosniff")
                        it.responseHeaders.set("Retry-After", "1")
                        it.reply(HttpFailure(503, "服务繁忙，请稍后重试", "BUSY").payload(), 503)
                    }
                } catch (_: IOException) {
                    // 客户端已断开或 3 秒写超时关闭。
                } finally {
                    busyAlarm?.cancel(false)
                }
            }
        } catch (_: RejectedExecutionException) {
            busyAlarm?.cancel(false)
            runCatching { exchange.close() }
        }
    }

    private fun dispatch(exchange: HttpExchange, handler: (HttpExchange) -> Unit) {
        exchange.responseHeaders.set("Cache-Control", "no-store")
        exchange.responseHeaders.set("X-Content-Type-Options", "nosniff")
        val origin = exchange.requestHeaders.getFirst("Origin")?.trim()
        val allowedOrigin = origin?.takeIf {
            name == "desktop-bridge" && (it == APP_ORIGIN || (devOrigin != null && it == devOrigin))
        }
        if (origin != null && allowedOrigin == null) {
            if (exchange.requestMethod == "OPTIONS") {
                exchange.sendResponseHeaders(403, -1)
            } else {
                exchange.reply(HttpFailure(403, "拒绝跨域访问", "ORIGIN_DENIED").payload(), 403)
            }
            return
        }
        if (allowedOrigin != null) {
            exchange.responseHeaders.set("Access-Control-Allow-Origin", allowedOrigin)
            exchange.responseHeaders.set("Vary", "Origin")
            exchange.responseHeaders.set("Access-Control-Allow-Headers", "Content-Type, X-Bridge-Token, Range")
            exchange.responseHeaders.set("Access-Control-Expose-Headers", "Content-Range, Content-Length, Accept-Ranges")
            exchange.responseHeaders.set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS")
            if (exchange.requestMethod == "OPTIONS" &&
                exchange.requestHeaders.getFirst("Access-Control-Request-Private-Network").equals("true", ignoreCase = true)
            ) {
                exchange.responseHeaders.set("Access-Control-Allow-Private-Network", "true")
            }
        }
        if (exchange.requestMethod == "OPTIONS") {
            exchange.sendResponseHeaders(204, -1)
            return
        }
        try {
            handler(exchange)
        } catch (failure: Exception) {
            val error = bridgeFailure(failure)
            if (exchange.responseCode < 0) {
                exchange.responseHeaders.remove("Content-Range")
                exchange.responseHeaders.remove("Content-Length")
                if (error.status == 401 || error.status == 403) {
                    exchange.responseHeaders.remove("Access-Control-Allow-Origin")
                    exchange.responseHeaders.remove("Access-Control-Allow-Headers")
                    exchange.responseHeaders.remove("Access-Control-Expose-Headers")
                    exchange.responseHeaders.remove("Access-Control-Allow-Methods")
                    exchange.responseHeaders.remove("Access-Control-Allow-Private-Network")
                }
                exchange.reply(error.payload(), error.status)
            }
        }
    }

    override fun close() {
        server.stop(0)
        deadlines.shutdownNow()
        listOf(control, workers, covers, streams, rejectResponder).forEach { it.shutdownNow() }
    }

    internal companion object {
        const val APP_ORIGIN = "hongguo-app://local"
        private val DEV_ORIGIN_PATTERN = Regex("""https?://(localhost|127\.0\.0\.1):\d{1,5}""")

        internal fun resolveDevOrigin(raw: String?): String? = raw?.trim()?.trimEnd('/')
            ?.takeIf { DEV_ORIGIN_PATTERN.matches(it) }

        val devOrigin: String? = resolveDevOrigin(System.getenv("VITE_DEV_SERVER_URL"))
    }
}
