// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.VideoTracks
import java.io.IOException
import com.sun.net.httpserver.HttpExchange
import java.io.Closeable
import java.io.EOFException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/** 保持一次 RemoteVideo 采样表解析，支持并发的、互相独立的字节范围。 */
internal class MediaSource(
    private val video: RemoteVideo,
    private val http: okhttp3.OkHttpClient? = null,
    private val preparedPatches: List<MoovCodecBridge.Patch>? = null,
) : Closeable {
    val length get() = video.total
    private val codecPatches by lazy { preparedPatches ?: MoovCodecBridge.locate(length, ::read) }

    /** 复用已验证的索引，给每代转码独立的上游请求集合。关闭旧输入不会取消新 Seek。 */
    fun forInput(): MediaSource {
        val client = http ?: return this
        val streamClient = if (client.callTimeoutMillis > 0) streamingHttpClient(client) else client
        val prepared = video.preparedSource() ?: throw HttpFailure(410, "播放会话已关闭", "SESSION_CLOSED")
        return MediaSource(prepared.open(streamClient), streamClient, codecPatches)
    }

    fun read(start: Long, count: Int): ByteArray {
        val bytes = ByteArray(count)
        var copied = 0
        while (copied < count) {
            val part = video.read(start + copied, minOf(count - copied, 1024 * 1024))
            if (part.isEmpty()) throw EOFException("视频分段意外结束")
            part.copyInto(bytes, copied)
            copied += part.size
        }
        return bytes
    }

    /** 只读盒头和 mvhd 的时间字段，跳过 mdat；时长未知不影响起播。 */
    fun durationMs(): Long = runCatching {
        val moov = findBox("moov", 0, length) ?: return 0L
        val mvhd = findBox("mvhd", moov.first, moov.last + 1) ?: return 0L
        val data = ByteBuffer.wrap(read(mvhd.first, minOf(32L, mvhd.last + 1 - mvhd.first).toInt()))
        val version = data.get(0).toInt()
        if (version !in 0..1 || data.limit() < (if (version == 0) 20 else 32)) return 0L
        data.position(if (version == 0) 12 else 20)
        val scale = Integer.toUnsignedLong(data.int)
        val ticks = if (version == 0) Integer.toUnsignedLong(data.int) else data.long
        if (scale == 0L || ticks <= 0L || (version == 0 && ticks == 0xffffffffL)) return 0L
        // 先拆分整秒和余数，避免长视频的时间戳乘 1000 后溢出。
        Math.addExact(Math.multiplyExact(ticks / scale, 1000L), ticks % scale * 1000L / scale)
    }.getOrDefault(0L)

    private fun findBox(type: String, start: Long, end: Long): LongRange? {
        var pos = start
        // 限制异常文件触发的远端读取次数。
        repeat(256) {
            val remaining = end - pos
            if (remaining < 8) return null
            val header = ByteBuffer.wrap(read(pos, minOf(16L, remaining).toInt()))
            val size32 = Integer.toUnsignedLong(header.int)
            val headerSize = if (size32 == 1L) 16 else 8
            val size = when (size32) {
                0L -> remaining
                1L -> if (remaining >= 16) header.getLong(8) else return null
                else -> size32
            }
            if (size < headerSize || size > remaining) return null
            if (String(header.array(), 4, 4, Charsets.US_ASCII) == type) {
                return pos + headerSize until pos + size
            }
            pos += size
        }
        return null
    }

    /** 由 Core 在解密后展开所有轨道及样本描述，桌面只允许已知的视频类型。 */
    fun prepare(): List<VideoTracks.Track> {
        val tracks = video.prepare().videoTracks()
        if (tracks.isEmpty() || tracks.any { it.fourcc !in setOf("avc1", "avc3", "hvc1", "hev1", "bvc2", "vvc1", "vvi1") })
            throw HttpFailure(422, "缺少可识别的视频轨道，请切换清晰度", "UNSUPPORTED_TRACK")
        return tracks
    }

    fun transcodeReady() {
        try {
            codecPatches
        } catch (_: IOException) {
            throw HttpFailure(422, "转码索引或 ByteVC2 配置无效", "INVALID_INDEX")
        }
    }

    fun respond(exchange: HttpExchange, patchCodec: Boolean = false, active: () -> Boolean = { true }) {
        exchange.method("GET", "HEAD")
        val headers = exchange.responseHeaders
        headers.set("Accept-Ranges", "bytes")
        headers.set("Content-Type", "video/mp4")
        val range = exchange.requestHeaders.getFirst("Range")
        val interval = if ((exchange.requestHeaders["Range"]?.size ?: 0) > 1) null
            else if (range == null) 0L until length else byteRange(range, length)
        if (interval == null) {
            headers.set("Content-Range", "bytes */$length")
            exchange.sendResponseHeaders(416, -1)
            return
        }
        val status = if (range == null) 200 else 206
        if (status == 206) headers.set("Content-Range", "bytes ${interval.first}-${interval.last}/$length")
        val count = interval.last - interval.first + 1
        if (exchange.requestMethod == "HEAD" || count == 0L) {
            headers.set("Content-Length", count.toString())
            exchange.sendResponseHeaders(status, -1)
            return
        }
        val patches = if (patchCodec) codecPatches else emptyList()
        // 等待首段校验成功再提交 206，过期地址仍能返回结构化错误。
        fun send(data: ByteArray, size: Int) {
            if (exchange.responseCode < 0) exchange.sendResponseHeaders(status, count)
            exchange.responseBody.write(data, 0, size)
        }
        var offset = interval.first
        val buffer = ByteArray(64 * 1024)
        var pendingFlush = 0
        while (offset <= interval.last && active()) {
            val size = minOf(512 * 1024L, interval.last - offset + 1).toInt()
            val cached = minOf(size, video.cachedBytes(offset), buffer.size)
            if (cached > 0) {
                val part = video.read(offset, cached)
                send(MoovCodecBridge.apply(part, offset, patches), part.size)
                offset += cached
                pendingFlush += part.size
                if (pendingFlush >= 64 * 1024 || part.size < 4096) {
                    exchange.responseBody.flush()
                    pendingFlush = 0
                }
                continue
            }
            var remaining = size
            var retriedIdle = false
            while (remaining > 0 && active()) {
                try {
                    video.openRead(offset, remaining).use { input ->
                        while (remaining > 0 && active()) {
                            val n = input.read(buffer, 0, minOf(remaining, buffer.size))
                            if (n <= 0) throw EOFException("视频分段截断")
                            send(MoovCodecBridge.apply(buffer, offset, patches, n), n)
                            offset += n
                            remaining -= n
                            pendingFlush += n
                            if (pendingFlush >= 64 * 1024 || n < 4096) {
                                exchange.responseBody.flush()
                                pendingFlush = 0
                            }
                        }
                    }
                } catch (failure: IOException) {
                    val canReconnect = !retriedIdle &&
                        exchange.responseCode >= 0 &&
                        active() &&
                        failure !is RemoteVideo.RangeHttpFailure &&
                        (failure is EOFException ||
                            failure is java.net.SocketException ||
                            failure is java.net.SocketTimeoutException)
                    if (!canReconnect) throw failure
                    retriedIdle = true
                }
            }
        }
        if (exchange.responseCode >= 0) {
            exchange.responseBody.flush()
        } else if (!active()) {
            throw HttpFailure(409, "流已关闭", "CANCELLED")
        }
    }

    override fun close() = video.close()
}

