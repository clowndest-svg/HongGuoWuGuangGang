// SPDX-License-Identifier: GPL-3.0-only
// Account endpoint shapes referenced from charlie901208/HGTV feat/phone-login, 2026-10-21.
package com.hongguotv.core

// 账户云端数据访问：封装账户相关请求与返回数据。

import java.io.IOException
import java.io.InterruptedIOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** 统一解析 JSON 对象并将 `org.json.JSONException` 转换为 `IOException`，防止 WAF HTML/截断正文触发未捕获运行时崩溃。 */
internal fun parseJsonObject(raw: String, message: String): JSONObject =
    try {
        JSONObject(raw)
    } catch (e: JSONException) {
        throw IOException(message, e)
    }

data class AccountCredentials(
    val cookie: String,
    val deviceId: String = "",
    val installId: String = "",
    val device: Map<String, String> = emptyMap(),
) {
    fun toJson() =
        JSONObject()
            .put("cookie", cookie)
            .put("deviceId", deviceId)
            .put("installId", installId)
            .put("device", JSONObject(device))
            .toString()

    override fun toString() = "AccountCredentials([redacted])"

    companion object {
        fun fromJson(value: String): AccountCredentials {
            val json = parseJsonObject(value, "账号凭据格式异常")
            val cookie = if (json.isNull("cookie")) "" else json.optString("cookie", "")
            val device = json.optJSONObject("device") ?: JSONObject()
            val deviceMap = linkedMapOf<String, String>()
            val keys = device.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (!device.isNull(key)) deviceMap[key] = device.optString(key, "")
            }
            return AccountCredentials(
                cookie,
                json.str("deviceId"),
                json.str("installId"),
                deviceMap,
            )
        }
    }
}

internal object AccountCredentialsParser {
    fun parseHeader(value: String) = AccountCredentials(value)
}

data class CloudProfile(val id: String, val nickname: String)

/**
 * 会话有效，但这个手机号还没有红果阅读业务账号（`biz_user_id` 为空）。
 *
 * 2026-11-03 实机：三个手机号里两个老账号可登录，一个新的号短信登录成功、会话也拿到了，
 * 但 `/reading/user/info/v1/` 返回的 `biz_user_id` 为空——该号从未在红果 App 侧建立账号资料。
 * 与客户端登录链路无关，提示应先到官方 App 登录一次。
 */
class AccountNotProvisionedException :
    IOException("该手机号还没有红果账号资料，请先用官方红果 App 登录一次再回来试（或改用扫码）")

data class CloudProgress(
    val series: Series,
    val episodeId: String,
    val episodeIndex: Int,
    val position: Long,
    val duration: Long,
    val updatedAt: Long,
    val episodeCount: Int = 0,
)

internal class EmptyAccountResponseException(val detail: String) :
    IOException("账号接口返回空响应，请稍后重试")

internal fun cloudResponse(response: okhttp3.Response): String {
    if (!response.isSuccessful) throw IOException("账号请求失败（HTTP ${response.code}）")
    val body = response.body ?: throw IOException("账号接口响应为空")
    val limit = 2 * 1024 * 1024L
    if (body.contentLength() > limit) throw IOException("账号接口响应过大")
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    val input = body.byteStream()
    while (out.size() <= limit) {
        val n = input.read(buffer)
        if (n < 0) break
        out.write(buffer, 0, n)
    }
    val bytes = out.toByteArray()
    if (bytes.size > limit) throw IOException("账号接口响应过大")
    val text = String(bytes, Charsets.UTF_8)
    if (text.isBlank()) {
        val protocol = if (response.protocol == okhttp3.Protocol.HTTP_2) "h2" else "h1"
        throw EmptyAccountResponseException("HTTP ${response.code}/${bytes.size}B/$protocol")
    }
    return text
}

data class CloudFavorite(val series: Series, val collectedAt: Long)

data class CloudReservation(
    val series: Series,
    val online: Boolean,
    val publishAt: Long,
    val publishText: String = "",
    val itemId: String = "",
    val itemType: Int = 3,
)

data class ReservationPage(val rows: List<CloudReservation>, val hasMore: Boolean)

