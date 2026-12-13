// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.content.SharedPreferences
import android.media.MediaCodecList
import android.media.MediaFormat
import com.hongguotv.core.Rendition
import com.hongguotv.core.VideoTracks

/**
 * Device decoder capability probe. TV boxes commonly cap AVC decoders near 1920x1088 with
 * width/height checked independently, so portrait sizes like 1080x1920 are rejected while landscape
 * 1920x1080 plays fine. Runtime failures only override the probe for their episode and decoder mode.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object CodecCapabilities {
    private val lessons = DecoderLessons()
    private var prefs: SharedPreferences? = null
    private val verdicts = HashMap<String, Boolean>()
    @Volatile private var logged = false

    fun init(context: Context) {
        if (prefs != null) return
        // v1 banned a codec/size globally after any failure. Those verdicts cannot be migrated.
        val store = context.getSharedPreferences("native-decoder-lessons-v2", Context.MODE_PRIVATE)
        prefs = store
        // Earlier automatic mode could reject Main@L6.2 without ever trying compatible hardware.
        // Re-evaluate those old HEVC verdicts once; retain manual hardware/software failures.
        val retryAutomaticHevc = store.getInt("automatic_hevc_policy", 0) < 1
        // StringSet 不保证遍历顺序，首次读取旧版记录后按插入顺序持久化。
        val ordered = store.getString("ordered_failures", null)
        lessons.restore(ordered?.lineSequence()?.toCollection(linkedSetOf())
            ?: store.getStringSet("failures", emptySet()).orEmpty(), retryAutomaticHevc)
        if (retryAutomaticHevc || ordered == null) persistLessons()
    }

    private fun persistLessons() {
        prefs?.edit()?.putInt("automatic_hevc_policy", 1)?.remove("failures")
            ?.putString("ordered_failures", lessons.keys().joinToString("\n"))?.apply()
    }

    fun mime(codec: String): String? =
        when (codec.lowercase()) {
            "h264",
            "avc",
            "avc1",
            "avc3" -> MediaFormat.MIMETYPE_VIDEO_AVC
            "bytevc1",
            "hvc1",
            "hev1",
            "h265",
            "hevc" -> MediaFormat.MIMETYPE_VIDEO_HEVC
            else -> null
        }

    fun supports(codec: String, width: Int?, height: Int?, scope: String? = null): Boolean {
        if (lessons.fails(codec, width, height, scope)) return false
        val type = mime(codec) ?: return false
        if (width == null || height == null || width <= 0 || height <= 0) return true
        val key = "$type $width $height"
        synchronized(verdicts) {
            verdicts[key]?.let {
                return it
            }
        }
        // 主线程只消费缓存。候选元数据可待后台验轨，不能在这里枚举厂商解码器。
        if (android.os.Looper.myLooper() === android.os.Looper.getMainLooper()) return true
        val verdict =
            runCatching {
                    // Match the renderer's aligned/portrait-size check (including Media3's
                    // device workarounds), rather than rejecting portrait video prematurely.
                    androidx.media3.exoplayer.mediacodec.MediaCodecSelector.DEFAULT
                        .getDecoderInfos(type, false, false).any { info ->
                            info.isVideoSizeAndRateSupportedV21(width, height, -1.0)
                        }
                }
                .getOrDefault(true) // A broken ROM probe must not block playback.
        synchronized(verdicts) { verdicts[key] = verdict }
        return verdict
    }

    fun supports(rendition: Rendition, scope: String? = null) =
        supports(rendition.codec, rendition.width, rendition.height, scope)

    fun supports(track: VideoTracks.Track, scope: String? = null) = supports(track.fourcc, track.width, track.height, scope)

    internal fun failed(track: VideoTracks.Track, scope: String) =
        lessons.fails(track.fourcc, track.width, track.height, scope)

    /** 仅当新增了失败记录时返回 true，探测误报与否只用于日志。 */
    fun learnFailure(codec: String, width: Int?, height: Int?, scope: String?): Boolean {
        val overReported = synchronized(verdicts) { verdicts["${mime(codec)} $width $height"] }
        val key = lessons.remember(codec, width, height, scope) ?: return false
        persistLessons()
        android.util.Log.w(
            "HongguoTV",
            "Learned decoder failure $key (static probe claimed support: $overReported)",
        )
        return true
    }

    fun resetLearned() {
        lessons.reset()
        persistLessons()
    }

    fun learnedCount() = lessons.size()

    internal fun clearVerdictsForTest() {
        synchronized(verdicts) { verdicts.clear() }
    }

    fun logDeviceCapabilities() {
        if (logged) return
        logged = true
        Thread(
            {
                val lines =
                    runCatching {
                            MediaCodecList(MediaCodecList.REGULAR_CODECS)
                                .codecInfos
                                .filter { !it.isEncoder }
                                .flatMap { info ->
                                    listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)
                                        .filter { type ->
                                            runCatching { info.getCapabilitiesForType(type) }.isSuccess
                                        }
                                        .map { type ->
                                            val video = info.getCapabilitiesForType(type).videoCapabilities
                                            "${info.name} $type up to ${video?.supportedWidths?.upper}x${video?.supportedHeights?.upper}"
                                        }
                                }
                        }
                        .getOrNull() ?: return@Thread
                android.util.Log.i("HongguoTV", "Decoder capabilities: ${lines.joinToString("; ")}")
            },
            "hongguotv-codec-probe",
        ).apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    /** 仅查询已记住的运行时失败与内存缓存结论，避免在主线程触发 MediaCodecList Binder IPC。 */
    fun supportsCachedOrAssume(rendition: Rendition, scope: String? = null): Boolean {
        if (lessons.fails(rendition.codec, rendition.width, rendition.height, scope)) return false
        val type = mime(rendition.codec) ?: return false
        val width = rendition.width ?: return true
        val height = rendition.height ?: return true
        if (width <= 0 || height <= 0) return true
        val key = "$type $width $height"
        return synchronized(verdicts) { verdicts[key] } ?: true
    }
}
