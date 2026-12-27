// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import android.media.MediaCodecInfo.CodecProfileLevel
import com.hongguotv.core.VideoTracks

@UnstableApi
internal fun VideoTracks.Track.videoFormat(): Format = Format.Builder()
    .setSampleMimeType(CodecCapabilities.mime(fourcc)).setCodecs(codecs)
    .setWidth(width).setHeight(height).build()

/** Software may ignore an overstated level, but a known profile/size mismatch is not equivalent. */
@UnstableApi
internal fun supportsSoftwareProfile(codec: MediaCodecInfo, format: Format): Boolean =
    codec.softwareOnly &&
        (codec.profileLevels.isEmpty() || codec.isFormatFunctionallySupported(format))

@UnstableApi
internal fun supportsSoftwareFormat(codec: MediaCodecInfo, format: Format): Boolean =
    supportsSoftwareProfile(codec, format) &&
        (format.width <= 0 || format.height <= 0 || codec.capabilities?.videoCapabilities == null ||
            codec.isVideoSizeAndRateSupportedV21(format.width, format.height, format.frameRate.toDouble()))

@UnstableApi
internal fun videoDecoderCandidates(
    candidates: List<MediaCodecInfo>,
    format: Format,
    mode: VideoDecoderMode,
    allowHighResSoftwareFallback: Boolean = true,
): List<MediaCodecInfo> = orderVideoDecoders(
    candidates.filter {
        if (it.softwareOnly) {
            supportsSoftwareFormat(it, format) &&
                (allowHighResSoftwareFallback || mode == VideoDecoderMode.SOFTWARE_ONLY ||
                    format.width <= 0 || format.height <= 0 || minOf(format.width, format.height) <= 720)
        } else mode != VideoDecoderMode.SOFTWARE_ONLY
    },
    { it.softwareOnly }, { it.hardwareAccelerated }, { it.isFormatSupported(format) },
) { supportsCompatibleHevc(it, format, mode) }

/** 对齐手机端 HEVC 硬解放宽策略：放宽任意虚高 Main Profile Level，只要硬件解码器实际功能、尺寸（短边 <=1088，长边 <=2400）与帧率（<=60fps）支持即走硬解。 */
@UnstableApi
internal fun supportsCompatibleHevc(codec: MediaCodecInfo, format: Format, mode: VideoDecoderMode): Boolean {
    if (mode == VideoDecoderMode.SOFTWARE_ONLY) return false
    if (mode == VideoDecoderMode.COMPATIBLE_HARDWARE) return supportsHevcWithoutLevel(codec, format)
    val profile = MediaCodecUtil.getCodecProfileAndLevel(format) ?: return false
    if (profile.first != CodecProfileLevel.HEVCProfileMain ||
        minOf(format.width, format.height) !in 1..1088 || maxOf(format.width, format.height) > 2400 ||
        format.frameRate > 60f) return false
    // 缺失帧率不能跳过硬件帧率上限，缺省按 30fps 校验。
    return supportsHevcWithoutLevel(codec,
        if (format.frameRate <= 0) format.buildUpon().setFrameRate(30f).build() else format)
}

internal data class VideoDecoderSupport(val playable: Boolean, val softwareOnly: Boolean)

/** 取源线程按与渲染器相同的模式选候选。主线程缺少验轨结论时必须重新取源。 */
@UnstableApi
internal fun videoDecoderSupport(track: VideoTracks.Track, mode: VideoDecoderMode): VideoDecoderSupport {
    val unsupported = VideoDecoderSupport(false, false)
    if (!isTvVideoTrack(track) || android.os.Looper.myLooper() === android.os.Looper.getMainLooper()) return unsupported
    return try {
        val format = track.videoFormat()
        val mime = format.sampleMimeType ?: return unsupported
        val candidates = videoDecoderCandidates(MediaCodecSelector.DEFAULT.getDecoderInfos(mime, false, false), format, mode)
        VideoDecoderSupport(candidates.isNotEmpty(), candidates.isNotEmpty() && candidates.all { it.softwareOnly })
    } catch (_: Exception) {
        unsupported
    }
}

/** 与取源一起预查软解，允许降档后尺寸变小。出错回调绝不补查系统能力。 */
@UnstableApi
internal fun hasSoftwareVideoDecoder(track: VideoTracks.Track): Boolean {
    if (android.os.Looper.myLooper() === android.os.Looper.getMainLooper()) return false
    val format = track.videoFormat()
    val mime = format.sampleMimeType ?: return false
    return runCatching {
        MediaCodecSelector.DEFAULT.getDecoderInfos(mime, false, false).any { supportsSoftwareProfile(it, format) }
    }.getOrDefault(false)
}

/** 未取到头部时只能判断是否允许继续探测，不能据此交付播放器。 */
@UnstableApi
internal fun acceptsPlaybackTrack(
    track: VideoTracks.Track?,
    safety: PlaybackSafetyPolicy,
    mode: VideoDecoderMode,
    failureScope: String,
): Boolean {
    if (track == null) return safety.accepts(null, mode == VideoDecoderMode.SOFTWARE_ONLY)
    if (!isTvVideoTrack(track) || CodecCapabilities.failed(track, failureScope)) return false
    val support = videoDecoderSupport(track, mode)
    if (!support.playable) return false
    if (support.softwareOnly && mode != VideoDecoderMode.SOFTWARE_ONLY && minOf(track.width, track.height) > 720) {
        return false
    }
    return safety.accepts(track, support.softwareOnly)
}

@UnstableApi
internal fun acceptsPlaybackTrack(
    track: VideoTracks.Track?,
    safety: PlaybackSafetyPolicy,
    mode: VideoDecoderMode,
    failureScope: String,
    automaticQuality: Boolean,
): Boolean {
    // 正式播放始终需要实轨。手动画质只免除自动降档约束，仍需核对设备能力并禁止隐式 1080P 软解。
    if (track == null) return false
    if (automaticQuality) return acceptsPlaybackTrack(track, safety, mode, failureScope)
    if (!isTvVideoTrack(track)) return false
    val support = videoDecoderSupport(track, mode)
    if (!support.playable) return false
    if (support.softwareOnly && mode != VideoDecoderMode.SOFTWARE_ONLY && minOf(track.width, track.height) > 720) {
        return false
    }
    return true
}
