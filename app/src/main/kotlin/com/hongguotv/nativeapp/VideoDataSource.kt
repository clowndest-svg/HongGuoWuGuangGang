// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// 视频数据源适配：连接播放器读取请求与底层视频数据处理。

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp4.Mp4Extractor
import com.hongguotv.core.PlaybackDiagnosticException
import com.hongguotv.core.RemoteVideo
import java.io.IOException

/** 全路径开启 MP4 GOP 帧间依赖标记，便于 1080P 与高倍速超载时仅跳过非参考 B 帧而不破坏参考链。 */
@androidx.media3.common.util.UnstableApi
internal fun playbackSourceFactory(
    dataSource: DataSource.Factory,
    @Suppress("UNUSED_PARAMETER") softwareOnly: Boolean = false,
): ProgressiveMediaSource.Factory {
    val extractors = DefaultExtractorsFactory().setMp4ExtractorFlags(
        Mp4Extractor.FLAG_READ_WITHIN_GOP_SAMPLE_DEPENDENCIES or
            Mp4Extractor.FLAG_READ_WITHIN_GOP_SAMPLE_DEPENDENCIES_H265
    )
    return ProgressiveMediaSource.Factory(dataSource, extractors)
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class VideoDataSource(
    private val video: RemoteVideo,
    private val rangeChunkBytes: Int = DEFAULT_RANGE_CHUNK_BYTES,
) : BaseDataSource(true) {
    companion object {
        internal const val DEFAULT_RANGE_CHUNK_BYTES = 2 * 1024 * 1024
    }
    private var position = 0L
    private var remaining = 0L
    private var reader: java.io.InputStream? = null
    private var rangeRemaining = 0
    private var opened = false
    private var uri: Uri? = null

    override fun open(spec: DataSpec): Long {
        reader?.close()
        reader = null
        rangeRemaining = 0
        transferInitializing(spec)
        uri = spec.uri
        position = spec.position
        if (position > video.total) throw java.io.IOException("读取位置超出视频长度")
        remaining =
            if (spec.length == C.LENGTH_UNSET.toLong()) video.total - position
            else minOf(spec.length, video.total - position)
        opened = true
        transferStarted(spec)
        return remaining
    }

    override fun read(target: ByteArray, targetOffset: Int, length: Int): Int = try {
        readSegment(target, targetOffset, length)
    } catch (error: IOException) {
        error.addSuppressed(PlaybackDiagnosticException("stage=media-range"))
        throw error
    }

    private fun readSegment(target: ByteArray, targetOffset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val cached = if (reader == null) video.cachedBytes(position) else 0
        val count =
            if (cached > 0) {
                val bytes =
                    video.read(
                        position,
                        minOf(length.toLong(), cached.toLong(), remaining, 32 * 1024L).toInt(),
                    )
                bytes.copyInto(target, targetOffset)
                bytes.size
            } else {
                if (reader == null) {
                    rangeRemaining = minOf(rangeChunkBytes.toLong(), remaining).toInt()
                    reader = video.openRead(position, rangeRemaining)
                }
                val n =
                    reader!!.read(
                        target,
                        targetOffset,
                        minOf(length.toLong(), remaining, rangeRemaining.toLong()).toInt(),
                    )
                if (n <= 0) throw java.io.EOFException("视频分段意外结束")
                rangeRemaining -= n
                if (rangeRemaining == 0) {
                    reader?.close()
                    reader = null
                }
                n
            }
        position += count
        remaining -= count
        bytesTransferred(count)
        return count
    }

    override fun getUri() = uri

    override fun close() {
        try {
            reader?.close()
        } finally {
            reader = null
            uri = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}
