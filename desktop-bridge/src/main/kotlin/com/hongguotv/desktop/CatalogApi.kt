// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import com.hongguotv.core.*
import org.json.JSONArray
import org.json.JSONObject

internal fun series(value: JSONObject) = Series(
    value.id("id"), value.getString("title"), value.optString("cover"), value.optString("description"),
    value.optString("badge"), value.optString("tags"),
)

internal fun relatedJson(row: RelatedWork) = json(
    "series" to row.series.toJson(), "season" to row.season, "seasonIndex" to row.seasonIndex,
    "upcoming" to row.upcoming, "rawTag" to row.rawTag, "label" to row.label,
)

private fun rankingJson(row: ComicRanking) = json(
    "positions" to JSONObject(row.positions.mapValues { (_, rank) ->
        json("rank" to rank.rank, "heat" to rank.heat, "metrics" to rank.metrics)
    }),
    "totalPages" to row.totalPages, "updatedText" to row.updatedText,
)

/** 桌面目录接口只负责请求参数、连续分页会话与 core 模型的 JSON 输出。 */
internal class CatalogApi(
    private val repository: ContentRepository,
    private val local: LocalState,
    private val account: AccountApi,
    private val playbackDevice: PlaybackDeviceSession,
) {
    private val sources = mutableMapOf<String, DramaFeedState>()
    private var feedAccount: AccountCredentials? = null
    private val publicComments = PublicComments(repository.http)
    private val timedComments = TimedComments(repository.http, playbackDevice)

    private val pending = mutableMapOf<String, RequestScope>()

    /** 每类查询只交付最后一次结果，取消会传到 Core 的并行搜索请求。 */
    private fun latest(key: String, action: () -> JSONObject): JSONObject {
        val scope = RequestScope()
        synchronized(pending) { pending.put(key, scope) }?.cancel()
        try {
            return scope.run(action)
        } finally {
            if (!synchronized(pending) { pending.remove(key, scope) })
                throw HttpFailure(409, "查询已被更新", "STALE_REQUEST")
        }
    }

    fun feed(query: Map<String, String>): JSONObject {
        val source = query["source"] ?: "recommend"
        val category = when (source) {
            "recommend" -> null
            "real-drama" -> DramaCategory.REAL
            "comic-drama" -> DramaCategory.COMIC
            else -> throw HttpFailure(400, "不支持的推荐来源")
        }
        val credentials = account.credentials()
        val feed = synchronized(sources) {
            if (feedAccount !== credentials) {
                sources.clear()
                feedAccount = credentials
            }
            if (query["reset"] == "1") sources.remove(source)
            sources.getOrPut(source) { DramaFeedState().apply { category?.let(::select) } }
        }
        return synchronized(feed) { feedPage(source, feed, credentials, category) }
    }

    private fun feedPage(source: String, feed: DramaFeedState, credentials: AccountCredentials?,
                         category: DramaCategory?): JSONObject {
        val page = feed.page + 1
        if (!feed.hasMore || page > 100) return catalog(CatalogPage(emptyList(), false))
        val result = RecommendationFeed(repository.http, credentials, feed.recommendationCursor, category, playbackDevice).page(page)
        if (account.credentials() !== credentials || synchronized(sources) { sources[source] !== feed })
            throw HttpFailure(409, "推荐列表已更新", "STALE_REQUEST")
        feed.append(result, page)
        return catalog(result.copy(hasMore = feed.hasMore && page < 100))
    }

    fun discovery(query: Map<String, String>) = latest("discovery") {
        val selection = DiscoverySelection(query.filterKeys { it in DiscoverySelection.labels }.filterValues(String::isNotBlank))
        val offset = query.number("offset", 0, 0..Int.MAX_VALUE)
        val cursor = if (offset == 0) null else DiscoveryCursor(offset, query.required("session"), query.number("page", 2, 2..100))
        val result = repository.filteredDiscovery(selection, cursor)
        val nextObj = result.next?.let { json("offset" to it.offset, "session" to it.session, "page" to it.page) }
        json(
            "items" to rows(result.items), "hasMore" to (result.next != null),
            "groups" to JSONArray(result.groups.map { group ->
                json("type" to group.type, "label" to group.label,
                    "options" to JSONArray(group.options.map { json("id" to it.id, "label" to it.label) }))
            }),
            "next" to nextObj,
            "nextCursor" to nextObj,
        )
    }

    fun search(query: Map<String, String>) = latest("search") {
        catalog(repository.searchAll(query.required("keyword", 80), query.number("page", 1, 1..100),
            parallelTabs = true, skipBlockedWebsite = true))
    }

    fun suggest(query: Map<String, String>) = latest("suggest") {
        json("items" to JSONArray(repository.searchSuggestions(query.required("keyword", 80))))
    }

    fun ranking(query: Map<String, String>) = latest("ranking") {
        val board = RankBoard.valueOf((query["board"] ?: "ALL").uppercase())
        val rank = repository.rankSnapshot(board, query["fresh"] == "1")
        val rJson = rankingJson(rank.ranking)
        json(
            "board" to board.name,
            "items" to rows(rank.items),
            "ranking" to rJson,
            "positions" to rJson.getJSONObject("positions"),
            "topics" to JSONArray(rank.topics),
        )
    }

    fun detail(query: Map<String, String>) = latest("detail") {
        val id = query.id("seriesId")
        val fresh = query["fresh"] == "1"
        val detail = repository.detail(id, fresh)
        // 旧客户端保留内联结果，4B 用 includeRelated=0 独立加载关联作品。
        val result = if (query["includeRelated"] == "0") emptyRelated()
            else runCatching { relatedRows(detail.series, fresh) }.getOrElse {
                emptyRelated().put("relatedError", "RELATED_FAILED")
            }
        result.put("series", detail.series.toJson()).put("episodes", JSONArray(detail.episodes))
    }

    private fun emptyRelated() = json("related" to JSONArray(), "nextUpcomingSeason" to null)

    fun related(query: Map<String, String>) = latest("related") {
        val id = query.id("seriesId")
        relatedRows(repository.detail(id).series, query["fresh"] == "1").put("seriesId", id)
    }

    private fun relatedRows(current: Series, fresh: Boolean): JSONObject {
        val visible = repository.related(current.id, fresh).filterNot { local.hidden(it.series.id) }
            .distinctBy { it.series.id }
        val ordered = RelatedWorks.ordered(current, visible)
        return json("related" to JSONArray(ordered.map(::relatedJson)),
            "nextUpcomingSeason" to RelatedWorks.nextUpcomingSeason(current, ordered)?.let(::relatedJson))
    }

    fun producer(query: Map<String, String>): JSONObject {
        val id = query.id("seriesId")
        val producer = repository.producer(id) ?: return json("producer" to null, "items" to JSONArray(), "works" to JSONArray())
        val works = repository.relatedProducerWorks(producer, repository.detail(id).series)
        val worksArr = rows(works)
        return json("producer" to json("id" to producer.id, "name" to producer.name), "items" to worksArr, "works" to worksArr)
    }

    fun comments(query: Map<String, String>) = publicComments.read(query.id("seriesId"), query.id("episodeId"))

    fun danmaku(query: Map<String, String>): JSONObject {
        val start = query["startMs"]?.let { it.toLongOrNull() ?: throw HttpFailure(400, "开始时间无效") } ?: 0L
        require(start in 0L until 7_200_000L) { "开始时间必须位于有效片长范围内" }
        val defaultEnd = (start + 600_000L).coerceAtMost(7_200_000L).toInt()
        val end = query.number("durationMs", defaultEnd, 1..7_200_000).toLong()
        require(end > start) { "结束时间必须大于开始时间" }
        return timedComments.read(
            query.id("seriesId"), query.id("episodeId"), start,
            end, query["cursor"].orEmpty(),
        )
    }

    private fun rows(items: List<Series>) = JSONArray(items.distinctBy { it.id }.filterNot { local.hidden(it.id) }.map(Series::toJson))

    private fun catalog(page: CatalogPage) = json(
        "items" to rows(page.items), "hasMore" to page.hasMore, "ranking" to page.ranking?.let(::rankingJson),
        "discovery" to page.discovery?.let { info ->
            json("totalPages" to info.totalPages, "pageSize" to info.pageSize, "total" to info.total,
                "topics" to JSONArray(info.topics.map { json("id" to it.id, "label" to it.label) }))
        },
        "trialHints" to JSONObject(page.trialHints.filterKeys { !local.hidden(it) }.mapValues { (_, hint) ->
            json("episodeId" to hint.episodeId, "episodeCount" to hint.episodeCount)
        }),
    )
}

internal fun Map<String, String>.required(key: String, max: Int = 4096): String =
    get(key)?.takeIf { it.isNotBlank() && it.length <= max } ?: throw HttpFailure(400, "$key 参数无效")

internal fun Map<String, String>.id(key: String) = required(key, 80).also(::validateId)

internal fun Map<String, String>.number(key: String, default: Int, limits: IntRange): Int =
    get(key)?.let { it.toIntOrNull()?.takeIf(limits::contains) ?: throw HttpFailure(400, "$key 参数无效") } ?: default
