// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import com.hongguotv.core.HeatParser
import com.hongguotv.core.RankPosition
import com.hongguotv.core.Series
import com.hongguotv.core.SeriesHeat
import java.text.Normalizer
import java.util.Locale

/**
 * 安卓端剧目智能分组与排序引擎：
 * - 不同系列 / 不同题材剧目：严格按爆火热度降序排列（热播榜 > 上游热度 > 默认权重）
 * - 同系列 / 同类型不同季：自动归并（兼容 `系列名：副标题第N季` 与隐式第一季），组内按第 1 季 -> 第 N 季严格升序排列
 */
internal object MobileSeriesOrganizer {
    data class SeasonEntry(
        val series: Series,
        val seasonNumber: Int?,
        val seasonLabel: String,
        val seasonSubtitle: String,
        val heatScore: Long,
        val heatLabel: String,
        val originalIndex: Int,
    )

    data class SeriesGroup(
        val franchiseKey: String,
        val displayTitle: String,
        val representative: Series,
        val seasons: List<SeasonEntry>,
        val groupHeatScore: Long,
        val groupHeatLabel: String,
        val matchedSeasonId: String?,
    )

    internal data class ParsedTitle(
        val rawStem: String,
        val colonPrefix: String,
        val colonSuffix: String,
        val seasonNumber: Int?,
        val seasonLabel: String,
    )