private val rangePattern = Regex("bytes=(\\d*)-(\\d*)", RegexOption.IGNORE_CASE)

private fun byteRange(value: String, total: Long): LongRange? {
    val (left, right) = rangePattern.matchEntire(value.trim())?.destructured ?: return null
    if (total <= 0) return null
    if (left.isEmpty()) {
        val suffix = right.toLongOrNull()?.takeIf { it > 0 } ?: return null
        return (total - minOf(suffix, total)) until total
    }
    val start = left.toLongOrNull()?.takeIf { it < total } ?: return null
    val end = if (right.isEmpty()) total - 1 else right.toLongOrNull()?.coerceAtMost(total - 1) ?: return null
    return (start..end).takeUnless { it.isEmpty() }
}

/** FFmpeg 通过私有回环地址读取可 seek 的明文 MP4，外部接口无法访问此地址。 */
internal class MediaInputs : Closeable {
    private val sources = ConcurrentHashMap<String, Input>()
    private val endpoint = HttpEndpoint("127.0.0.1", 0, "ffmpeg-input")
    private var closed = false

    init {
        endpoint.start { exchange ->
            val id = exchange.requestURI.path.removePrefix("/")
            val input = sources[id]
                ?: throw HttpFailure(404, "流已关闭")
            input.source.respond(exchange, patchCodec = true) { sources[id] === input }
        }
    }

    @Synchronized
    fun attach(source: MediaSource): Input {
        check(!closed)
        val id = newToken()
        val reader = source.forInput()
        return Input("http://127.0.0.1:${endpoint.port}/$id", id, reader, reader !== source).also { sources[id] = it }
    }

    inner class Input(val url: String, private val id: String, val source: MediaSource,
                      private val ownsSource: Boolean) : Closeable {
        override fun close() {
            if (sources.remove(id, this) && ownsSource) source.close()
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        sources.values.toList().forEach { it.close() }
        endpoint.close()
    }
}
