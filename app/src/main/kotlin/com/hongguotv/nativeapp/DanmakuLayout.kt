// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import kotlin.math.ceil

internal data class DanmakuItem(val id: String, val text: String, val timeMs: Long)

internal data class ScheduledDanmaku(
    val text: String,
    val startMs: Long,
    val lane: Int,
    val endMs: Long,
    val count: Int,
    val widthPx: Float,
    val sourceMs: Long = startMs,
) {
    fun xAt(timeMs: Long, viewportWidthPx: Int): Float =
        viewportWidthPx - (viewportWidthPx + widthPx) * (timeMs - startMs).toFloat() / (endMs - startMs)
}

internal data class DanmakuRegion(val topPx: Int, val heightPx: Int) {
    fun laneCount(textHeightPx: Int, lineHeightPx: Int, maxRows: Int): Int =
        if (heightPx < textHeightPx) 0 else minOf(maxRows, 1 + (heightPx - textHeightPx) / lineHeightPx)
}

internal enum class DanmakuArea(val preference: String, val label: String, private val fraction: Float) {
    TOP_EIGHTH("top_eighth", "顶部 1/8", 0.125f),
    TOP_QUARTER("top_quarter", "顶部 1/4", 0.25f),
    TOP_HALF("top", "顶部 1/2", 0.5f),
    TOP_THREE_QUARTERS("top_three_quarters", "顶部 3/4", 0.75f),
    FULL("full", "全屏", 1f),
    MIDDLE("middle", "中部 1/2", 0.5f),
    BOTTOM("bottom", "底部 1/2", 0.5f);

    fun region(viewHeightPx: Int, topInsetPx: Int, bottomInsetPx: Int, textHeightPx: Int): DanmakuRegion {
        val top = when (this) {
            TOP_EIGHTH, TOP_QUARTER, TOP_HALF, TOP_THREE_QUARTERS -> 0
            else -> topInsetPx
        }
        val available = (viewHeightPx - top - bottomInsetPx).coerceAtLeast(0)
        val height = (available * fraction).toInt().coerceAtLeast(textHeightPx).coerceAtMost(available)
        val space = available - height
        val offset = when (this) {
            MIDDLE -> space / 2
            BOTTOM -> space
            else -> 0
        }
        return DanmakuRegion(top + offset, height)
    }

    companion object {
        fun fromPreference(value: String?): DanmakuArea = entries.firstOrNull { it.preference == value } ?: TOP_HALF
    }
}

internal enum class DanmakuDensity(val preference: String, val label: String, val startGapMs: Long) {
    STANDARD("standard", "标准", 0),
    RELAXED("relaxed", "较疏", 500),
    SPARSE("sparse", "稀疏", 1000);

    companion object {
        fun fromPreference(value: String?): DanmakuDensity = entries.firstOrNull { it.preference == value } ?: STANDARD
    }
}

internal object DanmakuLayout {
    /** 同轨道两条弹幕开始滚动的最小时间间隔。 */
    const val MIN_GAP_MS = 400L

    /** 限制顺延时间，让弹幕尽量留在对应剧情附近。 */
    const val MAX_DELAY_MS = 3000L

