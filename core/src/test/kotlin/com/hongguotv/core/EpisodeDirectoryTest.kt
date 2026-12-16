package com.hongguotv.core

import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EpisodeDirectoryTest {
    private val seriesId = "7709114780467858456"
    private val ids = listOf("104", "102", "101", "105", "103")

    private fun web(episodes: List<String>? = listOf("v1_a", "v1_b", "v1_c"), count: Int = 5): String {
        val detail = JSONObject().put("series_id", seriesId).put("series_name", "目录测试")
            .put("series_cover", "https://example.test/cover.jpg").put("series_intro", "简介")
            .put("episode_cnt", count)
        episodes?.let { detail.put("vid_list", JSONArray(it)) }
        return "<script>_ROUTER_DATA=" + JSONObject().put("loaderData",
            JSONObject().put("detail_page", JSONObject().put("seriesDetail", detail))) + ";</script>"
    }

    private fun directory(values: List<String> = ids, code: Int? = 0): String =
        JSONObject().apply { code?.let { put("code", it) } }.put("message", "SUCCESS")
            .put("data", JSONObject().put("item_data_list", JSONArray(values.map {
                JSONObject().put("item_id", it)
            }))).toString()

    private fun multiDetail(
        id: String = seriesId,
        title: String = "目录测试",
        cover: String = "https://example.test/cover.jpg",
        intro: String = "简介",
        tags: String = "热血,逆袭",
        count: Int = 5,
    ): String = JSONObject().put("code", 0).put("data", JSONArray().put(
        JSONObject()
            .put("book_id", id)
            .put("book_name", title)
            .put("thumb_url", cover)
            .put("abstract", intro)
            .put("tags", tags)
            .put("chapter_number", count),
    )).toString()

    private fun webChallengeHtml(): String =
        "<html><head><meta charset=\"UTF-8\" /></head><body></body><script>window._\$jsvmprt=1;//__ac_nonce</script></html>"

    private fun repository(requests: MutableList<Request>, clock: () -> Long = { 1_000L }, reply: (Request) -> String): ContentRepository {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(reply(request).toResponseBody()).build()
        }.build()
        return ContentRepository(http, clock = clock, playbackSession = PlaybackDeviceSession {
            error("Browsing the episode directory must not register a playback device")
        })
    }

    @Test fun appDetailUsesMultiDetailAndSignedAppDirectoryWithoutTouchingWeb() {
        val requests = mutableListOf<Request>()
        val detail = repository(requests) {
            when (it.url.encodedPath) {
                "/reading/bookapi/multi-detail/v1/" -> multiDetail()
                "/reading/bookapi/directory/all_items/v/" -> directory()
                else -> error("Should not hit web detail: ${it.url}")
            }
        }.detail(seriesId)
        assertEquals(ids, detail.episodes)
        assertEquals("目录测试", detail.series.title)
        assertEquals("https://example.test/cover.jpg", detail.series.cover)
        assertEquals("简介", detail.series.description)
        assertEquals("全 5 集", detail.series.badge)
        assertEquals("热血 · 逆袭", detail.series.tags)
        assertTrue(requests.none { it.url.encodedPath == "/detail" })
        val dirRequest = requests.first { it.url.encodedPath == "/reading/bookapi/directory/all_items/v/" }
        assertEquals("GET", dirRequest.method)
        assertEquals(seriesId, dirRequest.url.queryParameter("book_id"))
        assertEquals("true", dirRequest.url.queryParameter("need_version"))
        assertNotNull(dirRequest.header("x-medusa"))
        assertNull(dirRequest.body)
    }

    @Test fun webFallbackWorksOnlyWhenAppDirectoryFails() {
        val requests = mutableListOf<Request>()
        val detail = repository(requests) {
            when (it.url.encodedPath) {
                "/detail" -> web(ids)
                "/reading/bookapi/directory/all_items/v/" -> """{"code":100103}"""
                "/reading/bookapi/multi-detail/v1/" -> multiDetail()
                else -> ""
            }
        }.detail(seriesId)
        assertEquals(ids, detail.episodes)
        assertTrue(requests.any { it.url.encodedPath == "/detail" })
    }

    @Test fun webAntiBotChallengeNeverCausesMissingPageDataError() {
        val requests = mutableListOf<Request>()
        var now = 1_000L
        val repo = repository(requests, clock = { now }) {
            when (it.url.encodedPath) {
                "/detail" -> webChallengeHtml()
                "/reading/bookapi/directory/all_items/v/" -> """{"code":100103}"""
                "/reading/bookapi/multi-detail/v1/" -> multiDetail()
                else -> ""
            }
        }
        try {
            repo.detail(seriesId)
            fail("Expected directory unavailable")
        } catch (error: IOException) {
            assertEquals("完整分集暂不可用，请稍后重试", error.message)
            assertFalse(error.message.orEmpty().contains("页面没有内容数据"))
        }
        val firstWebHits = requests.count { it.url.encodedPath == "/detail" }
        assertEquals(1, firstWebHits)

        // 风控冷却期内不再重复命中网页 /detail，直接返回干净的目录报错。
        now += 60_000L
        try {
            repo.detail(seriesId)
            fail("Expected directory unavailable during cooldown")
        } catch (error: IOException) {
            assertEquals("完整分集暂不可用，请稍后重试", error.message)
        }
        assertEquals(firstWebHits, requests.count { it.url.encodedPath == "/detail" })
    }

    @Test fun nestedReleasedCountDetectsTruncationButPlannedTotalDoesNot() {
        val detail = JSONObject().put("vid_list", JSONArray(ids.take(3)))
            .put("series_episode_info", JSONObject().put("episode_cnt", 5).put("episode_total_cnt", 100))
        assertNull(EpisodeDirectory.fromWeb(detail))
        detail.put("vid_list", JSONArray(ids))
        assertEquals(ids, EpisodeDirectory.fromWeb(detail))
        detail.put("episode_cnt", 6)
        assertNull(EpisodeDirectory.fromWeb(detail))
    }

    @Test fun acceptsSuccessWithoutCodeAndKeepsOriginalOrder() {
        assertEquals(ids, EpisodeDirectory.parse(directory(code = null), 5))
        assertEquals(ids, EpisodeDirectory.parse(directory().replace("\"code\"", "\"Code\""), 5))
    }

    @Test fun rejectsFailureResponsesAndIncompleteOrAmbiguousDirectories() {
        val invalid = listOf("", "<html>error</html>", "{}", directory(code = 100103),
            directory(code = null).replace("SUCCESS", "FAIL"), directory(emptyList()),
            directory(ids.take(3)), directory(listOf("104", "104", "101", "105", "103")),
            directory(listOf("104", "v1_invalid", "101", "105", "103")),
            """{"code":0,"data":{"item_data_list":[null,{"item_id":"1"}]}}""")
        for (body in invalid) {
            try {
                EpisodeDirectory.parse(body, 5)
                fail("Accepted invalid directory: $body")
            } catch (_: IOException) { }
        }
    }

    @Test fun emptyPrimaryResponseTriesOnlyOneAlternateHost() {
        val requests = mutableListOf<Request>()
        val detail = repository(requests) {
            when {
                it.url.encodedPath == "/reading/bookapi/multi-detail/v1/" -> multiDetail()
                it.url.host == "api5-normal-sinfonlinea.fqnovel.com" -> ""
                else -> directory()
            }
        }.detail(seriesId)
        assertEquals(ids, detail.episodes)
        assertEquals(listOf("api5-normal-sinfonlinea.fqnovel.com", "api5-normal-sinfonlineb.fqnovel.com"),
            requests.filter { it.url.encodedPath == "/reading/bookapi/directory/all_items/v/" }.map { it.url.host })
    }

    @Test fun bothNodesRejectingTheTitleSurfaceAnUnavailableDirectory() {
        val requests = mutableListOf<Request>()
        val repo = repository(requests) {
            when (it.url.encodedPath) {
                "/reading/bookapi/multi-detail/v1/" -> multiDetail()
                "/reading/bookapi/directory/all_items/v/" -> directory(code = 101104)
                else -> ""
            }
        }
        try {
            repo.detail(seriesId)
            fail("Expected an unavailable directory")
        } catch (error: EpisodeDirectoryUnavailableException) {
            assertTrue(error.message.orEmpty().contains("101104"))
            assertFalse(error.message.orEmpty().contains("稍后重试"))
        }
        assertFalse(requests.any { it.url.encodedPath == "/detail" })
    }

    @Test fun aTimeoutAlongsideARejectionRemainsRetryableInEitherOrder() {
        for (rejectPrimary in listOf(true, false)) {
            val requests = mutableListOf<Request>()
            val repo = repository(requests) {
                when {
                    it.url.encodedPath == "/reading/bookapi/multi-detail/v1/" -> multiDetail()
                    it.url.encodedPath == "/detail" -> webChallengeHtml()
                    (it.url.host == "api5-normal-sinfonlinea.fqnovel.com") == rejectPrimary ->
                        directory(code = 101104)
                    else -> throw java.net.SocketTimeoutException("fixture timeout")
                }
            }
            try {
                repo.detail(seriesId)
                fail("Expected a retryable failure")
            } catch (error: IOException) {
                assertFalse(error is EpisodeDirectoryUnavailableException)
                assertEquals("完整分集暂不可用，请稍后重试", error.message)
                assertEquals(2, error.suppressed.size)
            }
        }
    }

    @Test fun cancellationStopsBeforeTryingAnotherDirectoryHost() {
        val scope = RequestScope()
        val requests = mutableListOf<Request>()
        val repo = repository(requests) {
            when (it.url.encodedPath) {
                "/reading/bookapi/multi-detail/v1/" -> multiDetail()
                else -> {
                    scope.cancel()
                    ""
                }
            }
        }
        try {
            scope.run { repo.detail(seriesId) }
            fail("Cancellation was swallowed")
        } catch (error: IOException) {
            assertEquals("请求已取消", error.message)
        }
        assertEquals(1, requests.count { it.url.encodedPath == "/reading/bookapi/directory/all_items/v/" })
    }

    @Test fun warmedDetailHandsOffTheCompleteDirectory() {
        val requests = mutableListOf<Request>()
        val repo = repository(requests) {
            when (it.url.encodedPath) {
                "/reading/bookapi/multi-detail/v1/" -> multiDetail()
                "/reading/bookapi/directory/all_items/v/" -> directory()
                else -> ""
            }
        }
        repo.warmDetail(seriesId)
        assertEquals(ids, repo.detail(seriesId).episodes)
        assertEquals(1, requests.count { it.url.encodedPath == "/reading/bookapi/directory/all_items/v/" })
    }

    @Test fun homeAndDiscoverFallbackToAppFeedWhenWebReturnsChallenge() {
        val requests = mutableListOf<Request>()
        val appDiscoveryPayload = JSONObject().put("code", 0).put("data", JSONObject().put(
            "video_data",
            JSONArray().put(
                JSONObject()
                    .put("series_id", "88001")
                    .put("title", "原生首页测试剧")
                    .put("cover", "https://example.test/cover88001.jpg"),
            ),
        ).put(
            "selector_rows",
            JSONArray().put(
                JSONObject()
                    .put("type", "genre")
                    .put(
                        "items",
                        JSONArray().put(
                            JSONObject().put("selector_item_id", "comic_series").put("show_name", "漫剧"),
                        ),
                    ),
            ),
        ).put("has_more", true).put("session_id", "s1").put("next_offset", 24)).toString()
        val repo = repository(requests) { req ->
            when (req.url.encodedPath) {
                "/category", "/category/comic-drama" -> webChallengeHtml()
                "/reading/distribution/category/landpage/v/" -> appDiscoveryPayload
                else -> error("Unexpected ${req.url}")
            }
        }
        val homePage = repo.home()
        assertEquals("88001", homePage.items.single().id)
        val discoverPage = repo.discover(DramaCategory.COMIC)
        assertEquals("88001", discoverPage.items.single().id)
    }

    @Test fun alternateDirectoryCanRecoverAnExplicitTitleRejection() {
        val requests = mutableListOf<Request>()
        val detail = repository(requests) {
            when {
                it.url.encodedPath == "/reading/bookapi/multi-detail/v1/" -> multiDetail()
                it.url.host == "api5-normal-sinfonlinea.fqnovel.com" -> directory(code = 101104)
                else -> directory()
            }
        }.detail(seriesId)
        assertEquals(ids, detail.episodes)
        assertEquals(2, requests.count { it.url.encodedPath == "/reading/bookapi/directory/all_items/v/" })
    }
}
