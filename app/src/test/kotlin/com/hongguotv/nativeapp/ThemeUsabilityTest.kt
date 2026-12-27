package com.hongguotv.nativeapp

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.hongguotv.core.CatalogPage
import com.hongguotv.core.Detail
import com.hongguotv.core.DramaCategory
import com.hongguotv.core.DramaFeedState
import com.hongguotv.core.RelatedWork
import com.hongguotv.core.Series
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ThemeUsabilityTest {
    @Test fun informationDialogsUseReadableTextInEveryTheme() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val tools = TvTools(activity)
        try {
            TvStyle.themes.forEach { theme ->
                TvStyle.select(activity, theme)
                tools.info("提示", "这是一条重要提示", null)
                val dialog = ShadowAlertDialog.getLatestAlertDialog()
                assertEquals(theme.label, theme.text,
                    dialog.findViewById<TextView>(android.R.id.message).currentTextColor)
                tools.close()
            }
        } finally {
            TvStyle.select(activity, TvStyle.themes.first())
            tools.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test fun savedThemeRestoresAndUnknownThemeFallsBack() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            TvStyle.themes.forEach { theme ->
                TvStyle.select(activity, theme)
                TvStyle.load(activity)
                assertEquals(theme, TvStyle.current)
                assertEquals(theme.text, TvVisual.primary)
            }
            activity.getSharedPreferences("appearance", Context.MODE_PRIVATE)
                .edit().putString("theme", "removed-theme").commit()
            TvStyle.load(activity)
            assertEquals("dark", TvStyle.current.id)
        } finally {
            TvStyle.select(activity, TvStyle.themes.first())
            controller.pause().stop().destroy()
        }
    }

    @Test fun updateWindowUsesTheApplicationPalette() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val updater = AppUpdater(activity) { false }
        try {
            updater.resume()
            for (palette in TvStyle.themes) {
                TvStyle.select(activity, palette)
                updater.show(null)
                val dialog = ShadowAlertDialog.getLatestAlertDialog()
                val panelId = dialog.context.resources.getIdentifier("parentPanel", "id", "android")
                val panel = dialog.findViewById<View>(panelId)
                val surface = panel.background as android.graphics.drawable.GradientDrawable
                assertEquals(palette.surface, surface.color!!.defaultColor)
                val checkbox = views(dialog.window!!.decorView).filterIsInstance<CheckBox>().single()
                assertEquals(palette.text, checkbox.currentTextColor)
                assertEquals(palette.accent, checkbox.buttonTintList!!.getColorForState(
                    intArrayOf(android.R.attr.state_checked), 0,
                ))
                assertEquals(palette.text, dialog.getButton(AlertDialog.BUTTON_POSITIVE).currentTextColor)
                dialog.dismiss()
            }
        } finally {
            TvStyle.select(activity, TvStyle.themes.first())
            updater.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test fun playbackControlsStayReadableOverTheDarkPlayerInLightTheme() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            TvStyle.select(activity, TvStyle.themes.single { it.id == "light" })
            val colors = mutableListOf<Int>()
            val canvas = object : Canvas() {
                override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
                    colors += paint.color
                }
            }
            val speed = PlaybackIconButton(activity, "speed").apply { text = "倍速 1×" }
            speed.layout(0, 0, 100, 50)
            speed.draw(canvas)
            assertTrue(colors.isNotEmpty() && colors.all { it == Color.WHITE })

            val drawn = mutableListOf<String>()
            val textCanvas = object : Canvas() {
                override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
                    drawn += text
                }
            }
            val quality = PlaybackIconButton(activity, "quality").apply {
                text = "清晰度"
                badgeValue = "1080P"
            }
            quality.layout(0, 0, 100, 56)
            quality.draw(textCanvas)
            assertEquals(listOf("1080P", "清晰度"), drawn)

            val browser = ContinuousCatalogView(
                activity,
                5,
                View(activity).apply { id = View.generateViewId() },
                { _, reused -> reused ?: TextView(activity) },
                {}, {}, { _, _ -> }, {},
            )
            val titleView = browser.getChildAt(0) as TextView
            assertEquals(TvStyle.text, titleView.currentTextColor)
            browser.close()
        } finally {
            TvStyle.select(activity, TvStyle.themes.first())
            controller.pause().stop().destroy()
        }
    }

    @Test fun allSixPalettesMeetWcagContrastAcrossAccentAndVideoOverlays() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            assertEquals(6, TvStyle.themes.size)
            val darkScrim = Color.rgb(11, 15, 21)
            for (palette in TvStyle.themes) {
                TvStyle.select(activity, palette)
                val tag = palette.id

                // 1. Core palette tokens
                assertTrue("$tag onAccent/accent", contrast(palette.onAccent, palette.accent) >= 4.5)
                assertTrue("$tag text/bg", contrast(palette.text, palette.background) >= 4.5)
                assertTrue("$tag text/surface", contrast(palette.text, palette.surface) >= 4.5)
                assertTrue("$tag text/raised", contrast(palette.text, palette.raised) >= 4.5)
                assertTrue("$tag muted/surface", contrast(palette.muted, palette.surface) >= 4.5)
                assertTrue("$tag muted/raised", contrast(palette.muted, palette.raised) >= 4.5)
                assertTrue("$tag accent/surface", contrast(palette.accent, palette.surface) >= 4.5)
                assertTrue("$tag accent/raised", contrast(palette.accent, palette.raised) >= 4.5)

                // 2. TvVisual.button (unfocused & focused primary)
                val primaryBtn = TvVisual.button(activity, "确认", primaryAction = true)
                assertTrue("$tag TvVisual.button unfocused", contrast(primaryBtn.currentTextColor, palette.raised) >= 4.5)
                activity.setContentView(primaryBtn)
                assertTrue(primaryBtn.requestFocus())
                assertEquals("$tag TvVisual.button focused", palette.onAccent, primaryBtn.currentTextColor)
                assertTrue("$tag TvVisual.button focused CR", contrast(primaryBtn.currentTextColor, palette.accent) >= 4.5)

                // 3. CatalogShell focused tab & focused utility button
                val shell = CatalogShell(activity) {}
                activity.setContentView(shell)
                shell.navigation[0].requestFocus()
                assertEquals("$tag CatalogShell tab", palette.onAccent, shell.navigation[0].currentTextColor)
                assertTrue("$tag CatalogShell tab CR", contrast(shell.navigation[0].currentTextColor, palette.accent) >= 4.5)
                assertTrue(shell.focusSearchUtility())
                val searchUtil = shell.findFocus() as TextView
                assertEquals("$tag CatalogShell utility", palette.onAccent, searchUtil.currentTextColor)
                assertTrue("$tag CatalogShell utility CR", contrast(searchUtil.currentTextColor, palette.accent) >= 4.5)

                // 4. HomeSpotlight badges & focused CTA
                val spotlight = HomeSpotlight(activity, Series("s1", "精选短剧"), "第 2 集", true, { _, _ -> }) {}
                activity.setContentView(spotlight)
                val heroBadge = views(spotlight).filterIsInstance<TextView>().single { it.text.toString() == "正在追 · 继续观看" }
                val resumeBadge = views(spotlight).filterIsInstance<TextView>().single { it.text.toString() == "续播" }
                assertEquals("$tag heroBadge", palette.onAccent, heroBadge.currentTextColor)
                assertEquals("$tag resumeBadge", palette.onAccent, resumeBadge.currentTextColor)
                assertTrue("$tag heroBadge CR", contrast(heroBadge.currentTextColor, palette.accent) >= 4.5)
                spotlight.play.requestFocus()
                assertEquals("$tag spotlight.play focused", palette.onAccent, spotlight.play.currentTextColor)
                assertTrue("$tag spotlight.play CR", contrast(spotlight.play.currentTextColor, palette.accent) >= 4.5)

                // 5. TvSearchPanel primary & focused actions
                val upper = TextView(activity).apply { id = View.generateViewId() }
                val searchPanel = TvSearchPanel(activity, "", emptyList(), upper, { emptyList() }, {})
                try {
                    activity.setContentView(searchPanel)
                    assertEquals("$tag searchButton", palette.onAccent, searchPanel.searchButton.currentTextColor)
                    assertTrue("$tag searchButton CR", contrast(searchPanel.searchButton.currentTextColor, palette.accent) >= 4.5)
                    val keyBtn = searchPanel.entry() as TextView
                    keyBtn.requestFocus()
                    assertEquals("$tag search key focused", palette.onAccent, keyBtn.currentTextColor)
                    assertTrue("$tag search key CR", contrast(keyBtn.currentTextColor, palette.accent) >= 4.5)
                } finally {
                    searchPanel.suggestions.close()
                }

                // 6. RelatedWorksView (online, upcoming unlocked, upcoming "✓ 已预约" locked)
                val related = RelatedWorksView(
                    activity,
                    emptyList(),
                    { _, _ -> },
                    { work -> if (work.series.id == "r3") "✓ 已预约" else "预约" },
                    { _, _ -> },
                    {},
                )
                related.show(
                    listOf(
                        RelatedWork(Series("r1", "第一季"), "第1季", false),
                        RelatedWork(Series("r2", "第二季"), "第2季", true),
                        RelatedWork(Series("r3", "第三季"), "第3季", true),
                    ),
                )
                views(related).filterIsInstance<TextView>().filter { it.text.isNotBlank() }.forEach { tv ->
                    assertTrue(
                        "$tag RelatedWorksView '${tv.text}' on surface",
                        contrast(tv.currentTextColor, palette.surface) >= 4.5,
                    )
                    assertTrue(
                        "$tag RelatedWorksView '${tv.text}' on raised",
                        contrast(tv.currentTextColor, palette.raised) >= 4.5,
                    )
                }

                // 7. HomeFeedScreen.status over dark scrim
                val dummyBackend = object : FeedBackend {
                    override fun catalog(category: DramaCategory, page: Int) = CatalogPage(emptyList(), false)
                    override fun detail(series: Series) = Detail(series, listOf("e1"))
                    override fun prepare(detail: Detail): TrialClip = error("unused")
                    override fun close() = Unit
                }
                val dummyPlayback = object : TrialPlayback {
                    override val view = View(activity)
                    override var status: ((TrialStatus) -> Unit)? = null
                    override fun load(clip: TrialClip, position: Long, autoplay: Boolean) = Unit
                    override fun pause() = Unit
                    override fun resume() = Unit
                    override fun restart() = Unit
                    override fun position() = 0L
                    override fun clear() = Unit
                    override fun release() = Unit
                }
                val feed = HomeFeedScreen(
                    activity,
                    DramaFeedState(),
                    listOf(TextView(activity).apply { id = View.generateViewId() }),
                    {},
                    { _, _ -> },
                    { "收藏" },
                    dummyBackend,
                    dummyPlayback,
                    autoPreview = false,
                )
                try {
                    val statusField = HomeFeedScreen::class.java.getDeclaredField("status").apply { isAccessible = true }
                    val statusView = statusField.get(feed) as TextView
                    val compositedStatusBg = ColorUtils.compositeColors(Color.argb(215, 11, 15, 21), palette.surface)
                    assertTrue(
                        "$tag HomeFeedScreen.status",
                        contrast(statusView.currentTextColor, compositedStatusBg) >= 4.5,
                    )
                } finally {
                    feed.close()
                }

                // 8. EpisodeSelectorView(transparent = true) over dark video scrim
                val selector = EpisodeSelectorView(
                    activity,
                    count = 25,
                    current = 0,
                    group = 0,
                    lastWatched = 1,
                    lastCompleted = false,
                    onGroup = {},
                    onJump = { _, _ -> },
                    onSelect = {},
                    transparent = true,
                )
                views(selector).filterIsInstance<TextView>().filter { it.text.isNotBlank() }.forEach { tv ->
                    assertTrue(
                        "$tag EpisodeSelectorView(transparent) '${tv.text}'",
                        contrast(tv.currentTextColor, darkScrim) >= 4.5,
                    )
                }

                // 9. PlaybackIconButton focused (theme accent) & unfocused (dark scrim)
                val control = PlaybackIconButton(activity, "quality").apply {
                    text = "清晰度"
                    badgeValue = "1080P"
                }
                control.layout(0, 0, 100, 56)
                val unfocusedColors = mutableListOf<Int>()
                control.draw(object : Canvas() {
                    override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
                        unfocusedColors += paint.color
                    }
                })
                assertTrue("$tag PlaybackIconButton unfocused", unfocusedColors.isNotEmpty() && unfocusedColors.all {
                    contrast(it, darkScrim) >= 4.5
                })
                activity.setContentView(control)
                control.layout(0, 0, 100, 56)
                assertTrue(control.requestFocus())
                val focusedBg = control.background as GradientDrawable
                assertEquals("$tag PlaybackIconButton uses theme accent", palette.accent, focusedBg.color!!.defaultColor)
                val focusedColors = mutableListOf<Int>()
                control.draw(object : Canvas() {
                    override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
                        focusedColors += paint.color
                    }
                })
                assertTrue("$tag PlaybackIconButton focused", focusedColors.isNotEmpty() && focusedColors.all {
                    it == palette.onAccent && contrast(it, palette.accent) >= 4.5
                })
            }
        } finally {
            TvStyle.select(activity, TvStyle.themes.first())
            controller.pause().stop().destroy()
        }
    }

    @Test fun playbackIconButtonFitsCaptionWithoutOverlapUnderCompactHeightAndLargeFont() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            val scaledConfig = Configuration(activity.resources.configuration).apply { fontScale = 1.4f }
            val scaledContext = activity.createConfigurationContext(scaledConfig)
            data class DrawRecord(val text: String, val y: Float, val width: Float, val textSize: Float)

            val quality = PlaybackIconButton(scaledContext, "quality").apply {
                text = "清晰度"
                badgeValue = "1080P"
            }
            quality.layout(0, 0, 60, 44)
            val qualityDraws = mutableListOf<DrawRecord>()
            quality.draw(object : Canvas() {
                override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
                    qualityDraws += DrawRecord(text, y, paint.measureText(text), paint.textSize)
                }
            })
            assertEquals(2, qualityDraws.size)
            assertTrue("Value fits width", qualityDraws[0].width <= quality.width)
            assertTrue("Caption fits width", qualityDraws[1].width <= quality.width)
            assertTrue("Value stays above caption", qualityDraws[0].y < qualityDraws[1].y - qualityDraws[1].textSize * 0.5f)

            val episodes = PlaybackIconButton(scaledContext, "episodes").apply { text = "选集" }
            episodes.layout(0, 0, 56, 44)
            val iconDraws = mutableListOf<DrawRecord>()
            episodes.draw(object : Canvas() {
                override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
                    iconDraws += DrawRecord(text, y, paint.measureText(text), paint.textSize)
                }
            })
            val glyphField = PlaybackIconButton::class.java.getDeclaredField("cachedGlyph").apply { isAccessible = true }
            val glyph = glyphField.get(episodes) as TvGlyph
            assertEquals(1, iconDraws.size)
            assertTrue("Icon stays inside top", glyph.bounds.top >= 0)
            assertTrue(
                "Icon stays above caption",
                glyph.bounds.bottom <= iconDraws[0].y - iconDraws[0].textSize * 0.5f,
            )
            assertTrue("Icon caption fits width", iconDraws[0].width <= episodes.width)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "w640dp-h360dp-land-mdpi")
    fun homeSpotlightCompactHeightDoesNotClipCardsAndReportsCtaFocus() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val items = (1..5).map {
            HomeSpotlight.HeroItem(Series("$it", "精选短剧标题第 $it 部"), "热播第 $it 名", resume = it == 1)
        }
        val focusedTags = mutableListOf<String>()
        val spotlight = HomeSpotlight(
            activity,
            items,
            { _, _ -> },
            { _, _ -> },
            onComment = { _, _ -> },
        ).apply { onCardFocused = { focusedTags += it } }
        try {
            activity.setContentView(spotlight)
            spotlight.measure(
                View.MeasureSpec.makeMeasureSpec(596, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(spotlight.minimumHeight, View.MeasureSpec.EXACTLY),
            )
            spotlight.layout(0, 0, 596, spotlight.measuredHeight)
            for (idx in 0 until 5) {
                val card = spotlight.cardByTag("home:spotlight:card:$idx")!!
                val rect = boundsIn(card, spotlight)
                assertTrue("Card $idx top clipped: ${rect.top}", rect.top >= 0)
                assertTrue("Card $idx bottom clipped: ${rect.bottom} > ${spotlight.height}", rect.bottom <= spotlight.height)
            }
            val comment = spotlight.cardByTag("home:spotlight:comment")!!
            spotlight.play.requestFocus()
            spotlight.detail.requestFocus()
            comment.requestFocus()
            assertEquals(
                listOf("home:spotlight:play", "home:spotlight:detail", "home:spotlight:comment"),
                focusedTags,
            )
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "w480dp-h270dp-land-mdpi")
    fun homeSpotlightElderScalePreventsLeftRailAndRightOverlayOverlap() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val items = (1..5).map {
            HomeSpotlight.HeroItem(Series("$it", "老人模式超长剧名测试第 $it 部"), "热播推荐", resume = it == 1)
        }
        val spotlight = HomeSpotlight(
            activity,
            items,
            { _, _ -> },
            { _, _ -> },
            onComment = { _, _ -> },
        )
        try {
            activity.setContentView(spotlight)
            spotlight.measure(
                View.MeasureSpec.makeMeasureSpec(436, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(spotlight.minimumHeight, View.MeasureSpec.EXACTLY),
            )
            spotlight.layout(0, 0, 436, spotlight.measuredHeight)
            val card0 = boundsIn(spotlight.cardByTag("home:spotlight:card:0")!!, spotlight)
            val card4 = boundsIn(spotlight.cardByTag("home:spotlight:card:4")!!, spotlight)
            assertTrue("Top card visible", card0.top >= 0)
            assertTrue("Bottom card visible", card4.bottom <= spotlight.height)
            val playRect = boundsIn(spotlight.play, spotlight)
            val detailRect = boundsIn(spotlight.detail, spotlight)
            val commentRect = boundsIn(spotlight.cardByTag("home:spotlight:comment")!!, spotlight)
            assertTrue("Left rail must not overlap CTA play: ${card0.right} > ${playRect.left}", card0.right <= playRect.left)
            assertTrue("Play fits inside stage", playRect.right <= spotlight.width)
            assertTrue("Detail fits inside stage", detailRect.right <= spotlight.width)
            assertTrue("Comment fits inside stage", commentRect.right <= spotlight.width)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun contrast(foreground: Int, background: Int): Double {
        val opaqueBg = Color.rgb(Color.red(background), Color.green(background), Color.blue(background))
        val opaqueFg = if (Color.alpha(foreground) < 255) {
            ColorUtils.compositeColors(foreground, opaqueBg)
        } else foreground
        return ColorUtils.calculateContrast(opaqueFg, opaqueBg)
    }

    private fun boundsIn(view: View, ancestor: View): Rect {
        var x = 0
        var y = 0
        var cur: View? = view
        while (cur != null && cur !== ancestor) {
            x += cur.left
            y += cur.top
            cur = cur.parent as? View
        }
        return Rect(x, y, x + view.width, y + view.height)
    }

    private fun views(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(views(view.getChildAt(index)))
    }
}
