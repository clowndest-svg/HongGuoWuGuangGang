// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.opengl.GLES20
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.View
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlaybackException
import com.hongguotv.core.CommentEmojiText
import com.hongguotv.core.ContentHttpException
import com.hongguotv.core.PlaybackServiceBackoffException
import com.hongguotv.core.PlaybackSourceException
import com.hongguotv.core.RenditionKey
import com.hongguotv.core.canonicalVideoCodec
import com.hongguotv.core.isVvcCodec
import com.hongguotv.core.playbackKey
import com.hongguotv.core.stablePlaybackUrl
import androidx.media3.common.MimeTypes
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.CodecSpecificDataUtil
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp4.Mp4Extractor
import com.hongguotv.core.ContentRepository
import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.Rendition
import com.hongguotv.core.RequestScope
import com.hongguotv.core.StreamLadder
import com.hongguotv.core.VideoThumbs
import com.hongguotv.core.VideoResourceException
import com.hongguotv.core.VideoTracks
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Executors
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

internal class MobileOpenedStream(
    val video: RemoteVideo,
    val rendition: Rendition,
    val tiers: List<Rendition>,
    val track: VideoTracks.Track,
    val thumbs: VideoThumbs?,
    val decoderFallbackUsed: Boolean,
    val softwareDecoders: Set<String>,
    val allTiers: List<Rendition> = tiers,
    val fullHdUnverified: Boolean = false,
) : Closeable {
    /** 复用已经校验的索引，新流不继承旧播放器的网络请求。 */
    fun reopen(http: OkHttpClient): MobileOpenedStream? = video.preparedSource()?.let {
        MobileOpenedStream(
            it.open(http), rendition, tiers, track, thumbs, decoderFallbackUsed, softwareDecoders,
            allTiers = allTiers, fullHdUnverified = fullHdUnverified,
        )
    }

    override fun close() = video.close()
}

/** 单次用户意图共享起播次数和剩余等待时间，已正常播放及暂停的时间不计入等待。 */
internal class MobileRecovery {
    val failedTiers = mutableSetOf<RenditionKey>()
    val failedUrls = mutableSetOf<String>()
    var attempts = 0
        private set
    var remainingMs = 20_000L
        private set
    var started = false
        private set
    var terminal = false
    val waitLimitMs get() = if (started) 20_000L else remainingMs
    val exhausted get() = terminal || attempts >= 4 || waitLimitMs <= 0
    var softwareRetried = false
    var networkRefreshed = false
    @Volatile var compatQueried = false

    // 暂停后新旧任务可能短暂并存，同一播放意图仅允许一个任务发起兼容查询。
    @Synchronized fun claimDecoderFallback(): Boolean {
        RequestScope.ensureActive()
        if (compatQueried) return false
        compatQueried = true
        return true
    }

    var casDisabled = false
    var noticeShown = false
    var preferAvc = false

    fun exclude(row: Rendition, track: VideoTracks.Track?, resourceOnly: Boolean) {
        failedUrls += stablePlaybackUrl(row.url)
        if (resourceOnly) return
        failedTiers += row.playbackKey()
        if (track != null) failedTiers += track.playbackKey()
        preferAvc = true
    }

    /** 多轨或误标时，设备拒绝的是这个样本描述，不能把首轨或模型的另一规格一并拉黑。 */
    fun rejectTrack(row: Rendition, track: VideoTracks.Track) {
        failedUrls += stablePlaybackUrl(row.url)
        failedTiers += track.playbackKey()
        preferAvc = true
    }

    fun beginAttempt(): Boolean {
        if (exhausted) return false
        attempts++
        return true
    }

    /** 首帧后只限制单次连续卡顿，保留累计尝试次数和失败档位。 */
    fun markStarted() {
        started = true
    }

    fun charge(elapsedMs: Long) {
        if (started) return
        remainingMs = (remainingMs - elapsedMs.coerceAtLeast(0)).coerceAtLeast(0)
    }
}

internal enum class MobileFailure(val message: String) {
    VIDEO("当前设备无法解码该画质"),
    EFFECT("画面锐化处理失败"),
    AUDIO("音频播放失败"),
    NETWORK("网络连接异常，请检查网络后重试"),
    EXPIRED("播放地址已失效，请重试"),
    SERVICE("播放服务暂不可用，请稍后重试"),
    RESOURCE("视频资源或索引异常，请切换画质"),
    UNSUPPORTED("本集暂无设备支持的播放格式或清晰度"),
    TIMEOUT("等待播放超时，请检查网络或手动切换画质"),
    CANCELLED(""),
    OTHER("播放失败，请手动重试")
}

private val rangeStatus = Regex("""HTTP (\d{3})""")

