// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.util.Locale
import org.json.JSONObject

/** 剧目爆火热度信息：[score] 为统一比较分值（越大越火），[label] 为界面展示文案。 */
data class SeriesHeat(val score: Long, val label: String = "") {
    /** 是否为适合直接展示在海报角标的真实人气标签（过滤 <1万 的杂乱小计数及含「亿/万」字样的普通剧名/副标题）。 */
    fun isDisplayablePopularity(): Boolean {
        val clean = label.trim()
        if (clean.isEmpty()) return false
        if (DISPLAYABLE_POPULARITY_REGEX.containsMatchIn(clean)) {
            return true
        }
        return HeatParser.parseHeatNumber(clean) >= 10_000L
    }

    companion object {
        private val DISPLAYABLE_POPULARITY_REGEX =
            Regex(
                """(?:[0-9]+(?:\.[0-9]+)?\s*(?:亿|万|w)|TOP\s*[0-9]+|[0-9]+(?:\.[0-9]+)?\s*分$)""",
                RegexOption.IGNORE_CASE,
            )
    }
}

/** 从上游剧集/榜单/搜索 JSON 节点提取热度数值与可读热度标签。 */
object HeatParser {
    private val numberUnitRegex = Regex("""([0-9]+(?:\.[0-9]+)?)\s*(亿|万|w|k|热度|分)?""", RegexOption.IGNORE_CASE)

    fun parseHeatNumber(text: String): Long {
        val clean = text.trim()
        if (clean.isEmpty()) return 0L
        val matches = numberUnitRegex.findAll(clean).toList()
        if (matches.isEmpty()) return 0L
        val match = matches.firstOrNull { it.groupValues[2].isNotEmpty() } ?: matches.first()
        val rawNum = match.groupValues[1].toDoubleOrNull() ?: return 0L
        val unit = match.groupValues[2].lowercase(Locale.ROOT)
        val scaled = when (unit) {
            "亿" -> rawNum * 100_000_000.0
            "万", "w" -> rawNum * 10_000.0
            "k" -> rawNum * 1_000.0
            "分" -> rawNum * 100.0
            else -> rawNum
        }
        return scaled.toLong().coerceAtLeast(0L)
    }

    fun fromJson(vararg objects: JSONObject?): SeriesHeat? {
        var bestScore = 0L
        var bestLabel = ""

        fun considerText(raw: String, suffix: String = "") {
            val clean = raw.trim()
            if (clean.isEmpty()) return
            val score = parseHeatNumber(clean)
            if (score > bestScore) {
                bestScore = score
                bestLabel = if (suffix.isNotEmpty() && !clean.endsWith(suffix) && !clean.contains("热度")) {
                    "$clean$suffix"
                } else {
                    clean
                }
            }
        }

        fun considerNumber(value: Long, unitSuffix: String) {
            if (value <= 0L) return
            if (value > bestScore) {
                bestScore = value
                bestLabel = formatHeatCount(value, unitSuffix)
            }
        }

        // 仅检查明确表示热度/评分的指标字段，绝不把 sub_title / rec_text / sub_info 等剧情文案误当热度。
        val textKeys = listOf("heatText", "hot_desc", "series_heat", "scoreText")
        val numericKeys = listOf(
            "hot_value" to "热度",
            "series_heat" to "热度",
            "read_count" to "热度",
            "play_cnt" to "次播放",
            "play_count" to "次播放",
            "watch_cnt" to "人在看",
            "favorite_count" to "人追剧",
            "collect_count" to "人追剧",
            "digg_count" to "赞",
        )
        val scoreKeys = listOf("book_score", "score")

        for (obj in objects) {
            if (obj == null) continue
            for (k in textKeys) {
                val raw = obj.opt(k)
                when (raw) {
                    is Number -> considerNumber(raw.toLong(), "热度")
                    is String -> considerText(raw)
                }
            }
            for ((k, suffix) in numericKeys) {
                val raw = obj.opt(k)
                when (raw) {
                    is Number -> considerNumber(raw.toLong(), suffix)
                    is String -> considerText(raw, suffix)
                }
            }
            for (k in scoreKeys) {
                val raw = obj.opt(k)
                when (raw) {
                    is Number -> {
                        val d = raw.toDouble()
                        if (d > 0.0) {
                            val score = if (d <= 10.0) (d * 100.0).toLong() else d.toLong()
                            if (score > bestScore) {
                                bestScore = score
                                bestLabel = if (d <= 10.0) "${"%.1f".format(Locale.ROOT, d)}分" else formatHeatCount(score, "热度")
                            }
                        }
                    }
                    is String -> considerText(raw)
                }
            }
        }
        return if (bestScore > 0L) SeriesHeat(bestScore, bestLabel) else null
    }

    private fun formatHeatCount(value: Long, suffix: String): String = when {
        value >= 100_000_000L -> "${"%.1f".format(Locale.ROOT, value / 100_000_000.0)}亿$suffix"
        value >= 10_000L -> "${value / 10_000L}万$suffix"
        else -> "$value$suffix"
    }
}
