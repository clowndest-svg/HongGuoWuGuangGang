package com.hongguotv.nativeapp

import android.app.Activity
import android.view.KeyEvent
import com.hongguotv.core.AppUpdate
import com.hongguotv.core.Series
import com.hongguotv.core.VideoFrameMode
import com.hongguotv.core.VideoThumbs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
class Stage1TvEnhancementsTest {
    @Test fun previewRejectsOverflowImpossibleGridsAndNonFiniteIntervals() {
        val thumbs = VideoThumbs(listOf("https://example.test/1"), 100, 10, 10, 240, 134, 1.0)
        assertNull(SeekPreviewMath.locate(thumbs.copy(cols = 65536, rows = 65536), 0))
        assertNull(SeekPreviewMath.locate(thumbs.copy(cols = Int.MAX_VALUE, rows = Int.MAX_VALUE), Long.MAX_VALUE))
        assertNull(SeekPreviewMath.locate(thumbs.copy(cols = 1024, rows = 1024), 0))
        assertNull(SeekPreviewMath.locate(thumbs.copy(cellWidth = Int.MAX_VALUE), 0))
        assertNull(SeekPreviewMath.locate(thumbs.copy(count = 101), 100000))
        assertNull(SeekPreviewMath.locate(thumbs.copy(interval = Double.NaN), 0))
        assertEquals(9, SeekPreviewMath.locate(thumbs, Long.MAX_VALUE)?.row)
    }