/** 模型接口拒绝属于服务错误，只有媒体分段的鉴权失败才刷新地址。 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun mobileFailure(error: Throwable): MobileFailure {
    val playback = error as? PlaybackException
    val causes = generateSequence(error) { it.cause }.take(10).toList()
    for (cause in causes) {
        if (cause is java.util.concurrent.CancellationException ||
            cause.message in listOf("请求已取消", "播放请求已取消")) return MobileFailure.CANCELLED
        if (cause is VideoResourceException) return MobileFailure.RESOURCE
        if (cause is PlaybackServiceBackoffException || cause is ContentHttpException) return MobileFailure.SERVICE
        if (cause is PlaybackSourceException) return when (cause.reason) {
            PlaybackSourceException.Reason.NO_PLAYABLE_SOURCE -> MobileFailure.UNSUPPORTED
            PlaybackSourceException.Reason.INVALID_RESPONSE -> MobileFailure.RESOURCE
            else -> MobileFailure.SERVICE
        }
    }
    for (cause in causes) {
        val status = when (cause) {
            is RemoteVideo.RangeHttpFailure -> cause.code
            is HttpDataSource.InvalidResponseCodeException -> cause.responseCode
            is IOException -> rangeStatus.find(cause.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
            else -> null
        }
        if (status != null) return when (status) {
            401, 403, 410 -> MobileFailure.EXPIRED
            404, 416, 200 -> MobileFailure.RESOURCE
            else -> MobileFailure.SERVICE
        }
    }
    val code = playback?.errorCode
    if (code == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED ||
        code == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED ||
        causes.any { it is VideoFrameProcessingException }) return MobileFailure.EFFECT
    if (code != null) {
        if (code in 4000..4999) {
            val format = (playback as? ExoPlaybackException)?.rendererFormat
            if (format?.sampleMimeType?.startsWith("audio/") == true ||
                (playback as? ExoPlaybackException)?.rendererName?.contains("Audio") == true) return MobileFailure.AUDIO
            return MobileFailure.VIDEO
        }
        if (code in 5000..5999) return MobileFailure.AUDIO
        if (code in 3000..3999 || code == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE) return MobileFailure.RESOURCE
        if (code == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) return MobileFailure.SERVICE
        if (code in 2000..2999 || code == PlaybackException.ERROR_CODE_TIMEOUT) return MobileFailure.NETWORK
    }
    return if (causes.any { it is IOException }) MobileFailure.NETWORK else MobileFailure.OTHER
}

internal class MobileOpenFailure(
    val kind: MobileFailure,
    val ladder: StreamLadder,
    val attempted: Rendition?,
    val rejectedTrack: VideoTracks.Track? = null,
) : IOException(kind.message)

internal fun mobileMaxCodedEdge(targetQuality: Int): Int =
    if (targetQuality >= 1080) 1088 else targetQuality

internal object MobileStreamOpener {
    private fun mime(codec: String): String? = when (canonicalVideoCodec(codec)) {
        "avc" -> MediaFormat.MIMETYPE_VIDEO_AVC
        "hevc" -> MediaFormat.MIMETYPE_VIDEO_HEVC
        else -> null
    }

    fun formatRenditionLabel(r: Rendition): String {
        val q = if (r.quality > 0) "${r.quality}P" else "自动"
        val codec = when (mime(r.codec)) {
            MediaFormat.MIMETYPE_VIDEO_AVC -> "H.264"
            MediaFormat.MIMETYPE_VIDEO_HEVC -> "HEVC"
            else -> if (isVvcCodec(r.codec)) "VVC" else r.codec.uppercase().ifBlank { "未知编码" }
        }
        val mbps = if (r.bitrate > 0) " · ${"%.1f".format(r.bitrate / 1_000_000.0)} Mbps" else ""
        return "$q · $codec$mbps"
    }

    /** 自动、手选、预取与恢复共用资格检查，手选只能调整顺序。 */
    fun chooseCandidates(
        rows: List<Rendition>,
        targetQuality: Int,
        exactRenditionUrl: String? = null,
        excludedUrls: Set<String> = emptySet(),
        failedTiers: Set<RenditionKey> = emptySet(),
        preferAvc: Boolean = false,
        supported: (Rendition) -> Boolean = { isCodecSupported(it.codec, it.width, it.height) },
    ): List<Rendition> {
        val excluded = excludedUrls.mapTo(hashSetOf(), ::stablePlaybackUrl)
        val exact = exactRenditionUrl?.let(::stablePlaybackUrl)
        return rows.filter {
            it.quality in 0..targetQuality && !it.requiresTrackVerification &&
                it.playbackKey() !in failedTiers && stablePlaybackUrl(it.url) !in excluded && supported(it)
        }.sortedWith(
            compareByDescending<Rendition> { exact != null && stablePlaybackUrl(it.url) == exact }
                .thenByDescending { preferAvc && it.playbackKey().quality in 1..720 }
                .thenByDescending { preferAvc && canonicalVideoCodec(it.codec) == "avc" }
                .thenByDescending { it.quality }
                .thenByDescending { it.bitrate }
                .thenByDescending { canonicalVideoCodec(it.codec) == "avc" }
        ).distinctBy { stablePlaybackUrl(it.url) }
    }

    /** 整理本集所有设备可解码清晰度（不受当前上限截断），供清晰度切换菜单完整展示。 */
    fun availablePickerTiers(
        rows: List<Rendition>,
        supported: (Rendition) -> Boolean = { isCodecSupported(it.codec, it.width, it.height) },
    ): List<Rendition> = rows.filter {
        !it.requiresTrackVerification && supported(it)
    }.sortedWith(
        compareByDescending<Rendition> { it.quality }
            .thenByDescending { it.bitrate }
            .thenByDescending { canonicalVideoCodec(it.codec) == "avc" }
    ).distinctBy { stablePlaybackUrl(it.url) }

    /** 每次只准备一个候选，失败返回已解析的档位列表，由 Activity 统一扣减预算。 */
    fun open(
        repository: ContentRepository,
        http: OkHttpClient,
        episodeId: String,
        targetQuality: Int,
        exactRenditionUrl: String? = null,
        excludedUrls: Set<String> = emptySet(),
        initialBytes: Int = 32 * 1024,
        speculative: Boolean = false,
        ladderOverride: StreamLadder? = null,
        failedTiers: Set<RenditionKey> = emptySet(),
        preferAvc: Boolean = false,
        decoderFallback: Boolean = false,
        recovery: MobileRecovery? = null,
        supports: (VideoTracks.Track) -> Boolean = ::supportsTrack,
    ): MobileOpenedStream {
        val supported: (Rendition) -> Boolean = {
            supports(VideoTracks.Track(it.codec, it.width ?: 0, it.height ?: 0))
        }
        fun eligible(rows: List<Rendition>) = chooseCandidates(rows, targetQuality, exactRenditionUrl,
            excludedUrls, failedTiers, preferAvc, supported)
        val acceptable: (Rendition) -> Boolean = { eligible(listOf(it)).isNotEmpty() }
        val claim = recovery?.let { it::claimDecoderFallback }
        val source = ladderOverride ?: if (decoderFallback) {
            repository.decoderFallbackLadder(episodeId, acceptable, claim)
                ?: StreamLadder(emptyList(), decoderFallbackUsed = true)
        } else repository.streamLadderWithCompatibility(
            id = episodeId, speculative = speculative, acceptable = acceptable,
            allowDecoderFallback = recovery?.compatQueried != true, claimDecoderFallback = claim,
            // 预取同样请求 1080P（仍受 speculative=true 约束不触发设备注册），防止切下集后丢失 1080P。
            preferredQuality = 1080.takeIf { targetQuality >= 1080 },
        )
        val combined = source.qualityUpgrades + source.renditions
        val allTiers = availablePickerTiers(combined, supported)
        val tiers = eligible(combined)
        val ladder = StreamLadder(tiers, thumbs = source.thumbs, decoderFallbackUsed = source.decoderFallbackUsed)
        val row = tiers.firstOrNull() ?: throw MobileOpenFailure(MobileFailure.UNSUPPORTED, ladder, null)
        RequestScope.ensureActive()
        val video = RemoteVideo(http, row.toStreamInfo())
        try {
            video.prepare(initialBytes)
            RequestScope.ensureActive()
            val tracks = video.videoTracks()
            val track = tracks.firstOrNull() ?: throw MobileOpenFailure(MobileFailure.UNSUPPORTED, ladder, row)
            val edgeLimit = mobileMaxCodedEdge(targetQuality)
            for (sample in tracks) {
                if (sample.fourcc !in setOf("avc1", "avc3", "hvc1", "hev1") ||
                    minOf(sample.width, sample.height) !in 1..edgeLimit) {
                    throw MobileOpenFailure(MobileFailure.UNSUPPORTED, ladder, row)
                }
                if (sample.playbackKey() in failedTiers || !supports(sample)) {
                    throw MobileOpenFailure(MobileFailure.UNSUPPORTED, ladder, row, sample)
                }
            }
            val fullHdUnverified = targetQuality >= 1080 && row.quality in 1 until 1080 && source.fullHdUnverified
            return MobileOpenedStream(
                video, row, tiers, track, source.thumbs, source.decoderFallbackUsed,
                softwareDecoders(track), allTiers = allTiers, fullHdUnverified = fullHdUnverified,
            )
        } catch (error: Exception) {
            video.close()
            RequestScope.ensureActive()
            if (error is MobileOpenFailure) throw error
            throw MobileOpenFailure(mobileFailure(error), ladder, row)
        }
    }

    /** 同档软解仅用于已确认的低分辨率视频，设备能力在打开流的后台线程查询。 */
    @androidx.annotation.OptIn(UnstableApi::class)
    private fun softwareDecoders(track: VideoTracks.Track): Set<String> {
        if (!safeSoftwareSize(track.width, track.height)) return emptySet()
        val mime = mime(track.fourcc) ?: return emptySet()
        return runCatching {
            val format = Format.Builder().setSampleMimeType(mime).setCodecs(track.codecs)
                .setWidth(track.width).setHeight(track.height).build()
            MediaCodecSelector.DEFAULT.getDecoderInfos(mime, false, false)
                .filter { it.softwareOnly && supportsSoftware(it, format) }.mapTo(mutableSetOf()) { it.name }
        }.getOrDefault(emptySet())
    }

    internal fun isCodecSupported(codec: String, width: Int?, height: Int?): Boolean =
        supportsTrack(VideoTracks.Track(codec, width ?: 0, height ?: 0))

    @androidx.annotation.OptIn(UnstableApi::class)
    fun supportsTrack(track: VideoTracks.Track): Boolean {
        val mime = mime(track.fourcc) ?: return false
        return runCatching {
            val codecs = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, false, false)
            // 模型可能缺尺寸，此处仅允许探测。交付前还须对实轨调用同一能力检查。
            if (track.width <= 0 || track.height <= 0) return@runCatching codecs.isNotEmpty()
            val format = Format.Builder().setSampleMimeType(mime).setCodecs(track.codecs)
                .setWidth(track.width).setHeight(track.height).build()
            codecs.any { decoder ->
                if (decoder.softwareOnly) supportsSoftware(decoder, format)
                else decoder.isFormatSupported(format) || supportsHevcWithoutLevel(decoder, format)
            }
        }.getOrDefault(false)
    }
}