    /**
     * @param lanes 显示区域实际能容纳的轨道数
     * @param travelMs 单条弹幕完整穿过屏幕的时间
     * @param merge 五秒内相同文本是否合并为「文字 ×N」，保留最早出现时间
     * @param allowOverlap 轨道挤满时是否仍显示无法及时排入的弹幕
     * @param density 控制所有轨道之间的弹幕入场间隔
     */
    fun assign(
        items: List<DanmakuItem>,
        lanes: Int,
        travelMs: Int,
        viewportWidthPx: Int,
        gapPx: Int,
        merge: Boolean = true,
        allowOverlap: Boolean = false,
        maxDelayMs: Long = MAX_DELAY_MS,
        density: DanmakuDensity = DanmakuDensity.STANDARD,
        previousSchedule: List<ScheduledDanmaku> = emptyList(),
        resumeAtMs: Long? = null,
        measureText: (String) -> Float,
    ): List<ScheduledDanmaku> {
        if (items.isEmpty() || lanes <= 0 || travelMs <= 0 || viewportWidthPx <= 0) return emptyList()
        // 先按真实 id 去重，避免重叠时间段重复计数；相同文字只在五秒内合并。
        val unique = items.distinctBy { it.id.ifBlank { "${it.timeMs}:${it.text}" } }
            .sortedWith(compareBy<DanmakuItem> { it.timeMs }.thenBy { it.id })
        val prepared = mutableListOf<Triple<String, Long, Int>>()
        val latest = mutableMapOf<String, Int>()
        for (item in unique) {
            val text = item.text.trim()
            if (text.isEmpty()) continue
            val index = if (merge) latest[text] else null
            val previous = index?.let { prepared[it] }
            if (previous != null && item.timeMs - previous.second <= 5000L) {
                prepared[index!!] = previous.copy(third = previous.third + 1)
            } else {
                latest[text] = prepared.size
                prepared += Triple(text, item.timeMs, 1)
            }
        }

        val lastOnLane = arrayOfNulls<ScheduledDanmaku>(lanes)
        val clearanceMs = LongArray(lanes)
        val output = ArrayList<ScheduledDanmaku>(prepared.size)
        var overflowCount = 0
        var nextStart = Long.MIN_VALUE
        // 连续跨桶时保留已入场和已排队的旧弹幕，用各轨最后一条恢复避碰间隔。
        if (resumeAtMs != null) {
            for (item in previousSchedule) {
                if (item.sourceMs >= resumeAtMs || item.endMs <= resumeAtMs || item.lane !in lastOnLane.indices) continue
                output += item
                lastOnLane[item.lane] = item
                clearanceMs[item.lane] = clearance(item.widthPx, gapPx, travelMs, viewportWidthPx)
                if (density.startGapMs > 0) nextStart = item.startMs + density.startGapMs
            }
        }
        for ((text, at, count) in prepared) {
            if (resumeAtMs != null && at < resumeAtMs) continue
            val earliestStart = maxOf(at, nextStart)
            val latestStart = at + maxDelayMs.coerceAtLeast(0)
            if (earliestStart > latestStart) continue
            val display = if (count > 1) "$text ×$count" else text
            val widthPx = measureText(display)
            val clearance = clearance(widthPx, gapPx, travelMs, viewportWidthPx)
            var bestLane = 0
            var bestStart = Long.MAX_VALUE
            for (lane in 0 until lanes) {
                val previous = lastOnLane[lane]
                // 前条尾部先离开入口，较长的后条也须等到追不上前条才入轨。
                val earliest = if (previous == null) earliestStart
                    else maxOf(earliestStart, previous.startMs + maxOf(clearanceMs[lane], clearance))
                if (earliest < bestStart) {
                    bestStart = earliest
                    bestLane = lane
                }
            }
            if (bestStart > latestStart) {
                if (!allowOverlap) continue
                bestLane = overflowCount++ % lanes
                bestStart = latestStart
            }
            val item = ScheduledDanmaku(display, bestStart, bestLane, bestStart + travelMs, count, widthPx, at)
            lastOnLane[bestLane] = item
            clearanceMs[bestLane] = clearance
            output += item
            if (density.startGapMs > 0) nextStart = bestStart + density.startGapMs
        }
        output.sortBy { it.startMs }
        return output
    }

    private fun clearance(width: Float, gap: Int, travel: Int, viewport: Int) =
        ceil(travel * (width.toDouble() + gap) / (viewport + width)).toLong().coerceAtLeast(MIN_GAP_MS)

    fun firstStartingAfter(items: List<ScheduledDanmaku>, timeMs: Long): Int {
        var low = 0
        var high = items.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (items[mid].startMs <= timeMs) low = mid + 1 else high = mid
        }
        return low
    }
}

/** 分页到达时只登记时间桶，拖动进度后直接定位到目标附近，不重排整集。 */
internal class DanmakuWindow {
    private val buckets = java.util.TreeMap<Long, MutableMap<Long, List<DanmakuItem>>>()
    private val byPage = mutableMapOf<Long, Set<Long>>()
    private var current: Long? = null

    private fun bucket(time: Long) = time / 10_000L
    // 最长滚动 30 秒，加顺延 3 秒、合并 5 秒及轨道预热区。
    private fun range(center: Long) = (center - 5)..(center + 2)

    fun replace(page: Long, rows: List<DanmakuItem>) {
        val old = byPage.remove(page).orEmpty()
        for (key in old) {
            val group = buckets[key] ?: continue
            group.remove(page)
            if (group.isEmpty()) buckets.remove(key)
        }
        val groups = rows.groupBy { bucket(it.timeMs) }
        if (groups.isNotEmpty()) byPage[page] = groups.keys
        groups.forEach { (key, values) -> buckets.getOrPut(key) { sortedMapOf() }[page] = values }
        current?.let { center ->
            val active = range(center)
            if (old.any { it in active } || groups.keys.any { it in active }) current = null
        }
    }

    fun clear() {
        buckets.clear()
        byPage.clear()
        current = null
    }

    /** null 表示同一窗口且内容未变，暂停或远端页到达时继续复用排程。 */
    fun move(timeMs: Long, force: Boolean = false): List<DanmakuItem>? {
        val center = bucket(timeMs)
        if (!force && current == center) return null
        current = center
        return buildList {
            for (key in range(center)) buckets[key]?.values?.forEach { addAll(it) }
        }
    }
}