class CloudAccountClient(private val http: OkHttpClient) {
    private val noRetryHttp: OkHttpClient by lazy {
        http.newBuilder().retryOnConnectionFailure(false).build()
    }

    fun registerDevice(): DeviceRegister.Registered? {
        return http.newCall(DeviceRegister.request(VendorConstants.device)).execute().use {
            DeviceRegister.parse(cloudResponse(it), it.headers("Set-Cookie"))
        }
    }

    private fun json(
        credentials: AccountCredentials,
        path: String,
        params: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        gzip: Boolean = false,
    ): JSONObject {
        val device =
            VendorConstants.device.toMutableMap().apply {
                credentials.device.forEach { (k, v) -> if (v.isNotBlank()) put(k, v) }
                if (credentials.deviceId.isNotBlank()) put("device_id", credentials.deviceId)
                if (credentials.installId.isNotBlank()) put("iid", credentials.installId)
                for (key in
                    listOf(
                        "version_code",
                        "manifest_version_code",
                        "update_version_code",
                        "pv_player",
                    )) put(key, if (body != null) "73932" else "72232")
                put("version_name", if (body != null) "7.3.9.32" else "7.2.2.32")
            }
        val wireBody =
            if (gzip && body != null)
                java.io
                    .ByteArrayOutputStream()
                    .apply { java.util.zip.GZIPOutputStream(this).use { it.write(body) } }
                    .toByteArray()
            else body
        val signed =
            Signer(device = device)
                .sign("https://api5-normal-sinfonlinea.fqnovel.com$path", device + params, wireBody)
        val request = Request.Builder().url(signed.url).header("Cookie", credentials.cookie)
        signed.headers.forEach { (k, v) -> request.header(k, v) }
        if (wireBody != null)
            request.post(wireBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (gzip) request.header("Content-Encoding", "gzip")
        val transport = if (wireBody != null) noRetryHttp else http
        return transport.newCall(request.build()).execute().use { response ->
            val text = try {
                cloudResponse(response)
            } catch (error: EmptyAccountResponseException) {
                // 只暴露固定阶段与传输结果，不携带请求地址、账号、Cookie 或设备身份。
                val stage = when (path) {
                    "/reading/user/info/v1/" -> "账号资料"
                    "/reading/bookapi/read_progress/list/v1/" -> "云端历史列表"
                    "/reading/bookapi/multi-detail/v1/" -> "云端剧集资料"
                    else -> "账号"
                }
                throw IOException("${stage}接口返回空响应（${error.detail}），可刷新重试；持续失败可尝试重新登录")
            }
            val json = parseJsonObject(text, "账号接口响应格式异常，请稍后重试")
            val code = json.optInt("code", -1)
            if (code != 0) throw IOException("账号接口不可用（错误码 $code），请重新登录或稍后重试")
            json
        }
    }

    fun profile(credentials: AccountCredentials): CloudProfile {
        val data =
            json(credentials, "/reading/user/info/v1/").optJSONObject("data")
                ?: throw IOException("账号资料为空")
        val id = data.str("biz_user_id")
        if (id.isBlank()) throw AccountNotProvisionedException()
        return CloudProfile(id, data.str("user_name").ifBlank { "红果用户" })
    }

    fun history(credentials: AccountCredentials): List<CloudProgress> {
        val data =
            json(
                credentials,
                "/reading/bookapi/read_progress/list/v1/",
                mapOf("book_types" to "2", "limit" to "50"),
            )
        val rows =
            data.optJSONArray("video_data")
                ?: data.optJSONObject("data")?.optJSONArray("video_data")
                ?: throw IOException("云端历史数据格式已变化")
        val progress = parseProgress(rows)
        if (progress.isEmpty()) return emptyList()
        val details =
            try {
                json(
                    credentials,
                    "/reading/bookapi/multi-detail/v1/",
                    mapOf(
                        "book_id" to progress.map { it.series.id }.joinToString(","),
                        "book_type" to "2",
                    ),
                ).optJSONArray("data")
            } catch (_: IOException) {
                // 批量剧集元数据补全失败时降级保留已有观看进度与占位标题，不丢弃整份云端历史。
                RequestScope.ensureActive()
                null
            }
        val series =
            details?.objects().orEmpty().associate { row ->
                row.str("book_id") to
                    Series(
                        row.str("book_id"),
                        row.str("book_name"),
                        cleanUrl(row.str("thumb_url")),
                        row.str("abstract"),
                        episodeBadge(row),
                    )
            }
        return progress.map {
            it.copy(series = series[it.series.id] ?: it.series.copy(title = "剧集 ${it.series.id}"))
        }
    }

    /** Read-only video shelf. Protocol reference: charlie901208/HGTV AccountParser.favorites. */
    fun favorites(credentials: AccountCredentials): List<CloudFavorite> =
        parseFavorites(json(credentials, "/reading/bookapi/bookshelf/video/info/v1/"))

    /**
     * Video shelf only (novel bookshelf/add can acknowledge without changing video favorites).
     * Protocol reference: HGTV videoShelf public request model. No automatic retry: callers must
     * read the shelf back before reporting success.
     */
    fun setFavorite(credentials: AccountCredentials, seriesId: String, add: Boolean) {
        require(seriesId.matches(Regex("[0-9]{1,30}"))) { "剧集编号无效" }
        val entry =
            JSONObject()
                .put("book_id", seriesId)
                .put("book_type", 2)
                .put("modify_time", System.currentTimeMillis())
                .put("video_shelf_operate_type", if (add) 0 else 1)
        if (!add) entry.put("group_name", "")
        val body =
            JSONObject()
                .put("is_cancelled", false)
                .put("update_bookshelf_video_list", JSONArray().put(entry))
        if (add)
            body.put(
                "shark_extra",
                JSONObject()
                    .put("enter_from", "MainFragmentActivity")
                    .put("previous_page", "")
                    .put("page_list", "MainFragmentActivity")
                    .put("is_active_behavior", "true")
                    .put("inactive_type", "0"),
            )
        json(
            credentials,
            "/reading/bookapi/bookshelf/video/update/v1/",
            body = body.toString().toByteArray(),
        )
    }

    fun reservations(credentials: AccountCredentials, online: Boolean): List<CloudReservation> =
        reservationsPage(credentials, online).rows

    /** 按上线状态分页读取预约，已上线的剧集可补齐集数。 */
    fun reservationsPage(
        credentials: AccountCredentials,
        online: Boolean,
        offset: Int = 0,
        limit: Int = 20,
    ): ReservationPage {
        val pageOffset = offset.coerceAtLeast(0).toString()
        val raw =
            json(
                credentials,
                "/reading/user/subscribe/list/v0/",
                mapOf(
                    "offset" to pageOffset,
                    "limit" to limit.coerceIn(1, 50).toString(),
                    "is_online" to online.toString(),
                    "tab_type" to "13",
                    "subscribe_order_type" to "0",
                    "swipe_type" to "0",
                    "need_calendar_schema" to "false",
                    "subscribe_offset" to pageOffset,
                ),
            )
        val rows = parseReservations(raw, online)
        val hasMore = raw.optJSONObject("data")?.optBoolean("has_more", rows.size >= limit) ?: (rows.size >= limit)
        if (!online) return ReservationPage(rows, hasMore)
        val missing =
            rows.filter { EpisodeSummary.total(it.series.badge) == 0 }.map { it.series.id }
        if (missing.isEmpty()) return ReservationPage(rows, hasMore)
        // Optional batch metadata: its failure must not hide a valid reservation list.
        val totals =
            runCatching {
                    json(
                            credentials,
                            "/reading/bookapi/multi-detail/v1/",
                            mapOf("book_id" to missing.joinToString(","), "book_type" to "2"),
                        )
                        .optJSONArray("data")
                        ?.objects()
                        .orEmpty()
                        .associate { it.str("book_id") to episodeBadge(it) }
                }
                .getOrDefault(emptyMap())
        val enriched = rows.map { row ->
            totals[row.series.id]
                ?.takeIf { it.isNotBlank() }
                ?.let { row.copy(series = row.series.copy(badge = it)) } ?: row
        }
        return ReservationPage(enriched, hasMore)
    }

    /**
     * SearchUncoverSubscribeRequest fields come from the official RPC model. code=0 only
     * acknowledges the write; account-list confirmation is a separate operation.
     */
    fun reserve(credentials: AccountCredentials, work: RelatedWork) {
        val clean = normalizeReservationKey(work.series.id)
        require(work.upcoming && clean.matches(Regex("[0-9]{1,19}"))) { "预约编号无效" }
        val id = clean.toBigIntegerOrNull() ?: throw IllegalArgumentException("预约编号无效")
        writeReservation(credentials, id, opType = 1)
    }

    /** 待上线列表可能用 reservation: 前缀标识预约条目。 */
    @JvmOverloads
    fun unreserve(credentials: AccountCredentials, seriesId: String, itemType: Int = 3) {
        val clean = normalizeReservationKey(seriesId)
        require(clean.matches(Regex("[0-9]{1,19}"))) { "预约编号无效" }
        val id = clean.toBigIntegerOrNull() ?: throw IllegalArgumentException("预约编号无效")
        writeReservation(credentials, id, opType = 2, itemType = itemType.takeIf { it > 0 } ?: 3)
    }

    /**
     * 取消预约并执行双分组（已上线 + 待上线）回读确认；仅当两组均成功返回且均不含目标条目时
     * 才声明 `confirmed = true`（严格 `&&`）。若初次未确认且提供了不同的 [alternateId]，会补发
     * 一次兜底取消并在等待 [readbackDelayMs] 后复查。
     */
    @JvmOverloads
    fun unreserveWithReadback(
        credentials: AccountCredentials,
        seriesId: String,
        alternateId: String? = null,
        itemType: Int = 3,
        limit: Int = 30,
        readbackDelayMs: Long = 750L,
        onSleep: (Long) -> Unit = Thread::sleep,
    ): ReservationUnreserveResult {
        val cleanPrimary = normalizeReservationKey(seriesId)
        val cleanAlt =
            alternateId
                ?.let(::normalizeReservationKey)
                ?.takeIf { it.isNotEmpty() && it != cleanPrimary }

        unreserve(credentials, seriesId, itemType)

        fun fetchGroup(online: Boolean): ReservationPage? =
            try {
                reservationsPage(credentials, online = online, offset = 0, limit = limit)
            } catch (e: InterruptedIOException) {
                if (Thread.currentThread().isInterrupted) throw e
                RequestScope.ensureActive()
                null
            } catch (_: IOException) {
                RequestScope.ensureActive()
                null
            }

        fun fetchBoth(): Pair<ReservationPage?, ReservationPage?> =
            fetchGroup(online = true) to fetchGroup(online = false)

        fun stillPresent(online: ReservationPage?, pending: ReservationPage?): Boolean {
            val all = online?.rows.orEmpty() + pending?.rows.orEmpty()
            return all.any { row ->
                reservationMatches(row, cleanPrimary) ||
                    (cleanAlt != null && reservationMatches(row, cleanAlt))
            }
        }

        var (online, pending) = fetchBoth()
        var confirmed = online != null && pending != null && !stillPresent(online, pending)
        if (!confirmed) {
            if (cleanAlt != null && cleanAlt.matches(Regex("[0-9]{1,19}"))) {
                runCatching { unreserve(credentials, cleanAlt, 3) }
            }
            if (readbackDelayMs > 0L) onSleep(readbackDelayMs)
            val (retryOnline, retryPending) = fetchBoth()
            confirmed =
                retryOnline != null &&
                    retryPending != null &&
                    !stillPresent(retryOnline, retryPending)
            online = retryOnline ?: online
            pending = retryPending ?: pending
        }
        return ReservationUnreserveResult(confirmed = confirmed, online = online, pending = pending)
    }

    private fun writeReservation(credentials: AccountCredentials, id: Number, opType: Int, itemType: Int = 3) {
        val body =
            JSONObject()
                .put("item_id", id)
                .put("item_type", itemType)
                .put("op_type", opType)
                .put("subscribe_source", 0)
                .toString()
                .toByteArray()
        json(credentials, "/reading/bookapi/search/uncover_subscribe/v1/", body = body, gzip = true)
    }

    fun upload(credentials: AccountCredentials, progress: CloudProgress, episodeCount: Int) {
        require(
            progress.series.id.matches(Regex("[0-9]{1,30}")) &&
                progress.episodeId.matches(Regex("[0-9]{1,30}"))
        )
        val entry =
            JSONObject()
                .put("book_id", progress.series.id)
                .put("item_id", progress.episodeId)
                .put("vid_index", progress.episodeIndex + 1)
                .put("current_play_time", progress.position.coerceAtLeast(0))
                .put("current_total_time", progress.duration.coerceAtLeast(0))
                .put("episode_count", episodeCount)
                .put("read_timestamp_ms", progress.updatedAt)
                .put("book_type", 2)
                .put(
                    "progress_rate",
                    if (progress.duration > 0)
                        (progress.position.toDouble() / progress.duration)
                            .coerceIn(0.0, 1.0)
                            .toString()
                    else "0",
                )
                .put("player_cumulative_total_duration", progress.position.coerceAtLeast(0))
        val body =
            JSONObject()
                .put("books", JSONArray().put(entry))
                .put("write_mode", 1)
                .toString()
                .toByteArray()
        json(credentials, "/reading/bookapi/read_progress/upload/v1/", body = body)
    }

    companion object {
        private fun episodeBadge(row: JSONObject): String {
            val count =
                listOf("episode_cnt", "episode_count", "drama_chapter_number")
                    .map { row.optInt(it) }
                    .firstOrNull { it > 0 } ?: 0
            return if (count > 0) "全 $count 集" else ""
        }

        fun parseFavorites(raw: JSONObject): List<CloudFavorite> {
            val data = raw.optJSONObject("data") ?: throw IOException("账户收藏数据格式已变化")
            if (!data.has("video_shelf_info")) throw IOException("账户收藏列表格式已变化")
            val rows =
                if (data.isNull("video_shelf_info")) JSONArray()
                else data.optJSONArray("video_shelf_info") ?: throw IOException("账户收藏列表格式已变化")
            val result =
                rows.objects().mapNotNull { row ->
                    val video = row.optJSONObject("video_data") ?: row
                    val id =
                        video
                            .str("series_id")
                            .ifBlank { row.str("series_id") }
                            .ifBlank { row.str("book_id") }
                    val title =
                        row.str("series_title")
                            .ifBlank { video.str("title") }
                            .ifBlank { row.str("book_name") }
                    if (!id.matches(Regex("[0-9]{1,30}")) || title.isBlank()) return@mapNotNull null
                    val cover =
                        row.str("series_cover_url")
                            .ifBlank { video.str("cover") }
                            .ifBlank { video.str("cover_url") }
                            .ifBlank { video.str("thumb_url") }
                            .ifBlank { row.str("thumb_url") }
                    val count =
                        video.optInt(
                            "episode_cnt",
                            video.optInt("episode_count", row.optInt("episode_cnt")),
                        )
                    val tags =
                        runCatching {
                                JSONArray(row.str("category_schema"))
                                    .objects()
                                    .map { it.str("name") }
                                    .filter(String::isNotBlank)
                                    .take(5)
                                    .joinToString(" · ")
                            }
                            .getOrDefault("")
                            .ifBlank { video.str("category") }
                    val stamp =
                        row.optLong("collect_time").coerceAtLeast(0).let {
                            if (it in 1..9999999999L) it * 1000 else it
                        }
                    CloudFavorite(
                        Series(
                            id,
                            title,
                            cleanUrl(cover),
                            row.str("series_intro")
                                .ifBlank { video.str("video_desc") }
                                .ifBlank { row.str("abstract") },
                            if (count > 0) "全 $count 集" else "",
                            tags,
                        ),
                        stamp,
                    )
                }
            if (rows.length() > 0 && result.isEmpty()) throw IOException("账户收藏条目格式已变化")
            return result.sortedByDescending { it.collectedAt }.distinctBy { it.series.id }
        }

        /** 判断某条预约记录是否与给定剧集/预约编号匹配（忽略 reservation: 前缀并兼容外层 item_id）。 */
        fun reservationMatches(row: CloudReservation, targetId: String): Boolean {
            val cleanTarget = normalizeReservationKey(targetId)
            if (cleanTarget.isEmpty()) return false
            val cleanSeries = normalizeReservationKey(row.series.id)
            val cleanItem = normalizeReservationKey(row.itemId)
            return cleanSeries == cleanTarget || (cleanItem.isNotEmpty() && cleanItem == cleanTarget)
        }

        fun parseReservations(raw: JSONObject, online: Boolean): List<CloudReservation> {
            val data = raw.optJSONObject("data") ?: throw IOException("预约数据格式已变化，请稍后重试")
            // A null list is the upstream's empty category; missing/non-array data is an error.
            if (!data.has("subscribe_items")) throw IOException("预约列表格式已变化，请稍后重试")
            val rows =
                if (data.isNull("subscribe_items")) JSONArray()
                else data.optJSONArray("subscribe_items") ?: throw IOException("预约列表格式已变化，请稍后重试")
            val result =
                rows
                    .objects()
                    .mapNotNull { row ->
                        val video =
                            row.optJSONObject("subscribe_data")
                                ?: row.optJSONObject("video_data")
                                ?: row
                        val seriesId =
                            video
                                .str("series_id")
                                .ifBlank { video.str("book_id") }
                                .ifBlank { row.str("series_id") }
                                .ifBlank { row.str("book_id") }
                        val outerItemId = row.str("item_id").takeIf { it.matches(Regex("[0-9]{1,30}")) }.orEmpty()
                        val itemType = row.optInt("item_type", 3).takeIf { it > 0 } ?: 3
                        // Unpublished entries use a flat reservation item, without a playable
                        // series ID.
                        // Namespace that key so it can never be mistaken for a playback ID.
                        val id =
                            if (seriesId.matches(Regex("[0-9]{1,30}"))) seriesId
                            else if (!online && video === row && outerItemId.isNotEmpty())
                                "reservation:$outerItemId"
                            else return@mapNotNull null
                        val title =
                            row.str("series_title")
                                .ifBlank { video.str("title") }
                                .ifBlank { video.str("series_title") }
                                .ifBlank { video.str("book_name") }
                                .ifBlank { row.str("title") }
                                .ifBlank { row.str("book_name") }
                                .ifBlank { row.str("name") }
                        if (title.isBlank()) return@mapNotNull null
                        if (row.has("is_online") && row.optBoolean("is_online") != online)
                            return@mapNotNull null
                        val cover =
                            row.str("series_cover_url")
                                .ifBlank { video.str("cover") }
                                .ifBlank { video.str("cover_url") }
                                .ifBlank { video.str("thumb_url") }
                        val stamp =
                            row.optLong("schedule_publish_time").coerceAtLeast(0).let {
                                if (it in 1..9999999999L) it * 1000 else it
                            }
                        val series =
                            Series(
                                id,
                                title,
                                cleanUrl(cover),
                                video
                                    .str("video_desc")
                                    .ifBlank { row.str("abstract") }
                                    .ifBlank { row.str("item_desc") },
                                if (online)
                                    episodeBadge(video)
                                        .ifBlank { episodeBadge(row) }
                                        .ifBlank { "已上线" }
                                else "待上线",
                                video.str("category"),
                            )
                        CloudReservation(series, online, stamp, row.str("expected_rec_text"), outerItemId, itemType)
                    }
                    .distinctBy { it.series.id }
            if (rows.length() > 0 && result.isEmpty()) throw IOException("预约条目格式已变化，请稍后重试")
            return result
        }

        fun parseProgress(rows: JSONArray): List<CloudProgress> =
            rows
                .objects()
                .mapNotNull { row ->
                    val id = row.str("series_id").ifEmpty { row.str("book_id") }
                    val episode = row.str("vid")
                    if (!id.matches(Regex("[0-9]{1,30}")) || !episode.matches(Regex("[0-9]{1,30}")))
                        return@mapNotNull null
                    val stamp =
                        row.optLong("last_watch_time").let {
                            if (it in 1..9999999999L) it * 1000 else it
                        }
                    CloudProgress(
                        Series(id, ""),
                        episode,
                        (row.optInt("vid_index", 1) - 1).coerceAtLeast(0),
                        row.optLong("current_play_time").coerceAtLeast(0),
                        row.optLong("current_total_time").coerceAtLeast(0),
                        stamp,
                        row.optInt("episode_count").coerceAtLeast(0),
                    )
                }
                .distinctBy { it.series.id }
                .sortedByDescending { it.updatedAt }
    }
}
