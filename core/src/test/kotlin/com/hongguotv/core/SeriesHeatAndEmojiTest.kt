// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SeriesHeatAndEmojiTest {
    @Test
    fun seriesHeatRejectsBillionaireProseFalsePositivesAndRestrictsMetricFields() {
        // 「亿万富翁 第1季」不得误解析为 1亿（100_000_000）
        assertEquals(1L, HeatParser.parseHeatNumber("亿万富翁 第1季"))
        assertFalse(SeriesHeat(1L, "亿万富翁 第1季").isDisplayablePopularity())
        assertFalse(SeriesHeat(1021L, "1021次播放").isDisplayablePopularity())

        // 含剧情文案的非指标字段（sub_title / rec_text / sub_info）不得产生热度徽标
        val proseOnly = JSONObject()
            .put("sub_title", "亿万富翁 第1季")
            .put("rec_text", "百万雄师 第2季")
            .put("sub_info", "2026年热播")
        assertNull(HeatParser.fromJson(proseOnly))

        // 真实热度与评分字段正常解析与展示
        assertEquals(57_460_000L, HeatParser.parseHeatNumber("5746万热度"))
        assertEquals(120_000_000L, HeatParser.parseHeatNumber("1.2亿播放"))
        assertEquals(950L, HeatParser.parseHeatNumber("9.5分"))
        assertEquals(3_200_000L, HeatParser.parseHeatNumber("第1季 · 320万热度"))

        assertTrue(SeriesHeat(57_460_000L, "5746万热度").isDisplayablePopularity())
        assertTrue(SeriesHeat(120_000_000L, "1.2亿").isDisplayablePopularity())
        assertTrue(SeriesHeat(950L, "9.5分").isDisplayablePopularity())
        assertTrue(SeriesHeat(0L, "TOP 1").isDisplayablePopularity())

        val metricJson = JSONObject()
            .put("sub_title", "亿万富翁 第1季")
            .put("heatText", "5746万热度")
        val heat = HeatParser.fromJson(metricJson)
        assertNotNull(heat)
        assertEquals(57_460_000L, heat!!.score)
        assertEquals("5746万热度", heat.label)
    }

    @Test
    fun commentEmojiCanonicalTableUnifiesAllDesktopAndTvTagsWithFullwidthSupport() {
        val canonical = CommentEmojiText.canonicalTags()

        // 18 个原 Desktop 独有短码全部并入 :core 权威表
        val desktopMissing18 = listOf(
            "伤心" to "😢",
            "吃惊" to "😮",
            "哈哈" to "😄",
            "哈哈哈" to "😄",
            "哭惹" to "😭",
            "嘻嘻" to "😊",
            "心动" to "❤️",
            "扶额" to "🤦",
            "捂脸哭" to "🤦",
            "暗笑" to "🤭",
            "沉思" to "🤔",
            "狂笑" to "😆",
            "玫瑰花" to "🌹",
            "疑惑" to "🤔",
            "笑哭了" to "😂",
            "赞同" to "👍",
            "送心" to "❤️",
            "难过" to "😢",
        )
        for ((name, expected) in desktopMissing18) {
            assertEquals("Desktop tag [$name]", expected, canonical["[$name]"])
            assertEquals(expected, CommentEmojiText.lookupName(name))
        }

        // 14 个原 TV 独有短码全部并入 :core 权威表（连同上述 18 个共补齐 32 个 TV 缺失短码）
        val tvOnly14 = listOf(
            "100" to "💯",
            "叹气" to "😮‍💨",
            "哈欠" to "🥱",
            "小红花" to "🌸",
            "抓狂" to "😫",
            "来看我" to "👀",
            "灵机一动" to "💡",
            "牛" to "🐮",
            "猫" to "🐱",
            "看" to "👀",
            "药丸" to "💊",
            "衰" to "😩",
            "钱" to "💰",
            "闪电" to "⚡",
        )
        for ((name, expected) in tvOnly14) {
            assertEquals("TV tag [$name]", expected, canonical["[$name]"])
            assertEquals(expected, CommentEmojiText.lookupName(name))
        }

        // 全角括号 ［...］ / 【...】 与 ASCII [...] 渲染完全一致，且清理 \uFFFC
        assertEquals("太爽了😂😊👌💡", CommentEmojiText.replaceBracketEmojis("太爽了［笑哭］【开心】【OK】[灵机一动]\uFFFC"))
        assertEquals("🙌", CommentEmojiText.lookup("【打CALL】"))
        assertEquals("😂", CommentEmojiText.lookup("［笑哭］"))
        assertEquals("未知【不存在表情】和[笑哭】", CommentEmojiText.replaceBracketEmojis("未知【不存在表情】和[笑哭】\uFFFC"))
    }
}
