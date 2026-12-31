// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.PriorityQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class ArtworkLoaderTest {
    private fun getField(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun pngBytes(width: Int, height: Int): ByteArray {
        val source = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            // In OpenJDK PNGImageWriter, quality=100 maps to Deflater.NO_COMPRESSION (9.2 MB for
            // 1200x1920, exceeding ArtworkCache's 4 MiB file limit); quality=0 selects max lossless
            // PNG deflate compression (~10 KB).
            ByteArrayOutputStream()
                .also { source.compress(Bitmap.CompressFormat.PNG, 0, it) }
                .toByteArray()
        } finally {
            source.recycle()
        }
    }

    private fun layout(view: View, width: Int = 960, height: Int = 540) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, width, height)
        ShadowLooper.idleMainLooper()
    }

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
            ShadowLooper.idleMainLooper()
        }
    }

    private fun setLowRam(activity: Activity) {
        val manager = activity.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(manager).setMemoryInfo(ActivityManager.MemoryInfo().apply {
            totalMem = 1024L * 1024L * 1024L
        })
    }

    @Test
    fun lowRamDecodesAboveTwoMegapixelPosterWithRgb565AndRespectsMaxEdgeCap() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        setLowRam(activity)
        val loader = ArtworkLoader(activity)
        try {
            // Verify >2.2MP poster on <=2.5GB device doubles inSampleSize instead of failing.
            val posterPlan = loader.planDecode(
                outWidth = 1200,
                outHeight = 1920,
                targetWidth = 640,
                targetHeight = 1024,
                crop = false,
                maxEdgePx = 1024,
            )
            assertNotNull("Expected >2MP poster to decode on low-RAM TV", posterPlan)
            assertEquals(2, posterPlan!!.inSampleSize)
            assertEquals(Bitmap.Config.RGB_565, posterPlan.config)

            // Verify maxEdgePx = 640 is respected during CENTER_CROP instead of overridden by 1024.
            val backdropPlan = loader.planDecode(
                outWidth = 1080,
                outHeight = 1920,
                targetWidth = 640,
                targetHeight = 360,
                crop = true,
                maxEdgePx = 640,
            )
            assertNotNull(backdropPlan)
            assertTrue("Long edge must not exceed maxEdgePx=640", maxOf(backdropPlan!!.targetWidth, backdropPlan.targetHeight) <= 640)

            // End-to-end decode of a 1200x1920 (>2.3MP) poster from disk cache on low-RAM device.
            val bytes = pngBytes(1200, 1920)
            assertTrue("Compressed test PNG must fit under 4 MiB cache cap (was ${bytes.size})", bytes.size in 12..(4 * 1024 * 1024))
            val cache = ArtworkCache(File(activity.applicationContext.cacheDir, "artwork-v1"))
            val url = "https://example.invalid/poster-1200x1920.png"
            cache.put(url, bytes)
            assertNotNull("Expected test poster to be written to disk cache", cache.get(url))

            val view = ImageView(activity).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
            activity.setContentView(
                FrameLayout(activity).apply { addView(view, FrameLayout.LayoutParams(640, 1024)) }
            )
            layout(activity.window.decorView, 960, 1080)
            loader.load(view, url, ArtworkLoader.PRIORITY_FOCUSED, maxEdgePx = 1024)

            waitUntil { view.drawable != null }
            val decoded = (view.drawable as? BitmapDrawable)?.bitmap
            assertNotNull("Expected >2MP poster bitmap on low-RAM device", decoded)
            assertEquals(Bitmap.Config.RGB_565, decoded!!.config)
            assertTrue("Decoded width ${decoded.width} must not upscale beyond 640", decoded.width <= 640)
            assertTrue("Decoded height ${decoded.height} must not upscale beyond 1024", decoded.height <= 1024)
            assertNotNull("Valid poster must remain in disk cache after low-RAM decode", cache.get(url))
        } finally {
            loader.close()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun keepPreviousClearsStaleDrawableWhenReplacementLoadFails() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val server = MockWebServer()
        val validPng = pngBytes(120, 160)
        server.enqueue(MockResponse().setBody(Buffer().write(validPng)))
        server.enqueue(MockResponse().setResponseCode(500))
        server.start()
        val loader = ArtworkLoader(activity)
        try {
            val view = ImageView(activity)
            activity.setContentView(
                FrameLayout(activity).apply { addView(view, FrameLayout.LayoutParams(120, 160)) }
            )
            layout(activity.window.decorView, 960, 540)

            val urlA = "http://127.0.0.1:${server.port}/drama-a.png"
            val urlB = "http://127.0.0.1:${server.port}/drama-b.png"
            loader.load(view, urlA, ArtworkLoader.PRIORITY_FOCUSED, keepPrevious = true)
            waitUntil { view.drawable != null }
            assertNotNull(view.drawable)

            loader.load(view, urlB, ArtworkLoader.PRIORITY_FOCUSED, keepPrevious = true)
            waitUntil { view.drawable == null && server.requestCount >= 2 }
            assertNull("Stale poster must be cleared when keepPrevious replacement fails", view.drawable)
        } finally {
            loader.close()
            server.shutdown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun transientDetachPreservesListenersAndReloadsOnReattach() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val validPng = pngBytes(120, 160)
        val hits = AtomicInteger(0)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (hits.incrementAndGet() == 1) {
                    firstStarted.countDown()
                    releaseFirst.await(5, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(500)
                } else {
                    MockResponse().setBody(Buffer().write(validPng))
                }
            }
        }
        server.start()
        val loader = ArtworkLoader(activity)
        try {
            val container = FrameLayout(activity)
            val view = ImageView(activity)
            container.addView(view, FrameLayout.LayoutParams(120, 160))
            activity.setContentView(container)
            layout(activity.window.decorView, 960, 540)

            val url = "http://127.0.0.1:${server.port}/transient-detach.png"
            loader.load(view, url, ArtworkLoader.PRIORITY_FOCUSED)
            assertTrue(firstStarted.await(3, TimeUnit.SECONDS))

            // Transient detach cancels active request without destroying listeners.
            container.removeView(view)
            releaseFirst.countDown()
            ShadowLooper.idleMainLooper()

            // Re-attaching the same view must automatically reload without another load() call.
            container.addView(view, FrameLayout.LayoutParams(120, 160))
            layout(activity.window.decorView, 960, 540)
            waitUntil { view.drawable != null }
            assertNotNull("Expected image to reload after transient detach/re-attach", view.drawable)
            assertTrue(hits.get() >= 2)
        } finally {
            releaseFirst.countDown()
            loader.close()
            server.shutdown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun maxPendingEvictsNewestTailJobInsteadOfEarliestVisibleCard() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        setLowRam(activity) // Single worker thread makes pending queue eviction deterministic.
        val blockerStarted = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/blocker") {
                    blockerStarted.countDown()
                    releaseBlocker.await(5, TimeUnit.SECONDS)
                }
                return MockResponse().setResponseCode(404)
            }
        }
        server.start()
        val loader = ArtworkLoader(activity)
        try {
            val root = FrameLayout(activity)
            activity.setContentView(root)
            val blocker = ImageView(activity)
            root.addView(blocker, FrameLayout.LayoutParams(100, 100))
            layout(activity.window.decorView, 960, 540)
            loader.load(blocker, "http://127.0.0.1:${server.port}/blocker", ArtworkLoader.PRIORITY_FOCUSED)
            assertTrue(blockerStarted.await(3, TimeUnit.SECONDS))

            val urls = (1..25).map { idx -> "http://127.0.0.1:${server.port}/card-$idx.png" }
            urls.forEach { url ->
                val iv = ImageView(activity)
                root.addView(iv, FrameLayout.LayoutParams(100, 100))
                iv.layout(0, 0, 100, 100)
                loader.load(iv, url, ArtworkLoader.PRIORITY_VISIBLE)
            }

            val signal = getField(loader, "signal")!!
            val queuedUrls = synchronized(signal) {
                @Suppress("UNCHECKED_CAST")
                val pending = getField(loader, "pending") as PriorityQueue<Any>
                pending.map { job -> getField(getField(job, "key")!!, "url") as String }.toSet()
            }
            assertEquals(24, queuedUrls.size)
            assertTrue("Earliest visible card #1 must not be evicted", urls.first() in queuedUrls)
            assertFalse("Tail card #24 should be evicted before earliest visible cards", urls[23] in queuedUrls)
            assertTrue("Newly queued card #25 should replace tail slot", urls[24] in queuedUrls)
        } finally {
            releaseBlocker.countDown()
            loader.close()
            server.shutdown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun transientOutOfMemoryErrorDoesNotPermanentlyMarkBindingFailed() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val loader = ArtworkLoader(activity)
        val validPng = pngBytes(100, 100)
        val attempts = AtomicInteger(0)
        val firstDone = CountDownLatch(1)
        val allowSecond = CountDownLatch(1)
        try {
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val n = attempts.incrementAndGet()
                if (n == 1) {
                    firstDone.countDown()
                    throw OutOfMemoryError("simulated transient OOM")
                }
                allowSecond.await(5, TimeUnit.SECONDS)
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(validPng.toResponseBody("image/png".toMediaType()))
                    .build()
            }.build()
            setField(loader, "http", client)

            val view = ImageView(activity)
            activity.setContentView(
                FrameLayout(activity).apply { addView(view, FrameLayout.LayoutParams(100, 100)) }
            )
            layout(activity.window.decorView, 960, 540)

            val url = "https://example.invalid/oom-retry.png"
            loader.load(view, url, ArtworkLoader.PRIORITY_FOCUSED)
            assertTrue(firstDone.await(3, TimeUnit.SECONDS))
            waitUntil {
                @Suppress("UNCHECKED_CAST")
                val bindings = getField(loader, "bindings") as Map<ImageView, Any>
                val binding = bindings[view]
                binding != null && (getField(binding, "oomRetries") as Int) >= 1
            }

            @Suppress("UNCHECKED_CAST")
            val bindings = getField(loader, "bindings") as Map<ImageView, Any>
            val binding = requireNotNull(bindings[view])
            assertNull("Transient OOM must not permanently mark binding.failed", getField(binding, "failed"))

            // Allow retry (via refillVisible / Choreographer frame or direct request) to succeed.
            allowSecond.countDown()
            val deadline = System.currentTimeMillis() + 5_000L
            while (view.drawable == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
                ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
            }
            assertNotNull("Expected image to load on retry after transient OOM", view.drawable)
            assertTrue(attempts.get() >= 2)
        } finally {
            allowSecond.countDown()
            loader.close()
            controller.pause().stop().destroy()
        }
    }
}
