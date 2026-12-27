// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

/** One official website login session; its CSRF cookies survive send/verify/poll. */
class WebLogin(http: OkHttpClient) {
    private val stateLock = Any()
    private val cookies = mutableListOf<Cookie>()
    private val activeCalls = mutableSetOf<Call>()
    private val client =
        http
            .newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    private val noRetryClient =
        client
            .newBuilder()
            .retryOnConnectionFailure(false)
            .build()

    fun cancel() {
        val snapshot = synchronized(stateLock) {
            if (activeCalls.isEmpty()) return
            activeCalls.toList().also { activeCalls.clear() }
        }
        snapshot.forEach { runCatching { it.cancel() } }
    }

    private fun execute(request: Request): Response {
        val now = System.currentTimeMillis()
        val cookieHeader = synchronized(stateLock) {
            cookies
                .filter { it.matches(request.url) && it.expiresAt > now }
                .joinToString("; ") { "${it.name}=${it.value}" }
        }
        val scoped =
            request
                .newBuilder()
                .apply {
                    if (cookieHeader.isNotEmpty()) header("Cookie", cookieHeader)
                }
                .build()
        val transport = if (scoped.body != null) noRetryClient else client
        val call = transport.newCall(scoped)
        synchronized(stateLock) { activeCalls += call }
        val response =
            try {
                call.execute()
            } finally {
                synchronized(stateLock) { activeCalls -= call }
            }
        val parsed = Cookie.parseAll(request.url, response.headers)
        if (parsed.isNotEmpty()) {
            val after = System.currentTimeMillis()
            synchronized(stateLock) {
                for (cookie in parsed) {
                    val iter = cookies.iterator()
                    while (iter.hasNext()) {
                        val existing = iter.next()
                        if (existing.name == cookie.name &&
                            existing.domain == cookie.domain &&
                            existing.path == cookie.path
                        ) {
                            iter.remove()
                        }
                    }
                    if (cookie.expiresAt > after) cookies += cookie
                }
            }
        }
        return response
    }

    private var token = ""
    private var mobile = ""
    private var sent = false

    data class Qr(val image: ByteArray, val expiresIn: Int, val appUrl: String = "")

    private fun call(
        path: String,
        data: Map<String, String>? = null,
        params: Map<String, String> = emptyMap(),
    ): JSONObject {
        val urlBuilder = (BASE + path).toHttpUrl().newBuilder()
        (mapOf(
                "aid" to "513755",
                "passport_jssdk_version" to "3.4.10",
                "passport_jssdk_type" to "normal",
                "account_sdk_source" to "web",
                "is_from_ttaccountsdk" to "1",
                "language" to "zh",
            ) + params)
            .forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
        val builtUrl = urlBuilder.build()
        val request =
            Request.Builder()
                .url(builtUrl)
                .header("User-Agent", UA)
                .header("Referer", "$BASE/")
                .header("Origin", BASE)
                .header("Accept", "application/json, text/javascript")
        val csrf = synchronized(stateLock) {
            cookies
                .firstOrNull { it.name == "passport_csrf_token" && it.matches(builtUrl) }
                ?.value
        }
        csrf?.let { request.header("x-tt-passport-csrf-token", it) }
        if (data != null)
            request.post(FormBody.Builder().apply { data.forEach { (k, v) -> add(k, v) } }.build())
        return execute(request.build()).use {
            parseJsonObject(cloudResponse(it), "官网登录响应格式异常，请稍后重试")
        }
    }

    private fun checked(reply: JSONObject): JSONObject {
        val data = reply.optJSONObject("data") ?: throw IOException("官网登录返回格式异常")
        if (reply.optString("message") != "success") {
            val code = data.optInt("error_code", -1)
            val message =
                if (data.has("verify_center_decision_conf")) "红果要求完成滑块验证，请改用扫码登录"
                else data.optString("description").ifBlank { "官网登录失败" }
            throw PhoneLogin.Failure("$message（错误码 $code）", code, code == 1102)
        }
        return data
    }

    fun qr(): Qr {
        val data = checked(call("/passport/web/get_qrcode/", params = mapOf("next" to "$BASE/")))
        val nextToken = data.str("token")
        val rawQr = data.str("qrcode")
        if (nextToken.isEmpty() || rawQr.isEmpty()) throw IOException("官网二维码数据缺失，请稍后重试")
        val encoded = rawQr.substringAfter("base64,")
        val imageBytes =
            try {
                decode64(encoded)
            } catch (e: Exception) {
                throw IOException("官网二维码图片格式异常", e)
            }
        synchronized(stateLock) { token = nextToken }
        val expiry = data.optLong("expire_time", 180)
        val seconds =
            if (expiry > 1_000_000_000)
                (expiry - System.currentTimeMillis() / 1000)
                    .coerceAtLeast(0)
                    .coerceAtMost(600)
                    .toInt()
            else expiry.coerceIn(0, 600).toInt()
        return Qr(imageBytes, seconds, authorizationAppUrl(data.optString("qrcode_index_url"), nextToken))
    }

