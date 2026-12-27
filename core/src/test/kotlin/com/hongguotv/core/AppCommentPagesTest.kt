// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AppCommentPagesTest {
    private fun cursor(offset: Int) =
        JSONObject().put("session_id", "anonymous-test").put("offset", offset).toString()

    private fun row(
        id: String = "1",
        series: String = "123456",
        episode: String = "234567",
        status: Int = 1,
    ) =
        JSONObject()
            .put(
                "comment",
                JSONObject()
                    .put("comment_id", id)
                    .put(
                        "common",
                        JSONObject()
                            .put("group_id", episode)
                            .put("status", status)
                            .put("create_timestamp", 1700000000)
                            .put("content", JSONObject().put("text", "普通评论"))
                            .put(
                                "user_info",
                                JSONObject()
                                    .put(
                                        "base_info",
                                        JSONObject()
                                            .put("user_name", "作者")
                                            .put("user_avatar", "javascript:bad"),
                                    ),
                            ),
                    )
                    .put("expand", JSONObject().put("book_id", series))
                    .put("stat", JSONObject().put("digg_count", 4)),
            )

    private fun page(
        rows: JSONArray = JSONArray().put(row()),
        next: Int = 20,
        more: Boolean = true,
    ) =
        JSONObject()
            .put("code", 0)
            .put(
                "data",
                JSONObject()
                    .put(
                        "common_list_info",
                        JSONObject()
                            .put("cursor", if (more) cursor(next) else "")
                            .put("has_more", more)
                            .put("total", 120),
                    )
                    .put("data_list", rows),
            )

    @Test
    fun preservesRealIdentityTotalsAndCursorWhileDeduplicating() {
        val result =
            AppCommentPages.parse(
                page(JSONArray().put(row()).put(row()).put(row("2", status = 0))),
                "123456",
                "234567",
                "",
            )
        assertEquals(1, result.getJSONArray("items").length())
        assertEquals(120, result.getInt("total"))
        assertEquals(cursor(20), result.getString("nextCursor"))
        assertTrue(result.getBoolean("hasMore"))
        val comment = result.getJSONArray("items").getJSONObject(0)
        assertEquals("1", comment.getString("id"))
        assertEquals("", comment.getString("avatar"))
        assertEquals(4, comment.getInt("likes"))
    }

    @Test
    fun skipsWrongEpisodeOrBookRowsWithoutAbortingPage() {
        for (value in
            listOf(
                page(JSONArray().put(row(id = "bad-ep", episode = "345678"))),
                page(JSONArray().put(row(id = "bad-book", series = "345678"))),
            )) {
            val emptyResult = AppCommentPages.parse(value, "123456", "234567", "")
            assertEquals(0, emptyResult.getJSONArray("items").length())
        }
        val mixed = page(
            JSONArray()
                .put(row(id = "bad-ep", episode = "345678"))
                .put(row(id = "good", series = "123456", episode = "234567"))
                .put(row(id = "bad-book", series = "345678"))
        )
        val parsed = AppCommentPages.parse(mixed, "123456", "234567", "")
        assertEquals(1, parsed.getJSONArray("items").length())
        assertEquals("good", parsed.getJSONArray("items").getJSONObject(0).getString("id"))
    }

    @Test
    fun rejectsNonAdvancingCursor() {
        try {
            AppCommentPages.parse(page(next = 20), "123456", "234567", cursor(20))
            fail("Repeated cursor accepted")
        } catch (_: IllegalArgumentException) {}
    }

    @Test
    fun permitsEmptyFinalPageWithoutContinuation() {
        val result =
            AppCommentPages.parse(page(JSONArray(), more = false), "123456", "234567", cursor(20))
        assertFalse(result.getBoolean("hasMore"))
        assertEquals("", result.getString("nextCursor"))
    }

    @Test
    fun acceptsMixedSeriesReviewsAndStripsObjectReplacementChar() {
        val reviewRow = row(id = "r1", series = "123456", episode = "123456").apply {
            getJSONObject("comment").getJSONObject("expand")
                .put("score", "10")
                .put("score_suffix_text", "观看3小时后点评")
        }
        val epRow = row(id = "e1", series = "123456", episode = "234567").apply {
            getJSONObject("comment").getJSONObject("common").getJSONObject("content")
                .put("text", "@小果\uFFFC 首评[笑哭]")
        }
        val result = AppCommentPages.parse(page(JSONArray().put(reviewRow).put(epRow)), "123456", "234567", "")
        val items = result.getJSONArray("items")
        assertEquals(2, items.length())
        assertEquals(10.0, items.getJSONObject(0).getDouble("rating"), 0.001)
        assertTrue(items.getJSONObject(0).getBoolean("isReview"))
        assertEquals("观看3小时后点评", items.getJSONObject(0).getString("scoreText"))
        assertEquals("@小果 首评[笑哭]", items.getJSONObject(1).getString("content"))
        assertFalse(items.getJSONObject(1).getBoolean("isReview"))
    }
}
