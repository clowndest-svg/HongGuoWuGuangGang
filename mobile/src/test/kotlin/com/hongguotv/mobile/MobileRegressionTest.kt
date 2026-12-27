package com.hongguotv.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.WindowCompat
import com.hongguotv.core.AccountCredentials
import com.hongguotv.core.CloudProfile
import com.hongguotv.core.CloudReservation
import com.hongguotv.core.Series
import com.hongguotv.core.VideoFrameMode
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.ProviderException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w390dp-h844dp-port-mdpi")
class MobileRegressionTest {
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

    private fun drainMain() = shadowOf(Looper.getMainLooper()).idle()

    private fun collectTextViews(root: View): List<TextView> {
        val out = mutableListOf<TextView>()
        fun walk(v: View) {
            if (v is TextView) out += v
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
        return out
    }

    private fun findSettingRow(root: View, title: String): LinearLayout {
        val label = collectTextViews(root).first { it.text.toString() == title }
        return label.parent as LinearLayout
    }

    private fun rowValueText(root: View, title: String): String {
        val row = findSettingRow(root, title)
        return (row.getChildAt(1) as TextView).text.toString()
    }

    @After
    fun resetSharedPrefsAndTheme() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences(MobilePrefsStore.THEME_PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
        app.getSharedPreferences("hongguo_mobile_prefs_v1", Context.MODE_PRIVATE).edit().clear().apply()
        MobileStyle.isDark = false
    }

    @Test
    fun profileTabViewRendersAllSevenSettingsIndependentlyAfterMutations() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val runtime = MobileRuntime.get(activity)
        val prefs = runtime.prefs
        prefs.preferredQuality = 1080
        prefs.defaultFrameMode = VideoFrameMode.FIT
        prefs.casLevel = MobileCasLevel.OFF
        prefs.audioLevel = MobileAudioLevel.OFF
        prefs.seekPreviewEnabled = true
        prefs.danmakuEnabled = true
        prefs.saveSkipDefaults(0, 0)

        val updater = MobileAppUpdater(activity)
        val profile = ProfileTabView(activity, runtime, updater)
        try {
            val root = profile.view()
            val expectedFit = "${VideoFrameMode.FIT.label}（${VideoFrameMode.FIT.shortLabel}） ›"
            assertEquals("1080P（高码率） ›", rowValueText(root, "默认最高清晰度"))
            assertEquals(expectedFit, rowValueText(root, "默认视频铺设类型"))
            assertEquals("关闭 ›", rowValueText(root, "CAS 画面自适应锐化"))
            assertEquals("关闭 ›", rowValueText(root, "人声清晰增益（Loudness）"))
            assertEquals("开启 ›", rowValueText(root, "进度条雪碧图预览"))
            assertEquals("开启 ›", rowValueText(root, "实时定时弹幕"))
            assertEquals("0s / 0s ›", rowValueText(root, "全局跳过片头 / 片尾"))

            // 1. 仅修改清晰度，其余 6 项不得漂移
            prefs.preferredQuality = 720
            profile.refreshUi()
            assertEquals("720P ›", rowValueText(root, "默认最高清晰度"))
            assertEquals(expectedFit, rowValueText(root, "默认视频铺设类型"))
            assertEquals("关闭 ›", rowValueText(root, "CAS 画面自适应锐化"))

            // 2. 仅修改视频铺设类型
            prefs.defaultFrameMode = VideoFrameMode.ZOOM
            profile.refreshUi()
            val expectedZoom = "${VideoFrameMode.ZOOM.label}（${VideoFrameMode.ZOOM.shortLabel}） ›"
            assertEquals(expectedZoom, rowValueText(root, "默认视频铺设类型"))
            assertEquals("关闭 ›", rowValueText(root, "CAS 画面自适应锐化"))
            assertEquals("关闭 ›", rowValueText(root, "人声清晰增益（Loudness）"))

            // 3. 仅修改 CAS
            prefs.casLevel = MobileCasLevel.STANDARD
            profile.refreshUi()
            assertEquals("标准 ›", rowValueText(root, "CAS 画面自适应锐化"))
            assertEquals(expectedZoom, rowValueText(root, "默认视频铺设类型"))
            assertEquals("关闭 ›", rowValueText(root, "人声清晰增益（Loudness）"))

            // 4. 仅修改人声增益
            prefs.audioLevel = MobileAudioLevel.CLEAR
            profile.refreshUi()
            assertEquals("人声清晰 (+8dB) ›", rowValueText(root, "人声清晰增益（Loudness）"))
            assertEquals("开启 ›", rowValueText(root, "进度条雪碧图预览"))

            // 5. 点击切换雪碧图预览行，实时弹幕必须保持开启
            findSettingRow(root, "进度条雪碧图预览").performClick()
            assertFalse(prefs.seekPreviewEnabled)
            assertEquals("关闭 ›", rowValueText(root, "进度条雪碧图预览"))
            assertEquals("开启 ›", rowValueText(root, "实时定时弹幕"))

            // 6. 点击切换实时定时弹幕行，跳过片头片尾不得受影响
            findSettingRow(root, "实时定时弹幕").performClick()
            assertFalse(prefs.danmakuEnabled)
            assertEquals("关闭 ›", rowValueText(root, "实时定时弹幕"))
            assertEquals("0s / 0s ›", rowValueText(root, "全局跳过片头 / 片尾"))

            // 7. 修改全局片头/片尾跳过，所有 7 项与 EnumMap 状态完全一致
            prefs.saveSkipDefaults(10, 15)
            profile.refreshUi()
            assertEquals("720P ›", profile.settingValueText(ProfileTabView.SettingKey.PREFERRED_QUALITY))
            assertEquals(expectedZoom, profile.settingValueText(ProfileTabView.SettingKey.DEFAULT_FRAME_MODE))
            assertEquals("标准 ›", profile.settingValueText(ProfileTabView.SettingKey.CAS_LEVEL))
            assertEquals("人声清晰 (+8dB) ›", profile.settingValueText(ProfileTabView.SettingKey.AUDIO_LEVEL))
            assertEquals("关闭 ›", profile.settingValueText(ProfileTabView.SettingKey.SEEK_PREVIEW))
            assertEquals("关闭 ›", profile.settingValueText(ProfileTabView.SettingKey.DANMAKU))
            assertEquals("10s / 15s ›", profile.settingValueText(ProfileTabView.SettingKey.SKIP_DEFAULTS))
            assertEquals("10s / 15s ›", rowValueText(root, "全局跳过片头 / 片尾"))
        } finally {
            prefs.preferredQuality = 1080
            prefs.defaultFrameMode = VideoFrameMode.FIT
            prefs.casLevel = MobileCasLevel.OFF
            prefs.audioLevel = MobileAudioLevel.OFF
            prefs.seekPreviewEnabled = true
            prefs.danmakuEnabled = true
            prefs.saveSkipDefaults(0, 0)
            profile.destroy()
            updater.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun alertDialogListItemsRenderHighContrastInLightAndDarkModes() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            // 亮白模式下，无论是 MobileStyle.dialogBuilder 还是原始 AlertDialog.Builder 都必须渲染深色文字
            MobileStyle.isDark = false
            for (useThemedBuilder in listOf(true, false)) {
                var picked = -1
                val builder = if (useThemedBuilder) {
                    MobileStyle.dialogBuilder(activity)
                } else {
                    AlertDialog.Builder(activity)
                }
                val dialog = MobileStyle.showDialog(
                    builder
                        .setTitle("清晰度选择")
                        .setItems(arrayOf("1080P 超清", "720P 高清")) { _, which -> picked = which }
                        .setNegativeButton("取消", null),
                )
                try {
                    val listView = dialog.listView
                    assertNotNull(listView)
                    val item0 = listView.adapter.getView(0, null, listView) as TextView
                    assertEquals("1080P 超清", item0.text.toString())
                    assertEquals(MobileStyle.textPrimary, item0.currentTextColor)
                    assertNotEquals(MobileStyle.bgCard, item0.currentTextColor)
                    assertEquals(0xFF18191C.toInt(), item0.currentTextColor)

                    listView.performItemClick(item0, 1, 1L)
                    assertEquals(1, picked)
                    assertFalse(dialog.isShowing)
                } finally {
                    if (dialog.isShowing) dialog.dismiss()
                }
            }

            // 暗夜模式下列表项必须渲染浅色文字，避免深底黑字
            MobileStyle.isDark = true
            val darkDialog = MobileStyle.showDialog(
                MobileStyle.dialogBuilder(activity)
                    .setTitle("暗夜列表")
                    .setItems(arrayOf("项一", "项二")) { _, _ -> }
                    .setNegativeButton("取消", null),
            )
            try {
                val listView = darkDialog.listView
                val item0 = listView.adapter.getView(0, null, listView) as TextView
                assertEquals(MobileStyle.textPrimary, item0.currentTextColor)
                assertEquals(0xFFF1F2F5.toInt(), item0.currentTextColor)
                assertNotEquals(MobileStyle.bgCard, item0.currentTextColor)
            } finally {
                darkDialog.dismiss()
            }
        } finally {
            MobileStyle.isDark = false
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun edgeToEdgeAndVideoOverlaysUseCorrectLightTheaterAndDarkPlayerAppearance() {
        val app = RuntimeEnvironment.getApplication()
        MobilePrefsStore(app).darkTheme = false
        MobileStyle.isDark = false

        val mainController = Robolectric.buildActivity(MobileMainActivity::class.java).create().start().resume()
        try {
            val main = mainController.get()
            assertFalse(MobileStyle.isDark)
            assertEquals("THEATER", main.currentTabName())
            assertEquals(Color.TRANSPARENT, main.window.statusBarColor)
            assertEquals(0xFFFFFFFF.toInt(), main.window.navigationBarColor)
            val theaterInsets = WindowCompat.getInsetsController(main.window, main.window.decorView)
            assertTrue(theaterInsets.isAppearanceLightStatusBars)
            assertTrue(theaterInsets.isAppearanceLightNavigationBars)

            // 切到随心看深色底 Tab 后状态栏与导航栏应切回浅色图标 + 深色导航条
            main.selectTab(MobileMainActivity.NavTab.FEED)
            assertEquals(0xFF14161D.toInt(), main.window.navigationBarColor)
            val feedInsets = WindowCompat.getInsetsController(main.window, main.window.decorView)
            assertFalse(feedInsets.isAppearanceLightStatusBars)
            assertFalse(feedInsets.isAppearanceLightNavigationBars)

            // Feed 空状态提示文本在亮白全局主题下仍须保持深色视频叠层浅灰文字
            val feedTab = main.field("feedTab").get(main) as FeedTabView
            val emptyText = feedTab.field("emptyText").get(feedTab) as TextView
            assertEquals(MobileStyle.overlayTextSecondary, emptyText.currentTextColor)
        } finally {
            mainController.pause().stop().destroy()
        }

        // 模拟进程重建后 MobileStyle.isDark 失同步，验证 MobilePlayerActivity 会同步偏好并强制深色透明系统栏
        MobileStyle.isDark = true
        val intent = Intent().putExtra("series_json", Series("801", "播放器测试剧").toJson().toString())
        val playerController = Robolectric.buildActivity(MobilePlayerActivity::class.java, intent)
            .create().start().resume()
        try {
            val player = playerController.get()
            assertFalse(MobileStyle.isDark)
            assertEquals(Color.TRANSPARENT, player.window.statusBarColor)
            assertEquals(Color.TRANSPARENT, player.window.navigationBarColor)
            val playerInsets = WindowCompat.getInsetsController(player.window, player.window.decorView)
            assertFalse(playerInsets.isAppearanceLightStatusBars)
            assertFalse(playerInsets.isAppearanceLightNavigationBars)

            val errorDesc = player.field("errorDescText").get(player) as TextView
            assertEquals(MobileStyle.overlayTextSecondary, errorDesc.currentTextColor)
            val errorBox = player.field("errorBox").get(player) as LinearLayout
            val switchQualityBtn = collectTextViews(errorBox).first { it.text.toString() == "切换画质" }
            assertEquals(Color.WHITE, switchQualityBtn.currentTextColor)
        } finally {
            playerController.pause().stop().destroy()
        }
    }

    @Test
    fun accountManagerUnreserveGuardSurvivesStaleRefreshAndClearsOnceServerDropsKey() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = MobilePrefsStore(context)
        var serverStillReturnsItem = true

        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            val isOnline = req.url.queryParameter("is_online") == "true"
            val body = when (path) {
                "/reading/user/info/v1/" ->
                    JSONObject().put("code", 0)
                        .put("data", JSONObject().put("biz_user_id", "u100").put("user_name", "剧友"))
                        .toString()
                "/reading/bookapi/bookshelf/video/info/v1/" ->
                    JSONObject().put("code", 0)
                        .put("data", JSONObject().put("video_shelf_info", JSONArray()))
                        .toString()
                "/reading/bookapi/read_progress/list/v1/" ->
                    JSONObject().put("code", 0)
                        .put("data", JSONObject().put("video_data", JSONArray()))
                        .toString()
                "/reading/bookapi/search/uncover_subscribe/v1/" ->
                    JSONObject().put("code", 0).put("data", JSONObject()).toString()
                "/reading/user/subscribe/list/v0/" -> {
                    val items = JSONArray()
                    if (!isOnline && serverStillReturnsItem) {
                        items.put(
                            JSONObject()
                                .put("series_id", "555")
                                .put("item_id", "900555")
                                .put("item_type", 3)
                                .put("series_title", "新季短剧")
                                .put("is_online", false),
                        )
                    }
                    JSONObject().put("code", 0)
                        .put("data", JSONObject().put("subscribe_items", items).put("has_more", false))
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
        var nowMs = 1_000_000L
        manager.clockMs = { nowMs }
        try {
            val creds = AccountCredentials("sid=test", "100", "200")
            manager.field("credentials").set(manager, creds)
            manager.field("profile").set(manager, CloudProfile("u100", "剧友"))

            val staleRow = CloudReservation(
                series = Series("555", "新季短剧", badge = "待上线"),
                online = false,
                publishAt = 0L,
                itemId = "900555",
                itemType = 3,
            )
            manager.field("pending").set(
                manager,
                MobileAccountManager.ReservationStream(listOf(staleRow), offset = 1, more = false),
            )
            manager.field("reservationState").set(
                manager,
                MobileReservationState(rows = listOf(staleRow), loaded = true),
            )

            // 1. 取消预约时服务端仍短暂返回旧条目，mergeReservations 必须保留 15s 保护期并隐藏该条目
            var unreserveResult: Result<String>? = null
            manager.unreserveSeries(staleRow.series) { unreserveResult = it }
            assertEquals(1, jobs.tasks.size)
            jobs.tasks.removeAt(0).run()
            drainMain()
            assertTrue(unreserveResult?.isSuccess == true)
            assertFalse(manager.isReserved("555"))
            assertTrue(manager.reservationState.rows.isEmpty())

            val suppressedKeys = manager.reservationGuard.activeKeys()
            assertTrue("555" in suppressedKeys)
            assertTrue("900555" in suppressedKeys)

            // 2. 5 秒后再次 refreshCloud，服务端仍返回陈旧条目时不能复活，保护期依然有效
            nowMs += 5_000L
            manager.refreshCloud(silent = true)
            jobs.tasks.removeAt(0).run()
            drainMain()
            assertTrue(manager.reservationState.rows.isEmpty())
            assertTrue("555" in manager.reservationGuard.activeKeys())

            // 3. 服务端最终移除该条目后，下一次 refreshCloud 自动清空保护期
            serverStillReturnsItem = false
            nowMs += 3_000L
            manager.refreshCloud(silent = true)
            jobs.tasks.removeAt(0).run()
            drainMain()
            assertTrue(manager.reservationGuard.activeKeys().isEmpty())

            // 4. 超过 15 秒保护期后若服务端依旧返回该条目，则以服务端真实状态为准
            manager.reservationGuard.markUnreserved("555")
            nowMs += 15_001L
            val afterExpiry = manager.mergeReservations(emptyList(), listOf(staleRow))
            assertEquals(listOf("555"), afterExpiry.map { it.series.id })
            assertTrue(manager.reservationGuard.activeKeys().isEmpty())
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun accountManagerToggleFavoriteDeduplicatesConcurrentTaps() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = MobilePrefsStore(context)
        val updateCalls = AtomicInteger(0)
        var cloudFavorited = false

        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val body = when (req.url.encodedPath) {
                "/reading/bookapi/bookshelf/video/update/v1/" -> {
                    updateCalls.incrementAndGet()
                    cloudFavorited = !cloudFavorited
                    JSONObject().put("code", 0).put("data", JSONObject()).toString()
                }
                "/reading/bookapi/bookshelf/video/info/v1/" -> {
                    val items = JSONArray()
                    if (cloudFavorited) {
                        items.put(
                            JSONObject()
                                .put("series_id", "777")
                                .put("series_title", "防重复追剧")
                                .put("collect_time", 1_700_000_000L),
                        )
                    }
                    JSONObject().put("code", 0)
                        .put("data", JSONObject().put("video_shelf_info", items))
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
        try {
            manager.field("credentials").set(manager, AccountCredentials("sid=fav", "100", "200"))
            val series = Series("777", "防重复追剧")

            val results = mutableListOf<Pair<Boolean, String>>()
            manager.toggleFavorite(series) { ok, msg -> results += ok to msg }
            manager.toggleFavorite(series) { ok, msg -> results += ok to msg }

            assertTrue(manager.isFavoritePending("777"))
            assertEquals(1, jobs.tasks.size)
            assertEquals(1, results.size)
            assertTrue(results[0].second.contains("同步中"))

            jobs.tasks.removeAt(0).run()
            drainMain()

            assertFalse(manager.isFavoritePending("777"))
            assertEquals(1, updateCalls.get())
            assertTrue(manager.isCloudFavorite("777"))
            assertEquals(2, results.size)
            assertTrue(results[1].first)

            // 完成后再次点击可正常发起取消收藏请求
            manager.toggleFavorite(series) { ok, msg -> results += ok to msg }
            assertEquals(1, jobs.tasks.size)
            jobs.tasks.removeAt(0).run()
            drainMain()
            assertEquals(2, updateCalls.get())
            assertFalse(manager.isCloudFavorite("777"))
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun loginDialogQrToSmsSwitchCancelsPollingAndUsesHighContrastLightModeStatus() {
        assertEquals(0xFF059669.toInt(), MobileLoginDialog.statusTextColor(1, isDark = false))
        assertEquals(0xFFDC2626.toInt(), MobileLoginDialog.statusTextColor(2, isDark = false))
        assertEquals(0xFF6EE7B7.toInt(), MobileLoginDialog.statusTextColor(1, isDark = true))
        assertEquals(0xFFFCA5A5.toInt(), MobileLoginDialog.statusTextColor(2, isDark = true))

        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        MobileStyle.isDark = false

        val qrFetchCount = AtomicInteger(0)
        val qrPollCount = AtomicInteger(0)
        // 合法的 1x1 PNG 供 BitmapFactory.decodeByteArray 解码
        val png1x1Base64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val body = when {
                req.url.encodedPath.contains("get_qrcode") -> {
                    qrFetchCount.incrementAndGet()
                    JSONObject()
                        .put("message", "success")
                        .put(
                            "data",
                            JSONObject()
                                .put("token", "qr-tok-1")
                                .put("qrcode", png1x1Base64)
                                .put("expire_time", 180),
                        )
                        .toString()
                }
                req.url.encodedPath.contains("check_qrconnect") -> {
                    qrPollCount.incrementAndGet()
                    JSONObject()
                        .put("message", "success")
                        .put("data", JSONObject().put("status", "1"))
                        .toString()
                }
                else -> JSONObject().put("message", "success").put("data", JSONObject()).toString()
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody())
                .build()
        }.build()

        val manager = MobileAccountManager(activity, http, MobilePrefsStore(activity))
        val jobs = DispatchQueue()
        var succeeded = false
        val dialog = MobileLoginDialog.showInternal(activity, manager, worker = jobs) { succeeded = true }
        try {
            val decor = dialog.window!!.decorView
            val allTexts = collectTextViews(decor)
            val tabSms = allTexts.first { it.text.toString() == "手机验证码登录" }
            val tabQr = allTexts.first { it.text.toString() == "App 扫码 / 授权" }
            val statusView = allTexts.first { it.text.toString().contains("输入手机号获取官方短信验证码") }

            // 切至 QR 模式：获取二维码 -> 展示浅色高对比度绿字 -> 触发 1 次 2s 轮询
            tabQr.performClick()
            assertEquals(1, jobs.tasks.size)
            jobs.tasks.removeAt(0).run()
            drainMain()
            assertEquals(1, qrFetchCount.get())
            assertEquals(0xFF059669.toInt(), statusView.currentTextColor)

            shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS)
            assertEquals(1, jobs.tasks.size)
            jobs.tasks.removeAt(0).run()
            drainMain()
            assertEquals(1, qrPollCount.get())

            // 切回 SMS 模式：必须立即取消定时轮询并恢复 SMS 提示，不再发出任何轮询请求
            tabSms.performClick()
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
            while (jobs.tasks.isNotEmpty()) jobs.tasks.removeAt(0).run()
            drainMain()
            assertEquals(1, qrPollCount.get())
            assertTrue(statusView.text.toString().contains("短信验证码"))
            assertFalse(succeeded)

            // 再次切回 QR 并模拟在途轮询尚未执行时切回 SMS，旧代次任务须被安全跳过
            tabQr.performClick()
            assertEquals(1, jobs.tasks.size)
            jobs.tasks.removeAt(0).run()
            drainMain()
            assertEquals(2, qrFetchCount.get())
            shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS)
            assertEquals(1, jobs.tasks.size)
            tabSms.performClick()
            jobs.tasks.removeAt(0).run()
            drainMain()
            assertEquals(1, qrPollCount.get())
            assertFalse(succeeded)
        } finally {
            dialog.dismiss()
            manager.shutdown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun accountStoreSelfRecoversFromKeystoreCorruptionOnEncrypt() {
        val context = RuntimeEnvironment.getApplication()
        val creds = AccountCredentials("sessionid=abc123", "dev-1", "inst-2", mapOf("aid" to "513755"))
        fun newAesKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

        // 1. GeneralSecurityException（如 KeyPermanentlyInvalidatedException / InvalidKeyException）触发一次性重建自愈
        var generalResetCount = 0
        var activeKey1: SecretKey? = null
        val store1 = MobileAccountStore(
            context,
            object : MobileAccountStore.KeyProvider {
                override fun getOrCreateKey(): SecretKey {
                    return activeKey1 ?: throw InvalidKeyException("keystore key invalidated")
                }

                override fun resetKey(): SecretKey {
                    generalResetCount++
                    return newAesKey().also { activeKey1 = it }
                }
            },
        )
        val encrypted1 = store1.encrypt(creds)
        assertEquals(1, generalResetCount)
        store1.save(encrypted1)
        assertEquals(creds, store1.read())
        store1.clear()

        // 2. ProviderException（AndroidKeyStore 厂商底层异常）同样触发一次性重建自愈
        var providerResetCount = 0
        var activeKey2: SecretKey? = null
        val store2 = MobileAccountStore(
            context,
            object : MobileAccountStore.KeyProvider {
                override fun getOrCreateKey(): SecretKey {
                    return activeKey2 ?: throw ProviderException("keystore provider failure")
                }

                override fun resetKey(): SecretKey {
                    providerResetCount++
                    return newAesKey().also { activeKey2 = it }
                }
            },
        )
        val encrypted2 = store2.encrypt(creds)
        assertEquals(1, providerResetCount)
        store2.save(encrypted2)
        assertEquals(creds, store2.read())
        store2.clear()

        // 3. 重建后仍然失败时不得无限重试，仅尝试一次并向上抛出异常
        var failedResetCount = 0
        val brokenStore = MobileAccountStore(
            context,
            object : MobileAccountStore.KeyProvider {
                override fun getOrCreateKey(): SecretKey = throw InvalidKeyException("corrupt")
                override fun resetKey(): SecretKey {
                    failedResetCount++
                    throw GeneralSecurityException("still broken")
                }
            },
        )
        assertThrows(GeneralSecurityException::class.java) { brokenStore.encrypt(creds) }
        assertEquals(1, failedResetCount)
    }

    @Test
    fun darkThemeUsesDedicatedPrefsWithLegacyMigrationAndTheaterHeaderResumesCleanly() {
        val app = RuntimeEnvironment.getApplication()
        val themePrefs = app.getSharedPreferences(MobilePrefsStore.THEME_PREFS_NAME, Context.MODE_PRIVATE)
        val legacyPrefs = app.getSharedPreferences("hongguo_mobile_prefs_v1", Context.MODE_PRIVATE)
        themePrefs.edit().clear().apply()
        legacyPrefs.edit().clear().putBoolean("bili_dark_theme", true).apply()

        // 首次从旧配置迁移至轻量 hongguo_mobile_theme，后续不再受旧文件干扰
        val prefs = MobilePrefsStore(app)
        assertTrue(prefs.darkTheme)
        assertTrue(themePrefs.contains("bili_dark_theme"))
        assertTrue(themePrefs.getBoolean("bili_dark_theme", false))
        legacyPrefs.edit().putBoolean("bili_dark_theme", false).apply()
        assertTrue(MobilePrefsStore(app).darkTheme)
        prefs.darkTheme = false
        assertFalse(themePrefs.getBoolean("bili_dark_theme", true))

        // 验证搜索胶囊采用 WRAP_CONTENT + 36dp 最小高度，且 onResume 刷新首页头像并兜底空白昵称
        val controller = Robolectric.buildActivity(MobileMainActivity::class.java).create().start().resume()
        val activity = controller.get()
        val runtime = MobileRuntime.get(activity)
        try {
            val theaterTab = activity.field("theaterTab").get(activity) as TheaterTabView
            val searchInput = theaterTab.field("searchInput").get(theaterTab) as EditText
            val searchPill = searchInput.parent as LinearLayout
            assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, searchPill.layoutParams.height)
            assertEquals(MobileStyle.dp(activity, 36), searchPill.minimumHeight)

            val avatarBtn = theaterTab.field("avatarBtn").get(theaterTab) as TextView
            assertEquals("登", avatarBtn.text.toString())

            controller.pause()
            runtime.account.field("credentials").set(runtime.account, AccountCredentials("sid=resume", "100", "200"))
            runtime.account.field("profile").set(runtime.account, CloudProfile("u1", "   "))
            controller.resume()
            assertEquals("红", avatarBtn.text.toString())

            runtime.account.field("profile").set(runtime.account, CloudProfile("u1", "  剧迷小王 "))
            theaterTab.refreshHeader()
            assertEquals("剧", avatarBtn.text.toString())
        } finally {
            runtime.account.signOut()
            controller.pause().stop().destroy()
        }
    }
}