    /** Returns false while awaiting the user's scan/confirmation. */
    fun poll(): Boolean {
        val currentToken = synchronized(stateLock) { token }
        check(currentToken.isNotBlank()) { "请先获取二维码" }
        val reply =
            call(
                "/passport/web/check_qrconnect/",
                params = mapOf("next" to "$BASE/", "token" to currentToken),
            )
        val data = checked(reply)
        val status = data.optString("status")
        if (status in listOf("5", "expired")) throw IOException("二维码已过期，请重新获取")
        if (status in listOf("3", "confirmed")) {
            val redirect = data.optString("redirect_url")
            if (redirect.isNotBlank()) finishRedirect(redirect)
        }
        return hasSession()
    }

    /**
     * Complete only the official site's confirmation redirect, preserving domain-scoped cookies.
     */
    private fun finishRedirect(value: String) {
        var url = BASE.toHttpUrl().resolve(value) ?: throw IOException("登录确认地址无效")
        repeat(5) {
            if (url.scheme != "https" || url.host != "hongguoduanju.com")
                throw IOException("登录确认跳转到不支持的站点")
            val next =
                execute(
                        Request.Builder()
                            .url(url)
                            .header("User-Agent", UA)
                            .header("Referer", "$BASE/")
                            .build()
                    )
                    .use { response ->
                        if (response.isRedirect)
                            response.header("Location")?.let { url.resolve(it) }
                        else {
                            if (!response.isSuccessful)
                                throw IOException("登录确认失败（HTTP ${response.code}）")
                            null
                        }
                    }
            if (next == null) return
            url = next
        }
        throw IOException("登录确认跳转次数过多")
    }

    fun send(number: String): PhoneLogin.Sent {
        val needsCsrf = synchronized(stateLock) {
            cookies.none { it.name == "passport_csrf_token" }
        }
        if (needsCsrf) qr()
        val formatted = if (number.startsWith("+")) number else "+86 $number"
        synchronized(stateLock) { mobile = formatted }
        val data =
            checked(
                call(
                    "/passport/web/send_code/",
                    mapOf(
                        "mobile" to mix(formatted),
                        "type" to mix("24"),
                        "mix_mode" to "1",
                        "fixed_mix_mode" to "1",
                    ),
                )
            )
        synchronized(stateLock) { sent = true }
        return PhoneLogin.Sent(
            data.optString("mobile").ifBlank { "你的手机" },
            data.optInt("retry_time", 60),
        )
    }

    fun verify(code: String): AccountCredentials {
        val currentMobile = synchronized(stateLock) {
            check(sent) { "请先发送验证码" }
            mobile
        }
        checked(
            call(
                "/passport/web/sms_login/",
                mapOf(
                    "mobile" to mix(currentMobile),
                    "code" to mix(code),
                    "login_only" to "true",
                    "mix_mode" to "1",
                    "fixed_mix_mode" to "1",
                ),
            )
        )
        return credentials()
    }

    private fun hasSession(): Boolean {
        val baseUrl = BASE.toHttpUrl()
        val now = System.currentTimeMillis()
        return synchronized(stateLock) {
            cookies.any {
                it.name in listOf("sessionid", "sessionid_ss") &&
                    it.matches(baseUrl) &&
                    it.expiresAt > now
            }
        }
    }

    fun credentials(): AccountCredentials {
        check(hasSession()) { "官网尚未下发登录态，请先在手机确认登录" }
        checked(call("/passport/account/info/v2/"))
        val baseUrl = BASE.toHttpUrl()
        val now = System.currentTimeMillis()
        val header = synchronized(stateLock) {
            cookies
                .filter { it.matches(baseUrl) && it.expiresAt > now }
                .joinToString("; ") { "${it.name}=${it.value}" }
        }
        return AccountCredentials(header)
    }

    companion object {
        /** Only wrap the official authorization URL belonging to this QR session. */
        internal fun authorizationAppUrl(value: String, token: String): String {
            val url = runCatching { value.toHttpUrl() }.getOrNull() ?: return ""
            if (value.length > 8192 || url.scheme != "https" || url.host != "reading.snssdk.com" ||
                url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
                url.encodedPath != "/reading_offline/novelread/page/scan-code.html" ||
                token.isBlank() || url.queryParameter("token") != token) return ""
            return "dragon8662://webview?url=" + java.net.URLEncoder.encode(url.toString(), "UTF-8")
        }

        const val BASE = "https://hongguoduanju.com"
        private const val UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"

        internal fun mix(value: String) =
            value.toByteArray(Charsets.UTF_8).joinToString("") {
                ((it.toInt() and 255) xor 5).toString(16).padStart(2, '0')
            }
    }
}
