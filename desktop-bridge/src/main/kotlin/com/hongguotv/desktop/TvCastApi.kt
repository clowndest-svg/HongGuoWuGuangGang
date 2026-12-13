// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import com.hongguotv.core.Series
import java.io.IOException
import java.net.InetAddress
import java.net.Inet4Address
import java.net.Proxy
import okhttp3.Dns
import okhttp3.HttpUrl
import java.io.Closeable
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * 桌面端投屏电视转发客户端：严格遵循电视端 PhoneControlServer 协议（`<ip>:<port>/<token>`），
 * 附带精确 Origin 与 X-Control-Request: 1 头，实现搜索匹配后一键推送电视播放。
 */
internal class TvCastApi : Closeable {
    private val client = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .cookieJar(okhttp3.CookieJar.NO_COOKIES)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val addresses = Dns.SYSTEM.lookup(hostname)
                if (addresses.isEmpty() || addresses.any { !allowed(it) })
                    throw java.net.UnknownHostException("电视地址不在局域网")
                return addresses
            }
        })
        .addNetworkInterceptor { chain ->
            val peer = chain.connection()?.socket()?.inetAddress
            if (peer == null || !allowed(peer)) throw IOException("电视连接目标无效")
            chain.proceed(chain.request())
        }
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    fun cast(address: String, target: Series): JSONObject {
        val consoleUrl = validate(address)
        val status = post(consoleUrl, json("action" to "status"))
        val scope = status.getInt("scope")
        val searchRes = post(
            consoleUrl,
            json("action" to "search", "query" to target.title.take(40), "page" to 1, "sync" to false),
        )
        val items = searchRes.optJSONArray("items")
        var matched = false
        if (items != null) {
            for (i in 0 until items.length()) {
                if (items.optJSONObject(i)?.optString("id") == target.id) {
                    matched = true
                    break
                }
            }
        }
        if (!matched) {
            post(
                consoleUrl,
                json("action" to "search", "query" to target.title.take(40), "page" to 1, "sync" to true),
            )
            return json("message" to "已把《${target.title}》搜索同步到电视端，请在电视屏幕直接点击开播")
        }
        val play = post(
            consoleUrl,
            json("action" to "play", "id" to target.id, "scope" to scope),
        )
        return json("message" to play.optString("message").ifBlank { "已投屏《${target.title}》到电视播放" })
    }

    override fun close() {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdownNow()
    }

    companion object {
        private fun allowed(peer: InetAddress) = peer.isLoopbackAddress || peer is Inet4Address && peer.isSiteLocalAddress

        /** 仅允许电视展示的私网 IPv4 地址及本机测试地址，不接受重定向、用户信息或任意域名。 */
        fun validate(address: String): HttpUrl {
            val url = address.trim().trimEnd('/').toHttpUrlOrNull()
                ?.takeIf { it.scheme == "http" && it.port in 1024..65535 && it.username.isEmpty() &&
                    it.password.isEmpty() && it.query == null && it.fragment == null &&
                    it.encodedPath.matches(Regex("/[0-9a-fA-F]{16,96}")) }
                ?: throw HttpFailure(400, "电视控制台地址格式无效", "CAST_URL")
            if (url.host != "localhost" && (!Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(url.host) ||
                    !allowed(InetAddress.getByName(url.host))))
                throw HttpFailure(403, "仅允许投屏至局域网电视", "CAST_DESTINATION")
            return url
        }
    }

    private fun post(url: HttpUrl, payload: JSONObject): JSONObject {
        val tokenPath = url.encodedPath.trim('/')
        val origin = "http://${url.host}:${url.port}"
        val req = Request.Builder()
            .url("$origin/$tokenPath/api")
            .header("Origin", origin)
            .header("X-Control-Request", "1")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        client.newCall(req).execute().use { resp ->
            val bytes = resp.body?.byteStream()?.readNBytes(256 * 1024 + 1) ?: throw IOException("电视响应为空")
            if (bytes.size > 256 * 1024) throw HttpFailure(502, "电视响应过大", "CAST_TOO_LARGE")
            val raw = String(bytes, Charsets.UTF_8)
            val parsed = runCatching { JSONObject(raw) }.getOrNull()
            if (!resp.isSuccessful) {
                if (resp.code in setOf(401, 403)) throw HttpFailure(403, "电视令牌无效，请重新配对", "CAST_AUTH")
                throw HttpFailure(502, "电视端返回 HTTP ${resp.code}", "CAST_FAILED")
            }
            if (parsed == null) throw IOException("电视端响应格式异常")
            if (parsed.has("error")) throw HttpFailure(502, "电视未接受投屏请求", "CAST_FAILED")
            return parsed
        }
    }
}
