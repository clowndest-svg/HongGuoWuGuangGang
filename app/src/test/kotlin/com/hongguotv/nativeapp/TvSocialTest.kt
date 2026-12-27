// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.view.*
import android.widget.*
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class TvSocialTest {
    @Test
    fun timedDiagnosticsExposeCountsWithoutIdentityAndSettingsCanScroll() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val social = TvSocial(activity, { null }, { null })
        try {
            val page = JSONObject().put("items", JSONArray(listOf(
                JSONObject().put("id", "test-id-private").put("text", "测试").put("timeMS", 0),
            )))
            val field = social.javaClass.getDeclaredField("pages").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (field.get(social) as MutableMap<Long, JSONObject>)[0] = page
            social.settings(Button(activity))
            val settings = ShadowDialog.getLatestDialog()
            assertTrue(settings.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) is ScrollView)
            views(settings.window!!.decorView).single { it.text.toString().startsWith("弹幕排查") }.performClick()
            views(settings.window!!.decorView).single { it.text.toString() == "查看读取诊断" }.performClick()
            val report = views(ShadowDialog.getLatestDialog().window!!.decorView).joinToString { it.text.toString() }
            assertTrue(report.contains("弹幕诊断 D3"))
            assertTrue(report.contains("去重 1 条"))
            assertFalse(report.contains("test-id-private"))
        } finally {
            social.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun rowLimitDensityAndFontCanBeAdjustedIndependently() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val social = TvSocial(activity, { null }, { null })
        val prefs = activity.getSharedPreferences("social", 0)
        prefs.edit().putInt("lanes", 2).putInt("font", 16).apply()
        try {
            social.settings(Button(activity))
            val dialog = ShadowDialog.getLatestDialog()
            fun row(prefix: String) = views(dialog.window!!.decorView).single { it.text.toString().startsWith(prefix) }
            assertFalse(row("重新读取弹幕").isShown)
            val density = row("密度：")
            val rows = row("行数上限：")
            val font = row("字号：")
            assertEquals("密度：标准", density.text.toString())
            assertEquals("行数上限：2 行", rows.text.toString())
            density.requestFocus()
            density.performClick()
            density.performClick()
            assertEquals("密度：稀疏", density.text.toString())
            assertTrue(density.hasFocus())
            assertEquals(2, prefs.getInt("lanes", 0))
            rows.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
            assertEquals("行数上限：1 行", rows.text.toString())
            font.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
            font.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
            assertEquals("字号：12", font.text.toString())
            assertEquals("sparse", prefs.getString("density", null))
            assertEquals(1, prefs.getInt("lanes", 0))
            assertEquals(12, prefs.getInt("font", 0))
            val page = JSONObject().put("items", JSONArray())
            val field = social.javaClass.getDeclaredField("pages").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val pages = field.get(social) as MutableMap<Long, JSONObject>
            pages[0] = page
            val enabled = row("弹幕：")
            enabled.requestFocus()
            enabled.performClick()
            assertTrue(dialog.isShowing)
            assertTrue(enabled.hasFocus())
            assertEquals(1, pages.size)
            row("弹幕排查").performClick()
            row("重新读取弹幕").performClick()
            assertTrue(dialog.isShowing)
            assertTrue(pages.isEmpty())
            dialog.dismiss()
        } finally {
            social.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun displayAreaUsesRemoteStepsAndPersistsAcrossOpeningTheDialog() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val social = TvSocial(activity, { null }, { null })
        val anchor = Button(activity)
        try {
            social.settings(anchor)
            fun areaRow() = views(ShadowDialog.getLatestDialog().window!!.decorView)
                .single { it.text.startsWith("显示区域：") }
            val area = areaRow()
            assertEquals("显示区域：顶部 1/2", area.text.toString())
            assertTrue(area.requestFocus())
            assertTrue(area.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)))
            assertTrue(area.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_LEFT)))
            assertEquals("显示区域：顶部 1/4", area.text.toString())
            assertTrue(area.hasFocus())
            assertTrue(area.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
            assertEquals("显示区域：顶部 1/2", area.text.toString())
            area.performClick()
            social.settings(anchor)
            assertEquals("显示区域：顶部 3/4", areaRow().text.toString())
        } finally {
            social.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun overlayAppliesTheTwoRowLimitAndOverlapSettingAfterItIsLaidOut() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val social = TvSocial(activity, { null }, { null })
        val root = FrameLayout(activity)
        val anchor = Button(activity)
        root.addView(anchor)
        activity.setContentView(root)
        try {
            activity.getSharedPreferences("social", 0).edit().putInt("lanes", 2).apply()
            social.attach(root)
            val overlay = root.getChildAt(1)
            val rows = (1..30).map { index ->
                JSONObject().put("id", "id$index").put("text", "测试弹幕 $index").put("timeMS", 0L)
            }
            overlay.javaClass.getDeclaredMethod("setRows", List::class.java)
                .apply { isAccessible = true }.invoke(overlay, rows)
            val field = overlay.javaClass.getDeclaredField("scheduled").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            fun scheduled() = field.get(overlay) as List<ScheduledDanmaku>
            assertTrue(scheduled().isEmpty())
            overlay.layout(0, 0, 960, 540)
            assertEquals(setOf(0, 1), scheduled().map { it.lane }.toSet())
            assertTrue(scheduled().size < rows.size)

            social.settings(anchor)
            val overlap = views(ShadowDialog.getLatestDialog().window!!.decorView).single { it.text == "防重叠：开" }
            overlap.performClick()
            assertEquals("防重叠：关", overlap.text.toString())
            assertEquals(rows.size, scheduled().size)
            assertEquals(setOf(0, 1), scheduled().map { it.lane }.toSet())
            val density = views(ShadowDialog.getLatestDialog().window!!.decorView).single { it.text == "密度：标准" }
            density.performClick()
            density.performClick()
            assertEquals(listOf(0L, 1000L, 2000L, 3000L), scheduled().map { it.startMs })
            assertEquals(2, activity.getSharedPreferences("social", 0).getInt("lanes", 0))
        } finally {
            social.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun knownEmojiUsesImageAndUnknownLabelIsPreserved() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val emoji = CommentEmoji(controller.get())
            val text = emoji.render("你好[笑哭]【赞】[未知表情]", 32f) as android.text.Spanned
            assertEquals(
                2,
                text.getSpans(0, text.length, android.text.style.ImageSpan::class.java).size,
            )
            assertTrue(text.toString().contains("[未知表情]"))

            val extended = emoji.render("太燃了[爱慕][爽][狂笑][狗头][未知标签]", 32f) as android.text.Spanned
            assertEquals(1, extended.getSpans(0, extended.length, android.text.style.ImageSpan::class.java).size)
            assertTrue(extended.toString().contains("😍"))
            assertTrue(extended.toString().contains("🤩"))
            assertTrue(extended.toString().contains("🐶"))
            assertTrue(extended.toString().contains("[未知标签]"))

            val segments = emoji.tokenize("真好看[笑哭][爱慕][未知]")
            assertEquals(
                listOf(
                    CommentEmoji.Segment.Plain("真好看"),
                    CommentEmoji.Segment.Asset("1f602", "[笑哭]"),
                    CommentEmoji.Segment.Glyph("😍"),
                    CommentEmoji.Segment.Plain("[未知]"),
                ),
                segments,
            )
            val paint = android.graphics.Paint().apply { textSize = 24f }
            assertTrue(emoji.measureCanvasWidth("真好看[笑哭][爱慕]", paint, 28f) > 0f)
            assertEquals(paint.measureText("纯文本弹幕快路径"), emoji.measureCanvasWidth("纯文本弹幕快路径", paint, 28f), 0.01f)
            val canvas = android.graphics.Canvas(android.graphics.Bitmap.createBitmap(200, 60, android.graphics.Bitmap.Config.ARGB_8888))
            emoji.drawCanvasText(canvas, "纯文本弹幕快路径", 0f, 30f, 28f, paint, paint, true)
            emoji.drawCanvasText(canvas, "真好看[笑哭][爱慕]", 0f, 30f, 28f, paint, paint, true)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun commentSignatureWorksOnAndroid6And8() {
        val headers =
            com.hongguotv.core
                .CommentSignature()
                .headers("aid=8662&device_id=123", 1700000000123, ByteArray(11) { it.toByte() })
        assertEquals("840420e100007c44bd0bfe74163888622f1454edf858fca6234c", headers["X-Gorgon"])
        assertEquals("AgMEBVbVr6bCGXEl3RbL1aAkpFGUXoV+4yYWolKDMC0DpDXW", headers["X-Ladon"])
        assertTrue(headers["X-Argus"]!!.length > 100)
    }

    private fun views(v: View): List<TextView> =
        (if (v is TextView) listOf(v) else emptyList()) +
            if (v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) }
            else emptyList()

    private fun flush(social: TvSocial) {
        val f = social.javaClass.getDeclaredField("worker").apply { isAccessible = true }
        (f.get(social) as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
        Thread.sleep(80)
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun remoteCommentContinuationDeduplicatesAndRestoresFocus() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val root = FrameLayout(activity)
        val anchor =
            Button(activity).apply {
                text = "评论"
                isFocusableInTouchMode = true
            }
        root.addView(anchor)
        activity.setContentView(root)
        val calls = mutableListOf<String>()
        val social =
            TvSocial(
                activity,
                { null },
                { "123456" to "234567" },
                { _, _, cursor ->
                    synchronized(calls) { calls.add(cursor) }
                    val rows = JSONArray()
                    for (id in if (cursor.isEmpty()) listOf("1", "2") else listOf("2", "3")) rows
                        .put(
                            JSONObject()
                                .put("id", id)
                                .put("author", "作者$id")
                                .put("content", "评论$id")
                                .put("created", 1700000000)
                                .put("likes", 2)
                        )
                    JSONObject()
                        .put("items", rows)
                        .put("total", 3)
                        .put("hasMore", cursor.isEmpty())
                        .put("nextCursor", if (cursor.isEmpty()) "next" else "")
                },
            )
        try {
            social.attach(root)
            social.showComments(anchor)
            flush(social)
            val d = ShadowDialog.getLatestDialog()
            val decor = d.window!!.decorView
            assertTrue(views(decor).any { it.text.contains("已加载 2 条") })
            views(decor).first { it.text == "加载更多评论" }.performClick()
            flush(social)
            assertEquals(listOf("", "next"), calls)
            assertTrue(views(decor).any { it.text.contains("已加载 3 条") })
            assertEquals(1, views(decor).count { it.text.contains("作者2") })
            views(decor).first { it.text == "关闭" }.performClick()
            ShadowLooper.idleMainLooper()
            assertFalse(d.isShowing)
            assertTrue(anchor.hasFocus())
        } finally {
            social.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun remoteSettingsPersistAndResetClearsOverlay() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val a = controller.get()
        val root = FrameLayout(a)
        val anchor = Button(a)
        root.addView(anchor)
        a.setContentView(root)
        val social = TvSocial(a, { null }, { null })
        try {
            social.attach(root)
            social.settings(anchor)
            val d = ShadowDialog.getLatestDialog()
            val buttons = views(d.window!!.decorView)
            buttons.first { it.text.toString().startsWith("弹幕：") }.performClick()
            assertFalse(a.getSharedPreferences("social", 0).getBoolean("enabled", true))
            buttons.first { it.text.toString().startsWith("字号：") }.performClick()
            assertEquals(26, a.getSharedPreferences("social", 0).getInt("font", 24))
            social.foreground(false)
            social.reset()
            d.dismiss()
        } finally {
            social.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test fun appendingDistantPageKeepsOverlayScheduleUntilLayoutChanges() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val social = TvSocial(activity, { null }, { null })
        try {
            val root = FrameLayout(activity)
            social.attach(root)
            val overlay = root.getChildAt(0)
            overlay.layout(0, 0, 960, 540)
            val window = social.javaClass.getDeclaredField("window").apply { isAccessible = true }.get(social) as DanmakuWindow
            val update = social.javaClass.getDeclaredMethod("updateOverlayRows", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
            val field = overlay.javaClass.getDeclaredField("scheduled").apply { isAccessible = true }
            window.replace(0, listOf(DanmakuItem("1", "当前", 100)))
            update.invoke(social, false)
            val first = field.get(overlay) as List<*>
            assertEquals(1, first.size)
            window.replace(90_000, listOf(DanmakuItem("2", "远端", 90_000)))
            update.invoke(social, false)
            assertSame(first, field.get(overlay))
            activity.getSharedPreferences("social", 0).edit().putInt("font", 32).apply()
            overlay.javaClass.getDeclaredMethod("updateLayout").apply { isAccessible = true }.invoke(overlay)
            assertNotSame(first, field.get(overlay))
            social.reset()
            assertTrue((field.get(overlay) as List<*>).isEmpty())
        } finally {
            social.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test fun explicitTargetCommentsSurviveForegroundTickAndRespectLightTheme() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val root = FrameLayout(activity)
        val anchor = Button(activity).apply { text = "评论"; isFocusableInTouchMode = true }
        root.addView(anchor)
        activity.setContentView(root)
        val reviewReads = mutableListOf<Pair<String, String>>()
        val social = TvSocial(
            activity,
            { null },
            { null },
            readReviews = { seriesId, epId ->
                synchronized(reviewReads) { reviewReads += seriesId to epId }
                JSONObject().put(
                    "reviews",
                    JSONObject()
                        .put("items", JSONArray().put(
                            JSONObject()
                                .put("id", "r1")
                                .put("author", "剧迷")
                                .put("content", "好看[赞]")
                                .put("likes", 9)
                        ))
                        .put("total", 1)
                        .put("hasMore", false)
                        .put("nextCursor", ""),
                )
            },
        )
        try {
            TvStyle.select(activity, TvStyle.themes.single { it.id == "light" })
            social.foreground(true)
            social.showComments(anchor, "series-88" to "")
            flush(social)
            // 让 500ms tick 连续触发多次，确认显式目标评论抽屉不会被误判 identity 变化而关闭。
            ShadowLooper.idleMainLooper(1500, TimeUnit.MILLISECONDS)
            val dialog = ShadowDialog.getLatestDialog()
            assertTrue("显式目标评论抽屉在首页轮询期间必须保持打开", dialog.isShowing)
            assertTrue(social.showing)
            assertEquals(listOf("series-88" to "series-88"), reviewReads)
            assertTrue(views(dialog.window!!.decorView).any { it.text.contains("精选剧评 1 条") })
            val body = dialog.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            val bg = body.background as android.graphics.drawable.GradientDrawable
            assertEquals(TvStyle.background, bg.color!!.defaultColor)
            dialog.dismiss()
        } finally {
            TvStyle.select(activity, TvStyle.themes.first())
            social.destroy()
            controller.pause().stop().destroy()
        }
    }

    private fun fakePlayer(
        playing: () -> Boolean = { true },
        position: () -> Long = { 1_000L },
        duration: () -> Long = { 60_000L },
    ): androidx.media3.common.Player =
        java.lang.reflect.Proxy.newProxyInstance(
            androidx.media3.common.Player::class.java.classLoader,
            arrayOf(androidx.media3.common.Player::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "isPlaying" -> playing()
                "getCurrentPosition" -> position()
                "getDuration" -> duration()
                "getPlaybackParameters" -> androidx.media3.common.PlaybackParameters.DEFAULT
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    Double::class.javaPrimitiveType -> 0.0
                    else -> null
                }
            }
        } as androidx.media3.common.Player

    @Test
    fun midPlaybackAttachStartsBulletViewWithoutTenSecondFreeze() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val playing = true
        var pos = 1_000L
        val player = fakePlayer({ playing }, { pos })
        val social = TvSocial(activity, { player }, { null }, lowMemoryMode = true)
        val root = FrameLayout(activity)
        activity.setContentView(root)
        try {
            // Playback is already running before BulletView attaches (lastTickRunning becomes true).
            social.foreground(true)
            ShadowLooper.idleMainLooper()
            val lastTickRunningField =
                social.javaClass.getDeclaredField("lastTickRunning").apply { isAccessible = true }
            assertTrue(lastTickRunningField.getBoolean(social))

            // Attaching mid-playback must reset lastTickRunning and start BulletView immediately.
            social.attach(root)
            val overlay = root.getChildAt(0)
            overlay.layout(0, 0, 960, 540)
            val runningField =
                overlay.javaClass.getDeclaredField("running").apply { isAccessible = true }
            val setRunning = overlay.javaClass.getDeclaredMethod(
                "setPlaybackRunning",
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            assertFalse("attach() must reset lastTickRunning before next tick", lastTickRunningField.getBoolean(social))
            assertTrue("BulletView attached during active playback must be running immediately", runningField.getBoolean(overlay))

            // Next 500ms tick syncs state cleanly while BulletView remains running.
            pos = 1_500L
            ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
            assertTrue(lastTickRunningField.getBoolean(social))
            assertTrue(runningField.getBoolean(overlay))

            // setPlaybackRunning(true, forceRedraw = false) transitions false -> true and invalidates.
            setRunning.invoke(overlay, false, false)
            assertFalse(runningField.getBoolean(overlay))
            val shadowOverlay = Shadows.shadowOf(overlay)
            shadowOverlay.clearWasInvalidated()
            setRunning.invoke(overlay, true, false)
            assertTrue(runningField.getBoolean(overlay))
            assertTrue("Transitioning running false->true must invalidate even when forceRedraw=false", shadowOverlay.wasInvalidated())

            // Transient detach + re-attach while running must invalidate on onAttachedToWindow().
            root.removeView(overlay)
            shadowOverlay.clearWasInvalidated()
            root.addView(overlay)
            assertTrue("Re-attaching a running BulletView must invalidate", shadowOverlay.wasInvalidated())
        } finally {
            social.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun degenerateTimedCommentRangeGuardsAgainstInfinite500msLoop() {
        // Direct window guard for non-advancing ranges at current cursor.
        assertNull(
            TimedCommentWindows.next(
                listOf(JSONObject().put("startMS", 0L).put("nextMS", 0L)),
                position = 1_000L,
                duration = 90_000L,
            )
        )
        assertNull(
            TimedCommentWindows.next(
                listOf(JSONObject().put("startMS", 30_000L).put("nextMS", 15_000L)),
                position = 45_000L,
                duration = 90_000L,
            )
        )
        assertNull(
            TimedCommentWindows.next(
                listOf(
                    JSONObject().put("startMS", 0L).put("nextMS", 30_000L),
                    JSONObject().put("startMS", 30_000L).put("nextMS", 15_000L),
                ),
                position = 35_000L,
                duration = 90_000L,
            )
        )

        // End-to-end TvSocial.loadTimed guard: degenerate nextMS <= start triggers backoff instead of 500ms loop.
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val player = fakePlayer({ true }, { 1_000L }, { 90_000L })
        val requests = java.util.concurrent.atomic.AtomicInteger(0)
        val social = TvSocial(
            activity,
            { player },
            { "123456" to "234567" },
            readTimed = { _, _, start, _, _ ->
                requests.incrementAndGet()
                JSONObject()
                    .put("startMS", start)
                    .put("nextMS", start)
                    .put("items", JSONArray())
            },
        )
        try {
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
            social.foreground(true)
            ShadowLooper.idleMainLooper()
            flush(social)
            assertEquals(1, requests.get())

            val failedAtField = social.javaClass.getDeclaredField("failedAt").apply { isAccessible = true }
            assertTrue("Degenerate range must set failedAt backoff", failedAtField.getLong(social) > 0L)
            val pagesField = social.javaClass.getDeclaredField("pages").apply { isAccessible = true }
            assertTrue("Degenerate page must not be cached in pages", (pagesField.get(social) as Map<*, *>).isEmpty())

            // Advancing 5 seconds (10 ticks of 500ms) must NOT hammer the API again during backoff.
            for (i in 0 until 10) {
                ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
            }
            flush(social)
            assertEquals("Degenerate range must not trigger 500ms retry storm", 1, requests.get())
        } finally {
            social.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun settingsResetsExplicitCommentDialogFlagAndEmptyStateSwitchPreservesFocus() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val root = FrameLayout(activity)
        val anchor = Button(activity).apply { text = "评论"; isFocusableInTouchMode = true }
        root.addView(anchor)
        activity.setContentView(root)
        val currentIdentity: Pair<String, String> = "123456" to "234567"
        val social = TvSocial(
            activity,
            { null },
            { currentIdentity },
            readComments = { _, _, _ ->
                JSONObject()
                    .put("items", JSONArray())
                    .put("total", 0)
                    .put("hasMore", false)
                    .put("nextCursor", "")
            },
            readReviews = { _, _ ->
                JSONObject().put(
                    "reviews",
                    JSONObject()
                        .put("items", JSONArray().put(
                            JSONObject()
                                .put("id", "rev-1")
                                .put("author", "口碑观众")
                                .put("content", "剧情紧凑")
                                .put("likes", 5),
                        ))
                        .put("total", 1)
                        .put("hasMore", false)
                        .put("nextCursor", ""),
                )
            },
        )
        try {
            val explicitField =
                social.javaClass.getDeclaredField("explicitCommentDialog").apply { isAccessible = true }

            // 1) Empty-state "切换到整剧剧评查看口碑 ›" transfers focus to the review tab instead of losing it.
            social.showComments(anchor, "123456" to "234567")
            flush(social)
            assertTrue(explicitField.getBoolean(social))
            val commentDialog = ShadowDialog.getLatestDialog()
            val decor = commentDialog.window!!.decorView
            val switchBtn = views(decor).single { it.text.toString().contains("切换到整剧剧评查看口碑") }
            assertTrue(switchBtn.requestFocus())
            assertTrue(switchBtn.hasFocus())
            switchBtn.performClick()
            flush(social)
            val reviewTab = views(decor).single { it.text.toString() == "整剧剧评" }
            assertTrue("Review tab must be selected after empty-state switch", reviewTab.isSelected)
            assertTrue("D-Pad focus must transfer to review tab after empty-state button is removed", reviewTab.hasFocus())
            assertTrue(views(decor).any { it.text.toString().contains("剧情紧凑") })

            // 2) Opening settings() replaces the explicit comment dialog and resets explicitCommentDialog = false.
            social.settings(anchor)
            ShadowLooper.idleMainLooper()
            assertFalse(
                "settings() replacing an explicit comment dialog must reset explicitCommentDialog",
                explicitField.getBoolean(social),
            )
            val settingsDialog = ShadowDialog.getLatestDialog()
            assertTrue(settingsDialog.isShowing)
            settingsDialog.dismiss()
            ShadowLooper.idleMainLooper()
            assertFalse(explicitField.getBoolean(social))
            assertFalse(social.showing)
        } finally {
            social.destroy()
            controller.pause().stop().destroy()
        }
    }

}
