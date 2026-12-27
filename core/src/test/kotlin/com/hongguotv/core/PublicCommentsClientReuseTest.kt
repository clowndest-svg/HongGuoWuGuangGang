// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicCommentsClientReuseTest {
    private fun commentRow(
        id: String,
        series: String = "123456",
        episode: String = "234567",
        text: String = "很好看",
        score: String = "",
    ): JSONObject = JSONObject().put(
        "comment",
        JSONObject()
            .put("comment_id", id)
            .put(
                "common",
                JSONObject()
                    .put("group_id", episode)
                    .put("status", 1)
                    .put("create_timestamp", 1700000000L)
                    .put("content", JSONObject().put("text", text))
                    .put(
                        "user_info",
                        JSONObject().put(
                            "base_info",
                            JSONObject()
                                .put("user_name", "观众")
                                .put("user_avatar", "https://img.example.com/a.jpg"),
                        ),
                    ),
            )
            .put(
                "expand",
                JSONObject()
                    .put("book_id", series)
                    .put("score", score),
            )
            .put("stat", JSONObject().put("digg_count", 12)),
    )

    private fun appCommentResponse(rows: Any?, total: Int = 0): String = JSONObject()
        .put("code", 0)
        .put(
            "data",
            JSONObject()
                .put(
                    "common_list_info",
                    JSONObject()
                        .put("cursor", "")
                        .put("has_more", false)
                        .put("total", total),
                )
                .put("data_list", rows),
        )
        .toString()

    @Test
    fun publicCommentsReusesInjectedOkHttpClientAcrossRepeatedReads() {
        val appApiHits = AtomicInteger()
        val seenHosts = mutableListOf<String>()
        val injectedClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            seenHosts += req.url.host
            appApiHits.incrementAndGet()
            val body = appCommentResponse(
                JSONArray().put(commentRow(id = "c1", text = "首集高能")),
                total = 1,
            )
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()

        val comments = PublicComments(injectedClient)

        // Verify internal transport & appComments reuse the injected client's dispatcher and connectionPool.
        val transportField = PublicComments::class.java.getDeclaredField("transport").apply { isAccessible = true }
        val innerTransport = transportField.get(comments) as OkHttpClient
        assertSame(injectedClient.connectionPool, innerTransport.connectionPool)
        assertSame(injectedClient.dispatcher, innerTransport.dispatcher)

        val first = comments.read("123456", "234567")
        val second = comments.read("123456", "234567")
        assertEquals(2, appApiHits.get())
        assertEquals(
            listOf("api5-normal-sinfonlineb.fqnovel.com", "api5-normal-sinfonlineb.fqnovel.com"),
            seenHosts,
        )
        assertEquals(1, first.getJSONObject("comments").getJSONArray("items").length())
        assertEquals("首集高能", second.getJSONObject("comments").getJSONArray("items").getJSONObject(0).getString("content"))
    }

    @Test
    fun handlesNullDataListGracefullyInBothAppCommentPagesAndPublicComments() {
        val rawNullList = JSONObject(appCommentResponse(JSONObject.NULL, total = 0))
        val parsed = AppCommentPages.parse(rawNullList, "123456", "234567", "")
        assertEquals(0, parsed.getJSONArray("items").length())
        assertEquals(0, parsed.getInt("total"))
        assertFalse(parsed.getBoolean("hasMore"))

        val hits = AtomicInteger()
        val mockHttp = OkHttpClient.Builder().addInterceptor { chain ->
            hits.incrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(rawNullList.toString().toResponseBody()).build()
        }.build()
        val publicResult = PublicComments(mockHttp).read("123456", "234567")
        assertEquals(1, hits.get())
        assertEquals(0, publicResult.getJSONObject("comments").getJSONArray("items").length())
        assertEquals(0, publicResult.getJSONObject("reviews").getJSONArray("items").length())
    }

    @Test
    fun skipsSingleMismatchedAndMalformedRowsCleanlyWithoutAbortingPage() {
        val rows = JSONArray()
            .put(commentRow(id = "wrong-book", series = "999999", episode = "234567", text = "错剧广告"))
            .put(commentRow(id = "wrong-ep", series = "123456", episode = "888888", text = "错集评论"))
            .put(JSONObject.NULL)
            .put(JSONObject().put("comment", JSONObject()))
            .put(commentRow(id = "valid-ep", series = "123456", episode = "234567", text = "本集有效评论"))
            .put(commentRow(id = "valid-review", series = "123456", episode = "123456", text = "整剧高分点评", score = "9.5"))

        val body = appCommentResponse(rows, total = 6)
        val parsed = AppCommentPages.parse(JSONObject(body), "123456", "234567", "")
        val parsedItems = parsed.getJSONArray("items")
        assertEquals(2, parsedItems.length())
        assertEquals("valid-ep", parsedItems.getJSONObject(0).getString("id"))
        assertEquals("valid-review", parsedItems.getJSONObject(1).getString("id"))
        assertTrue(parsedItems.getJSONObject(1).getBoolean("isReview"))

        val mockHttp = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val result = PublicComments(mockHttp).read("123456", "234567")
        assertEquals(2, result.getJSONObject("comments").getJSONArray("items").length())
        assertEquals(1, result.getJSONObject("reviews").getJSONArray("items").length())
        assertEquals(9.5, result.getDouble("rating"), 0.001)
    }

    @Test
    fun wrapsJsonExceptionsFromMalformedPayloadsIntoIoException() {
        // Malformed non-JSON WAF HTML from App comment API throws IOException in AppCommentPages.
        val htmlHttp = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("<html><body>WAF Challenge</body></html>".toResponseBody()).build()
        }.build()
        assertThrows(IOException::class.java) {
            AppCommentPages(htmlHttp).read("123456", "234567", "")
        }

        // Missing required JSON fields in AppCommentPages.parse throws IOException, not uncaught JSONException.
        assertThrows(IOException::class.java) {
            AppCommentPages.parse(JSONObject().put("code", 0), "123456", "234567", "")
        }

        // PublicComments degrades cleanly to empty comments when both App API and Web return WAF HTML.
        val degraded = PublicComments(htmlHttp).read("123456", "234567")
        assertTrue(degraded.getBoolean("limited"))
        assertEquals(0, degraded.getJSONObject("comments").getJSONArray("items").length())
    }
}