    @Test fun twoGbLimitsOnlyTheSpriteBudgetAndClearsDecodedSheets() {
        val safety = PlaybackSafetyPolicy(totalMemoryBytes = 2L * 1024 * 1024 * 1024)
        assertEquals(1080, safety.maxQuality(1080))
        assertEquals(1, safety.previewSheets)
        assertTrue(safety.previewPixels in 1_000_000L..1_500_000L)
        assertTrue(safety.previewBytes <= 6L * 1024 * 1024)
        assertEquals(1, PlaybackSafetyPolicy(lowRam = true).previewSheets)
        val strip = SeekPreviewStrip(okhttp3.OkHttpClient(), safety)
        val bitmap = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.RGB_565)
        try {
            @Suppress("UNCHECKED_CAST")
            val cache = strip.javaClass.getDeclaredField("cache").apply { isAccessible = true }
                .get(strip) as MutableMap<String, android.graphics.Bitmap>
            cache["sheet"] = bitmap
            strip.clear()
            assertTrue(cache.isEmpty())
            assertTrue(bitmap.isRecycled)
        } finally { strip.destroy() }
    }

    @Test fun localExtrasStorePersistsOverridesBookmarksAndReservationTransitions() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val store = LocalExtrasStore(activity, defaultSeekPreview = true)
            store.overscanPercent = 4
            store.casSharpenLevel = CasSharpenLevel.STANDARD
            store.audioEnhancerLevel = AudioEnhancerLevel.CLEAR
            store.seekPreviewEnabled = false
            store.saveSeriesOverride("101", SeriesPlaybackOverride(skipIntroSeconds = 10, skipOutroSeconds = 15, speed = 1.5f))

            val series = Series("101", "测试短剧")
            store.addBookmark(EpisodeBookmark(series, 2, "ep3", 45_000L, 100L))
            store.addBookmark(EpisodeBookmark(series, 2, "ep3", 47_000L, 200L)) // 5秒内自动去重

            store.trackPendingReservations(setOf("r1", "r2"))
            val newlyOnline = store.detectNewlyOnlineReservations(setOf("r2", "r3"))
            assertEquals(setOf("r2"), newlyOnline)

            val reloaded = LocalExtrasStore(activity, defaultSeekPreview = true)
            assertEquals(4, reloaded.overscanPercent)
            assertEquals(CasSharpenLevel.STANDARD, reloaded.casSharpenLevel)
            assertEquals(AudioEnhancerLevel.CLEAR, reloaded.audioEnhancerLevel)
            assertFalse(reloaded.seekPreviewEnabled)
            assertEquals(SeriesPlaybackOverride(10, 15, 1.5f), reloaded.seriesOverride("101"))
            assertEquals(1, reloaded.bookmarks().size)
            assertEquals(47_000L, reloaded.bookmarks().single().positionMs)

            reloaded.markOnlineReservationsSeen(setOf("r2"))
            assertEquals(setOf("r2"), reloaded.detectNewlyOnlineReservations(setOf("r2")))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun seekPreviewMathAndCasEffectAndAudioEnhancerRespectBounds() {
        val thumbs = VideoThumbs(
            urls = listOf("https://example.com/1.jpg", "https://example.com/2.jpg"),
            count = 120,
            cols = 10,
            rows = 10,
            cellWidth = 240,
            cellHeight = 134,
            interval = 1.0,
        )
        val first = SeekPreviewMath.locate(thumbs, 0L)!!
        assertEquals("https://example.com/1.jpg", first.sheetUrl)
        assertEquals(0, first.col)
        assertEquals(0, first.row)

        val secondSheet = SeekPreviewMath.locate(thumbs, 115_000L)!!
        assertEquals("https://example.com/2.jpg", secondSheet.sheetUrl)
        assertEquals(5, secondSheet.col)
        assertEquals(1, secondSheet.row)

        assertTrue(CasSharpenEffect(0f).isNoOp(1080, 1920))
        assertFalse(CasSharpenEffect(0.35f).isNoOp(1080, 1920))

        val enhancer = PlaybackAudioEnhancer()
        enhancer.apply(0, AudioEnhancerLevel.CLEAR)
        enhancer.apply(-1, AudioEnhancerLevel.SOFT)
        enhancer.release()
    }

    @Test fun multiBrandRemoteKeysAndUpdaterMetadataExposeCleanly() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val activity = controller.get()
            val map = MainActivity::class.java.getDeclaredMethod("mapTvKeyCode", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
            assertEquals(KeyEvent.KEYCODE_MENU, map.invoke(activity, KeyEvent.KEYCODE_INFO))
            assertEquals(KeyEvent.KEYCODE_MENU, map.invoke(activity, KeyEvent.KEYCODE_SETTINGS))
            assertEquals(KeyEvent.KEYCODE_DPAD_CENTER, map.invoke(activity, KeyEvent.KEYCODE_NUMPAD_ENTER))
            assertEquals(KeyEvent.KEYCODE_BACK, map.invoke(activity, KeyEvent.KEYCODE_BUTTON_B))

            val updater = AppUpdater(activity) { false }
            try {
                assertNull(updater.availableUpdate)
                assertFalse(updater.isReadyToInstall)
                val fake = AppUpdate(999L, "9.9.9", 23, "kotlin-v9.9.9", "hongguotv-kotlin-9.9.9-android6.apk", 10L, "a".repeat(64), "")
                AppUpdater::class.java.getDeclaredField("available").apply { isAccessible = true }.set(updater, fake)
                AppUpdater::class.java.getDeclaredField("ready").apply { isAccessible = true }.set(updater, true)
                assertTrue(updater.isReadyToInstall)
                assertEquals(fake, updater.availableUpdate)
            } finally {
                updater.destroy()
            }
        } finally {
            controller.destroy()
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun perSeriesFrameModePersistsAndFrameModePlayerViewEnforcesLockedAspectRatio() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val store = LocalExtrasStore(activity, defaultSeekPreview = true)
            store.compatTextureRender = true
            store.saveSeriesOverride("202", SeriesPlaybackOverride(frameMode = VideoFrameMode.PORTRAIT_9_16))
            // 不覆盖其他已存在字段的按剧偏好
            store.saveSeriesOverride("203", SeriesPlaybackOverride(skipIntroSeconds = 10))
            assertEquals(VideoFrameMode.PORTRAIT_9_16, store.seriesOverride("202")?.frameMode)
            assertNull(store.seriesOverride("203")?.frameMode)
            assertTrue(store.compatTextureRender)

            val reloaded = LocalExtrasStore(activity, defaultSeekPreview = true)
            assertEquals(VideoFrameMode.PORTRAIT_9_16, reloaded.seriesOverride("202")?.frameMode)
            assertTrue(reloaded.compatTextureRender)
            // 仅清除 frameMode 后无其它字段时整体清除
            reloaded.saveSeriesOverride("202", reloaded.seriesOverride("202")!!.copy(frameMode = null))
            assertNull(reloaded.seriesOverride("202"))

            val pv = FrameModePlayerView(activity)
            pv.applyFrameMode(VideoFrameMode.PORTRAIT_9_16, rotationDegrees = 0)
            // 即使 Media3 传入 16:9 的被拉伸视频分辨率，仍锁定 9:16
            pv.simulateVideoAspectRatioChangedForTest(16f / 9f)
            assertEquals(9f / 16f, pv.currentAppliedAspectRatioForTest(), 0.001f)
            // 90° 旋转时取倒数保持屏幕视觉比例一致
            pv.applyFrameMode(VideoFrameMode.PORTRAIT_9_16, rotationDegrees = 90)
            assertEquals(16f / 9f, pv.currentAppliedAspectRatioForTest(), 0.001f)
            // 切回 FIT 时还原视频原比例
            pv.applyFrameMode(VideoFrameMode.FIT, rotationDegrees = 0)
            assertEquals(16f / 9f, pv.currentAppliedAspectRatioForTest(), 0.001f)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
