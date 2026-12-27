// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import com.sun.net.httpserver.HttpExchange
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 桌面端本地封面图片代理与 HEIC/HEIF -> JPEG 实时转码缓存服务。
 * 仅允许已知短剧 CDN 公网域名，拦截内网 IP 与非法重定向，并以 host+path 去重缓存。
 */
internal class CoverProxy(
    dataDir: Path,
    http: OkHttpClient,
    private val convertHeic: (ByteArray) -> ByteArray,
    val token: String = newToken(),
) {
    internal data class CachedCover(val contentType: String, val bytes: ByteArray)

    private val cacheDir = dataDir.resolve("cover-cache")
    internal val coverHttp: OkHttpClient = PublicAddressGuard.apply(
        http.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS),
        baseDns = http.dns,
    ).build()

    private val inFlight = ConcurrentHashMap<String, CompletableFuture<CachedCover>>()
    private val memLock = Any()
    private val memoryCache = object : LinkedHashMap<String, CachedCover>(160, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedCover>?): Boolean = false
    }
    private var memoryBytes = 0L
    private val cleanCounter = java.util.concurrent.atomic.AtomicInteger(0)

    init {
        Files.createDirectories(cacheDir)
    }

    fun serve(exchange: HttpExchange) {
        exchange.method("GET")
        val query = exchange.query()
        if (!matchesToken(token, query["token"])) {
            throw HttpFailure(401, "未授权的图片请求")
        }
        val rawUrl = query["url"]?.trim().orEmpty()
        val parsed = validateUrl(rawUrl)
        val cover = resolveCover(parsed)
        exchange.responseHeaders.set("Content-Type", cover.contentType)
        exchange.responseHeaders.set("Cache-Control", "private, max-age=86400")
        exchange.responseHeaders.set("X-Content-Type-Options", "nosniff")
        exchange.sendResponseHeaders(200, cover.bytes.size.toLong())
        exchange.responseBody.write(cover.bytes)
    }

    internal fun validateUrl(rawUrl: String): HttpUrl {
        if (rawUrl.isBlank() || rawUrl.length > MAX_URL_LENGTH) {
            throw HttpFailure(400, "封面地址无效", "INVALID_COVER_URL")
        }
        val url = rawUrl.toHttpUrlOrNull() ?: throw HttpFailure(400, "封面地址格式错误", "INVALID_COVER_URL")
        if (url.scheme !in setOf("http", "https")) {
            throw HttpFailure(400, "仅支持 HTTP/HTTPS 封面协议", "INVALID_COVER_URL")
        }
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw HttpFailure(400, "封面地址不得包含认证信息", "INVALID_COVER_URL")
        }
        val expectedDefault = if (url.scheme == "https") 443 else 80
        if (url.port != expectedDefault) {
            throw HttpFailure(400, "封面地址端口不被允许", "INVALID_COVER_URL")
        }
        val host = url.host.lowercase()
        if (!isAllowedHost(host)) {
            throw HttpFailure(403, "封面域名不在允许范围内", "DISALLOWED_COVER_HOST")
        }
        return url
    }

    internal fun cacheKey(url: HttpUrl): String {
        val raw = "${url.host.lowercase()}${url.encodedPath}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return HexFormat.of().formatHex(digest)
    }

    private fun resolveCover(url: HttpUrl): CachedCover {
        val key = cacheKey(url)
        getMemory(key)?.let { return it }
        readDiskCache(key)?.let {
            putMemory(key, it)
            return it
        }

        var isOwner = false
        val future = inFlight.computeIfAbsent(key) {
            isOwner = true
            CompletableFuture<CachedCover>()
        }
        if (isOwner) {
            try {
                val loaded = fetchAndConvert(url, key)
                future.complete(loaded)
                return loaded
            } catch (t: Throwable) {
                future.completeExceptionally(t)
                when (t) {
                    is HttpFailure -> throw t
                    is IOException -> throw t
                    is RuntimeException -> throw t
                    else -> throw IOException("封面获取失败", t)
                }
            } finally {
                inFlight.remove(key, future)
            }
        }
        return try {
            future.get(18, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            val cause = e.cause
            when (cause) {
                is HttpFailure -> throw cause
                is IOException -> throw cause
                is RuntimeException -> throw cause
                else -> throw IOException("封面获取失败", cause ?: e)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw java.io.InterruptedIOException("封面请求已取消")
        } catch (e: Exception) {
            throw IOException("封面等待超时", e)
        }
    }

    private fun fetchAndConvert(initialUrl: HttpUrl, key: String): CachedCover {
        var current = initialUrl
        var redirects = 0
        while (true) {
            val req = Request.Builder()
                .url(current)
                .header("Accept", "image/webp,image/jpeg,image/png,image/*;q=0.8,*/*;q=0.5")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36")
                .build()
            coverHttp.newCall(req).execute().use { resp ->
                if (resp.code in setOf(301, 302, 303, 307, 308)) {
                    if (++redirects > 2) throw HttpFailure(502, "封面重定向次数过多", "COVER_REDIRECT")
                    val location = resp.header("Location").orEmpty()
                    val resolved = current.resolve(location)?.toString()
                        ?: throw HttpFailure(502, "封面重定向地址无效", "COVER_REDIRECT")
                    val next = validateUrl(resolved)
                    if (current.scheme == "https" && next.scheme != "https") {
                        throw HttpFailure(502, "拒绝封面非安全降级重定向", "COVER_REDIRECT")
                    }
                    current = next
                    return@use
                }
                if (!resp.isSuccessful) {
                    throw HttpFailure(502, "封面下载失败（HTTP ${resp.code}）", "COVER_UPSTREAM")
                }
                val contentTypeHeader = resp.header("Content-Type").orEmpty().lowercase()
                val bodyStream = resp.body?.byteStream() ?: throw IOException("封面响应为空")
                val rawBytes = bodyStream.readNBytes(MAX_COVER_BYTES + 1)
                if (rawBytes.isEmpty()) throw IOException("封面内容为空")
                if (rawBytes.size > MAX_COVER_BYTES) throw HttpFailure(413, "封面图片过大", "COVER_TOO_LARGE")

                val cover = normalizeCover(rawBytes, contentTypeHeader, current.encodedPath)
                putMemory(key, cover)
                writeDiskCache(key, cover)
                return cover
            }
        }
    }

    internal fun normalizeCover(bytes: ByteArray, contentTypeHeader: String, path: String): CachedCover {
        val detected = detectImageType(bytes)
        if (detected != null) return CachedCover(detected, bytes)

        val looksHeic = isIsoBmff(bytes) ||
            contentTypeHeader.contains("heic") ||
            contentTypeHeader.contains("heif") ||
            path.endsWith(".heic", ignoreCase = true) ||
            path.endsWith(".heif", ignoreCase = true)

        if (looksHeic) {
            val jpeg = convertHeic(bytes)
            if (detectImageType(jpeg) == null) throw IOException("封面转码结果无效")
            return CachedCover("image/jpeg", jpeg)
        }
        throw HttpFailure(415, "不支持的封面图片格式", "UNSUPPORTED_COVER_FORMAT")
    }

    private fun getMemory(key: String): CachedCover? = synchronized(memLock) {
        memoryCache[key]
    }

    private fun putMemory(key: String, cover: CachedCover) = synchronized(memLock) {
        if (cover.bytes.size > MAX_SINGLE_MEMORY_BYTES) return@synchronized
        val prev = memoryCache.remove(key)
        if (prev != null) memoryBytes -= prev.bytes.size
        memoryCache[key] = cover
        memoryBytes += cover.bytes.size
        val it = memoryCache.entries.iterator()
        while ((memoryCache.size > MAX_MEMORY_ENTRIES || memoryBytes > MAX_MEMORY_BYTES) && it.hasNext()) {
            val eldest = it.next()
            memoryBytes -= eldest.value.bytes.size
            it.remove()
        }
    }

    private fun readDiskCache(key: String): CachedCover? {
        for (ext in EXTS) {
            val path = cacheDir.resolve("$key.$ext")
            if (Files.isRegularFile(path)) {
                val bytes = runCatching { Files.readAllBytes(path) }.getOrNull() ?: continue
                val type = detectImageType(bytes)
                if (type != null) return CachedCover(type, bytes)
                runCatching { Files.deleteIfExists(path) }
            }
        }
        return null
    }

    private fun writeDiskCache(key: String, cover: CachedCover) {
        val ext = when (cover.contentType) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            else -> return
        }
        val target = cacheDir.resolve("$key.$ext")
        runCatching {
            val tmp = Files.createTempFile(cacheDir, key, ".tmp")
            try {
                Files.write(tmp, cover.bytes)
                try {
                    Files.move(tmp, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(tmp)
            }
            if (cleanCounter.incrementAndGet() % 32 == 0) {
                pruneDiskCache()
            }
        }
    }

    private fun pruneDiskCache() {
        runCatching {
            val files = Files.list(cacheDir).use { stream ->
                stream.filter { Files.isRegularFile(it) && !it.fileName.toString().endsWith(".tmp") }
                    .map { it to runCatching { Files.getLastModifiedTime(it).toMillis() }.getOrDefault(0L) }
                    .toList()
            }
            if (files.size <= MAX_DISK_FILES) return
            files.sortedBy { it.second }.take(files.size - TARGET_DISK_FILES).forEach { (p, _) ->
                runCatching { Files.deleteIfExists(p) }
            }
        }
    }

    companion object {
        private const val MAX_URL_LENGTH = 2048
        private const val MAX_COVER_BYTES = 8 * 1024 * 1024
        private const val MAX_SINGLE_MEMORY_BYTES = 2 * 1024 * 1024
        private const val MAX_MEMORY_ENTRIES = 160
        private const val MAX_MEMORY_BYTES = 16L * 1024 * 1024
        private const val MAX_DISK_FILES = 600
        private const val TARGET_DISK_FILES = 480
        private val EXTS = listOf("jpg", "webp", "png", "gif")
        private val ALLOWED_SUFFIXES = setOf(
            "fqnovelpic.com",
            "byteimg.com",
            "pstatp.com",
            "snssdk.com",
            "toutiaoimg.com",
            "douyinpic.com",
            "ibytedapm.com",
            "zjcdn.com",
            "amemv.com",
            "bytecdn.cn",
            "novelpic.com",
            "fanqienovel.com",
        )

        internal fun isAllowedHost(host: String): Boolean {
            val clean = host.trim().trimEnd('.').lowercase()
            if (clean.isEmpty() || clean.length > 253 || ':' in clean || clean == "localhost") return false
            val labels = clean.split('.')
            if (labels.size < 2 || labels.all { it.isNotEmpty() && it.all(Char::isDigit) }) return false
            if (!labels.all { label ->
                    label.length in 1..63 &&
                        label.first().isLetterOrDigit() &&
                        label.last().isLetterOrDigit() &&
                        label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }
                }) return false
            return ALLOWED_SUFFIXES.any { clean == it || clean.endsWith(".$it") }
        }

        internal fun isIsoBmff(bytes: ByteArray): Boolean =
            bytes.size >= 12 &&
                bytes[4] == 'f'.code.toByte() &&
                bytes[5] == 't'.code.toByte() &&
                bytes[6] == 'y'.code.toByte() &&
                bytes[7] == 'p'.code.toByte()

        internal fun detectImageType(bytes: ByteArray): String? {
            if (bytes.size >= 3 &&
                (bytes[0].toInt() and 0xFF) == 0xFF &&
                (bytes[1].toInt() and 0xFF) == 0xD8 &&
                (bytes[2].toInt() and 0xFF) == 0xFF
            ) return "image/jpeg"
            if (bytes.size >= 8 &&
                (bytes[0].toInt() and 0xFF) == 0x89 &&
                bytes[1] == 'P'.code.toByte() &&
                bytes[2] == 'N'.code.toByte() &&
                bytes[3] == 'G'.code.toByte()
            ) return "image/png"
            if (bytes.size >= 12 &&
                bytes[0] == 'R'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == 'F'.code.toByte() &&
                bytes[8] == 'W'.code.toByte() &&
                bytes[9] == 'E'.code.toByte() &&
                bytes[10] == 'B'.code.toByte() &&
                bytes[11] == 'P'.code.toByte()
            ) return "image/webp"
            if (bytes.size >= 6 &&
                bytes[0] == 'G'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == '8'.code.toByte()
            ) return "image/gif"
            return null
        }
    }
}
