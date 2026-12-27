// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.os.Build
import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener

/** Android 6~11 老旧厂商 OMX（尤其 Amlogic .awesome）强制异步队列易引发帧抖动与音画脱轨，保持 Media3 默认策略（API 31+ 自动启用）。 */
@UnstableApi
internal fun shouldUseAsyncMediaCodecQueueing(@Suppress("UNUSED_PARAMETER") sdk: Int): Boolean = false

/** Amlogic OMX 驱动与低内存 32 位受限设备统一屏蔽 KEY_OPERATING_RATE，防止 1080P/切倍速触发帧节奏错乱。 */
@UnstableApi
internal fun shouldSuppressOperatingRate(
    @Suppress("UNUSED_PARAMETER") sdk: Int,
    constrained: Boolean,
    codecName: String?,
): Boolean = constrained || codecName?.startsWith("OMX.amlogic.", ignoreCase = true) == true

/** Amlogic 老式 OMX 跨分辨率复用易导致输出口卡死/脉冲卡顿，分辨率变更时强制干净重建。 */
internal fun shouldAvoidAmlogicAdaptiveReuse(
    codecName: String?,
    oldWidth: Int,
    oldHeight: Int,
    newWidth: Int,
    newHeight: Int,
): Boolean =
    codecName?.startsWith("OMX.amlogic.", ignoreCase = true) == true &&
        oldWidth > 0 && oldHeight > 0 && newWidth > 0 && newHeight > 0 &&
        (oldWidth != newWidth || oldHeight != newHeight)

/** 仅 Android 5 需要 650ms 大音频缓冲防主线程停顿；Android 6+ 维持 250ms 标准低延迟缓冲避免 Amlogic HAL 音画滞后。 */
@UnstableApi
internal fun audioMinPcmBufferDurationUs(sdk: Int, @Suppress("UNUSED_PARAMETER") constrained: Boolean): Int =
    if (sdk <= 22) 650_000 else 250_000

@UnstableApi
internal fun playbackRenderers(
    context: Context,
    diagnostics: PlaybackDiagnostics? = null,
    constrained: Boolean = false,
    videoDecoderMode: () -> VideoDecoderMode,
): DefaultRenderersFactory =
    PlaybackRenderers(context, diagnostics, constrained, videoDecoderMode)
        .setEnableDecoderFallback(true)
        .apply {
            if (shouldUseAsyncMediaCodecQueueing(Build.VERSION.SDK_INT)) {
                forceEnableMediaCodecAsynchronousQueueing()
            }
        }
        .setExtensionRendererMode(
            audioExtensionRendererMode(Build.VERSION.SDK_INT, BuildConfig.LEGACY_AUDIO)
        )

internal fun <T> orderVideoDecoders(
    candidates: List<T>,
    softwareOnly: (T) -> Boolean,
    hardwareAccelerated: (T) -> Boolean,
    supportsFormat: (T) -> Boolean,
    supportsCompatibleHardware: (T) -> Boolean = { false },
): List<T> {
    val (software, others) = candidates.partition(softwareOnly)
    val (supported, unsupported) = others.partition(supportsFormat)
    val preferred = supported.sortedByDescending(hardwareAccelerated)
    // Lack of a software decoder is not permission to feed an unsupported format to a driver.
    return preferred + unsupported.filter(supportsCompatibleHardware) + software
}

// Some HEVC streams declare a higher level than their coded dimensions and frame rate need.
@UnstableApi
internal fun supportsHevcWithoutLevel(codec: MediaCodecInfo, format: Format): Boolean =
    codec.hardwareAccelerated && format.sampleMimeType == MimeTypes.VIDEO_H265 &&
        format.width > 0 && format.height > 0 && codec.isFormatFunctionallySupported(format) &&
        codec.isVideoSizeAndRateSupportedV21(format.width, format.height, format.frameRate.toDouble())

