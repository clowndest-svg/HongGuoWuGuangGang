// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlaybackException

/** Audio decoder failures must never blacklist a video rendition or change its decoder. */
@androidx.media3.common.util.UnstableApi
internal fun isVideoDecoderFailure(error: Throwable?): Boolean =
    error is PlaybackException &&
        error.errorCode in PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED &&
        (error !is ExoPlaybackException || error.type == ExoPlaybackException.TYPE_RENDERER &&
            error.rendererFormat?.sampleMimeType?.let(MimeTypes::isVideo) == true)

/** One software retry per episode in this Activity, shared by feed and full-screen playback. */
internal class PlaybackDecoderRecovery {
    private val softwareEpisodes = linkedSetOf<String>()

    @Synchronized fun mode(id: String?, preferred: VideoDecoderMode): VideoDecoderMode =
        if (id in softwareEpisodes) VideoDecoderMode.SOFTWARE_ONLY else preferred

    /** Media3 在主线程收到切集通知前就可能初始化下一集解码器。 */
    @Synchronized fun canQueue(current: String, next: String, preferred: VideoDecoderMode, renderer: VideoDecoderMode): Boolean =
        mode(current, preferred) == renderer && mode(next, preferred) == renderer

    @androidx.media3.common.util.UnstableApi
    @Synchronized fun trySoftware(
        id: String,
        preferred: VideoDecoderMode,
        error: PlaybackException,
        decoder: ActiveVideoDecoder?,
        softwareAvailable: Boolean,
        highResSoftwareFallbackDisabled: Boolean = false,
    ): Boolean {
        // Media3 exhausts decoder initialization candidates unless high-res software fallback was
        // stripped from getDecoderInfos; in that case ERROR_CODE_DECODER_INIT_FAILED can retry SW
        // once (bounded by PlaybackSafetyPolicy at call site).
        if (mode(id, preferred) == VideoDecoderMode.SOFTWARE_ONLY || !softwareAvailable ||
            !isVideoDecoderFailure(error)) return false
        val isDecodingFailure =
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED &&
                decoder?.hardwareAccelerated == true && !decoder.softwareOnly
        val isBlockedInitFailure =
            highResSoftwareFallbackDisabled &&
                error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED &&
                decoder?.softwareOnly != true
        if (!isDecodingFailure && !isBlockedInitFailure) return false
        softwareEpisodes += id
        while (softwareEpisodes.size > 16) softwareEpisodes.remove(softwareEpisodes.first())
        return true
    }

    /** Explicit decoder choice starts a new attempt; ordinary recovery does not reset the budget. */
    @Synchronized fun clear(id: String) { softwareEpisodes.remove(id) }
}
