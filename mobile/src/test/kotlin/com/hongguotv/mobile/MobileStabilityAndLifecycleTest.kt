package com.hongguotv.mobile

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.util.Base64
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.recyclerview.widget.RecyclerView
import com.hongguotv.core.AccountCredentials
import com.hongguotv.core.AppUpdate
import com.hongguotv.core.AppUpdateSource
import com.hongguotv.core.CloudProfile
import com.hongguotv.core.CloudReservation
import com.hongguotv.core.ContentRepository
import com.hongguotv.core.RelatedWork
import com.hongguotv.core.Rendition
import com.hongguotv.core.Series
import com.hongguotv.core.StreamLadder
import com.hongguotv.core.VideoFrameMode
import com.hongguotv.core.VideoThumbs
import com.hongguotv.core.normalizeReservationKey
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w390dp-h844dp-port-mdpi")
class MobileStabilityAndLifecycleTest {
    private class DispatchQueue : ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        LinkedBlockingQueue<Runnable>(),
    ) {
        val tasks = mutableListOf<Runnable>()
        override fun execute(command: Runnable) {
            tasks += command
        }
    }

    private fun Any.field(name: String) =
        this.javaClass.getDeclaredField(name).apply { isAccessible = true }

    private fun MobilePlayerActivity.call(name: String, vararg args: Any?) {
        val method = this.javaClass.declaredMethods.single { it.name == name && it.parameterTypes.size == args.size }
        method.isAccessible = true
        method.invoke(this, *args)
    }

    private fun drainMain() = shadowOf(Looper.getMainLooper()).idle()

    private fun png1x1Bytes(): ByteArray = Base64.decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==",
        Base64.DEFAULT,
    )

    private fun box(type: String, body: ByteArray = byteArrayOf()) =
        java.nio.ByteBuffer.allocate(body.size + 8).putInt(body.size + 8)
            .put(type.toByteArray()).put(body).array()

    private fun sample(fourcc: String, width: Int, height: Int) = box(
        fourcc,
        java.nio.ByteBuffer.allocate(78)
            .apply { position(24) }
            .putShort(width.toShort())
            .putShort(height.toShort())
            .array(),
    )

    private fun videoTrack(vararg entries: ByteArray): ByteArray {
        val count = java.nio.ByteBuffer.allocate(8).putInt(0).putInt(entries.size).array()
        val stsd = box("stsd", count + entries.reduce { a, b -> a + b })
        val minf = box("minf", box("vmhd") + box("stbl", stsd))
        return box("trak", box("mdia", minf))
    }

    private fun avcHeader() = box("ftyp") + box("moov", videoTrack(sample("avc1", 720, 1280)))

    private fun reservationItemJson(id: String, online: Boolean, itemId: String = "item_$id"): JSONObject =
        JSONObject()
            .put("series_id", id)
            .put("item_id", itemId)
            .put("item_type", 3)
            .put("series_title", "剧集$id")
            .put("is_online", online)

    @After
    fun cleanUpPrefs() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences(MobilePrefsStore.THEME_PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
        app.getSharedPreferences("hongguo_mobile_prefs_v1", Context.MODE_PRIVATE).edit().clear().apply()
        app.getSharedPreferences("mobile_updates", Context.MODE_PRIVATE).edit().clear().apply()
        MobileStyle.isDark = false
    }

    @Test
    fun accountManagerPreservesLoadedReservationPagesAcrossReserveAndUnreserve() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = MobilePrefsStore(context)
        val pendingIds = (20001..20035).map { it.toString() }.toMutableList()
        var onlineReadbackFails = false

        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            val isOnline = req.url.queryParameter("is_online") == "true"
            if (path == "/reading/user/subscribe/list/v0/" && isOnline && onlineReadbackFails) {
                return@addInterceptor Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(500)
                    .message("Server Error")
                    .body("".toResponseBody())
                    .build()
            }
            val body = when (path) {
                "/reading/bookapi/search/uncover_subscribe/v1/" ->
                    JSONObject().put("code", 0).put("data", JSONObject()).toString()
                "/reading/user/subscribe/list/v0/" -> {
                    val items = JSONArray()
                    val hasMore: Boolean
                    if (isOnline) {
                        hasMore = false
                    } else {
                        pendingIds.take(30).forEach { id ->
                            items.put(reservationItemJson(id, online = false, itemId = id))
                        }
                        hasMore = pendingIds.size > 30
                    }
                    JSONObject().put("code", 0)
                        .put("data", JSONObject().put("subscribe_items", items).put("has_more", hasMore))
                        .toString()
                }
                else -> JSONObject().put("code", 0).put("data", JSONObject()).toString()
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody())
                .build()
        }.build()

        val manager = MobileAccountManager(context, http, prefs)
        val jobs = DispatchQueue()
        manager.field("worker").set(manager, jobs)
        manager.reserveReadbackDelayMs = 0L
        manager.unreserveReadbackDelayMs = 0L
        try {
            manager.field("credentials").set(manager, AccountCredentials("sid=page", "100", "200"))
            manager.field("profile").set(manager, CloudProfile("u200", "分页用户"))
            val initialRows = pendingIds.map { id ->
                CloudReservation(Series(id, "剧集$id", badge = "待上线"), online = false, publishAt = 0L, itemId = id)
            }
            manager.field("pending").set(
                manager,
                MobileAccountManager.ReservationStream(initialRows, offset = 35, more = true),
            )
            manager.field("reservationState").set(
                manager,
                MobileReservationState(rows = initialRows, loaded = true, hasMore = true),
            )

            // 1. 新预约 99999 进入第 0 页顶部，旧第 30 条与已翻出的第 31~35 条均须保留（总数 36）
            pendingIds.add(0, "99999")
            var reserveRes: Result<String>? = null
            val work = RelatedWork(Series("99999", "新季预约剧"), "第2季", upcoming = true)
            manager.reserveWork(work) { reserveRes = it }
            jobs.tasks.removeAt(0).run()
            drainMain()

            assertTrue(reserveRes?.isSuccess == true)
            val afterReserveIds = manager.reservationState.rows.map { it.series.id }
            assertEquals(36, afterReserveIds.size)
            assertEquals("99999", afterReserveIds.first())
            assertTrue("20030" in afterReserveIds)
            assertTrue("20035" in afterReserveIds)
            val pendingAfterReserve = manager.field("pending").get(manager) as MobileAccountManager.ReservationStream
            assertEquals(36, pendingAfterReserve.offset)
            assertTrue(pendingAfterReserve.more)

            // 2. 取消第 2 页的 20033，第 0 页刷新不得把第 31~35 条裁回 30 条，且保护期生效
            pendingIds.remove("20033")
            var unreserveRes: Result<String>? = null
            manager.unreserveSeries(Series("reservation:20033", "剧集20033")) { unreserveRes = it }
            jobs.tasks.removeAt(0).run()
            drainMain()

            assertTrue(unreserveRes?.isSuccess == true)
            val afterUnreserveIds = manager.reservationState.rows.map { it.series.id }
            assertEquals(35, afterUnreserveIds.size)
            assertFalse("20033" in afterUnreserveIds)
            assertTrue("20031" in afterUnreserveIds)
            assertTrue("20035" in afterUnreserveIds)
            assertTrue("20033" in manager.reservationGuard.activeKeys())
            assertEquals("20033", normalizeReservationKey("  reservation:20033  "))

            // 3. 当已上线分组回读失败（online == null）时，严守 online != null && pending != null 语义：不误清保护期且保留非目标记录
            onlineReadbackFails = true
            pendingIds.remove("20002")
            var partialRes: Result<String>? = null
            manager.unreserveSeries(Series("20002", "剧集20002")) { partialRes = it }
            jobs.tasks.removeAt(0).run()
            drainMain()

            assertTrue(partialRes?.isSuccess == true)
            assertTrue(partialRes?.getOrNull().orEmpty().contains("云端同步中"))
            assertTrue("20002" in manager.reservationGuard.activeKeys())
            assertFalse("20002" in manager.reservationState.rows.map { it.series.id })
            assertEquals(34, manager.reservationState.rows.size)
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun prefsStoreCapsSeriesOverridesAt200LruCachesInMemoryAndGuardsConcurrentReservations() {
        val context = RuntimeEnvironment.getApplication()
        val store = MobilePrefsStore(context)

        // 1. 写入 225 条单剧覆写 -> 严格截断至 200 条 LRU，淘汰最早的 s1..s25
        for (i in 1..225) {
            store.saveSeriesOverride("s$i", MobileSeriesOverride(skipIntroSeconds = 5, speed = 1.25f))
        }
        assertEquals(MobilePrefsStore.MAX_SERIES_OVERRIDES, store.seriesOverrideCount())
        assertNull(store.seriesOverride("s1"))
        assertNull(store.seriesOverride("s25"))
        assertNotNull(store.seriesOverride("s26"))
        assertNotNull(store.seriesOverride("s225"))

        // 2. 访问 s26 将其提升为 MRU，再写入 s226 应淘汰真正的 LRU（s27），并保持内存缓存命中一致性
        val cachedPairBefore = store.field("overridesCache").get(store) as Pair<*, *>
        assertEquals(1.25f, store.seriesOverride("s26")?.speed)
        assertSame(cachedPairBefore, store.field("overridesCache").get(store))
        store.saveSeriesOverride("s226", MobileSeriesOverride(frameMode = VideoFrameMode.ZOOM))
        assertEquals(200, store.seriesOverrideCount())
        assertNotNull(store.seriesOverride("s26"))
        assertNull(store.seriesOverride("s27"))
        assertEquals(VideoFrameMode.ZOOM, store.seriesOverride("s226")?.frameMode)

        // 3. 新建 Store 实例从磁盘重建仍与内存一致（含 LRU 顺序与 200 上限）
        val reloaded = MobilePrefsStore(context)
        assertEquals(200, reloaded.seriesOverrideCount())
        assertNotNull(reloaded.seriesOverride("s26"))
        assertNull(reloaded.seriesOverride("s27"))
        assertEquals(VideoFrameMode.ZOOM, reloaded.seriesOverride("s226")?.frameMode)

        // 4. 书签内存缓存命中同一不可变快照，写删立即刷新，外部清空自动失效
        val series = Series("bm-1", "书签测试剧")
        store.addBookmark(MobileBookmark(series, 0, "ep1", 12_000L, 100L))
        val snap1 = store.bookmarks()
        val snap2 = store.bookmarks()
        assertSame(snap1, snap2)
        assertEquals(1, snap1.size)
        store.removeBookmark(snap1.first())
        assertTrue(store.bookmarks().isEmpty())

        // 5. 多线程并发读写预约 StringSet 辅助方法，不得抛出并发异常或丢锁
        val pool = Executors.newFixedThreadPool(6)
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(6)
        val failure = AtomicReference<Throwable?>(null)
        try {
            repeat(6) { workerIdx ->
                pool.execute {
                    try {
                        startGate.await(5, TimeUnit.SECONDS)
                        for (step in 0 until 40) {
                            val id = "r_${workerIdx}_$step"
                            store.updateReservations("u_conc", setOf(id), emptySet())
                            store.detectNewlyOnlineReservations(setOf(id), "u_conc")
                            if (step % 2 == 0) {
                                store.markOnlineReservationsSeen(setOf(id), "u_conc")
                            } else {
                                store.forgetReservation("u_conc", id)
                            }
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        doneGate.countDown()
                    }
                }
            }
            startGate.countDown()
            assertTrue(doneGate.await(15, TimeUnit.SECONDS))
            assertNull(failure.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun appUpdaterDoesNotStampLastCheckOnOfflineFailureAndCleansUpStaleOrCorruptApks() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val jobs = DispatchQueue()
        val latestCalls = AtomicInteger(0)
        var failLatest = true
        val currentUpdate = AppUpdate(
            BuildConfig.VERSION_CODE.toLong(),
            BuildConfig.VERSION_NAME,
            23,
            "mobile-v${BuildConfig.VERSION_NAME}",
            "current.apk",
            16,
            "a".repeat(64),
            "",
        )
        val newerUpdate = AppUpdate(
            BuildConfig.VERSION_CODE.toLong() + 5,
            "9.9.9",
            23,
            "mobile-v9.9.9",
            "hongguotv-mobile-9.9.9-android6.apk",
            16,
            "b".repeat(64),
            "修复更新测试",
        )
        var returnedUpdate = currentUpdate

        val source = object : AppUpdateSource {
            override fun latest(): AppUpdate {
                latestCalls.incrementAndGet()
                if (failLatest) throw IOException("network unreachable")
                return returnedUpdate
            }

            override fun download(update: AppUpdate, file: File, progress: (Int) -> Unit) {
                file.parentFile?.mkdirs()
                file.writeBytes("corrupt-apk-payload".toByteArray())
                progress(100)
            }

            override fun cancel() = Unit
            override fun close() = Unit
        }

        val updater = MobileAppUpdater(activity, source)
        updater.field("worker").set(updater, jobs)
        val prefs = activity.getSharedPreferences("mobile_updates", Activity.MODE_PRIVATE)
        val updatesDir = File(activity.cacheDir, "updates").apply { mkdirs() }
        val staleApk = File(updatesDir, "stale-old.apk").apply { writeText("stale") }
        val currentApk = File(updatesDir, "mobile-update.apk").apply { writeText("old-download") }
        try {
            updater.start()

            // 1. 离线启动检查失败时不得写入 last_check，后续自动检查可以立即重试
            updater.check(manual = false)
            assertEquals(1, jobs.tasks.size)
            jobs.tasks.removeAt(0).run()
            drainMain()
            assertEquals(1, latestCalls.get())
            assertEquals(0L, prefs.getLong("last_check", 0L))

            // 2. 网络恢复后自动检查立即生效，无新版时写入 last_check 并清理遗留旧 APK
            failLatest = false
            updater.check(manual = false)
            assertEquals(1, jobs.tasks.size)
            jobs.tasks.removeAt(0).run()
            drainMain()
            assertEquals(2, latestCalls.get())
            assertTrue(prefs.getLong("last_check", 0L) > 0L)
            assertFalse(staleApk.exists())
            assertFalse(currentApk.exists())

            // 3. 下载损坏包校验失败后必须删除 mobile-update.apk
            returnedUpdate = newerUpdate
            updater.check(manual = true)
            jobs.tasks.removeAt(0).run()
            drainMain()
            assertSame(newerUpdate, updater.availableUpdate)

            updater.downloadAndInstall(newerUpdate)
            jobs.tasks.removeAt(0).run()
            drainMain()
            assertTrue(updater.statusText.contains("校验失败"))
            assertFalse(File(updatesDir, "mobile-update.apk").exists())
        } finally {
            updater.destroy()
            updatesDir.deleteRecursively()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun seekPreviewRejectsNonHttpsRetriesAfterFailureAndEvictsOnTrimMemory() {
        val requests = AtomicInteger(0)
        var failNext = true
        val pngBytes = png1x1Bytes()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            requests.incrementAndGet()
            val req = chain.request()
            val builder = Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
            if (failNext) {
                builder.code(500).message("Err").body("".toResponseBody()).build()
            } else {
                builder.code(200).message("OK").body(pngBytes.toResponseBody()).build()
            }
        }.build()

        val preview = MobileSeekPreview(http)
        val jobs = DispatchQueue()
        preview.field("worker").set(preview, jobs)
        try {
            // 1. 拒绝 http:// 与非 HTTPS 方案，不发起网络请求且不锁定 lastIndex
            val badFrames = mutableListOf<Bitmap?>()
            val httpThumbs = VideoThumbs(listOf("http://cdn.example.org/sprite.png"), 10, 1, 1, 160, 90, 5.0)
            preview.loadFrame(httpThumbs, 0L) { badFrames += it }
            val fileThumbs = VideoThumbs(listOf("file:///etc/passwd"), 10, 1, 1, 160, 90, 5.0)
            preview.loadFrame(fileThumbs, 0L) { badFrames += it }
            assertEquals(listOf(null, null), badFrames)
            assertEquals(0, jobs.tasks.size)
            assertEquals(0, requests.get())

            // 2. HTTPS 首次拉取失败后释放 lastIndex，同位置再次请求可成功重试
            val httpsThumbs = VideoThumbs(listOf("https://cdn.example.org/sprite.png"), 10, 1, 1, 160, 90, 5.0)
            val frames = mutableListOf<Bitmap?>()
            preview.loadFrame(httpsThumbs, 5_000L) { frames += it }
            assertEquals(1, jobs.tasks.size)
            jobs.tasks.removeAt(0).run()
            drainMain()
            assertEquals(1, requests.get())
            assertEquals(1, frames.size)
            assertNull(frames[0])
            assertEquals(0, preview.cachedSheetCount())

            failNext = false
            preview.loadFrame(httpsThumbs, 5_000L) { frames += it }
            assertEquals(1, jobs.tasks.size)
            jobs.tasks.removeAt(0).run()
            drainMain()
            assertEquals(2, requests.get())
            assertEquals(2, frames.size)
            assertNotNull(frames[1])
            assertEquals(1, preview.cachedSheetCount())

            // 3. 响应内存回收压力后清空缓存并允许同位置重新拉取
            preview.trimMemory()
            assertEquals(0, preview.cachedSheetCount())
            preview.loadFrame(httpsThumbs, 5_000L) { frames += it }
            assertEquals(1, jobs.tasks.size)
            jobs.tasks.removeAt(0).run()
            drainMain()
            assertEquals(3, requests.get())
            assertEquals(1, preview.cachedSheetCount())
        } finally {
            preview.destroy()
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun danmakuViewTrimsWindowOnForwardSeekAndReplaysCleanlyOnBackwardSeek() {
        val context = RuntimeEnvironment.getApplication()
        val view = MobileDanmakuView(context)
        view.layout(0, 0, 1080, 720)
        view.setItems(
            listOf(
                MobileDanmakuView.Item("d1", "开场弹幕", 5_000L),
                MobileDanmakuView.Item("d2", "前段热评", 10_000L),
                MobileDanmakuView.Item("d3", "中段剧情", 150_000L),
                MobileDanmakuView.Item("d4", "高能反转", 200_000L),
            ),
        )

        val activeField = view.field("active")
        val itemsField = view.field("items")

        view.updateTime(10_000L)
        assertEquals(1, (activeField.get(view) as List<*>).size)

        // 快进至 200s：清空旧在屏弹幕并投放 200s 弹幕，追加新批次时自动裁剪 80s 之前的陈旧窗口
        view.updateTime(200_000L)
        val afterForward = activeField.get(view) as List<Any>
        assertEquals(1, afterForward.size)
        assertEquals("高能反转", afterForward.single().field("text").get(afterForward.single()))

        view.appendItems(listOf(MobileDanmakuView.Item("d5", "尾声高潮", 205_000L)))
        val remainingIds = (itemsField.get(view) as List<MobileDanmakuView.Item>).map { it.id }
        assertFalse("d1" in remainingIds)
        assertFalse("d2" in remainingIds)
        assertTrue("d3" in remainingIds)
        assertTrue("d4" in remainingIds)
        assertTrue("d5" in remainingIds)

        // 回拖至 150s：清空 active 与 recentTexts，允许 150s 弹幕再次正常上屏
        view.updateTime(150_000L)
        val afterBackward = activeField.get(view) as List<Any>
        assertEquals(1, afterBackward.size)
        assertEquals("中段剧情", afterBackward.single().field("text").get(afterBackward.single()))

        // 超过 600 条上限时保留最新的 600 条
        val burst = (1..700).map { i -> MobileDanmakuView.Item("b$i", "密集$i", 160_000L + i * 10L) }
        view.appendItems(burst)
        assertEquals(600, (itemsField.get(view) as List<*>).size)
    }

    @Test
    fun playerActivityDismissesDialogsOnReplacementPipDestroyAndRecyclesPoster() {
        val intent = Intent()
            .putExtra("series_json", Series("910", "生命周期测试剧").toJson().toString())
            .putExtra("first_episode_id", "ep-910-1")
        val controller = Robolectric.buildActivity(MobilePlayerActivity::class.java, intent)
        val activity = controller.get()
        activity.field("playbackExecutor").set(activity, DispatchQueue())
        activity.field("auxExecutor").set(activity, DispatchQueue())
        controller.create().start().resume()
        try {
            // 1. 连续弹出新弹窗会先关闭上一个弹窗，避免叠窗泄露
            activity.call("showSpeedPickerDialog")
            val firstDialog = activity.activeDialog
            assertNotNull(firstDialog)
            assertTrue(firstDialog!!.isShowing)

            activity.call("showFrameModeDialog")
            val secondDialog = activity.activeDialog
            assertNotNull(secondDialog)
            assertFalse(firstDialog.isShowing)
            assertTrue(secondDialog!!.isShowing)

            // 2. 进入画中画（API 26+ 回调）必须立即关闭活跃弹窗
            activity.onPictureInPictureModeChanged(true, Configuration())
            assertFalse(secondDialog.isShowing)
            assertNull(activity.activeDialog)

            // 3. 退出画中画后重新弹窗，并在 onDestroy 时彻底关闭且解绑 ViewPager2 适配器
            activity.onPictureInPictureModeChanged(false, Configuration())
            activity.call("showSpeedPickerDialog")
            val thirdDialog = activity.activeDialog
            assertNotNull(thirdDialog)
            assertTrue(thirdDialog!!.isShowing)

            // 4. EpisodePagerAdapter.onViewRecycled 清理 posterBg 位图与请求标记
            @Suppress("UNCHECKED_CAST")
            val adapter = activity.episodePager.adapter as RecyclerView.Adapter<RecyclerView.ViewHolder>
            val holder = adapter.createViewHolder(activity.episodePager, 0)
            val posterBg = holder.field("posterBg").get(holder) as ImageView
            posterBg.setImageDrawable(ColorDrawable(0xFF112233.toInt()))
            posterBg.tag = "pending-tag"
            adapter.onViewRecycled(holder)
            assertNull(posterBg.drawable)
            assertNull(posterBg.tag)

            // 5. onTrimMemory 释放 seekPreview 缓存的 RGB_565 雪碧图
            val seekPreview = activity.field("seekPreview").get(activity) as MobileSeekPreview
            @Suppress("UNCHECKED_CAST")
            val cache = seekPreview.field("cache").get(seekPreview) as MutableMap<String, Bitmap>
            cache["https://cdn.example.org/sheet.png"] = Bitmap.createBitmap(2, 2, Bitmap.Config.RGB_565)
            assertEquals(1, seekPreview.cachedSheetCount())
            activity.onTrimMemory(20)
            assertEquals(0, seekPreview.cachedSheetCount())

            controller.pause().stop().destroy()
            assertFalse(thirdDialog.isShowing)
            assertNull(activity.activeDialog)
            assertNull(activity.episodePager.adapter)
        } finally {
            if (!activity.isDestroyed) controller.pause().stop().destroy()
        }
    }

    @Test
    fun playerActivityHandlesNullDetailGracefullyAndFixesAsyncPrefsRaceAndAudioFocus() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = MobileRuntime.get(app)
        val prefs = runtime.prefs
        prefs.bookmarks().filter { it.series.id == "920" }.forEach { prefs.removeBookmark(it) }
        prefs.saveSeriesOverride(
            "920",
            MobileSeriesOverride(
                skipIntroSeconds = 10,
                skipOutroSeconds = 15,
                speed = 1.5f,
                frameMode = VideoFrameMode.ZOOM,
            ),
        )

        val intent = Intent()
            .putExtra("series_json", Series("920", "目录加载前交互剧").toJson().toString())
            .putExtra("first_episode_id", "ep-920-1")
        val controller = Robolectric.buildActivity(MobilePlayerActivity::class.java, intent)
        val activity = controller.get()
        val playQueue = DispatchQueue()
        val auxQueue = DispatchQueue()
        activity.field("playbackExecutor").set(activity, playQueue)
        activity.field("auxExecutor").set(activity, auxQueue)
        controller.create().start().resume()
        try {
            // 1. onCreate 异步偏好竞态：先暂停并标记已交互选集，再运行 auxExecutor
            //    必须应用单剧覆写，且暂停态不得偷偷触发 loadDetailAndPlay()
            activity.field("pendingSelection").setBoolean(activity, true)
            controller.pause()
            assertEquals(1, auxQueue.tasks.size)
            auxQueue.tasks.removeAt(0).run()
            drainMain()

            assertEquals(1.5f, activity.field("activeSpeed").getFloat(activity), 0.001f)
            assertEquals(10, activity.field("introSeconds").getInt(activity))
            assertEquals(15, activity.field("outroSeconds").getInt(activity))
            assertEquals(VideoFrameMode.ZOOM, activity.field("activeFrameMode").get(activity))
            assertTrue(playQueue.tasks.isEmpty())

            // 恢复前台后，延迟的 loadDetailAndPlay() 自动补发
            controller.resume()
            assertEquals(1, playQueue.tasks.size)

            // 2. detail == null 时：选集给友好提示，评论与书签回退到 requestedEpisodeId
            activity.call("openSelection", 0, 0L, null)
            assertNull(activity.field("detail").get(activity))
            assertEquals("ep-920-1", activity.field("requestedEpisodeId").get(activity))

            activity.call("showEpisodesDialog")
            assertEquals("正在加载剧集目录…", ShadowToast.getTextOfLatestToast())
            assertNull(activity.activeDialog)

            activity.call("showCommentsDialog")
            assertNotNull(activity.activeDialog)
            assertTrue(activity.activeDialog!!.isShowing)

            activity.call("showQualityAndEffectsDialog")
            val menuDialog = activity.activeDialog!!
            val listView = menuDialog.listView
            var bookmarkIdx = -1
            for (i in 0 until listView.adapter.count) {
                val itemView = listView.adapter.getView(i, null, listView) as TextView
                if (itemView.text.toString().contains("添加当前时刻场景书签")) {
                    bookmarkIdx = i
                    break
                }
            }
            assertTrue(bookmarkIdx >= 0)
            val bookmarkRow = listView.adapter.getView(bookmarkIdx, null, listView)
            listView.performItemClick(bookmarkRow, bookmarkIdx, bookmarkIdx.toLong())
            drainMain()
            val savedBookmarks = prefs.bookmarks().filter { it.series.id == "920" }
            assertEquals(1, savedBookmarks.size)
            assertEquals("ep-920-1", savedBookmarks.first().episodeId)

            // 3. 长按倍速保留 maxOf(2.0f, activeSpeed)：3.0x 下不会倒退为 2.0x
            val appliedSpeeds = mutableListOf<Float>()
            val fakePlayer = Proxy.newProxyInstance(
                ExoPlayer::class.java.classLoader,
                arrayOf(ExoPlayer::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "getDuration" -> 60_000L
                    "getCurrentPosition" -> 10_000L
                    "isPlaying" -> true
                    "getPlaybackState" -> Player.STATE_READY
                    "getPlayWhenReady" -> true
                    "setPlaybackParameters" -> {
                        appliedSpeeds += (args?.get(0) as PlaybackParameters).speed
                        null
                    }
                    else -> null
                }
            } as ExoPlayer
            activity.field("player").set(activity, fakePlayer)
            activity.field("firstFrame").setBoolean(activity, true)
            activity.field("activeSpeed").setFloat(activity, 3.0f)

            val rootFrame = activity.field("rootFrame").get(activity) as View
            rootFrame.layout(0, 0, 1080, 1920)
            val detector = rootFrame.field("stageDetector").get(rootFrame) as android.view.GestureDetector
            val listenerField = android.view.GestureDetector::class.java.getDeclaredField("mListener").apply {
                isAccessible = true
            }
            val gestureListener = listenerField.get(detector) as android.view.GestureDetector.OnGestureListener
            val downEv = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 500f, 500f, 0)
            gestureListener.onLongPress(downEv)
            downEv.recycle()
            assertEquals(3.0f, appliedSpeeds.last(), 0.001f)
            activity.field("longPressSpeedActive").setBoolean(activity, false)
            activity.episodePager.isUserInputEnabled = true

            // 4. 横向拖动设置 userScrubbing = true，progressTicker 不会覆盖进度条与时间文本
            val seekBar = activity.field("seekBar").get(activity) as SeekBar
            val timeLabel = activity.field("timeLabel").get(activity) as TextView
            val down = MotionEvent.obtain(100L, 100L, MotionEvent.ACTION_DOWN, 200f, 900f, 0)
            val move = MotionEvent.obtain(100L, 120L, MotionEvent.ACTION_MOVE, 600f, 900f, 0)
            rootFrame.dispatchTouchEvent(down)
            rootFrame.dispatchTouchEvent(move)
            assertTrue(activity.field("userScrubbing").getBoolean(activity))
            val draggedProgress = seekBar.progress
            val draggedLabel = timeLabel.text.toString()
            assertEquals(32, draggedProgress)
            (activity.field("progressTicker").get(activity) as Runnable).run()
            assertEquals(draggedProgress, seekBar.progress)
            assertEquals(draggedLabel, timeLabel.text.toString())
            val up = MotionEvent.obtain(100L, 140L, MotionEvent.ACTION_UP, 600f, 900f, 0)
            rootFrame.dispatchTouchEvent(up)
            assertFalse(activity.field("userScrubbing").getBoolean(activity))
            down.recycle()
            move.recycle()
            up.recycle()

            // 5. 瞬态音频焦点丢失通过暂停/恢复处理，不得销毁 ExoPlayer
            val mainHandler = activity.field("main").get(activity) as android.os.Handler
            mainHandler.removeCallbacks(activity.field("progressTicker").get(activity) as Runnable)
            activity.field("player").set(activity, null)
            val mp4 = avcHeader()
            val okHttp = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(206).message("OK")
                    .header("Content-Range", "bytes 0-${mp4.lastIndex}/${mp4.size}")
                    .body(mp4.toResponseBody()).build()
            }.build()
            val row = Rendition(720, "h264", 720, 1280, "https://cdn.example.org/af.mp4", null)
            val realStream = MobileStreamOpener.open(
                ContentRepository(okHttp),
                okHttp,
                "ep-920-1",
                720,
                ladderOverride = StreamLadder(listOf(row)),
                supports = { true },
            )
            activity.field("activePlayScope").set(activity, null)
            activity.call("attachOpenedStream", realStream, "ep-920-1", activity.field("playGeneration").getLong(activity))
            val attachedPlayer = activity.field("player").get(activity) as ExoPlayer
            attachedPlayer.stop()
            val playerListener = activity.field("listener").get(activity) as Player.Listener

            playerListener.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
            drainMain()
            assertSame(attachedPlayer, activity.field("player").get(activity))
            assertTrue(activity.field("pausedByAudioFocus").getBoolean(activity))
            assertFalse(activity.field("wantsPlay").getBoolean(activity))

            playerListener.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
            drainMain()
            assertFalse(activity.field("pausedByAudioFocus").getBoolean(activity))
            assertTrue(activity.field("wantsPlay").getBoolean(activity))
            assertSame(attachedPlayer, activity.field("player").get(activity))

            playerListener.onPlaybackSuppressionReasonChanged(Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS)
            drainMain()
            assertTrue(activity.field("pausedByAudioFocus").getBoolean(activity))
            assertSame(attachedPlayer, activity.field("player").get(activity))

            playerListener.onPlaybackSuppressionReasonChanged(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
            drainMain()
            assertFalse(activity.field("pausedByAudioFocus").getBoolean(activity))
            assertSame(attachedPlayer, activity.field("player").get(activity))
        } finally {
            prefs.saveSeriesOverride("920", null)
            prefs.bookmarks().filter { it.series.id == "920" }.forEach { prefs.removeBookmark(it) }
            controller.pause().stop().destroy()
        }
    }
}
