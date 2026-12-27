package com.hongguotv.nativeapp

import android.app.Activity
import android.graphics.Color
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [21, 26], qualifiers = "w960dp-h540dp-land-mdpi")
class CatalogShellTest {
    @Test fun upAtContentTopReturnsToSelectedChannelAndDownRestoresPosition() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        var navigated = -1
        val shell = CatalogShell(controller.get()) { navigated = it }
        try {
            controller.get().setContentView(shell)
            shell.select(2)
            val content = TextView(controller.get()).apply {
                isFocusable = true
                id = View.generateViewId()
                nextFocusUpId = id
            }
            shell.body.addView(content)
            shell.measure(
                View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY),
            )
            shell.layout(0, 0, 960, 540)
            content.requestFocus()
            fun key(code: Int) { shell.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)) }
            key(KeyEvent.KEYCODE_DPAD_UP)
            assertTrue(shell.navigation[2].hasFocus())
            key(KeyEvent.KEYCODE_DPAD_DOWN)
            assertTrue(content.hasFocus())
            key(KeyEvent.KEYCODE_DPAD_UP)
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            assertEquals(-1, navigated)
        } finally { controller.pause().stop().destroy() }
    }

    @Test
    @Config(qualifiers = "w640dp-h360dp-land-mdpi")
    fun compactHeaderKeepsChannelAndUtilityBarVisible() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val shell = CatalogShell(controller.get()) {}
        try {
            controller.get().setContentView(shell)
            shell.measure(
                View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
            )
            shell.layout(0, 0, 640, 360)
            val recommend = shell.navigation[0]
            assertTrue(recommend.bottom <= 360)
            recommend.requestFocus()
            shell.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
            val focused = shell.findFocus() as TextView
            assertEquals("扫码", focused.text.toString())
            val focusedLoc = IntArray(2)
            val recLoc = IntArray(2)
            focused.getLocationInWindow(focusedLoc)
            recommend.getLocationInWindow(recLoc)
            assertTrue(focusedLoc[1] + focused.height <= recLoc[1])
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun utilityBarScanAndSearchWorkWithoutBreakingSelection() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        var anchor: View? = null
        var navigated = -1
        val shell = CatalogShell(controller.get(), phone = { anchor = it }) { navigated = it }
        try {
            controller.get().setContentView(shell)
            shell.select(7)
            shell.navigation[0].requestFocus()
            shell.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
            val scan = shell.findFocus() as TextView
            assertEquals("扫码", scan.text.toString())
            scan.performClick()
            assertSame(scan, anchor)
            assertEquals(-1, navigated)
            assertTrue(shell.navigation[7].isSelected)
            shell.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
            assertEquals("搜剧", (shell.findFocus() as TextView).text.toString())
            shell.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
            assertTrue(shell.navigation[7].hasFocus())
            // 在观看历史(4)页时，点击「在追」频道应能切回收藏(3)页。
            shell.select(4)
            shell.navigation[3].performClick()
            assertEquals(3, navigated)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun switchingBodyPreservesNavigationIdentityFocusAndSharedSelectionStyle() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        var selected = -1
        val shell = CatalogShell(activity.get()) { selected = it }
        try {
            activity.get().setContentView(shell)
            shell.body.addView(TextView(activity.get()).apply { text = "首页内容" })
            val top = shell.getChildAt(0)
            assertNotSame("Discovery and search remain independent destinations", shell.navigation[1], shell.navigation[7])
            assertEquals("找剧", shell.navigation[1].text.toString())
            assertEquals("搜索", shell.navigation[7].text.toString())
            val tab = shell.navigation[2]
            val ids = shell.navigation.map { it.id }
            tab.requestFocus(); tab.performClick()
            assertEquals(2, selected)
            shell.clearBody(); shell.select(2)
            shell.body.addView(TextView(activity.get()).apply { text = "排行榜内容" })
            assertSame(top, shell.getChildAt(0))
            assertSame(tab, shell.navigation[2])
            assertEquals(ids, shell.navigation.map { it.id })
            assertTrue(tab.hasFocus())
            assertTrue(tab.isSelected)
            assertEquals(TvStyle.onAccent, tab.currentTextColor)
            assertTrue(ColorUtils.calculateContrast(tab.currentTextColor, TvStyle.accent) >= 4.5)
            assertFalse(shell.navigation[0].isSelected)
        } finally { activity.pause().stop().destroy() }
    }
}