/** HLS 可能只携带 MIME，若同时声明 codecs 则每个视频声明都必须与 MIME 一致。 */
internal fun allowedVideoFormat(mime: String?, codecs: String?): Boolean {
    if (mime != MimeTypes.VIDEO_H264 && mime != MimeTypes.VIDEO_H265) return false
    if (codecs == null) return true
    return codecs.split(',').all {
        when (it.trim().substringBefore('.').lowercase()) {
            "avc1", "avc3" -> mime == MimeTypes.VIDEO_H264
            "hvc1", "hev1" -> mime == MimeTypes.VIDEO_H265
            else -> false
        }
    }
}

@UnstableApi
private class PlaybackVideoRenderer(
    builder: MediaCodecVideoRenderer.Builder,
    private val diagnostics: PlaybackDiagnostics?,
    private val constrained: Boolean,
    private val videoDecoderMode: () -> VideoDecoderMode,
) : MediaCodecVideoRenderer(builder) {
    private var initializedMode: VideoDecoderMode? = null
    private var activeCodecName: String? = null

    override fun getCodecOperatingRateV23(
        targetPlaybackSpeed: Float,
        format: Format,
        streamFormats: Array<Format>,
    ): Float {
        val codecName = activeCodecName ?: codecInfo?.name
        if (shouldSuppressOperatingRate(Build.VERSION.SDK_INT, constrained, codecName)) {
            // Amlogic Android 9 等 OMX 驱动在切倍速或 1080P 动态更新 KEY_OPERATING_RATE 时易触发帧节奏错乱。
            return CODEC_OPERATING_RATE_UNSET
        }
        return super.getCodecOperatingRateV23(targetPlaybackSpeed, format, streamFormats)
    }
    override fun getDecoderInfos(
        mediaCodecSelector: MediaCodecSelector,
        format: Format,
        requiresSecureDecoder: Boolean,
    ): List<MediaCodecInfo> {
        if (android.os.Looper.myLooper() === android.os.Looper.getMainLooper() ||
            !allowedVideoFormat(format.sampleMimeType, format.codecs)) return emptyList()
        val mode = videoDecoderMode()
        val candidates = videoDecoderCandidates(
            super.getDecoderInfos(mediaCodecSelector, format, requiresSecureDecoder),
            format,
            mode,
            allowHighResSoftwareFallback = false,
        )
        android.util.Log.i("HGPlayback", "videoCandidates mode=$mode mime=${format.sampleMimeType} " +
            "codecs=${format.codecs} size=${format.width}x${format.height} decoders=${candidates.joinToString { it.name }}")
        return candidates
    }

    override fun canReuseCodec(
        codecInfo: MediaCodecInfo,
        oldFormat: Format,
        newFormat: Format,
    ): DecoderReuseEvaluation {
        val mode = videoDecoderMode()
        val allowSoftware = mode == VideoDecoderMode.SOFTWARE_ONLY ||
            newFormat.width <= 0 || newFormat.height <= 0 || minOf(newFormat.width, newFormat.height) <= 720
        val canUseDecoder = android.os.Looper.myLooper() !== android.os.Looper.getMainLooper() &&
            allowedVideoFormat(newFormat.sampleMimeType, newFormat.codecs) &&
            ((allowSoftware && supportsSoftwareFormat(codecInfo, newFormat)) ||
                (!codecInfo.softwareOnly && mode != VideoDecoderMode.SOFTWARE_ONLY && (codecInfo.isFormatSupported(newFormat) ||
                supportsCompatibleHevc(codecInfo, newFormat, mode))))
        if (!canUseDecoder ||
            (initializedMode != null && initializedMode != mode) ||
            shouldAvoidAmlogicAdaptiveReuse(codecInfo.name, oldFormat.width, oldFormat.height, newFormat.width, newFormat.height)
        ) {
            return DecoderReuseEvaluation(
                codecInfo.name,
                oldFormat,
                newFormat,
                DecoderReuseEvaluation.REUSE_RESULT_NO,
                DecoderReuseEvaluation.DISCARD_REASON_APP_OVERRIDE,
            )
        }
        return super.canReuseCodec(codecInfo, oldFormat, newFormat)
    }

    override fun onCodecInitialized(
        name: String,
        configuration: MediaCodecAdapter.Configuration,
        initializedTimestampMs: Long,
        initializationDurationMs: Long,
    ) {
        super.onCodecInitialized(name, configuration, initializedTimestampMs, initializationDurationMs)
        initializedMode = videoDecoderMode()
        activeCodecName = name
        diagnostics?.videoDecoder = configuration.codecInfo.let {
            ActiveVideoDecoder(name, it.hardwareAccelerated, it.softwareOnly)
        }
    }

    override fun onCodecReleased(name: String) {
        initializedMode = null
        activeCodecName = null
        diagnostics?.videoDecoder = null
        super.onCodecReleased(name)
    }
}

