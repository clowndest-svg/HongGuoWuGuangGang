// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** 仅允许解析公网地址，拦截环回、私有局域网、链路本地与多播地址，防止封面代理 SSRF。 */
internal class PublicCoverDns(private val delegate: Dns = Dns.SYSTEM) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val resolved = delegate.lookup(hostname)
        if (resolved.isEmpty()) throw UnknownHostException("无法解析封面主机")
        if (resolved.any { !isPublicAddress(it) }) {
            throw UnknownHostException("禁止访问局域网或本机封面地址")
        }
        return resolved
    }

    companion object {
        internal fun isPublicAddress(address: InetAddress): Boolean {
            if (address.isAnyLocalAddress ||
                address.isLoopbackAddress ||
                address.isLinkLocalAddress ||
                address.isSiteLocalAddress ||
                address.isMulticastAddress
            ) return false
            val bytes = address.address
            if (bytes.size == 4) {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                if (b0 == 0 || b0 == 10 || b0 == 127) return false
                if (b0 == 100 && b1 in 64..127) return false
                if (b0 == 169 && b1 == 254) return false
                if (b0 == 172 && b1 in 16..31) return false
                if (b0 == 192 && b1 == 168) return false
                if (b0 >= 224) return false
            } else if (bytes.size == 16) {
                val b0 = bytes[0].toInt() and 0xFF
                if ((b0 and 0xFE) == 0xFC) return false
                val isV4Mapped = (0..9).all { bytes[it].toInt() == 0 } &&
                    (bytes[10].toInt() and 0xFF) == 0xFF &&
                    (bytes[11].toInt() and 0xFF) == 0xFF
                if (isV4Mapped) {
                    val v4 = InetAddress.getByAddress(bytes.copyOfRange(12, 16))
                    return isPublicAddress(v4)
                }
            }
            return true
        }

        internal fun isBlockedHostLiteral(host: String): Boolean {
            val normalized = host.trim().trim('[', ']').lowercase()
            if (normalized.isEmpty() || normalized == "localhost" || normalized.endsWith(".localhost")) {
                return true
            }
            val looksNumeric =
                normalized.contains(':') ||
                    normalized.all { it in '0'..'9' || it == '.' }
            if (!looksNumeric) return false
            val parsed = runCatching { InetAddress.getByName(normalized) }.getOrNull() ?: return true
            return !isPublicAddress(parsed)
        }
    }
}

/** Session-local thumbnails, read on a phone worker, never on the television UI thread. */
internal class PhoneCoverLoader(http: OkHttpClient) {
    companion object {
        internal const val MAX_BODY_BYTES = 4 * 1024 * 1024
    }

    // 会话独占 Dispatcher/ConnectionPool，严禁 cancelAll() 影响主应用全局 OkHttpClient；
    // 禁用自动重定向并强制公网 DNS 校验，防止 302 或 DNS 重绑定打向内网/回环。
    private val client: OkHttpClient =
        http.newBuilder()
            .dispatcher(Dispatcher())
            .connectionPool(ConnectionPool(1, 30, TimeUnit.SECONDS))
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(PublicCoverDns(http.dns))
            .build()

    @Volatile private var closed = false
    private val cache = linkedMapOf<String, String>()

    fun load(url: String): String {
        check(!closed)
        if (url.isBlank()) return ""
        val parsed = url.toHttpUrlOrNull() ?: throw IllegalArgumentException("封面地址无效")
        require(parsed.scheme == "http" || parsed.scheme == "https") { "封面协议无效" }
        require(parsed.username.isEmpty() && parsed.password.isEmpty()) { "封面地址不允许凭据" }
        require(!PublicCoverDns.isBlockedHostLiteral(parsed.host)) { "禁止访问局域网或本机封面地址" }
        synchronized(cache) { cache[url] }?.let { return it }
        val bytes = client.newCall(Request.Builder().url(parsed).build()).execute().use { response ->
            check(!response.isRedirect && response.isSuccessful) { "封面读取失败" }
            val body = response.body ?: error("封面为空")
            require(body.contentLength() <= MAX_BODY_BYTES) { "封面过大" }
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            body.byteStream().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    require(out.size() + n <= MAX_BODY_BYTES) { "封面过大" }
                    out.write(buffer, 0, n)
                }
            }
            out.toByteArray()
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "封面格式无法识别" }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 480) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample }) ?: error("封面解码失败")
        val out = ByteArrayOutputStream()
        try { check(decoded.compress(Bitmap.CompressFormat.JPEG, 80, out)) }
        finally { decoded.recycle() }
        require(out.size() <= 160 * 1024) { "缩略图过大" }
        val image = "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        synchronized(cache) {
            check(!closed)
            cache[url] = image
            while (cache.size > 16) cache.remove(cache.keys.first())
        }
        return image
    }

    fun close() {
        closed = true
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
        synchronized(cache) { cache.clear() }
    }
}
