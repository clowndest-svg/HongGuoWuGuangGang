// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import com.hongguotv.core.ContentRepository
import com.hongguotv.core.MemoryCookies
import com.hongguotv.core.PlaybackDeviceSession
import com.hongguotv.core.RemoteVideo
import com.sun.net.httpserver.HttpExchange
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

internal data class BridgeConfig(
    val port: Int = 0,
    val token: String = newToken(),
    val ffmpegPath: String = "ffmpeg",
    val dataDir: Path = defaultDataDir(),
    val relayPort: Int = 46521,
    val relayAuto: Boolean = false,
) {
    companion object {
        const val TOKEN_ENV = "HONGGUO_BRIDGE_TOKEN"

        fun defaultDataDir(): Path {
            val base = System.getenv("APPDATA")?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home")
            return Path.of(base, "HongGuoDesktop")
        }

        fun parse(args: Array<String>, env: Map<String, String> = System.getenv()): BridgeConfig {
            var cfg = BridgeConfig()
            val envToken = env[TOKEN_ENV]?.trim()?.takeIf { it.isNotBlank() }
            var cliToken: String? = null
            for (arg in args) {
                when {
                    arg.startsWith("--port=") -> cfg = cfg.copy(port = arg.removePrefix("--port=").toInt())
                    arg.startsWith("--token=") -> cliToken = arg.removePrefix("--token=")
                    arg.startsWith("--ffmpeg=") -> cfg = cfg.copy(ffmpegPath = arg.removePrefix("--ffmpeg="))
                    arg.startsWith("--data-dir=") -> cfg = cfg.copy(dataDir = Path.of(arg.removePrefix("--data-dir=")))
                    arg.startsWith("--relay-port=") -> cfg = cfg.copy(relayPort = arg.removePrefix("--relay-port=").toInt())
                    arg.startsWith("--relay-auto=") -> cfg = cfg.copy(relayAuto = arg.removePrefix("--relay-auto=").toBoolean())
                }
            }
            val resolvedToken = envToken ?: cliToken
            if (resolvedToken != null) cfg = cfg.copy(token = resolvedToken)
            return cfg
        }
    }
}

/**
 * 桌面端本地桥接内核：仅监听 127.0.0.1，负责连接 :core 协议、CENC 解密/VVC FFmpeg 转码流、
 * 扩展数据持久与可选 LAN TV 画质伴机服务。
 */
internal class DesktopBridgeApp(private val config: BridgeConfig) : Closeable {
    init {
        require(config.port in 0..65535 && config.relayPort in 1024..65535 && config.token.isNotBlank())
        Files.createDirectories(config.dataDir)
    }

