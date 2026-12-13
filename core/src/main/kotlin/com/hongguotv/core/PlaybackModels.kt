// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** 进度预览拼图及其切片参数。 */
data class VideoThumbs(
    val urls: List<String>,
    val count: Int,
    val cols: Int,
    val rows: Int,
    val cellWidth: Int,
    val cellHeight: Int,
    val interval: Double,
)

fun extractThumbs(model: JSONObject): VideoThumbs? = PlaybackModels.parseThumbs(model)

/** 容器、加密表或分段索引本身无效，刷新同一资源的签名无法修复。 */
class VideoResourceException(message: String) : IOException(message)

/** A deterministic source failure, unlike a transient transport failure. */
class PlaybackSourceException(val reason: Reason, val upstreamCode: Int? = null): IOException(
    when (reason) {
        Reason.REJECTED -> "上游拒绝播放请求（错误码 $upstreamCode），请稍后手动重试"
        Reason.HTTP_REJECTED -> "播放请求被拒绝（HTTP $upstreamCode），请稍后手动重试"
        Reason.INVALID_RESPONSE -> "播放信息格式异常，请稍后手动重试"
        Reason.NO_PLAYABLE_SOURCE -> "没有可播放的视频资源，可尝试其他清晰度或剧集"
    }
) {
    enum class Reason { REJECTED, HTTP_REJECTED, INVALID_RESPONSE, NO_PLAYABLE_SOURCE }
}

/** 同一视频的临时鉴权参数不能作为切档或失败排除的依据，保留业务参数。 */
private val volatileQuery = setOf("sign", "signature", "auth_key", "t", "expires", "e", "token", "timestamp", "x-expires", "x-signature")

fun stablePlaybackUrl(url: String): String {
    val parsed = url.toHttpUrlOrNull() ?: return url.substringBefore('#')
    return parsed.newBuilder().fragment(null).query(null).apply {
        for (name in parsed.queryParameterNames.sorted()) {
            if (name.lowercase() !in volatileQuery) {
                parsed.queryParameterValues(name).forEach { addQueryParameter(name, it) }
            }
        }
    }.build().toString()
}

private val vvcLabel = Regex("""bytevc2|(?:^|[^a-z0-9])(?:bvc2|vvc1?|vvi1|h\.?266)(?:$|[^a-z0-9])""", RegexOption.IGNORE_CASE)
fun isVvcCodec(codec: String): Boolean = vvcLabel.containsMatchIn(codec)

/** 解码失败按单集内的编码和规格排除，不依赖 CDN 主机、路径或签名。 */
data class RenditionKey(val codec: String, val quality: Int, val width: Int?, val height: Int?, val bitrate: Int)

fun canonicalVideoCodec(codec: String): String {
    val name = codec.trim().lowercase().removePrefix("video/").replace("h.", "h").substringBefore('.')
    return when {
        isVvcCodec(codec) -> "vvc"
        name in setOf("avc", "avc1", "avc3", "h264") -> "avc"
        name in setOf("bytevc1", "hevc", "hvc1", "hev1", "h265") -> "hevc"
        else -> name
    }
}

/** 保留公共键的字段契约。解码风险按实际尺寸归组，不因码率或画质标签微调而重试。 */
fun Rendition.playbackKey(): RenditionKey {
    val shortSide = if (width != null && height != null) minOf(width, height) else quality
    return RenditionKey(canonicalVideoCodec(codec), shortSide, width, height, bitrate = 0)
}

/** 实轨规格独立于模型标签，避免误标资源连带淘汰可用的低清档。 */
fun VideoTracks.Track.playbackKey(): RenditionKey =
    RenditionKey(canonicalVideoCodec(fourcc), minOf(width, height), width, height, bitrate = 0)

/** Pure parsing only: no device registration, requests or entitlement changes. */
internal object PlaybackModels {
    private fun codecLabels(entry: JSONObject): List<String> {
        val meta = entry.optJSONObject("video_meta")
        return listOf(entry.str("codec_type"), entry.str("gear_des_key"), entry.str("codec"),
            meta?.str("codec_type").orEmpty(), meta?.str("gear_des_key").orEmpty(), meta?.str("codec").orEmpty())
    }

    fun isVvcEntry(entry: JSONObject): Boolean = codecLabels(entry).any(::isVvcCodec)

    // 旧模型允许缺失标签，交给调用端验轨。已知不兼容的标签不能被另一层的 AVC 标记掩盖。
    private val unsafeCodec = Regex(
        """(?:^|[^a-z0-9])(?:av01|av1|vp0?[89]|dvhe|dvh1|dvav|dva1|avs[23]|mp4v|mpeg[24]|theora)(?:$|[^a-z0-9])""",
        RegexOption.IGNORE_CASE,
    )

    fun blockedEntry(entry: JSONObject, name: String = ""): Boolean {
        fun blocked(label: String) = isVvcCodec(label) || unsafeCodec.containsMatchIn(label)
        return blocked(name) || codecLabels(entry).any(::blocked)
    }

    fun checkStatus(data: JSONObject) {
        val code = data.optInt("Code", data.optInt("code", 0))
        if (code != 0) throw PlaybackSourceException(PlaybackSourceException.Reason.REJECTED, code)
    }
    fun objectValue(value: Any?): JSONObject? = when(value) {
        is JSONObject -> value
        is String -> runCatching { JSONObject(value) }.getOrNull()
        else -> null
    }
    fun model(data: JSONObject, id: String): JSONObject? {
        // Never silently play a different episode from a batch response.
        val entry = data.optJSONObject(id) ?: data.takeIf { it.has("video_model") }
        return objectValue(entry?.opt("video_model"))
    }
    fun fallback(model: JSONObject): String? {
        val raw = model.opt("fallback_api")
        val value = when(raw) {
            is JSONArray -> raw.optString(0)
            else -> objectValue(raw)?.str("fallback_api") ?: (raw as? String).orEmpty()
        }
        return url(value)?.takeIf { it.startsWith("https://") }
    }
    private fun url(raw: String): String? = cleanUrl(raw).trim().toHttpUrlOrNull()?.takeIf {
        it.username.isEmpty() && it.password.isEmpty()
    }?.toString()

