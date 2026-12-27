// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager
import com.hongguotv.core.Detail
import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.Series
import com.hongguotv.core.StreamInfo
import com.hongguotv.core.VideoTracks
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
@LooperMode(LooperMode.Mode.PAUSED)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class FeedPlaybackTest {
    private fun getField(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun verifiedClip(
        seriesId: String,
        episodeId: String,
        mode: VideoDecoderMode = VideoDecoderMode.AUTOMATIC,
        width: Int = 720,
        height: Int = 1280,
    ): TrialClip {
        val track = VideoTracks.Track("hvc1", width, height)
        val video = RemoteVideo(OkHttpClient(), StreamInfo("https://example.test/$episodeId", null, "测试"))
        return TrialClip(
            detail = Detail(Series(seriesId, "短剧$seriesId"), listOf(episodeId)),
            video = video,
            track = track,
            verified = VerifiedVideo(listOf(track), mode, softwareAvailable = true),
        )
    }

    private fun decodingError(): ExoPlaybackException =
        ExoPlaybackException.createForRenderer(
            IllegalStateException("hardware decode failure"),
            "video",
            0,
            Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).build(),
            C.FORMAT_HANDLED,
            null,
            false,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
        )

    @Test
    fun activeClipReplacementOnSoftwareFallbackAndDowngradeEvictsStalePreloadSource() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val recovery = PlaybackDecoderRecovery()
        val playback = Media3TrialPlayback(controller.get(), decoderRecovery = recovery)
        val hwClip = verifiedClip("s1", "101", VideoDecoderMode.AUTOMATIC, 1080, 1920)
        val swClip = verifiedClip("s1", "101", VideoDecoderMode.SOFTWARE_ONLY, 720, 1280)
        val downgradedSwClip = verifiedClip("s1", "101", VideoDecoderMode.SOFTWARE_ONLY, 480, 854)
        try {
            playback.setCurrentIndex(0)
            playback.load(hwClip, 0L, false)

            val preloadManager = getField(playback, "preloadManager") as DefaultPreloadManager
            @Suppress("UNCHECKED_CAST")
            val items = getField(playback, "items") as Map<String, MediaItem?>
            @Suppress("UNCHECKED_CAST")
            val itemMeta = getField(playback, "itemMeta") as Map<String, Any>

            val hwItem = requireNotNull(items["s1:101"])
            val hwSource = requireNotNull(preloadManager.getMediaSource(hwItem))

            // Same RemoteVideo + same softwareOnly mode reuses the existing PreloadMediaSource.
            playback.load(hwClip, 1_500L, false)
            assertSame(hwSource, preloadManager.getMediaSource(requireNotNull(items["s1:101"])))

            // Trigger hardware-to-software fallback on the active episode.
            val diagnostics = getField(playback, "diagnostics") as PlaybackDiagnostics
            diagnostics.videoDecoder = ActiveVideoDecoder("OMX.vendor.hevc.decoder", true, false)
            assertTrue(playback.trySoftwareFallback(hwClip, decodingError()))
            assertEquals(VideoDecoderMode.SOFTWARE_ONLY, recovery.mode("101", VideoDecoderMode.AUTOMATIC))

            // Selecting replacement SW clip with the same series:episode key must evict stale source.
            assertTrue(playback.select(swClip, 1_500L, false))
            val swItem = requireNotNull(items["s1:101"])
            val swSource = requireNotNull(preloadManager.getMediaSource(swItem))
            assertNotSame("Stale HW PreloadMediaSource must not be reused after SW fallback", hwSource, swSource)
            val swMeta = requireNotNull(itemMeta["s1:101"])
            assertSame(swClip.video, getField(swMeta, "video"))
            assertEquals(true, getField(swMeta, "softwareOnly"))

            // Replacing active clip again with a lower-tier RemoteVideo in same SW mode also creates a fresh source.
            playback.load(downgradedSwClip, 1_500L, false)
            val downgradedSource = requireNotNull(preloadManager.getMediaSource(requireNotNull(items["s1:101"])))
            assertNotSame("Stale PreloadMediaSource must not be reused when RemoteVideo changes", swSource, downgradedSource)
            val downgradedMeta = requireNotNull(itemMeta["s1:101"])
            assertSame(downgradedSwClip.video, getField(downgradedMeta, "video"))
            assertEquals(true, getField(downgradedMeta, "softwareOnly"))
        } finally {
            playback.release()
            hwClip.close()
            swClip.close()
            downgradedSwClip.close()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun removeSeriesEvictsAllInactiveEpisodesWhilePreservingActiveEpisodeAndOtherSeries() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val playback = Media3TrialPlayback(controller.get())
        val ep1 = verifiedClip("s1", "101")
        val ep2 = verifiedClip("s1", "102")
        val ep3 = verifiedClip("s1", "103")
        val other = verifiedClip("s2", "201")
        try {
            playback.setCurrentIndex(0)
            playback.load(ep1, 0L, false)
            playback.queue(ep2, 1)
            playback.queue(ep3, 2)
            playback.queue(other, 3)

            @Suppress("UNCHECKED_CAST")
            val items = getField(playback, "items") as Map<String, MediaItem?>
            @Suppress("UNCHECKED_CAST")
            val itemMeta = getField(playback, "itemMeta") as Map<String, Any>
            assertEquals(setOf("s1:101", "s1:102", "s1:103", "s2:201"), items.keys)

            playback.remove("s1")

            assertEquals(setOf("s1:101", "s2:201"), items.keys)
            assertEquals(setOf("s1:101", "s2:201"), itemMeta.keys)
            assertFalse(playback.select(ep2, 0L, false))
            assertFalse(playback.select(ep3, 0L, false))
            assertTrue(playback.select(other, 0L, false))
        } finally {
            playback.release()
            ep1.close()
            ep2.close()
            ep3.close()
            other.close()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun queuedClipsTrackTheirOwnSoftwareOnlyModeIndependentlyOfActiveClip() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val recovery = PlaybackDecoderRecovery()
        val hwDecoder = ActiveVideoDecoder("OMX.vendor.hevc.decoder", true, false)
        assertTrue(recovery.trySoftware("101", VideoDecoderMode.AUTOMATIC, decodingError(), hwDecoder, true))

        val playback = Media3TrialPlayback(controller.get(), decoderRecovery = recovery)
        val activeSw = verifiedClip("s1", "101", VideoDecoderMode.SOFTWARE_ONLY)
        val queuedHw = verifiedClip("s2", "201", VideoDecoderMode.AUTOMATIC)
        try {
            playback.setCurrentIndex(0)
            playback.load(activeSw, 0L, false)
            playback.queue(queuedHw, 1)

            @Suppress("UNCHECKED_CAST")
            val itemMeta = getField(playback, "itemMeta") as Map<String, Any>
            val activeMeta = itemMeta["s1:101"]
            val queuedMeta = itemMeta["s2:201"]
            assertNotNull(activeMeta)
            assertNotNull(queuedMeta)
            assertEquals(true, getField(activeMeta!!, "softwareOnly"))
            assertEquals(false, getField(queuedMeta!!, "softwareOnly"))
        } finally {
            playback.release()
            activeSw.close()
            queuedHw.close()
            controller.pause().stop().destroy()
        }
    }
}
