package com.hongguotv.nativeapp

import android.app.AlertDialog
import com.hongguotv.core.ContentRepository
import com.hongguotv.core.Series
import okhttp3.ResponseBody.Companion.toResponseBody
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import java.nio.file.Files
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class XiaomiTvEnhancementsTest {
    private fun get(target: Any, name: String) =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun set(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun texts(view: View): List<TextView> =
        if (view is ViewGroup) (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else if (view is TextView) listOf(view) else emptyList()

    @Test
    fun artworkCacheTracksDiskSizeAndClearsFilesSafely() {
        val dir = Files.createTempDirectory("artwork-cache-test").toFile()
        try {
            val cache = ArtworkCache(dir)
            assertEquals(0L, cache.sizeBytes())
            val sample = ByteArray(1024) { 7 }
            cache.put("https://example.test/a.jpg", sample)
            assertEquals(1024L, cache.sizeBytes())
            // Overwrite same key to ensure Windows-compatible replacement succeeds.
            cache.put("https://example.test/a.jpg", ByteArray(2048) { 9 })
            assertEquals(2048L, cache.sizeBytes())
            val freed = cache.clear()
            assertEquals(2048L, freed)
            assertEquals(0L, cache.sizeBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun menuKeyTogglesPlaybackControlPanelOnSecondPress() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            val library = get(activity, "library") as Library
            (get(library, "loader") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            val account = get(activity, "cloudAccount") as AccountController
            (get(account, "worker") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()

            set(activity, "screen", "player")
            set(activity, "foreground", true)
            set(activity, "playError", false)
            set(activity, "recoveryDisplayActive", false)
            set(activity, "hud", LinearLayout(activity))
            set(activity, "controls", LinearLayout(activity))
            set(activity, "playbackText", TextView(activity))
            set(activity, "progressBar", android.widget.ProgressBar(activity))
            set(activity, "playbackClock", android.widget.TextClock(activity))

            assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU)))
            assertEquals(true, get(activity, "panel"))

            assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU)))
            assertEquals(false, get(activity, "panel"))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun settingsExposeCacheCleanupDataTransferAndHardwareDiagnostics() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            val library = get(activity, "library") as Library
            (get(library, "loader") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            val account = get(activity, "cloudAccount") as AccountController
            (get(account, "worker") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()

            MainActivity::class.java
                .getDeclaredMethod("switchTab", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .invoke(activity, 6)
            val root = activity.findViewById<View>(android.R.id.content)

            root.findViewWithTag<View>("settings-category-2").requestFocus()
            assertTrue(texts(root).any { it.text.toString().startsWith("清理封面缓存") })

            val stale = texts(root).single { it.text.toString().startsWith("清理封面缓存") }
            assertTrue(stale.text.toString().contains("计算中"))
            (get(activity, "cacheSizeJob") as java.util.concurrent.Future<*>).get(5, TimeUnit.SECONDS)
            root.findViewWithTag<View>("settings-category-3").requestFocus()
            ShadowLooper.idleMainLooper()
            assertTrue(stale.text.toString().contains("计算中"))
            assertTrue(texts(root).any { it.text.toString().startsWith("本机数据备份与恢复") })

            root.findViewWithTag<View>("settings-category-4").requestFocus()
            val diag = texts(root).single { it.text.toString() == "本机硬件与解码诊断" }
            diag.performClick()
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            val message = dialog.findViewById<TextView>(android.R.id.message).text.toString()
            assertTrue(message.contains("设备型号"))
            assertTrue(message.contains("播放线路健康状态"))
            dialog.dismiss()
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun accountDialogUsesCleanTitleAndThemedPanelPalette() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            val account = get(activity, "cloudAccount") as AccountController
            (get(account, "worker") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()

            TvStyle.select(activity, TvStyle.themes.first())
            account.show()
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            val titleId = dialog.context.resources.getIdentifier("alertTitle", "id", "android")
            val title = dialog.findViewById<TextView>(titleId)?.text?.toString().orEmpty()
            assertEquals("红果账号", title)
            assertFalse(title.contains("测试功能"))
            assertEquals(TvStyle.text, dialog.getButton(AlertDialog.BUTTON_NEGATIVE).currentTextColor)
            dialog.dismiss()
        } finally {
            controller.destroy()
        }
    }

    @Test fun failedArtworkEvictionRemainsAccountedAndRetriesOnNextAccess() {
        val dir = Files.createTempDirectory("tv-art-delete").toFile()
        try {
            val old = java.io.File(dir, "a".repeat(64)).apply {
                writeBytes(byteArrayOf(1))
                setLastModified(System.currentTimeMillis() - 60_000)
            }
            var locked = true
            val entry = object : java.io.File(old.path) {
                override fun delete() = !locked && super.delete()
            }
            val cache = ArtworkCache(object : java.io.File(dir.path) {
                override fun listFiles(): Array<java.io.File> = arrayOf(entry)
            })
            repeat(100) { cache.put("cover$it", byteArrayOf(1)) }
            assertTrue(old.exists())
            assertEquals(100L, get(cache, "total"))
            assertTrue((get(cache, "entries") as Map<*, *>).containsKey(old))
            locked = false
            cache.put("next", byteArrayOf(2))
            assertFalse(old.exists())
            assertEquals(100L, get(cache, "total"))
            assertTrue(cache.get("next") != null)
        } finally { dir.deleteRecursively() }
    }

    @Test fun bookmarkBypassesWarmDirectoryAndResolvesFreshEpisodeId() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            (get(get(activity, "library")!!, "loader") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            (get(get(activity, "cloudAccount")!!, "worker") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            set(activity, "foreground", true)
            var reads = 0
            val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                val body = if (chain.request().url.encodedPath == "/detail") {
                    val ids = if (++reads == 1) """["101","102"]""" else """["102","101","103"]"""
                    """<script>_ROUTER_DATA={"loaderData":{"detail_page":{"seriesDetail":{"series_id":"71","series_name":"书签","vid_list":$ids}}}};</script>"""
                } else """{"Code":110001}"""
                okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200).message("fixture").body(body.toResponseBody()).build()
            }.build()
            val repo = ContentRepository(http, playbackSession = testPlaybackDeviceSession())
            repo.warmDetail("71")
            set(activity, "repository", repo)
            val bookmark = EpisodeBookmark(Series("71", "书签"), 0, "101", 12345L, 1)
            activity.javaClass.declaredMethods.single { it.name == "loadDetail" }.apply { isAccessible = true }
                .invoke(activity, bookmark.series, true, true, null, false, false, false, bookmark)
            (get(activity, "workJob") as java.util.concurrent.Future<*>).get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            assertEquals(2, reads)
            assertEquals(1, get(activity, "episodeIndex"))
            assertEquals(12345L, get(activity, "startPosition"))
        } finally { controller.destroy() }
    }

    @Test fun artworkIndexBoundsWritesAndRejectsInvalidDiskFiles() {
        val dir = Files.createTempDirectory("tv-art-index").toFile()
        try {
            val cache = ArtworkCache(dir)
            repeat(130) { cache.put("item$it", byteArrayOf(1)) }
            assertEquals(100L, cache.sizeBytes())
            assertTrue(cache.get("item0") == null)
            assertTrue(cache.get("item129") != null)
            cache.put("oversize", ByteArray(4 * 1024 * 1024 + 1))
            assertTrue(cache.get("oversize") == null)
            cache.clear()
            cache.put("bad", byteArrayOf(1))
            dir.listFiles()!!.single().writeBytes(byteArrayOf())
            assertTrue(cache.get("bad") == null)
            assertEquals(0L, cache.sizeBytes())
            val data = ByteArray(4 * 1024 * 1024)
            repeat(7) { cache.put("large$it", data) }
            assertEquals(24L * 1024 * 1024, cache.clear())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun compactBarUsesPaddedWidthAndScaledButtons() {
        for (width in listOf(640, 680, 720, 960)) {
            val usable = width - 2 * (width / 40) - 2 * (width / 20)
            assertEquals(width < 960, compactPlaybackBar(usable, 64, 16))
            assertEquals(width < 960, compactPlaybackBar(usable, 80, 20))
        }
        assertFalse(compactPlaybackBar(640, 64, 16))
        assertTrue(compactPlaybackBar(639, 64, 16))
    }

    @Test fun surfacePolicyPreservesLockedModesAcrossRotations() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        try {
            val view = FrameModePlayerView(controller.get())
            for (rotation in listOf(0, 90, 180, 270)) {
                assertTrue(textureRequired(rotation, true))
                assertEquals(rotation != 0, textureRequired(rotation, false))
                for (mode in com.hongguotv.core.VideoFrameMode.entries) {
                    view.applyFrameMode(mode, rotation)
                    val locked = mode.lockedAspectRatio
                    val expected = if (locked == null) 1.2f else if (rotation % 180 == 0) locked else 1f / locked
                    assertEquals(expected, view.resolveEffectiveAspectRatio(1.2f), 0.0001f)
                }
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun seekCompletionAndCancellationDismissIndependentPreview() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            val box = LinearLayout(activity)
            set(activity, "seekPreviewBox", box)
            for (cancel in listOf(false, true)) {
                box.visibility = View.VISIBLE
                set(activity, "pendingSeek", 12_000L)
                if (cancel) activity.javaClass.getDeclaredMethod("cancelPendingSeek")
                    .apply { isAccessible = true }.invoke(activity)
                else (get(activity, "seekRunnable") as Runnable).run()
                assertEquals(View.GONE, box.visibility)
                assertTrue(get(activity, "pendingSeek") == null)
            }
        } finally {
            controller.destroy()
        }
    }

}