/** 仅保留一个邻集。请求对象本身作为代次，旧 A 不能交付给 A→B→A 中的新 A。 */
internal class MobileEpisodePrefetcher(
    private val repository: ContentRepository,
    private val http: OkHttpClient,
    private val supports: (VideoTracks.Track) -> Boolean = MobileStreamOpener::supportsTrack,
) {
    private data class Job(val id: String, val quality: Int, val scope: RequestScope = RequestScope())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hg-mobile-prefetch").apply { isDaemon = true }
    }
    private var current: Job? = null
    private var ready: MobileOpenedStream? = null
    private var savedAt = 0L

    @Synchronized
    fun prefetch(episodeId: String, targetQuality: Int) {
        if (worker.isShutdown || episodeId.isBlank() || repository.shouldDeferPlaybackPrefetch()) return
        if (current?.id == episodeId && current?.quality == targetQuality &&
            (ready == null || fresh())) return
        cancel()
        val job = Job(episodeId, targetQuality)
        current = job
        worker.execute {
            val opened = try {
                job.scope.run {
                    RequestScope.withDeadline(System.nanoTime() + 4_000_000_000L) {
                        MobileStreamOpener.open(repository, http, episodeId, targetQuality,
                            speculative = true, supports = supports)
                    }
                }
            } catch (_: Exception) {
                // 预取失败让前台自行打开，不重试、不注册设备。
                null
            }
            synchronized(this) {
                if (current !== job) opened?.close()
                else if (opened == null) current = null
                else {
                    savedAt = android.os.SystemClock.elapsedRealtime()
                    ready = opened
                }
            }
        }
    }

    private fun fresh() = android.os.SystemClock.elapsedRealtime() - savedAt in 0..60_000L

    @Synchronized
    fun isReady() = ready != null && fresh()

    @Synchronized
    fun takeOpened(episodeId: String, targetQuality: Int): MobileOpenedStream? {
        val candidate = ready
        val matches = candidate != null && current?.id == episodeId && current?.quality == targetQuality && fresh()
        // 若用户要求 1080P 但预取因预算/网络未能验证 1080P，不复用 720P 预取流，交由前台重新尝试获取 1080P。
        val staleLowerPreload = targetQuality >= 1080 && candidate != null &&
            candidate.rendition.quality in 1 until 1080 && candidate.fullHdUnverified
        val taken = if (matches && !staleLowerPreload) candidate else null
        if (taken != null) ready = null
        cancel()
        return taken
    }

    @Synchronized
    fun cancel() {
        current?.scope?.cancel()
        current = null
        ready?.close()
        ready = null
    }

    @Synchronized
    fun cancelAndClear() {
        cancel()
        worker.shutdownNow()
    }
}