/** 仅在软解路径提前抽帧追赶；硬解交给 OMX/MediaCodec 自身时间戳与 DPB 重排节奏，避免 Amlogic 等解码器音画不同步。 */
@UnstableApi
internal fun lateThresholdToDropDecoderInputUs(
    mode: VideoDecoderMode,
    @Suppress("UNUSED_PARAMETER") constrained: Boolean = false,
): Long = if (mode == VideoDecoderMode.SOFTWARE_ONLY) 50_000L else C.TIME_UNSET

@UnstableApi
internal fun audioExtensionRendererMode(sdk: Int, legacyAudio: Boolean): Int =
    if (legacyAudio && sdk <= 22) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
    else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF

@UnstableApi
private class PlaybackRenderers(
    context: Context,
    private val diagnostics: PlaybackDiagnostics?,
    private val constrained: Boolean,
    private val videoDecoderMode: () -> VideoDecoderMode,
) : DefaultRenderersFactory(context) {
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
        // Media3 uses this selector for both track capabilities and codec initialization.
        val videoSelector = MediaCodecSelector { mimeType, secure, tunneling ->
            if (android.os.Looper.myLooper() === android.os.Looper.getMainLooper() ||
                !allowedVideoFormat(mimeType, null)) return@MediaCodecSelector emptyList()
            val candidates = mediaCodecSelector.getDecoderInfos(mimeType, secure, tunneling)
            if (videoDecoderMode() == VideoDecoderMode.SOFTWARE_ONLY) candidates.filter { it.softwareOnly } else candidates
        }
        // The only bundled extension is the Android 5 audio renderer.
        val builder = MediaCodecVideoRenderer.Builder(context)
            .setCodecAdapterFactory(codecAdapterFactory)
            .setMediaCodecSelector(videoSelector)
            .setEnableDecoderFallback(enableDecoderFallback)
            .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
            .setEventHandler(eventHandler)
            .setEventListener(eventListener)
            .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY)
        val lateThresholdUs = lateThresholdToDropDecoderInputUs(videoDecoderMode(), constrained)
        if (lateThresholdUs != C.TIME_UNSET) {
            // 仅在软解路径配合 MP4 GOP 非参考帧标记提前抽帧追赶；硬解不截断输入流。
            builder.experimentalSetLateThresholdToDropDecoderInputUs(lateThresholdUs)
        }
        out += PlaybackVideoRenderer(
            builder,
            diagnostics,
            constrained,
            videoDecoderMode,
        )
    }

    /** 仅 Android 5 保留 650ms AudioTrack 缓冲；Android 6+ 维持标准 250ms 低延迟缓冲，并统一关闭 Float 与 HAL 倍速走 Sonic 稳态变速。 */
    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink? {
        if (Build.VERSION.SDK_INT > 22) {
            return super.buildAudioSink(context, false, false)
        }
        return DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(false)
            .setEnableAudioTrackPlaybackParams(false)
            .setAudioTrackBufferSizeProvider(
                DefaultAudioTrackBufferSizeProvider.Builder()
                    .setMinPcmBufferDurationUs(audioMinPcmBufferDurationUs(Build.VERSION.SDK_INT, constrained))
                    .build()
            )
            .build()
    }
}
