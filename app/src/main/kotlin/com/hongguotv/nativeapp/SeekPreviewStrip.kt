// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import com.hongguotv.core.VideoThumbs
import java.util.concurrent.Executors
import okhttp3.OkHttpClient
import okhttp3.Request

internal data class SeekThumbSlot(
    val sheetUrl: String,
    val col: Int,
    val row: Int,
    val cols: Int,
    val rows: Int,
)

internal object SeekPreviewMath {
    fun locate(thumbs: VideoThumbs, positionMs: Long): SeekThumbSlot? {
        if (thumbs.urls.isEmpty() || thumbs.count <= 0 || thumbs.cols <= 0 || thumbs.rows <= 0 ||
            !thumbs.interval.isFinite() || thumbs.interval <= 0.0 || thumbs.cellWidth <= 0 || thumbs.cellHeight <= 0) {
            return null
        }
        val index = (positionMs.coerceAtLeast(0L) / 1000.0 / thumbs.interval).toInt().coerceIn(0, thumbs.count - 1)
        val cells = thumbs.cols.toLong() * thumbs.rows
        if (cells !in 1L..65536L || thumbs.cols > 256 || thumbs.rows > 256 ||
            thumbs.cols.toLong() * thumbs.cellWidth > 32768 || thumbs.rows.toLong() * thumbs.cellHeight > 32768 ||
            thumbs.count > cells * thumbs.urls.size) return null
        val perSheet = cells.toInt()
        val sheetIndex = index / perSheet
        val inSheet = index % perSheet
        val col = inSheet % thumbs.cols
        val row = inSheet / thumbs.cols
        return SeekThumbSlot(thumbs.urls[sheetIndex], col, row, thumbs.cols, thumbs.rows)
    }
}

/** 雪碧图仅在工作线程解码，缓存和裁剪共用一把锁，避免清理时回收正在裁剪的图。 */
internal class SeekPreviewStrip(private val http: OkHttpClient, private val policy: PlaybackSafetyPolicy) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "hongguotv-seek-thumbs").apply { isDaemon = true }
    }
    private val cache = LinkedHashMap<String, Bitmap>(4, 0.75f, true)
    private var activeCall: okhttp3.Call? = null
    private var activeUrl: String? = null
    private val lock = Any()
    @Volatile private var requestGeneration = 0L
    @Volatile private var destroyed = false

    fun loadFrame(thumbs: VideoThumbs?, positionMs: Long, onFrame: (Bitmap?) -> Unit) {
        if (destroyed || thumbs == null) {
            cancelPending()
            onFrame(null)
            return
        }
        val slot = SeekPreviewMath.locate(thumbs, positionMs) ?: run {
            cancelPending()
            onFrame(null)
            return
        }
        val callToCancel: okhttp3.Call?
        val ticket = synchronized(lock) {
            val nextTicket = ++requestGeneration
            // 同一张雪碧图上的连续拖动复用在途请求，避免每次按方向键都中断重下整张图。
            if (activeUrl != null && activeUrl != slot.sheetUrl) {
                callToCancel = activeCall
                activeCall = null
                activeUrl = null
            } else {
                callToCancel = null
            }
            nextTicket
        }
        callToCancel?.cancel()
        worker.execute {
            if (destroyed || ticket != requestGeneration) return@execute
            val hit = synchronized(lock) { cache[slot.sheetUrl]?.let { crop(it, slot) } }
            val frame = if (hit != null) hit else {
                val sheet = fetchSheet(slot.sheetUrl)
                synchronized(lock) {
                    if (sheet == null) null
                    else if (destroyed ||
                        sheet.allocationByteCount.toLong() !in 1..policy.previewBytes ||
                        sheet.width.toLong() * sheet.height > policy.previewPixels) {
                        sheet.recycle()
                        null
                    } else {
                        cache.put(slot.sheetUrl, sheet)?.recycle()
                        while (cache.size > policy.previewSheets ||
                            cache.values.sumOf { it.allocationByteCount.toLong() } > policy.previewBytes) {
                            cache.remove(cache.keys.first())?.recycle()
                        }
                        if (ticket == requestGeneration) crop(sheet, slot) else null
                    }
                }
            }
            main.post {
                if (!destroyed && ticket == requestGeneration) onFrame(frame)
                else frame?.recycle()
            }
        }
    }

    private fun fetchSheet(url: String): Bitmap? = runCatching {
        val call = http.newCall(Request.Builder().url(url).build())
        synchronized(lock) {
            if (destroyed) return@runCatching null
            activeCall = call
            activeUrl = url
        }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body ?: return@use null
                val limit = (if (policy.limitedPreloading) 2 else 4) * 1024 * 1024L
                if (body.contentLength() > limit) return@use null
                val bytes = readBounded(body.byteStream(), limit.toInt()) ?: return@use null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                val width = bounds.outWidth
                val height = bounds.outHeight
                if (width !in 1..32768 || height !in 1..32768) return@use null
                var sample = 1
                while (((width + sample - 1L) / sample) * ((height + sample - 1L) / sample) > policy.previewPixels) {
                    sample *= 2
                }
                val stillRelevant = synchronized(lock) { !destroyed && activeCall === call && activeUrl == url }
                if (!stillRelevant) return@use null
                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.RGB_565
                    inSampleSize = sample
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            }
        } finally {
            synchronized(lock) {
                if (activeCall === call) {
                    activeCall = null
                    activeUrl = null
                }
            }
        }
    }.getOrNull()

    private fun readBounded(input: java.io.InputStream, maxBytes: Int): ByteArray? = input.use { stream ->
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            if (out.size() + n > maxBytes) return@use null
            out.write(buf, 0, n)
        }
        out.toByteArray()
    }

    private fun crop(sheet: Bitmap, slot: SeekThumbSlot): Bitmap? = runCatching {
        if (sheet.isRecycled || slot.cols > sheet.width || slot.rows > sheet.height) return@runCatching null
        val w = sheet.width / slot.cols
        val h = sheet.height / slot.rows
        // 单格整图时 createBitmap 可能返回原图，不能让 ImageView 引用将被回收的缓存。
        if (w == sheet.width && h == sheet.height) sheet.copy(Bitmap.Config.RGB_565, false)
        else Bitmap.createBitmap(sheet, slot.col * w, slot.row * h, w, h)
    }.getOrNull()

    fun cancelPending() {
        val call = synchronized(lock) {
            requestGeneration++
            activeUrl = null
            activeCall.also { activeCall = null }
        }
        call?.cancel()
    }

    fun clear() {
        cancelPending()
        synchronized(lock) {
            cache.values.forEach { if (!it.isRecycled) it.recycle() }
            cache.clear()
        }
    }

    fun destroy() {
        destroyed = true
        clear()
        worker.shutdownNow()
    }
}