/** 自动软解、显式软解和轨道能力探测共用同一尺寸上限，缺失尺寸不允许软解。 */
internal fun safeSoftwareSize(width: Int, height: Int) =
    minOf(width, height) in 1..720 && maxOf(width, height) <= 1600

@UnstableApi
private fun supportsSoftware(codec: MediaCodecInfo, format: Format): Boolean =
    safeSoftwareSize(format.width, format.height) &&
        (codec.profileLevels.isEmpty() || codec.isFormatFunctionallySupported(format)) &&
        (codec.capabilities?.videoCapabilities == null ||
            codec.isVideoSizeAndRateSupportedV21(format.width, format.height, format.frameRate.toDouble()))

/** 放宽虚高 HEVC Level 标记，只要硬件解码器功能与尺寸帧率支持 1080P 即放行。 */
@UnstableApi
private fun supportsHevcWithoutLevel(codec: MediaCodecInfo, format: Format): Boolean {
    if (!codec.hardwareAccelerated || format.sampleMimeType != MimeTypes.VIDEO_H265 ||
        minOf(format.width, format.height) !in 1..1088 || maxOf(format.width, format.height) > 2400 ||
        format.frameRate > 60f) return false
    val profile = CodecSpecificDataUtil.getCodecProfileAndLevel(format)
    if (profile != null && profile.first != CodecProfileLevel.HEVCProfileMain) return false
    val rate = if (format.frameRate > 0) format.frameRate.toDouble() else 30.0
    return codec.isFormatFunctionallySupported(format) &&
        codec.isVideoSizeAndRateSupportedV21(format.width, format.height, rate)
}

