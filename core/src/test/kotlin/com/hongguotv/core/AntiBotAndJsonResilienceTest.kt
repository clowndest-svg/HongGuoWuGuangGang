// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AntiBotAndJsonResilienceTest {
    private val wafHtml = "<!doctype html><html><body>Access Denied by WAF</body></html>"

    private fun client(respond: (Request) -> Pair<Int, String>): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val (code, body) = respond(req)
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("fixture")
                .body(body.toResponseBody())
                .build()
        }.build()

    @Test
    fun wafHtml200MapsToIoExceptionAcrossAccountWebLoginRepoAndTimedComments() {
        val htmlHttp = client { 200 to wafHtml }
        val creds = AccountCredentials("sessionid=test", "123", "456")

        assertThrows(IOException::class.java) { CloudAccountClient(htmlHttp).profile(creds) }
        assertThrows(IOException::class.java) { AccountCredentials.fromJson(wafHtml) }
        assertThrows(IOException::class.java) { WebLogin(htmlHttp).qr() }

        val repo = ContentRepository(htmlHttp, playbackSession = PlaybackDeviceSession { DeviceRegister.Registered("333", "444") })
        assertThrows(IOException::class.java) { repo.searchSuggestions("重生") }
        assertThrows(IOException::class.java) { repo.producer("123456") }
        assertThrows(IOException::class.java) {
            ContentRepository.extractRouter("<script>window._ROUTER_DATA = {not_valid_json: [};</script>")
        }

        // TimedComments 处理 "data_list": null 不崩溃，且缺失 data/extra 抛 IOException
        val emptyDanmaku = JSONObject()
            .put("code", 0)
            .put(
                "data",
                JSONObject()
                    .put("extra", JSONObject().put("next_query_danmaku_list_time", 30_000L))
                    .put("data_list", JSONObject.NULL),
            )
        val parsed = TimedComments.parse(emptyDanmaku, "123456", "234567", 0, 90_000)
        assertEquals(0, parsed.getJSONArray("items").length())
        assertThrows(IOException::class.java) {
            TimedComments.parse(JSONObject().put("code", 0), "123456", "234567", 0, 90_000)
        }
    }

    @Test
    fun accountCredentialsFromJsonUsesOptStringForPartialDeviceFields() {
        val parsed = AccountCredentials.fromJson(
            """{"cookie":"sessionid=ok","device":{"device_id":"100","nullable_key":null,"num":42}}"""
        )
        assertEquals("sessionid=ok", parsed.cookie)
        assertEquals("", parsed.deviceId)
        assertEquals("", parsed.installId)
        assertEquals("100", parsed.device["device_id"])
        assertEquals("42", parsed.device["num"])
        assertFalse(parsed.device.containsKey("nullable_key"))
    }

    @Test
    fun recommendationFeedFallsThroughToBackupHostOnWafHtmlAndThrowsIoExceptionIfAllFail() {
        val validTab = JSONObject().put("code", 0).put(
            "data",
            JSONObject().put(
                "tab_item",
                JSONArray().put(
                    JSONObject()
                        .put("tab_type", 16)
                        .put("session_id", "s1")
                        .put("bottom_unlimited", true)
                        .put(
                            "cell_data",
                            JSONArray().put(
                                JSONObject().put(
                                    "cell_data",
                                    JSONArray().put(
                                        JSONObject().put(
                                            "video_data",
                                            JSONArray().put(
                                                JSONObject().put("series_id", "801").put("series_title", "备用节点剧")
                                            ),
                                        )
                                    ),
                                )
                            ),
                        )
                ),
            ),
        ).toString()

        val hosts = mutableListOf<String>()
        val fallbackHttp = client { req ->
            hosts += req.url.host
            if (hosts.size == 1) 200 to wafHtml else 200 to validTab
        }
        val page = RecommendationFeed(fallbackHttp).page(1)
        assertEquals(listOf("801"), page.items.map { it.id })
        assertEquals(2, hosts.size)
        assertNotEquals(hosts[0], hosts[1])

        // 全部 3 个节点都返回 WAF HTML 时必须抛出 IOException（而非 JSONException）。
        val allBlockedHosts = mutableListOf<String>()
        val allBlocked = client { req ->
            allBlockedHosts += req.url.host
            200 to wafHtml
        }
        assertThrows(IOException::class.java) { RecommendationFeed(allBlocked).page(1) }
        assertEquals(3, allBlockedHosts.size)
        assertEquals(3, allBlockedHosts.distinct().size)
    }

    @Test
    fun recommendationFeedCapsGetFilterIdsTo120WhileKeeping540LocalDedup() {
        val tabEntry = JSONObject().put("code", 0).put(
            "data",
            JSONObject().put(
                "tab_item",
                JSONArray().put(
                    JSONObject()
                        .put("tab_type", 16)
                        .put("session_id", "s1")
                        .put("bookstore_id", "8001")
                        .put("client_template", 7)
                        .put("version_tag", "v7")
                        .put("bottom_unlimited", true)
                        .put(
                            "cell_data",
                            JSONArray().put(
                                JSONObject()
                                    .put("cell_id", "9001")
                                    .put(
                                        "cell_data",
                                        JSONArray().put(
                                            JSONObject().put(
                                                "video_data",
                                                JSONArray().put(
                                                    JSONObject()
                                                        .put("series_id", "7000000000000000999")
                                                        .put("series_title", "首屏剧")
                                                ),
                                            )
                                        ),
                                    )
                            ),
                        )
                ),
            ),
        ).toString()

        val cursor = RecommendationCursor()
        // 塞入 540 个 19 位 ID：最旧的是 ...0000，最新的是 ...0539
        val initialIds = (0 until 540).map { i -> "710000000000000${i.toString().padStart(4, '0')}" }
        cursor.remember(initialIds)
        assertEquals(540, cursor.seenIds().size)

        val cellRequests = mutableListOf<Request>()
        val http = client { req ->
            if (req.url.encodedPath == "/reading/bookapi/bookmall/tab/v1/") {
                200 to tabEntry
            } else {
                cellRequests += req
                // 返回一个最旧的已看 ID（应在本地 540 去重中被过滤）+ 一个全新 ID
                val cellPayload = JSONObject().put("code", 0).put(
                    "data",
                    JSONObject()
                        .put("session_id", "cell-s1")
                        .put("next_offset", 6)
                        .put(
                            "cell_view",
                            JSONObject().put(
                                "cell_data",
                                JSONArray().put(
                                    JSONObject().put(
                                        "video_data",
                                        JSONArray()
                                            .put(JSONObject().put("series_id", initialIds[1]).put("series_title", "已看旧剧"))
                                            .put(JSONObject().put("series_id", "7200000000000000001").put("series_title", "全新剧")),
                                    )
                                ),
                            ),
                        ),
                ).toString()
                200 to cellPayload
            }
        }
        val feed = RecommendationFeed(http, cursor = cursor)
        feed.page(1) // page(1) 加入 7000000000000000999，淘汰 initialIds[0]，本地仍保留 initialIds[1..539] + 999 共 540 个
        val page2 = feed.page(2)

        assertEquals(1, cellRequests.size)
        val cellReq = cellRequests.single()
        val filterIds = cellReq.url.queryParameter("filter_ids")!!.split(",")
        assertEquals(RecommendationFeed.MAX_GET_FILTER_IDS, filterIds.size)
        assertTrue("GET URL should stay < 3.5 KB, got ${cellReq.url.toString().length}", cellReq.url.toString().length < 3500)
        // 携带的应是最新的 120 个 ID（末尾是 page(1) 刚看到的 7000000000000000999）
        assertEquals("7000000000000000999", filterIds.last())
        assertFalse(initialIds[1] in filterIds)
        // 虽然 initialIds[1] 不在 GET filter_ids 中，但本地 540 去重仍然将其滤除！
        assertEquals(listOf("7200000000000000001"), page2.items.map { it.id })
        assertEquals(540, cursor.seenIds().size)
    }

    @Test
    fun homeAndDiscoverFallBackToAppCatalogOnHttp444403And429() {
        val appDiscoveryPayload = JSONObject().put("code", 0).put(
            "data",
            JSONObject()
                .put("has_more", false)
                .put(
                    "selector_rows",
                    JSONArray().put(
                        JSONObject()
                            .put("type", "genre")
                            .put(
                                "items",
                                JSONArray().put(
                                    JSONObject()
                                        .put("selector_item_id", "short_play")
                                        .put("show_name", "短剧")
                                ),
                            )
                    ),
                )
                .put(
                    "video_data",
                    JSONArray().put(
                        JSONObject()
                            .put("series_id", "555111")
                            .put("title", "兜底短剧")
                            .put("episode_cnt", 50)
                    ),
                ),
        ).toString()

        for (blockedCode in listOf(444, 403, 429)) {
            val http = client { req ->
                if (req.url.host == "hongguoduanju.com") blockedCode to "blocked"
                else 200 to appDiscoveryPayload
            }
            val repo = ContentRepository(http, sleep = {})
            assertEquals("555111", repo.home(1, ContentType.SHORT).items.single().id)
            assertEquals("555111", repo.discover(DramaCategory.REAL).items.single().id)
        }
    }

    @Test
    fun warmDetailNeverCachesBlankTitleDetail() {
        val metaCalls = AtomicInteger()
        val http = client { req ->
            when {
                req.url.encodedPath.contains("/directory/all_items/") ->
                    200 to """{"code":0,"data":{"item_data_list":[{"item_id":"1001"},{"item_id":"1002"}]}}"""
                req.url.encodedPath.contains("/multi-detail/") -> {
                    val call = metaCalls.incrementAndGet()
                    if (call <= 2) 500 to "down"
                    else 200 to """{"code":0,"data":[{"book_id":"90001","book_name":"恢复后的真实剧名"}]}"""
                }
                else -> 444 to "blocked"
            }
        }
        val repo = ContentRepository(http, sleep = {})
        // 首次 warmDetail 时元数据全部失败 -> 返回空标题 Detail，不得写入 warmDetails 缓存
        repo.warmDetail("90001")
        // 随后正式 detail() 应重新拉取并拿到真实剧名
        val detail = repo.detail("90001")
        assertEquals("恢复后的真实剧名", detail.series.title)
        assertEquals(listOf("1001", "1002"), detail.episodes)
    }

    @Test
    fun searchRethrowsInterruptedIoExceptionAndAvoidsDuplicateAppSearchOn444() {
        // 1) Cancellation (InterruptedIOException) 必须立即抛出，不进入官网兜底
        val cancelPaths = mutableListOf<String>()
        val cancelHttp = OkHttpClient.Builder().addInterceptor { chain ->
            cancelPaths += chain.request().url.encodedPath
            throw InterruptedIOException("cancelled")
        }.build()
        val cancelRepo = ContentRepository(
            cancelHttp,
            playbackSession = PlaybackDeviceSession { DeviceRegister.Registered("333", "444") },
            sleep = {},
        )
        assertThrows(InterruptedIOException::class.java) { cancelRepo.search("修仙", 1, ContentType.SHORT) }
        assertEquals(listOf("/reading/bookapi/search/tab/v"), cancelPaths)

        // 2) appSearch 失败后官网返回 444：绝不重复触发第二次 appSearch
        val appCalls = AtomicInteger()
        val webCalls = AtomicInteger()
        val fallbackHttp = client { req ->
            if (req.url.encodedPath == "/reading/bookapi/search/tab/v") {
                appCalls.incrementAndGet()
                500 to "app error"
            } else {
                webCalls.incrementAndGet()
                444 to "Access Denied"
            }
        }
        val repo = ContentRepository(
            fallbackHttp,
            playbackSession = PlaybackDeviceSession { DeviceRegister.Registered("333", "444") },
            sleep = {},
        )
        val err = assertThrows(ContentHttpException::class.java) { repo.search("短剧", 1, ContentType.SHORT) }
        assertEquals(444, err.statusCode)
        assertEquals(1, appCalls.get())
        assertEquals(1, webCalls.get())
    }
}
