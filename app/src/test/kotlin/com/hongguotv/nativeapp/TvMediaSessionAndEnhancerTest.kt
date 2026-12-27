// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.content.Context
import android.media.MediaMetadata
import android.media.audiofx.AudioEffect
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Handler
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.StreamInfo
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 26])
@LooperMode(LooperMode.Mode.PAUSED)
class TvMediaSessionAndEnhancerTest {
    @Suppress("DEPRECATION")
    @Test
    fun tvMediaSessionUsesApplicationContextSetsLegacyFlagsAndClearsCallbackOnRelease() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        // 1. Public constructor binds real PlatformMediaSessionHost with applicationContext.
        val platformSession = TvMediaSession(activity, {}, {}, {}, {}, {})
        try {
            val appContext =
                TvMediaSession::class.java
                    .getDeclaredField("appContext")
                    .apply { isAccessible = true }
                    .get(platformSession)
            assertSame(activity.applicationContext, appContext)
            assertNotSame(activity, appContext)
            platformSession.update("测试短剧", 0, 60_000L, 5_000L, 1.0f, PlaybackState.STATE_PLAYING, false, true)
            platformSession.release()

            // 2. Fake host verifies API <26 flags, applicationContext handoff, and release cleanup.
            class RecordingHost(val receivedContext: Context) : MediaSessionHost {
                var recordedFlags = 0
                var recordedCallback: MediaSession.Callback? = null
                var callbackCleared = false
                var recordedActive = false
                var released = false

                override fun setFlags(flags: Int) {
                    recordedFlags = flags
                }

                override fun setCallback(callback: MediaSession.Callback?, handler: Handler?) {
                    recordedCallback = callback
                    if (callback == null) callbackCleared = true
                }

                override fun setMetadata(metadata: MediaMetadata) = Unit
                override fun setPlaybackState(state: PlaybackState) = Unit
                override fun setActive(active: Boolean) {
                    recordedActive = active
                }

                override fun release() {
                    released = true
                }
            }

            lateinit var legacyHost: RecordingHost
            val legacySession = TvMediaSession(activity, {}, {}, {}, {}, {}, sdkInt = 23) { ctx ->
                RecordingHost(ctx).also { legacyHost = it }
            }
            assertSame(activity.applicationContext, legacyHost.receivedContext)
            assertEquals(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS,
                legacyHost.recordedFlags,
            )
            assertTrue(legacyHost.recordedCallback != null)
            legacySession.update("测试短剧", 0, 60_000L, 5_000L, 1.0f, PlaybackState.STATE_PLAYING, false, true)
            assertTrue(legacyHost.recordedActive)
            legacySession.release()
            assertFalse(legacyHost.recordedActive)
            assertTrue(legacyHost.callbackCleared)
            assertTrue(legacyHost.recordedCallback == null)
            assertTrue(legacyHost.released)

            lateinit var modernHost: RecordingHost
            val modernSession = TvMediaSession(activity, {}, {}, {}, {}, {}, sdkInt = 26) { ctx ->
                RecordingHost(ctx).also { modernHost = it }
            }
            assertEquals(0, modernHost.recordedFlags)
            modernSession.release()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun playbackAudioEnhancerReleasesOnInvalidSessionOffAndEnableFailure() {
        class FakeBackend(private val enableResult: Int = AudioEffect.SUCCESS) : AudioEnhancerBackend {
            var gain = 0
            var enabledState = false
            var released = 0

            override fun setTargetGain(gainMb: Int) {
                gain = gainMb
            }

            override fun setEnabled(enabled: Boolean): Int {
                enabledState = enabled
                return if (enabled) enableResult else AudioEffect.SUCCESS
            }

            override fun release() {
                released++
            }
        }

        val created = mutableListOf<Pair<Int, FakeBackend>>()
        var nextResult = AudioEffect.SUCCESS
        val enhancer =
            PlaybackAudioEnhancer { sessionId ->
                FakeBackend(nextResult).also { created += sessionId to it }
            }

        enhancer.apply(42, AudioEnhancerLevel.CLEAR)
        assertEquals(1, created.size)
        assertEquals(AudioEnhancerLevel.CLEAR.gainMb, created[0].second.gain)
        assertEquals(0, created[0].second.released)

        // Resetting audioSessionId <= 0 must release existing HAL session.
        enhancer.apply(0, AudioEnhancerLevel.CLEAR)
        assertEquals(1, created[0].second.released)

        // Failed setEnabled() must immediately release to prevent HAL leak.
        nextResult = AudioEffect.ERROR_INVALID_OPERATION
        enhancer.apply(99, AudioEnhancerLevel.SOFT)
        assertEquals(2, created.size)
        assertEquals(1, created[1].second.released)

        // OFF level releases any active backend cleanly.
        nextResult = AudioEffect.SUCCESS
        enhancer.apply(100, AudioEnhancerLevel.SOFT)
        assertEquals(0, created[2].second.released)
        enhancer.apply(100, AudioEnhancerLevel.OFF)
        assertEquals(1, created[2].second.released)
    }

    @Test
    fun stallGuardPerEpisodeFrameBaselinePreventsAudioOnlyFalseStall() {
        val guard = PlaybackStallGuard(timeoutMs = 20_000L)
        // Episode 1 advances videoFrameSequence to 500.
        assertFalse(guard.offer("ep1", 0L, frames = 10, eligible = true, videoFrameSequence = 500L))
        // Episode 2 is audio-only (frames=null) and inherits monotonic videoFrameSequence=500.
        assertFalse(guard.offer("ep2", 1_000L, frames = null, eligible = true, videoFrameSequence = 500L))
        assertFalse(guard.offer("ep2", 30_000L, frames = null, eligible = true, videoFrameSequence = 500L))
        assertFalse(guard.offer("ep2", 60_000L, frames = null, eligible = true, videoFrameSequence = 500L))

        // Episode 3 advances videoFrameSequence past its baseline (500 -> 510) then freezes -> real stall!
        assertFalse(guard.offer("ep3", 61_000L, frames = null, eligible = true, videoFrameSequence = 500L))
        assertFalse(guard.offer("ep3", 62_000L, frames = null, eligible = true, videoFrameSequence = 510L))
        assertTrue(guard.offer("ep3", 82_000L, frames = null, eligible = true, videoFrameSequence = 510L))
    }

    @Test
    fun gradualPreloaderReschedulesTickOnEnqueueAfterQueueDrained() {
        val preloader = GradualPreloader({ true }, initialDelay = 100L, gap = 50L)
        val firstDone = CountDownLatch(1)
        val lateDone = CountDownLatch(1)
        try {
            preloader.enqueue("first") { firstDone.countDown() }
            preloader.resume()
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
            assertTrue(firstDone.await(2, TimeUnit.SECONDS))
            repeat(100) {
                ShadowLooper.idleMainLooper()
                if (!preloader.busy) return@repeat
                Thread.sleep(5)
            }
            // Drain the post-completion gap tick so queue becomes idle.
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
            // Enqueueing after drain while active must reschedule and execute!
            preloader.enqueue("late") { lateDone.countDown() }
            ShadowLooper.idleMainLooper(60, TimeUnit.MILLISECONDS)
            assertTrue(lateDone.await(2, TimeUnit.SECONDS))
        } finally {
            preloader.close()
        }
    }

    @Test
    fun episodePanelGuardsEmptyCountAndFocusesAttachedViewWhenShowJumpFalse() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            val host = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val menu = LinearLayout(activity)
            val anchor = TextView(activity).apply {
                id = View.generateViewId()
                isFocusable = true
                isFocusableInTouchMode = true
            }
            menu.addView(anchor)
            host.addView(menu)
            activity.setContentView(host)

            // Empty episodes must not crash.
            val emptyPanel = EpisodePanel(activity, count = 0, current = 0, { _, _, _ -> }, {}, {})
            emptyPanel.show(host, anchor)
            assertEquals(1, host.childCount)

            // OOB current must clamp cleanly and focus an attached view (not detached jump button).
            val panel = EpisodePanel(activity, count = 5, current = 99, { _, _, _ -> }, {}, {})
            panel.show(host, anchor)
            val focused = host.findFocus()
            assertTrue("Focus must land on an attached view", focused != null && focused.isAttachedToWindow)
            panel.dismiss()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test
    fun videoDataSourceThrowsOutOfRangeDataSourceExceptionAndResetsCountersOnClose() {
        val file = ByteArray(1024 * 1024)
        ByteBuffer.wrap(file).putInt(8).put("ftyp".toByteArray()).putInt(8).put("moov".toByteArray())
        val http =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val range = chain.request().header("Range")!!.removePrefix("bytes=").split('-').map(String::toInt)
                    val end = minOf(file.lastIndex, range[1])
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(206)
                        .message("Partial Content")
                        .header("Content-Range", "bytes ${range[0]}-$end/${file.size}")
                        .body(file.copyOfRange(range[0], end + 1).toResponseBody())
                        .build()
                }
                .build()
        val video = RemoteVideo(http, StreamInfo("https://example.test/video.mp4", null, "测试")).prepare()
        val source = VideoDataSource(video)
        try {
            val oobSpec = DataSpec.Builder()
                .setUri(Uri.parse("hongguotv://episode/1"))
                .setPosition(video.total + 1)
                .build()
            val error = assertThrows(DataSourceException::class.java) { source.open(oobSpec) }
            assertEquals(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE, error.reason)

            val okSpec = DataSpec.Builder()
                .setUri(Uri.parse("hongguotv://episode/1"))
                .setPosition(0L)
                .build()
            assertEquals(video.total, source.open(okSpec))
            val buf = ByteArray(64)
            assertTrue(source.read(buf, 0, buf.size) > 0)
            source.close()

            val remaining = VideoDataSource::class.java.getDeclaredField("remaining").apply { isAccessible = true }.getLong(source)
            val rangeRemaining = VideoDataSource::class.java.getDeclaredField("rangeRemaining").apply { isAccessible = true }.getInt(source)
            assertEquals(0L, remaining)
            assertEquals(0, rangeRemaining)
        } finally {
            source.close()
            video.close()
        }
    }
}