/** 对播放器最终提取的格式再做一次检查，普通模式和强制软解共用同一入口。 */
@UnstableApi
internal fun mobileVideoDecoders(
    codecs: List<MediaCodecInfo>, format: Format, targetQuality: Int, softwareOnly: Boolean,
): List<MediaCodecInfo> {
    val mime = format.sampleMimeType
    if ((mime != MimeTypes.VIDEO_H264 && mime != MimeTypes.VIDEO_H265) ||
        minOf(format.width, format.height) !in 1..mobileMaxCodedEdge(targetQuality)) return emptyList()
    val (software, others) = codecs.filter { it.mimeType == mime }.partition { it.softwareOnly }
    val fallback = software.filter { supportsSoftware(it, format) }
    if (softwareOnly) return fallback
    val (supported, unsupported) = others.partition { it.isFormatSupported(format) }
    return supported.sortedByDescending { it.hardwareAccelerated } +
        unsupported.filter { supportsHevcWithoutLevel(it, format) } + fallback
}

@UnstableApi
private class MobileVideoRenderer(
    builder: MediaCodecVideoRenderer.Builder,
    private val softwareOnly: Boolean,
    private val targetQuality: Int,
) : MediaCodecVideoRenderer(builder) {
    override fun getDecoderInfos(
        mediaCodecSelector: MediaCodecSelector,
        format: Format,
        requiresSecureDecoder: Boolean,
    ): List<MediaCodecInfo> {
        return mobileVideoDecoders(super.getDecoderInfos(mediaCodecSelector, format, requiresSecureDecoder),
            format, targetQuality, softwareOnly)
    }
}

@UnstableApi
internal fun mobilePlaybackRenderers(context: Context, softwareOnly: Boolean, targetQuality: Int): DefaultRenderersFactory =
    object : DefaultRenderersFactory(context) {
        override fun buildVideoRenderers(
            context: Context,
            extensionRendererMode: Int,
            mediaCodecSelector: MediaCodecSelector,
            enableDecoderFallback: Boolean,
            eventHandler: Handler,
            eventListener: VideoRendererEventListener,
            allowedVideoJoiningTimeMs: Long,
            out: ArrayList<Renderer>,
        ) {
            out += MobileVideoRenderer(
                MediaCodecVideoRenderer.Builder(context)
                    .setCodecAdapterFactory(codecAdapterFactory)
                    .setMediaCodecSelector(mediaCodecSelector)
                    .setEnableDecoderFallback(enableDecoderFallback)
                    .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
                    .setEventHandler(eventHandler)
                    .setEventListener(eventListener)
                    .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY),
                softwareOnly,
                targetQuality,
            )
        }
    }.setEnableDecoderFallback(true)

@UnstableApi
internal fun mobileFastLoadControl(): LoadControl =
    DefaultLoadControl.Builder()
        .setBufferDurationsMs(12_000, 35_000, 500, 1_200)
        .build()

@UnstableApi
internal fun mobilePlaybackSourceFactory(dataSource: DataSource.Factory) =
    ProgressiveMediaSource.Factory(
        dataSource,
        DefaultExtractorsFactory().setMp4ExtractorFlags(
            Mp4Extractor.FLAG_READ_WITHIN_GOP_SAMPLE_DEPENDENCIES or
                Mp4Extractor.FLAG_READ_WITHIN_GOP_SAMPLE_DEPENDENCIES_H265
        ),
    ).setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy(0) {
        // RemoteVideo 已在允许的错误上尝试备用 CDN，后续恢复统一交给单集预算。
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long = C.TIME_UNSET
    })

@UnstableApi
internal class MobileVideoDataSource(private val video: RemoteVideo) : BaseDataSource(true) {
    private var position = 0L
    private var remaining = 0L
    private var reader: InputStream? = null
    private var rangeRemaining = 0
    private var opened = false
    private var uri: Uri? = null

    override fun open(spec: DataSpec): Long {
        if (opened) close()
        rangeRemaining = 0
        transferInitializing(spec)
        uri = spec.uri
        position = spec.position
        if (position > video.total) throw VideoResourceException("读取位置超出视频长度")
        remaining = if (spec.length == C.LENGTH_UNSET.toLong()) video.total - position
        else minOf(spec.length, video.total - position)
        opened = true
        transferStarted(spec)
        return remaining
    }

