// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

/** Detect a decoder stall or a buffer that stops filling during playback. */
internal class PlaybackStallGuard(private val timeoutMs: Long = 20_000) {
    private data class BufferProgress(val positionMs: Long, val bufferedMs: Long, val since: Long)

    private var episode = ""
    private var lastFrameSample: Pair<Int?, Long>? = null
    private var episodeFrameSequenceBaseline: Long? = null
    private var bufferProgress: BufferProgress? = null
    private var lastProgressAt = 0L
    private var recoveries = 0

    /** 新中继会话独立计时，失败直接交给手动重试，不消耗本地解码器的恢复额度。 */
    fun startRelaySession() {
        suspendObservation()
        recoveries = 0
    }

    fun suspendObservation() {
        lastFrameSample = null
        bufferProgress = null
    }

    fun bufferingStalled(now: Long, positionMs: Long, bufferedMs: Long, eligible: Boolean): Boolean {
        if (!eligible) {
            bufferProgress = null
            return false
        }
        val previous = bufferProgress
        if (previous == null || positionMs != previous.positionMs || bufferedMs > previous.bufferedMs) {
            bufferProgress = BufferProgress(positionMs, bufferedMs, now)
            return false
        }
        if (now - previous.since < timeoutMs) return false
        bufferProgress = null
        return true
    }

    fun offer(episodeId: String, now: Long, frames: Int?, eligible: Boolean, videoFrameSequence: Long = 0L): Boolean {
        if (episodeId != episode) {
            episode = episodeId
            recoveries = 0
            lastFrameSample = null
            episodeFrameSequenceBaseline = videoFrameSequence
        }
        val baseline = episodeFrameSequenceBaseline
        if (baseline == null || videoFrameSequence < baseline) {
            episodeFrameSequenceBaseline = videoFrameSequence
        }
        val hasEpisodeVideoMetadata =
            episodeFrameSequenceBaseline != null && videoFrameSequence > episodeFrameSequenceBaseline!!
        if (!eligible || episodeId.isEmpty() || (frames == null && !hasEpisodeVideoMetadata)) {
            lastFrameSample = null
            lastProgressAt = now
            return false
        }
        val frameSample = frames to videoFrameSequence
        if (frameSample != lastFrameSample) {
            lastFrameSample = frameSample
            lastProgressAt = now
            return false
        }
        if (recoveries >= 2 || now - lastProgressAt < timeoutMs) return false
        recoveries++
        lastFrameSample = null
        lastProgressAt = now
        return true
    }
}
