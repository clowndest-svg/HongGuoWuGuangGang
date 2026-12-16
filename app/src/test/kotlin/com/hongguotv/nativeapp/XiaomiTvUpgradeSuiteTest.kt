package com.hongguotv.nativeapp

import android.app.Activity
import android.graphics.Typeface
import android.media.MediaCodecInfo.CodecProfileLevel
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import com.hongguotv.core.*
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class XiaomiTvUpgradeSuiteTest {
    private fun field(owner: Any, name: String) = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun drain(owner: Any, name: String) {
        (field(owner, name).get(owner) as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
    }

    @Test fun codedSizeAndVerificationControlPreparation() {
        val rendition = Rendition(1080, "h265", 1080, 1920, "fixture", null)
        for (edge in 1072..1088) {
            assertTrue(canReusePrepared(1080, true, codedShortEdge(VideoTracks.Track("hvc1", 1924, edge), rendition)))
        }
        val low = codedShortEdge(VideoTracks.Track("avc1", 720, 1280), rendition)
        assertFalse(canReusePrepared(1080, true, low))
        assertTrue(canReusePrepared(1080, false, low))
        assertTrue(canReusePrepared(720, true, low))
        val high = rendition.copy(bitrate = 2_000_000)
        assertSame(high, StreamLadder(listOf(rendition, high)).select(1080))
    }

    @Test fun portraitMainLevel62CanUseCompatibleHardware() {
        val mime = MimeTypes.VIDEO_H265
        val caps = android.media.MediaCodecInfo.CodecCapabilities.createFromProfileLevel(mime,
            CodecProfileLevel.HEVCProfileMain, CodecProfileLevel.HEVCMainTierLevel41)
        val hardware = MediaCodecInfo.newInstance("OMX.vendor.hevc.decoder", mime, mime, caps, true, false, true, false, false)
        val format = Format.Builder().setSampleMimeType(mime).setCodecs("hvc1.1.6.L186")
            .setWidth(1080).setHeight(1924).setFrameRate(30f).build()
        assertTrue(supportsCompatibleHevc(hardware, format, VideoDecoderMode.AUTOMATIC))
    }

    @Test fun refreshedDetailBypassesWarmResult() {
        var count = 0
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val body = when (req.url.encodedPath) {
                "/reading/bookapi/multi-detail/v1/" ->
                    """{"code":0,"data":[{"book_id":"99","book_name":"刷新测试","chapter_number":1}]}"""
                "/reading/bookapi/directory/all_items/v/" ->
                    """{"code":0,"message":"SUCCESS","data":{"item_data_list":[{"item_id":"${++count}"}]}}"""
                else ->
                    """<script>window._ROUTER_DATA = {"loaderData":{"detail_page":{"seriesDetail":{"vid_list":["99"]}}}};</script>"""
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val repo = ContentRepository(http)
        repo.warmDetail("99")
        assertEquals(listOf("2"), repo.detail("99", fresh = true).episodes)
        assertEquals(2, count)
    }

    @Test fun rankStyleResetsAndSkipValuesPersist() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val library = Library(activity.get())
        try {
            val card = CatalogPosterCard(activity.get())
            val item = Series("1", "测试")
            card.show(item, RankPosition(3, ""))
            assertEquals(TvStyle.accent, card.badge.currentTextColor)
            assertEquals(Typeface.DEFAULT_BOLD, card.badge.typeface)
            card.show(item)
            assertEquals(TvStyle.muted, card.badge.currentTextColor)
            assertEquals(Typeface.DEFAULT, card.badge.typeface)
            library.skipIntroSeconds = 5
            library.skipOutroSeconds = 20
            library.flush()
            drain(requireNotNull(field(library, "writes").get(library)), "worker")
            val prefs = activity.get().getSharedPreferences("native-library-v1", 0)
            val restored = ViewingPreferences.decode(prefs.all)
            assertEquals(5, restored.skipIntroSeconds)
            assertEquals(20, restored.skipOutroSeconds)
            assertEquals(0, ViewingPreferences.decode(mapOf("skipIntroSeconds" to 7)).skipIntroSeconds)
        } finally {
            library.close()
            activity.pause().stop().destroy()
        }
    }

    @Test fun readyApkIsPolledWithoutReplacingEqualMetadataAndHigherVersionIsDownloaded() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val installed = BuildConfig.VERSION_CODE.toLong()
        val ready = AppUpdate(installed + 1, "1.1", 23, "kotlin-v1.1", "hongguotv-kotlin-1.1-android6.apk",
            1L, "a".repeat(64), "")
        var latest = ready
        val downloads = mutableListOf<AppUpdate>()
        val source = object : AppUpdateSource {
            override fun latest() = latest.copy()
            override fun download(update: AppUpdate, file: java.io.File, progress: (Int) -> Unit) {
                downloads += update
                throw java.io.IOException("fixture stops after download starts")
            }
            override fun cancel() {}
            override fun close() {}
        }
        val updater = AppUpdater(activity, source) { true }
        val preferences = activity.getSharedPreferences("app_updates", 0)
        try {
            field(updater, "available").set(updater, ready)
            field(updater, "ready").set(updater, true)
            updater.resume()
            var notifications = 0
            updater.onUpdateAvailableChanged = { notifications++ }
            fun poll() {
                preferences.edit().remove("last_attempt").commit()
                (field(updater, "poll").get(updater) as Runnable).run()
                drain(updater, "worker")
                ShadowLooper.idleMainLooper()
            }
            poll()
            assertEquals(true, field(updater, "ready").get(updater))
            assertEquals(0, notifications)
            assertTrue(downloads.isEmpty())
            latest = ready.copy(versionCode = installed + 2, versionName = "1.2")
            poll()
            drain(updater, "worker")
            assertEquals(listOf(latest), downloads)
            assertEquals("1.2", updater.availableUpdateName)
            assertEquals(1, notifications)
        } finally {
            updater.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test fun detailRefreshFollowsSynopsisInRemoteFocusOrder() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            drain(requireNotNull(field(activity, "library").get(activity)), "loader")
            drain(requireNotNull(field(activity, "cloudAccount").get(activity)), "worker")
            ShadowLooper.idleMainLooper()
            val offline = OkHttpClient.Builder().addInterceptor { throw java.io.IOException("fixture") }.build()
            field(activity, "repository").set(activity, ContentRepository(offline))
            field(activity, "detail").set(activity, Detail(Series("1", "测试"), listOf("101")))
            activity.javaClass.getDeclaredMethod("showDetail", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(activity, false)
            fun texts(view: View): List<TextView> = when (view) {
                is TextView -> listOf(view)
                is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
                else -> emptyList()
            }
            val buttons = texts(activity.findViewById(android.R.id.content))
            val favorite = buttons.single { it.text == "加入本机收藏" }
            val synopsis = buttons.single { it.text == "完整简介" }
            val refresh = buttons.single { it.text == "刷新选集" }
            assertEquals(synopsis.id, favorite.nextFocusRightId)
            assertEquals(favorite.id, synopsis.nextFocusLeftId)
            assertEquals(refresh.id, synopsis.nextFocusRightId)
            assertEquals(synopsis.id, refresh.nextFocusLeftId)
        } finally { controller.destroy() }
    }

    @Test fun evictedReadyApkRechecksAndDownloadsWithFreshIdentity() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val cached = AppUpdate(BuildConfig.VERSION_CODE + 1L, "1.1", 23, "kotlin-v1.1",
            "hongguotv-kotlin-1.1-android6.apk", 1L, "a".repeat(64), "")
        val fresh = cached.copy()
        var downloaded: AppUpdate? = null
        val source = object : AppUpdateSource {
            override fun latest() = fresh
            override fun download(update: AppUpdate, file: java.io.File, progress: (Int) -> Unit) {
                downloaded = update
                throw java.io.IOException("fixture")
            }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val updater = AppUpdater(activity, source) { true }
        val prefs = activity.getSharedPreferences("app_updates", 0)
        try {
            prefs.edit().clear().putString("downloaded_update", AppUpdater.cachedUpdate(cached)).commit()
            field(updater, "available").set(updater, cached)
            field(updater, "ready").set(updater, true)
            updater.resume()
            (field(updater, "apk").get(updater) as java.io.File).delete()
            updater.javaClass.getDeclaredMethod("install", Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(updater, false, false)
            drain(updater, "worker")
            ShadowLooper.idleMainLooper()
            assertFalse(updater.isReadyToInstall)
            assertNull(updater.availableUpdate)
            assertFalse(prefs.contains("downloaded_update"))
            (field(updater, "poll").get(updater) as Runnable).run()
            drain(updater, "worker")
            ShadowLooper.idleMainLooper()
            drain(updater, "worker")
            assertSame(fresh, downloaded)
        } finally {
            updater.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test fun localBookmarksResolveByIdAndOverridesInvalidateWithoutReparsing() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val store = LocalExtrasStore(controller.get())
            val series = Series("71", "本机书签")
            repeat(100) { store.addBookmark(EpisodeBookmark(series, it, "e$it", 12_345L, it.toLong())) }
            val saved = store.bookmarks()
            assertEquals(100, saved.size)
            assertEquals(0, saved.first().resolve(listOf("e99", "e1")))
            assertNull(saved.first().resolve(listOf("e1")))
            assertEquals(12_345L, saved.first().positionMs)
            store.clearBookmarks()
            assertTrue(store.bookmarks().isEmpty())
            repeat(200) { store.saveSeriesOverride("s$it", SeriesPlaybackOverride(speed = 1.5f)) }
            val first = requireNotNull(store.seriesOverride("s55"))
            repeat(100) { assertSame(first, store.seriesOverride("s55")) }
            val other = LocalExtrasStore(controller.get())
            other.saveSeriesOverride("s55", first.copy(speed = 1.25f))
            assertEquals(1.25f, requireNotNull(store.seriesOverride("s55")?.speed), 0f)
            store.saveSeriesOverride("s55", null)
            assertNull(store.seriesOverride("s55"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun guestBookmarkStartsReorderedEpisodeAndKeepsSeriesSpeed() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            val library = field(activity, "library").get(activity) as Library
            drain(library, "loader")
            drain(requireNotNull(field(activity, "cloudAccount").get(activity)), "worker")
            ShadowLooper.idleMainLooper()
            field(activity, "foreground").set(activity, true)
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val body = if (chain.request().url.encodedPath == "/detail")
                    """<script>_ROUTER_DATA={"loaderData":{"detail_page":{"seriesDetail":{"series_id":"71","series_name":"书签","vid_list":["101","102","103"]}}}};</script>"""
                else """{"Code":110001}"""
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                    .message("fixture").body(body.toResponseBody()).build()
            }.build()
            field(activity, "repository").set(activity, ContentRepository(http, playbackSession = testPlaybackDeviceSession()))
            val bookmark = EpisodeBookmark(Series("71", "书签"), 0, "103", 12_345L, 1)
            val extras = field(activity, "extras").get(activity) as LocalExtrasStore
            extras.saveSeriesOverride("71", SeriesPlaybackOverride(speed = 1.5f))
            activity.javaClass.declaredMethods.single { it.name == "loadDetail" }
                .apply { isAccessible = true }.invoke(activity, bookmark.series, true, true, null, false, false, false, bookmark)
            (field(activity, "workJob").get(activity) as java.util.concurrent.Future<*>).get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            assertEquals("player", field(activity, "screen").get(activity))
            assertEquals(2, field(activity, "episodeIndex").get(activity))
            assertEquals(12_345L, field(activity, "startPosition").get(activity))
            val controls = field(activity, "controls").get(activity) as android.widget.LinearLayout
            val speed = TextView(activity).apply { tag = "speed" }
            controls.addView(speed)
            activity.javaClass.getDeclaredMethod("phoneControl", org.json.JSONObject::class.java)
                .apply { isAccessible = true }.invoke(activity, org.json.JSONObject().put("action", "speed").put("value", 1.25))
            assertEquals(1.25f, library.playbackSpeed, 0f)
            assertEquals("倍速 ${PlaybackSpeed.label(1.5f)}", speed.text.toString())
        } finally {
            controller.destroy()
        }
    }


    @Test fun corruptWarmEntryGetsOneRefetchAndInvalidBodyNeverPersists() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val loader = ArtworkLoader(controller.get())
        val disk = field(loader, "disk").get(loader) as ArtworkCache
        val url = "https://example.invalid/corrupt-cover"
        var attempts = 0
        try {
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                attempts++
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                    .message("fixture").body(byteArrayOf(1, 2).toResponseBody()).build()
            }.build()
            field(loader, "http").set(loader, client)
            disk.put(url, byteArrayOf(1))
            loader.warm(url)
            assertEquals(1, attempts)
            assertNull(disk.get(url))
        } finally {
            loader.close()
            controller.pause().stop().destroy()
        }
    }

}