    override fun read(target: ByteArray, targetOffset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val cached = if (reader == null) video.cachedBytes(position) else 0
        val count = if (cached > 0) {
            val bytes = video.read(position, minOf(length.toLong(), cached.toLong(), remaining, 32 * 1024L).toInt())
            bytes.copyInto(target, targetOffset)
            bytes.size
        } else {
            if (reader == null) {
                rangeRemaining = minOf(512 * 1024L, remaining).toInt()
                reader = video.openRead(position, rangeRemaining)
            }
            val n = reader!!.read(target, targetOffset, minOf(length.toLong(), remaining, rangeRemaining.toLong()).toInt())
            if (n <= 0) throw EOFException("视频分段意外结束")
            rangeRemaining -= n
            if (rangeRemaining == 0) {
                reader?.close()
                reader = null
            }
            n
        }
        if (count <= 0) throw EOFException("视频缓存意外结束")
        position += count
        remaining -= count
        bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        try {
            reader?.close()
        } finally {
            reader = null
            remaining = 0L
            rangeRemaining = 0
            uri = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}

@UnstableApi
internal class MobileCasSharpenEffect(private val sharpness: Float) : GlEffect {
    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = sharpness <= 0.01f

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        MobileCasShaderProgram(useHdr, sharpness.coerceIn(0f, 1f))
}

@UnstableApi
private class MobileCasShaderProgram(
    useHdr: Boolean,
    private val sharpness: Float,
) : BaseGlShaderProgram(useHdr, 1) {
    private val program: GlProgram
    private var texelWidth = 1f / 1080f
    private var texelHeight = 1f / 1920f

    init {
        var created: GlProgram? = null
        try {
            created = GlProgram(VERTEX, FRAGMENT).apply {
                setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
                setBufferAttribute("aTexSamplingCoord", GlUtil.getTextureCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
            }
            program = created
        } catch (error: Exception) {
            runCatching { created?.delete() }
            throw VideoFrameProcessingException(error)
        }
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        val w = inputWidth.coerceAtLeast(1)
        val h = inputHeight.coerceAtLeast(1)
        texelWidth = 1f / w
        texelHeight = 1f / h
        return Size(w, h)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            program.setFloatsUniform("uTexelSize", floatArrayOf(texelWidth, texelHeight))
            program.setFloatUniform("uSharpness", sharpness)
            program.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        } catch (error: Exception) {
            throw VideoFrameProcessingException(error)
        }
    }

    override fun release() {
        super.release()
        runCatching { program.delete() }
    }

    private companion object {
        const val VERTEX = """
            attribute vec4 aFramePosition;
            attribute vec4 aTexSamplingCoord;
            varying vec2 vTexSamplingCoord;
            void main() {
                gl_Position = aFramePosition;
                vTexSamplingCoord = aTexSamplingCoord.xy;
            }
        """
        const val FRAGMENT = """
            precision mediump float;
            uniform sampler2D uTexSampler;
            uniform vec2 uTexelSize;
            uniform float uSharpness;
            varying vec2 vTexSamplingCoord;
            void main() {
                vec4 center = texture2D(uTexSampler, vTexSamplingCoord);
                vec3 n = texture2D(uTexSampler, vTexSamplingCoord + vec2(0.0, -uTexelSize.y)).rgb;
                vec3 s = texture2D(uTexSampler, vTexSamplingCoord + vec2(0.0, uTexelSize.y)).rgb;
                vec3 w = texture2D(uTexSampler, vTexSamplingCoord + vec2(-uTexelSize.x, 0.0)).rgb;
                vec3 e = texture2D(uTexSampler, vTexSamplingCoord + vec2(uTexelSize.x, 0.0)).rgb;
                vec3 mn = min(center.rgb, min(min(n, s), min(w, e)));
                vec3 mx = max(center.rgb, max(max(n, s), max(w, e)));
                vec3 amp = clamp(min(mn, 1.0 - mx) / max(mx, vec3(0.001)), 0.0, 1.0);
                vec3 lw = sqrt(amp) * (-0.18 * uSharpness);
                vec3 res = (center.rgb + (n + s + w + e) * lw) / (1.0 + 4.0 * lw);
                gl_FragColor = vec4(clamp(res, 0.0, 1.0), center.a);
            }
        """
    }
}

internal class MobileAudioEnhancer {
    private companion object {
        const val UNSET_SESSION_ID = 0
    }

    private var enhancer: LoudnessEnhancer? = null
    private var boundSessionId = UNSET_SESSION_ID

    fun apply(audioSessionId: Int, level: MobileAudioLevel) {
        if (level == MobileAudioLevel.OFF) {
            release()
            return
        }
        if (audioSessionId <= 0) return
        if (enhancer == null || boundSessionId != audioSessionId) {
            release()
            enhancer = runCatching { LoudnessEnhancer(audioSessionId) }.getOrNull()
            boundSessionId = if (enhancer != null) audioSessionId else UNSET_SESSION_ID
        }
        runCatching {
            enhancer?.setTargetGain(level.gainMb)
            enhancer?.enabled = true
        }
    }

    fun release() {
        runCatching { enhancer?.enabled = false }
        runCatching { enhancer?.release() }
        enhancer = null
        boundSessionId = UNSET_SESSION_ID
    }
}

/**
 * 进度条雪碧图预览解码器：最多缓存 2 张大图并自动回收 Bitmap，避免手机长播内存泄漏。
 */
internal class MobileSeekPreview(private val http: OkHttpClient) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hg-mobile-thumbs").apply { isDaemon = true }
    }
    private val lock = Any()
    private val cache = object : LinkedHashMap<String, Bitmap>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean {
            return size > 2
        }
    }
    @Volatile private var gen = 0L
    @Volatile private var lastIndex = -1
    private var scope = RequestScope()
    @Volatile private var destroyed = false

    fun loadFrame(thumbs: VideoThumbs?, positionMs: Long, onFrame: (Bitmap?) -> Unit) {
        if (destroyed || thumbs == null || thumbs.urls.isEmpty() || thumbs.count <= 0 || thumbs.cols <= 0 || thumbs.rows <= 0 || thumbs.interval <= 0.0) {
            onFrame(null)
            return
        }
        val idx = (positionMs.coerceAtLeast(0L) / 1000.0 / thumbs.interval).toInt().coerceIn(0, thumbs.count - 1)
        if (lastIndex == idx) return
        val perSheet = (thumbs.cols.toLong() * thumbs.rows).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val sheetIdx = (idx / perSheet).coerceIn(0, thumbs.urls.lastIndex)
        val inSheet = idx % perSheet
        val col = inSheet % thumbs.cols
        val row = inSheet / thumbs.cols
        val url = thumbs.urls[sheetIdx].trim()
        val parsedUrl = url.toHttpUrlOrNull()
        if (parsedUrl == null || !parsedUrl.isHttps) {
            lastIndex = -1
            onFrame(null)
            return
        }
        lastIndex = idx

        val ticket = ++gen
        val owner = scope
        worker.execute {
            if (destroyed || ticket != gen) return@execute
            // 单线程解码并缓存整张拼图；移动到同一张图的下一帧时复用已完成的下载。
            val bmp = synchronized(lock) { cache[url] } ?: runCatching {
                owner.run {
                    RequestScope.execute(http.newCall(Request.Builder().url(parsedUrl).build())) readSheet@{ resp ->
                        if (!resp.isSuccessful) return@readSheet null
                        val body = resp.body ?: return@readSheet null
                        val contentLength = body.contentLength()
                        if (contentLength > 4L * 1024 * 1024) return@readSheet null
                        val bytes = readBoundedBytes(body.byteStream(), 4 * 1024 * 1024) ?: return@readSheet null
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@readSheet null
                        var sample = 1
                        while ((bounds.outWidth / sample).toLong() * (bounds.outHeight / sample).toLong() > 2560L * 2560L) {
                            sample *= 2
                        }
                        val opts = BitmapFactory.Options().apply {
                            inPreferredConfig = Bitmap.Config.RGB_565
                            inSampleSize = sample
                        }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    }
                }
            }.getOrNull()
            synchronized(lock) {
                if (destroyed || owner !== scope) return@execute
                if (bmp != null) cache[url] = bmp
            }
            if (ticket != gen) return@execute
            val frame = bmp?.let { crop(it, col, row, thumbs.cols, thumbs.rows) }
            main.post {
                if (!destroyed && ticket == gen) {
                    if (frame == null && lastIndex == idx) {
                        lastIndex = -1
                    }
                    onFrame(frame)
                }
            }
        }
    }

    private fun crop(sheet: Bitmap, col: Int, row: Int, cols: Int, rows: Int): Bitmap? = runCatching {
        if (sheet.isRecycled) return@runCatching null
        val cellW = (sheet.width / cols).coerceAtLeast(1)
        val cellH = (sheet.height / rows).coerceAtLeast(1)
        val x = (col * cellW).coerceIn(0, (sheet.width - cellW).coerceAtLeast(0))
        val y = (row * cellH).coerceIn(0, (sheet.height - cellH).coerceAtLeast(0))
        val w = cellW.coerceAtMost(sheet.width - x)
        val h = cellH.coerceAtMost(sheet.height - y)
        if (w <= 0 || h <= 0) null else Bitmap.createBitmap(sheet, x, y, w, h)
    }.getOrNull()

    private fun readBoundedBytes(stream: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    fun cancel() {
        gen++
        lastIndex = -1
        scope.cancel()
        synchronized(lock) { scope = RequestScope() }
    }

    fun clear() {
        cancel()
        synchronized(lock) { cache.clear() }
    }

    /** 响应系统内存回收压力，释放已缓存的 RGB_565 雪碧图大图并允许后续按需重拉。 */
    fun trimMemory() {
        lastIndex = -1
        synchronized(lock) { cache.clear() }
    }

    internal fun cachedSheetCount(): Int = synchronized(lock) { cache.size }

    fun destroy() {
        destroyed = true
        clear()
        worker.shutdownNow()
    }
}

