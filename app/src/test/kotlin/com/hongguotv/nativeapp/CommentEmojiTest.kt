// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.text.Spanned
import android.text.style.ImageSpan
import com.hongguotv.core.CommentEmojiText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class CommentEmojiTest {
    @Test
    fun fullwidthBracketsCaseInsensitiveTagsAndUfffcStrippingAlignWithCore() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val emoji = CommentEmoji(controller.get())
            val segments = emoji.tokenize("好剧\uFFFC［笑哭］【爱慕】[OK][ok][未知]")
            assertEquals(
                listOf(
                    CommentEmoji.Segment.Plain("好剧"),
                    CommentEmoji.Segment.Asset("1f602", "［笑哭］"),
                    CommentEmoji.Segment.Glyph("😍"),
                    CommentEmoji.Segment.Glyph("👌"),
                    CommentEmoji.Segment.Glyph("👌"),
                    CommentEmoji.Segment.Plain("[未知]"),
                ),
                segments,
            )

            val rendered = emoji.render("测试\uFFFC【赞】［开心］", 28f) as Spanned
            assertFalse(rendered.toString().contains('\uFFFC'))
            assertEquals(2, rendered.getSpans(0, rendered.length, ImageSpan::class.java).size)

            // Pure text containing \uFFFC still strips the object replacement character cleanly.
            val plainOnly = emoji.render("纯文本\uFFFC无表情", 28f).toString()
            assertEquals("纯文本无表情", plainOnly)

            // Mismatched brackets must not match, while inner valid brackets do match.
            val nested = emoji.tokenize("[外层[笑哭]]和[笑哭】")
            assertEquals(
                listOf(
                    CommentEmoji.Segment.Plain("[外层"),
                    CommentEmoji.Segment.Asset("1f602", "[笑哭]"),
                    CommentEmoji.Segment.Plain("]和[笑哭】"),
                ),
                nested,
            )
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun driftedUnicodeGlyphsAndMismatchedWebpTagsMatchCanonicalCoreSemantics() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val emoji = CommentEmoji(controller.get())
            val alignedGlyphTags = listOf(
                // 9 previously drifted Unicode glyphs
                "吐舌", "啤酒", "困", "尴尬", "打call", "抠鼻", "撇嘴", "汗", "社死",
                // 14 previously mismatched WebP mappings
                "666", "发怒", "坏笑", "奸笑", "大笑", "害羞", "怒", "惊呆",
                "憨笑", "比心", "爽", "笑死", "给力", "震惊",
            )
            for (name in alignedGlyphTags) {
                val expected = requireNotNull(CommentEmojiText.lookupName(name)) { "Missing canonical tag: $name" }
                assertEquals(
                    "Tag [$name] must align with canonical :core glyph $expected",
                    listOf(CommentEmoji.Segment.Glyph(expected)),
                    emoji.tokenize("[$name]"),
                )
            }

            // Semantic-aligned WebP assets remain Asset segments.
            assertEquals(listOf(CommentEmoji.Segment.Asset("1f606", "[狂笑]")), emoji.tokenize("[狂笑]"))
            assertEquals(listOf(CommentEmoji.Segment.Asset("1f620", "[生气]")), emoji.tokenize("[生气]"))
            assertEquals(listOf(CommentEmoji.Segment.Asset("2764-fe0f", "[爱心]")), emoji.tokenize("[爱心]"))
            assertEquals(listOf(CommentEmoji.Segment.Asset("1f44d", "[赞]")), emoji.tokenize("[赞]"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun negativeDecodeFailureCacheAndCanvasDrawPathWorkWithoutCrash() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val emoji = CommentEmoji(controller.get())
            val loadBitmap = CommentEmoji::class.java.getDeclaredMethod("loadBitmap", String::class.java)
                .apply { isAccessible = true }
            assertNull(loadBitmap.invoke(emoji, "missing-asset-fixture"))
            @Suppress("UNCHECKED_CAST")
            val failedAssets = CommentEmoji::class.java.getDeclaredField("failedAssets")
                .apply { isAccessible = true }
                .get(emoji) as Set<String>
            assertTrue("missing-asset-fixture" in failedAssets)
            assertNull(loadBitmap.invoke(emoji, "missing-asset-fixture"))

            val paint = Paint().apply { textSize = 24f }
            val width = emoji.measureCanvasWidth("弹幕\uFFFC［笑哭］[666]", paint, 28f)
            assertTrue(width > 0f)
            val bitmap = Bitmap.createBitmap(240, 64, Bitmap.Config.ARGB_8888)
            try {
                emoji.drawCanvasText(Canvas(bitmap), "弹幕\uFFFC［笑哭］[666]", 0f, 32f, 28f, paint, paint, true)
                emoji.drawCanvasText(Canvas(bitmap), "纯文本\uFFFC", 0f, 32f, 28f, paint, paint, false)
            } finally {
                bitmap.recycle()
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
