// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RelayClientTest {
    @Test fun sameEpisodeOnlyRenewsAfterSuccessfulNormalRebuildOrExplicitRetry() {
        val budget = RelayBudget()
        assertTrue(budget.acquire("101"))
        budget.rebuild(successful = false, automaticRecovery = false)
        assertFalse(budget.acquire("101"))
        budget.rebuild(successful = true, automaticRecovery = true)
        assertFalse(budget.acquire("101"))
        budget.rebuild(successful = true, automaticRecovery = false)
        assertTrue(budget.acquire("101"))
        assertFalse(budget.acquire("101"))
        budget.reset()
        assertTrue(budget.acquire("101"))
    }

    @Test fun automaticRelayNeverTakesOverAnotherSessionOrRepeatsNegotiation() {
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"sessionId":"other"}"""))
        server.enqueue(MockResponse().setResponseCode(401))
        val client = client()
        for (reason in listOf("占用", "令牌")) {
            val problem = runCatching { client.createSession("https://cdn/x", null, "720P", RelayRequest()) }
                .exceptionOrNull()
            assertTrue(problem is RelayException)
            assertTrue(playbackFailureSummary(requireNotNull(problem)).contains(reason))
            assertEquals("POST", server.takeRequest().method)
        }
        assertEquals(2, server.requestCount)
    }

    @Test fun cancelledCreationDrainsLateIdOnceAndNeverClaimsTheSession() {
        val sent = java.util.concurrent.CountDownLatch(1)
        val complete = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                if (request.method == "DELETE") return MockResponse().setResponseCode(200)
                sent.countDown()
                check(complete.await(5, java.util.concurrent.TimeUnit.SECONDS))
                return MockResponse().setBody("""{"sessionId":"late","hlsUrl":"http://127.0.0.1:${server.port}/hls/late/index.m3u8"}""")
            }
        }
        val owner = RelayRequest()
        val client = RelayClient(OkHttpClient(), "127.0.0.1:${server.port}", "original")
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val job = executor.submit<Boolean> {
                val (id, url) = client.createSession("https://cdn/x", null, "720P", owner)!!
                val playback = RelayPlayback(id, url, "720P", client)
                val claimed = runCatching { owner.own(playback); owner.claim(playback) }.getOrDefault(false)
                playback.close()
                claimed
            }
            assertTrue(sent.await(3, java.util.concurrent.TimeUnit.SECONDS))
            owner.close()
            complete.countDown()
            assertFalse(job.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("POST", server.takeRequest().method)
            val cleanup = requireNotNull(server.takeRequest(3, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("DELETE", cleanup.method)
            assertEquals("/session/late", cleanup.path)
            assertEquals("original", cleanup.getHeader("X-Relay-Token"))
            assertEquals(2, server.requestCount)
        } finally {
            complete.countDown()
            executor.shutdownNow()
        }
    }

    private lateinit var context: android.content.Context
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        context = org.robolectric.RuntimeEnvironment.getApplication()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun client() = RelayClient(OkHttpClient(), "127.0.0.1:${server.port}")

    @Test
    fun `地址规范化补默认端口并校验形态`() {
        assertEquals("192.168.1.100:46521", RelayClient.normalizeHost("192.168.1.100"))
        assertEquals("192.168.1.100:8080", RelayClient.normalizeHost(" 192.168.1.100:8080 "))
        assertNull(RelayClient.normalizeHost(""))
        assertNull(RelayClient.normalizeHost("192.168.1.100:80"))
        assertNull(RelayClient.normalizeHost("192.168.1.100:99999"))
        assertNull(RelayClient.normalizeHost("http://192.168.1.100:46521"))
        assertNull(RelayClient.normalizeHost("192.168.1.100:端口"))
    }

    @Test
    fun `伴机失败文案经摘要原样透出`() {
        assertEquals(
            "伴机不可达（1.2.3.4:46521）",
            playbackFailureSummary(RelayException("伴机不可达（1.2.3.4:46521）")),
        )
        assertEquals(
            "本集没有 bytevc2 档位，伴机无用武之地",
            playbackFailureSummary(RelayException("本集没有 bytevc2 档位，伴机无用武之地")),
        )
    }

    @Test
    fun `health 解析正常响应`() {
        server.enqueue(
            MockResponse().setBody(
                JSONObject().put("ok", true).put("version", "0.1.0-mvp").put("ffmpegOk", true).toString(),
            ),
        )
        val health = client().health()!!
        assertTrue(health.optBoolean("ffmpegOk"))
        assertEquals("0.1.0-mvp", health.optString("version"))
    }

    @Test
    fun `不可达与非 2xx 一律降级为 null`() {
        server.enqueue(MockResponse().setResponseCode(409))
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setResponseCode(500))
        val client = client()
        assertNull(client.health())
        assertNull(client.createSession("https://cdn/x", null, "720P"))
        assertFalse(client.stop("abc"))
        // 已关端口：伴机不可达
        val port = server.port
        server.shutdown()
        assertNull(RelayClient(OkHttpClient(), "127.0.0.1:$port").health())
    }

    @Test
    fun `createSession 返回会话与播放地址`() {
        val expectedHls = "http://127.0.0.1:${server.port}/hls/abc123/index.m3u8"
        server.enqueue(
            MockResponse().setBody(
                JSONObject()
                    .put("sessionId", "abc123")
                    .put("hlsUrl", expectedHls)
                    .toString(),
            ),
        )
        val session = client().createSession("https://cdn/x", "a2V5", "720P")!!
        assertEquals("abc123", session.first)
        assertEquals(expectedHls, session.second)
        val recorded = server.takeRequest()
        val body = JSONObject(recorded.body.readUtf8())
        assertEquals("https://cdn/x", body.optString("url"))
        assertEquals("a2V5", body.optString("keyB64"))
        assertEquals("720P", body.optString("quality"))
        assertEquals("/session", recorded.path)
    }

    @Test
    fun `409 占用时自动结束占用会话并重试一次`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(409)
                .setBody(JSONObject().put("error", "伴机正被其他播放占用").put("sessionId", "old1").toString()),
        )
        server.enqueue(MockResponse().setResponseCode(200)) // 旧会话 DELETE 的应答
        server.enqueue(
            MockResponse().setBody(
                JSONObject()
                    .put("sessionId", "new1")
                    .put("hlsUrl", "http://127.0.0.1:${server.port}/hls/new1/index.m3u8")
                    .toString(),
            ),
        )
        val session = client().createSession("https://cdn/x", null, "720P")!!
        assertEquals("new1", session.first)
        assertEquals("/session", server.takeRequest().path)
        assertEquals("/session/old1", server.takeRequest().path) // 主动结束占用会话
        assertEquals("/session", server.takeRequest().path) // 重试
    }

    @Test
    fun `令牌随请求头透出`() {
        server.enqueue(
            MockResponse().setBody(JSONObject().put("ok", true).put("ffmpegOk", true).toString()),
        )
        RelayClient(OkHttpClient(), "127.0.0.1:${server.port}", "abcd1234").health()
        assertEquals("abcd1234", server.takeRequest().getHeader("X-Relay-Token"))
    }

    @Test
    fun `设置持久化开关与地址`() {
        val store = RelayStore(context)
        assertFalse(store.enabled)
        store.enabled = true
        store.host = "192.168.1.100:46521"
        assertTrue(RelayStore(context).enabled)
        assertEquals("192.168.1.100:46521", RelayStore(context).host)
    }

    @Test
    fun createSessionRejectsSsrfCrossOriginUserinfoAndTraversalHlsUrls() {
        val client = client()
        val validHttp = "http://127.0.0.1:${server.port}/hls/s1/index.m3u8"
        val validHttps = "https://127.0.0.1:${server.port}/hls/s1/index.m3u8"
        assertEquals(validHttp, client.validateHlsUrl(validHttp))
        assertEquals(validHttps, client.validateHlsUrl(validHttps))

        val maliciousUrls = listOf(
            "file:///etc/passwd",
            "content://com.android.providers/secret",
            "http://evil.example:${server.port}/hls/s1/index.m3u8",
            "http://127.0.0.1:${server.port + 1}/hls/s1/index.m3u8",
            "http://user:pass@127.0.0.1:${server.port}/hls/s1/index.m3u8",
            "http://127.0.0.1:${server.port}/video.m3u8",
            "http://127.0.0.1:${server.port}/hls/",
            "http://127.0.0.1:${server.port}/hls/../secret/index.m3u8",
            "http://127.0.0.1:${server.port}/hls/a/../b/index.m3u8",
            "http://127.0.0.1:${server.port}/hls/%2e%2e/secret/index.m3u8",
        )
        for (bad in maliciousUrls) {
            assertNull("Expected invalid hlsUrl to be rejected: $bad", client.validateHlsUrl(bad))
        }

        // Valid sessionId + rejected hlsUrl must fail creation and trigger async DELETE cleanup.
        server.enqueue(
            MockResponse().setBody(
                JSONObject()
                    .put("sessionId", "safe_id-1")
                    .put("hlsUrl", "file:///etc/passwd")
                    .toString(),
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200))
        assertNull(client.createSession("https://cdn/x", null, "720P"))
        assertEquals("POST", server.takeRequest(3, java.util.concurrent.TimeUnit.SECONDS)?.method)
        val cleanup = requireNotNull(server.takeRequest(3, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals("DELETE", cleanup.method)
        assertEquals("/session/safe_id-1", cleanup.path)
    }

    @Test
    fun invalidSessionIdAnd409BusyIdNeverIssueTraversedPaths() {
        val client = client()
        for (bad in listOf("", "../health", "a/b", "id?x=1", "id#frag", "x".repeat(129))) {
            assertFalse("stop must reject $bad", client.stop(bad))
            assertFalse("seek must reject $bad", client.seek(bad, 5.0))
        }
        assertEquals(0, server.requestCount)

        // 409 with path-traversal busyId must not issue DELETE or retry POST.
        server.enqueue(
            MockResponse()
                .setResponseCode(409)
                .setBody(JSONObject().put("sessionId", "../health").toString()),
        )
        assertNull(client.createSession("https://cdn/x", null, "720P"))
        assertEquals(1, server.requestCount)
        assertEquals("/session", server.takeRequest().path)

        // 200 with invalid sessionId must be rejected without issuing DELETE.
        server.enqueue(
            MockResponse().setBody(
                JSONObject()
                    .put("sessionId", "../evil")
                    .put("hlsUrl", "http://127.0.0.1:${server.port}/hls/ok/index.m3u8")
                    .toString(),
            ),
        )
        assertNull(client.createSession("https://cdn/x", null, "720P"))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun temporaryRedirect307DoesNotLeakTokenOrPostBodyToAnotherOrigin() {
        val attacker = MockWebServer()
        attacker.start()
        try {
            val redirectTarget = "http://127.0.0.1:${attacker.port}/steal"
            server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", redirectTarget))
            server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", redirectTarget))
            val permissiveHttp = OkHttpClient.Builder()
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
            val client = RelayClient(permissiveHttp, "127.0.0.1:${server.port}", "top-secret-token")
            assertNull(client.health())
            assertNull(client.createSession("https://cdn/stream", "secretKeyB64", "1080P"))
            assertEquals(0, attacker.requestCount)
            assertEquals(2, server.requestCount)
        } finally {
            attacker.shutdown()
        }
    }

    @Test
    fun responseBodiesExceeding64KbCapAreRejected() {
        val client = client()
        val oversized = """{"ok":true,"pad":"${"a".repeat(65 * 1024)}"}"""
        // Content-Length oversized body on /health
        server.enqueue(MockResponse().setBody(oversized))
        assertNull(client.health())
        // Chunked oversized body on /health
        server.enqueue(MockResponse().setChunkedBody(oversized, 4096))
        assertNull(client.health())
        // Chunked oversized body on /session
        val oversizedSession =
            """{"sessionId":"s1","hlsUrl":"http://127.0.0.1:${server.port}/hls/s1/index.m3u8","pad":"${"b".repeat(65 * 1024)}"}"""
        server.enqueue(MockResponse().setChunkedBody(oversizedSession, 4096))
        assertNull(client.createSession("https://cdn/x", null, "720P"))
        // Valid response under 64 KB cap still succeeds.
        val validBody = """{"ok":true,"pad":"${"c".repeat(60 * 1024)}"}"""
        server.enqueue(MockResponse().setChunkedBody(validBody, 4096))
        assertTrue(client.health()?.optBoolean("ok") == true)
    }
}
