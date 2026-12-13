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

            // 2. 带正确 Token 放行 + CORS 白名单校验
            val ok = http.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:${app.port}/api/health")
                    .header("Origin", "http://localhost:5173")
                    .header("X-Bridge-Token", "secret-token-123456")
                    .build(),
            ).execute()
            assertEquals(200, ok.code)
            assertEquals("http://localhost:5173", ok.header("Access-Control-Allow-Origin"))
            assertTrue(ok.header("Access-Control-Allow-Headers")!!.contains("Range"))
            assertEquals("Content-Range, Content-Length, Accept-Ranges", ok.header("Access-Control-Expose-Headers"))
            val healthJson = JSONObject(ok.body!!.string())
            assertTrue(healthJson.getBoolean("ok"))

            val evilOrigin = http.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:${app.port}/api/health")
                    .header("Origin", "https://evil.example")
                    .header("X-Bridge-Token", "secret-token-123456")
                    .build(),
            ).execute()
            assertEquals(403, evilOrigin.code)
            evilOrigin.close()

            // 3. TV 投屏携带 Origin + X-Control-Request: 1
            val consoleUrl = tvMock.url("/0123456789abcdef0123456789abcdef").toString()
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
            assertEquals("http://${tvMock.hostName}:${tvMock.port}", req1.getHeader("Origin"))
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
}