    private val separators = Regex("[\\p{P}\\p{Z}\\s]+")
    private val titleCache = object : LinkedHashMap<String, ParsedTitle>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ParsedTitle>?) = size > 512
    }
    private val numChars = "0-9零〇一二两三四五六七八九十百"
    private val tailSeasonRegex = Regex(
        "(?:第\\s*([$numChars]+)\\s*[季部]|([$numChars]+)\\s*季|[Ss]\\s*([0-9]{1,3}))\\s*(?:之[^：:]{1,12})?(?:[：:·\\-\\s]*(?:完结篇|完結篇|大结局|特别篇|番外篇))?\\s*$",
    )
    private val midSeasonColonRegex = Regex(
        "^(.{2,}?)\\s*第\\s*([$numChars]+)\\s*[季部]\\s*[：:·\\-\\s]+(.+)$",
    )
    private val embeddedHeatRegex = Regex("([0-9]+(?:\\.[0-9]+)?)\\s*(亿|万|w)?\\s*(?:热度|在看|追剧|播放)", RegexOption.IGNORE_CASE)

    fun parseChineseOrArabicNumber(value: String): Int? {
        val clean = value.trim()
        if (clean.isEmpty()) return null
        clean.toIntOrNull()?.let { return it.takeIf { n -> n > 0 } }
        val digits = "零一二三四五六七八九"
        var total = 0
        var digit = 0
        for (c in clean) {
            when (c) {
                '十' -> {
                    total += maxOf(1, digit) * 10
                    digit = 0
                }
                '百' -> {
                    total += maxOf(1, digit) * 100
                    digit = 0
                }
                '两' -> digit = 2
                '〇' -> digit = 0
                else -> {
                    val idx = digits.indexOf(c)
                    if (idx < 0) return null
                    digit = idx
                }
            }
        }
        return (total + digit).takeIf { it > 0 }
    }

    internal fun parseTitleSeason(title: String): ParsedTitle {
        synchronized(titleCache) { titleCache[title]?.let { return it } }
        val parsed = parseNormalized(Normalizer.normalize(title.trim(), Normalizer.Form.NFKC))
        synchronized(titleCache) { titleCache[title] = parsed }
        return parsed
    }

    private fun parseNormalized(trimmed: String): ParsedTitle {
        val tailMatch = tailSeasonRegex.find(trimmed)
        if (tailMatch != null) {
            val rawNum = tailMatch.groupValues[1].ifEmpty { tailMatch.groupValues[2] }.ifEmpty { tailMatch.groupValues[3] }
            val num = parseChineseOrArabicNumber(rawNum)
            if (num != null) {
                val stem = trimmed.substring(0, tailMatch.range.first).trim().trimEnd('：', ':', '-', '·', ' ')
                val colonIdx = maxOf(stem.indexOf('：'), stem.indexOf(':'))
                val (prefix, sub) = if (colonIdx >= 2 && colonIdx < stem.lastIndex) {
                    stem.substring(0, colonIdx).trim() to stem.substring(colonIdx + 1).trim()
                } else {
                    "" to ""
                }
                if (stem.isNotBlank()) {
                    return ParsedTitle(stem, prefix, sub, num, "第${num}季")
                }
            }
        }
        val midMatch = midSeasonColonRegex.find(trimmed)
        if (midMatch != null) {
            val num = parseChineseOrArabicNumber(midMatch.groupValues[2])
            val prefix = midMatch.groupValues[1].trim()
            val sub = midMatch.groupValues[3].trim()
            if (num != null && prefix.length >= 2) {
                return ParsedTitle(prefix, prefix, sub, num, "第${num}季")
            }
        }
        return ParsedTitle(trimmed, "", "", null, "")
    }

    private fun normalizeKey(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .replace(separators, "")

    private fun extractEmbeddedHeat(series: Series): Pair<Long, String>? {
        for (src in listOf(series.badge, series.tags, series.description)) {
            val match = embeddedHeatRegex.find(src) ?: continue
            val score = HeatParser.parseHeatNumber(match.value)
            if (score > 0L) return score to match.value.trim()
        }
        return null
    }

    private fun computeHeatScore(
        series: Series,
        upstreamHeat: SeriesHeat?,
        rankPos: RankPosition?,
        index: Int,
        totalCount: Int,
    ): Pair<Long, String> {
        if (rankPos != null) {
            val parsedHeat = HeatParser.parseHeatNumber(rankPos.heat)
            val rankBonus = (500L - (rankPos.rank ?: 500)).coerceAtLeast(1L) * 1_000_000L
            val label = rankPos.heat.ifBlank { rankPos.rank?.let { "热播 TOP $it" }.orEmpty() }
            return (10_000_000_000L + parsedHeat + rankBonus) to label
        }
        if (upstreamHeat != null && upstreamHeat.score > 0L) {
            val label = upstreamHeat.label.ifBlank {
                when {
                    upstreamHeat.score >= 100_000_000L -> "${"%.1f".format(Locale.ROOT, upstreamHeat.score / 100_000_000.0)}亿热度"
                    upstreamHeat.score >= 10_000L -> "${upstreamHeat.score / 10_000L}万热度"
                    else -> "${upstreamHeat.score}热度"
                }
            }
            return (100_000_000L + upstreamHeat.score) to label
        }
        extractEmbeddedHeat(series)?.let { (score, label) ->
            return (100_000_000L + score) to label
        }
        val orderScore = (totalCount - index).coerceAtLeast(1).toLong() * 100L
        return orderScore to ""
    }

    fun organizeGroups(
        items: List<Series>,
        heats: Map<String, SeriesHeat> = emptyMap(),
        rankPositions: Map<String, RankPosition> = emptyMap(),
        query: String = "",
    ): List<SeriesGroup> {
        if (items.isEmpty()) return emptyList()
        val parsedList = items.distinctBy { it.id }.map { it to parseTitleSeason(it.title) }
        val nonColonKeys = hashSetOf<String>()
        // 同一前缀下有不同明确季号时，即使缺少无副标题的第一季也能合并。
        val subtitleSeasons = mutableMapOf<String, MutableSet<Int>>()
        val explicitSeasonRoots = hashSetOf<String>()
        for ((_, parsed) in parsedList) {
            val rawKey = normalizeKey(parsed.rawStem)
            if (parsed.colonPrefix.isEmpty()) {
                nonColonKeys += rawKey
            }
            if (parsed.seasonNumber != null) {
                explicitSeasonRoots += rawKey
                if (parsed.colonPrefix.isNotEmpty()) {
                    val prefix = normalizeKey(parsed.colonPrefix)
                    explicitSeasonRoots += prefix
                    if (parsed.rawStem == parsed.colonPrefix ||
                        subtitleSeasons.getOrPut(prefix) { mutableSetOf() }.apply { add(parsed.seasonNumber) }.size > 1
                    ) nonColonKeys += prefix
                }
            }
        }
        val queryParsed = query.trim().takeIf { it.isNotEmpty() }?.let(::parseTitleSeason)
        val requestedSeason = queryParsed?.seasonNumber
        val requestedRootKey = queryParsed?.let { normalizeKey(if (it.colonPrefix.isNotEmpty() && normalizeKey(it.colonPrefix) in nonColonKeys) it.colonPrefix else it.rawStem) }.orEmpty()

        val grouped = linkedMapOf<String, MutableList<Pair<SeasonEntry, String>>>()
        val displayTitleByKey = linkedMapOf<String, String>()

        parsedList.forEachIndexed { idx, (series, parsed) ->
            val colonKey = parsed.colonPrefix.takeIf { it.length >= 2 }?.let(::normalizeKey)
            val useColonPrefix = colonKey != null && colonKey in nonColonKeys
            val rootTitle = if (useColonPrefix) parsed.colonPrefix else parsed.rawStem
            val key = normalizeKey(rootTitle).ifEmpty { "id:${series.id}" }
            val subtitle = if (useColonPrefix) parsed.colonSuffix else ""
            val (heatScore, heatLabel) = computeHeatScore(series, heats[series.id], rankPositions[series.id], idx, items.size)

            val seasonNum = parsed.seasonNumber ?: if (key in explicitSeasonRoots) 1 else null
            val seasonLabel = parsed.seasonLabel.ifEmpty {
                if (seasonNum == 1) "第1季" else ""
            }
            val entry = SeasonEntry(
                series = series,
                seasonNumber = seasonNum,
                seasonLabel = seasonLabel,
                seasonSubtitle = subtitle,
                heatScore = heatScore,
                heatLabel = heatLabel,
                originalIndex = idx,
            )
            grouped.getOrPut(key) { mutableListOf() }.add(entry to rootTitle)
            if (key !in displayTitleByKey || parsed.colonPrefix.isEmpty()) {
                displayTitleByKey[key] = rootTitle
            }
        }

        val groups = grouped.entries.map { (key, pairs) ->
            val sortedSeasons = pairs.map { it.first }.sortedWith(
                compareBy<SeasonEntry> { it.seasonNumber ?: Int.MAX_VALUE }
                    .thenBy { it.originalIndex },
            )
            val maxEntryHeat = sortedSeasons.maxOf { it.heatScore }
            val explicitHeatLabel = sortedSeasons.maxByOrNull { it.heatScore }?.heatLabel.orEmpty()
            val multiSeasonBonus = if (sortedSeasons.size >= 2 && sortedSeasons.all { it.heatScore < 100_000_000L }) {
                minOf(sortedSeasons.size, 20) * 1_000L
            } else {
                0L
            }
            val groupHeatScore = maxEntryHeat + multiSeasonBonus
            val groupHeatLabel = when {
                explicitHeatLabel.isNotBlank() -> explicitHeatLabel
                sortedSeasons.size >= 2 -> "爆火系列 · 共${sortedSeasons.size}季"
                else -> ""
            }
            val matched = if (requestedSeason != null && (requestedRootKey.isEmpty() || key.contains(requestedRootKey) || requestedRootKey.contains(key))) {
                sortedSeasons.firstOrNull { it.seasonNumber == requestedSeason }?.series?.id
            } else null

            val rep = matched?.let { mid -> sortedSeasons.firstOrNull { it.series.id == mid }?.series }
                ?: sortedSeasons.first().series
            SeriesGroup(
                franchiseKey = key,
                displayTitle = displayTitleByKey[key].orEmpty().ifBlank { rep.title },
                representative = rep,
                seasons = sortedSeasons,
                groupHeatScore = groupHeatScore,
                groupHeatLabel = groupHeatLabel,
                matchedSeasonId = matched,
            )
        }

        return groups.sortedWith(
            compareByDescending<SeriesGroup> { it.groupHeatScore }
                .thenBy { it.seasons.minOf { s -> s.originalIndex } },
        )
    }

    fun organizeFlatWithMeta(
        items: List<Series>,
        heats: Map<String, SeriesHeat> = emptyMap(),
        rankPositions: Map<String, RankPosition> = emptyMap(),
        query: String = "",
    ): List<SeasonEntry> = organizeGroups(items, heats, rankPositions, query)
        .flatMap { group -> group.seasons }

    fun organizeFlat(
        items: List<Series>,
        heats: Map<String, SeriesHeat> = emptyMap(),
        rankPositions: Map<String, RankPosition> = emptyMap(),
        query: String = "",
    ): List<Series> = organizeFlatWithMeta(items, heats, rankPositions, query).map { it.series }
}
