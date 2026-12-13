// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import com.hongguotv.core.Series
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * 局域网电视一键投屏/遥控客户端：兼容电视端 PhoneControlServer 协议（`<ip>:<port>/<token>`）。
 * 每次 POST `/<token>/api` 均带精确 `Origin` 与 `X-Control-Request: 1` 头，确保严格过检。
 */
internal class TvCastClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build(),
) {
    class ConsoleEndpoint(val baseUrl: String, val origin: String, val token: String)

    companion object {
        private fun local(ip: InetAddress) = ip.isSiteLocalAddress || ip.isLoopbackAddress || ip.isLinkLocalAddress

        fun parseEndpoint(raw: String): ConsoleEndpoint? {
            val trimmed = raw.trim().removeSuffix("/")
            if (!Regex("""http://(?:\[[0-9a-fA-F:]+]|[A-Za-z0-9.-]+):[0-9]{4,5}/[0-9a-fA-F]{16,96}""").matches(trimmed)) return null
            val url = trimmed.toHttpUrlOrNull() ?: return null
            if (url.scheme != "http" || url.port !in 1024..65535) return null
            val host = url.host
            if (host.all { it.isDigit() || it == '.' }) {
                val octets = host.split('.').map { it.toIntOrNull() ?: return null }
                if (octets.size != 4 || octets.any { it !in 0..255 }) return null
                val address = InetAddress.getByAddress(ByteArray(4) { octets[it].toByte() })
                if (!local(address)) return null
            }
            val path = url.encodedPath.trim('/')
            val origin = url.newBuilder().encodedPath("/").build().toString().removeSuffix("/")
            return ConsoleEndpoint("$origin/$path", origin, path)
        }
    }

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val castHttp = http.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .proxy(java.net.Proxy.NO_PROXY)
        .cookieJar(okhttp3.CookieJar.NO_COOKIES)
        .dns(object : okhttp3.Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val addresses = okhttp3.Dns.SYSTEM.lookup(hostname)
                if (addresses.isEmpty() || addresses.any { !local(it) }) {
                    throw java.net.UnknownHostException("仅允许局域网地址")
                }
                return addresses
            }
        })
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun checkStatus(consoleUrl: String): JSONObject = post(consoleUrl, JSONObject().put("action", "status"))

    fun sendKey(consoleUrl: String, key: String): JSONObject =
        post(consoleUrl, JSONObject().put("action", key))

    /**
     * 通过 TV 端搜索同步将该剧推送到电视并触发开播。
     * TV 端会在最近一次 search 中注册该 seriesId -> Scope，然后调用 play 即可直接起播。
     */
    fun castSeriesToTv(consoleUrl: String, series: Series): String {
        val status = checkStatus(consoleUrl)
        val scope = status.optInt("scope", -1)
        if (scope < 0) throw IOException("电视控制台状态无效，请重新连接")
        val searchResult = post(
            consoleUrl,
            JSONObject()
                .put("action", "search")
                .put("query", series.title.take(40))
                .put("page", 1)
                .put("sync", false),
        )
        val items = searchResult.optJSONArray("items")
        var matched = false
        if (items != null) {
            for (i in 0 until items.length()) {
                if (items.optJSONObject(i)?.optString("id") == series.id) {
                    matched = true
                    break
                }
            }
        }
        if (!matched) {
            // 同步打开 TV 端搜索结果页，由电视侧进一步选择
            post(
                consoleUrl,
                JSONObject()
                    .put("action", "search")
                    .put("query", series.title.take(40))
                    .put("page", 1)
                    .put("sync", true),
            )
            return "已把《${series.title}》搜索同步到电视端，请在电视屏幕直接点击开播"
        }
        val play = post(
            consoleUrl,
            JSONObject()
                .put("action", "play")
                .put("id", series.id)
                .put("scope", scope),
        )
        return play.optString("message").take(160).replace(parseEndpoint(consoleUrl)!!.token, "••••").ifBlank { "已投屏《${series.title}》到电视播放" }
    }

    internal fun post(consoleUrl: String, payload: JSONObject): JSONObject {
        val endpoint = parseEndpoint(consoleUrl)
            ?: throw IOException("电视控制台地址格式无效，请输入电视「手机控制台」界面显示的完整 http://.../token 地址")
        val request = Request.Builder()
            .url("${endpoint.baseUrl}/api")
            .header("Origin", endpoint.origin)
            .header("X-Control-Request", "1")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        try {
            return com.hongguotv.core.RequestScope.execute(castHttp.newCall(request)) { response ->
                val body = response.body ?: throw IOException("电视端响应为空")
                if (body.contentLength() > 262144 || body.source().request(262145L)) {
                    throw IOException("电视端响应过大")
                }
                val text = body.string()
                val parsed = runCatching { JSONObject(text) }.getOrNull()
                if (!response.isSuccessful || parsed?.has("error") == true) {
                    // TV 的业务拒绝也通过 HTTP 400 返回，只展示协议中已知的提示。
                    val message = when (parsed?.optString("error")) {
                        "账户已切换", "账户已切换，请重新读取列表" -> "电视端账户已切换，请重新读取列表"
                        "列表已过期，请重新读取" -> "电视端列表已过期，请重新读取"
                        "请先到「账户」登录" -> "请先在电视端登录账户"
                        "账户操作进行中，请稍候" -> "电视端账户操作进行中，请稍候"
                        else -> if (response.isSuccessful) "电视端拒绝操作，请检查控制台地址及授权"
                            else "电视端返回 HTTP ${response.code}"
                    }
                    throw IOException(message)
                }
                parsed ?: throw IOException("电视端响应格式异常")
            }
        } catch (_: java.io.InterruptedIOException) {
            throw IOException("电视连接超时，请确认电视已开启且位于同一局域网")
        } catch (_: java.net.UnknownHostException) {
            throw IOException("请使用可解析的局域网电视地址")
        } catch (_: java.net.SocketException) {
            throw IOException("无法连接电视，请检查网络和控制台端口")
        }
    }
}
