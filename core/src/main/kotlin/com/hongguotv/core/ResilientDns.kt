// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject

/**
 * 系统 DNS 优先、失败时自动回退至阿里/腾讯纯 IP 公共 DoH JSON 接口的弹性解析器。
 * 仅对合法公网域名触发兜底，并严格过滤回环/内网/保留地址，防止内网域名泄露与 DNS 重绑定风险。
 */
class ResilientDns(
    private val systemDns: Dns = Dns.SYSTEM,
    private val dohHttp: OkHttpClient = defaultDohClient(),
    private val endpoints: List<String> = DEFAULT_ENDPOINTS,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : Dns {
    private data class CacheEntry(val addresses: List<InetAddress>, val expiresAtMs: Long)
    private data class DohResult(val status: Int, val addresses: List<InetAddress>, val minTtlSec: Long)
    private class InFlight {
        val done = CountDownLatch(1)
        @Volatile var addresses: List<InetAddress>? = null
        @Volatile var errors: List<Throwable> = emptyList()
    }

    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val inFlight = ConcurrentHashMap<String, InFlight>()

    override fun lookup(hostname: String): List<InetAddress> {
        val normalized = hostname.trim().trimEnd('.').lowercase(Locale.ROOT)
        val publicDomain = isPublicDomain(normalized)
        val primaryFailure = try {
            val resolved = systemDns.lookup(hostname)
            if (resolved.isNotEmpty()) {
                if (!publicDomain || !isPoisonedSystemResult(resolved)) return resolved
                UnknownHostException("System DNS returned loopback/unspecified address for $hostname")
            } else {
                UnknownHostException(hostname)
            }
        } catch (e: UnknownHostException) {
            e
        }

        if (!publicDomain) throw primaryFailure

        val now = clockMs()
        cache[normalized]?.let { entry ->
            if (now < entry.expiresAtMs) return entry.addresses
            cache.remove(normalized, entry)
        }

        val mine = InFlight()
        val existing = inFlight.putIfAbsent(normalized, mine)
        if (existing != null) {
            try {
                existing.done.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw primaryFailure
            }
            existing.addresses?.let { return it }
            for (error in existing.errors) primaryFailure.addSuppressed(error)
            throw primaryFailure
        }

        try {
            val recheckNow = clockMs()
            cache[normalized]?.let { entry ->
                if (recheckNow < entry.expiresAtMs) {
                    mine.addresses = entry.addresses
                    return entry.addresses
                }
                cache.remove(normalized, entry)
            }

            val fallbackErrors = mutableListOf<Throwable>()
            for (endpoint in endpoints) {
                if (Thread.currentThread().isInterrupted) break
                try {
                    val ipv4 = queryEndpoint(endpoint, normalized, TYPE_A)
                    val resolved = if (ipv4 != null && ipv4.addresses.isNotEmpty()) {
                        ipv4
                    } else if (ipv4 != null && ipv4.status == 0) {
                        queryEndpoint(endpoint, normalized, TYPE_AAAA)
                    } else {
                        null
                    }
                    if (resolved != null && resolved.addresses.isNotEmpty()) {
                        cacheResolved(normalized, resolved.addresses, resolved.minTtlSec, clockMs())
                        mine.addresses = resolved.addresses
                        return resolved.addresses
                    }
                } catch (e: Exception) {
                    if (Thread.currentThread().isInterrupted) break
                    fallbackErrors += e
                }
            }

            mine.errors = fallbackErrors
            for (error in fallbackErrors) primaryFailure.addSuppressed(error)
            throw primaryFailure
        } finally {
            inFlight.remove(normalized, mine)
            mine.done.countDown()
        }
    }

    private fun cacheResolved(host: String, addresses: List<InetAddress>, minTtlSec: Long, nowMs: Long) {
        val ttlMs = minTtlSec.coerceIn(30L, 300L) * 1000L
        if (cache.size >= MAX_CACHE_ENTRIES) {
            val iterator = cache.entries.iterator()
            while (iterator.hasNext()) {
                if (nowMs >= iterator.next().value.expiresAtMs) iterator.remove()
            }
            if (cache.size >= MAX_CACHE_ENTRIES) cache.keys.firstOrNull()?.let { cache.remove(it) }
        }
        cache[host] = CacheEntry(addresses, nowMs + ttlMs)
    }

    private fun queryEndpoint(endpoint: String, host: String, recordType: Int): DohResult? {
        val url = "$endpoint?name=${URLEncoder.encode(host, "UTF-8")}&type=$recordType"
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-json")
            .header("Cache-Control", "no-cache")
            .build()
        dohHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("DoH HTTP ${resp.code}")
            val body = resp.body?.byteStream()?.use { readBoundedUtf8(it, MAX_RESPONSE_BYTES) } ?: return null
            val json = try {
                JSONObject(body)
            } catch (e: JSONException) {
                throw IOException("DoH response is not valid JSON", e)
            }
            val status = json.optInt("Status", -1)
            if (status != 0) return DohResult(status, emptyList(), 60L)
            val answers = json.optJSONArray("Answer") ?: return DohResult(0, emptyList(), 60L)
            val ips = ArrayList<InetAddress>(answers.length())
            var minTtl = Long.MAX_VALUE
            for (i in 0 until answers.length()) {
                val ans = answers.optJSONObject(i) ?: continue
                if (ans.optInt("type", -1) != recordType) continue
                val data = ans.optString("data").trim()
                val raw = when (recordType) {
                    TYPE_A -> parseIpv4Bytes(data)
                    TYPE_AAAA -> parseIpv6Bytes(data)?.takeIf(::isPublicIpv6)
                    else -> null
                } ?: continue
                val addr = runCatching { InetAddress.getByAddress(host, raw) }.getOrNull() ?: continue
                if (!isPublicRoutableAddress(addr)) continue
                ips += addr
                val ttl = ans.optLong("TTL", 60L).coerceAtLeast(1L)
                if (ttl < minTtl) minTtl = ttl
            }
            return DohResult(0, ips, if (minTtl == Long.MAX_VALUE) 60L else minTtl)
        }
    }

    companion object {
        private const val TYPE_A = 1
        private const val TYPE_AAAA = 28
        private const val MAX_RESPONSE_BYTES = 64 * 1024
        private const val MAX_CACHE_ENTRIES = 128

        val DEFAULT_ENDPOINTS = listOf(
            "https://223.5.5.5/resolve",
            "https://1.12.12.12/resolve",
            "https://223.6.6.6/resolve",
        )

        val shared: ResilientDns by lazy { ResilientDns() }

        private val dohThreadId = AtomicInteger(0)

        private fun defaultDohClient(): OkHttpClient {
            val executor = ThreadPoolExecutor(
                0,
                Integer.MAX_VALUE,
                60L,
                TimeUnit.SECONDS,
                SynchronousQueue(),
            ) { runnable ->
                Thread(runnable, "hg-doh-${dohThreadId.incrementAndGet()}").apply { isDaemon = true }
            }
            return OkHttpClient.Builder()
                .dispatcher(Dispatcher(executor))
                .dns(Dns.SYSTEM)
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .callTimeout(4, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        }

        internal fun isPoisonedSystemResult(addresses: List<InetAddress>): Boolean =
            addresses.isNotEmpty() && addresses.all { it.isAnyLocalAddress || it.isLoopbackAddress }

        private val LOCAL_SUFFIXES = listOf(
            ".local", ".lan", ".internal", ".arpa", ".home",
            ".corp", ".localhost", ".test", ".invalid", ".example", ".localdomain",
        )

        internal fun isPublicDomain(host: String): Boolean {
            if (host.isBlank() || host.length > 253 || ':' in host) return false
            if (host == "localhost" || LOCAL_SUFFIXES.any { host.endsWith(it) }) return false
            val labels = host.split('.')
            if (labels.size < 2) return false
            if (labels.all { label -> label.isNotEmpty() && label.all(Char::isDigit) }) return false
            return labels.all { label ->
                label.length in 1..63 &&
                    label.first().isLetterOrDigit() &&
                    label.last().isLetterOrDigit() &&
                    label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }
            }
        }

        internal fun parseIpv4Bytes(text: String): ByteArray? {
            val parts = text.split('.')
            if (parts.size != 4) return null
            val out = ByteArray(4)
            for (i in 0 until 4) {
                val p = parts[i]
                if (p.isEmpty() || p.length > 3 || !p.all(Char::isDigit)) return null
                if (p.length > 1 && p.startsWith('0')) return null
                val value = p.toIntOrNull() ?: return null
                if (value !in 0..255) return null
                out[i] = value.toByte()
            }
            return out
        }

        internal fun parseIpv6Bytes(text: String): ByteArray? {
            val raw = text.trim()
            if (raw.isEmpty() || '%' in raw) return null
            val doubleColon = raw.indexOf("::")
            if (doubleColon >= 0 && raw.indexOf("::", doubleColon + 2) >= 0) return null
            val leftPart: List<String>
            val rightPart: List<String>
            if (doubleColon >= 0) {
                val leftStr = raw.substring(0, doubleColon)
                val rightStr = raw.substring(doubleColon + 2)
                leftPart = if (leftStr.isEmpty()) emptyList() else leftStr.split(':')
                rightPart = if (rightStr.isEmpty()) emptyList() else rightStr.split(':')
            } else {
                leftPart = raw.split(':')
                rightPart = emptyList()
            }
            fun expandGroups(tokens: List<String>, allowTrailingIpv4: Boolean): List<Int>? {
                val groups = mutableListOf<Int>()
                for ((idx, token) in tokens.withIndex()) {
                    if (allowTrailingIpv4 && idx == tokens.lastIndex && '.' in token) {
                        val v4 = parseIpv4Bytes(token) ?: return null
                        groups += ((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF)
                        groups += ((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF)
                    } else {
                        if (token.length !in 1..4) return null
                        val num = token.toIntOrNull(16) ?: return null
                        groups += num
                    }
                }
                return groups
            }
            val leftGroups = expandGroups(leftPart, doubleColon < 0) ?: return null
            val rightGroups = expandGroups(rightPart, doubleColon >= 0) ?: return null
            val missing = 8 - (leftGroups.size + rightGroups.size)
            if (doubleColon >= 0) {
                if (missing < 1) return null
            } else if (missing != 0) {
                return null
            }
            val all = ArrayList<Int>(8).apply {
                addAll(leftGroups)
                repeat(missing) { add(0) }
                addAll(rightGroups)
            }
            val out = ByteArray(16)
            for (i in 0 until 8) {
                val g = all[i]
                out[i * 2] = ((g ushr 8) and 0xFF).toByte()
                out[i * 2 + 1] = (g and 0xFF).toByte()
            }
            return out
        }

        internal fun isPublicRoutableAddress(address: InetAddress): Boolean {
            if (address.isAnyLocalAddress ||
                address.isLoopbackAddress ||
                address.isLinkLocalAddress ||
                address.isSiteLocalAddress ||
                address.isMulticastAddress
            ) return false
            val bytes = address.address
            return when (bytes.size) {
                4 -> isPublicIpv4(bytes)
                16 -> isPublicIpv6(bytes)
                else -> false
            }
        }

        private fun isPublicIpv4(bytes: ByteArray): Boolean {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            return when {
                b0 == 0 -> false // 0.0.0.0/8
                b0 == 10 -> false // 10.0.0.0/8
                b0 == 100 && (b1 and 0xC0) == 64 -> false // 100.64.0.0/10 CGNAT
                b0 == 127 -> false // 127.0.0.0/8
                b0 == 169 && b1 == 254 -> false // 169.254.0.0/16
                b0 == 172 && b1 in 16..31 -> false // 172.16.0.0/12
                b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2) -> false // 192.0.0.0/24, 192.0.2.0/24
                b0 == 192 && b1 == 168 -> false // 192.168.0.0/16
                b0 == 198 && b1 in 18..19 -> false // 198.18.0.0/15
                b0 == 198 && b1 == 51 && b2 == 100 -> false // 198.51.100.0/24
                b0 == 203 && b1 == 0 && b2 == 113 -> false // 203.0.113.0/24
                b0 >= 224 -> false // Multicast & reserved
                else -> true
            }
        }

        internal fun isPublicIpv6(bytes: ByteArray): Boolean {
            if (bytes.size != 16) return false
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            val b4 = bytes[4].toInt() and 0xFF
            val b5 = bytes[5].toInt() and 0xFF
            // Strict Global Unicast allowlist (2000::/3); automatically rejects ::/96, ::ffff:0:0/96,
            // 64:ff9b::/96, 64:ff9b:1::/48, 100::/64, fc00::/7, fe80::/10, ff00::/8, etc.
            if ((b0 and 0xE0) != 0x20) return false
            // 2002::/16 (6to4)
            if (b0 == 0x20 && b1 == 0x02) return false
            if (b0 == 0x20 && b1 == 0x01) {
                // 2001::/32 (Teredo)
                if (b2 == 0x00 && b3 == 0x00) return false
                // 2001:2::/48 (Benchmarking)
                if (b2 == 0x00 && b3 == 0x02 && b4 == 0x00 && b5 == 0x00) return false
                // 2001:10::/28 (ORCHID) and 2001:20::/28 (ORCHIDv2)
                if (b2 == 0x00 && ((b3 and 0xF0) == 0x10 || (b3 and 0xF0) == 0x20)) return false
                // 2001:db8::/32 (Documentation)
                if (b2 == 0x0D && b3 == 0xB8) return false
            }
            return true
        }

        private fun readBoundedUtf8(input: java.io.InputStream, maxBytes: Int): String {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (out.size() + n > maxBytes) throw IOException("DoH response exceeds limit")
                out.write(buf, 0, n)
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        }
    }
}