    private val http = OkHttpClient.Builder()
        .dns(com.hongguotv.core.ResilientDns.shared)
        .dispatcher(Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 16
        })
        .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .cookieJar(MemoryCookies())
        .build()

    private val playbackDevice = PlaybackDeviceSession.shared
    private val repository = ContentRepository(http = http, playbackSession = playbackDevice)
    private val localState = LocalState(config.dataDir)
    private val endpoint = HttpEndpoint("127.0.0.1", config.port, "desktop-bridge")
    private val ffmpeg = Ffmpeg(config.ffmpegPath)
    private val coverProxy = CoverProxy(config.dataDir, http, ffmpeg::heicToJpeg)
    private val mediaInputs = MediaInputs()
    private val streamingHttp = streamingHttpClient(http)
    private val relayMediaHttp = TvRelayServer.mediaHttp(http)
    private val hlsDir = config.dataDir.resolve("relay-hls")
    private val tvRelay = TvRelayServer(
        requestedPort = config.relayPort,
        ffmpegOk = { ffmpeg.probe.available },
        makeVideo = { info -> RemoteVideo(relayMediaHttp, info) },
        inputs = mediaInputs,
        mediaClient = relayMediaHttp,
        createHls = { input, offset, first -> TvRelayServer.runHls(ffmpeg, hlsDir, input, offset, first) },
    )
    private val accountApi = AccountApi(config.dataDir, http, localState)
    private val catalogApi = CatalogApi(repository, localState, accountApi, playbackDevice)
    private val playbackApi = PlaybackApi(repository, mediaInputs, ffmpeg, streamingHttp)
    private val tvCastApi = TvCastApi()
    private val closed = java.util.concurrent.atomic.AtomicBoolean()
    @Volatile private var relayError: HttpFailure? = null
    @Volatile private var autoToken: String? = null

    val port: Int get() = endpoint.port
    val token: String get() = config.token

    fun start() {
        try {
            Files.createDirectories(hlsDir)
            cleanupAbandonedHls(hlsDir)
            if (config.relayAuto) {
                val generated = newToken()
                try {
                    tvRelay.start(generated)
                    autoToken = generated
                } catch (failure: Exception) {
                    relayError = bridgeFailure(failure)
                }
            }
            endpoint.start(::dispatch)
            thread(isDaemon = true, name = "hg-bridge-prewarm") {
                if (closed.get()) return@thread
                runCatching { repository.warmPlaybackSession() }
                if (!closed.get()) runCatching { catalogApi.prewarm() }
            }
        } catch (failure: Exception) {
            close()
            throw failure
        }
    }

    private fun dispatch(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        if (path.startsWith("/api/stream/")) {
            playbackApi.serve(exchange)
            return
        }
        if (path == "/api/cover") {
            coverProxy.serve(exchange)
            return
        }
        if (!matchesToken(config.token, exchange.requestHeaders.getFirst("X-Bridge-Token"))) {
            throw HttpFailure(401, "未授权的本地桥接请求")
        }
        val query = exchange.query()
        when (path) {
            "/api/health" -> {
                exchange.method("GET")
                val rs = tvRelay.status()
                exchange.reply(
                    json(
                        "ok" to true,
                        "state" to "ready", "relayError" to relayError?.payload(),
                        "ffmpegVvc" to ffmpeg.probe.supports("vvc"),
                        "ffmpegHevc" to ffmpeg.probe.supports("hevc"),
                        "ffmpegOk" to ffmpeg.probe.available,
                        "ffmpegVersion" to ffmpeg.probe.version,
                        "relayRunning" to rs.optBoolean("relayRunning"),
                        "relayPort" to rs.optInt("relayPort"),
                        "relayUrl" to rs.optString("relayUrl"),
                        "coverToken" to coverProxy.token,
                    ),
                )
            }
            "/api/feed" -> {
                exchange.method("GET")
                exchange.reply(catalogApi.feed(query))
            }
            "/api/discovery" -> {
                exchange.method("GET")
                exchange.reply(catalogApi.discovery(query))
            }
            "/api/search" -> {
                exchange.method("GET")
                exchange.reply(catalogApi.search(query))
            }
            "/api/suggest" -> {
                exchange.method("GET")
                exchange.reply(catalogApi.suggest(query))
            }
            "/api/ranking" -> {
                exchange.method("GET")
                exchange.reply(catalogApi.ranking(query))
            }
            "/api/detail" -> {
                exchange.method("GET")
                exchange.reply(catalogApi.detail(query))
            }
            "/api/related" -> {
                exchange.method("GET")
                exchange.reply(catalogApi.related(query))
            }
            "/api/producer" -> {
                exchange.method("GET")
                exchange.reply(catalogApi.producer(query))
            }
            "/api/comments" -> {
                exchange.method("GET")
                exchange.reply(catalogApi.comments(query))
            }
            "/api/danmaku" -> {
                exchange.method("GET")
                exchange.reply(catalogApi.danmaku(query))
            }
            "/api/play/open" -> {
                exchange.method("POST")
                val opened = playbackApi.open(exchange.jsonBody(), endpoint.port)
                try {
                    exchange.reply(opened)
                } catch (failure: Exception) {
                    playbackApi.end(opened.getString("streamId"))
                    throw failure
                }
            }
            "/api/play/status" -> {
                exchange.method("GET")
                exchange.reply(playbackApi.status(query.id("streamId")))
            }
            "/api/play/close" -> {
                exchange.method("POST")
                playbackApi.end(exchange.jsonBody().id("streamId"))
                exchange.reply(json("ok" to true))
            }
            "/api/account/status" -> {
                exchange.method("GET")
                exchange.reply(accountApi.status())
            }
            "/api/account/qr/start" -> {
                exchange.method("POST")
                exchange.reply(accountApi.qrStart())
            }
            "/api/account/qr/poll" -> {
                exchange.method("GET")
                exchange.reply(accountApi.qrPoll(query["loginId"]))
            }
            "/api/account/login/cancel" -> {
                exchange.method("POST")
                exchange.reply(accountApi.cancelLogin(exchange.jsonBody().optString("loginId").takeIf { it.isNotBlank() }))
            }
            "/api/account/sms/send" -> {
                exchange.method("POST")
                exchange.reply(accountApi.smsSend(exchange.jsonBody()))
            }
            "/api/account/sms/verify" -> {
                exchange.method("POST")
                exchange.reply(accountApi.smsVerify(exchange.jsonBody()))
            }
            "/api/account/logout" -> {
                exchange.method("POST")
                exchange.reply(accountApi.logout())
            }
            "/api/account/cloud" -> {
                exchange.method("GET")
                exchange.reply(accountApi.cloud())
            }
            "/api/account/reservations" -> {
                exchange.method("GET")
                exchange.reply(accountApi.reservationsPage(query))
            }
            "/api/account/favorite" -> {
                exchange.method("POST")
                exchange.reply(accountApi.favorite(exchange.jsonBody()))
            }
            "/api/account/reserve" -> {
                exchange.method("POST")
                exchange.reply(accountApi.reserve(exchange.jsonBody()))
            }
            "/api/account/unreserve" -> {
                exchange.method("POST")
                exchange.reply(accountApi.unreserve(exchange.jsonBody()))
            }
            "/api/account/progress" -> {
                exchange.method("POST")
                exchange.reply(accountApi.progress(exchange.jsonBody()))
            }
            "/api/extras/state" -> {
                exchange.method("GET")
                exchange.reply(extrasSnapshot())
            }
            "/api/extras/override" -> {
                exchange.method("POST")
                val body = exchange.jsonBody()
                val id = body.id("seriesId")
                val ov = body.optJSONObject("override")
                localState.set("overrides", id, ov)
                exchange.reply(json("ok" to true))
            }
            "/api/extras/bookmark/add" -> {
                exchange.method("POST")
                val body = exchange.jsonBody()
                val epId = body.id("episodeId")
                val created = body.getLong("createdAt")
                localState.set("bookmarks", "$epId-$created", body)
                exchange.reply(json("ok" to true))
            }
            "/api/extras/bookmark/remove" -> {
                exchange.method("POST")
                val body = exchange.jsonBody()
                val key = "${body.id("episodeId")}-${body.getLong("createdAt")}"
                localState.set("bookmarks", key, null)
                exchange.reply(json("ok" to true))
            }
            "/api/extras/hide" -> {
                exchange.method("POST")
                val s = series(exchange.jsonBody().getJSONObject("series"))
                localState.set("hidden", s.id, s.toJson())
                exchange.reply(json("ok" to true))
            }
            "/api/extras/unhide" -> {
                exchange.method("POST")
                localState.set("hidden", exchange.jsonBody().id("seriesId"), null)
                exchange.reply(json("ok" to true))
            }
            "/api/extras/history/remove" -> {
                exchange.method("POST")
                localState.set("localHistory", exchange.jsonBody().id("seriesId"), null)
                exchange.reply(json("ok" to true))
            }
            "/api/extras/history/clear" -> {
                exchange.method("POST")
                localState.clearHistory()
                exchange.reply(json("ok" to true))
            }
            "/api/extras/tv-url" -> {
                exchange.method("POST")
                localState.setCastUrl(exchange.jsonBody().optString("url").trim())
                exchange.reply(json("ok" to true))
            }
            "/api/cast/tv" -> {
                exchange.method("POST")
                val body = exchange.jsonBody()
                val s = series(body.getJSONObject("series"))
                exchange.reply(tvCastApi.cast(localState.resolveCast(body.getString("consoleUrl")), s))
            }
            "/api/relay/status" -> {
                exchange.method("GET")
                exchange.reply(tvRelay.status().put("pairingToken", autoToken).put("startupError", relayError?.payload()))
            }
            "/api/relay/start" -> {
                exchange.method("POST")
                val body = exchange.jsonBody()
                val t = body.optString("token").takeIf { it.isNotBlank() }
                val requested = if (body.has("port")) body.get("port").toString().toIntOrNull()?.takeIf { it in 1024..65535 }
                    ?: throw HttpFailure(400, "中继端口无效", "INVALID_PORT") else config.relayPort
                tvRelay.start(t, requested, body.optString("host").takeIf { it.isNotBlank() })
                relayError = null
                exchange.reply(tvRelay.status())
            }
            "/api/relay/stop" -> {
                exchange.method("POST")
                tvRelay.stop()
                autoToken = null
                relayError = null
                exchange.reply(tvRelay.status())
            }
            else -> throw HttpFailure(404, "接口不存在")
        }
    }

    private fun extrasSnapshot(): JSONObject {
        val snap = localState.snapshot()
        return json(
            "localFavorites" to JSONArray(localState.values("localFavorites")),
            "localHistory" to JSONArray(localState.values("localHistory").sortedByDescending { it.optLong("updatedAt") }),
            "bookmarks" to JSONArray(localState.values("bookmarks").sortedByDescending { it.optLong("createdAt") }),
            "hidden" to JSONArray(localState.values("hidden")),
            "overrides" to (snap.optJSONObject("overrides") ?: JSONObject()),
            "tvConsoleUrl" to localState.castUrl(),
        )
    }

    @Synchronized
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { endpoint.close() }
        runCatching { accountApi.close() }
        runCatching { http.dispatcher.cancelAll() }
        runCatching { tvCastApi.close() }
        runCatching { ffmpeg.close() }
        runCatching { playbackApi.close() }
        runCatching { tvRelay.close() }
        runCatching { mediaInputs.close() }
        runCatching { localState.close() }.onFailure { System.err.println("本地历史保存失败") }
        runCatching { http.connectionPool.evictAll() }
        runCatching { http.dispatcher.executorService.shutdownNow() }
    }
}

fun main(args: Array<String>) {
    // 限制慢请求头和长时间空闲的连接，媒体传输本身由各自的活动时间控制。
    System.setProperty("sun.net.httpserver.maxReqTime", "30")
    System.setProperty("sun.net.httpserver.idleInterval", "30")
    System.setProperty("jdk.httpserver.maxConnections", "128")
    val bridge = try {
        DesktopBridgeApp(BridgeConfig.parse(args)).also { it.start() }
    } catch (failure: Exception) {
        val error = bridgeFailure(failure)
        val utf8Err = java.io.PrintStream(System.err, true, Charsets.UTF_8)
        utf8Err.println(error.payload().put("state", "failed").toString())
        utf8Err.flush()
        kotlin.system.exitProcess(1)
    }

    Runtime.getRuntime().addShutdownHook(Thread { bridge.close() })

    val ready = json("ready" to true, "port" to bridge.port, "token" to bridge.token).toString()
    println(ready)
    System.out.flush()

    // Electron 主进程退出时会关闭 stdin，此时立即安全回收子进程与本地服务器
    runCatching {
        while (System.`in`.read() >= 0) {
            // 等待父进程关闭标准输入管道
        }
    }
    bridge.close()
}
