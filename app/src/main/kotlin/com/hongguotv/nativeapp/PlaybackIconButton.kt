// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.widget.TextView

/** B 站 TV 端风格播放控制按钮：图标/主值 + 清晰中文标签，焦点态带主题强调色高亮与白框。 */
internal class PlaybackIconButton(context: Context, private val action: String) : TextView(context) {
    /** 顶部主值显示（例如清晰度按钮保持 text="清晰度" 以兼容无障碍/测试，顶部显示 "1080P"）。 */
    var badgeValue: String? = null
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private val captionPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
    }
    private val valuePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val captionFm = Paint.FontMetrics()
    private val valueFm = Paint.FontMetrics()
    private var cachedGlyphKind = -1
    private var cachedGlyphSize = -1
    private var cachedGlyphInk = 0
    private var cachedGlyph: TvGlyph? = null

    init {
        id = generateViewId()
        isFocusable = true
        isFocusableInTouchMode = false
        isClickable = true
        setOnFocusChangeListener { _, _ -> paintFocus() }
        paintFocus()
    }

    private fun paintFocus() {
        val focused = hasFocus()
        background = if (focused) {
            TvStyle.shape(context, TvStyle.accent, Color.WHITE, radius = 12, borderWidthDp = 2)
        } else {
            TvStyle.shape(context, Color.argb(115, 24, 28, 40), Color.argb(46, 255, 255, 255), radius = 12, borderWidthDp = 1)
        }
        invalidate()
    }

    override fun onTextChanged(text: CharSequence?, start: Int, lengthBefore: Int, lengthAfter: Int) {
        super.onTextChanged(text, start, lengthBefore, lengthAfter)
        contentDescription = text
        invalidate()
    }

    private fun shortCaption(): String = when (action) {
        "transport-play" -> if (text.toString() == "暂停") "暂停" else "播放"
        "episodes" -> "选集"
        "comments" -> "评论"
        "danmaku" -> "弹幕"
        "speed" -> "倍速"
        "quality" -> "清晰度"
        "frame" -> "画面"
        else -> "更多"
    }

    private fun sp(value: Float): Float {
        val dm = resources.displayMetrics
        val scaled = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, dm)
        val fontScale = resources.configuration.fontScale.coerceAtLeast(1f)
        return maxOf(scaled, value * dm.density * fontScale)
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val d = resources.displayMetrics.density
        val focused = hasFocus()
        val ink = if (focused) TvStyle.onAccent else Color.WHITE

        val padX = 4f * d
        val padTop = 4f * d
        val padBottom = 4f * d
        val gap = 2f * d
        val availableW = (width - padX * 2f).coerceAtLeast(1f)
        val contentH = (height - padTop - padBottom).coerceAtLeast(1f)

        captionPaint.color = ink
        captionPaint.typeface = if (focused) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        val maxCaptionSize = (contentH * 0.36f).coerceAtLeast(6f * d)
        captionPaint.textSize = minOf(sp(11f), maxCaptionSize)
        val rawCaption = shortCaption()
        val minCaptionSize = minOf(captionPaint.textSize, 7f * d)
        val measuredCaption = captionPaint.measureText(rawCaption)
        if (measuredCaption > availableW) {
            captionPaint.textSize = (captionPaint.textSize * availableW / measuredCaption)
                .coerceAtLeast(minCaptionSize)
        }
        val caption = if (captionPaint.measureText(rawCaption) > availableW) {
            TextUtils.ellipsize(rawCaption, captionPaint, availableW, TextUtils.TruncateAt.END).toString()
        } else rawCaption
        captionPaint.getFontMetrics(captionFm)
        val captionFmHeight = captionFm.descent - captionFm.ascent
        val captionHeight = captionFmHeight.coerceAtLeast(captionPaint.textSize)
        val captionTop = (height - padBottom - captionHeight).coerceAtLeast(padTop)
        val captionBaseline = if (captionFmHeight > 0f) captionTop - captionFm.ascent else captionTop + captionHeight * 0.85f

        val topBandBottom = (captionTop - gap).coerceAtLeast(padTop + 1f)
        val topBandH = (topBandBottom - padTop).coerceAtLeast(1f)
        val topCenterY = padTop + topBandH / 2f

        if (action == "speed" || action == "quality" || action == "frame") {
            val valueLabel = badgeValue?.takeIf { it.isNotBlank() } ?: text.toString().substringAfterLast(' ')
            valuePaint.color = ink
            val maxValueSize = (topBandH * 0.92f).coerceAtLeast(7f * d)
            valuePaint.textSize = minOf(sp(if (action == "quality" || action == "frame") 14f else 17f), maxValueSize)
            val measuredValue = valuePaint.measureText(valueLabel)
            if (measuredValue > availableW) {
                valuePaint.textSize = (valuePaint.textSize * availableW / measuredValue)
                    .coerceAtLeast(minOf(valuePaint.textSize, 6f * d))
            }
            val fittedValue = if (valuePaint.measureText(valueLabel) > availableW) {
                TextUtils.ellipsize(valueLabel, valuePaint, availableW, TextUtils.TruncateAt.END).toString()
            } else valueLabel
            valuePaint.getFontMetrics(valueFm)
            val valueFmHeight = valueFm.descent - valueFm.ascent
            val valueBaseline = if (valueFmHeight > 0f) {
                topCenterY - (valueFm.ascent + valueFm.descent) / 2f
            } else {
                topCenterY + valuePaint.textSize * 0.35f
            }
            canvas.drawText(fittedValue, width / 2f, valueBaseline, valuePaint)
            canvas.drawText(caption, width / 2f, captionBaseline, captionPaint)
            return
        }

        val kind = when (action) {
            "transport-play" -> if (text.toString() == "暂停") 11 else 10
            "episodes" -> 1
            "danmaku" -> 13
            "comments" -> 14
            else -> 4
        }
        val iconMaxH = topBandH.toInt().coerceAtLeast(1)
        val iconMaxW = availableW.toInt().coerceAtLeast(1)
        val iconFloor = minOf((12 * d).toInt().coerceAtLeast(1), iconMaxH, iconMaxW)
        val iconSize = minOf((width * 0.48f).toInt(), iconMaxH, iconMaxW, (23 * d).toInt())
            .coerceAtLeast(iconFloor)
        val iconTop = (padTop + (topBandH - iconSize) / 2f).toInt().coerceAtLeast(padTop.toInt())
        val iconLeft = (width - iconSize) / 2
        val glyph = cachedGlyph?.takeIf {
            cachedGlyphKind == kind && cachedGlyphSize == iconSize && cachedGlyphInk == ink
        } ?: TvGlyph(kind, iconSize, ink).also {
            cachedGlyphKind = kind
            cachedGlyphSize = iconSize
            cachedGlyphInk = ink
            cachedGlyph = it
        }
        glyph.setBounds(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize)
        glyph.draw(canvas)
        canvas.drawText(caption, width / 2f, captionBaseline, captionPaint)
    }
}

internal fun compactPlaybackBar(usablePx: Int, buttonPx: Int, marginPx: Int): Boolean =
    usablePx < 8 * (buttonPx + marginPx)