/** 清晰防重叠描边滚动弹幕视图（支持横竖屏等速与安全边距）。 */
internal class MobileDanmakuView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    data class Item(val id: String, val text: String, val timeMs: Long)

    private data class ActiveLaneItem(
        val text: String,
        val startMs: Long,
        val lane: Int,
        val width: Float,
        val travelMs: Long,
    )

    private val items = mutableListOf<Item>()
    private var cursor = 0
    private val active = mutableListOf<ActiveLaneItem>()
    private var enabledFlag = true
    private var lastPosMs = 0L
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        color = Color.WHITE
        alpha = 238
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        textSize = MobileStyle.dp(context, 15).toFloat()
    }
    private val outlinePaint = Paint(fillPaint).apply {
        color = 0xE6000000.toInt()
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        strokeWidth = MobileStyle.dp(context, 3).toFloat()
    }
    private val recentTexts = mutableMapOf<String, Long>()

    fun setDanmakuEnabled(enable: Boolean) {
        enabledFlag = enable
        if (!enable) {
            active.clear()
            recentTexts.clear()
        }
        invalidate()
    }

    fun setItems(newItems: List<Item>) {
        items.clear()
        active.clear()
        recentTexts.clear()
        lastPosMs = 0L
        cursor = 0
        appendItems(newItems)
        invalidate()
    }

    /** 保留最近两分钟及待播窗口，限制密集弹幕占用。追加后不重复投放已消费的时间点。 */
    fun appendItems(next: List<Item>) {
        val consumed = items.getOrNull(cursor - 1)?.timeMs
        val window = (items + next).asSequence()
            .filter { it.timeMs >= lastPosMs - 120_000L }
            .distinctBy { it.id }.sortedBy { it.timeMs }.toList().takeLast(600)
        items.clear()
        items.addAll(window)
        cursor = lowerBound(consumed?.plus(1L) ?: (lastPosMs - 300L))
    }

    private fun lowerBound(timeMs: Long): Int {
        var lo = 0
        var hi = items.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (items[mid].timeMs < timeMs) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun laneCountForCanvas(): Int = if (width > height) 5 else 4

    private fun speedPxPerMs(): Float = MobileStyle.dp(context, 128).coerceAtLeast(120) / 1000f

    fun updateTime(positionMs: Long) {
        if (!enabledFlag) return
        if (positionMs < lastPosMs - 300L || positionMs - lastPosMs > 1500L) {
            cursor = lowerBound(positionMs - 300L)
            active.clear()
            recentTexts.clear()
            invalidate()
        }
        lastPosMs = positionMs
        val removed = active.removeAll { positionMs - it.startMs > it.travelMs }
        recentTexts.entries.removeAll { it.value <= positionMs }
        val w = width.toFloat().coerceAtLeast(MobileStyle.dp(context, 320).toFloat())
        val speed = speedPxPerMs()
        val gapPx = MobileStyle.dp(context, 24).toFloat()
        val lanes = laneCountForCanvas()
        while (cursor < items.size && items[cursor].timeMs <= positionMs + 100L) {
            val item = items[cursor++]
            if (item.timeMs < positionMs - 300L) continue
            val clean = CommentEmojiText.replaceBracketEmojis(item.text.trim())
            if (clean.isEmpty() || recentTexts.containsKey(clean)) continue
            val tw = fillPaint.measureText(clean)
            val lane = (0 until lanes).firstOrNull { l ->
                active.none { prev ->
                    if (prev.lane != l) return@none false
                    val prevMoved = (positionMs - prev.startMs).coerceAtLeast(0L) * speed
                    prevMoved < prev.width + gapPx
                }
            } ?: continue
            val travelMs = ((w + tw) / speed).toLong().coerceIn(4500L, 16000L)
            recentTexts[clean] = positionMs + 4500L
            active += ActiveLaneItem(clean, positionMs, lane, tw, travelMs)
        }
        if (removed || active.isNotEmpty()) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!enabledFlag || active.isEmpty() || width <= 0) return
        val laneH = MobileStyle.dp(context, 28)
        val topPad = if (width > height) MobileStyle.dp(context, 44) else MobileStyle.dp(context, 22)
        val w = width.toFloat()
        for (entry in active) {
            val elapsed = (lastPosMs - entry.startMs).coerceIn(0L, entry.travelMs)
            val tw = entry.width
            val x = w - (w + tw) * (elapsed / entry.travelMs.toFloat())
            val y = topPad + entry.lane * laneH + fillPaint.textSize
            canvas.drawText(entry.text, x, y, outlinePaint)
            canvas.drawText(entry.text, x, y, fillPaint)
        }
    }
}
