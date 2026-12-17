// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ImageSpan

/**
 * 评论与弹幕表情渲染器：优先绘制随包内置的高清 Fluent Emoji 位图，其余常见抖音/红果中括号表情自动映射标准
 * Unicode 彩绘表情，未知标签原样保留；支持 TextView（Spannable）与弹幕 Canvas 零拷贝测量/绘制。
 */
class CommentEmoji(private val context: Context) {
    internal sealed interface Segment {
        data class Plain(val text: String) : Segment
        data class Asset(val file: String, val raw: String) : Segment
        data class Glyph(val unicode: String) : Segment
    }

    private val names =
        mapOf(
            "笑哭" to "1f602",
            "破涕为笑" to "1f602",
            "笑死" to "1f602",
            "笑哭了" to "1f602",
            "微笑" to "1f642",
            "呲牙" to "1f601",
            "憨笑" to "1f601",
            "大笑" to "1f606",
            "爽" to "1f606",
            "哈哈" to "1f606",
            "哈哈哈" to "1f606",
            "狂笑" to "1f606",
            "流泪" to "1f622",
            "伤心" to "1f622",
            "难过" to "1f622",
            "大哭" to "1f62d",
            "泪奔" to "1f62d",
            "哭" to "1f62d",
            "哭惹" to "1f62d",
            "赞" to "1f44d",
            "点赞" to "1f44d",
            "强" to "1f44d",
            "666" to "1f44d",
            "赞同" to "1f44d",
            "给力" to "1f44d",
            "鼓掌" to "1f44f",
            "爱心" to "2764-fe0f",
            "比心" to "2764-fe0f",
            "送心" to "2764-fe0f",
            "红心" to "2764-fe0f",
            "心动" to "2764-fe0f",
            "玫瑰" to "1f339",
            "玫瑰花" to "1f339",
            "捂脸" to "1f926",
            "捂脸哭" to "1f926",
            "扶额" to "1f926",
            "偷笑" to "1f92d",
            "暗笑" to "1f92d",
            "坏笑" to "1f92d",
            "奸笑" to "1f92d",
            "思考" to "1f914",
            "疑惑" to "1f914",
            "沉思" to "1f914",
            "害羞" to "1f60a",
            "愉快" to "1f60a",
            "开心" to "1f60a",
            "嘻嘻" to "1f60a",
            "发怒" to "1f620",
            "怒" to "1f620",
            "生气" to "1f620",
            "惊讶" to "1f62e",
            "惊呆" to "1f62e",
            "震惊" to "1f62e",
            "吃惊" to "1f62e",
        )

    private val unicodeGlyphs =
        mapOf(
            "爱慕" to "😍",
            "色" to "😍",
            "花痴" to "😍",
            "星星眼" to "🤩",
            "亲亲" to "😘",
            "飞吻" to "😘",
            "狗头" to "🐶",
            "调皮" to "😜",
            "吐舌" to "😛",
            "尴尬" to "😅",
            "汗" to "😅",
            "冷汗" to "😰",
            "惊恐" to "😱",
            "吓" to "😱",
            "可怜" to "🥺",
            "委屈" to "🥺",
            "白眼" to "🙄",
            "翻白眼" to "🙄",
            "无语" to "😑",
            "晕" to "😵",
            "吐" to "🤮",
            "撇嘴" to "😒",
            "抓狂" to "😫",
            "裂开" to "🤯",
            "石化" to "🗿",
            "机智" to "🧐",
            "灵机一动" to "💡",
            "吃瓜" to "🍉",
            "看" to "👀",
            "来看我" to "👀",
            "打call" to "🎉",
            "庆祝" to "🎉",
            "烟花" to "🎆",
            "红包" to "🧧",
            "礼物" to "🎁",
            "啤酒" to "🍻",
            "干杯" to "🍻",
            "加油" to "💪",
            "抱拳" to "🙏",
            "合十" to "🙏",
            "祈祷" to "🙏",
            "握手" to "🤝",
            "OK" to "👌",
            "ok" to "👌",
            "耶" to "✌️",
            "火" to "🔥",
            "心碎" to "💔",
            "牛" to "🐮",
            "酷" to "😎",
            "墨镜" to "😎",
            "闭嘴" to "🤐",
            "嘘" to "🤫",
            "困" to "🥱",
            "哈欠" to "🥱",
            "衰" to "😩",
            "叹气" to "😮‍💨",
            "抠鼻" to "🤔",
            "社死" to "🫣",
            "小红花" to "🌸",
            "太阳" to "☀️",
            "月亮" to "🌙",
            "闪电" to "⚡",
            "刀" to "🔪",
            "钱" to "💰",
            "药丸" to "💊",
            "便便" to "💩",
            "猪头" to "🐷",
            "猫" to "🐱",
            "100" to "💯",
        )

