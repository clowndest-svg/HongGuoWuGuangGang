// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.StreamInfo
import com.sun.net.httpserver.HttpExchange
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.Closeable
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.TimeUnit
import org.json.JSONArray

/** TV 控制协议。已有会话的媒体访问使用不可猜测的 HLS URL，播放器无需设置请求头。 */
internal class TvRelayServer(
    private val requestedPort: Int,
    private val ffmpegOk: () -> Boolean,
    private val makeVideo: (StreamInfo) -> RemoteVideo,
    private val inputs: MediaInputs,
    private val createHls: (String, Double, Long) -> HlsOutput,
    private val bindHost: String? = null,
    private val clock: () -> Long = System::nanoTime,
    private val mediaClient: OkHttpClient? = null,
) : Closeable {
    private data class Request(val url: String, val quality: String, val keyB64: String?)
    private inner class Session(val id: String, val request: Request, val video: RemoteVideo) : Closeable {
        val source = MediaSource(video, mediaClient)
        var input: MediaInputs.Input? = null
        var output: HlsOutput? = null
        var generation = 0L
        var durationMs = 0L
        @Volatile var lastTouchNs: Long = clock()

        fun touch() {
            lastTouchNs = clock()
        }

        override fun close() {
            video.close()
            input?.close()
            output?.close()
        }
    }

    private var endpoint: HttpEndpoint? = null
    private var session: Session? = null
    private var token: String? = null
    private var closed = false
    private var boundAddress = ""
    private var lastFailure: HttpFailure? = null
    private val reaper = timer("relay-expiry").apply {
        scheduleWithFixedDelay({ runCatching { expire() } }, 15, 15, TimeUnit.SECONDS)
    }

    @Synchronized
    internal fun expire() = pruneStaleSessionLocked()

    private fun pruneStaleSessionLocked() {
        val active = session ?: return
        val idleTimedOut = clock() - active.lastTouchNs > SESSION_IDLE_NS
        val failure = active.output?.failure()
        if (idleTimedOut || failure != null) {
            lastFailure = failure ?: HttpFailure(410, "中继会话已过期", "RELAY_EXPIRED")
            session = null
            runCatching { active.close() }
        }
    }

    @Synchronized
    fun start(token: String?, port: Int = requestedPort, host: String? = null) {
        if (closed) throw HttpFailure(503, "中继已关闭")
        if (token == null || !Regex("[A-Za-z0-9_-]{8,128}").matches(token))
            throw HttpFailure(400, "请设置 8 至 128 位中继令牌", "RELAY_TOKEN")
        require(port in 1024..65535 || port == 0 && bindHost != null)
        val hosts = lanHosts()
        val address = bindHost ?: host?.takeIf { it in hosts } ?: if (host == null) hosts.firstOrNull() else null
        if (address == null) throw HttpFailure(409, "请选择可用的局域网网卡", "RELAY_INTERFACE")
        if (endpoint != null) {
            if (this.token != token || endpoint?.port != port || address != boundAddress)
                throw HttpFailure(409, "请停止后再更换中继配置", "RELAY_BUSY")
            return
        }
        val server = HttpEndpoint(address, port, "tv-relay")
        this.token = token
        boundAddress = address
        lastFailure = null
        endpoint = server
        try {
            server.start { handle(it, server) }
        } catch (failure: Exception) {
            stop()
            throw failure
        }
    }

    @Synchronized
    fun stop() {
        endpoint?.close()
        endpoint = null
        token = null
        val active = session
        session = null
        active?.close()
    }

    @Synchronized
    fun status() = json(
        "failure" to lastFailure?.payload(),
        "host" to boundAddress,
        "running" to (endpoint != null),
        "port" to (endpoint?.port ?: requestedPort),
        "url" to endpoint?.let { "http://$boundAddress:${it.port}" }.orEmpty(),
        "hosts" to JSONArray(lanHosts()),
        "relayRunning" to (endpoint != null),
        "relayPort" to (endpoint?.port ?: requestedPort),
        "relayUrl" to endpoint?.let { "http://$boundAddress:${it.port}" }.orEmpty(),
    )

    private fun lanHosts(): List<String> = runCatching {
        val candidates = NetworkInterface.networkInterfaces().toList().asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { nic ->
                val name = nic.name.orEmpty()
                val display = nic.displayName.orEmpty()
                val virtual = nic.isVirtual
                val pointToPoint = runCatching { nic.isPointToPoint }.getOrDefault(false)
                nic.inetAddresses.toList().asSequence()
                    .filterIsInstance<Inet4Address>()
                    .filter { it.isSiteLocalAddress }
                    .map { LanCandidate(it.hostAddress, name, display, virtual, pointToPoint) }
            }
            .toList()
        rankLanHosts(candidates)
    }.getOrDefault(emptyList())

    private fun handle(exchange: HttpExchange, owner: HttpEndpoint) {
        val peer = exchange.remoteAddress.address
        if (!peer.isSiteLocalAddress && !peer.isLoopbackAddress) throw HttpFailure(403, "仅允许局域网客户端")
        val expected = synchronized(this) { token?.takeIf { endpoint === owner } }
            ?: throw HttpFailure(503, "中继已关闭")
        val path = exchange.requestURI.path
        val parts = path.split('/')
        if (parts.size == 4 && parts[1] == "hls") {
            exchange.method("GET", "HEAD")
            serveHls(exchange, parts[2], parts[3])
            return
        }
        // 原生客户端不发送 Origin。
        if (exchange.requestHeaders.containsKey("Origin")) throw HttpFailure(403, "中继仅接受原生客户端")
        if (!matchesToken(expected, exchange.requestHeaders.getFirst("X-Relay-Token"))) {
            throw HttpFailure(401, "伴机令牌不匹配")
        }
        when {
            path == "/health" -> {
                exchange.method("GET")
                val activeSession = synchronized(this) {
                    pruneStaleSessionLocked()
                    session?.let { json("id" to it.id, "generation" to it.generation, "state" to when (it.output?.isAlive()) {
                        true -> "RUNNING"
                        false -> "COMPLETED"
                        null -> "STARTING"
                    }) }
                }
                exchange.reply(json("ffmpegOk" to ffmpegOk(), "session" to activeSession,
                    "failure" to synchronized(this) { lastFailure?.payload() }))
            }
            path == "/session" -> {
                exchange.method("POST")
                open(exchange, owner)
            }
            parts.size == 4 && parts[1] == "session" && parts[3] == "seek" -> {
                exchange.method("POST")
                val body = exchange.jsonBody()
                val offset = body.getDouble("offsetSec")
                require(offset.isFinite() && offset >= 0) { "进度必须为非负秒数" }
                seek(parts[2], offset, if (body.has("generation")) body.getLong("generation") else null)
                exchange.reply(json("ok" to true))
            }
            parts.size == 3 && parts[1] == "session" -> {
                exchange.method("DELETE")
                end(parts[2])
                exchange.reply(json("ok" to true))
            }
            else -> throw HttpFailure(404, "接口不存在")
        }
    }

    private fun open(exchange: HttpExchange, owner: HttpEndpoint) {
        if (!ffmpegOk()) throw HttpFailure(503, "FFmpeg 不可用")
        val body = exchange.jsonBody()
        val url = body.getString("url").toHttpUrlOrNull()
            ?.takeIf { it.username.isEmpty() && it.password.isEmpty() }
            ?: throw HttpFailure(400, "视频地址无效")
        val key = body.optString("keyB64").takeIf(String::isNotBlank)?.let(Base64.getDecoder()::decode)
        require(key == null || key.size in setOf(16, 24, 32)) { "视频密钥长度无效" }
        val request = Request(url.toString(), body.optString("quality"), key?.let(Base64.getEncoder()::encodeToString))
        var existingMatch: Session? = null
        var busyId: String? = null
        val created = synchronized(this) {
            if (endpoint !== owner) throw HttpFailure(503, "中继已停止")
            pruneStaleSessionLocked()
            val active = session
            if (active != null) {
                if (request == active.request && active.output != null) {
                    active.touch()
                    existingMatch = active
                } else {
                    busyId = active.id
                }
                null
            } else {
                lastFailure = null
                Session(newToken(), request, makeVideo(StreamInfo(request.url, key, request.quality))).also { session = it }
            }
        }
        existingMatch?.let {
            exchange.reply(connectionInfo(exchange, it))
            return
        }
        busyId?.let {
            exchange.reply(json("sessionId" to it, "error" to "中继正在使用", "code" to "RELAY_BUSY"), 409)
            return
        }
        val current = checkNotNull(created)
        try {
            val source = current.source
            source.prepare()
            current.durationMs = source.durationMs()
            source.transcodeReady()
            synchronized(this) {
                if (session !== current) throw HttpFailure(404, "会话已关闭")
                current.input = inputs.attach(source)
                current.output = createHls(checkNotNull(current.input).url, 0.0, 0)
            }
            exchange.reply(connectionInfo(exchange, current))
        } catch (failure: Exception) {
            end(current.id)
            throw failure
        }
    }

    private fun connectionInfo(exchange: HttpExchange, active: Session) = json(
        "sessionId" to active.id,
        "hlsUrl" to "http://${exchange.localAddress.address.hostAddress}:${exchange.localAddress.port}/hls/${active.id}/index.m3u8",
    )

    @Synchronized
    private fun seek(id: String, offset: Double, requested: Long?) {
        pruneStaleSessionLocked()
        val active = session?.takeIf { it.id == id } ?: throw HttpFailure(404, "会话已关闭")
        if (active.input == null) throw HttpFailure(409, "会话仍在准备")
        val generation = requested ?: (active.generation + 1)
        if (generation <= active.generation || generation > Long.MAX_VALUE / 1_000_000)
            throw HttpFailure(409, "中继进度请求已过期", "STALE_SEEK")
        val seconds = seekOffset(offset, active.durationMs)
        try {
            active.input?.close()
            val previous = active.output
            active.output = null
            previous?.close()
            val input = inputs.attach(active.source)
            active.input = input
            active.generation = generation
            active.output = createHls(input.url, seconds, generation * 1_000_000)
            active.touch()
        } catch (failure: Exception) {
            lastFailure = bridgeFailure(failure)
            end(id)
            throw failure
        }
    }

    @Synchronized
    private fun end(id: String) {
        val active = session?.takeIf { it.id == id } ?: return
        session = null
        active.close()
    }

    private fun serveHls(exchange: HttpExchange, id: String, file: String) {
        val playlist = file == "index.m3u8"
        if (!playlist && !file.matches(Regex("segment-\\d+\\.ts"))) throw HttpFailure(404, "切片不存在")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(if (playlist) 9 else 0)
        while (true) {
            val output = synchronized(this) {
                pruneStaleSessionLocked()
                session?.takeIf { it.id == id }?.output ?: throw HttpFailure(404, "会话已关闭")
            }
            try {
                Files.newByteChannel(output.directory.resolve(file), java.nio.file.StandardOpenOption.READ,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS).use { channel ->
                    synchronized(this) {
                        if (session?.output !== output) throw HttpFailure(409, "切片已过期", "STALE_SEEK")
                        session?.touch()
                    }
                    val size = channel.size()
                    exchange.responseHeaders.set("Content-Type", if (playlist) "application/vnd.apple.mpegurl" else "video/mp2t")
                    exchange.responseHeaders.set("Content-Length", size.toString())
                    val head = exchange.requestMethod == "HEAD"
                    exchange.sendResponseHeaders(200, if (head) -1 else size)
                    if (!head) java.nio.channels.Channels.newInputStream(channel).copyTo(exchange.responseBody, 32 * 1024)
                    return
                }
            } catch (_: NoSuchFileException) {
                // 首个播放清单仍可能在 FFmpeg 的临时文件中。
            } catch (_: FileSystemException) {
                if (!playlist || System.nanoTime() >= deadline) throw HttpFailure(503, "播放清单正在更新")
            }
            if (!playlist) throw HttpFailure(404, "切片不存在")
            if (System.nanoTime() >= deadline) {
                exchange.responseHeaders.set("Retry-After", "1")
                throw HttpFailure(503, "播放清单仍在生成")
            }
            Thread.sleep(75)
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        reaper.shutdownNow()
        stop()
    }

    internal data class LanCandidate(
        val address: String,
        val name: String,
        val displayName: String,
        val virtual: Boolean = false,
        val pointToPoint: Boolean = false,
    )

    companion object {
        private val VIRTUAL_NIC_PATTERN = Regex(
            """(^|[\s(_\-./])(vethernet|wsl\d*|hyper-v|docker|vmware|vmnet\d*|virtualbox|vbox|virtual|virbr\d*|veth|br-|podman|cni\d*|flannel|tailscale|zerotier|wireguard|wintun|utun\d*|tun\d*(?=$|[\s)_.\-/])|tap\d*(?=$|[\s)_.\-/])|openvpn|vpn|bluetooth|npcap|teredo|isatap|loopback|clash|mihomo)""",
            RegexOption.IGNORE_CASE,
        )

        internal fun isVirtualBridgeSubnet(ipv4: String): Boolean {
            val parts = ipv4.split('.')
            if (parts.size != 4) return false
            val b0 = parts[0].toIntOrNull() ?: return false
            val b1 = parts[1].toIntOrNull() ?: return false
            return b0 == 172 && b1 in 17..31
        }

        internal fun isVirtualNic(candidate: LanCandidate): Boolean =
            candidate.virtual ||
                candidate.pointToPoint ||
                VIRTUAL_NIC_PATTERN.containsMatchIn(candidate.name) ||
                VIRTUAL_NIC_PATTERN.containsMatchIn(candidate.displayName)

        /** 物理 Wi-Fi/以太网局域网网卡优先，将 WSL/Hyper-V/Docker 虚拟网卡及 172.17-31.* 虚拟网桥降权后置。 */
        internal fun rankLanHosts(candidates: List<LanCandidate>): List<String> =
            candidates.withIndex()
                .sortedWith(
                    compareBy<IndexedValue<LanCandidate>>(
                        { (_, c) ->
                            when {
                                isVirtualNic(c) -> 2
                                isVirtualBridgeSubnet(c.address) -> 1
                                else -> 0
                            }
                        },
                        { (_, c) -> if (c.address.startsWith("192.168.")) 0 else 1 },
                        { it.index },
                    ),
                )
                .map { it.value.address }
                .distinct()

        /** TV 只能请求公网媒体，内部回环、局域网和链路本地服务不作为中继素材；使用无短 callTimeout 的流式客户端。 */
        fun mediaHttp(http: OkHttpClient): OkHttpClient = PublicAddressGuard.apply(
            streamingHttpClient(http)
                .newBuilder()
                .followRedirects(false)
                .followSslRedirects(false),
            baseDns = http.dns,
        ).build()

        private val SESSION_IDLE_NS = TimeUnit.MINUTES.toNanos(5)

        fun runHls(ffmpeg: Ffmpeg, base: Path, input: String, offset: Double, firstSegment: Long): HlsOutput {
            val directory = Files.createTempDirectory(base, "relay-${ProcessHandle.current().pid()}-").toAbsolutePath()
            try {
                val job = ffmpeg.hls(input, directory, offset, firstSegment)
                return HlsOutput(directory, job) { job.process.isAlive }
            } catch (failure: Exception) {
                removeHlsDirectory(directory)
                throw failure
            }
        }
    }
}

/** 只回收由本版本命名、进程已退出且内容全是切片的本地目录。 */
internal fun cleanupAbandonedHls(base: Path) {
    val owned = Regex("""relay-(\d+)-\d+""")
    val media = Regex("""(index\.m3u8|segment-\d+\.ts)(\.tmp)?""")
    Files.newDirectoryStream(base).use { entries ->
        for (path in entries) {
            val pid = owned.matchEntire(path.fileName.toString())?.groupValues?.get(1)?.toLongOrNull() ?: continue
            if (ProcessHandle.of(pid).isPresent || !Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue
            runCatching {
                val safe = Files.newDirectoryStream(path).use { files ->
                    files.all { media.matches(it.fileName.toString()) && Files.isRegularFile(it, java.nio.file.LinkOption.NOFOLLOW_LINKS) }
                }
                if (safe) removeHlsDirectory(path)
            }
        }
    }
}
