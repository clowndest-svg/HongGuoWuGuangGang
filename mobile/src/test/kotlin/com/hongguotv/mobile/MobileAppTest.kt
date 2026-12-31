package com.hongguotv.mobile

import android.app.Activity
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.hongguotv.core.AppUpdateSource
import com.hongguotv.core.CatalogPage
import com.hongguotv.core.CloudReservation
import com.hongguotv.core.ComicRanking
import com.hongguotv.core.DramaFeedState
import com.hongguotv.core.RankBoard
import com.hongguotv.core.RankSnapshot
import com.hongguotv.core.ReservationPage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import org.robolectric.Shadows.shadowOf
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import com.hongguotv.core.Detail
import com.hongguotv.core.PlaybackSourceException
import com.hongguotv.core.RequestScope
import com.hongguotv.core.StreamLadder
import com.hongguotv.core.VideoResourceException
import java.lang.reflect.Proxy
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import androidx.media3.common.PlaybackException
import com.hongguotv.core.playbackKey
import com.hongguotv.core.VideoTracks
import java.io.IOException
import com.hongguotv.core.AppUpdate
import com.hongguotv.core.ContentRepository
import com.hongguotv.core.DeviceRegister
import com.hongguotv.core.PlaybackDeviceSession
import com.hongguotv.core.Rendition
import com.hongguotv.core.SelfHostedUpdateSource
import com.hongguotv.core.Series
import com.hongguotv.core.SignedUpdateEnvelope
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w390dp-h844dp-port-mdpi")
class MobileAppTest {
    @Test
    fun casDefaultsOffAndMigratesOnlyOnce() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val raw = context.getSharedPreferences("hongguo_mobile_prefs_v1", 0)
        raw.edit().clear().apply()
        assertEquals(MobileCasLevel.OFF, MobilePrefsStore(context).casLevel)
        raw.edit().clear().putString("cas_level", "LIGHT").apply()
        val migrated = MobilePrefsStore(context)
        assertEquals(MobileCasLevel.OFF, migrated.casLevel)
        assertTrue(raw.getBoolean("cas_default_migrated_v2", false))
        migrated.casLevel = MobileCasLevel.LIGHT
        assertEquals(MobileCasLevel.LIGHT, MobilePrefsStore(context).casLevel)
    }

    private fun box(type: String, body: ByteArray = byteArrayOf()) =
        java.nio.ByteBuffer.allocate(body.size + 8).putInt(body.size + 8)
            .put(type.toByteArray()).put(body).array()

    private fun sample(fourcc: String, width: Int, height: Int) = box(fourcc, java.nio.ByteBuffer.allocate(78)
        .apply { position(24) }.putShort(width.toShort()).putShort(height.toShort()).array())

    private fun videoTrack(vararg entries: ByteArray): ByteArray {
        val count = java.nio.ByteBuffer.allocate(8).putInt(0).putInt(entries.size).array()
        val stsd = box("stsd", count + entries.reduce { a, b -> a + b })
        val minf = box("minf", box("vmhd") + box("stbl", stsd))
        return box("trak", box("mdia", minf))
    }

    private fun avcHeader(fourcc: String = "avc1", width: Int = 720, height: Int = 1280) =
        box("ftyp") + box("moov", videoTrack(sample(fourcc, width, height)))

    private fun supportsAvc(track: VideoTracks.Track) = track.fourcc in setOf("h264", "avc1")

    @Test
    fun signedUrlsCannotResurrectFailedOrIneligibleTiers() {
        val high = Rendition(1080, "h265", 1080, 1920, "https://cdn.example.org/a?sign=old", null)
        val low = Rendition(720, "h264", 720, 1280, "https://cdn.example.org/b", null)
        val fresh = high.copy(url = "https://cdn.example.org/a?sign=new")
        val bad = listOf("vvc1", "bvc2", "bytevc2", "unknown", "", "  ").map { low.copy(codec = it, url = low.url + it) }
        val rows = bad + listOf(fresh, low)
        assertEquals(listOf(low), MobileStreamOpener.chooseCandidates(rows, 1080, fresh.url,
            excludedUrls = setOf(high.url)) { true })
        assertEquals(listOf(low), MobileStreamOpener.chooseCandidates(rows, 1080, fresh.url,
            failedTiers = setOf(high.playbackKey())) { true })
        assertTrue(MobileStreamOpener.chooseCandidates(rows, 480, fresh.url) { true }.isEmpty())
        assertTrue(MobileStreamOpener.chooseCandidates(rows, 1080, low.url) { false }.isEmpty())
        assertTrue(MobileStreamOpener.chooseCandidates(bad, 1080, bad.first().url) { true }.isEmpty())
        assertEquals(low, MobileStreamOpener.chooseCandidates(rows, 1080, preferAvc = true) { true }.first())
        assertFalse(MobileStreamOpener.isCodecSupported("unknown", null, null))
    }

    @Test
    fun recoveryStopsAtAttemptOrTimeLimitAndClassifiesErrors() {
        val retry = MobileRecovery()
        val row = Rendition(1080, "h265", 1080, 1920, "https://cdn.example.org/a?sign=A", null)
        retry.exclude(row, VideoTracks.Track("avc1", 1080, 1920), resourceOnly = false)
        assertTrue(retry.preferAvc)
        assertTrue(row.copy(url = "https://alternate.example.org/b?sign=B").playbackKey() in retry.failedTiers)
        assertTrue(row.copy(codec = "h264").playbackKey() in retry.failedTiers)
        assertEquals(setOf("https://cdn.example.org/a"), retry.failedUrls)
        repeat(4) { assertTrue(retry.beginAttempt()) }
        assertFalse(retry.beginAttempt())
        val timed = MobileRecovery()
        timed.charge(15_000)
        assertTrue(timed.beginAttempt())
        timed.charge(5_000)
        assertFalse(timed.beginAttempt())
        val running = MobileRecovery()
        running.charge(19_000L)
        running.markStarted()
        repeat(15) { running.charge(2_000L) }
        assertEquals(1_000L, running.remainingMs)
        assertTrue(running.beginAttempt())
        assertEquals(MobileFailure.SERVICE, mobileFailure(
            PlaybackSourceException(PlaybackSourceException.Reason.HTTP_REJECTED, 403)))
        assertEquals(MobileFailure.RESOURCE, mobileFailure(IOException("wrapper", VideoResourceException("块索引缺失"))))
        assertEquals(MobileFailure.NETWORK, mobileFailure(IOException("视频网络中断")))
        fun failure(code: Int, cause: Throwable? = null) = mobileFailure(PlaybackException("test", cause, code))
        assertEquals(MobileFailure.VIDEO, failure(PlaybackException.ERROR_CODE_DECODING_FAILED))
        assertEquals(MobileFailure.EFFECT, failure(PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED))
        assertEquals(MobileFailure.NETWORK, failure(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
        assertEquals(MobileFailure.RESOURCE, failure(PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED))
        assertEquals(MobileFailure.SERVICE, failure(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, IOException("HTTP 429")))
        assertEquals(MobileFailure.EXPIRED, mobileFailure(IOException("视频服务器不支持分段读取（HTTP 403）")))
        val denied = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(403).message("Denied").body("".toResponseBody()).build()
        }.build()
        val expired = assertThrows(MobileOpenFailure::class.java) {
            MobileStreamOpener.open(ContentRepository(denied), denied, "101", 1080,
                ladderOverride = StreamLadder(listOf(row)), supports = { true })
        }
        assertEquals(MobileFailure.EXPIRED, expired.kind)
        assertEquals(MobileFailure.CANCELLED, mobileFailure(IOException("请求已取消")))
    }

    @Test
    fun streamOpenerLabelsCodecsAndSkipsVvcAndFailedUrls() {
        val tier = Rendition(1080, "bytevc1", 1080, 1920, "https://cdn.example.org/1", null)
        assertEquals("1080P · HEVC", MobileStreamOpener.formatRenditionLabel(tier))
        assertEquals("1080P · VVC", MobileStreamOpener.formatRenditionLabel(tier.copy(codec = "bytevc2")))
        assertFalse(MobileStreamOpener.isCodecSupported("bytevc2", 1080, 1920))
        val rows = listOf("bytevc2", "h264", "h264", "vvc1").mapIndexed { i, codec ->
            JSONObject().put("codec_type", codec).put("bitrate", 900000 - i * 100000)
                .put("vwidth", 720).put("vheight", 1280).put("main_url", "https://cdn.example.org/$i")
        }
        val model = JSONObject().put("video_list", org.json.JSONArray(rows))
        val payload = JSONObject().put("code", 0).put("data", JSONObject().put("video_model", model))
        val requested = mutableListOf<String>()
        var mp4 = avcHeader()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val response = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("OK")
            if (req.url.host == "cdn.example.org") {
                requested += req.url.encodedPath
                response.code(206).header("Content-Range", "bytes 0-${mp4.lastIndex}/${mp4.size}")
                    .body(mp4.toResponseBody())
            } else response.code(200).body(payload.toString().toResponseBody())
            response.build()
        }.build()
        val device = PlaybackDeviceSession { DeviceRegister.Registered("100", "200") }
        val repo = ContentRepository(http, playbackSession = device)
        MobileStreamOpener.open(repo, http, "123", 720, excludedUrls = setOf(tier.url), supports = ::supportsAvc).use {
            assertEquals("https://cdn.example.org/2", it.rendition.url)
            assertEquals(listOf(it.rendition), it.tiers)
        }
        assertEquals(listOf("/2"), requested)
        // 仅有容器头、无视频轨道时禁止将流交给播放器。
        mp4 = java.nio.ByteBuffer.allocate(36).putInt(8).put("ftyp".toByteArray())
            .putInt(28).put("moov".toByteArray()).putInt(20).put("mvhd".toByteArray()).array()
        val failure = assertThrows(MobileOpenFailure::class.java) {
            MobileStreamOpener.open(repo, http, "123", 720, excludedUrls = setOf(tier.url), supports = ::supportsAvc)
        }
        assertEquals(MobileFailure.UNSUPPORTED, failure.kind)
        assertEquals(listOf("/2", "/2"), requested)
        mp4 = avcHeader("vvc1")
        assertEquals(MobileFailure.UNSUPPORTED, assertThrows(MobileOpenFailure::class.java) {
            MobileStreamOpener.open(repo, http, "123", 720, excludedUrls = setOf(tier.url), supports = { true })
        }.kind)

        val first = sample("avc1", 720, 1280)
        for (second in listOf(sample("vvc1", 1080, 1920), sample("av01", 720, 1280),
            sample("avc3", 1080, 1920), sample("hev1", 720, 1280))) {
            for (tracks in listOf(videoTrack(first) + videoTrack(second), videoTrack(first, second))) {
                mp4 = box("ftyp") + box("moov", tracks)
                val rejected = assertThrows(MobileOpenFailure::class.java) {
                    MobileStreamOpener.open(repo, http, "123", 720, excludedUrls = setOf(tier.url),
                        supports = { it.fourcc != "hev1" })
                }
                assertEquals(MobileFailure.UNSUPPORTED, rejected.kind)
            }
        }
        mp4 = box("ftyp") + box("moov", videoTrack(first) + videoTrack(first, sample("avc3", 480, 854)))
        MobileStreamOpener.open(repo, http, "123", 720, excludedUrls = setOf(tier.url), supports = { true }).use {
            assertEquals(listOf("avc1", "avc1", "avc3"), it.video.videoTracks().map { track -> track.fourcc })
        }

        // 主模型全部超出上限，Activity 只能派发一次独立兼容查询。
        withPlayer { opens ->
            val empty = assertThrows(MobileOpenFailure::class.java) {
                MobileStreamOpener.open(repo, http, "101", 720,
                    ladderOverride = StreamLadder(listOf(tier.copy(codec = "h265"))), supports = { true })
            }
            assertNull(empty.attempted)
            reportOpenFailure(empty)
            val request = requireNotNull(value("inFlightOpen"))
            assertTrue(request.field("fallback").getBoolean(request))
            assertEquals(2, opens.tasks.size)
            call("handleFailure", MobileFailure.UNSUPPORTED, StreamLadder(emptyList(), decoderFallbackUsed = true), null, null)
            assertTrue((value("recovery") as MobileRecovery).terminal)
            assertEquals(2, opens.tasks.size)
        }
    }

    @Test
    fun prefsStorePersistsOverridesBookmarksHiddenAndReservations() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val prefs = MobilePrefsStore(controller.get())
            prefs.preferredQuality = 720
            prefs.casLevel = MobileCasLevel.STANDARD
            prefs.audioLevel = MobileAudioLevel.CLEAR
            prefs.seekPreviewEnabled = false
            prefs.danmakuEnabled = false
            prefs.tvConsoleUrl = "http://192.168.1.50:40000/abcd1234abcd1234"
            prefs.saveSeriesOverride("101", MobileSeriesOverride(10, 15, 1.5f))

            val s = Series("101", "手机端测试短剧")
            prefs.addBookmark(MobileBookmark(s, 3, "ep4", 32_000L, 100L))
            prefs.addBookmark(MobileBookmark(s, 3, "ep4", 34_000L, 200L))
            prefs.hideSeries(s)
            prefs.recordHistory(s, 0, "ep1", 10_000L)
            MobilePrefsStore(controller.get()).removeHistory(s.id)
            assertNull(prefs.progressOf(s.id))
            prefs.trackPendingReservations(setOf("r1", "r2"))
            assertEquals(setOf("r2"), prefs.detectNewlyOnlineReservations(setOf("r2", "r3")))

            val reloaded = MobilePrefsStore(controller.get())
            assertEquals(720, reloaded.preferredQuality)
            assertEquals(MobileCasLevel.STANDARD, reloaded.casLevel)
            assertEquals(MobileAudioLevel.CLEAR, reloaded.audioLevel)
            assertFalse(reloaded.seekPreviewEnabled)
            assertFalse(reloaded.danmakuEnabled)
            assertEquals("http://192.168.1.50:40000/abcd1234abcd1234", reloaded.tvConsoleUrl)
            assertEquals(MobileSeriesOverride(10, 15, 1.5f), reloaded.seriesOverride("101"))
            assertEquals(1, reloaded.bookmarks().size)
            assertTrue(reloaded.isHidden("101"))
            reloaded.unhideSeries("101")
            assertFalse(reloaded.isHidden("101"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun tvCastClientSendsRequiredHeadersAndPlaysMatchedSeries() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"scope":7}"""))
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"888","title":"大奉测试"}]}"""))
        server.enqueue(MockResponse().setBody("""{"message":"正在播放《大奉测试》"}"""))
        server.start()
        try {
            val token = "0123456789abcdef0123456789abcdef"
            val consoleUrl = "http://127.0.0.1:${server.port}/$token"
            val msg = TvCastClient().castSeriesToTv(consoleUrl, Series("888", "大奉测试"))
            assertTrue(msg.contains("大奉测试"))

            val req1 = server.takeRequest()
            val req2 = server.takeRequest()
            val req3 = server.takeRequest()
            listOf(req1, req2, req3).forEach { req ->
                assertEquals("1", req.getHeader("X-Control-Request"))
                assertEquals("http://127.0.0.1:${server.port}", req.getHeader("Origin"))
            }
            assertEquals("status", JSONObject(req1.body.readUtf8()).getString("action"))
            assertEquals("search", JSONObject(req2.body.readUtf8()).getString("action"))
            val playBody = JSONObject(req3.body.readUtf8())
            assertEquals("play", playBody.getString("action"))
            assertEquals("888", playBody.getString("id"))
            assertEquals(7, playBody.getInt("scope"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun mobileSignedManifestVerifiesAndEnforcesAntiRollback() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val payload = JSONObject()
            .put("schema", 1)
            .put("packageName", "com.hongguotv.mobile")
            .put("versionCode", 2)
            .put("versionName", "1.1.0")
            .put("minSdk", 23)
            .put("tag", "mobile-v1.1.0")
            .put("notes", "手机端测试升级")
            .put(
                "apk",
                JSONObject()
                    .put("name", "hongguotv-mobile-1.1.0-android6.apk")
                    .put("size", 12345L)
                    .put("sha256", "a".repeat(64)),
            )
            .toString()
        val now = 1_700_000_000_000L
        val expires = now + 86_400_000L
        val sig = Signature.getInstance("SHA256withRSA").run {
            initSign(kp.private)
            update("$payload|$expires".toByteArray())
            Base64.getEncoder().encodeToString(sign())
        }
        val manifest = JSONObject()
            .put("envelopeSchema", 1)
            .put("expiresAt", expires)
            .put("payload", payload)
            .put("signature", sig)
            .toString()

        val parsed = SignedUpdateEnvelope.parseAndVerify(
            raw = manifest,
            publicKey = kp.public,
            sdk = 28,
            nowMs = now,
            expectedPackageName = "com.hongguotv.mobile",
            minVersionCode = 1L,
        )
        assertEquals(2L, parsed.versionCode)
        assertEquals("1.1.0", parsed.versionName)
        assertTrue(parsed.newerThan(1L, 28))

        val rollbackFailure = runCatching {
            SignedUpdateEnvelope.parseAndVerify(
                raw = manifest,
                publicKey = kp.public,
                sdk = 28,
                nowMs = now,
                expectedPackageName = "com.hongguotv.mobile",
                minVersionCode = 5L,
            )
        }.isFailure
        assertTrue(rollbackFailure)

        val source = SelfHostedUpdateSource(
            publicKeyProvider = { kp.public },
            expectedPackageName = "com.hongguotv.mobile",
            apkFileRegex = Regex("hongguotv-mobile-[0-9][0-9A-Za-z.+-]{0,80}-android[568]\\.apk"),
        )
        source.close()
    }

    @Test
    fun mainActivityAdaptsPhoneAndTabletLayoutsAndSwitchesTabs() {
        val phoneController = Robolectric.buildActivity(MobileMainActivity::class.java).create().start().resume()
        try {
            val activity = phoneController.get()
            assertFalse(activity.isTabletLayout())
            activity.selectTab(MobileMainActivity.NavTab.THEATER)
            assertEquals("THEATER", activity.currentTabName())
            activity.selectTab(MobileMainActivity.NavTab.LIBRARY)
            assertEquals("LIBRARY", activity.currentTabName())
            activity.selectTab(MobileMainActivity.NavTab.PROFILE)
            assertEquals("PROFILE", activity.currentTabName())
            assertTrue(MobileStreamOpener.formatRenditionLabel(
                com.hongguotv.core.Rendition(1080, "h265", 1080, 1920, "https://example.com/a.mp4", null, bitrate = 1_500_000)
            ).contains("1.5 Mbps"))
        } finally {
            phoneController.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [28], qualifiers = "sw600dp-w960dp-h600dp-land-mdpi")
    fun mainActivityDetectsTabletLayoutOnLargeScreens() {
        val tabletController = Robolectric.buildActivity(MobileMainActivity::class.java).create().start().resume()
        try {
            assertTrue(tabletController.get().isTabletLayout())
        } finally {
            tabletController.pause().stop().destroy()
        }
    }

    @Test
    fun playerActivityCreatesWithSeriesJsonAndSafeControls() {
        val intent = android.content.Intent()
            .putExtra(
                "series_json",
                Series("999", "红果测试短剧", badge = "100集全", tags = "甜宠 · 逆袭").toJson().toString(),
            )
            .putExtra("episode_count", 12)
        val controller = Robolectric.buildActivity(MobilePlayerActivity::class.java, intent).create().start().resume().visible()
        try {
            val activity = controller.get()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertFalse(activity.isFinishing)
            assertEquals(
                androidx.viewpager2.widget.ViewPager2.ORIENTATION_VERTICAL,
                activity.episodePager.orientation,
            )
            assertTrue(activity.episodePager.isUserInputEnabled)
            val labels = mutableListOf<String>()
            val views = mutableListOf<android.view.View>()
            fun collect(view: android.view.View) {
                views += view
                if (view is android.widget.TextView && view.text.isNotBlank()) {
                    labels += view.text.toString()
                }
                if (view is android.view.ViewGroup) {
                    for (i in 0 until view.childCount) collect(view.getChildAt(i))
                }
            }
            collect(activity.window.decorView)
            assertTrue(labels.any { it.contains("红果测试短剧") })
            assertFalse(labels.any { it == "下集" })
            assertTrue(labels.any { it == "选集" })
            assertTrue(views.any { it is androidx.media3.ui.PlayerView })

            // 点击锁屏按钮后应同步禁用 ViewPager2 竖滑换集
            val lockLabel = views.filterIsInstance<android.widget.TextView>().first { it.text == "锁屏" }
            (lockLabel.parent as android.view.View).performClick()
            assertFalse(activity.episodePager.isUserInputEnabled)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun seriesOrganizerSortsByHeatDescAndSeasonsAsc() {
        val mixed = listOf(
            Series("8", "万妖图录传第八季", badge = "全109集"),
            Series("9", "万妖图录传第九季", badge = "全107集"),
            Series("4", "万妖图录传第四季", badge = "全69集"),
            Series("100", "孤品爆剧"),
            Series("3", "万妖图录传第三季", badge = "全58集"),
            Series("5", "万妖图录传：月落镇魔第五季", badge = "全60集"),
            Series("1", "万妖图录传第一季", badge = "全81集"),
            Series("14", "万妖图录传第十四季", badge = "全202集"),
            Series("15", "万妖图录传第十五季", badge = "全187集"),
            Series("13", "万妖图录传第十三季", badge = "全209集"),
            Series("202", "满院亲戚全是上古大妖第二季"),
            Series("201", "满院亲戚全是上古大妖"),
        )
        val heats = mapOf(
            "100" to com.hongguotv.core.SeriesHeat(90_000_000L, "9000万热度"),
            "1" to com.hongguotv.core.SeriesHeat(15_000_000L, "1500万热度"),
        )
        val rankPositions = mapOf(
            "201" to com.hongguotv.core.RankPosition(rank = 1, heat = "5746万热度"),
        )
        val groups = MobileSeriesOrganizer.organizeGroups(mixed, heats, rankPositions, query = "万妖图录传第五季")
        // 热播榜第1名所在系列最高 -> 孤品爆剧其次 -> 万妖图录传第三
        assertEquals(listOf("201", "100", "1"), groups.map { it.seasons.first().series.id })

        val daxiSeasons = groups[0].seasons.map { it.seasonNumber }
        assertEquals(listOf(1, 2), daxiSeasons)

        val wanyaoGroup = groups[2]
        assertEquals(listOf(1, 3, 4, 5, 8, 9, 13, 14, 15), wanyaoGroup.seasons.map { it.seasonNumber })
        assertEquals("5", wanyaoGroup.matchedSeasonId)
    }

    @Test
    fun mainActivityFeedUsesVerticalViewPagerAndTheaterTabsAreNotTruncated() {
        val controller = Robolectric.buildActivity(MobileMainActivity::class.java).create().start().resume()
        try {
            val activity = controller.get()
            val root = activity.window.decorView
            activity.selectTab(MobileMainActivity.NavTab.FEED)
            val pagers = mutableListOf<androidx.viewpager2.widget.ViewPager2>()
            fun findPagers(v: android.view.View) {
                if (v is androidx.viewpager2.widget.ViewPager2) pagers += v
                if (v is android.view.ViewGroup) {
                    for (i in 0 until v.childCount) findPagers(v.getChildAt(i))
                }
            }
            findPagers(root)
            assertTrue(pagers.any { it.orientation == androidx.viewpager2.widget.ViewPager2.ORIENTATION_VERTICAL })

            activity.selectTab(MobileMainActivity.NavTab.THEATER)
            val labels = mutableListOf<android.widget.TextView>()
            val recyclers = mutableListOf<androidx.recyclerview.widget.RecyclerView>()
            fun collectTheater(v: android.view.View) {
                if (v is android.widget.TextView) labels += v
                if (v is androidx.recyclerview.widget.RecyclerView) recyclers += v
                if (v is android.view.ViewGroup) {
                    for (i in 0 until v.childCount) collectTheater(v.getChildAt(i))
                }
            }
            collectTheater(root)
            assertTrue(recyclers.isNotEmpty())
            val zhaoju = labels.first { it.text == "推荐" }
            val rebo = labels.first { it.text == "热门" }
            assertEquals(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, zhaoju.layoutParams.width)
            assertEquals(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, rebo.layoutParams.width)
            // 剧场页切入后输入框不得自动获焦弹软键盘，且无顶部覆盖式 banner
            val searchEdit = viewsOfType(root, android.widget.EditText::class.java).firstOrNull()
            assertNotNull(searchEdit)
            assertFalse(searchEdit!!.hasFocus())
            val bannerParent = findUpdateBannerParent(activity)
            assertTrue(bannerParent is android.widget.LinearLayout)

            // 追剧页子 Tab 也必须显式 WRAP_CONTENT + 单行防截断
            activity.selectTab(MobileMainActivity.NavTab.LIBRARY)
            val libLabels = viewsOfType(root, android.widget.TextView::class.java)
            val pursuing = libLabels.first { it.text == "在追" }
            assertEquals(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, pursuing.layoutParams.width)

            // 热度排序元数据对齐且过滤 <1 万杂乱计数
            val entries = MobileSeriesOrganizer.organizeFlatWithMeta(
                items = listOf(Series("a", "低计数剧"), Series("b", "大爆剧")),
                heats = mapOf(
                    "a" to com.hongguotv.core.SeriesHeat(1021L, "1021次播放"),
                    "b" to com.hongguotv.core.SeriesHeat(23_780_000L, "2378万次播放"),
                ),
            )
            assertEquals(listOf("b", "a"), entries.map { it.series.id })
            assertFalse(com.hongguotv.core.SeriesHeat(entries[1].heatScore, entries[1].heatLabel).isDisplayablePopularity())
            assertTrue(com.hongguotv.core.SeriesHeat(entries[0].heatScore, entries[0].heatLabel).isDisplayablePopularity())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun <T : android.view.View> viewsOfType(root: android.view.View, clazz: Class<T>): List<T> {
        val out = mutableListOf<T>()
        fun walk(v: android.view.View) {
            if (clazz.isInstance(v)) out += clazz.cast(v)!!
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
        return out
    }

    private fun findUpdateBannerParent(activity: MobileMainActivity): android.view.ViewParent? {
        val field = MobileMainActivity::class.java.getDeclaredField("updateBanner").apply { isAccessible = true }
        val banner = field.get(activity) as android.view.View
        return banner.parent
    }

    // 拦住外部取源与启动时的历史任务。计数来自 Activity 的真实派发，错误和目录按指定顺序送达。
    @Test
    fun feedNeverReplaysAccountCookiesAcrossSwitchAndLogout() {
        val runtime = MobileRuntime.get(org.robolectric.RuntimeEnvironment.getApplication())
        assertSame(runtime.http.connectionPool, runtime.feedHttp.connectionPool)
        val server = MockWebServer()
        val body = """{"code":0,"data":{"tab_item":[{"tab_type":16,"cell_data":[
            {"cell_data":[{"video_data":[{"series_id":"123","title":"测试"}]}]}
        ]}]}}"""
        server.enqueue(MockResponse().addHeader("Set-Cookie", "sid=A; Path=/").setBody(body))
        repeat(2) { server.enqueue(MockResponse().setBody(body)) }
        server.start()
        try {
            // 在 OkHttp 注入 Cookie 之前仅替换目标地址，读取服务器实际收到的全部 Cookie 头。
            val local = server.url("/feed").newBuilder().host("127.0.0.1").build()
            val client = runtime.feedHttp.newBuilder().addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().url(local).build())
            }.build()
            for (cookie in listOf("sid=A", "sid=B", null)) {
                val account = cookie?.let { com.hongguotv.core.AccountCredentials(it) }
                com.hongguotv.core.RecommendationFeed(client, account).page(1)
                val request = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
                assertEquals(listOfNotNull(cookie), request.headers.values("Cookie"))
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun refreshedFirstPageRebuildsSecondPageCursorBeforeThirdPage() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val requests = DispatchQueue()
        var session = 0
        var cursor = 0
        val tab = TheaterTabView(activity, MobileRuntime.get(activity), searchSource = { keyword, page ->
            if (page == 1) {
                session++
                cursor = 0
            }
            if (page != cursor + 1) throw com.hongguotv.core.SearchSessionExpiredException()
            cursor = page
            CatalogPage(listOf(Series("$session-$page", keyword)), page < 3)
        })
        tab.field("loadExecutor").set(tab, requests)
        tab.field("organizer").set(tab, DispatchQueue())
        try {
            tab.view()
            requests.tasks.clear()
            fun load(page: Int) {
                tab.runSearch("同一关键词", page)
                requests.tasks.removeAt(0).run()
                drainMain()
                assertEquals(page, tab.searchPage)
            }
            val main = shadowOf(android.os.Looper.getMainLooper())
            load(1)
            main.idleFor(60, TimeUnit.SECONDS)
            load(2)
            assertEquals(listOf("1-1", "1-2"), tab.searchItems.map { it.id })
            main.idleFor(35, TimeUnit.SECONDS)
            load(1)
            assertEquals("2-1", tab.searchItems.single().id)
            load(2)
            assertEquals("2-2", tab.searchItems.last().id)
            load(3)
            assertEquals(listOf("2-1", "2-2", "2-3"), tab.searchItems.map { it.id })
        } finally {
            tab.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun fullFeedWindowResetsBudgetOnlyForNewVisibleIds() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val tab = FeedTabView(activity, MobileRuntime.get(activity))
        val state = tab.field("state").get(tab) as DramaFeedState
        state.append(CatalogPage((1..72).map { Series("s$it", "作品$it") }, true), 1)
        state.move(20)
        try {
            tab.view()
            tab.field("hidden").set(tab, setOf("s73", "s75", "s76", "s77"))
            fun append(id: Int) = tab.appendAndNeedsFill(
                CatalogPage(listOf(state.items.last(), Series("s$id", "作品$id")), true), state.page + 1)
            assertTrue(append(73))
            assertFalse(append(74))
            assertEquals(72, state.items.size)
            assertEquals("s74", state.items.last().id)
            assertTrue(append(75))
            assertTrue(append(76))
            assertFalse(append(77))
        } finally {
            tab.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun favoriteWritePublishesImmutableSnapshotBeforeIconRead() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val store = MobilePrefsStore(context)
        val series = Series("favorite-snapshot", "收藏")
        assertTrue(store.toggleLocalFavorite(series))
        val saved = store.field("favoriteCache").get(store) as Pair<*, *>
        val snapshot = store.localFavorites()
        assertSame(saved.second, snapshot)
        assertSame(series, snapshot.first())
        assertTrue(runCatching { (snapshot as MutableList<Series>).clear() }.exceptionOrNull() is UnsupportedOperationException)
        assertFalse(store.toggleLocalFavorite(series))
        assertFalse(store.isLocalFavorite(series.id))
        assertSame(series, snapshot.first())
    }

    @Test
    fun loginKeepsQrPollAndSkipsSupersededRequests() {
        val jobs = DispatchQueue()
        val session = MobileLoginDialog.Session(jobs)
        val sms = MobileLoginDialog.Mode.SMS
        val qr = MobileLoginDialog.Mode.QR
        val calls = mutableListOf<String>()
        val first = checkNotNull(session.begin(sms))
        assertNull(session.begin(sms))
        session.execute(first) { calls += "过期短信" }
        val scan = checkNotNull(session.begin(qr))
        assertNull(session.begin(qr))
        session.ready(scan, true)
        session.execute(scan) { calls += "轮询" }
        assertNull(session.verify())
        jobs.tasks.forEach { it.run() }
        jobs.tasks.clear()
        assertEquals(listOf("轮询"), calls)
        val refresh = checkNotNull(session.begin(qr))
        session.execute(refresh) { calls += "过期二维码" }
        session.ready(checkNotNull(session.begin(sms)), false)
        assertNull(session.verify())
        session.ready(checkNotNull(session.begin(sms)), true)
        val verify = checkNotNull(session.verify())
        assertNull(session.verify())
        session.execute(verify) { calls += "校验" }
        jobs.tasks.forEach { it.run() }
        assertEquals(listOf("轮询", "校验"), calls)
    }

    @Test
    fun castMapsOnlyKnownErrorsAndLimitsFailureBodies() {
        val server = MockWebServer()
        server.start()
        try {
            val endpoint = "http://127.0.0.1:${server.port}/0123456789abcdef"
            val client = TvCastClient()
            fun failure(response: MockResponse): String? {
                server.enqueue(response.setResponseCode(400))
                val error = runCatching { client.checkStatus(endpoint) }.exceptionOrNull()
                assertTrue(error is IOException)
                return error?.message
            }
            fun error(message: String) = failure(MockResponse().setBody(JSONObject().put("error", message).toString()))
            assertEquals("电视端列表已过期，请重新读取", error("列表已过期，请重新读取"))
            assertEquals("电视端账户已切换，请重新读取列表", error("账户已切换，请重新读取列表"))
            assertEquals("电视端返回 HTTP 400", error("账户已切换，请重新读取列表 secret"))
            assertEquals("电视端返回 HTTP 400", failure(MockResponse().setBody("<html>secret</html>")))
            assertEquals("电视端响应过大", failure(MockResponse().setChunkedBody("x".repeat(262145), 4096)))
        } finally {
            server.shutdown()
        }
    }

    class MissingSettingsActivity : Activity() {
        override fun startActivity(intent: android.content.Intent) {
            throw android.content.ActivityNotFoundException()
        }
    }

    @Test
    fun missingInstallSettingsClearsPendingFlagAndShowsManualSteps() {
        val controller = Robolectric.buildActivity(MissingSettingsActivity::class.java).setup()
        val updater = MobileAppUpdater(controller.get())
        val update = AppUpdate(BuildConfig.VERSION_CODE.toLong() + 1, "2.0.0", 23, "mobile-v2", "test.apk", 10, "0".repeat(64), "")
        try {
            updater.start()
            updater.field("availableUpdate").set(updater, update)
            updater.field("verified").set(updater, update)
            updater.javaClass.getDeclaredMethod("launchInstaller").apply { isAccessible = true }.invoke(updater)
            val dialog = updater.field("activeDialog").get(updater) as android.app.AlertDialog
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            drainMain()
            assertFalse(updater.field("pendingInstallPermission").getBoolean(updater))
            assertTrue(updater.statusText.contains("手动前往系统设置"))
            assertTrue(updater.statusText.contains("安装未知应用"))
        } finally {
            updater.destroy()
            controller.pause().stop().destroy()
        }
    }

    private fun drainMain() = shadowOf(android.os.Looper.getMainLooper()).idle()

    @Test
    @Suppress("UNCHECKED_CAST")
    fun theaterReusesPosterAndIgnoresLateSearchAndWrongBoard() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val requests = DispatchQueue()
        var secondPageAttempts = 0
        val tab = TheaterTabView(activity, MobileRuntime.get(activity),
            searchSource = { keyword, page ->
                if (page == 2 && ++secondPageAttempts == 1) throw IOException("timeout")
                CatalogPage(listOf(Series("$keyword$page", keyword)), true)
            },
            rankSource = { board ->
                if (board == RankBoard.COMIC) throw IOException("offline")
                RankSnapshot(board, listOf(Series("rank", "总榜")), ComicRanking(emptyMap(), 1, ""))
            })
        tab.field("loadExecutor").set(tab, requests)
        tab.field("organizer").set(tab, DispatchQueue())
        try {
            tab.view()
            requests.tasks.clear()
            val adapter = tab.recyclerView.adapter as ListAdapter<TheaterTabView.TheaterRow, RecyclerView.ViewHolder>
            adapter.submitList(null)
            adapter.submitList(listOf(
                TheaterTabView.TheaterRow.PosterTile(Series("1", "第一部", tags = "古装"), "全10集"),
                TheaterTabView.TheaterRow.PosterTile(Series("2", "第二部"), "全20集"),
            ))
            val holder = adapter.createViewHolder(tab.recyclerView, adapter.getItemViewType(0))
            adapter.onBindViewHolder(holder, 0)
            val card = holder.itemView as MobilePoster
            val cover = card.cover
            val frame = card.getChildAt(0)
            adapter.onBindViewHolder(holder, 1)
            assertSame(frame, card.getChildAt(0))
            assertSame(cover, card.cover)
            assertEquals("第二部", card.title.text.toString())
            assertEquals(android.view.View.GONE, card.tags.visibility)
            adapter.onViewRecycled(holder)
            assertNull(cover.drawable)

            fun respond() { requests.tasks.removeAt(0).run(); drainMain() }
            tab.runSearch("乙", 1)
            respond()
            tab.runSearch("甲", 1)
            requests.tasks.removeAt(0).run() // 甲已成功，主线程尚未提交
            tab.runSearch("乙", 1)
            assertTrue(requests.tasks.isEmpty())
            drainMain()
            assertEquals("乙1", tab.searchItems.single().id)
            tab.runSearch("乙", 2)
            respond()
            assertEquals(1, tab.searchPage)
            tab.runSearch("乙", 2)
            respond()
            assertEquals(2, tab.searchPage)
            assertEquals(2, secondPageAttempts)
            tab.loadRanking(RankBoard.ALL)
            respond()
            assertEquals(RankBoard.ALL, tab.rankSnapshot?.board)
            tab.loadRanking(RankBoard.REAL)
            requests.tasks.removeAt(0).run()
            tab.loadRanking(RankBoard.COMIC)
            respond()
            assertNull(tab.rankSnapshot)
        } finally {
            tab.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun librarySnapshotDoesNotWaitOnBusyWriterAndOrdersCrossStoreDeletion() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val prefs = MobilePrefsStore(context)
        val worker = MobilePrefsStore::class.java.getDeclaredField("historyWorker")
            .apply { isAccessible = true }.get(null) as ExecutorService
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val blocked = worker.submit<Boolean> { entered.countDown(); gate.await(5, TimeUnit.SECONDS) }
        val s = Series("serial", "追剧测试")
        val positions = mutableListOf<Long?>()
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            prefs.recordHistory(s, 1, "ep2", 42000L)
            prefs.readLibrary { positions.add(it.progress[s.id]?.positionMs) }
            MobilePrefsStore(context).removeHistory(s.id)
            prefs.readLibrary { positions.add(it.progress[s.id]?.positionMs) }
            val cancel = prefs.readLibrary { fail("取消后不应回调") }
            cancel()
            assertFalse(blocked.isDone)
            assertTrue(positions.isEmpty())
        } finally {
            gate.countDown()
        }
        assertTrue(blocked.get(3, TimeUnit.SECONDS))
        assertNull(prefs.progressOf(s.id))
        drainMain()
        assertEquals(listOf(42000L, null), positions)
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun feedRecyclesImagesAndRestoresOnlyVisibleItems() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val runtime = MobileRuntime.get(activity)
        val tab = FeedTabView(activity, runtime)
        val first = Series("feed-one", "前页", tags = "爱情·都市")
        val second = Series("feed-two", "后页")
        val state = tab.field("state").get(tab) as DramaFeedState
        state.append(CatalogPage(listOf(first, second), false), 1)
        try {
            tab.view()
            val adapter = tab.viewPager.adapter as RecyclerView.Adapter<RecyclerView.ViewHolder>
            val holder = adapter.createViewHolder(tab.viewPager, 0)
            adapter.onBindViewHolder(holder, 0)
            val poster = holder.field("posterView").get(holder) as android.widget.ImageView
            val tags = holder.field("metaRow").get(holder) as android.widget.LinearLayout
            val chip = tags.getChildAt(0)
            adapter.onBindViewHolder(holder, 1)
            assertSame(chip, tags.getChildAt(0))
            assertEquals(android.view.View.GONE, tags.visibility)
            poster.setImageDrawable(android.graphics.drawable.ColorDrawable(0))
            adapter.onViewRecycled(holder)
            assertNull(poster.drawable)
            assertNull(holder.field("bound").get(holder))
            tab.hide(first)
            assertEquals(1, adapter.itemCount)
            tab.pause()
            assertNull(tab.viewPager.adapter)
            tab.resume()
            assertEquals(1, tab.viewPager.adapter?.itemCount)
            tab.destroy()
            tab.resume()
            assertNull(tab.viewPager.adapter)
        } finally {
            runtime.prefs.unhideSeries(first.id)
            if (tab.viewPager.adapter != null) tab.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun imageSubscriptionsShareDownloadsAndCancelOnlyAfterLastViewLeaves() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val loader = MobileImageLoader(OkHttpClient(), context)
        val jobs = DispatchQueue()
        loader.field("worker").set(loader, jobs)
        val first = android.widget.ImageView(context)
        val other = android.widget.ImageView(context)
        val url = "https://example.invalid/shared.jpg"
        try {
            loader.load(first, url, 140, 180)
            val original = first.tag
            loader.load(other, url, 720, 1280)
            assertEquals(1, jobs.tasks.size)
            val request = jobs.tasks.single()
            loader.load(first, url, 360, 480)
            assertNotSame(original, first.tag)
            assertEquals(1, jobs.tasks.size)
            loader.clear(other)
            assertFalse(request.field("cancelled").getBoolean(request))
            loader.clear(first)
            assertTrue(request.field("cancelled").getBoolean(request))
            assertNull(first.tag)
            assertNull(other.tag)
        } finally {
            loader.shutdown()
        }
    }

    @Test
    fun updateGateRejectsRepeatedChecksAndStopsBeforeInstallingBadDownload() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val jobs = DispatchQueue()
        var downloads = 0
        val next = AppUpdate(BuildConfig.VERSION_CODE.toLong() + 1, "2.0.0", 23, "mobile-v2", "test.apk", 10, "0".repeat(64), "")
        val source = object : AppUpdateSource {
            override fun latest() = next
            override fun download(update: AppUpdate, file: java.io.File, progress: (Int) -> Unit) {
                if (++downloads == 1) throw java.net.SocketTimeoutException()
                progress(100)
            }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val updater = MobileAppUpdater(activity, source)
        updater.field("worker").set(updater, jobs)
        try {
            activity.getSharedPreferences("mobile_updates", Activity.MODE_PRIVATE).edit()
                .putLong("last_check", System.currentTimeMillis()).apply()
            updater.start()
            updater.check(false)
            assertTrue(jobs.tasks.isEmpty())
            updater.check(true)
            jobs.tasks.removeAt(0).run()
            updater.pause()
            drainMain()
            assertSame(next, updater.availableUpdate)
            assertNull(updater.field("activeDialog").get(updater))
            updater.start()
            updater.downloadAndInstall(next)
            updater.pause()
            jobs.tasks.removeAt(0).run()
            drainMain()
            assertEquals(2, downloads)
            assertTrue(updater.statusText.contains("校验失败"))
            assertNull(updater.field("verified").get(updater))
            assertNull(updater.field("activeDialog").get(updater))
        } finally {
            updater.destroy()
            updater.check(true)
            assertTrue(jobs.tasks.isEmpty())
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun accountEpochRejectsQueuedRefreshAndReservationsUseIndependentRawOffsets() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val prefs = MobilePrefsStore(context)
        val manager = MobileAccountManager(context, OkHttpClient.Builder()
            .addInterceptor { throw IOException("offline") }.build(), prefs)
        val jobs = DispatchQueue()
        manager.field("worker").set(manager, jobs)
        try {
            val creds = manager.field("credentials")
            creds.set(manager, com.hongguotv.core.AccountCredentials("a"))
            var stale = false
            manager.refreshCloud { stale = true }
            jobs.tasks.removeAt(0).run()
            manager.signOut()
            creds.set(manager, com.hongguotv.core.AccountCredentials("b"))
            drainMain()
            assertFalse(stale)
            assertFalse(manager.reservationState.loading)
            assertEquals("b", manager.credentials?.cookie)
            assertNull(manager.syncError(5, 0))
            assertTrue(manager.syncError(5, 1)!!.contains("部分"))
            assertTrue(manager.syncError(5, 5)!!.startsWith("同步失败"))
            val entry = CloudReservation(Series("r", "新季"), true, 0L)
            val online = MobileAccountManager.ReservationStream()
                .accept(ReservationPage(listOf(entry, entry), true), false)
            val pending = MobileAccountManager.ReservationStream()
                .accept(ReservationPage(listOf(entry.copy(online = false)), false), false)
            assertEquals(2, online.offset)
            assertEquals(1, online.rows.size)
            assertTrue(online.more)
            assertEquals(1, pending.offset)
            assertFalse(pending.more)
            prefs.updateReservations("a", setOf("r"), emptySet())
            assertTrue(prefs.updateReservations("b", emptySet(), setOf("r")).isEmpty())
            assertEquals(setOf("r"), prefs.updateReservations("a", emptySet(), setOf("r")))
            prefs.markOnlineReservationsSeen(setOf("r"), "a")
            assertTrue(prefs.updateReservations("a", emptySet(), setOf("r")).isEmpty())
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun castRejectsAmbiguousEndpointsAndOversizeChunkedReplies() {
        val token = "0123456789abcdef"
        val endpoint = "http://127.0.0.1:12345/$token"
        assertNotNull(TvCastClient.parseEndpoint(endpoint))
        for (url in listOf("$endpoint?x=1", "$endpoint#x", endpoint.replace("127", "user@127"),
            endpoint.replace(token, "short"), endpoint.replace("12345", "80"), endpoint.replace("127.0.0.1", "8.8.8.8"))) {
            assertNull(TvCastClient.parseEndpoint(url))
        }
        val server = MockWebServer()
        server.enqueue(MockResponse().setChunkedBody("x".repeat(262145), 4096))
        server.start()
        try {
            val failure = runCatching { TvCastClient().checkStatus("http://127.0.0.1:${server.port}/$token") }.exceptionOrNull()
            assertTrue(failure is IOException && failure.message.orEmpty().contains("过大"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun organizerNormalizesWidthDeduplicatesAndOrdersSubtitleSeasons() {
        val second = Series("2", "同一故事：重逢第２季")
        val first = Series("1", "同一故事：初识第一季")
        val group = MobileSeriesOrganizer.organizeGroups(listOf(second, first, second), query = "同一故事第二季").single()
        assertEquals(listOf("1", "2"), group.seasons.map { it.series.id })
        assertEquals("2", group.matchedSeasonId)
        assertEquals(115, MobileSeriesOrganizer.parseChineseOrArabicNumber("一百一十五"))
    }

    private class DispatchQueue : ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue<Runnable>()) {
        val tasks = mutableListOf<Runnable>()
        override fun execute(command: Runnable) { tasks += command }
    }

    private fun Any.field(name: String) = this.javaClass.getDeclaredField(name).apply { isAccessible = true }

    private fun MobilePlayerActivity.call(name: String, vararg args: Any?) {
        val method = this.javaClass.declaredMethods.single { it.name == name && it.parameterTypes.size == args.size }
        method.isAccessible = true
        method.invoke(this, *args)
    }

    private fun MobilePlayerActivity.value(name: String) = this.field(name).get(this)

    private fun MobilePlayerActivity.reportOpenFailure(error: MobileOpenFailure) {
        call("handleFailure", error.kind, error.ladder, error.attempted, error.rejectedTrack)
    }

    private fun withPlayer(test: MobilePlayerActivity.(DispatchQueue) -> Unit) {
        val intent = android.content.Intent().putExtra("series_json", Series("999", "回归短剧").toJson().toString())
            .putExtra("first_episode_id", "101")
        val controller = Robolectric.buildActivity(MobilePlayerActivity::class.java, intent)
        val activity = controller.get()
        val opens = DispatchQueue()
        activity.field("playbackExecutor").set(activity, opens)
        activity.field("auxExecutor").set(activity, DispatchQueue())
        controller.create().start().resume()
        try {
            activity.call("openSelection", 0, 0L, null)
            assertEquals(1, opens.tasks.size)
            activity.test(opens)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun rotatingSignaturesAndLateDirectoryCannotRestartTerminalPlayback() = withPlayer { opens ->
        val budget = value("recovery") as MobileRecovery
        val before = org.robolectric.shadows.ShadowToast.shownToastCount()
        val tiers = listOf(1080, 720, 540, 480, 360).map {
            Rendition(it, "h264", it, it * 2, "https://cdn.example.org/$it", null)
        }
        repeat(4) { round ->
            val fresh = tiers.map { it.copy(url = it.url + "?sign=$round") }
            val rows = MobileStreamOpener.chooseCandidates(fresh, 1080, excludedUrls = budget.failedUrls,
                failedTiers = budget.failedTiers, preferAvc = budget.preferAvc) { true }
            assertEquals(tiers[round].quality, rows.first().quality)
            call("handleFailure", MobileFailure.VIDEO, StreamLadder(rows), rows.first(), null)
        }
        assertTrue(budget.terminal)
        assertTrue(budget.noticeShown)
        call("applyDirectory", Detail(Series("999", "回归短剧"), listOf("102", "103")))
        call("pausePlayback")
        call("resumePlayback")
        assertSame(budget, value("recovery"))
        assertEquals(4, budget.attempts)
        assertEquals(4, opens.tasks.size)
        assertEquals("101", value("requestedEpisodeId"))
        assertEquals(false, value("wantsPlay"))
        assertEquals(before, org.robolectric.shadows.ShadowToast.shownToastCount())
        call("togglePlayPause")
        assertEquals("102", value("requestedEpisodeId"))
        assertNotSame(budget, value("recovery"))
        assertEquals(5, opens.tasks.size)
    }

    @Test
    fun pauseCancelsOpenAndPrefetchReleasesPlayerAndDefersFaultUntilResume() = withPlayer { opens ->
        val budget = value("recovery") as MobileRecovery
        val scope = value("activePlayScope") as RequestScope
        val button = (value("playPauseLabel") as android.widget.TextView).parent as android.view.View
        button.performClick()
        assertThrows(IOException::class.java) { scope.run { fail("取消后不能再取源") } }
        assertNull(value("activePlayScope"))
        assertNotNull(value("pendingOpen"))
        // 已取消的取源任务即使从工作队列出队也不能访问媒体或回写状态。
        opens.tasks.single().run()
        assertEquals(1, opens.tasks.size)
        call("applyDirectory", Detail(Series("999", "回归短剧"), listOf("102")))
        call("pausePlayback")
        call("resumePlayback")
        assertEquals(1, opens.tasks.size)
        assertEquals(false, value("wantsPlay"))
        button.performClick()
        assertSame(budget, value("recovery"))
        assertEquals("102", value("requestedEpisodeId"))
        assertEquals(2, budget.attempts)
        call("pausePlayback")
        assertNull(value("activePlayScope"))
        call("resumePlayback")
        assertEquals(3, budget.attempts)

        val row = Rendition(720, "h264", 720, 1280, "https://cdn.example.org/ok", null)
        val requests = mutableListOf<String>()
        val http = mediaClient(requests)
        val stream = MobileStreamOpener.open(ContentRepository(http), http, "102", 720,
            ladderOverride = StreamLadder(listOf(row)), supports = ::supportsAvc)
        val next = requireNotNull(stream.reopen(http))
        val prefetch = value("prefetcher") as MobileEpisodePrefetcher
        prefetch.field("ready").set(prefetch, next)
        val preview = value("seekPreview") as MobileSeekPreview
        val previewScope = preview.field("scope").get(preview) as RequestScope
        var releases = 0
        fun newPlayer() = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { _, method, _ ->
            when (method.name) {
                "getPlaybackState" -> androidx.media3.common.Player.STATE_READY
                "getCurrentPosition" -> 12_345L
                "release" -> { releases++; null }
                else -> null
            }
        }
        field("inFlightOpen").set(this, null)
        field("activePlayScope").set(this, null)
        field("openedStream").set(this, stream)
        field("player").set(this, newPlayer())
        field("firstFrame").setBoolean(this, true)
        budget.markStarted()
        button.performClick()
        assertEquals(1, releases)
        assertNull(value("player"))
        assertNull(value("openedStream"))
        assertNull(next.video.preparedSource())
        assertNull(stream.video.preparedSource())
        assertThrows(IOException::class.java) { previewScope.run { fail("预览未取消") } }
        assertEquals(12_345L, value("pendingPositionMs"))
        val suspended = value("suspendedStream") as MobileOpenedStream
        assertNotNull(suspended.video.preparedSource())
        call("pausePlayback")
        // 模拟暂停标志已置位、播放器错误先于清理到达的交错，必须立即释放出错实例。
        val faulted = requireNotNull(suspended.reopen(http))
        field("openedStream").set(this, faulted)
        field("player").set(this, newPlayer())
        call("handleFailure", MobileFailure.NETWORK, null, null, null)
        assertEquals(2, releases)
        assertNull(value("player"))
        assertNull(value("openedStream"))
        assertNull(faulted.video.preparedSource())
        assertNull(suspended.video.preparedSource())
        assertNull(value("suspendedStream"))
        assertNotNull(value("pendingOpen"))
        call("resumePlayback")
        assertEquals(3, opens.tasks.size)
        assertEquals(listOf("/ok"), requests)
        button.performClick()
        assertEquals(4, opens.tasks.size)
        call("pausePlayback")
        call("resumePlayback")
        assertTrue(budget.terminal)
        assertEquals(4, opens.tasks.size)
    }

    /** 队列只拦截异步派发，按 Activity 实际选定的请求和预算执行取源。 */
    private fun MobilePlayerActivity.openQueued(
        repo: ContentRepository, http: OkHttpClient, quality: Int,
        supports: (VideoTracks.Track) -> Boolean,
    ): MobileOpenedStream {
        val request = requireNotNull(value("inFlightOpen"))
        val budget = value("recovery") as MobileRecovery
        return MobileStreamOpener.open(repo, http, value("requestedEpisodeId") as String, quality,
            exactRenditionUrl = request.field("exact").get(request) as String?,
            ladderOverride = request.field("ladder").get(request) as StreamLadder?,
            decoderFallback = request.field("fallback").getBoolean(request),
            failedTiers = budget.failedTiers, excludedUrls = budget.failedUrls,
            preferAvc = budget.preferAvc, supports = supports)
    }

    private fun MobilePlayerActivity.attachForTest(stream: MobileOpenedStream): Player.Listener {
        field("activePlayScope").set(this, null)
        call("attachOpenedStream", stream, value("requestedEpisodeId"), value("playGeneration"))
        return value("listener") as Player.Listener
    }

    @Test
    fun newTierMustRenderItsOwnFrameBeforeFreeResume() = withPlayer { opens ->
        val budget = value("recovery") as MobileRecovery
        val http = mediaClient(mutableListOf())
        val repo = ContentRepository(http)
        val high = Rendition(1080, "h265", 1080, 1920, "https://cdn.example.org/high1", null)
        val low = Rendition(720, "h264", 720, 1280, "https://cdn.example.org/ok", null)
        val first = MobileStreamOpener.open(repo, http, "101", 1080,
            ladderOverride = StreamLadder(listOf(high, low)), supports = { true })
        attachForTest(first).onRenderedFirstFrame()
        assertTrue(budget.started)
        call("pausePlayback")
        call("resumePlayback")
        assertEquals(1, budget.attempts)
        call("handleFailure", MobileFailure.VIDEO, null, null, null)
        val next = openQueued(repo, http, 1080) { true }
        assertEquals(low, next.rendition)
        attachForTest(next)
        assertEquals(2, budget.attempts)
        for (attempt in 3..4) {
            assertEquals(false, value("firstFrame"))
            call("pausePlayback")
            assertNotNull(value("suspendedStream"))
            call("resumePlayback")
            assertEquals(attempt, budget.attempts)
            assertNotNull(value("openedStream"))
        }
        call("pausePlayback")
        call("resumePlayback")
        assertTrue(budget.terminal)
        assertEquals(4, budget.attempts)
        assertNull(value("suspendedStream"))
        assertNull(value("player"))
        assertEquals(2, opens.tasks.size)
    }

    private fun compatibilityClient(calls: MutableList<String>, noPrimary: Boolean = false) =
        OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val response = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("OK")
            val path = req.url.encodedPath
            when {
                path == "/expired" -> {
                    calls += "403"
                    response.code(403).body("".toResponseBody())
                }
                path == "/safe" -> {
                    calls += "720p"
                    val bytes = avcHeader()
                    response.code(206).header("Content-Range", "bytes 0-${bytes.lastIndex}/${bytes.size}")
                        .body(bytes.toResponseBody())
                }
                path.contains("/video_tab/") || path.contains("video_model") -> {
                    val fallback = req.url.encodedPath.contains("/video_tab/")
                    val high = !fallback && !noPrimary && calls.isNotEmpty()
                    calls += if (fallback) "compat" else "primary"
                    val path = if (fallback && !noPrimary) "safe" else if (high) "high" else "expired"
                    val row = JSONObject().put("codec_type", if (high) "h265" else "h264")
                        .put("vwidth", if (high) 1080 else 720).put("vheight", if (high) 1920 else 1280)
                        .put("main_url", "https://cdn.example.org/$path")
                    // 只有 VVC 的主模型没有默认可播放源，与有档位但被手机过滤的情况分开。
                    if (noPrimary && !fallback) row.put("codec_type", "bytevc2")
                    val data = JSONObject().put("101", JSONObject().put("video_model",
                        JSONObject().put("video_list", org.json.JSONArray().put(row))))
                    response.code(200).body(JSONObject().put("code", 0).put("data", data).toString().toResponseBody())
                }
                else -> response.code(404).body("".toResponseBody())
            }
            response.build()
        }.build()

    private fun withCompatibilityPlayer(
        noPrimary: Boolean = false,
        test: MobilePlayerActivity.(DispatchQueue, MobileRecovery, List<String>) -> Unit,
    ) {
        val calls = mutableListOf<String>()
        val http = compatibilityClient(calls, noPrimary)
        val repo = ContentRepository(http, playbackSession = PlaybackDeviceSession { DeviceRegister.Registered("100", "200") })
        val runtime = MobileRuntime.get(org.robolectric.RuntimeEnvironment.getApplication())
        val quality = runtime.prefs.preferredQuality
        val oldRepo = runtime.repository
        val oldHttp = runtime.http
        try {
            // 先锁定 720P 偏好再初始化播放器，避免首集入队捕获成默认 1080P；repository/http 则待启动隔离后切换。
            runtime.prefs.preferredQuality = 720
            withPlayer { opens ->
                runtime.field("repository").set(runtime, repo)
                runtime.field("http").set(runtime, http)
                field("supportsTrack").set(this, this@MobileAppTest::supportsAvc)
                test(opens, value("recovery") as MobileRecovery, calls)
            }
        } finally {
            runtime.field("http").set(runtime, oldHttp)
            runtime.field("repository").set(runtime, oldRepo)
            runtime.prefs.preferredQuality = quality
        }
    }

    private fun DispatchQueue.runOpen(index: Int) {
        tasks[index].run()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
    }

    @Test
    fun cancelledQueuedCompatibilityCanStartOnFourthAttempt() = withCompatibilityPlayer { opens, budget, calls ->
        opens.runOpen(0)
        assertTrue(budget.networkRefreshed)
        opens.runOpen(1)
        assertEquals(3, opens.tasks.size)
        assertTrue(requireNotNull(value("inFlightOpen")).let { it.field("fallback").getBoolean(it) })
        assertFalse(budget.compatQueried)
        call("pausePlayback")
        assertNotNull(value("pendingOpen"))
        opens.runOpen(2)
        assertFalse(budget.compatQueried)
        assertEquals(listOf("primary", "403", "primary"), calls)
        call("resumePlayback")
        assertEquals(4, opens.tasks.size)
        opens.runOpen(3)
        assertTrue(budget.compatQueried)
        assertTrue((value("openedStream") as MobileOpenedStream).decoderFallbackUsed)
        (value("listener") as Player.Listener).onRenderedFirstFrame()
        assertTrue(budget.started)
        assertEquals(4, budget.attempts)
        assertEquals(listOf("primary", "403", "primary", "compat", "720p"), calls)
    }

    @Test
    fun autoCompatibilityCannotRepeatAfterExpiredCdn() =
        withCompatibilityPlayer(noPrimary = true) { opens, budget, calls ->
            opens.runOpen(0)
            assertEquals(listOf("primary", "compat", "403"), calls)
            assertTrue(budget.compatQueried)
            assertTrue(budget.networkRefreshed)
            opens.runOpen(1)
            assertEquals(listOf("primary", "compat", "403", "primary"), calls)
            assertEquals(1, calls.count { it == "compat" })
            assertTrue(budget.terminal)
            assertEquals(2, opens.tasks.size)
        }

    @Test
    fun expiredCdnCanRefreshThenQueryCompatibilityExactlyOnce() = withPlayer { opens ->
        val calls = mutableListOf<String>()
        val http = compatibilityClient(calls)
        val repo = ContentRepository(http, playbackSession = PlaybackDeviceSession { DeviceRegister.Registered("100", "200") })
        val budget = value("recovery") as MobileRecovery
        fun open() = openQueued(repo, http, 720, ::supportsAvc)
        val expired = assertThrows(MobileOpenFailure::class.java) { open() }
        assertEquals(MobileFailure.EXPIRED, expired.kind)
        reportOpenFailure(expired)
        assertTrue(budget.networkRefreshed)
        assertFalse(budget.compatQueried)
        val filtered = assertThrows(MobileOpenFailure::class.java) { open() }
        assertEquals(MobileFailure.UNSUPPORTED, filtered.kind)
        assertNull(filtered.attempted)
        assertFalse(filtered.ladder.decoderFallbackUsed)
        reportOpenFailure(filtered)
        assertFalse(budget.compatQueried)
        val safe = open()
        assertTrue(safe.decoderFallbackUsed)
        assertEquals(720, safe.rendition.quality)
        attachForTest(safe).onRenderedFirstFrame()
        assertTrue(budget.compatQueried)
        assertTrue(budget.started)
        assertEquals(3, budget.attempts)
        call("handleFailure", MobileFailure.RESOURCE, null, null, null)
        assertTrue(budget.terminal)
        assertEquals(3, opens.tasks.size)
        assertEquals(listOf("primary", "403", "primary", "compat", "720p"), calls)
    }

    @Test
    fun endedLastEpisodeCannotResumeUntilManualReplay() = withPlayer { opens ->
        val http = mediaClient(mutableListOf())
        val row = Rendition(720, "h264", 720, 1280, "https://cdn.example.org/ok", null)
        val stream = MobileStreamOpener.open(ContentRepository(http), http, "101", 720,
            ladderOverride = StreamLadder(listOf(row)), supports = ::supportsAvc)
        val budget = value("recovery")
        call("applyDirectory", Detail(Series("999", "回归短剧"), listOf("101")))
        val events = attachForTest(stream)
        events.onRenderedFirstFrame()
        events.onPlaybackStateChanged(Player.STATE_ENDED)
        assertEquals(false, value("wantsPlay"))
        call("pausePlayback")
        assertNull(stream.video.preparedSource())
        assertNull(value("suspendedStream"))
        assertNull(value("pendingOpen"))
        call("resumePlayback")
        call("applyDirectory", Detail(Series("999", "回归短剧"), listOf("102")))
        assertSame(budget, value("recovery"))
        assertNull(value("player"))
        assertNull(value("openedStream"))
        assertEquals(1, opens.tasks.size)
        call("togglePlayPause")
        assertNotSame(budget, value("recovery"))
        assertEquals(0L, value("pendingPositionMs"))
        assertEquals("102", value("requestedEpisodeId"))
        assertEquals(2, opens.tasks.size)
    }

    private fun mediaClient(requests: MutableList<String>) = OkHttpClient.Builder().addInterceptor { chain ->
        val req = chain.request()
        val path = req.url.encodedPath
        requests += path
        val bytes = when {
            path.startsWith("/high") -> avcHeader("hvc1", 1080, 1920)
            path == "/bad" -> ByteArray(48)
            path == "/low" -> avcHeader("hvc1")
            else -> avcHeader()
        }
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("OK").code(206)
            .header("Content-Range", "bytes 0-${bytes.lastIndex}/${bytes.size}").body(bytes.toResponseBody()).build()
    }.build()

    @Test
    fun unsupportedRealTrackSkipsFourHighRatesAndPreservesSafeTier() = withPlayer { opens ->
        val budget = value("recovery") as MobileRecovery
        val requests = mutableListOf<String>()
        val http = mediaClient(requests)
        val repo = ContentRepository(http)
        val high = (1..4).map {
            Rendition(1080, "h265", 1080, 1920, "https://cdn.example.org/high$it", null, bitrate = 2_500_000 - it)
        }
        val low = Rendition(720, "h265", 720, 1280, "https://cdn.example.org/low", null)
        // 模型探测通过，只有读取真实 hvc1 样本后才能确认设备不支持。
        val supports: (VideoTracks.Track) -> Boolean = { it.fourcc != "hvc1" || it.width <= 720 }
        val rejected = assertThrows(MobileOpenFailure::class.java) {
            MobileStreamOpener.open(repo, http, "101", 1080,
                ladderOverride = StreamLadder(high + low), supports = supports)
        }
        assertEquals(MobileFailure.UNSUPPORTED, rejected.kind)
        assertEquals(VideoTracks.Track("hvc1", 1080, 1920), rejected.rejectedTrack)
        reportOpenFailure(rejected)
        assertTrue(budget.preferAvc)
        assertTrue(high.all { it.playbackKey() in budget.failedTiers })
        val next = openQueued(repo, http, 1080, supports)
        assertEquals(low, next.rendition)
        attachForTest(next).onRenderedFirstFrame()
        assertTrue(budget.started)
        assertEquals(listOf("/high1", "/low"), requests)
        assertEquals(2, budget.attempts)
        assertEquals(2, opens.tasks.size)

        val mime = MimeTypes.VIDEO_H265
        val caps = android.media.MediaCodecInfo.CodecCapabilities.createFromProfileLevel(mime,
            android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain,
            android.media.MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41)
        val hw = MediaCodecInfo.newInstance("OMX.vendor.hevc.decoder", mime, mime, caps, true, false, true, false, false)
        val sw = MediaCodecInfo.newInstance("c2.android.hevc.decoder", mime, mime, caps, false, true, true, false, false)
        val safe = Format.Builder().setSampleMimeType(mime).setWidth(1280).setHeight(720).setFrameRate(30f).build()
        val full = safe.buildUpon().setWidth(1920).setHeight(1080).build()
        fun decoders(format: Format, software: Boolean, target: Int = 1080) =
            mobileVideoDecoders(listOf(sw, hw), format, target, software)
        assertEquals(listOf(hw, sw), decoders(safe, false))
        assertEquals(listOf(sw), decoders(safe, true))
        assertEquals(listOf(hw), decoders(full, false))
        assertTrue(decoders(full, true).isEmpty())
        for (software in listOf(false, true)) {
            assertTrue(decoders(full, software, 720).isEmpty())
            assertTrue(decoders(safe.buildUpon().setWidth(-1).build(), software).isEmpty())
            for (other in listOf("video/av01", "video/vvc")) {
                val codec = MediaCodecInfo.newInstance("test", other, other, null, false, true, true, false, false)
                assertTrue(mobileVideoDecoders(listOf(codec), safe.buildUpon().setSampleMimeType(other).build(),
                    1080, software).isEmpty())
            }
        }
    }

    @Test
    fun decoderFailureSkipsHighBitrateSiblingsAndCorruptLowResourceOnly() = withPlayer { opens ->
        val budget = value("recovery") as MobileRecovery
        val requests = mutableListOf<String>()
        val http = mediaClient(requests)
        val repo = ContentRepository(http)
        val high = (1..4).map {
            Rendition(1080, "h265", 1080, 1920, "https://cdn.example.org/high$it", null, bitrate = 2_500_000 - it)
        }
        val low = Rendition(720, "h265", 720, 1280, "https://cdn.example.org/bad", null, bitrate = 800_000)
        val good = low.copy(url = "https://cdn.example.org/low", bitrate = 700_000)
        val ladder = StreamLadder(high + low + good)
        fun open() = MobileStreamOpener.open(repo, http, "101", 1080, ladderOverride = ladder,
            failedTiers = budget.failedTiers, excludedUrls = budget.failedUrls, preferAvc = budget.preferAvc,
            supports = { true })
        val first = open()
        field("openedStream").set(this, first)
        field("decoderName").set(this, "hardware.hevc")
        call("handleFailure", MobileFailure.VIDEO, null, null, null)
        assertNull(first.video.preparedSource())
        assertTrue(high.all { it.playbackKey() in budget.failedTiers })
        val broken = assertThrows(MobileOpenFailure::class.java) { open() }
        assertEquals(MobileFailure.RESOURCE, broken.kind)
        assertEquals(low, broken.attempted)
        reportOpenFailure(broken)
        assertTrue(low.url in budget.failedUrls)
        assertFalse(good.playbackKey() in budget.failedTiers)
        open().use { assertEquals(good, it.rendition) }
        assertEquals(listOf("/high1", "/bad", "/low"), requests)
        assertEquals(3, opens.tasks.size)
        assertFalse(budget.networkRefreshed)
        assertFalse(budget.compatQueried)
        assertTrue(safeSoftwareSize(1600, 720))
        assertFalse(safeSoftwareSize(720, 1601))
        assertFalse(safeSoftwareSize(1080, 1920))
    }

    @Test
    fun prefetcherDeliversReadyStreamWithoutClosingItAndReleasesOnCancel() {
        val mp4 = avcHeader()
        val model = JSONObject().put(
            "video_list",
            org.json.JSONArray().put(
                JSONObject()
                    .put("codec_type", "h264")
                    .put("definition", "720p")
                    .put("bitrate", 800_000)
                    .put("vwidth", 720)
                    .put("vheight", 1280)
                    .put("main_url", "https://cdn.example.org/ep2.mp4"),
            ),
        )
        val payload = JSONObject().put("code", 0).put("data", JSONObject().put("video_model", model))
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val response = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("OK")
            if (req.url.host == "cdn.example.org") {
                response.code(206).header("Content-Range", "bytes 0-${mp4.lastIndex}/${mp4.size}")
                    .body(mp4.toResponseBody())
            } else {
                response.code(200).body(payload.toString().toResponseBody())
            }
            response.build()
        }.build()
        val device = PlaybackDeviceSession { DeviceRegister.Registered("100", "200") }
        val repo = ContentRepository(http, playbackSession = device)
        // 推测请求不能自行注册设备，先完成一次前台协商。
        repo.streamLadderWithCompatibility("201")
        val prefetcher = MobileEpisodePrefetcher(repo, http, ::supportsAvc)
        try {
            fun prepared(): MobileOpenedStream {
                prefetcher.prefetch("202", 720)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!prefetcher.isReady() && System.nanoTime() < deadline) Thread.sleep(10L)
                assertTrue(prefetcher.isReady())
                return prefetcher.field("ready").get(prefetcher) as MobileOpenedStream
            }
            for ((episode, quality) in listOf("203" to 720, "202" to 480)) {
                val stale = prepared()
                assertNotNull(stale.video.preparedSource())
                assertNull(prefetcher.takeOpened(episode, quality))
                assertNull(stale.video.preparedSource())
                assertThrows(IOException::class.java) { stale.video.read(0, 1) }
                assertFalse(prefetcher.isReady())
                assertNull(prefetcher.takeOpened("202", 720))
            }
            val cancelled = prepared()
            prefetcher.cancel()
            assertNull(cancelled.video.preparedSource())
            val ready = prepared()
            val took = prefetcher.takeOpened("202", 720)
            assertSame(ready, took)
            took!!.use { stream ->
                assertNotNull(stream.video.preparedSource())
                val head = stream.video.read(0, mp4.size)
                assertEquals(mp4.size, head.size)
            }
            // 已交接的流只允许领取一次。
            assertNull(prefetcher.takeOpened("202", 720))
        } finally {
            prefetcher.cancelAndClear()
        }
    }

    @Test
    fun frameModePlayerViewSwitchesResizeAndLockedRatiosAndPrefsPersist() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val prefs = MobilePrefsStore(context)
        assertEquals(com.hongguotv.core.VideoFrameMode.FIT, prefs.defaultFrameMode)
        prefs.defaultFrameMode = com.hongguotv.core.VideoFrameMode.ZOOM
        assertEquals(com.hongguotv.core.VideoFrameMode.ZOOM, MobilePrefsStore(context).defaultFrameMode)
        assertEquals(com.hongguotv.core.VideoFrameMode.ZOOM, prefs.effectiveFrameMode("series-1"))

        prefs.saveSeriesOverride("series-1", MobileSeriesOverride(frameMode = com.hongguotv.core.VideoFrameMode.FILL))
        assertEquals(com.hongguotv.core.VideoFrameMode.FILL, MobilePrefsStore(context).effectiveFrameMode("series-1"))

        val view = MobileFrameModePlayerView(context)
        view.simulateVideoAspectRatioChangedForTest(16f / 9f)
        assertEquals(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT, view.resizeMode)
        assertEquals(16f / 9f, view.currentAppliedAspectRatioForTest(), 0.001f)

        view.applyFrameMode(com.hongguotv.core.VideoFrameMode.ZOOM)
        assertEquals(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM, view.resizeMode)

        view.applyFrameMode(com.hongguotv.core.VideoFrameMode.FILL)
        assertEquals(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL, view.resizeMode)

        view.applyFrameMode(com.hongguotv.core.VideoFrameMode.PORTRAIT_9_16)
        view.simulateVideoAspectRatioChangedForTest(16f / 9f)
        assertEquals(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT, view.resizeMode)
        assertEquals(9f / 16f, view.currentAppliedAspectRatioForTest(), 0.001f)

        view.applyFrameMode(com.hongguotv.core.VideoFrameMode.WIDE_16_9)
        view.simulateVideoAspectRatioChangedForTest(4f / 3f)
        assertEquals(16f / 9f, view.currentAppliedAspectRatioForTest(), 0.001f)

        view.applyFrameMode(com.hongguotv.core.VideoFrameMode.CLASSIC_4_3)
        view.simulateVideoAspectRatioChangedForTest(16f / 9f)
        assertEquals(4f / 3f, view.currentAppliedAspectRatioForTest(), 0.001f)
    }

    @Test
    fun mobileDanmakuAvoidsCollisionsAndDeduplicatesRecentText() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val danmaku = MobileDanmakuView(context)
        danmaku.layout(0, 0, 1080, 720)
        danmaku.setItems(listOf(
            MobileDanmakuView.Item("1", "高能名场面", 1000),
            MobileDanmakuView.Item("2", "高能名场面", 1200),
            MobileDanmakuView.Item("3", "太燃了", 1200),
            MobileDanmakuView.Item("4", "主角逆袭", 1250),
        ))
        danmaku.updateTime(1250L)
        val field = danmaku.javaClass.getDeclaredField("active").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val active = field.get(danmaku) as List<Any>
        // "高能名场面" 在 4.5s 内仅保留 1 条，三条有效弹幕分配到不同轨道零重叠
        assertEquals(3, active.size)
        val lanes = active.map { item ->
            item.javaClass.getDeclaredField("lane").apply { isAccessible = true }.getInt(item)
        }
        assertEquals(3, lanes.toSet().size)
    }

    @Test
    fun speculativePrefetchPreserves1080AndAllPickerTiersEvenBelowTarget() {
        val postModel = JSONObject().put(
            "video_list",
            org.json.JSONArray().put(
                JSONObject()
                    .put("codec_type", "h264")
                    .put("definition", "720p")
                    .put("bitrate", 600_000)
                    .put("vwidth", 720)
                    .put("vheight", 1280)
                    .put("main_url", "https://cdn.example.org/720.mp4"),
            ),
        )
        val tabModel = JSONObject().put(
            "video_list",
            org.json.JSONArray()
                .put(
                    JSONObject()
                        .put("codec_type", "h264")
                        .put("definition", "1080p")
                        .put("bitrate", 1_600_000)
                        .put("vwidth", 1080)
                        .put("vheight", 1920)
                        .put("main_url", "https://cdn.example.org/1080.mp4"),
                )
                .put(
                    JSONObject()
                        .put("codec_type", "h264")
                        .put("definition", "480p")
                        .put("bitrate", 400_000)
                        .put("vwidth", 480)
                        .put("vheight", 854)
                        .put("main_url", "https://cdn.example.org/480.mp4"),
                ),
        )
        val mp41088 = avcHeader("avc1", 1088, 1920)
        val mp4720 = avcHeader("avc1", 720, 1280)
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val response = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("OK")
            when (req.url.host) {
                "cdn.example.org" -> {
                    val body = if (req.url.encodedPath == "/1080.mp4") mp41088 else mp4720
                    response.code(206).header("Content-Range", "bytes 0-${body.lastIndex}/${body.size}")
                        .body(body.toResponseBody())
                }
                else -> {
                    val body = if (req.method == "POST") {
                        JSONObject().put("code", 0).put("data", JSONObject().put("video_model", postModel)).toString()
                    } else {
                        JSONObject().put("code", 0)
                            .put("data", JSONObject().put("302", JSONObject().put("video_model", tabModel))).toString()
                    }
                    response.code(200).body(body.toResponseBody())
                }
            }
            response.build()
        }.build()
        val device = PlaybackDeviceSession { DeviceRegister.Registered("100", "200") }
        val repo = ContentRepository(http, playbackSession = device)
        // 先完成一次前台设备登记，再以 speculative=true 验证预取能拿到 1080P 且保留宏块对齐 1088 流。
        repo.streamLadderWithCompatibility("301")
        assertEquals(1088, mobileMaxCodedEdge(1080))
        MobileStreamOpener.open(
            repo, http, "302", targetQuality = 1080, speculative = true, supports = ::supportsAvc,
        ).use { opened ->
            assertEquals(1080, opened.rendition.quality)
            assertEquals(listOf(1080, 720, 480), opened.allTiers.map { it.quality })
            assertFalse(opened.fullHdUnverified)
        }
        // 即便当前偏好设为 720P，来自统一阶梯的高/低档仍可在清晰度菜单中展示以支持手动向上切换。
        val customLadder = StreamLadder(
            listOf(
                Rendition(720, "h264", 720, 1280, "https://cdn.example.org/720.mp4", null, bitrate = 600_000),
                Rendition(480, "h264", 480, 854, "https://cdn.example.org/480.mp4", null, bitrate = 400_000),
            ),
            qualityUpgrades = listOf(
                Rendition(1080, "h264", 1080, 1920, "https://cdn.example.org/1080.mp4", null, bitrate = 1_600_000),
            ),
        )
        MobileStreamOpener.open(
            repo, http, "302", targetQuality = 720, ladderOverride = customLadder, supports = ::supportsAvc,
        ).use { opened720 ->
            assertEquals(720, opened720.rendition.quality)
            assertEquals(listOf(1080, 720, 480), opened720.allTiers.map { it.quality })
        }

        // 若预取流仅 720P 且 fullHdUnverified=true，则 1080P 目标下不得直接复用。
        val prefetcher = MobileEpisodePrefetcher(repo, http, ::supportsAvc)
        try {
            val staleStream = MobileOpenedStream(
                com.hongguotv.core.RemoteVideo(
                    http, com.hongguotv.core.StreamInfo("https://cdn.example.org/720.mp4", null, "720", null),
                ),
                Rendition(720, "h264", 720, 1280, "https://cdn.example.org/720.mp4", null),
                emptyList(),
                VideoTracks.Track("avc1", 720, 1280),
                null,
                false,
                emptySet(),
                fullHdUnverified = true,
            )
            val jobClass = Class.forName("com.hongguotv.mobile.MobileEpisodePrefetcher\$Job")
            val jobCtor = jobClass.getDeclaredConstructor(String::class.java, Int::class.javaPrimitiveType, RequestScope::class.java)
                .apply { isAccessible = true }
            prefetcher.field("current").set(prefetcher, jobCtor.newInstance("302", 1080, RequestScope()))
            prefetcher.field("ready").set(prefetcher, staleStream)
            prefetcher.field("savedAt").setLong(prefetcher, android.os.SystemClock.elapsedRealtime())
            assertNull(prefetcher.takeOpened("302", 1080))
        } finally {
            prefetcher.cancelAndClear()
        }
    }
}
