// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal interface HandlesHorizontalKeys

/**
 * 复刻哔哩哔哩 TV 端（云视听小电视）顶部双行导航壳层：
 * 第 1 行：左侧快捷工具（扫码 / 搜索 / 历史 / 在追 / 设置），右侧实时时钟 + 品牌标识；
 * 第 2 行：横向频道导航栏（推荐 / 随心看 / 找剧 / 搜索 / 排行榜 / 在追 / 设置），带招牌粉色底条指示。
 */
internal class CatalogShell(
    context: Context,
    private val phone: (View) -> Unit = {},
    private val navigate: (Int) -> Unit,
) : LinearLayout(context) {
    val body = LinearLayout(context).apply { orientation = VERTICAL }
    private val header = LinearLayout(context).apply { orientation = VERTICAL }
    private val utilityRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val channelRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val channelScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        isFocusable = false
        clipToPadding = false
    }

    // 频道栏顺序贴近云视听小电视：推荐置首，搜索与在追高亮易达。
    private val destinations = listOf(
        0 to "推荐",
        8 to "随心看",
        1 to "找剧",
        7 to "搜索",
        2 to "排行榜",
        3 to "在追",
        6 to "设置",
    )
    private val buttons = mutableListOf<TextView>()
    private val utilityButtons = mutableListOf<TextView>()
    private var remembered: View? = null
    private var selectedDestination = 0
    private var exactDestination = 0
    private val clockView: TextView
    private val clockHandler = Handler(Looper.getMainLooper())
    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val clockTick = object : Runnable {
        override fun run() {
            updateClock()
            clockHandler.postDelayed(this, 30_000L)
        }
    }

    val navigation: List<TextView>
        get() = (0..8).map { index ->
            val mapped = if (index in 3..5) 3 else index
            buttons[destinations.indexOfFirst { it.first == mapped }]
        }

    val hasNavigationFocus: Boolean get() = header.hasFocus()

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun updateClock() {
        clockView.text = clockFormat.format(Date())
    }

    /** 频道 Tab 专属可复用背景：焦点/选中变化仅刷新绘制，不重新分配对象或触发整页重排。 */
    private inner class ChannelTabBackground(
        var focused: Boolean,
        var selected: Boolean,
    ) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val drawRect = RectF()

        fun update(nextFocused: Boolean, nextSelected: Boolean) {
            if (focused == nextFocused && selected == nextSelected) return
            focused = nextFocused
            selected = nextSelected
            invalidateSelf()
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val d = resources.displayMetrics.density
            if (focused) {
                drawRect.set(b.left + d, b.top + d, b.right - d, b.bottom - d)
                paint.color = TvStyle.accent
                canvas.drawRoundRect(drawRect, 18 * d, 18 * d, paint)
                strokePaint.color = TvStyle.text
                strokePaint.strokeWidth = 2f * d
                canvas.drawRoundRect(drawRect, 18 * d, 18 * d, strokePaint)
            } else if (selected) {
                val barW = minOf(b.width() * 0.56f, 34f * d)
                val barH = 3.2f * d
                val cx = b.exactCenterX()
                val bottom = b.bottom - 2f * d
                paint.color = TvStyle.accent
                drawRect.set(cx - barW / 2f, bottom - barH, cx + barW / 2f, bottom)
                canvas.drawRoundRect(drawRect, barH / 2f, barH / 2f, paint)
            }
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }

    init {
        val compact = resources.configuration.screenHeightDp < 480
        orientation = VERTICAL
        setBackgroundColor(TvStyle.background)

        header.setPadding(dp(22), dp(if (compact) 3 else 4), dp(22), dp(1))
        header.setBackgroundColor(TvStyle.background)

        // ===== 第 1 行：顶部工具栏（左侧快捷入口 + 右侧时钟与小电视品牌）=====
        val utilityItems = listOf(
            Triple(9, "扫码", false),
            Triple(7, "搜剧", true),
            Triple(15, "历史", false),
            Triple(3, "我的", false),
        )
        utilityItems.forEach { (kind, labelText, emphasize) ->
            val btn = TextView(context).apply {
                id = View.generateViewId()
                text = labelText
                contentDescription = if (kind == 9) "手机扫码控制" else labelText
                textSize = if (compact) 11f else 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                isFocusable = true
                isClickable = true
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(if (compact) 3 else 4), dp(12), dp(if (compact) 3 else 4))
                compoundDrawablePadding = dp(5)
                setCompoundDrawablesWithIntrinsicBounds(
                    TvGlyph(kind, dp(if (compact) 13 else 15), TvStyle.text),
                    null,
                    null,
                    null,
                )
                setOnFocusChangeListener { _, _ -> paintUtility(this, emphasize) }
                setOnClickListener {
                    when (kind) {
                        9 -> phone(this)
                        7 -> if (exactDestination != 7) navigate(7) else restoreContent()
                        15 -> if (exactDestination != 4) navigate(4) else restoreContent()
                        3 -> if (exactDestination != 3) navigate(3) else restoreContent()
                    }
                }
                paintUtility(this, emphasize)
            }
            utilityButtons += btn
            utilityRow.addView(
                btn,
                LayoutParams(-2, dp(if (compact) 25 else 28)).apply {
                    rightMargin = dp(8)
                },
            )
        }

        // 右侧弹性留白 + 实时时钟 + 品牌标识
        utilityRow.addView(View(context), LayoutParams(0, 1, 1f))
        clockView = TextView(context).apply {
            textSize = if (compact) 13f else 15f
            setTextColor(TvStyle.text)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
        }
        updateClock()
        utilityRow.addView(clockView, LayoutParams(-2, -2))
        utilityRow.addView(
            View(context).apply { setBackgroundColor(TvStyle.outline) },
            LayoutParams(dp(1), dp(14)).apply {
                leftMargin = dp(10)
                rightMargin = dp(10)
            },
        )
        val brandBox = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val brandIcon = View(context).apply {
            background = TvGlyph(16, dp(if (compact) 18 else 22), TvStyle.accent)
        }
        brandBox.addView(
            brandIcon,
            LayoutParams(dp(if (compact) 18 else 22), dp(if (compact) 18 else 22)).apply {
                rightMargin = dp(6)
            },
        )
        val brandTextCol = LinearLayout(context).apply { orientation = VERTICAL }
        brandTextCol.addView(
            TextView(context).apply {
                text = "红果短剧TV"
                textSize = if (compact) 13f else 15f
                setTextColor(TvStyle.text)
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
            },
        )
        if (!compact) {
            brandTextCol.addView(
                TextView(context).apply {
                    text = "小电视无广告版"
                    textSize = 9.5f
                    setTextColor(TvStyle.muted)
                    includeFontPadding = false
                },
            )
        }
        brandBox.addView(brandTextCol)
        utilityRow.addView(brandBox, LayoutParams(-2, -2))
        header.addView(utilityRow, LayoutParams(-1, -2).apply { bottomMargin = dp(2) })

        // ===== 第 2 行：横向频道导航栏 =====
        destinations.forEach { (index, labelText) ->
            val button = TextView(context).apply {
                id = View.generateViewId()
                text = labelText
                textSize = if (compact) 13.5f else 15.5f
                // 固定字重避免焦点切换引起宽度抖动和整页重排。
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                isFocusable = true
                isClickable = true
                gravity = Gravity.CENTER
                setPadding(dp(13), dp(if (compact) 3 else 4), dp(13), dp(if (compact) 5 else 7))
                isSelected = index == selectedDestination
                background = ChannelTabBackground(false, isSelected)
                setOnFocusChangeListener { _, _ -> paintNavigation(this) }
                setOnClickListener {
                    if (index != exactDestination) navigate(index) else restoreContent()
                }
                paintNavigation(this)
            }
            buttons += button
            channelRow.addView(
                button,
                LayoutParams(-2, dp(if (compact) 28 else 33)).apply {
                    rightMargin = dp(6)
                },
            )
        }
        channelScroll.addView(channelRow, FrameLayout.LayoutParams(-2, -2))
        header.addView(channelScroll, LayoutParams(-1, -2))
        addView(header, LayoutParams(-1, -2))

        body.setPadding(dp(22), dp(2), dp(22), dp(if (compact) 4 else 6))
        addView(body, LayoutParams(-1, 0, 1f))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        clockHandler.removeCallbacks(clockTick)
        clockHandler.post(clockTick)
    }

    override fun onDetachedFromWindow() {
        clockHandler.removeCallbacks(clockTick)
        super.onDetachedFromWindow()
    }

    private fun paintUtility(button: TextView, emphasize: Boolean) {
        val focused = button.hasFocus()
        val fill = when {
            focused -> TvStyle.accent
            emphasize -> ColorUtils.setAlphaComponent(TvStyle.accent, 42)
            else -> TvStyle.surface
        }
        val border = when {
            focused -> TvStyle.text
            emphasize -> TvStyle.accent
            else -> TvStyle.outline
        }
        val ink = if (focused) TvStyle.onAccent else if (emphasize) TvStyle.text else TvStyle.muted
        button.background = TvStyle.shape(context, fill, border, radius = 16, borderWidthDp = if (focused) 2 else 1)
        button.setTextColor(ink)
        (button.compoundDrawables[0] as? TvGlyph)?.let {
            it.ink = if (focused) TvStyle.onAccent else if (emphasize) TvStyle.accent else TvStyle.muted
            it.invalidateSelf()
        }
    }

    private fun paintNavigation(button: TextView) {
        val focused = button.hasFocus()
        val selected = button.isSelected
        val bg = button.background as? ChannelTabBackground
        if (bg != null) bg.update(focused, selected)
        else button.background = ChannelTabBackground(focused, selected)
        val ink = when {
            focused -> TvStyle.onAccent
            selected -> TvStyle.text
            else -> TvStyle.muted
        }
        if (button.currentTextColor != ink) button.setTextColor(ink)
    }

    fun select(index: Int) {
        exactDestination = index
        selectedDestination = if (index in 3..5) 3 else index
        buttons.forEachIndexed { i, button ->
            button.isSelected = destinations[i].first == selectedDestination
            paintNavigation(button)
        }
    }

    fun clearBody() {
        remembered = null
        body.removeAllViews()
    }

    private fun inContent(view: View?): Boolean {
        var current = view
        while (current != null) {
            if (current === body) return true
            current = current.parent as? View
        }
        return false
    }

    override fun requestChildFocus(child: View, focused: View) {
        if (inContent(focused)) remembered = focused
        super.requestChildFocus(child, focused)
    }

    fun restoreContent(): Boolean {
        val previous = remembered
        if (previous != null && inContent(previous) && previous.isEnabled && previous.isShown &&
            previous.isFocusable && previous.requestFocus()
        ) return true
        return body.getFocusables(FOCUS_FORWARD).any {
            it !== previous && it.isEnabled && it.isShown && it.isFocusable && it.requestFocus()
        }
    }

    fun focusSearchUtility(): Boolean = utilityButtons.getOrNull(1)?.requestFocus() == true

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val focused = findFocus()
        val utilIndex = utilityButtons.indexOf(focused)
        if (utilIndex >= 0 && event.keyCode in listOf(
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
            )
        ) {
            if (event.action == KeyEvent.ACTION_DOWN) when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> utilityButtons[(utilIndex - 1).coerceAtLeast(0)].requestFocus()
                KeyEvent.KEYCODE_DPAD_RIGHT -> utilityButtons[(utilIndex + 1).coerceAtMost(utilityButtons.lastIndex)].requestFocus()
                KeyEvent.KEYCODE_DPAD_DOWN -> navigation[selectedDestination].requestFocus()
                KeyEvent.KEYCODE_DPAD_UP -> Unit
            }
            return true
        }

        val tabIndex = buttons.indexOf(focused)
        if (tabIndex >= 0 && event.keyCode in listOf(
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
            )
        ) {
            if (event.action == KeyEvent.ACTION_DOWN) when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> buttons[(tabIndex - 1).coerceAtLeast(0)].requestFocus()
                KeyEvent.KEYCODE_DPAD_RIGHT -> buttons[(tabIndex + 1).coerceAtMost(buttons.lastIndex)].requestFocus()
                KeyEvent.KEYCODE_DPAD_UP -> utilityButtons[tabIndex.coerceIn(0, utilityButtons.lastIndex)].requestFocus()
                KeyEvent.KEYCODE_DPAD_DOWN -> restoreContent()
            }
            return true
        }

        // 内容区上下键优先在内容内部寻找，到顶后直达当前频道栏。
        val vertical = event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN
        if (event.action == KeyEvent.ACTION_DOWN && vertical && inContent(focused) &&
            focused !is android.widget.AbsListView
        ) {
            val direction = if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) FOCUS_UP else FOCUS_DOWN
            val next = focused?.focusSearch(direction)
            if (next == null || next === focused || !inContent(next)) {
                val contentTarget = android.view.FocusFinder.getInstance()
                    .findNextFocus(body, focused, direction)
                    ?.takeIf { it !== focused && inContent(it) }
                if (contentTarget != null) contentTarget.requestFocus()
                else if (direction == FOCUS_UP) navigation[selectedDestination].requestFocus()
                return true
            }
        }
        val handled = super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN && vertical && inContent(focused) && !inContent(findFocus())) {
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                navigation[selectedDestination].requestFocus()
            } else {
                focused?.requestFocus()
            }
            return true
        }
        return handled
    }
}
