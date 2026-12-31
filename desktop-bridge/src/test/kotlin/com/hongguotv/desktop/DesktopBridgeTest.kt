// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.ContentRepository
import com.hongguotv.core.DeviceRegister
import com.hongguotv.core.PlaybackDeviceSession
import com.hongguotv.core.Series
import com.hongguotv.core.StreamInfo
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.file.Files
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DesktopBridgeTest {
    private fun box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteBuffer.allocate(8)
        buf.putInt(8 + payload.size)
        buf.put(type.toByteArray(Charsets.ISO_8859_1))
        out.write(buf.array())
        out.write(payload)
        return out.toByteArray()
    }

    private fun movie(header: ByteArray) =
        box("ftyp", "isom0000isom".toByteArray()) + box("moov", box("mvhd", header)) + box("mdat", ByteArray(64))

    private fun track(type: String): ByteArray {
        val config = if (type == "bvc2") box("bv2C", ByteArray(12)) else byteArrayOf()
        val visual = ByteBuffer.allocate(78).putShort(24, 1080).putShort(26, 1920).array()
        val stsd = box("stsd", ByteBuffer.allocate(8).putInt(4, 1).array() + box(type, visual + config))
        return box("trak", box("mdia", box("minf", box("vmhd", ByteArray(12)) + box("stbl", stsd))))
    }

    private fun trackedMovie(vararg types: String): ByteArray {
        val header = ByteBuffer.allocate(20).putInt(12, 1000).putInt(16, 12345).array()
        val index = types.fold(box("mvhd", header)) { result, type -> result + track(type) }
        return box("ftyp", "isom0000isom".toByteArray()) + box("moov", index) + box("mdat", ByteArray(64))
    }

    private fun mediaClient(mp4: ByteArray, upgrade: String = "bytevc1", primaryCodec: String = "h264"): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK")
            if (request.url.host == "cdn.example.org") {
                response.code(206).header("Content-Range", "bytes 0-${mp4.lastIndex}/${mp4.size}")
                    .body(mp4.toResponseBody())
            } else {
                val primary = request.method == "POST"
                val quality = if (primary) 720 else 1080
                val codec = if (primary) primaryCodec else upgrade
                val model = """{"video_list":[{"codec_type":"$codec","vwidth":$quality,"vheight":1920,
                    "bitrate":1500000,"main_url":"https://cdn.example.org/$quality.mp4"}]}"""
                val data = if (primary) """{"video_model":$model}""" else """{"123":{"video_model":$model}}"""
                response.code(200).body("""{"code":0,"data":$data}""".toResponseBody())
            }
            response.build()
        }.build()

    @Test
    fun movieDurationHandlesBothVersionsAndInvalidHeaders() {
        fun duration(header: ByteArray): Long {
            val info = StreamInfo("https://cdn.example.org/movie", null, "720P")
            return MediaSource(RemoteVideo(mediaClient(movie(header)), info).prepare()).use { it.durationMs() }
        }
        assertEquals(1250L, duration(ByteBuffer.allocate(20).putInt(12, 90000).putInt(16, 112500).array()))
        assertEquals(5000000000L, duration(ByteBuffer.allocate(32).put(0, 1).putInt(20, 1000)
            .putLong(24, 5000000000L).array()))
        assertEquals(0L, duration(ByteArray(20)))
        assertEquals(0L, duration(ByteArray(12)))
        assertEquals(0L, duration(ByteBuffer.allocate(20).putInt(12, 1000).putInt(16, -1).array()))
    }

    private fun ffmpeg(): Ffmpeg {
        val bundled = java.io.File("../desktop/resources/ffmpeg/ffmpeg.exe")
        return Ffmpeg(if (bundled.isFile) bundled.absolutePath else "ffmpeg")
    }

    @Test
    fun playbackUses1080UpgradeAndNeverDirectsVvc() {
        fun open(codec: String, allowHevc: Boolean, allowAll: Boolean = false): JSONObject {
            val mp4 = trackedMovie(if (codec == "bytevc1") "hvc1" else "vvc1")
            val device = PlaybackDeviceSession { DeviceRegister.Registered("100", "200") }
            val repo = ContentRepository(mediaClient(mp4, codec), playbackSession = device)
            val body = JSONObject().put("episodeId", "123").put("allowDirect", allowAll)
            if (allowHevc) body.put("allowDirectHevc", true)
            MediaInputs().use { inputs ->
                ffmpeg().use { encoder ->
                    PlaybackApi(repo, inputs, encoder).use { api ->
                        // 客户端即使允许任意编码，也不能直出 VVC。
                        assertTrue(api.requiresTranscode("bytevc2", false, true, true))
                        return api.open(body, 7788)
                    }
                }
            }
        }
        val direct = open("bytevc1", true)
        assertEquals(1080, direct.getInt("quality"))
        assertEquals("bytevc1", direct.getString("codec"))
        assertEquals(12345L, direct.getLong("durationMs"))
        assertFalse(direct.getBoolean("transcode"))
        assertTrue(open("bytevc1", false).getBoolean("transcode"))
        val vvc = open("vvc1", true, true)
        assertEquals("vvc1", vvc.getString("codec"))
        assertTrue(vvc.getBoolean("transcode"))
    }

    @Test
    fun seekingReplacesRunningTranscodeAndLateFinishLeavesReplacementAlive() {
        val video = RemoteVideo(OkHttpClient(), StreamInfo("https://cdn.example.org/movie", null, "720P"))
        // 回环端口保持输入等待，保证第二次 begin 时首个进程仍在运行。
        ServerSocket(0, 2, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            val url = "http://127.0.0.1:${server.localPort}/movie"
            ffmpeg().use { encoder ->
                PlaybackApi.Session(video).use { session ->
                    val first = session.begin { encoder.mp4(url) }
                    server.soTimeout = 5000
                    server.accept().use {
                        assertTrue(first.process.isAlive)
                        val second = session.begin {
                            assertFalse(first.process.isAlive)
                            encoder.mp4(url, 2.5)
                        }
                        assertEquals("STALE_SEEK", assertThrows(HttpFailure::class.java) {
                            session.begin(0, 1.0) { error("过期请求不得启动转码") }
                        }.code)
                        session.finish(first)
                        assertTrue(second.process.isAlive)
                        session.finish(second)
                        assertFalse(second.process.isAlive)
                    }
                }
            }
        }
    }

    @Test
    fun moovCodecBridgeRewritesBvc2AndBv2CToVvc1AndVvcC() {
        val fakeBv2c = box("bv2C", ByteArray(12) { it.toByte() })
        val visualEntryBody = ByteArray(78) + fakeBv2c
        val bvc2Entry = box("bvc2", visualEntryBody)
        val stsd = box("stsd", ByteArray(8) + bvc2Entry)
        val stbl = box("stbl", stsd)
        val minf = box("minf", stbl)
        val mdia = box("mdia", minf)
        val trak = box("trak", mdia)
        val moov = box("moov", trak)
        val mp4 = box("ftyp", "isom\u0000\u0000\u0002\u0000isom".toByteArray()) + moov

        val patches = MoovCodecBridge.locate(mp4.size.toLong()) { start, len ->
            mp4.copyOfRange(start.toInt(), start.toInt() + len)
        }
        assertEquals(2, patches.size)
        val patched = MoovCodecBridge.apply(mp4.copyOf(), 0L, patches)
        val asText = String(patched, Charsets.ISO_8859_1)
        assertTrue(asText.contains("vvc1"))
        assertTrue(asText.contains("vvcC"))
        assertFalse(asText.contains("bvc2"))
        assertFalse(asText.contains("bv2C"))
    }

    @Test
    fun mediaSourceSupportsHttp206PartialRangeStreaming() {
        val sampleMp4 = box("ftyp", "isom\u0000\u0000\u0002\u0000isom".toByteArray()) +
            box("moov", box("mvhd", ByteArray(100))) +
            box("mdat", ByteArray(300_000) { (it and 0xFF).toByte() })
        val mediaServer = MockWebServer()
        mediaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")!!
                val (s, e) = range.removePrefix("bytes=").split('-').map { it.toInt() }
                val end = minOf(e, sampleMp4.lastIndex)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $s-$end/${sampleMp4.size}")
                    .setBody(okio.Buffer().write(sampleMp4, s, end - s + 1))
            }
        }
        mediaServer.start()
        val http = OkHttpClient()
        val video = RemoteVideo(http, StreamInfo(mediaServer.url("/video.mp4").toString(), null, "720P")).prepare()
        val inputs = MediaInputs()
        val source = MediaSource(video)
        val attached = inputs.attach(source)
        try {
            val r = http.newCall(Request.Builder().url(attached.url).header("Range", "bytes=0-63").build()).execute()
            assertEquals(206, r.code)
            val bodyBytes = r.body!!.bytes()
            assertEquals(64, bodyBytes.size)
            assertArrayEquals(sampleMp4.copyOfRange(0, 64), bodyBytes)
            fun request(range: String) = Request.Builder().url(attached.url).header("Range", range)
            http.newCall(request("bytes=0-0").head().build()).execute().use {
                assertEquals(206, it.code)
                assertEquals("1", it.header("Content-Length"))
                assertEquals("bytes 0-0/${sampleMp4.size}", it.header("Content-Range"))
            }
            for (value in listOf("bytes=-0", "bytes=9-1", "bytes=${sampleMp4.size}-", "bytes=0-1,4-5")) {
                http.newCall(request(value).build()).execute().use {
                    assertEquals(416, it.code)
                    assertEquals("bytes */${sampleMp4.size}", it.header("Content-Range"))
                }
            }
            val reads = listOf("bytes=262140-262151" to 262140..262151,
                "bytes=-16" to (sampleMp4.size - 16)..sampleMp4.lastIndex,
                "bytes=299999-" to 299999..sampleMp4.lastIndex).map { (range, interval) ->
                java.util.concurrent.CompletableFuture.runAsync {
                    http.newCall(request(range).build()).execute().use {
                        assertEquals(206, it.code)
                        assertArrayEquals(sampleMp4.copyOfRange(interval.first, interval.last + 1), it.body!!.bytes())
                    }
                }
            }
            reads.forEach { it.get(5, java.util.concurrent.TimeUnit.SECONDS) }
            attached.close()
            http.newCall(request("bytes=0-0").build()).execute().use { assertEquals(404, it.code) }
        } finally {
            attached.close()
            source.close()
            inputs.close()
            mediaServer.shutdown()
        }
    }

    @Test
    fun bridgeEnforcesAuthCorsAndTvCastProtocol() {
        val tvMock = MockWebServer()
        tvMock.enqueue(MockResponse().setBody("""{"scope":3}"""))
        tvMock.enqueue(MockResponse().setBody("""{"items":[{"id":"777","title":"量子大秦"}]}"""))
        tvMock.enqueue(MockResponse().setBody("""{"message":"电视起播成功"}"""))
        tvMock.start()

        val tempDir = Files.createTempDirectory("desktop-bridge-test-")
        val freeRelayPort = ServerSocket(0).use { it.localPort }
        val app = DesktopBridgeApp(
            BridgeConfig(
                port = 0,
                token = "secret-token-123456",
                ffmpegPath = "non-existent-ffmpeg",
                dataDir = tempDir,
                relayPort = freeRelayPort,
            ),
        )
        app.start()
        val http = OkHttpClient()
        val jsonType = "application/json; charset=utf-8".toMediaType()
        try {
            // 1. 无 Token 请求被拒绝 401
            val unauth = http.newCall(Request.Builder().url("http://127.0.0.1:${app.port}/api/health").build()).execute()
            assertEquals(401, unauth.code)
            unauth.close()

            // 2. 带正确 Token 放行 + CORS 白名单校验（打包态仅放行 APP_ORIGIN，无 VITE_DEV_SERVER_URL 时拒绝 localhost:5173）
            val ok = http.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:${app.port}/api/health")
                    .header("Origin", HttpEndpoint.APP_ORIGIN)
                    .header("X-Bridge-Token", "secret-token-123456")
                    .build(),
            ).execute()
            assertEquals(200, ok.code)
            assertEquals(HttpEndpoint.APP_ORIGIN, ok.header("Access-Control-Allow-Origin"))
            assertTrue(ok.header("Access-Control-Allow-Headers")!!.contains("Range"))
            assertEquals("Content-Range, Content-Length, Accept-Ranges", ok.header("Access-Control-Expose-Headers"))
            val healthJson = JSONObject(ok.body!!.string())
            assertTrue(healthJson.getBoolean("ok"))
            val coverToken = healthJson.getString("coverToken")
            assertTrue(coverToken.isNotBlank())

            // 无 coverToken 访问 /api/cover 应被拒绝 401；非法外域应被拒绝 403
            http.newCall(
                Request.Builder().url("http://127.0.0.1:${app.port}/api/cover?url=https://p3-reading-sign.fqnovelpic.com/test.jpg").build(),
            ).execute().use { assertEquals(401, it.code) }
            http.newCall(
                Request.Builder().url("http://127.0.0.1:${app.port}/api/cover?url=http://169.254.169.254/latest&token=$coverToken").build(),
            ).execute().use { assertEquals(403, it.code) }

            // 2b. 本地历史写入排序、单条移除与清空
            fun postJson(path: String, body: JSONObject): JSONObject {
                http.newCall(
                    Request.Builder()
                        .url("http://127.0.0.1:${app.port}$path")
                        .header("X-Bridge-Token", "secret-token-123456")
                        .post(body.toString().toRequestBody(jsonType))
                        .build(),
                ).execute().use {
                    assertEquals(200, it.code)
                    return JSONObject(it.body!!.string())
                }
            }
            postJson("/api/account/progress", json(
                "series" to Series("101", "第一部").toJson(),
                "episodeId" to "1001", "episodeIndex" to 0, "positionMs" to 5000, "durationMs" to 60000, "episodeCount" to 10,
            ))
            Thread.sleep(10)
            postJson("/api/account/progress", json(
                "series" to Series("102", "第二部").toJson(),
                "episodeId" to "1002", "episodeIndex" to 2, "positionMs" to 12000, "durationMs" to 60000, "episodeCount" to 10,
            ))
            fun getExtras(): JSONObject = http.newCall(
                Request.Builder().url("http://127.0.0.1:${app.port}/api/extras/state")
                    .header("X-Bridge-Token", "secret-token-123456").build(),
            ).execute().use { JSONObject(it.body!!.string()) }
            val histBefore = getExtras().getJSONArray("localHistory")
            assertEquals(2, histBefore.length())
            assertEquals("102", histBefore.getJSONObject(0).getJSONObject("series").getString("id"))
            postJson("/api/extras/history/remove", json("seriesId" to "101"))
            val histMid = getExtras().getJSONArray("localHistory")
            assertEquals(1, histMid.length())
            assertEquals("102", histMid.getJSONObject(0).getJSONObject("series").getString("id"))
            postJson("/api/extras/history/clear", JSONObject())
            assertEquals(0, getExtras().getJSONArray("localHistory").length())

            val evilOrigin = http.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:${app.port}/api/health")
                    .header("Origin", "https://evil.example")
                    .header("X-Bridge-Token", "secret-token-123456")
                    .build(),
            ).execute()
            assertEquals(403, evilOrigin.code)
            evilOrigin.close()

            // 3. TV 投屏携带 Origin + X-Control-Request: 1（使用显式 127.0.0.1 避免本机 hosts 回环反解干扰）
            val consoleUrl = "http://127.0.0.1:${tvMock.port}/0123456789abcdef0123456789abcdef"
            val castPayload = JSONObject()
                .put("consoleUrl", consoleUrl)
                .put("series", Series("777", "量子大秦").toJson())
                .toString()
            val castResp = http.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:${app.port}/api/cast/tv")
                    .header("X-Bridge-Token", "secret-token-123456")
                    .post(castPayload.toRequestBody(jsonType))
                    .build(),
            ).execute()
            assertEquals(200, castResp.code)
            assertTrue(JSONObject(castResp.body!!.string()).getString("message").contains("电视起播成功"))

            val req1 = tvMock.takeRequest()
            assertEquals("1", req1.getHeader("X-Control-Request"))
            assertEquals("http://127.0.0.1:${tvMock.port}", req1.getHeader("Origin"))
        } finally {
            app.close()
            tvMock.shutdown()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun tvRelayServerValidatesTokenAndHealthEndpoint() {
        val tempDir = Files.createTempDirectory("relay-test-")
        val inputs = MediaInputs()
        val relayPort = ServerSocket(0).use { it.localPort }
        val relay = TvRelayServer(
            requestedPort = relayPort,
            ffmpegOk = { true },
            makeVideo = { info -> RemoteVideo(OkHttpClient(), info) },
            inputs = inputs,
            createHls = { _, _, _ -> error("unused in health/auth test") },
            bindHost = "127.0.0.1",
        )
        val http = OkHttpClient()
        try {
            assertEquals("RELAY_TOKEN", assertThrows(HttpFailure::class.java) { relay.start("") }.code)
            relay.start("relay-secret")
            val port = relay.status().getInt("relayPort")

            val denied = http.newCall(Request.Builder().url("http://127.0.0.1:$port/health").build()).execute()
            assertEquals(401, denied.code)
            denied.close()

            val authed = http.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/health")
                    .header("X-Relay-Token", "relay-secret")
                    .build(),
            ).execute()
            assertEquals(200, authed.code)
            val relayHealth = JSONObject(authed.body!!.string())
            assertTrue(relayHealth.getBoolean("ffmpegOk"))
            assertTrue(relayHealth.isNull("session"))

            // 浏览器 Origin 禁止调用控制面
            val originBlocked = http.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/health")
                    .header("Origin", "http://evil.example")
                    .header("X-Relay-Token", "relay-secret")
                    .build(),
            ).execute()
            assertEquals(403, originBlocked.code)
            originBlocked.close()
        } finally {
            relay.close()
            inputs.close()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun byteVc2OnlyModelReachesTranscodeAndSessionExpires() {
        val device = PlaybackDeviceSession { DeviceRegister.Registered("100", "200") }
        val media = mediaClient(trackedMovie("bvc2"), "bytevc2", "bytevc2")
        val repo = ContentRepository(media, playbackSession = device)
        val body = json("episodeId" to "123", "allowDirect" to true)
        MediaInputs().use { inputs ->
            Ffmpeg("unused", Ffmpeg.Probe("test", true, true, true, true, true)).use { encoder ->
                PlaybackApi(repo, inputs, encoder).use { api ->
                    val opened = api.open(body, 7788)
                    assertEquals("bytevc2", opened.getString("codec"))
                    assertEquals("bvc2", opened.getString("sourceCodec"))
                    assertEquals("transcode", opened.getString("mode"))
                    assertTrue(opened.getJSONObject("activeTier").getBoolean("requiresTranscode"))
                    assertTrue(opened.getString("playUrl").contains("/transcode.mp4?"))
                    val id = opened.getString("streamId")
                    assertEquals("ready", api.status(id).getString("state"))
                    api.expire(System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(31))
                    assertEquals("SESSION_CLOSED", assertThrows(HttpFailure::class.java) { api.status(id) }.code)
                }
            }
        }
    }

    @Test
    fun indexPolicyRejectsTailMalformedAndUnknownSecondTrack() {
        val trailing = box("ftyp", ByteArray(12)) + box("mdat", ByteArray(32)) + box("moov", track("bvc2"))
        fun locate(bytes: ByteArray) = MoovCodecBridge.locate(bytes.size.toLong()) { pos, size ->
            bytes.copyOfRange(pos.toInt(), pos.toInt() + size)
        }
        assertThrows(java.io.IOException::class.java) { locate(trailing) }
        assertThrows(java.io.IOException::class.java) { MoovCodecBridge.patches(box("moov", ByteArray(6))) }
        val info = StreamInfo("https://cdn.example.org/video.mp4", null, "1080P")
        MediaSource(RemoteVideo(mediaClient(trailing), info)).use { source ->
            assertThrows(java.io.IOException::class.java) { source.prepare() }
        }
        MediaSource(RemoteVideo(mediaClient(trackedMovie("avc1", "av01")), info)).use { source ->
            assertEquals("UNSUPPORTED_TRACK", assertThrows(HttpFailure::class.java) { source.prepare() }.code)
        }
        val movie = trackedMovie("avc1", "bvc2")
        val patches = locate(movie)
        assertEquals(2, patches.size)
        val start = patches.first().offset + 1
        assertArrayEquals("vc".toByteArray(), MoovCodecBridge.apply(ByteArray(2), start, patches))
    }

    @Test
    fun expiredUpstreamRangeDoesNotCommitPartialSuccess() {
        val bytes = trackedMovie("avc1") + ByteArray(300_000)
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val builder = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("fixture")
            if (req.header("Range") == "bytes=0-262143") {
                builder.code(206).header("Content-Range", "bytes 0-262143/${bytes.size}")
                    .body(bytes.copyOf(262144).toResponseBody())
            } else {
                builder.code(403).body("".toResponseBody())
            }
            builder.build()
        }.build()
        val info = StreamInfo("https://cdn.example.org/test.mp4", null, "1080P")
        MediaSource(RemoteVideo(http, info), http).use { source ->
            source.prepare()
            val local = OkHttpClient()
            MediaInputs().use { inputs ->
                inputs.attach(source).use { input ->
                    val request = Request.Builder().url(input.url).header("Range", "bytes=262144-262150").build()
                    local.newCall(request).execute().use { response ->
                        assertEquals(410, response.code)
                        assertEquals("SOURCE_EXPIRED", JSONObject(response.body!!.string()).getString("code"))
                    }
                }
                assertEquals(1, source.read(0, 1).size)
            }
        }
    }

    @Test
    fun transcodeRejectsInitOnlyAndMissingExecutable() {
        val init = box("ftyp", ByteArray(12)) + box("moov", ByteArray(32))
        assertEquals("FFMPEG_FRAGMENT", assertThrows(HttpFailure::class.java) {
            firstFragment(init.inputStream())
        }.code)
        assertFalse(validTranscodeEnd(200, 8000, 120000))
        assertFalse(validTranscodeEnd(0, 500, 500))
        assertTrue(validTranscodeEnd(12, 480, 500))
        assertTrue(validTranscodeEnd(12, 480, 0))
        assertEquals(119.5, seekOffset(119.5, 120000), 0.0001)
        assertEquals(119.9, seekOffset(120.0, 120000), 0.0001)
        assertEquals(20.0, seekOffset(20.0, 0), 0.0001)
        assertThrows(IllegalArgumentException::class.java) { seekOffset(Double.NaN, 0) }
        Ffmpeg("missing-ffmpeg-${newToken()}").use { encoder ->
            assertFalse(encoder.probe.available)
            val video = RemoteVideo(OkHttpClient(), StreamInfo("https://cdn.example.org/movie", null, "720P"))
            PlaybackApi.Session(video).use { session ->
                assertEquals("FFMPEG_START", assertThrows(HttpFailure::class.java) {
                    session.begin(3, 1.0) { encoder.mp4("http://127.0.0.1/movie") }
                }.code)
                assertEquals("failed", session.status().getString("state"))
                assertEquals(3L, session.status().getLong("generation"))
            }
        }
    }

    @Test
    fun relayExpiryReclaimsHlsAndRejectsOldSeek() {
        val directory = Files.createTempDirectory("bridge-relay-test-")
        var now = 0L
        val http = OkHttpClient()
        val videoHttp = mediaClient(trackedMovie("avc1"))
        try {
            MediaInputs().use { inputs ->
                TvRelayServer(0, { true }, { RemoteVideo(videoHttp, it) }, inputs,
                    { _, _, _ -> HlsOutput(Files.createTempDirectory(directory, "test-"), java.io.Closeable { }) },
                    "127.0.0.1", { now }).use { relay ->
                    relay.start("test-token")
                    val port = relay.status().getInt("port")
                    fun post(path: String, body: JSONObject): Response {
                        val req = Request.Builder().url("http://127.0.0.1:$port$path").header("X-Relay-Token", "test-token")
                            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
                        return http.newCall(req).execute()
                    }
                    val id = post("/session", json("url" to "https://cdn.example.org/video.mp4")).use {
                        assertEquals(200, it.code)
                        JSONObject(it.body!!.string()).getString("sessionId")
                    }
                    post("/session/$id/seek", json("offsetSec" to 1, "generation" to 2)).use { assertEquals(200, it.code) }
                    post("/session/$id/seek", json("offsetSec" to 0, "generation" to 1)).use { assertEquals(409, it.code) }
                    now = java.util.concurrent.TimeUnit.MINUTES.toNanos(6)
                    relay.expire()
                    assertEquals("RELAY_EXPIRED", relay.status().getJSONObject("failure").getString("code"))
                    assertEquals(0L, Files.list(directory).use { it.count() })
                }
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun castRejectsUntrustedTargetsAndOccupiedPortIsDiagnosed() {
        for (host in listOf("example.org", "8.8.8.8", "169.254.169.254", "user@192.168.0.2")) {
            assertThrows(HttpFailure::class.java) { TvCastApi.validate("http://$host:12345/0123456789abcdef") }
        }
        assertEquals("192.168.0.2", TvCastApi.validate("http://192.168.0.2:12345/0123456789abcdef").host)
        ServerSocket(0, 2, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            assertEquals("PORT_IN_USE", assertThrows(HttpFailure::class.java) {
                HttpEndpoint("127.0.0.1", server.localPort, "port-test").use { }
            }.code)
        }
    }

    @Test
    fun corruptStateIsPreservedAndHistoryFlushesOnClose() {
        val directory = Files.createTempDirectory("bridge-state-test-")
        try {
            val path = directory.resolve("state.json")
            Files.writeString(path, "{broken")
            LocalState(directory).use {
                assertFalse(it.hidden("1"))
                it.set("hidden", "1", json("id" to "1"))
                it.set("localHistory", "1", json("positionMs" to 20))
                it.set("localHistory", "1", json("positionMs" to 30))
            }
            val saved = Files.newDirectoryStream(directory, "state.json.corrupt-*").use { it.single() }
            assertEquals("{broken", Files.readString(saved))
            LocalState(directory).use {
                assertTrue(it.hidden("1"))
                assertEquals(30, it.values("localHistory").single().getInt("positionMs"))
                assertFalse(it.snapshot().has("localHistory"))
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun danmakuAcceptsLongEpisodesAndRejectsInvalidBounds() {
        val directory = Files.createTempDirectory("bridge-danmaku-test-")
        try {
            val session = PlaybackDeviceSession {
                DeviceRegister.Registered("333", "444", cookies = mapOf("ttreq" to "anonymous-test"))
            }
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val body = JSONObject().put("code", 0).put(
                    "data",
                    JSONObject()
                        .put("extra", JSONObject().put("next_query_danmaku_list_time", 900_000))
                        .put("common_list_info", JSONObject().put("cursor", "").put("has_more", false))
                        .put("data_list", org.json.JSONArray()),
                ).toString()
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody()).build()
            }.build()
            LocalState(directory).use { local ->
                val catalog = CatalogApi(
                    ContentRepository(http = http, playbackSession = session),
                    local,
                    AccountApi(directory, http, local),
                    session,
                )
                val ok = catalog.danmaku(
                    mapOf("seriesId" to "123456", "episodeId" to "234567", "startMs" to "600000", "durationMs" to "900000"),
                )
                assertEquals(900_000L, ok.getLong("nextMS"))
                assertFalse(ok.getBoolean("hasMore"))

                assertThrows(IllegalArgumentException::class.java) {
                    catalog.danmaku(
                        mapOf("seriesId" to "123456", "episodeId" to "234567", "startMs" to "600000", "durationMs" to "600000"),
                    )
                }
                val invalid = assertThrows(HttpFailure::class.java) {
                    catalog.danmaku(
                        mapOf("seriesId" to "123456", "episodeId" to "234567", "startMs" to "0", "durationMs" to "7200001"),
                    )
                }
                assertEquals(400, invalid.status)
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun coverProxyConvertsHeicCachesByPathAndRejectsUntrustedHosts() {
        val dir = Files.createTempDirectory("cover-proxy-test-")
        try {
            val upstreamHits = java.util.concurrent.atomic.AtomicInteger()
            val convertHits = java.util.concurrent.atomic.AtomicInteger()
            val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 16)
            val fakeHeic = byteArrayOf(0, 0, 0, 24) + "ftypheic".toByteArray() + ByteArray(16)
            val upstreamClient = OkHttpClient.Builder().addInterceptor { chain ->
                val url = chain.request().url
                val hit = upstreamHits.incrementAndGet()
                val body = if (url.encodedPath.endsWith(".heic")) fakeHeic else fakeJpeg
                val ct = if (url.encodedPath.endsWith(".heic")) "image/heic" else "image/jpeg"
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .header("Content-Type", ct)
                    .header("X-Hit", hit.toString())
                    .body(body.toResponseBody()).build()
            }.build()
            val proxy = CoverProxy(dir, upstreamClient, convertHeic = { input ->
                assertArrayEquals(fakeHeic, input)
                convertHits.incrementAndGet()
                fakeJpeg
            })
            assertThrows(HttpFailure::class.java) { proxy.validateUrl("https://evil.example.com/a.jpg") }
            assertThrows(HttpFailure::class.java) { proxy.validateUrl("http://127.0.0.1/a.jpg") }
            assertThrows(HttpFailure::class.java) { proxy.validateUrl("http://p3-reading-sign.fqnovelpic.com:8080/a.jpg") }
            assertTrue(CoverProxy.isAllowedHost("p3-reading-sign.fqnovelpic.com"))

            val server = HttpEndpoint("127.0.0.1", 0, "cover-test")
            server.start { exchange -> proxy.serve(exchange) }
            val caller = OkHttpClient()
            try {
                // 不同签名参数指向同一 HEIC 路径：首次下载+转码，第二次直接命中 host+path 缓存
                val u1 = "https://p3-reading-sign.fqnovelpic.com/novel-pic/abc.heic?x-signature=sig1"
                val u2 = "https://p3-reading-sign.fqnovelpic.com/novel-pic/abc.heic?x-signature=sig2"
                fun fetchCover(targetUrl: String, tok: String = proxy.token): Pair<Int, Pair<String?, ByteArray>> {
                    val encoded = java.net.URLEncoder.encode(targetUrl, Charsets.UTF_8)
                    val req = Request.Builder()
                        .url("http://127.0.0.1:${server.port}/api/cover?url=$encoded&token=$tok").build()
                    caller.newCall(req).execute().use {
                        return it.code to (it.header("Content-Type") to (it.body?.bytes() ?: ByteArray(0)))
                    }
                }
                assertEquals(401, fetchCover(u1, "wrong-token").first)
                val r1 = fetchCover(u1)
                assertEquals(200, r1.first)
                assertEquals("image/jpeg", r1.second.first)
                assertArrayEquals(fakeJpeg, r1.second.second)
                val r2 = fetchCover(u2)
                assertEquals(200, r2.first)
                assertEquals("image/jpeg", r2.second.first)
                assertArrayEquals(fakeJpeg, r2.second.second)
                assertEquals(1, upstreamHits.get())
                assertEquals(1, convertHits.get())

                // JPEG 原图直出透传
                val j1 = fetchCover("https://p6-novel.byteimg.com/cover/demo.jpg?x-expires=999")
                assertEquals(200, j1.first)
                assertEquals("image/jpeg", j1.second.first)
                assertEquals(2, upstreamHits.get())
                assertEquals(1, convertHits.get())
            } finally {
                server.close()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun catalogCacheDeduplicatesRepeatedQueriesAndPlaybackPrefersNonVvcAndAvoidsVvcWhenRequested() {
        val mp4 = trackedMovie("hvc1", "vvc1")
        val modelHits = java.util.concurrent.atomic.AtomicInteger()
        val detailHits = java.util.concurrent.atomic.AtomicInteger()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            when {
                request.url.host == "cdn.example.org" -> {
                    response.code(206).header("Content-Range", "bytes 0-${mp4.lastIndex}/${mp4.size}")
                        .body(mp4.toResponseBody())
                }
                request.url.encodedPath == "/reading/bookapi/multi-detail/v1/" -> {
                    val data = org.json.JSONArray().put(
                        JSONObject()
                            .put("book_id", "999001").put("book_name", "缓存测试剧")
                            .put("thumb_url", "https://p3-reading-sign.fqnovelpic.com/a.jpg")
                            .put("abstract", "简介").put("chapter_number", 2),
                    )
                    response.body(JSONObject().put("code", 0).put("data", data).toString().toResponseBody())
                }
                request.url.encodedPath == "/reading/bookapi/directory/all_items/v/" -> {
                    detailHits.incrementAndGet()
                    val list = org.json.JSONArray(listOf("111", "222").map { JSONObject().put("item_id", it) })
                    response.body(JSONObject().put("code", 0).put("message", "SUCCESS")
                        .put("data", JSONObject().put("item_data_list", list)).toString().toResponseBody())
                }
                request.url.encodedPath == "/detail" -> {
                    detailHits.incrementAndGet()
                    val detailJson = JSONObject()
                        .put("series_id", "999001").put("series_name", "缓存测试剧")
                        .put("series_cover", "https://p3-reading-sign.fqnovelpic.com/a.jpg")
                        .put("series_intro", "简介").put("episode_cnt", 2)
                        .put("vid_list", org.json.JSONArray(listOf("111", "222")))
                    val html = "<script>_ROUTER_DATA=" + JSONObject().put("loaderData",
                        JSONObject().put("detail_page", JSONObject().put("seriesDetail", detailJson))) + ";</script>"
                    response.body(html.toResponseBody())
                }
                else -> {
                    modelHits.incrementAndGet()
                    // 同 1080P 下返回高码率 vvc1 与次码率 bytevc1，验证默认优先非 VVC；avoidVvc=true 亦排除 VVC
                    val model = """{"video_list":[
                        {"codec_type":"vvc1","vwidth":1080,"vheight":1920,"bitrate":2500000,"main_url":"https://cdn.example.org/vvc1080.mp4"},
                        {"codec_type":"bytevc1","vwidth":1080,"vheight":1920,"bitrate":1500000,"main_url":"https://cdn.example.org/hevc1080.mp4"}
                    ]}"""
                    val data = if (request.method == "POST") """{"video_model":$model}""" else """{"123":{"video_model":$model}}"""
                    response.body("""{"code":0,"data":$data}""".toResponseBody())
                }
            }
            response.build()
        }.build()

        val dir = Files.createTempDirectory("catalog-play-test-")
        try {
            val device = PlaybackDeviceSession { DeviceRegister.Registered("100", "200") }
            val repo = ContentRepository(http, playbackSession = device)
            LocalState(dir).use { local ->
                val account = AccountApi(dir, http, local)
                val catalog = CatalogApi(repo, local, account, device)
                catalog.detail(mapOf("seriesId" to "999001", "includeRelated" to "0"))
                catalog.detail(mapOf("seriesId" to "999001", "includeRelated" to "0"))
                assertEquals(1, detailHits.get())
                catalog.detail(mapOf("seriesId" to "999001", "includeRelated" to "0", "fresh" to "1"))
                assertEquals(2, detailHits.get())
                account.close()
            }
            MediaInputs().use { inputs ->
                ffmpeg().use { encoder ->
                    PlaybackApi(repo, inputs, encoder).use { api ->
                        val res = api.open(JSONObject().put("episodeId", "123").put("allowDirectHevc", true), 7788)
                        assertEquals("bytevc1", res.getString("codec"))
                        val avoided = api.open(JSONObject().put("episodeId", "123").put("avoidVvc", true), 7788)
                        assertEquals("bytevc1", avoided.getString("codec"))
                    }
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun smsLoginUsesPhonePassportMapsFailuresAndKeepsRetryableAttempt() {
        val mapped = bridgeFailure(com.hongguotv.core.PhoneLogin.Failure("验证码错误（错误码 1102）", 1102, true, 0))
        assertEquals(400, mapped.status)
        assertEquals("SMS_FAILED", mapped.code)
        assertTrue(mapped.payload().getBoolean("canRetryCode"))

        val limited = bridgeFailure(com.hongguotv.core.PhoneLogin.Failure("操作频繁", 7, false, 90))
        assertEquals(429, limited.status)
        assertEquals(90, limited.payload().getInt("retrySeconds"))

        val dir = Files.createTempDirectory("sms-login-test-")
        try {
            var verifyCalls = 0
            var sentMobile = ""
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val res = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                when {
                    req.url.host == "security.snssdk.com" && req.url.encodedPath.contains("/send_code/") -> {
                        sentMobile = req.url.queryParameter("mobile").orEmpty()
                        res.body("""{"message":"success","data":{"mobile":"138******00","retry_time":60,"mobile_ticket":"tk1"}}""".toResponseBody())
                    }
                    req.url.host == "security.snssdk.com" && req.url.encodedPath.contains("/sms_login/") -> {
                        verifyCalls++
                        if (verifyCalls == 1) {
                            res.body("""{"message":"error","data":{"error_code":1102,"description":"验证码错误"}}""".toResponseBody())
                        } else {
                            res.addHeader("Set-Cookie", "sessionid=sms-ok-sid; Path=/")
                            res.body("""{"message":"success","data":{}}""".toResponseBody())
                        }
                    }
                    req.url.encodedPath.contains("/reading/user/info/v1/") -> {
                        res.body("""{"code":0,"data":{"biz_user_id":"u888","user_name":"桌面影迷"}}""".toResponseBody())
                    }
                    else -> res.body("""{"code":0,"data":{}}""".toResponseBody())
                }
                res.build()
            }.build()
            LocalState(dir).use { local ->
                AccountApi(dir, http, local).use { api ->
                    assertEquals("INVALID_MOBILE", assertThrows(HttpFailure::class.java) {
                        api.smsSend(JSONObject().put("mobile", "12345"))
                    }.code)

                    val sent = api.smsSend(JSONObject().put("mobile", "138 0013-8000"))
                    assertEquals("13800138000", sentMobile)
                    assertEquals("138******00", sent.getString("maskedMobile"))
                    val loginId = sent.getString("loginId")

                    val wrong = assertThrows(com.hongguotv.core.PhoneLogin.Failure::class.java) {
                        api.smsVerify(JSONObject().put("loginId", loginId).put("code", "000000"))
                    }
                    assertTrue(wrong.canRetryCode)

                    // 验证码错误（1102）后无需重发短信，修正验证码即可完成登录。
                    val ok = api.smsVerify(JSONObject().put("loginId", loginId).put("code", "123456"))
                    assertTrue(ok.getBoolean("signedIn"))
                    assertEquals("桌面影迷", ok.getJSONObject("profile").getString("nickname"))
                    assertTrue(ok.getBoolean("deviceReady"))
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun reservationUnreserveAcceptsNamespacedIdAndConfirmsRemoval() {
        validateReservationId("reservation:123456")
        validateReservationId("751234567890")
        assertThrows(IllegalArgumentException::class.java) { validateReservationId("other:123456") }
        assertThrows(IllegalArgumentException::class.java) { validateReservationId("abc") }

        val dir = Files.createTempDirectory("desktop-reserve-test-")
        try {
            var pendingList = mutableListOf(
                """{"item_id":"123456","item_type":3,"is_online":false,"name":"待上线新季"}""",
            )
            val unreservePayloads = mutableListOf<Long>()
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val res = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                when (req.url.encodedPath) {
                    "/reading/user/subscribe/list/v0/" -> {
                        val isOnline = req.url.queryParameter("is_online") == "true"
                        val items = if (isOnline) "" else pendingList.joinToString(",")
                        res.body("""{"code":0,"data":{"has_more":false,"subscribe_items":[$items]}}""".toResponseBody())
                    }
                    "/reading/bookapi/search/uncover_subscribe/v1/" -> {
                        val buf = okio.Buffer().apply { req.body!!.writeTo(this) }
                        val parsed = java.util.zip.GZIPInputStream(buf.inputStream()).bufferedReader().use { JSONObject(it.readText()) }
                        val id = parsed.getLong("item_id")
                        if (parsed.getInt("op_type") == 2) {
                            unreservePayloads += id
                            pendingList.clear()
                        } else {
                            pendingList = mutableListOf(
                                """{"item_id":"$id","item_type":3,"is_online":false,"name":"新预约测试剧"}""",
                            )
                        }
                        res.body("""{"code":0}""".toResponseBody())
                    }
                    else -> res.body("""{"code":0,"data":{}}""".toResponseBody())
                }
                res.build()
            }.build()
            LocalState(dir).use { local ->
                AccountApi(dir, http, local).use { api ->
                    // 注入已登录会话凭据验证 reserve / unreserve 全链路
                    val credsField = AccountApi::class.java.getDeclaredField("currentCredentials").apply { isAccessible = true }
                    credsField.set(api, com.hongguotv.core.AccountCredentials("sessionid=test"))

                    val unres = api.unreserve(JSONObject().put("seriesId", "reservation:123456"))
                    assertTrue(unres.getBoolean("ok"))
                    assertTrue(unres.getBoolean("confirmed"))
                    assertEquals(listOf(123456L), unreservePayloads)

                    val work = JSONObject()
                        .put("series", Series("987654", "新预约测试剧").toJson())
                        .put("upcoming", true)
                        .put("season", "第2季")
                    val reserved = api.reserve(JSONObject().put("work", work))
                    assertTrue(reserved.getBoolean("ok"))
                    assertTrue(reserved.getBoolean("confirmed"))
                    assertEquals(1, reserved.getJSONArray("pendingReservations").length())
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun ffmpegWatchdogPauseResumeDoesNotKillHealthyProcessAndBoundsThreads() {
        var now = 0L
        val bundled = java.io.File("../desktop/resources/ffmpeg/ffmpeg.exe")
        val exe = if (bundled.isFile) bundled.absolutePath else "ffmpeg"
        ServerSocket(0, 2, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            val url = "http://127.0.0.1:${server.localPort}/movie"
            Ffmpeg(exe, clock = { now }).use { encoder ->
                assertTrue(encoder.configuredThreads in 1..4)
                val job = encoder.mp4(url)
                try {
                    server.soTimeout = 5000
                    server.accept().use {
                        assertTrue(job.process.isAlive)
                        job.activity()
                        job.setClientWriting(true)
                        // 模拟暂停 120 秒（远超 45 秒常规阈值，但在 1800 秒背压窗口内）
                        now = java.util.concurrent.TimeUnit.SECONDS.toNanos(120)
                        job.checkTimeout()
                        assertTrue("暂停 120s 不应被看门狗误杀", job.process.isAlive)

                        // 恢复播放：setClientWriting(false) 必须先刷新 lastData 再清标志，避免竞态误杀
                        job.setClientWriting(false)
                        job.checkTimeout()
                        assertTrue("解除暂停瞬间不应因竞态被 45s 阈值误杀", job.process.isAlive)

                        now = java.util.concurrent.TimeUnit.SECONDS.toNanos(164)
                        job.checkTimeout()
                        assertTrue("恢复后 44s 内仍应存活", job.process.isAlive)

                        // 非 clientWriting 状态下超过 45s 真卡死应立即终止
                        now = java.util.concurrent.TimeUnit.SECONDS.toNanos(166)
                        job.checkTimeout()
                        assertTrue(job.process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS))
                        assertFalse("真实卡死超过 45s 必须结束进程", job.process.isAlive)
                    }
                } finally {
                    job.close()
                }
            }
        }
    }

    @Test
    fun streamingClientsClearCallTimeoutAndEnforcePublicAddressGuard() {
        val apiHttp = OkHttpClient.Builder()
            .connectTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
            .cookieJar(com.hongguotv.core.MemoryCookies())
            .build()

        val streamHttp = streamingHttpClient(apiHttp)
        assertEquals(0, streamHttp.callTimeoutMillis)
        assertEquals(10_000, streamHttp.connectTimeoutMillis)
        assertEquals(30_000, streamHttp.readTimeoutMillis)
        assertSame(okhttp3.CookieJar.NO_COOKIES, streamHttp.cookieJar)

        val relayHttp = TvRelayServer.mediaHttp(apiHttp)
        assertEquals(0, relayHttp.callTimeoutMillis)
        assertEquals(10_000, relayHttp.connectTimeoutMillis)
        assertEquals(30_000, relayHttp.readTimeoutMillis)
        assertSame(okhttp3.CookieJar.NO_COOKIES, relayHttp.cookieJar)
        assertEquals(java.net.Proxy.NO_PROXY, relayHttp.proxy)

        val privateAndReserved = listOf(
            "127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.1.1",
            "169.254.169.254", "100.64.0.1", "100.127.255.254",
            "198.18.0.1", "0.0.0.0", "224.0.0.1",
            "::1", "fe80::1", "fc00::1", "fd12:3456::1",
            "2002:c000:0201::1", "2001:0000:4136::1", "2001:db8::1",
        )
        for (ip in privateAndReserved) {
            assertFalse("应拦截非公网地址: $ip", PublicAddressGuard.isPublic(java.net.InetAddress.getByName(ip)))
        }
        for (ip in listOf("1.1.1.1", "8.8.8.8", "223.5.5.5", "2400:3200::1")) {
            assertTrue("应放行公网地址: $ip", PublicAddressGuard.isPublic(java.net.InetAddress.getByName(ip)))
        }
    }

    @Test
    fun coverProxyIsolatesCookiesBlocksDnsRebindingSsrfAndHttpsDowngrade() {
        val dir = Files.createTempDirectory("cover-ssrf-test-")
        try {
            val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 16)
            var cookieLoaded = false
            var cookieSaved = false
            var sawCookieHeader = false
            val sessionJar = object : okhttp3.CookieJar {
                override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<okhttp3.Cookie>) {
                    cookieSaved = true
                }

                override fun loadForRequest(url: okhttp3.HttpUrl): List<okhttp3.Cookie> {
                    cookieLoaded = true
                    return listOf(
                        okhttp3.Cookie.Builder()
                            .name("sessionid")
                            .value("secret-session")
                            .domain("snssdk.com")
                            .build(),
                    )
                }
            }
            val cookieBaseHttp = OkHttpClient.Builder()
                .cookieJar(sessionJar)
                .addInterceptor { chain ->
                    val req = chain.request()
                    if (req.header("Cookie") != null) sawCookieHeader = true
                    if (req.url.encodedPath == "/downgrade.jpg") {
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(302).message("Found")
                            .header("Location", "http://p3-reading-sign.fqnovelpic.com/plain.jpg")
                            .body("".toResponseBody()).build()
                    } else {
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .header("Content-Type", "image/jpeg")
                            .header("Set-Cookie", "sessionid=mutated; Path=/")
                            .body(fakeJpeg.toResponseBody()).build()
                    }
                }
                .build()
            val proxy = CoverProxy(dir, cookieBaseHttp, convertHeic = { it })
            assertSame(okhttp3.CookieJar.NO_COOKIES, proxy.coverHttp.cookieJar)

            val server = HttpEndpoint("127.0.0.1", 0, "cover-sec-test")
            server.start { exchange -> proxy.serve(exchange) }
            val caller = OkHttpClient()
            try {
                val enc = java.net.URLEncoder.encode("https://cdn.snssdk.com/cover/safe.jpg", Charsets.UTF_8)
                caller.newCall(
                    Request.Builder().url("http://127.0.0.1:${server.port}/api/cover?url=$enc&token=${proxy.token}").build(),
                ).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertArrayEquals(fakeJpeg, resp.body!!.bytes())
                }
                assertFalse("封面代理不得读取主会话 Cookie", cookieLoaded)
                assertFalse("封面代理不得回写主会话 Cookie", cookieSaved)
                assertFalse("封面请求不得携带 Cookie 头", sawCookieHeader)

                val encDown = java.net.URLEncoder.encode("https://p3-reading-sign.fqnovelpic.com/downgrade.jpg", Charsets.UTF_8)
                caller.newCall(
                    Request.Builder().url("http://127.0.0.1:${server.port}/api/cover?url=$encDown&token=${proxy.token}").build(),
                ).execute().use { resp ->
                    assertEquals(502, resp.code)
                    assertEquals("COVER_REDIRECT", JSONObject(resp.body!!.string()).getString("code"))
                }
            } finally {
                server.close()
            }

            // DNS 重绑定解析到回环/元数据/CGNAT 地址必须在建连前被拦截
            val rebindDir = Files.createTempDirectory("cover-rebind-test-")
            try {
                val rebindHttp = OkHttpClient.Builder()
                    .dns(object : okhttp3.Dns {
                        override fun lookup(hostname: String): List<java.net.InetAddress> = listOf(
                            java.net.InetAddress.getByName("127.0.0.1"),
                            java.net.InetAddress.getByName("169.254.169.254"),
                            java.net.InetAddress.getByName("100.64.0.1"),
                        )
                    })
                    .build()
                val rebindProxy = CoverProxy(rebindDir, rebindHttp, convertHeic = { it })
                val thrown = assertThrows(java.net.UnknownHostException::class.java) {
                    rebindProxy.coverHttp.newCall(
                        Request.Builder().url("https://p3-reading-sign.fqnovelpic.com/rebind.jpg").build(),
                    ).execute()
                }
                assertTrue(thrown.message.orEmpty().contains("内部地址"))
            } finally {
                rebindDir.toFile().deleteRecursively()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun playbackPrefetchCacheKeyIncludesMaxQualityAndEvictsLruAtSessionLimit() {
        val mp4 = trackedMovie("hvc1")
        val postHits = java.util.concurrent.atomic.AtomicInteger()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK")
            if (request.url.host == "cdn.example.org") {
                response.code(206).header("Content-Range", "bytes 0-${mp4.lastIndex}/${mp4.size}")
                    .body(mp4.toResponseBody())
            } else {
                val primary = request.method == "POST"
                if (primary) postHits.incrementAndGet()
                val quality = if (primary) 720 else 1080
                val codec = if (primary) "h264" else "bytevc1"
                val model = """{"video_list":[{"codec_type":"$codec","vwidth":$quality,"vheight":1920,
                    "bitrate":1500000,"main_url":"https://cdn.example.org/$quality.mp4"}]}"""
                val data = if (primary) {
                    """{"video_model":$model}"""
                } else {
                    """{"123":{"video_model":$model},"456":{"video_model":$model}}"""
                }
                response.code(200).body("""{"code":0,"data":$data}""".toResponseBody())
            }
            response.build()
        }.build()

        val device = PlaybackDeviceSession { DeviceRegister.Registered("100", "200") }
        val repo = ContentRepository(http, playbackSession = device)
        val probe = Ffmpeg.Probe("test", true, true, true, true, true)
        MediaInputs().use { inputs ->
            Ffmpeg("unused", probe).use { encoder ->
                PlaybackApi(repo, inputs, encoder).use { api ->
                    // 1. 以 720P 播放 123 并预取下一集 456（仅缓存 720P 阶梯）
                    val first = api.open(
                        json(
                            "episodeId" to "123",
                            "maxQuality" to 720,
                            "allowDirectHevc" to true,
                            "nextEpisodeIds" to org.json.JSONArray(listOf("456")),
                        ),
                        7788,
                    )
                    assertEquals(720, first.getInt("quality"))
                    val waitDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(4)
                    while (!api.hasPrefetched("456", 720, true) && System.nanoTime() < waitDeadline) {
                        Thread.sleep(15)
                    }
                    assertTrue("后台应按 (456, 720, includeVvc=true) 写入预取缓存", api.hasPrefetched("456", 720, true))
                    assertFalse("不同 maxQuality 不应命中同一预取键", api.hasPrefetched("456", 1080, true))

                    // 2. 切换至 1080P 打开 456：必须绕过 720P 预取缓存并拉取 1080P 升级流
                    val upgraded = api.open(
                        json("episodeId" to "456", "maxQuality" to 1080, "allowDirectHevc" to true),
                        7788,
                    )
                    assertEquals(1080, upgraded.getInt("quality"))
                    assertTrue("720P 预取缓存不应被 1080P 请求误消费", api.hasPrefetched("456", 720, true))

                    // 3. 以 720P 打开 456：直接命中预取缓存（零新增 POST 网络请求）
                    val postsBeforeHit = postHits.get()
                    val hit720 = api.open(
                        json("episodeId" to "456", "maxQuality" to 720, "allowDirectHevc" to true),
                        7788,
                    )
                    assertEquals(720, hit720.getInt("quality"))
                    assertEquals(postsBeforeHit, postHits.get())

                    // 4. 超过 24 个会话上限时自动淘汰最久未活动会话（LRU），而不是 409 拒绝
                    val ids = mutableListOf(first.getString("streamId"), upgraded.getString("streamId"), hit720.getString("streamId"))
                    repeat(23) {
                        ids += api.open(json("episodeId" to "123", "maxQuality" to 720, "allowDirectHevc" to true), 7788).getString("streamId")
                    }
                    assertEquals(26, ids.size)
                    assertEquals("SESSION_CLOSED", assertThrows(HttpFailure::class.java) { api.status(ids.first()) }.code)
                    assertEquals("ready", api.status(ids.last()).getString("state"))
                }
            }
        }
    }

    @Test
    fun httpEndpointRejectsOriginNullAllowsAppOriginAndOmitsAcaoOn401() {
        val tempDir = Files.createTempDirectory("desktop-cors-test-")
        val freeRelayPort = ServerSocket(0).use { it.localPort }
        val app = DesktopBridgeApp(
            BridgeConfig(
                port = 0,
                token = "secret-cors-token-999",
                ffmpegPath = "non-existent-ffmpeg",
                dataDir = tempDir,
                relayPort = freeRelayPort,
            ),
        )
        app.start()
        val http = OkHttpClient()
        try {
            val healthUrl = "http://127.0.0.1:${app.port}/api/health"

            // 1. 严格拒绝 Origin: null（GET 与 OPTIONS 均返回 403 且无 ACAO）
            http.newCall(
                Request.Builder().url(healthUrl)
                    .header("Origin", "null")
                    .header("X-Bridge-Token", "secret-cors-token-999")
                    .build(),
            ).execute().use { resp ->
                assertEquals(403, resp.code)
                assertNull(resp.header("Access-Control-Allow-Origin"))
                assertEquals("ORIGIN_DENIED", JSONObject(resp.body!!.string()).getString("code"))
            }
            http.newCall(
                Request.Builder().url(healthUrl)
                    .method("OPTIONS", null)
                    .header("Origin", "null")
                    .build(),
            ).execute().use { resp ->
                assertEquals(403, resp.code)
                assertNull(resp.header("Access-Control-Allow-Origin"))
            }

            // 2. 放行打包版专用安全协议 Origin: hongguo-app://local（含 OPTIONS 预检与 Private Network Access）
            http.newCall(
                Request.Builder().url(healthUrl)
                    .method("OPTIONS", null)
                    .header("Origin", HttpEndpoint.APP_ORIGIN)
                    .header("Access-Control-Request-Private-Network", "true")
                    .build(),
            ).execute().use { resp ->
                assertEquals(204, resp.code)
                assertEquals(HttpEndpoint.APP_ORIGIN, resp.header("Access-Control-Allow-Origin"))
                assertEquals("true", resp.header("Access-Control-Allow-Private-Network"))
            }
            http.newCall(
                Request.Builder().url(healthUrl)
                    .header("Origin", HttpEndpoint.APP_ORIGIN)
                    .header("X-Bridge-Token", "secret-cors-token-999")
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals(HttpEndpoint.APP_ORIGIN, resp.header("Access-Control-Allow-Origin"))
            }

            // 2b. 未配置 VITE_DEV_SERVER_URL 时，打包态必须拒绝 http://localhost:5173 防止本机 5173 端口越权
            assertEquals("http://localhost:5173", HttpEndpoint.resolveDevOrigin("http://localhost:5173/"))
            assertNull(HttpEndpoint.resolveDevOrigin(null))
            if (HttpEndpoint.devOrigin == null) {
                http.newCall(
                    Request.Builder().url(healthUrl)
                        .header("Origin", "http://localhost:5173")
                        .header("X-Bridge-Token", "secret-cors-token-999")
                        .build(),
                ).execute().use { resp ->
                    assertEquals(403, resp.code)
                    assertNull("打包态未配 devOrigin 时不得放行 localhost:5173", resp.header("Access-Control-Allow-Origin"))
                }
            }

            // 3. 未鉴权 401 绝不输出 Access-Control-Allow-Origin（防止指纹探测）
            for (origin in listOfNotNull(HttpEndpoint.APP_ORIGIN, HttpEndpoint.devOrigin)) {
                http.newCall(
                    Request.Builder().url(healthUrl)
                        .header("Origin", origin)
                        .build(),
                ).execute().use { resp ->
                    assertEquals(401, resp.code)
                    assertNull("401 未鉴权响应不得携带 ACAO", resp.header("Access-Control-Allow-Origin"))
                    assertNull("401 未鉴权响应不得携带 ACAH", resp.header("Access-Control-Allow-Headers"))
                }
                http.newCall(
                    Request.Builder().url("http://127.0.0.1:${app.port}/api/cover?url=https://p3-reading-sign.fqnovelpic.com/a.jpg")
                        .header("Origin", origin)
                        .build(),
                ).execute().use { resp ->
                    assertEquals(401, resp.code)
                    assertNull("/api/cover 401 不得携带 ACAO", resp.header("Access-Control-Allow-Origin"))
                }
            }
        } finally {
            app.close()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun unreservePartialReadbackFailureNeverFailsOpenAndRespectsRequestScopeCancel() {
        val dir = Files.createTempDirectory("desktop-unreserve-p1-")
        try {
            var failOnline = false
            var failPending = false
            var keepItemInPending = false
            var onPendingReadback: (() -> Unit)? = null

            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val res = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("OK")
                when (req.url.encodedPath) {
                    "/reading/bookapi/search/uncover_subscribe/v1/" -> {
                        res.code(200).body("""{"code":0}""".toResponseBody())
                    }
                    "/reading/user/subscribe/list/v0/" -> {
                        val isOnline = req.url.queryParameter("is_online") == "true"
                        if (isOnline && failOnline) {
                            res.code(500).message("Server Error").body("".toResponseBody())
                        } else if (!isOnline && failPending) {
                            res.code(500).message("Server Error").body("".toResponseBody())
                        } else {
                            if (!isOnline) onPendingReadback?.invoke()
                            val items = if (!isOnline && keepItemInPending) {
                                """{"item_id":"123456","item_type":3,"is_online":false,"name":"待上线新季"}"""
                            } else {
                                ""
                            }
                            res.code(200).body("""{"code":0,"data":{"has_more":false,"subscribe_items":[$items]}}""".toResponseBody())
                        }
                    }
                    else -> res.code(200).body("""{"code":0,"data":{}}""".toResponseBody())
                }
                res.build()
            }.build()

            LocalState(dir).use { local ->
                AccountApi(dir, http, local).use { api ->
                    val credsField = AccountApi::class.java.getDeclaredField("currentCredentials").apply { isAccessible = true }
                    credsField.set(api, com.hongguotv.core.AccountCredentials("sessionid=test"))

                    // 1. online 回读失败（online == null）而 pending 为空：严格 && 确认，绝不能 fail-open 为 true
                    failOnline = true
                    failPending = false
                    val onlineFailed = api.unreserve(JSONObject().put("seriesId", "reservation:123456"))
                    assertTrue(onlineFailed.getBoolean("ok"))
                    assertFalse("online 回读失败时 confirmed 必须为 false", onlineFailed.getBoolean("confirmed"))

                    // 2. pending 回读失败（pending == null）而 online 为空：同样必须返回 confirmed = false
                    failOnline = false
                    failPending = true
                    val pendingFailed = api.unreserve(JSONObject().put("seriesId", "reservation:123456"))
                    assertTrue(pendingFailed.getBoolean("ok"))
                    assertFalse("pending 回读失败时 confirmed 必须为 false", pendingFailed.getBoolean("confirmed"))

                    // 3. 两组均成功且不含目标条目时才确认成功
                    failOnline = false
                    failPending = false
                    val bothOk = api.unreserve(JSONObject().put("seriesId", "reservation:123456"))
                    assertTrue(bothOk.getBoolean("ok"))
                    assertTrue(bothOk.getBoolean("confirmed"))

                    // 4. 初次回读未消失进入退避等待时，取消 RequestScope 应立即中止而不空等 750ms
                    keepItemInPending = true
                    val scope = com.hongguotv.core.RequestScope()
                    val cancelTriggered = java.util.concurrent.atomic.AtomicBoolean(false)
                    onPendingReadback = {
                        if (cancelTriggered.compareAndSet(false, true)) {
                            kotlin.concurrent.thread(isDaemon = true, name = "cancel-unreserve-test") {
                                Thread.sleep(30)
                                scope.cancel()
                            }
                        }
                    }
                    val startNs = System.nanoTime()
                    assertThrows(java.io.InterruptedIOException::class.java) {
                        scope.run { api.unreserve(JSONObject().put("seriesId", "reservation:123456")) }
                    }
                    val elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                    assertTrue("RequestScope 取消后应立即中止退避等待，实际耗时 ${elapsedMs}ms", elapsedMs < 600L)
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun bridgeConfigPrefersEnvTokenOverCliArgAndFallsBackToCliArg() {
        val fromEnv = BridgeConfig.parse(
            arrayOf("--port=9090", "--token=cli-fallback-token"),
            mapOf(BridgeConfig.TOKEN_ENV to "env-priority-token"),
        )
        assertEquals(9090, fromEnv.port)
        assertEquals("env-priority-token", fromEnv.token)

        val blankEnvFallsBack = BridgeConfig.parse(
            arrayOf("--token=cli-fallback-token"),
            mapOf(BridgeConfig.TOKEN_ENV to "   "),
        )
        assertEquals("cli-fallback-token", blankEnvFallsBack.token)

        val noEnvFallsBack = BridgeConfig.parse(
            arrayOf("--token=cli-only-token"),
            emptyMap(),
        )
        assertEquals("cli-only-token", noEnvFallsBack.token)

        val generated = BridgeConfig.parse(emptyArray(), emptyMap())
        assertTrue("未提供令牌时应自动生成随机令牌", generated.token.length >= 32)
    }

    @Test
    fun localStateRecoversCorruptUtf8RetriesAccessDeniedAndEnforcesBookmarkAndOverrideCaps() {
        val dir = Files.createTempDirectory("bridge-local-p1-")
        try {
            val badUtf8 = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x80.toByte(), 0xC0.toByte())
            Files.write(dir.resolve("state.json"), badUtf8)
            Files.write(dir.resolve("history.json"), badUtf8)

            assertEquals(500, LocalState.MAX_BOOKMARKS)
            assertEquals(500, LocalState.MAX_OVERRIDES)

            LocalState(dir, maxBookmarks = 3, maxOverrides = 3).use { state ->
                assertTrue(state.values("bookmarks").isEmpty())
                assertTrue(state.values("localHistory").isEmpty())

                for (i in 1..5) {
                    state.set("bookmarks", "ep1-${i * 100}", json("episodeId" to "ep1", "createdAt" to (i * 100L)))
                }
                val bookmarks = state.values("bookmarks")
                assertEquals(3, bookmarks.size)
                assertEquals(setOf(300L, 400L, 500L), bookmarks.map { it.getLong("createdAt") }.toSet())

                for (i in 1..5) {
                    state.set("overrides", "series_$i", json("updatedAt" to (i * 10L), "speed" to 1.25))
                }
                val overrides = state.snapshot().getJSONObject("overrides")
                assertEquals(3, overrides.length())
                assertEquals(setOf("series_3", "series_4", "series_5"), overrides.keySet())
            }

            val corruptState = Files.newDirectoryStream(dir, "state.json.corrupt-*").use { it.single() }
            assertArrayEquals(badUtf8, Files.readAllBytes(corruptState))
            val corruptHistory = Files.newDirectoryStream(dir, "history.json.corrupt-*").use { it.single() }
            assertArrayEquals(badUtf8, Files.readAllBytes(corruptHistory))

            // 模拟 Windows 杀软短时 AccessDeniedException 文件锁：重试退避后成功替换
            val target = dir.resolve("retry-test.json")
            var attempts = 0
            val backoffDelays = mutableListOf<Long>()
            replaceFile(
                file = target,
                contents = """{"ok":true}""",
                maxMoveAttempts = 4,
                backoffMs = { attempt -> 10L * (attempt + 1) },
                sleeper = { backoffDelays += it },
                mover = { src, dst ->
                    attempts++
                    if (attempts < 3) throw java.nio.file.AccessDeniedException(dst.toString())
                    Files.move(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                },
            )
            assertEquals(3, attempts)
            assertEquals(listOf(10L, 20L), backoffDelays)
            assertEquals("""{"ok":true}""", Files.readString(target, Charsets.UTF_8))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun ffmpegEscapesPercentInHlsSegmentDirectoryWithoutBreakingSegmentFormat() {
        val base = Files.createTempDirectory("hg-100%fan-")
        val trickyDir = base.resolve("sub%d-dir")
        try {
            val pattern = hlsSegmentPattern(trickyDir)
            val sep = trickyDir.fileSystem.separator
            assertTrue("目录中的 % 必须转义为 %%: $pattern", pattern.contains("100%%fan"))
            assertTrue("子目录中的 %d 必须转义为 %%d: $pattern", pattern.contains("sub%%d-dir"))
            assertTrue("分片文件名模板 %d 不得被二次转义: $pattern", pattern.endsWith("${sep}segment-%d.ts"))
            assertFalse(pattern.endsWith("segment-%%d.ts"))

            Ffmpeg("unused", Ffmpeg.Probe("test", true, true, true, true, true)).use { encoder ->
                val args = encoder.buildHlsArgs("http://127.0.0.1:9999/input", trickyDir, 0.0, 0L)
                val segFlagIdx = args.indexOf("-hls_segment_filename")
                assertTrue(segFlagIdx >= 0)
                assertEquals(pattern, args[segFlagIdx + 1])
                assertEquals(trickyDir.resolve("index.m3u8").toString(), args.last())
            }
        } finally {
            base.toFile().deleteRecursively()
        }
    }

    @Test
    fun accountApiCloseShutsDownPhoneDispatcherAndCloudPropagatesParentScopeCancel() {
        val dir = Files.createTempDirectory("account-shutdown-p1-")
        try {
            val cloudStarted = java.util.concurrent.CountDownLatch(1)
            val observedCall = java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>(null)
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                when {
                    req.url.host == "security.snssdk.com" && req.url.encodedPath.contains("/send_code/") -> {
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("""{"message":"success","data":{"mobile":"138******00","retry_time":60,"mobile_ticket":"tk1"}}""".toResponseBody())
                            .build()
                    }
                    req.url.encodedPath == "/reading/bookapi/bookshelf/video/info/v1/" -> {
                        observedCall.set(chain.call())
                        cloudStarted.countDown()
                        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                        while (!chain.call().isCanceled() && System.nanoTime() < deadline) {
                            try {
                                Thread.sleep(10)
                            } catch (_: InterruptedException) {
                                break
                            }
                        }
                        if (chain.call().isCanceled()) {
                            throw java.io.IOException("Canceled")
                        }
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("""{"code":0,"data":{"video_shelf_info":[]}}""".toResponseBody())
                            .build()
                    }
                    else -> {
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("""{"code":0,"data":{"video_data":[],"subscribe_items":[],"has_more":false}}""".toResponseBody())
                            .build()
                    }
                }
            }.build()

            LocalState(dir).use { local ->
                val api = AccountApi(dir, http, local)
                try {
                    val sent = api.smsSend(JSONObject().put("mobile", "13800138000"))
                    assertEquals("138******00", sent.getString("maskedMobile"))
                    assertFalse(api.isPhoneDispatcherShutdown())

                    val credsField = AccountApi::class.java.getDeclaredField("currentCredentials").apply { isAccessible = true }
                    credsField.set(api, com.hongguotv.core.AccountCredentials("sessionid=test"))

                    val parentScope = com.hongguotv.core.RequestScope()
                    val canceller = kotlin.concurrent.thread(isDaemon = true, name = "cancel-cloud-test") {
                        if (cloudStarted.await(3, java.util.concurrent.TimeUnit.SECONDS)) {
                            parentScope.cancel()
                        }
                    }
                    val startNs = System.nanoTime()
                    assertThrows(java.io.InterruptedIOException::class.java) {
                        parentScope.run { api.cloud() }
                    }
                    canceller.join(2000)
                    val elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                    assertTrue(
                        "父级 RequestScope 取消应立即终止 cloud() 并取消底层 OkHttp 请求",
                        observedCall.get()?.isCanceled() == true,
                    )
                    assertTrue("取消后 cloud() 应迅速退出，实际耗时 ${elapsedMs}ms", elapsedMs < 2000L)
                } finally {
                    api.close()
                }
                assertTrue("AccountApi.close() 必须关闭 phoneDispatcher 执行器防止 60s 孤儿 JVM 挂起", api.isPhoneDispatcherShutdown())
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun catalogBoundsCursorPropagatesParentCancelAndTvRelayDeprioritizesVirtualNics() {
        val dir = Files.createTempDirectory("catalog-relay-p1-")
        try {
            val suggestStarted = java.util.concurrent.CountDownLatch(1)
            val observedCall = java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>(null)
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                observedCall.set(chain.call())
                suggestStarted.countDown()
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                while (!chain.call().isCanceled() && System.nanoTime() < deadline) {
                    try {
                        Thread.sleep(10)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                if (chain.call().isCanceled()) {
                    throw java.io.IOException("Canceled")
                }
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("""{"suggest_list":[]}""".toResponseBody())
                    .build()
            }.build()

            val session = PlaybackDeviceSession {
                DeviceRegister.Registered("333", "444", cookies = mapOf("ttreq" to "anonymous-test"))
            }
            LocalState(dir).use { local ->
                AccountApi(dir, http, local).use { account ->
                    val catalog = CatalogApi(ContentRepository(http = http, playbackSession = session), local, account, session)

                    // 1. 弹幕分页 cursor 长度与控制字符边界校验
                    val tooLong = assertThrows(HttpFailure::class.java) {
                        catalog.danmaku(mapOf("seriesId" to "123456", "episodeId" to "234567", "cursor" to "a".repeat(4097)))
                    }
                    assertEquals(400, tooLong.status)
                    val badControl = assertThrows(HttpFailure::class.java) {
                        catalog.danmaku(mapOf("seriesId" to "123456", "episodeId" to "234567", "cursor" to "abc\r\nxyz"))
                    }
                    assertEquals(400, badControl.status)

                    // 2. latest() 继承父级 RequestScope 取消信号且不吞掉参数校验异常（validateId 抛 IllegalArgumentException）
                    val badArg = assertThrows(IllegalArgumentException::class.java) {
                        catalog.detail(mapOf("seriesId" to "invalid!id"))
                    }
                    assertEquals("标识无效", badArg.message)
                    assertEquals(400, bridgeFailure(badArg).status)

                    val parentScope = com.hongguotv.core.RequestScope()
                    val canceller = kotlin.concurrent.thread(isDaemon = true, name = "cancel-catalog-test") {
                        if (suggestStarted.await(3, java.util.concurrent.TimeUnit.SECONDS)) {
                            parentScope.cancel()
                        }
                    }
                    val startNs = System.nanoTime()
                    assertThrows(java.io.IOException::class.java) {
                        parentScope.run { catalog.suggest(mapOf("keyword" to "短剧")) }
                    }
                    canceller.join(2000)
                    val elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                    assertTrue(
                        "CatalogApi.latest() 必须响应父级 RequestScope 取消并中止底层 OkHttp 调用",
                        observedCall.get()?.isCanceled() == true,
                    )
                    assertTrue("取消后 suggest() 应迅速退出，实际耗时 ${elapsedMs}ms", elapsedMs < 2000L)
                }
            }

            // 3. TvRelayServer.rankLanHosts 将物理 Wi-Fi/以太网置前，WSL/Hyper-V/Docker 与 172.17-31.* 网桥降权后置
            val ranked = TvRelayServer.rankLanHosts(
                listOf(
                    TvRelayServer.LanCandidate("172.24.16.1", "eth4", "vEthernet (WSL (Hyper-V firewall))"),
                    TvRelayServer.LanCandidate("172.17.0.1", "docker0", "DockerNAT"),
                    TvRelayServer.LanCandidate("172.20.0.1", "eth5", "Generic Bridge"),
                    TvRelayServer.LanCandidate("10.0.0.5", "eth0", "Realtek PCIe GbE Family Controller"),
                    TvRelayServer.LanCandidate("192.168.1.88", "wlan0", "Intel(R) Wi-Fi 6E AX211 160MHz"),
                ),
            )
            assertEquals(
                listOf("192.168.1.88", "10.0.0.5", "172.20.0.1", "172.24.16.1", "172.17.0.1"),
                ranked,
            )
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