    private val pattern = Regex("""(?:\[|［|【)([^\]］】]{1,20})(?:\]|］|】)""")
    private val cache = mutableMapOf<String, Bitmap>()
    private val parsedCache =
        object : LinkedHashMap<String, List<Segment>>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Segment>>?): Boolean =
                size > 512
        }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dstRect = RectF()

    private fun loadBitmap(file: String): Bitmap? =
        cache[file]
            ?: runCatching {
                    context.assets.open("comment_emoji/$file.webp").use {
                        BitmapFactory.decodeStream(it)
                    }
                }
                .getOrNull()
                ?.also { cache[file] = it }

    internal fun tokenize(text: String): List<Segment> {
        if (!text.contains('[') && !text.contains('［') && !text.contains('【')) {
            return listOf(Segment.Plain(text))
        }
        parsedCache[text]?.let { return it }
        val result = mutableListOf<Segment>()
        var cursor = 0
        for (match in pattern.findAll(text)) {
            val tag = match.groupValues[1]
            val asset = names[tag]
            val glyph = if (asset == null) unicodeGlyphs[tag] ?: com.hongguotv.core.CommentEmojiText.lookup(match.value) else null
            if (asset == null && glyph == null) continue
            if (match.range.first > cursor) {
                result += Segment.Plain(text.substring(cursor, match.range.first))
            }
            if (asset != null) result += Segment.Asset(asset, match.value)
            else if (glyph != null) result += Segment.Glyph(glyph)
            cursor = match.range.last + 1
        }
        if (cursor < text.length) {
            result += Segment.Plain(text.substring(cursor))
        }
        val finalized = if (result.isEmpty()) listOf(Segment.Plain(text)) else result
        parsedCache[text] = finalized
        return finalized
    }

    /** 计算带表情弹幕在 Canvas 上的实际渲染宽度，确保排程防重叠间距准确。 */
    fun measureCanvasWidth(text: String, paint: Paint, iconSizePx: Float): Float {
        val segments = tokenize(text)
        if (segments.size == 1 && segments[0] is Segment.Plain) {
            return paint.measureText(text)
        }
        val pad = iconSizePx * 0.08f
        var width = 0f
        for (seg in segments) {
            width += when (seg) {
                is Segment.Plain -> paint.measureText(seg.text)
                is Segment.Asset -> if (loadBitmap(seg.file) != null) iconSizePx + pad else paint.measureText(seg.raw)
                is Segment.Glyph -> paint.measureText(seg.unicode)
            }
        }
        return width
    }

    /** 在弹幕 Canvas 上图文混排绘制纯文本、随包高清表情位图与 Unicode 彩绘表情。 */
    fun drawCanvasText(
        canvas: Canvas,
        text: String,
        x: Float,
        baselineY: Float,
        iconSizePx: Float,
        fill: Paint,
        outline: Paint,
        hasOutline: Boolean,
    ) {
        val segments = tokenize(text)
        if (segments.size == 1 && segments[0] is Segment.Plain) {
            if (hasOutline) canvas.drawText(text, x, baselineY, outline)
            canvas.drawText(text, x, baselineY, fill)
            return
        }
        val pad = iconSizePx * 0.08f
        val fm = fill.fontMetrics
        val iconTop = baselineY + (fm.ascent + fm.descent - iconSizePx) / 2f
        bitmapPaint.alpha = fill.alpha
        var cursorX = x
        for (seg in segments) {
            when (seg) {
                is Segment.Plain -> {
                    if (hasOutline) canvas.drawText(seg.text, cursorX, baselineY, outline)
                    canvas.drawText(seg.text, cursorX, baselineY, fill)
                    cursorX += fill.measureText(seg.text)
                }
                is Segment.Asset -> {
                    val bmp = loadBitmap(seg.file)
                    if (bmp != null) {
                        val left = cursorX + pad / 2f
                        dstRect.set(left, iconTop, left + iconSizePx, iconTop + iconSizePx)
                        canvas.drawBitmap(bmp, null, dstRect, bitmapPaint)
                        cursorX += iconSizePx + pad
                    } else {
                        if (hasOutline) canvas.drawText(seg.raw, cursorX, baselineY, outline)
                        canvas.drawText(seg.raw, cursorX, baselineY, fill)
                        cursorX += fill.measureText(seg.raw)
                    }
                }
                is Segment.Glyph -> {
                    // 彩色 Unicode 表情不叠黑描边，避免字形被描边糊黑。
                    canvas.drawText(seg.unicode, cursorX, baselineY, fill)
                    cursorX += fill.measureText(seg.unicode)
                }
            }
        }
    }

    fun render(text: String, size: Float): CharSequence {
        val result = SpannableStringBuilder()
        val segments = tokenize(text)
        for (seg in segments) {
            when (seg) {
                is Segment.Plain -> result.append(seg.text)
                is Segment.Glyph -> result.append(seg.unicode)
                is Segment.Asset -> {
                    val start = result.length
                    result.append(seg.raw)
                    val bitmap = loadBitmap(seg.file) ?: continue
                    val drawable =
                        BitmapDrawable(context.resources, bitmap).apply {
                            setBounds(0, 0, size.toInt(), size.toInt())
                        }
                    result.setSpan(
                        ImageSpan(drawable, ImageSpan.ALIGN_BOTTOM),
                        start,
                        result.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
            }
        }
        return result
    }
}
