// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import android.content.Context
import android.util.AttributeSet
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.hongguotv.core.VideoFrameMode

/**
 * 支持视频铺设类型切换的手机/平板播放器视图：
 * 覆写 Media3 内部 [onContentAspectRatioChanged]，确保在锁定 9:16 / 16:9 / 4:3 等显示比例时
 * 不会被后续分辨率回调自动还原，同时支持完整画面、等比铺满（裁边）与拉伸铺满整屏。
 */
@UnstableApi
internal class MobileFrameModePlayerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : PlayerView(context, attrs, defStyleAttr) {
    private var nativeAspectRatio: Float = 0f
    private var contentFrameRef: AspectRatioFrameLayout? = null
    private var activeFrameMode: VideoFrameMode = VideoFrameMode.FIT

    override fun onContentAspectRatioChanged(
        contentFrame: AspectRatioFrameLayout?,
        aspectRatio: Float,
    ) {
        if (contentFrame != null) contentFrameRef = contentFrame
        if (aspectRatio > 0f) nativeAspectRatio = aspectRatio
        super.onContentAspectRatioChanged(contentFrame, resolveEffectiveAspectRatio(aspectRatio))
    }

    internal fun resolveEffectiveAspectRatio(incomingNative: Float): Float {
        val locked = activeFrameMode.lockedAspectRatio
        if (locked != null && locked > 0f) {
            return locked
        }
        return if (incomingNative > 0f) incomingNative else nativeAspectRatio
    }

    fun applyFrameMode(mode: VideoFrameMode) {
        activeFrameMode = mode
        resizeMode = when (mode) {
            VideoFrameMode.ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            VideoFrameMode.FILL -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            VideoFrameMode.FIT,
            VideoFrameMode.PORTRAIT_9_16,
            VideoFrameMode.WIDE_16_9,
            VideoFrameMode.CLASSIC_4_3 -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        val frame = contentFrameRef
            ?: findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame)
                ?.also { contentFrameRef = it }
        if (frame != null) {
            val effective = resolveEffectiveAspectRatio(nativeAspectRatio)
            super.onContentAspectRatioChanged(frame, effective)
            frame.requestLayout()
        }
    }

    internal fun simulateVideoAspectRatioChangedForTest(aspectRatio: Float) {
        onContentAspectRatioChanged(null, aspectRatio)
    }

    internal fun currentAppliedAspectRatioForTest(): Float =
        resolveEffectiveAspectRatio(nativeAspectRatio)
}
