// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime

/** Reduce quality after sustained HEVC software overload, including faster playback and the feed. */
@UnstableApi
internal class SoftwareVideoFallback(
    private val player: ExoPlayer,
    private val diagnostics: PlaybackDiagnostics,
    private val onOverload: (ExoPlayer) -> Unit,
) : AnalyticsListener {
    private val drops = SoftwareVideoDropGuard()
    private var dropPeriod: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId? = null
    override fun onVideoDecoderInitialized(eventTime: EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) =
        drops.reset()

    override fun onVideoDecoderReleased(eventTime: EventTime, decoderName: String) = drops.reset()

    override fun onIsPlayingChanged(eventTime: EventTime, isPlaying: Boolean) {
        if (!isPlaying) drops.reset()
    }

    override fun onPlaybackParametersChanged(eventTime: EventTime, parameters: androidx.media3.common.PlaybackParameters) =
        drops.reset()

    override fun onPositionDiscontinuity(eventTime: EventTime, oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (reason != Player.DISCONTINUITY_REASON_INTERNAL) drops.reset()
    }

    override fun onDroppedVideoFrames(eventTime: EventTime, droppedFrames: Int, elapsedMs: Long) {
        // 同一播放器跨集复用时，两集各一次丢帧不能合并成一次降档。
        val period = eventTime.mediaPeriodId ?: return
        if (period != eventTime.currentMediaPeriodId) return
        if (period != dropPeriod) {
            dropPeriod = period
            drops.reset()
        }
        val mime = player.videoFormat?.sampleMimeType
        if (diagnostics.videoDecoder?.softwareOnly == true && player.isPlaying &&
            (mime == MimeTypes.VIDEO_H265 || mime == MimeTypes.VIDEO_H264) &&
            drops.offer(droppedFrames, elapsedMs, eventTime.realtimeMs)
        ) onOverload(player)
    }

}

internal class SoftwareVideoDropGuard {
    private var lastLargeDropAt: Long? = null

    fun offer(droppedFrames: Int, elapsedMs: Long, timestampMs: Long): Boolean {
        if (droppedFrames < 50 || elapsedMs !in 1L..10_000L) {
            reset()
            return false
        }
        val previous = lastLargeDropAt
        lastLargeDropAt = timestampMs
        return previous != null && timestampMs - previous in 1L..12_000L
    }

    fun reset() {
        lastLargeDropAt = null
    }
}
