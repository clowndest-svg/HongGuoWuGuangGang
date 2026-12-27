// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.json.JSONObject

/** 按服务端实际覆盖区间补齐缺口，不假定每次一定返回三十秒。 */
internal object TimedCommentWindows {
    private const val FALLBACK_WINDOW_MS = 30_000L

    fun next(pages: List<JSONObject>, position: Long, duration: Long): Long? {
        var cursor = ((position - 12000).coerceAtLeast(0) / 30000) * 30000
        val until = minOf(duration, position + 10000)
        val ranges = pages.mapNotNull { page ->
            val start = page.optLong("startMS", -1L)
            if (start < 0L) return@mapNotNull null
            val next = page.optLong("nextMS", -1L)
            val end = if (next > start) next else minOf(duration, start + FALLBACK_WINDOW_MS)
            start to end
        }
        while (cursor < until) {
            val coveredUntil = ranges.filter { it.first <= cursor && it.second > cursor }
                .maxOfOrNull { it.second } ?: return cursor
            if (coveredUntil <= cursor) return null
            cursor = coveredUntil
        }
        return null
    }
}
