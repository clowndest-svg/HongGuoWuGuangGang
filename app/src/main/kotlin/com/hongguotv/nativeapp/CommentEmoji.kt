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
import android.util.SparseArray
import com.hongguotv.core.CommentEmojiText

/**
 * 评论与弹幕表情渲染器：完全对齐 `:core` [CommentEmojiText] 权威映射表，优先绘制随包内置的
 * 语义一致高清 Fluent Emoji WebP 位图，其余表情渲染标准 Unicode 彩绘表情，未知标签原样保留；
 * 支持 TextView（Spannable）与弹幕 Canvas 零分配热路径测量/绘制。
 */
class CommentEmoji(private val context: Context) {
    internal sealed interface Segment {
        data class Plain(val text: String) : Segment
        data class Asset(val file: String, val raw: String) : Segment
        data class Glyph(val unicode: String) : Segment
    }

    /** 随包内置 16 枚 Fluent Emoji WebP 资源，严格按权威 Unicode 码点对齐，杜绝跨端语义漂移。 */
    private val unicodeToAsset =
        mapOf(
            "🌹" to "1f339",
            "👍" to "1f44d",
            "👏" to "1f44f",
            "😁" to "1f601",
            "😂" to "1f602",
            "😆" to "1f606",
            "😊" to "1f60a",
            "😠" to "1f620",
            "😢" to "1f622",
            "😭" to "1f62d",
            "😮" to "1f62e",
            "🙂" to "1f642",
            "🤔" to "1f914",
            "🤦" to "1f926",
            "🤭" to "1f92d",
            "❤️" to "2764-fe0f",
        )

    private data class CanvasEntry(
        val segments: List<Segment>,
        val widths: FloatArray,
        val totalWidth: Float,
        val textSizePx: Float,
        val iconSizePx: Float,
    )

