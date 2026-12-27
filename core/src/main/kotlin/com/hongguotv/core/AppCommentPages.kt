// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** App episode comments, including the server-issued continuation cursor. No write methods. */
class AppCommentPages(
    http: OkHttpClient = CommentTransport.defaultClient,
) {
    private val transport = CommentTransport(http = http)

    fun read(series: String, episode: String, cursor: String): JSONObject {
        require(series.matches(Regex("[0-9]{6,30}")) && episode.matches(Regex("[0-9]{6,30}")))
        validateCursor(cursor)
        val payload =
            JSONObject()
                .put("comment_source", 4)
                .put("server_channel", 18)
                .put("group_id", episode)
                .put("group_type", 30)
                .put("comment_type", 4)
                .put("sort", 1)
                .put("need_count", true)
                .put("count", 20)
                .put("cursor", cursor)
                .put("aid", 8662)
                .put("compliance_status", 0)
                .put("business_param", JSONObject().put("book_id", series).put("req_type", 0))
        return parse(transport.read(episode, payload, 4, 18), series, episode, cursor)
    }

    companion object {
        private fun validateCursor(cursor: String): Long {
            require(cursor.length <= 8192)
            if (cursor.isBlank()) return 0
            val data = try {
                JSONObject(cursor)
            } catch (e: JSONException) {
                throw IllegalArgumentException("评论游标格式无效", e)
            }
            val sessionId = data.optString("session_id")
            require(sessionId.length in 1..200)
            if (!data.has("offset") || data.isNull("offset")) {
                throw IllegalArgumentException("评论游标缺少偏移量")
            }
            val offset = try {
                data.getLong("offset")
            } catch (e: JSONException) {
                throw IllegalArgumentException("评论游标偏移量无效", e)
            }
            return offset.also { require(it >= 0 && it <= 10000000) }
        }

        fun parse(result: JSONObject, series: String, episode: String, cursor: String): JSONObject {
            require(result.optInt("code", -1) == 0) { "评论接口未返回成功数据" }
            val previous = validateCursor(cursor)
            val data: JSONObject
            val info: JSONObject
            val more: Boolean
            try {
                data = result.getJSONObject("data")
                info = data.getJSONObject("common_list_info")
                more = info.getBoolean("has_more")
            } catch (e: JSONException) {
                throw IOException("评论响应格式异常", e)
            }
            val next = info.optString("cursor")
            if (more) require(next != cursor && validateCursor(next) > previous) { "评论游标未推进" }
            val rows = data.optJSONArray("data_list") ?: JSONArray()
            val items = JSONArray()
            val seen = mutableSetOf<String>()
            for (i in 0 until minOf(rows.length(), 100)) {
                val row = rows.optJSONObject(i)?.optJSONObject("comment") ?: continue
                val common = row.optJSONObject("common") ?: continue
                val expand = row.optJSONObject("expand") ?: continue
                val groupId = common.optString("group_id")
                val bookId = expand.optString("book_id")
                // 红果官方 App 分集评论流会混排本集评论（group_id == episode）与整剧点评（group_id == series），
                // 偶发脏数据/不匹配行按单行跳过，避免整页失败。
                if (bookId != series || (groupId != episode && groupId != series)) continue
                if (common.optInt("status", -1) != 1) continue
                val id = row.optString("comment_id")
                val content =
                    common.optJSONObject("content")?.optString("text").orEmpty()
                        .replace("\uFFFC", "")
                        .trim()
                        .take(20000)
                if (id.isBlank() || id.length > 120 || content.isBlank() || !seen.add(id)) continue
                val user = common.optJSONObject("user_info")?.optJSONObject("base_info")
                val avatar =
                    user
                        ?.optString("user_avatar")
                        .orEmpty()
                        .take(4096)
                        .takeIf { it.startsWith("https://") }
                        .orEmpty()
                val rating =
                    expand.optString("score").toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
                        ?: 0.0
                val scoreText = expand.optString("score_suffix_text").trim().take(80)
                val isReview = groupId == series || rating > 0.0
                items.put(
                    JSONObject()
                        .put("id", id)
                        .put("author", user?.optString("user_name").orEmpty().take(200))
                        .put("avatar", avatar)
                        .put("content", content)
                        .put("created", common.optLong("create_timestamp", 0).coerceAtLeast(0))
                        .put(
                            "likes",
                            row.optJSONObject("stat")?.optLong("digg_count", 0)?.coerceAtLeast(0)
                                ?: 0,
                        )
                        .put("rating", rating)
                        .put("isReview", isReview)
                        .put("scoreText", scoreText)
                )
            }
            return JSONObject()
                .put("seriesID", series)
                .put("episodeID", episode)
                .put("total", info.optLong("total", 0).coerceAtLeast(0))
                .put("items", items)
                .put("nextCursor", if (more) next else "")
                .put("hasMore", more)
        }
    }
}
