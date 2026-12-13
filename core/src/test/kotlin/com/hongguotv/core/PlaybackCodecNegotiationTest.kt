package com.hongguotv.core

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlaybackCodecNegotiationTest {
    @Test fun allVideoSamplesAreVisibleAndMalformedLaterTracksCannotDisappear() {
        fun box(type: String, data: ByteArray = byteArrayOf()) = java.nio.ByteBuffer.allocate(data.size + 8)
            .putInt(data.size + 8).put(type.toByteArray()).put(data).array()
        fun sample(codec: String, side: Int) = box(codec, java.nio.ByteBuffer.allocate(78)
            .apply { position(24) }.putShort(side.toShort()).putShort((side * 2).toShort()).array())
        fun track(count: Int, entries: ByteArray): ByteArray {
            val stsd = box("stsd", java.nio.ByteBuffer.allocate(8).putInt(0).putInt(count).array() + entries)
            return box("trak", box("mdia", box("minf", box("vmhd") + box("stbl", stsd))))
        }
        val avc = sample("avc1", 720)
        val first = track(1, avc)
        fun header(rest: ByteArray) = box("ftyp") + box("moov", first + rest)
        val mixed = header(track(2, sample("vvc1", 1080) + sample("av01", 1080)))
        assertEquals(VideoTracks.Track("avc1", 720, 1440), VideoTracks.videoTrack(mixed))
        val all = VideoTracks.parseAll(mixed)
        assertEquals(listOf("avc1", "vvc1", "av01"), all.map { it.fourcc })
        assertEquals(listOf(720, 1080, 1080), all.map { it.width })
        for (bad in listOf(track(0, byteArrayOf()), track(2, avc), track(1, avc + avc),
            track(1, box("avc1")), box("trak"), box("trak", box("mdia", box("minf", box("vmhd")))))) {
            assertThrows(VideoResourceException::class.java) { VideoTracks.parseAll(header(bad)) }
        }
    }

    @Test fun vvcRequiresExplicitOptInAndDoesNotLeakAcrossRequests() {
        val labels = listOf("bytevc2", "BVC2", "vvc", "vvc1", "vvi1", "H.266", "h266", "h264")
        val model = JSONObject().put("video_list", org.json.JSONArray(labels.mapIndexed { i, codec ->
            JSONObject().put("codec_type", codec).put("main_url", "https://cdn.example.org/$i")
        }))
        assertEquals(listOf("h264"), PlaybackModels.renditions(model).map { it.codec })
        assertEquals(labels.size, PlaybackModels.renditions(model, includeVvc = true).size)
        val payload = JSONObject().put("code", 0).put("data", JSONObject().put("video_model", model))
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("OK").body(payload.toString().toResponseBody()).build()
        }.build()
        val repo = ContentRepository(http, playbackSession = PlaybackDeviceSession { DeviceRegister.Registered("100", "200") })
        assertEquals(labels.size, repo.streamLadderWithCompatibility("123", includeVvc = true).renditions.size)
        assertEquals("h264", repo.streamLadderWithCompatibility("123").renditions.single().codec)
    }

    @Test fun playbackIdentitySeparatesResourcesButIgnoresRotatingSignatures() {
        val base = "https://cdn.example.org/a?id=1&quality=720"
        assertEquals(base, stablePlaybackUrl("https://cdn.example.org/a?quality=720&sign=A&auth_key=x&t=1&expires=2&e=3&token=z&id=1#x"))
        assertNotEquals(base, stablePlaybackUrl("$base&variant=2"))
        assertEquals(primary.playbackKey(), primary.copy(codec = "hvc1", url = "https://other.example.org/b").playbackKey())
        assertNotEquals(primary.playbackKey(), primary.copy(codec = "avc1").playbackKey())
    }

    @Test fun unsafeMetadataCannotHideBehindAvcAndLegacyRowsRequireVerification() {
        val entries = org.json.JSONArray()
        for (label in listOf("av01", "vp09", "H.266", "vvi1")) {
            entries.put(JSONObject().put("codec_type", "h264")
                .put("video_meta", JSONObject().put("codec_type", label))
                .put("main_url", "https://cdn.example.org/bad"))
        }
        for (label in listOf("", "unknown", "h264")) {
            entries.put(JSONObject().put("codec_type", label).put("main_url", "https://cdn.example.org/legacy"))
        }
        val rows = PlaybackModels.renditions(JSONObject().put("video_list", entries))
        assertEquals(listOf("", "unknown", "h264"), rows.map { it.codec })
        assertEquals(listOf(true, true, false), rows.map { it.requiresTrackVerification })
        assertEquals(primary.playbackKey(), primary.copy(bitrate = 2_500_000).playbackKey())
        assertThrows(VideoResourceException::class.java) { MediaCrypto.headerEnd(ByteArray(32), 32L) }
        assertThrows(VideoResourceException::class.java) { MediaCrypto.prepare(ByteArray(3), ByteArray(16)) }
    }

    private val model = JSONObject().put("fallback_api", JSONObject()
        .put("fallback_api", "https://vas.example.org/video/fplay?codec_type=4"))
    private val primary = Rendition(1080, "h265", 1080, 1920, "https://cdn.example.org/primary", null)

    private fun transport(requests: MutableList<String>, lowerAvc: Boolean) =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val type = request.url.queryParameter("codec_type")!!
            requests += type
            val low = lowerAvc && type == "3"
            val codec = if (low) "h264" else "h265"
            val width = if (low) 720 else 1080
            val height = if (low) 1280 else 1920
            val payload = """{"video_info":{"data":{"video_list":{"video_1":{"codec_type":"$codec","vwidth":$width,"vheight":$height,"main_url":"https://cdn.example.org/$type"}}}}}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(payload.toResponseBody()).build()
        }.build()

    @Test fun highHevcOnlyPrimaryNegotiatesALowerCompatibleRendition() {
        val requests = mutableListOf<String>()
        val acceptable: (Rendition) -> Boolean = { it.quality <= 720 && it.codec == "h264" }
        val ladder = MobilePlayback.compatibleLadder(model, transport(requests, true), listOf(primary), acceptable)
        assertEquals(listOf("1", "3"), requests)
        assertEquals(listOf(720), ladder.playbackOrder(720, acceptable).map { it.quality })
        assertEquals("h264", ladder.playbackOrder(720, acceptable).single().codec)
    }

    @Test fun unavailableLowerQualityStopsAfterTwoNegotiationsWithoutExceedingLimit() {
        val requests = mutableListOf<String>()
        val ladder = MobilePlayback.compatibleLadder(model, transport(requests, false), listOf(primary)) { it.quality <= 720 }
        assertEquals(listOf("1", "3"), requests)
        assertTrue(ladder.playbackOrder(720).isEmpty())
    }

    @Test fun playablePrimaryAndMissingFallbackDoNotAddNetworkRequests() {
        val requests = mutableListOf<String>()
        val transport = transport(requests, true)
        assertEquals(listOf(primary), MobilePlayback.compatibleLadder(model, transport, listOf(primary)).renditions)
        assertEquals(listOf(primary), MobilePlayback.compatibleLadder(JSONObject(), transport, listOf(primary)) { false }.renditions)
        assertTrue(requests.isEmpty())
    }
}