    // 与 CommentEmojiText 保持一致：仅匹配配对括号且不允许嵌套括号，兼容全角 ［...］ / 【...】。
    private val pattern =
        Regex("""(?:\[([^\[\]［］【】\r\n]{1,20})\]|［([^\[\]［］【】\r\n]{1,20})］|【([^\[\]［］【】\r\n]{1,20})】)""")
    private val cache = HashMap<String, Bitmap>(24)
    private val failedAssets = HashSet<String>()
    private val scaledByFile = HashMap<String, SparseArray<Bitmap>>(24)
    private val parsedCache =
        object : LinkedHashMap<String, List<Segment>>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Segment>>?): Boolean =
                size > 512
        }
    private val canvasCache =
        object : LinkedHashMap<String, CanvasEntry>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CanvasEntry>?): Boolean =
                size > 256
        }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fontMetrics = Paint.FontMetrics()
    private val dstRect = RectF()

    private fun needsProcessing(text: String): Boolean =
        text.indexOf('[') >= 0 ||
            text.indexOf('［') >= 0 ||
            text.indexOf('【') >= 0 ||
            text.indexOf('\uFFFC') >= 0

    private fun loadBitmap(file: String): Bitmap? {
        if (file in failedAssets) return null
        cache[file]?.let { return it }
        val decoded =
            runCatching {
                context.assets.open("comment_emoji/$file.webp").use {
                    BitmapFactory.decodeStream(it)
                }
            }.getOrNull()
        if (decoded != null) {
            cache[file] = decoded
        } else {
            failedAssets += file
        }
        return decoded
    }

    /** 按 (file, px) 预缩放位图并缓存于 SparseArray，热路径零 String/装箱分配。 */
    private fun loadScaledBitmap(file: String, iconPx: Int): Bitmap? {
        val px = iconPx.coerceAtLeast(1)
        val sizes = scaledByFile[file]
        sizes?.get(px)?.let { return it }
        val base = loadBitmap(file) ?: return null
        val scaled =
            if (base.width == px && base.height == px) base
            else runCatching { Bitmap.createScaledBitmap(base, px, px, true) }.getOrDefault(base)
        val target = sizes ?: SparseArray<Bitmap>(2).also { scaledByFile[file] = it }
        if (target.size() >= 2 && target.indexOfKey(px) < 0) {
            target.removeAt(0)
        }
        target.put(px, scaled)
        return scaled
    }

    private fun canvasEntry(text: String, paint: Paint, iconSizePx: Float): CanvasEntry {
        val textSizePx = paint.textSize
        canvasCache[text]?.let { cached ->
            if (cached.textSizePx == textSizePx && cached.iconSizePx == iconSizePx) return cached
        }
        val segments = tokenize(text)
        val pad = iconSizePx * 0.08f
        val widths = FloatArray(segments.size)
        var total = 0f
        for (i in segments.indices) {
            val w = when (val seg = segments[i]) {
                is Segment.Plain -> paint.measureText(seg.text)
                is Segment.Asset -> if (loadBitmap(seg.file) != null) iconSizePx + pad else paint.measureText(seg.raw)
                is Segment.Glyph -> paint.measureText(seg.unicode)
            }
            widths[i] = w
            total += w
        }
        return CanvasEntry(segments, widths, total, textSizePx, iconSizePx).also {
            canvasCache[text] = it
        }
    }

    internal fun tokenize(text: String): List<Segment> {
        if (!needsProcessing(text)) {
            return listOf(Segment.Plain(text))
        }
        parsedCache[text]?.let { return it }
        val cleaned = if (text.indexOf('\uFFFC') >= 0) text.replace("\uFFFC", "") else text
        val result = mutableListOf<Segment>()
        var cursor = 0
        for (match in pattern.findAll(cleaned)) {
            val normalized = CommentEmojiText.normalizeBracketTag(match.value)
            val bareName =
                match.groupValues[1].ifEmpty { match.groupValues[2] }.ifEmpty { match.groupValues[3] }
            val glyph = CommentEmojiText.lookup(normalized) ?: CommentEmojiText.lookupName(bareName)
            if (glyph == null) continue
            val asset = unicodeToAsset[glyph]
            if (match.range.first > cursor) {
                result += Segment.Plain(cleaned.substring(cursor, match.range.first))
            }
            if (asset != null) result += Segment.Asset(asset, match.value)
            else result += Segment.Glyph(glyph)
            cursor = match.range.last + 1
        }
        if (cursor < cleaned.length) {
            result += Segment.Plain(cleaned.substring(cursor))
        }
        val finalized = if (result.isEmpty()) listOf(Segment.Plain(cleaned)) else result
        parsedCache[text] = finalized
        return finalized
    }

    /** 计算带表情弹幕在 Canvas 上的实际渲染宽度，纯文本零分配直算，含表情文本复用段宽缓存。 */
    fun measureCanvasWidth(text: String, paint: Paint, iconSizePx: Float): Float {
        if (!needsProcessing(text)) return paint.measureText(text)
        return canvasEntry(text, paint, iconSizePx).totalWidth
    }

    /** 在弹幕 Canvas 上图文混排绘制纯文本、预缩放高清表情位图与 Unicode 彩绘表情。 */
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
        if (!needsProcessing(text)) {
            if (hasOutline) canvas.drawText(text, x, baselineY, outline)
            canvas.drawText(text, x, baselineY, fill)
            return
        }
        val entry = canvasEntry(text, fill, iconSizePx)
        val segments = entry.segments
        if (segments.size == 1 && segments[0] is Segment.Plain) {
            val plain = (segments[0] as Segment.Plain).text
            if (hasOutline) canvas.drawText(plain, x, baselineY, outline)
            canvas.drawText(plain, x, baselineY, fill)
            return
        }
        val pad = iconSizePx * 0.08f
        fill.getFontMetrics(fontMetrics)
        val iconTop = kotlin.math.round(baselineY + (fontMetrics.ascent + fontMetrics.descent - iconSizePx) / 2f)
        val iconPx = kotlin.math.round(iconSizePx).toInt().coerceAtLeast(1)
        bitmapPaint.alpha = fill.alpha
        var cursorX = x
        for (i in segments.indices) {
            val seg = segments[i]
            val segWidth = entry.widths[i]
            when (seg) {
                is Segment.Plain -> {
                    if (hasOutline) canvas.drawText(seg.text, cursorX, baselineY, outline)
                    canvas.drawText(seg.text, cursorX, baselineY, fill)
                }
                is Segment.Asset -> {
                    val bmp = loadScaledBitmap(seg.file, iconPx)
                    if (bmp != null) {
                        val left = kotlin.math.round(cursorX + pad / 2f)
                        dstRect.set(left, iconTop, left + iconPx, iconTop + iconPx)
                        canvas.drawBitmap(bmp, null, dstRect, bitmapPaint)
                    } else {
                        if (hasOutline) canvas.drawText(seg.raw, cursorX, baselineY, outline)
                        canvas.drawText(seg.raw, cursorX, baselineY, fill)
                    }
                }
                is Segment.Glyph -> {
                    // 彩色 Unicode 表情不叠黑描边，避免字形被描边糊黑。
                    canvas.drawText(seg.unicode, cursorX, baselineY, fill)
                }
            }
            cursorX += segWidth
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
