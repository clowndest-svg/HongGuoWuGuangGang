// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.hongguotv.core.Series

/**
 * 复刻哔哩哔哩 TV 端（云视听小电视）首页全幅精选舞台：
 * - 右侧与背景为全幅剧集大图 + 电影级左暗右亮与底部渐变遮罩；
 * - 左侧为最多 5 张竖排精选预览卡（左缩略图 + 右标题/标签），焦点卡带白框与粉紫渐变高亮，上下切卡实时切换右侧大图；
 * - 右下角悬浮毛玻璃胶囊按钮「看全集」「详情」「评论」，按右键直达。
 */
internal class HomeSpotlight(
    context: Context,
    items: List<HeroItem>,
    private val cover: (ImageView, String) -> Unit,
    private val openSeries: (Series, Boolean) -> Unit,
    private val onComment: ((Series, View) -> Unit)? = null,
    private val onHighlight: ((Series, String) -> Unit)? = null,
) : FrameLayout(context) {
    data class HeroItem(
        val series: Series,
        val status: String,
        val resume: Boolean = false,
    )

    constructor(
        context: Context,
        series: Series,
        status: String,
        resume: Boolean,
        cover: (ImageView, String) -> Unit,
        open: (Boolean) -> Unit,
    ) : this(
        context,
        listOf(HeroItem(series, status, resume)),
        cover,
        { _, r -> open(r) },
    )

    private val entries: List<HeroItem> = items.take(5)
    private var activeIndex = -1
    private var renderedBackdropUrl = ""
    private var pendingBackdropTask: Runnable? = null
    private val cardViews = mutableListOf<LinearLayout>()
    private val cardVisualStates = IntArray(5) { -1 }
    private val cardTitles = mutableListOf<TextView>()
    private val cardSubtitles = mutableListOf<TextView>()
    private val cardIndicators = mutableListOf<View>()
    private val leftRail: LinearLayout
    private val rightOverlay: LinearLayout
    private val backdrop: ImageView
    private val heroBadge: TextView
    private val heroTitle: TextView
    private val heroDesc: TextView
    val play: TextView
    val detail: TextView
    private val commentBtn: TextView?
    var onCardFocused: ((String) -> Unit)? = null

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    /** 左侧深色遮罩 + 底部压暗渐变，确保左侧 5 卡片与右下角「看全集」按钮在任意海报上都清晰可读。 */
    private inner class CinematicScrimView(context: Context) : View(context) {
        private val horizPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val vertPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w <= 0 || h <= 0) return
            horizPaint.shader = LinearGradient(
                0f, 0f, w.toFloat(), 0f,
                intArrayOf(
                    Color.argb(246, 15, 17, 26),
                    Color.argb(232, 17, 20, 32),
                    Color.argb(138, 17, 20, 32),
                    Color.argb(28, 15, 17, 26),
                    Color.argb(60, 15, 17, 26),
                ),
                floatArrayOf(0f, 0.34f, 0.54f, 0.78f, 1f),
                Shader.TileMode.CLAMP,
            )
            vertPaint.shader = LinearGradient(
                0f, h * 0.42f, 0f, h.toFloat(),
                intArrayOf(Color.TRANSPARENT, Color.argb(215, 13, 15, 23)),
                null,
                Shader.TileMode.CLAMP,
            )
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), horizPaint)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), vertPaint)
        }
    }

    init {
        val compact = resources.configuration.screenHeightDp < 480
        val usableWidthDp = (resources.displayMetrics.widthPixels / resources.displayMetrics.density) - 44f
        val narrow = usableWidthDp < 560f
        val stageHeight = dp(if (compact) 232 else 308)
        minimumHeight = stageHeight
        layoutParams = LayoutParams(-1, stageHeight)
        background = TvStyle.shape(context, Color.parseColor("#131622"), TvStyle.outline, radius = 14, borderWidthDp = 1)
        clipToOutline = true

        // 1. 全幅背景海报图（标记为 backdrop，换卡时保留旧图无缝过渡并限制解码尺寸防止挤占低内存缓存）
        backdrop = ImageView(context).apply {
            tag = "artwork:backdrop"
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(backdrop, LayoutParams(-1, -1))

        // 2. 电影感双层渐变遮罩
        addView(CinematicScrimView(context), LayoutParams(-1, -1))

        // 3. 左右分栏前景层：左侧 5 卡片选片栏 + 右侧信息/CTA 区，避免老人大字缩放下左右重叠。
        val foreground = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        // 3a. 左侧 5 卡片竖排选片栏（精确复刻用户电视实拍图左侧栏）
        val initialUsablePx = (resources.displayMetrics.widthPixels - dp(44)).coerceAtLeast(dp(320))
        val railWidth = (initialUsablePx * 0.37f).toInt().coerceIn(
            minOf(dp(168), (initialUsablePx * 0.42f).toInt()),
            minOf(dp(350), (initialUsablePx * 0.42f).toInt()),
        )
        val railPadV = dp(if (compact) 6 else 10)
        val cardGap = dp(if (compact) 3 else 5)
        val cardPadV = dp(if (compact) 3 else 5)
        leftRail = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(if (narrow) 8 else 12), railPadV, dp(if (narrow) 6 else 8), railPadV)
        }
        val cardHeight = if (entries.size <= 1) {
            minOf(dp(78), stageHeight - railPadV * 2)
        } else {
            ((stageHeight - railPadV * 2 - cardGap * (entries.size - 1)) / entries.size)
                .coerceAtLeast(dp(28))
        }

        entries.forEachIndexed { idx, item ->
            val card = LinearLayout(context).apply {
                id = View.generateViewId()
                tag = "home:spotlight:card:$idx"
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isFocusableInTouchMode = false
                isClickable = true
                setPadding(dp(if (narrow) 5 else 6), cardPadV, dp(if (narrow) 6 else 10), cardPadV)
                contentDescription = "${item.series.title}，${item.status}"
            }
            val thumbW = dp(if (narrow) 44 else if (compact) 60 else 76)
            val thumbH = (cardHeight - cardPadV * 2).coerceIn(dp(24), dp(52))
            val thumbWrap = FrameLayout(context).apply {
                background = TvStyle.shape(context, Color.parseColor("#23283A"), radius = 6)
                clipToOutline = true
            }
            val thumb = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            thumbWrap.addView(thumb, LayoutParams(-1, -1))
            if (item.resume) {
                thumbWrap.addView(
                    TextView(context).apply {
                        text = "续播"
                        textSize = 8.5f
                        setTextColor(TvStyle.onAccent)
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(dp(4), dp(1), dp(4), dp(1))
                        background = TvStyle.shape(context, TvStyle.accent, radius = 4)
                        includeFontPadding = false
                    },
                    LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(2), dp(2), 0) },
                )
            }
            cover(thumb, item.series.cover)
            card.addView(thumbWrap, LinearLayout.LayoutParams(thumbW, thumbH).apply { rightMargin = dp(if (narrow) 6 else 9) })

            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val eqIcon = View(context).apply {
                background = TvGlyph(17, dp(12), TvStyle.onDarkAccent)
                // 使用 INVISIBLE 固定占位，切卡不触发 TextView 宽度重算与重排。
                visibility = if (idx == 0) VISIBLE else INVISIBLE
            }
            titleRow.addView(eqIcon, LinearLayout.LayoutParams(dp(12), dp(12)).apply { rightMargin = dp(4) })
            val titleView = TextView(context).apply {
                text = item.series.title
                textSize = if (compact) 11.5f else 12.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(Color.WHITE)
                maxLines = if (compact && entries.size >= 4) 1 else 2
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            titleRow.addView(titleView, LinearLayout.LayoutParams(0, -2, 1f))
            textCol.addView(titleRow, LinearLayout.LayoutParams(-1, -2))

            val subText = item.status.ifBlank { item.series.badge.ifBlank { item.series.tags.ifBlank { "热门短剧" } } }
            val subView = TextView(context).apply {
                text = subText
                textSize = if (compact) 9.5f else 10.5f
                setTextColor(Color.argb(200, 185, 194, 214))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            textCol.addView(subView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(if (compact) 1 else 2) })
            card.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f))

            card.setOnFocusChangeListener { _, focused ->
                if (focused) {
                    selectHero(idx, immediateBackdrop = false)
                    onCardFocused?.invoke("home:spotlight:card:$idx")
                }
                paintCards()
            }
            card.setOnClickListener {
                selectHero(idx, immediateBackdrop = true)
                openSeries(item.series, item.resume)
            }

            cardViews += card
            cardTitles += titleView
            cardSubtitles += subView
            cardIndicators += eqIcon
            leftRail.addView(
                card,
                LinearLayout.LayoutParams(-1, cardHeight).apply {
                    if (idx < entries.lastIndex) bottomMargin = cardGap
                },
            )
        }
        foreground.addView(leftRail, LinearLayout.LayoutParams(railWidth, -1))

        // 3b. 右下角剧集信息 + 毛玻璃胶囊按钮（复刻云视听「看全集」）
        rightOverlay = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END or Gravity.BOTTOM
            setPadding(
                dp(if (narrow) 10 else 20),
                dp(if (compact) 10 else 14),
                dp(if (narrow) 12 else 22),
                dp(if (compact) 10 else 18),
            )
        }
        heroBadge = TextView(context).apply {
            textSize = 11f
            setTextColor(TvStyle.onAccent)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = TvStyle.shape(context, TvStyle.accent, radius = 6)
            includeFontPadding = false
        }
        val maxCopyWidth = dp(if (compact) 280 else 420)
        heroTitle = TextView(context).apply {
            textSize = if (narrow) 17f else if (compact) 20f else 25f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            minLines = 1
            maxLines = 2
            maxWidth = maxCopyWidth
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.END
            setShadowLayer(6f, 0f, 2f, Color.argb(200, 0, 0, 0))
            includeFontPadding = false
        }
        heroDesc = TextView(context).apply {
            textSize = if (narrow) 11f else 12f
            setTextColor(Color.argb(225, 224, 229, 242))
            minLines = if (compact) 1 else 2
            maxLines = 2
            maxWidth = maxCopyWidth
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.END
            setShadowLayer(4f, 0f, 1f, Color.argb(180, 0, 0, 0))
            includeFontPadding = false
        }
        rightOverlay.addView(heroBadge, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(if (compact) 4 else 6) })
        rightOverlay.addView(heroTitle, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(4) })
        rightOverlay.addView(heroDesc, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(if (compact) 8 else 12) })

        val ctaRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
        }
        fun pillButton(label: String, primary: Boolean, tagName: String, click: () -> Unit): TextView =
            TextView(context).apply {
                id = View.generateViewId()
                tag = tagName
                text = label
                textSize = if (narrow) 11.5f else 13.5f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                isFocusable = true
                isFocusableInTouchMode = false
                isClickable = true
                gravity = Gravity.CENTER
                minHeight = dp(if (narrow) 32 else 38)
                setPadding(
                    dp(if (narrow) 10 else 18),
                    dp(if (narrow) 6 else 8),
                    dp(if (narrow) 10 else 18),
                    dp(if (narrow) 6 else 8),
                )
                fun paint(focused: Boolean) {
                    val bg = when {
                        focused -> TvStyle.shape(context, TvStyle.accent, Color.WHITE, radius = 20, borderWidthDp = 2)
                        primary -> TvStyle.shape(context, Color.argb(195, 34, 38, 54), Color.argb(115, 255, 255, 255), radius = 20, borderWidthDp = 1)
                        else -> TvStyle.shape(context, Color.argb(150, 22, 25, 36), Color.argb(72, 255, 255, 255), radius = 20, borderWidthDp = 1)
                    }
                    background = bg
                    setTextColor(if (focused) TvStyle.onAccent else Color.WHITE)
                }
                paint(false)
                setOnFocusChangeListener { _, focused ->
                    paint(focused)
                    if (focused) onCardFocused?.invoke(tagName)
                }
                setOnClickListener { click() }
            }

        play = pillButton("▶ 看全集", true, "home:spotlight:play") {
            entries.getOrNull(activeIndex)?.let { openSeries(it.series, it.resume) }
        }
        detail = pillButton("详情", false, "home:spotlight:detail") {
            entries.getOrNull(activeIndex)?.let { openSeries(it.series, false) }
        }
        commentBtn = if (onComment != null) {
            pillButton("评论", false, "home:spotlight:comment") {
                entries.getOrNull(activeIndex)?.let { onComment.invoke(it.series, commentBtn ?: play) }
            }
        } else null

        val ctaGap = dp(if (narrow) 6 else 10)
        ctaRow.addView(play, LinearLayout.LayoutParams(-2, -2))
        ctaRow.addView(detail, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = ctaGap })
        commentBtn?.let { ctaRow.addView(it, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = ctaGap }) }
        rightOverlay.addView(ctaRow, LinearLayout.LayoutParams(-2, -2))
        foreground.addView(rightOverlay, LinearLayout.LayoutParams(0, -1, 1f))
        addView(foreground, LayoutParams(-1, -1))

        // 建立 Hero 内部左右/上下焦点链路
        val ctas = listOfNotNull(play, detail, commentBtn)
        ctas.forEachIndexed { idx, btn ->
            btn.nextFocusLeftId = if (idx == 0) cardViews.firstOrNull()?.id ?: btn.id else ctas[idx - 1].id
            btn.nextFocusRightId = ctas.getOrNull(idx + 1)?.id ?: btn.id
        }
        cardViews.forEachIndexed { idx, card ->
            card.nextFocusRightId = play.id
            card.nextFocusLeftId = card.id
            if (idx > 0) card.nextFocusUpId = cardViews[idx - 1].id
            if (idx < cardViews.lastIndex) card.nextFocusDownId = cardViews[idx + 1].id
        }

        selectHero(0, immediateBackdrop = true)
        paintCards()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val specWidth = MeasureSpec.getSize(widthMeasureSpec)
        if (specWidth > 0) {
            val maxRail = minOf(dp(350), (specWidth * 0.42f).toInt())
            val minRail = minOf(dp(168), maxRail)
            val targetRail = (specWidth * 0.37f).toInt().coerceIn(minRail, maxRail)
            val lp = leftRail.layoutParams
            if (lp != null && lp.width != targetRail) {
                lp.width = targetRail
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onDetachedFromWindow() {
        pendingBackdropTask?.let(::removeCallbacks)
        pendingBackdropTask = null
        super.onDetachedFromWindow()
    }

    fun firstEntry(): View = cardViews.firstOrNull() ?: play

    /** 从下方货架按上键自然落回精选栏最底部的卡片，与空间位置严格一致。 */
    fun bottomEntry(): View = cardViews.lastOrNull() ?: play

    fun cardByTag(tagKey: String): View? {
        if (tagKey == "home:spotlight:play") return play
        if (tagKey == "home:spotlight:detail") return detail
        if (tagKey == "home:spotlight:comment") return commentBtn
        val idx = tagKey.removePrefix("home:spotlight:card:").toIntOrNull()
        return idx?.let { cardViews.getOrNull(it) }
    }

    fun wireVerticalNavigation(upId: Int, downId: Int) {
        cardViews.firstOrNull()?.nextFocusUpId = upId
        cardViews.lastOrNull()?.nextFocusDownId = downId
        for (btn in listOfNotNull(play, detail, commentBtn)) {
            btn.nextFocusUpId = upId
            btn.nextFocusDownId = downId
        }
    }

    private fun selectHero(index: Int, immediateBackdrop: Boolean = false) {
        val item = entries.getOrNull(index) ?: return
        if (index == activeIndex) return
        activeIndex = index
        play.nextFocusLeftId = cardViews[index].id

        val nextBadge = if (item.resume) "正在追 · 继续观看" else "精选推荐"
        if (heroBadge.text.toString() != nextBadge) heroBadge.text = nextBadge
        if (heroTitle.text.toString() != item.series.title) heroTitle.text = item.series.title
        val infoLine = item.series.description.ifBlank {
            listOf(item.status, item.series.badge, item.series.tags).filter(String::isNotBlank).joinToString(" · ")
        }
        if (heroDesc.text.toString() != infoLine) heroDesc.text = infoLine
        val nextPlayText = if (item.resume) "▶ 继续观看" else "▶ 看全集"
        if (play.text.toString() != nextPlayText) play.text = nextPlayText

        // 绝不清空白屏闪图；快速上下连按时 90ms 防抖加载背景大图，保持 60fps 丝滑焦点切换。
        pendingBackdropTask?.let(::removeCallbacks)
        pendingBackdropTask = null
        val targetUrl = item.series.cover
        if (targetUrl.isNotBlank() && targetUrl != renderedBackdropUrl) {
            val applyBackdrop = Runnable {
                pendingBackdropTask = null
                if (activeIndex == index && renderedBackdropUrl != targetUrl) {
                    renderedBackdropUrl = targetUrl
                    cover(backdrop, targetUrl)
                }
            }
            if (immediateBackdrop) applyBackdrop.run()
            else {
                pendingBackdropTask = applyBackdrop
                postDelayed(applyBackdrop, 90L)
            }
        }
        onHighlight?.invoke(item.series, item.status)
    }

    private fun paintCards() {
        cardViews.forEachIndexed { idx, card ->
            val focused = card.hasFocus()
            val selected = idx == activeIndex
            val stateTag = if (focused) 2 else if (selected) 1 else 0
            if (cardVisualStates[idx] != stateTag) {
                cardVisualStates[idx] = stateTag
                val accentBase = TvStyle.onDarkAccent
                val focusStart = ColorUtils.setAlphaComponent(
                    ColorUtils.blendARGB(Color.rgb(24, 28, 42), accentBase, 0.42f),
                    232,
                )
                val focusEnd = ColorUtils.setAlphaComponent(
                    ColorUtils.blendARGB(Color.rgb(18, 22, 34), accentBase, 0.22f),
                    212,
                )
                val selectedStart = ColorUtils.setAlphaComponent(
                    ColorUtils.blendARGB(Color.rgb(22, 26, 38), accentBase, 0.28f),
                    208,
                )
                val selectedEnd = ColorUtils.setAlphaComponent(
                    ColorUtils.blendARGB(Color.rgb(16, 20, 32), accentBase, 0.14f),
                    184,
                )
                card.background = when (stateTag) {
                    2 -> TvStyle.gradientShape(
                        context,
                        focusStart,
                        focusEnd,
                        border = Color.WHITE,
                        radius = 10,
                        borderWidthDp = 2,
                    )
                    1 -> TvStyle.gradientShape(
                        context,
                        selectedStart,
                        selectedEnd,
                        border = accentBase,
                        radius = 10,
                        borderWidthDp = 1,
                    )
                    else -> TvStyle.shape(
                        context,
                        Color.argb(150, 22, 26, 38),
                        border = Color.argb(38, 255, 255, 255),
                        radius = 10,
                        borderWidthDp = 1,
                    )
                }
                cardTitles[idx].setTextColor(if (focused || selected) Color.WHITE else Color.argb(225, 232, 236, 245))
                cardSubtitles[idx].setTextColor(
                    if (focused) ColorUtils.blendARGB(Color.WHITE, accentBase, 0.2f)
                    else Color.argb(195, 184, 194, 214),
                )
                cardIndicators[idx].visibility = if (selected) VISIBLE else INVISIBLE
            }
        }
    }
}