    internal fun parseThumbs(model: JSONObject): VideoThumbs? {
        val thumbs = model.optJSONArray("big_thumbs")?.optJSONObject(0) ?: return null
        val urls = thumbs.optJSONArray("img_urls")?.let { entries ->
            (0 until entries.length()).mapNotNull { url(entries.optString(it)) }
        }.orEmpty().ifEmpty { listOfNotNull(url(thumbs.optString("img_url"))) }
        val count = thumbs.optInt("img_num")
        val cols = thumbs.optInt("img_x_len")
        val rows = thumbs.optInt("img_y_len")
        val width = thumbs.optInt("img_x_size")
        val height = thumbs.optInt("img_y_size")
        val interval = thumbs.optDouble("interval")
        if (urls.isEmpty() || count <= 0 || cols <= 0 || rows <= 0 || width <= 0 || height <= 0 ||
            !interval.isFinite() || interval <= 0) return null
        return VideoThumbs(urls, count, cols, rows, width, height, interval)
    }

    fun candidates(model: JSONObject): List<StreamInfo> = renditions(model).map {
        StreamInfo(it.url, it.key, it.quality.toString(), it.backupUrl)
    }

    // v5 主模型和协商响应由 MobilePlayback 在当前线程同步解析。限定在一次调用内，嵌套请求恢复原值。
    private val vvcEnabled = ThreadLocal<Boolean>()
    fun <T> withVvc(includeVvc: Boolean, read: () -> T): T {
        val previous = vvcEnabled.get()
        vvcEnabled.set(includeVvc)
        return try { read() } finally {
            if (previous == null) vvcEnabled.remove() else vvcEnabled.set(previous)
        }
    }

    fun renditions(model: JSONObject, includeVvc: Boolean = vvcEnabled.get() == true): List<Rendition> {
        val list = model.opt("video_list")
        val entries = when(list) {
            is JSONObject -> list.keys().asSequence().mapNotNull { key -> list.optJSONObject(key)?.let { key to it } }.toList()
            is JSONArray -> list.objects().map { "" to it }
            else -> emptyList()
        }
        return entries.mapNotNull { (name, entry) ->
            // A malformed variant must not discard all the other variants.
            runCatching {
                if (!includeVvc && blockedEntry(entry, name)) return@runCatching null
                val vvc = includeVvc && (isVvcEntry(entry) || isVvcCodec(name))
                val seed = model.str("key_seed").takeIf { it.isNotEmpty() }?.let(::decode64)
                val encryption = entry.optJSONObject("encrypt_info")
                val key = encryption?.str("spade_a").orEmpty().ifEmpty { entry.str("spade_a") }
                    .takeIf { it.isNotEmpty() }?.let(MediaCrypto::deriveKey)
                if (encryption != null && key == null && encryption.opt("encrypt") !in listOf(false, 0, "0", "false")) return@runCatching null
                fun decodedUrl(field: String): String? =
                    runCatching {
                        val raw = cleanUrl(entry.str(field))
                        if(raw.isEmpty()) null else url(raw) ?: url(if(seed != null) MediaCrypto.decryptUrl(raw, seed) else String(decode64(raw), Charsets.UTF_8))
                    }.getOrNull()
                val backup = decodedUrl("backup_url_1")
                val resolved = decodedUrl("main_url") ?: decodedUrl("play_url") ?: backup ?: return@runCatching null
                val meta=entry.optJSONObject("video_meta")
                val width=entry.optInt("vwidth",meta?.optInt("vwidth",0) ?: 0); val height=entry.optInt("vheight",meta?.optInt("vheight",0) ?: 0)
                val dimensions=if(width>0 && height>0) minOf(width,height).toString() else ""
                val quality=ContentRepository.qualityNumber(entry.str("quality_desc").ifEmpty { meta?.str("definition").orEmpty() }.ifEmpty { dimensions.ifEmpty { entry.str("height").ifEmpty { entry.str("vheight").ifEmpty { entry.str("quality").ifEmpty { name } } } } })
                val label = entry.str("codec_type").ifEmpty { meta?.str("codec_type").orEmpty() }.lowercase()
                val bitrate = entry.optInt("bitrate", meta?.optInt("bitrate", 0) ?: 0)
                    .takeIf { it > 0 }
                    ?: entry.optInt("real_bitrate", meta?.optInt("real_bitrate", 0) ?: 0)
                Rendition(quality, if (vvc && !isVvcCodec(label)) "vvc" else label, width.takeIf { it > 0 }, height.takeIf { it > 0 }, resolved, key,
                    backup?.takeUnless { it == resolved }, bitrate.coerceAtLeast(0))
            }.getOrNull()
        }
    }
    fun pick(rows: List<StreamInfo>, maxQuality: Int): StreamInfo {
        val known=rows.filter { it.quality.toInt()>0 }.sortedByDescending { it.quality.toInt() }
        val chosen=known.firstOrNull { it.quality.toInt()<=maxQuality } ?: known.lastOrNull() ?: rows.firstOrNull()
            ?: throw PlaybackSourceException(PlaybackSourceException.Reason.NO_PLAYABLE_SOURCE)
        val q=chosen.quality.toInt()
        return chosen.copy(quality=if(q>0) "${q}P"+(if(q>maxQuality) "（兼容资源）" else "") else "自动")
    }
}
