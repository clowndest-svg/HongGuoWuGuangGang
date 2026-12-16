// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.zip.GZIPInputStream
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Stage1CoreEnhancementsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun signedMobileManifestUsesItsOwnApkPath() {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val fileName = "hongguotv-mobile-1.2.3-android8.apk"
        val apk = "mobile fixture".toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(apk).hex()
        val payload = """{"schema":1,"packageName":"com.hongguotv.mobile","versionCode":123,
            "versionName":"1.2.3","tag":"mobile-v1.2.3","minSdk":26,
            "apk":{"name":"$fileName","size":${apk.size},"sha256":"$hash"}}"""
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(keys.private)
            update("$payload|200".toByteArray())
        }
        val envelope = JSONObject().put("envelopeSchema", 1).put("expiresAt", 200)
            .put("payload", payload).put("signature", signature.sign().base64()).toString()
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody(envelope))
            SelfHostedUpdateSource({ keys.public }, host = server.hostName, port = server.port, clock = { 100 }).use {
                assertThrows(IllegalArgumentException::class.java) { it.latest() }
            }
            server.enqueue(MockResponse().setBody(envelope))
            server.enqueue(MockResponse().setBody(apk.decodeToString()))
            SelfHostedUpdateSource({ keys.public }, host = server.hostName, port = server.port, clock = { 100 },
                expectedPackageName = "com.hongguotv.mobile", apkFileRegex = Regex(Regex.escape(fileName))).use { source ->
                val update = source.latest()
                assertEquals(fileName, update.fileName)
                val file = temp.newFile()
                source.download(update, file) {}
                assertArrayEquals(apk, file.readBytes())
                assertEquals(listOf("/hongguotv/manifest.json", "/hongguotv/manifest.json", "/hongguotv/$fileName"),
                    List(3) { server.takeRequest().path })
            }
        }
    }

    @Test fun preferredUpgradeKeepsThumbnailsAndNegotiatesPastLowBitrateDirectSource() {
        fun video(quality: Int, bitrate: Int, variant: String) =
            """{"video_list":[{"codec_type":"h264","vwidth":$quality,"vheight":1920,"bitrate":$bitrate,
                "main_url":"https://cdn.example.org/$variant.mp4"}]}"""
        val thumbs = JSONObject("""{"img_urls":["ftp://cdn.example.org/a.jpg","https://user:pw@cdn.example.org/b.jpg",
            "https://cdn.example.org/sheet.jpg"],"img_num":20,"img_x_len":5,"img_y_len":4,
            "img_x_size":160,"img_y_size":90,"interval":1.5}""")
        val tabModel = JSONObject(video(1080, 400_000, "direct"))
            .put("big_thumbs", listOf(thumbs)).put("fallback_api", "https://vod.example.org/codec")
        val codecRequests = mutableListOf<String>()
        val http = transport { request ->
            when {
                request.method == "POST" -> """{"code":0,"data":{"video_model":${video(720, 800_000, "primary")}}}"""
                request.url.host == "vod.example.org" -> {
                    codecRequests += request.url.queryParameter("codec_type")!!
                    """{"video_info":{"data":${video(1080, 1_500_000, "negotiated")}}}"""
                }
                else -> {
                    assertEquals("3", request.url.queryParameter("device_level"))
                    """{"code":0,"data":{"123":{"video_model":$tabModel}}}"""
                }
            }
        }
        val session = PlaybackDeviceSession { DeviceRegister.Registered("100", "200") }
        val ladder = ContentRepository(http, playbackSession = session)
            .streamLadderWithCompatibility("123", preferredQuality = 1080)
        assertEquals(listOf("1"), codecRequests)
        assertEquals(listOf(400_000, 1_500_000), ladder.qualityUpgrades.map { it.bitrate })
        assertEquals(1_500_000, StreamLadder(ladder.qualityUpgrades).select(1080)?.bitrate)
        assertFalse(ladder.fullHdUnverified)
        assertEquals(VideoThumbs(listOf("https://cdn.example.org/sheet.jpg"), 20, 5, 4, 160, 90, 1.5), ladder.thumbs)

        val single = JSONObject(thumbs.toString()).apply { remove("img_urls") }
            .put("img_url", "http://cdn.example.org/single.jpg")
        tabModel.put("big_thumbs", listOf(single))
        assertEquals(listOf("http://cdn.example.org/single.jpg"), extractThumbs(tabModel)?.urls)
        single.put("interval", 0)
        assertNull(extractThumbs(tabModel))
    }

    @Test fun preferredUpgradeAlsoRetainsDistinctLowerAndAlternateRenditions() {
        val postModel = """{"video_list":[{"codec_type":"bytevc1","vwidth":720,"vheight":1280,"bitrate":600000,"main_url":"https://cdn.example.org/720-hevc.mp4"}]}"""
        val tabModel = """{"video_list":[
            {"codec_type":"h264","vwidth":1080,"vheight":1920,"bitrate":1800000,"main_url":"https://cdn.example.org/1080-avc.mp4"},
            {"codec_type":"h264","vwidth":720,"vheight":1280,"bitrate":900000,"main_url":"https://cdn.example.org/720-avc.mp4"},
            {"codec_type":"h264","vwidth":480,"vheight":854,"bitrate":450000,"main_url":"https://cdn.example.org/480-avc.mp4"}
        ]}"""
        val http = transport { request ->
            if (request.method == "POST") """{"code":0,"data":{"video_model":$postModel}}"""
            else """{"code":0,"data":{"123":{"video_model":$tabModel}}}"""
        }
        val session = PlaybackDeviceSession { DeviceRegister.Registered("100", "200") }
        val ladder = ContentRepository(http, playbackSession = session)
            .streamLadderWithCompatibility("123", preferredQuality = 1080)
        assertEquals(listOf(1080), ladder.qualityUpgrades.map { it.quality })
        assertEquals(listOf(720, 720, 480), ladder.renditions.map { it.quality })
        assertTrue(ladder.renditions.any { it.url == "https://cdn.example.org/720-avc.mp4" })
        assertTrue(ladder.renditions.any { it.url == "https://cdn.example.org/480-avc.mp4" })
    }

    @Test fun reservationsPageUsesClampedQueryAndUnreserveUsesGzipPost() {
        val written = mutableListOf<Long>()
        val client = CloudAccountClient(transport { request ->
            when (request.url.encodedPath) {
                "/reading/user/subscribe/list/v0/" -> {
                    assertEquals("0", request.url.queryParameter("offset"))
                    assertEquals("0", request.url.queryParameter("subscribe_offset"))
                    assertEquals("50", request.url.queryParameter("limit"))
                    """{"code":0,"data":{"has_more":true,"subscribe_items":[{"item_id":"12345","name":"待上线"}]}}"""
                }
                "/reading/bookapi/search/uncover_subscribe/v1/" -> {
                    assertEquals("POST", request.method)
                    assertEquals("gzip", request.header("Content-Encoding"))
                    val wire = Buffer().apply { request.body!!.writeTo(this) }
                    val body = GZIPInputStream(wire.inputStream()).bufferedReader().use { JSONObject(it.readText()) }
                    written += body.getLong("item_id")
                    assertEquals(3, body.getInt("item_type"))
                    assertEquals(2, body.getInt("op_type"))
                    assertEquals(0, body.getInt("subscribe_source"))
                    """{"code":0}"""
                }
                else -> error("Unexpected path ${request.url.encodedPath}")
            }
        })
        val credentials = AccountCredentials("sessionid=fixture")
        val page = client.reservationsPage(credentials, online = false, offset = -1, limit = 100)
        assertTrue(page.hasMore)
        client.unreserve(credentials, page.rows.single().series.id)
        client.unreserve(credentials, "67890")
        assertThrows(IllegalArgumentException::class.java) { client.unreserve(credentials, "other:12345") }
        assertEquals(listOf(12345L, 67890L), written)
    }

    @Test fun upcomingSeasonRequiresUniqueNonConflictingEvidence() {
        val current = Series("10", "公路求生第二季")
        val matching = RelatedWork(Series("11", "公路求生第三季"), "第3季", upcoming = true, seasonIndex = 3)
        val tagged = RelatedWork(Series("12", "换了标题的故事"), "第3季", upcoming = true, rawTag = "第3季")
        assertEquals(matching, RelatedWorks.nextUpcomingSeason(current, listOf(matching, tagged.copy(upcoming = false))))
        assertEquals(tagged, RelatedWorks.nextUpcomingSeason(current, listOf(tagged)))
        assertNull(RelatedWorks.nextUpcomingSeason(current, listOf(matching, tagged)))
        assertNull(RelatedWorks.nextUpcomingSeason(current, listOf(tagged.copy(seasonIndex = 4))))
        assertNull(RelatedWorks.nextUpcomingSeason(current, listOf(tagged.copy(series = Series("12", "换了标题的故事第四季")))))
    }

    private fun transport(body: (Request) -> String): OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
            .body(body(request).toResponseBody()).build()
    }.build()
}
