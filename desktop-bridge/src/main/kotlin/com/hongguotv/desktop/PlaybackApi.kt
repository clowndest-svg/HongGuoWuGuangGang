// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import com.hongguotv.core.ContentRepository
import com.hongguotv.core.canonicalVideoCodec
import com.hongguotv.core.stablePlaybackUrl
import com.hongguotv.core.RequestScope
import java.util.concurrent.TimeUnit
import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.Rendition
import com.hongguotv.core.StreamLadder
import com.hongguotv.core.VideoThumbs
import com.sun.net.httpserver.HttpExchange
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors

/** 管理桌面播放器会话。对外播放 token 与 FFmpeg 内部输入 token 各有独立生命周期。 */
internal class PlaybackApi(
    private val repository: ContentRepository,
    private val inputs: MediaInputs,
    private val ffmpeg: Ffmpeg,
    private val mediaHttp: okhttp3.OkHttpClient = streamingHttpClient(repository.http),
) : Closeable {
    internal class Session(val video: RemoteVideo, http: okhttp3.OkHttpClient? = null) : Closeable {
        val id: String = UUID.randomUUID().toString()
        val token = newToken()
        val source = MediaSource(video, http)
        @Volatile var transcode = false
        @Volatile var durationMs = 0L
        @Volatile var lastActivity = System.nanoTime()
        private var closed = false
        private var generation = -1L
        private var offset = 0.0
        private var job: Ffmpeg.Job? = null
        private var state = "ready"
        private var error: HttpFailure? = null

        @Synchronized
        fun begin(seek: Long = generation + 1, seconds: Double = 0.0, start: () -> Ffmpeg.Job): Ffmpeg.Job {
            if (closed) throw HttpFailure(404, "播放会话已关闭", "SESSION_CLOSED")
            if (seek < generation || (seek == generation && seconds != offset))
                throw HttpFailure(409, "已被新进度替代", "STALE_SEEK")
            generation = seek
            offset = seconds
            state = "starting"
            error = null
            val old = job
            job = null
            try {
                old?.close()
                return start().also { job = it }
            } catch (failure: Exception) {
                state = "failed"
                error = bridgeFailure(failure)
                throw failure
            }
        }

        @Synchronized
        fun streaming(active: Ffmpeg.Job) {
            if (job !== active) throw HttpFailure(409, "转码已取消", "CANCELLED")
            state = "streaming"
        }

        @Synchronized
        fun finish(
            active: Ffmpeg.Job,
            failure: HttpFailure? = if (active.process.isAlive) HttpFailure(409, "转码已取消", "CANCELLED") else active.result(),
        ) {
            if (job === active) {
                job = null
                error = failure
                state = when (failure?.code) {
                    null -> "completed"
                    "CANCELLED" -> "cancelled"
                    else -> "failed"
                }
                lastActivity = System.nanoTime()
            }
            active.close()
        }

        @Synchronized
        fun status(): JSONObject {
            lastActivity = System.nanoTime()
            return json("streamId" to id, "state" to state, "generation" to generation,
                "offsetSec" to offset, "durationMs" to durationMs, "failure" to error?.payload())
        }

        @Synchronized
        override fun close() {
            closed = true
            source.close()
            job?.close()
            job = null
        }
    }

    private val sessions = linkedMapOf<String, Session>()
    @Volatile private var closed = false
    private val reaper = timer("playback-expiry").apply {
        scheduleWithFixedDelay({ expire(System.nanoTime()) }, 1, 1, TimeUnit.MINUTES)
    }

    private data class PrefetchKey(val episodeId: String, val maxQuality: Int, val includeVvc: Boolean)
    private data class PrefetchedLadder(val ladder: StreamLadder, val expiresAtMs: Long)
    private val prefetchedLadders = object : LinkedHashMap<PrefetchKey, PrefetchedLadder>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<PrefetchKey, PrefetchedLadder>?): Boolean = size > 6
    }
    private val inFlightPrefetches = mutableSetOf<PrefetchKey>()
    private val prefetchExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hg-ladder-prefetch").apply { isDaemon = true }
    }

    internal fun hasPrefetched(episodeId: String, maxQuality: Int, includeVvc: Boolean): Boolean =
        synchronized(prefetchedLadders) {
            val entry = prefetchedLadders[PrefetchKey(episodeId, maxQuality, includeVvc)]
            entry != null && System.currentTimeMillis() < entry.expiresAtMs
        }

    private fun takePrefetchedLadder(episodeId: String, maxQuality: Int, includeVvc: Boolean): StreamLadder? =
        synchronized(prefetchedLadders) {
            val entry = prefetchedLadders.remove(PrefetchKey(episodeId, maxQuality, includeVvc)) ?: return null
            if (System.currentTimeMillis() >= entry.expiresAtMs) return null
            entry.ladder
        }

    private fun schedulePrefetch(episodeId: String, preferredQuality: Int, includeVvc: Boolean,
                                 acceptable: (Rendition) -> Boolean) {
        if (closed) return
        val key = PrefetchKey(episodeId, preferredQuality, includeVvc)
        synchronized(prefetchedLadders) {
            val existing = prefetchedLadders[key]
            if (existing != null && System.currentTimeMillis() < existing.expiresAtMs) return
            if (key in inFlightPrefetches || inFlightPrefetches.size >= 4) return
            inFlightPrefetches.add(key)
        }
        val submitted = runCatching {
            prefetchExecutor.execute {
                try {
                    if (closed) return@execute
                    runCatching {
                        val ladder = repository.streamLadderWithCompatibility(
                            episodeId, acceptable = acceptable, preferredQuality = preferredQuality,
                            speculative = true, includeVvc = includeVvc,
                        )
                        synchronized(prefetchedLadders) {
                            if (!closed) {
                                // 单集时长常在 60~150 秒，5 分钟 TTL 保证自动连播下一集必中预取缓存；键含清晰度与 VVC 能力。
                                prefetchedLadders[key] = PrefetchedLadder(ladder, System.currentTimeMillis() + 300_000L)
                            }
                        }
                    }
                } finally {
                    synchronized(prefetchedLadders) { inFlightPrefetches.remove(key) }
                }
            }
        }
        if (submitted.isFailure) {
            synchronized(prefetchedLadders) { inFlightPrefetches.remove(key) }
        }
    }

    internal fun expire(now: Long) {
        val expired = synchronized(this) {
            sessions.values.filter { now - it.lastActivity > TimeUnit.MINUTES.toNanos(30) }
                .also { rows -> rows.forEach { sessions.remove(it.id) } }
        }
        expired.forEach { runCatching { it.close() } }
    }

    /** VVC 必须通过 FFmpeg 处理，即使客户端声明允许任意编码直出。 */
    internal fun requiresTranscode(codec: String, force: Boolean, allowDirect: Boolean, allowDirectHevc: Boolean) =
        force || when (canonicalVideoCodec(codec)) {
            "avc" -> false
            "hevc" -> !(allowDirect || allowDirectHevc)
            else -> true
        }

    fun open(body: JSONObject, port: Int): JSONObject {
        val episodeId = body.id("episodeId")
        val maxQuality = body.optInt("maxQuality", 1080)
        require(maxQuality in 1..4320)
        val force = body.optBoolean("forceTranscode")
        val allowDirect = body.optBoolean("allowDirect")
        val allowDirectHevc = body.optBoolean("allowDirectHevc")
        val avoidVvc = body.optBoolean("avoidVvc", false)
        val nextIds = buildList {
            val arr = body.optJSONArray("nextEpisodeIds")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    if (size >= 2) break
                    val nextId = arr.optString(i).trim()
                    if (nextId.matches(Regex("[0-9]{1,30}")) && nextId != episodeId) add(nextId)
                }
            }
        }
        val probe = ffmpeg.probe
        fun needs(codec: String) = requiresTranscode(codec, force, allowDirect, allowDirectHevc)
        fun compatible(row: Rendition): Boolean {
            val codec = canonicalVideoCodec(row.codec)
            return codec.isBlank() || !needs(codec) || probe.supports(codec)
        }
        val exact = body.optString("exactUrl")
        val includeVvc = probe.supports("vvc")
        val cachedLadder = if (exact.isBlank()) takePrefetchedLadder(episodeId, maxQuality, includeVvc) else null
        var ladder = cachedLadder ?: repository.streamLadderWithCompatibility(
            episodeId, metadataAhead = nextIds, acceptable = ::compatible, preferredQuality = maxQuality,
            includeVvc = includeVvc,
        )
        var usedPrefetch = cachedLadder != null
        while (true) {
            val alternatives = (ladder.qualityUpgrades + ladder.renditions).filter(::compatible)
                .distinctBy { stablePlaybackUrl(it.url) }
            if (alternatives.isEmpty()) {
                if (usedPrefetch && exact.isBlank()) {
                    usedPrefetch = false
                    ladder = repository.streamLadderWithCompatibility(
                        episodeId, metadataAhead = nextIds, acceptable = ::compatible, preferredQuality = maxQuality,
                        includeVvc = includeVvc,
                    )
                    continue
                }
                throw HttpFailure(503, "当前画质缺少可用解码器，请切换画质", "FFMPEG_UNAVAILABLE")
            }
            val within = alternatives.filter { it.quality <= maxQuality }
            val candidates = if (exact.isNotBlank()) {
                val key = stablePlaybackUrl(exact)
                val match = within.firstOrNull { stablePlaybackUrl(it.url) == key || it.backupUrl?.let(::stablePlaybackUrl) == key }
                    ?: within.firstOrNull { it.quality == maxQuality && body.has("codec") && body.has("bitrate") &&
                        canonicalVideoCodec(it.codec) == canonicalVideoCodec(body.optString("codec")) &&
                        it.bitrate == body.optInt("bitrate") }
                    ?: throw HttpFailure(410, "指定的播放地址已失效，请重新选择", "SOURCE_EXPIRED")
                val backup = match.backupUrl
                listOf(if (backup != null && stablePlaybackUrl(backup) == key) match.copy(url = backup, backupUrl = match.url) else match)
            } else {
                val pool = within.ifEmpty {
                    val lowest = alternatives.minOf { it.quality }
                    alternatives.filter { it.quality == lowest }
                }
                val filteredPool = if (avoidVvc) pool.filter { canonicalVideoCodec(it.codec) != "vvc" }.ifEmpty { pool } else pool
                filteredPool.sortedWith(
                    compareByDescending<Rendition> { it.quality }
                        .thenBy { canonicalVideoCodec(it.codec) == "vvc" }
                        .thenBy { needs(it.codec) }
                        .thenByDescending { it.bitrate },
                ).take(4)
            }
            var last: HttpFailure? = null
            for (selected in candidates) {
                RequestScope.ensureActive()
                var evicted: Session? = null
                val session = synchronized(this) {
                    if (closed) throw HttpFailure(503, "播放服务已关闭")
                    if (sessions.size >= 24) {
                        val oldest = sessions.values.minByOrNull { it.lastActivity }
                        if (oldest != null) {
                            sessions.remove(oldest.id)
                            evicted = oldest
                        }
                    }
                    Session(RemoteVideo(mediaHttp, selected.toStreamInfo()), mediaHttp).also { sessions[it.id] = it }
                }
                evicted?.let { runCatching { it.close() } }
                try {
                    val tracks = session.source.prepare()
                    val codec = tracks.first().fourcc
                    session.transcode = tracks.any { needs(it.fourcc) } || canonicalVideoCodec(selected.codec) == "vvc"
                    if (session.transcode) {
                        if (tracks.any { !probe.supports(canonicalVideoCodec(it.fourcc)) })
                            throw HttpFailure(503, "FFmpeg 未提供所需解码器", "FFMPEG_UNAVAILABLE")
                        session.source.transcodeReady()
                    }
                    session.durationMs = session.source.durationMs()
                    val resource = if (session.transcode) "transcode.mp4" else "mp4"
                    val playUrl = "http://127.0.0.1:$port/api/stream/${session.id}/$resource?token=${session.token}"
                    RequestScope.ensureActive()
                    nextIds.take(2).forEach { schedulePrefetch(it, maxQuality, includeVvc, ::compatible) }
                    return json(
                        "streamId" to session.id, "episodeId" to episodeId, "playUrl" to playUrl,
                        "transcode" to session.transcode, "transcoded" to session.transcode,
                        "mode" to if (session.transcode) "transcode" else "direct",
                        "quality" to selected.quality, "codec" to selected.codec.ifBlank { codec },
                        "sourceCodec" to codec, "bitrate" to selected.bitrate,
                        "tracks" to JSONArray(tracks.map { json("fourcc" to it.fourcc, "width" to it.width,
                            "height" to it.height, "codecs" to it.codecs) }),
                        // Core 暂无外置字幕描述，4B 可在原片绝对时间轴上叠加用户选择的 WebVTT。
                        "subtitles" to JSONArray(), "durationMs" to session.durationMs,
                        "activeTier" to tierJson(selected, session.transcode),
                        "tiers" to JSONArray(alternatives.map { tierJson(it, if (it == selected) session.transcode else needs(it.codec)) }),
                        "thumbs" to ladder.thumbs?.let(::thumbJson), "fullHdUnverified" to ladder.fullHdUnverified,
                    )
                } catch (failure: Exception) {
                    end(session.id)
                    if (failure !is IOException && failure !is HttpFailure) throw failure
                    RequestScope.ensureActive()
                    last = bridgeFailure(failure)
                }
            }
            if (usedPrefetch && exact.isBlank()) {
                usedPrefetch = false
                ladder = repository.streamLadderWithCompatibility(
                    episodeId, metadataAhead = nextIds, acceptable = ::compatible, preferredQuality = maxQuality,
                    includeVvc = includeVvc,
                )
                continue
            }
            throw last ?: HttpFailure(404, "当前画质没有可用的播放源", "NO_SOURCE")
        }
    }

    private fun find(id: String) = synchronized(this) { sessions[id] }
        ?: throw HttpFailure(404, "播放会话已关闭", "SESSION_CLOSED")

    fun status(id: String) = find(id).status()

    fun serve(exchange: HttpExchange) {
        val route = exchange.requestURI.path.split('/')
        if (route.size != 5) throw HttpFailure(404, "播放接口不存在")
        val session = find(route[3])
        if (!matchesToken(session.token, exchange.query()["token"])) throw HttpFailure(401, "播放令牌无效")
        session.lastActivity = System.nanoTime()
        when {
            route[4] == "mp4" && !session.transcode -> session.source.respond(exchange) {
                session.lastActivity = System.nanoTime()
                true
            }
            route[4] == "transcode.mp4" && session.transcode -> transcode(exchange, session)
            else -> throw HttpFailure(404, "播放接口不存在")
        }
    }

    private fun transcode(exchange: HttpExchange, session: Session) {
        exchange.method("GET", "HEAD")
        val query = exchange.query()
        val offset = seekOffset((query["offsetSec"] ?: "0").toDoubleOrNull() ?: Double.NaN, session.durationMs)
        val generation = query["_seek"]?.let { raw ->
            raw.toLongOrNull()?.takeIf { it >= 0 } ?: throw HttpFailure(400, "转码进度序号无效")
        } ?: 0L
        exchange.responseHeaders.set("Content-Type", "video/mp4")
        exchange.responseHeaders.set("X-Offset-Sec", offset.toString())
        if (exchange.requestMethod == "HEAD") {
            exchange.sendResponseHeaders(200, -1)
            return
        }
        inputs.attach(session.source).use { input ->
            val job = session.begin(generation, offset) {
                ffmpeg.mp4(input.url, offset).also { running ->
                    running.process.onExit().thenRun { input.close() }
                }
            }
            var failure: HttpFailure? = null
            try {
                val result = job.process.inputStream
                val prefix = firstFragment(result)
                job.activity()
                session.streaming(job)
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.write(prefix)
                exchange.responseBody.flush()
                var sentBytes = prefix.size.toLong()
                var pendingFlush = 0
                val chunk = ByteArray(128 * 1024)
                while (true) {
                    val count = result.read(chunk)
                    if (count < 0) break
                    job.activity()
                    session.lastActivity = System.nanoTime()
                    job.setClientWriting(true)
                    try {
                        exchange.responseBody.write(chunk, 0, count)
                        sentBytes += count
                        pendingFlush += count
                        // 首段 512KB 内即时冲刷加快起播；后续按 64KB 有界阈值或 <4KB 小尾包即时冲刷避免滞留。
                        if (sentBytes < 512 * 1024L || pendingFlush >= 64 * 1024 || count < 4096) {
                            exchange.responseBody.flush()
                            pendingFlush = 0
                        }
                    } finally {
                        job.setClientWriting(false)
                    }
                }
                exchange.responseBody.flush()
                job.result(session.durationMs - (offset * 1000).toLong())?.let { throw it }
            } catch (error: Exception) {
                val cause = when {
                    error is HttpFailure && error.code != "FFMPEG_FRAGMENT" -> error
                    error is IOException && job.process.isAlive && exchange.responseCode >= 0 ->
                        HttpFailure(409, "播放连接已断开", "CANCELLED")
                    else -> job.result() ?: bridgeFailure(error)
                }
                failure = cause
                throw cause
            } finally {
                session.finish(job, failure)
            }
        }
    }

    fun end(id: String) {
        synchronized(this) { sessions.remove(id) }?.close()
    }

    override fun close() {
        reaper.shutdownNow()
        prefetchExecutor.shutdownNow()
        synchronized(prefetchedLadders) {
            prefetchedLadders.clear()
            inFlightPrefetches.clear()
        }
        val remaining = synchronized(this) {
            closed = true
            sessions.values.toList().also { sessions.clear() }
        }
        remaining.forEach { runCatching { it.close() } }
    }

    private fun tierJson(row: Rendition, requiresTranscode: Boolean): JSONObject {
        val q = if (row.quality > 0) "${row.quality}P" else "自动"
        val lower = canonicalVideoCodec(row.codec)
        val codecLabel = when {
            lower == "avc" -> "H.264"
            lower == "hevc" -> "HEVC"
            lower == "vvc" -> "ByteVC2/VVC"
            else -> row.codec.uppercase().ifBlank { "未知" }
        }
        val mbps = if (row.bitrate > 0) " · ${"%.1f".format(row.bitrate / 1_000_000.0)} Mbps" else ""
        return json(
            "quality" to row.quality, "codec" to row.codec, "width" to (row.width ?: 0), "height" to (row.height ?: 0),
            "url" to row.url, "backupUrl" to row.backupUrl, "bitrate" to row.bitrate,
            "label" to "$q · $codecLabel$mbps",
            "requiresTranscode" to requiresTranscode, "mode" to if (requiresTranscode) "transcode" else "direct",
        )
    }

    private fun thumbJson(thumbs: VideoThumbs) = json(
        "urls" to JSONArray(thumbs.urls), "count" to thumbs.count, "cols" to thumbs.cols, "rows" to thumbs.rows,
        "cellWidth" to thumbs.cellWidth, "cellHeight" to thumbs.cellHeight, "interval" to thumbs.interval,
    )
}

/** 保留最后半秒内的有效定位，只为末帧留下最少的解码时间。 */
internal fun seekOffset(requested: Double, durationMs: Long): Double {
    require(requested.isFinite() && requested in 0.0..86400.0)
    return if (durationMs > 0) minOf(requested, (durationMs - 100).coerceAtLeast(0) / 1000.0) else requested
}
