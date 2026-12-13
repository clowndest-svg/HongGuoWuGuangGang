// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.util.AttributeSet
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.hongguotv.core.VideoFrameMode

/**
 * 支持按剧覆盖画面比例与防拉伸兼容模式的 PlayerView：
 * 通过覆写 Media3 内部 [onContentAspectRatioChanged] 拦截每次分辨率回调与 Player 绑定，
 * 确保锁定的 9:16 / 16:9 / 4:3 等显示比例不会被 ExoPlayer 自动还原或产生闪烁。
 */
@UnstableApi
internal class FrameModePlayerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : PlayerView(context, attrs, defStyleAttr) {
    private var nativeAspectRatio: Float = 0f
    private var contentFrameRef: AspectRatioFrameLayout? = null
    private var activeFrameMode: VideoFrameMode = VideoFrameMode.FIT
    private var displayRotationDegrees: Int = 0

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
            return if (displayRotationDegrees % 180 != 0) 1f / locked else locked
        }
        return if (incomingNative > 0f) incomingNative else nativeAspectRatio
    }

    fun applyFrameMode(
        mode: VideoFrameMode,
        rotationDegrees: Int = displayRotationDegrees,
    ) {
        activeFrameMode = mode
        displayRotationDegrees = rotationDegrees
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

internal fun textureRequired(rotation: Int, compatibility: Boolean): Boolean =
    compatibility || com.hongguotv.core.VideoRotation.usesTexture(rotation)
