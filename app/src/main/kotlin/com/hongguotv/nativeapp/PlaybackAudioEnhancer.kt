// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.media.audiofx.AudioEffect
import android.media.audiofx.LoudnessEnhancer

internal interface AudioEnhancerBackend {
    fun setTargetGain(gainMb: Int)
    fun setEnabled(enabled: Boolean): Int
    fun release()
}

private class AndroidLoudnessBackend(private val effect: LoudnessEnhancer) : AudioEnhancerBackend {
    override fun setTargetGain(gainMb: Int) = effect.setTargetGain(gainMb)
    override fun setEnabled(enabled: Boolean): Int = effect.setEnabled(enabled)
    override fun release() = effect.release()
}

/**
 * 轻量系统级音量均衡 / 夜间人声增强器（基于 Android 原生 LoudnessEnhancer）。
 * 几乎零 CPU 占用；对不支持音频特效的电视 ROM 静默回退并及时释放 HAL 会话，绝不泄漏或中断正常播放。
 */
internal class PlaybackAudioEnhancer(
    private val factory: (Int) -> AudioEnhancerBackend? = { sessionId ->
        runCatching { AndroidLoudnessBackend(LoudnessEnhancer(sessionId)) }.getOrNull()
    },
) {
    private companion object {
        const val UNSET_SESSION_ID = 0
    }

    private var enhancer: AudioEnhancerBackend? = null
    private var boundSessionId = UNSET_SESSION_ID

    fun apply(audioSessionId: Int, level: AudioEnhancerLevel) {
        if (level == AudioEnhancerLevel.OFF || audioSessionId <= 0) {
            release()
            return
        }
        if (enhancer == null || boundSessionId != audioSessionId) {
            release()
            enhancer = runCatching { factory(audioSessionId) }.getOrNull()
            boundSessionId = if (enhancer != null) audioSessionId else UNSET_SESSION_ID
        }
        val active = enhancer ?: return
        val enabledOk =
            runCatching {
                active.setTargetGain(level.gainMb)
                active.setEnabled(true) == AudioEffect.SUCCESS
            }.getOrDefault(false)
        if (!enabledOk) {
            release()
        }
    }

    fun release() {
        val active = enhancer
        enhancer = null
        boundSessionId = UNSET_SESSION_ID
        if (active != null) {
            runCatching { active.setEnabled(false) }
            runCatching { active.release() }
        }
    }
}
