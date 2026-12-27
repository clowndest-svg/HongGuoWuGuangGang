// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountCookieAndSyncSafetyTest {
    @Test
    fun phoneLoginDeletesRevokedSessionIdOnMaxAgeZeroOrEmptySetCookie() {
        var step = 0
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val builder = Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
            when (++step) {
                1 -> {
                    // send_code 下发临时 sessionid
                    builder.addHeader("Set-Cookie", "sessionid=stale-token; Path=/")
                    builder.body("""{"message":"success","data":{"mobile":"138******00","mobile_ticket":"tk"}}""".toResponseBody())
                }
                else -> {
                    // 后续验码端点明确通过 Max-Age=0 吊销 sessionid
                    builder.addHeader("Set-Cookie", "sessionid=; Max-Age=0; Path=/")
                    builder.body("""{"message":"error","data":{"error_code":1,"description":"会话过期"}}""".toResponseBody())
                }
            }
            builder.build()
        }.build()

        val login = PhoneLogin(http)
        login.send("13800000000")
        assertEquals("stale-token", login.cookies["sessionid"])

        val err = assertThrows(PhoneLogin.Failure::class.java) { login.verify("123456") }
        assertEquals(1, err.errorCode)
        assertFalse("Revoked sessionid must be deleted", login.cookies.containsKey("sessionid"))
    }

    @Test
    fun cloudAccountPreservesDefaultDeviceIdsOnBlankCredentialsAndParsesUnsigned19DigitIds() {
        val seenQueries = mutableListOf<Map<String, String?>>()
        val writtenIds = mutableListOf<String>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            seenQueries += mapOf(
                "device_id" to req.url.queryParameter("device_id"),
                "iid" to req.url.queryParameter("iid"),
                "method" to req.method,
            )
            if (req.url.encodedPath == "/reading/bookapi/search/uncover_subscribe/v1/") {
                val wire = Buffer().apply { req.body!!.writeTo(this) }
                val body = GZIPInputStream(wire.inputStream()).bufferedReader().use { JSONObject(it.readText()) }
                writtenIds += body.get("item_id").toString()
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("""{"code":0,"data":{"biz_user_id":"u1","user_name":"用户"}}""".toResponseBody())
                .build()
        }.build()

        val client = CloudAccountClient(http)
        // WebLogin 产生的凭据不含 deviceId/installId，不得将默认 VendorConstants 覆盖为空串
        val webCreds = AccountCredentials(cookie = "sessionid=web-only", deviceId = "", installId = "")
        assertEquals("u1", client.profile(webCreds).id)
        assertEquals(VendorConstants.device["device_id"], seenQueries.last()["device_id"])
        assertEquals(VendorConstants.device["iid"], seenQueries.last()["iid"])

        // 19 位超 Long.MAX_VALUE 的预约编号，reserve 与 unreserve 均统一采用 toBigIntegerOrNull()
        val bigUnsignedId = "9999999999999999999"
        client.reserve(webCreds, RelatedWork(Series(bigUnsignedId, "超大编号剧"), "", upcoming = true))
        client.unreserve(webCreds, "reservation:$bigUnsignedId")
        assertEquals(listOf(bigUnsignedId, bigUnsignedId), writtenIds)
    }

    @Test
    fun cloudAccountDisablesRetryOnConnectionFailureForAllPostEndpoints() {
        // 核验所有写操作 POST（favorite / reserve / unreserve / upload）都经由 retryOnConnectionFailure=false 客户端发出。
        MockWebServer().use { server ->
            server.start()
            val retryFlags = mutableListOf<Boolean>()
            val baseClient = OkHttpClient.Builder().retryOnConnectionFailure(true).build()
            val client = CloudAccountClient(baseClient)
            val noRetryField = CloudAccountClient::class.java.getDeclaredField("noRetryHttp\$delegate").apply {
                isAccessible = true
            }
            @Suppress("UNCHECKED_CAST")
            val noRetryClient = (noRetryField.get(client) as Lazy<OkHttpClient>).value
            retryFlags += baseClient.retryOnConnectionFailure
            retryFlags += noRetryClient.retryOnConnectionFailure
            assertEquals(listOf(true, false), retryFlags)

            // 真实 socket 在请求后断开场景下，noRetryClient 对 POST 仅发 1 次不自动重发
            server.enqueue(MockResponse().setBody("warmup"))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            server.enqueue(MockResponse().setBody("should-not-be-reached"))

            baseClient.newCall(Request.Builder().url(server.url("/warm")).build()).execute().use { it.body?.string() }
            assertThrows(IOException::class.java) {
                noRetryClient.newCall(
                    Request.Builder()
                        .url(server.url("/mutate"))
                        .post("{}".toRequestBody())
                        .build()
                ).execute().use { it.body?.string() }
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun memoryCookiesEnforcesSecurePathSubdomainExpiryAndCapacityBounds() {
        val jar = MemoryCookies()
        val now = System.currentTimeMillis()
        val httpsUrl = "https://hongguoduanju.com/api/v1".toHttpUrl()
        val httpUrl = "http://hongguoduanju.com/api/v1".toHttpUrl()

        val secureCookie = Cookie.Builder()
            .name("sid")
            .value("secret")
            .domain("hongguoduanju.com")
            .path("/api")
            .secure()
            .expiresAt(now + 60_000L)
            .build()
        val hostOnlyCookie = Cookie.Builder()
            .name("host_only")
            .value("v1")
            .hostOnlyDomain("hongguoduanju.com")
            .path("/")
            .expiresAt(now + 60_000L)
            .build()
        jar.saveFromResponse(httpsUrl, listOf(secureCookie, hostOnlyCookie))

        // Secure cookie 不得泄漏给明文 HTTP
        assertEquals(listOf("host_only"), jar.loadForRequest(httpUrl).map { it.name })
        // 路径隔离：/other 不发送 path=/api 的 cookie
        assertEquals(listOf("host_only"), jar.loadForRequest("https://hongguoduanju.com/other".toHttpUrl()).map { it.name })
        // 子域匹配：domain cookie 匹配 m.hongguoduanju.com，host-only 不匹配
        assertEquals(listOf("sid"), jar.loadForRequest("https://m.hongguoduanju.com/api/list".toHttpUrl()).map { it.name })

        // 保存已过期的同名 cookie 必须立即删除旧值
        val deleteSid = Cookie.Builder()
            .name("sid")
            .value("")
            .domain("hongguoduanju.com")
            .path("/api")
            .expiresAt(now - 1_000L)
            .build()
        jar.saveFromResponse(httpsUrl, listOf(deleteSid))
        assertTrue(jar.loadForRequest("https://m.hongguoduanju.com/api/list".toHttpUrl()).isEmpty())

        // 容量上限：写入 > MAX_HOSTS 域与 > MAX_COOKIES_PER_HOST 条均保持有界
        val manyCookies = (1..80).map { i ->
            Cookie.Builder()
                .name("c$i")
                .value("v$i")
                .domain("cap.example.com")
                .path("/")
                .expiresAt(now + 60_000L)
                .build()
        }
        jar.saveFromResponse("https://cap.example.com/".toHttpUrl(), manyCookies)
        assertEquals(MemoryCookies.MAX_COOKIES_PER_HOST, jar.loadForRequest("https://cap.example.com/".toHttpUrl()).size)

        for (h in 1..90) {
            val host = "host$h.example.com"
            jar.saveFromResponse(
                "https://$host/".toHttpUrl(),
                listOf(Cookie.Builder().name("k").value("v").domain(host).path("/").expiresAt(now + 60_000L).build()),
            )
        }
        // 最早的域被 LRU 淘汰
        assertTrue(jar.loadForRequest("https://host1.example.com/".toHttpUrl()).isEmpty())
        assertEquals(1, jar.loadForRequest("https://host90.example.com/".toHttpUrl()).size)
    }

    @Test
    fun webLoginHandlesConcurrentQrPollAndCancelWithoutCme() {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val builder = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            if (req.url.encodedPath.contains("get_qrcode")) {
                builder.addHeader("Set-Cookie", "passport_csrf_token=csrf-${System.nanoTime()}; Path=/; Secure")
                builder.body("""{"message":"success","data":{"token":"tok","qrcode":"aW1hZ2U=","expire_time":180}}""".toResponseBody())
            } else {
                builder.body("""{"message":"success","data":{"status":"1"}}""".toResponseBody())
            }
            builder.build()
        }.build()

        val login = WebLogin(http)
        login.qr()
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = (1..40).map { idx ->
                pool.submit(Callable {
                    when (idx % 3) {
                        0 -> runCatching { login.qr() }
                        1 -> runCatching { login.poll() }
                        else -> runCatching { login.cancel() }
                    }.exceptionOrNull()
                })
            }
            for (future in tasks) {
                val err = future.get(5, TimeUnit.SECONDS)
                assertFalse("Unexpected ConcurrentModificationException: $err", err is ConcurrentModificationException)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun reservationSuppressionGuardUsesUnfilteredKeysAndNeverSelfErasesPrematurely() {
        var now = 10_000L
        val guard = ReservationSuppressionGuard(ttlMs = 15_000L, clockMs = { now })

        assertEquals("777001", normalizeReservationKey("  reservation: 777001  "))
        assertEquals("777001", normalizeReservationKey("777001"))

        guard.markUnreserved("reservation:777001", "888001")
        assertTrue(guard.isSuppressed("777001"))
        assertTrue(guard.isSuppressed("reservation:777001"))
        assertTrue(guard.isSuppressed("888001"))

        val staleRow = CloudReservation(
            series = Series("reservation:777001", "待上线剧"),
            online = false,
            publishAt = 0L,
            itemId = "888001",
        )
        val otherRow = CloudReservation(
            series = Series("999002", "其他剧"),
            online = true,
            publishAt = 0L,
            itemId = "999002",
        )

        // 服务端仍有最终一致性延迟返回 staleRow：过滤后为空，但 rawReturnedKeys 基于过滤前计算，保护期绝不自擦除！
        val (fOnline1, fPending1) = guard.filterAndReconcile(
            onlineRows = listOf(otherRow),
            pendingRows = listOf(staleRow),
            confirmedFullSnapshot = true,
        )
        assertEquals(listOf("999002"), fOnline1.map { it.series.id })
        assertTrue(fPending1.isEmpty())
        assertTrue("Guard must stay active while raw server snapshot still contains key", guard.isSuppressed("777001"))
        assertTrue(guard.isSuppressed("888001"))

        // 不完整快照（confirmedFullSnapshot=false）即使不含旧键也不提前清除保护期
        guard.filterAndReconcile(emptyList(), emptyList(), confirmedFullSnapshot = false)
        assertTrue(guard.isSuppressed("777001"))

        // 完整快照彻底不再包含旧键时，提前清理保护期
        guard.filterAndReconcile(listOf(otherRow), emptyList(), confirmedFullSnapshot = true)
        assertFalse(guard.isSuppressed("777001"))
        assertFalse(guard.isSuppressed("888001"))

        // 超过 15s TTL 自动过期
        guard.markUnreserved("555001")
        now += 14_999L
        assertTrue(guard.isSuppressed("555001"))
        now += 1L
        assertFalse(guard.isSuppressed("555001"))
    }

    @Test
    fun unreserveWithReadbackRequiresBothOnlineAndPendingGroupsAndRetriesAlternateId() {
        val creds = AccountCredentials("sessionid=test", "123", "456")

        // Case 1: online 成功且不含目标，但 pending 失败返回 500 -> 必须 confirmed=false（严格 &&，绝非 ||）
        val sleeps1 = mutableListOf<Long>()
        val partialFailClient = CloudAccountClient(
            OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val (code, body) = when (req.url.encodedPath) {
                    "/reading/bookapi/search/uncover_subscribe/v1/" -> 200 to """{"code":0}"""
                    "/reading/user/subscribe/list/v0/" ->
                        if (req.url.queryParameter("is_online") == "true")
                            200 to """{"code":0,"data":{"subscribe_items":[]}}"""
                        else 500 to "pending failed"
                    else -> 404 to ""
                }
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
                    .body(body.toResponseBody()).build()
            }.build()
        )
        val res1 = partialFailClient.unreserveWithReadback(
            credentials = creds,
            seriesId = "777001",
            onSleep = { sleeps1 += it },
        )
        assertFalse("Partial readback (pending==null) must NOT confirm unreserve", res1.confirmed)
        assertNotNull(res1.online)
        assertNull(res1.pending)
        assertEquals(listOf(750L), sleeps1)

        // Case 2: 首轮 pending 仍存在目标 -> 使用 alternateId 补发取消 + sleep(750) -> 复查两组均成功且不含目标 -> confirmed=true
        val unreserveIds = mutableListOf<String>()
        val sleeps2 = mutableListOf<Long>()
        val pendingReads = AtomicInteger()
        val retrySuccessClient = CloudAccountClient(
            OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val body = when (req.url.encodedPath) {
                    "/reading/bookapi/search/uncover_subscribe/v1/" -> {
                        val wire = Buffer().apply { req.body!!.writeTo(this) }
                        val json = GZIPInputStream(wire.inputStream()).bufferedReader().use { JSONObject(it.readText()) }
                        unreserveIds += json.get("item_id").toString()
                        """{"code":0}"""
                    }
                    "/reading/user/subscribe/list/v0/" -> {
                        if (req.url.queryParameter("is_online") == "true") {
                            """{"code":0,"data":{"subscribe_items":[]}}"""
                        } else if (pendingReads.incrementAndGet() == 1) {
                            """{"code":0,"data":{"subscribe_items":[{"item_id":"888001","is_online":false,"subscribe_data":{"series_id":"777001","title":"滞后条目"}}]}}"""
                        } else {
                            """{"code":0,"data":{"subscribe_items":[]}}"""
                        }
                    }
                    else -> error("Unexpected ${req.url.encodedPath}")
                }
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody()).build()
            }.build()
        )
        val res2 = retrySuccessClient.unreserveWithReadback(
            credentials = creds,
            seriesId = "888001",
            alternateId = "reservation:777001",
            onSleep = { sleeps2 += it },
        )
        assertTrue(res2.confirmed)
        assertNotNull(res2.online)
        assertNotNull(res2.pending)
        assertEquals(listOf("888001", "777001"), unreserveIds)
        assertEquals(listOf(750L), sleeps2)
    }
}
