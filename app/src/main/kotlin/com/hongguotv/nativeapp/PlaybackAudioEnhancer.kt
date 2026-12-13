// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.media.audiofx.LoudnessEnhancer

/**
 * 轻量系统级音量均衡 / 夜间人声增强器（基于 Android 原生 LoudnessEnhancer）。
 * 几乎零 CPU 占用；对不支持音频特效的电视 ROM 静默回退，绝不阻塞或中断正常播放。
 */
internal class PlaybackAudioEnhancer {
    private companion object {
        const val UNSET_SESSION_ID = 0
    }

    private var enhancer: LoudnessEnhancer? = null
    private var boundSessionId = UNSET_SESSION_ID

    fun apply(audioSessionId: Int, level: AudioEnhancerLevel) {
        if (level == AudioEnhancerLevel.OFF) {
            release()
            return
        }
        if (audioSessionId <= 0) return
        if (enhancer == null || boundSessionId != audioSessionId) {
            release()
            enhancer = runCatching { LoudnessEnhancer(audioSessionId) }.getOrNull()
            boundSessionId = if (enhancer != null) audioSessionId else UNSET_SESSION_ID
        }
        runCatching {
            enhancer?.setTargetGain(level.gainMb)
            enhancer?.enabled = true
        }
    }

    fun release() {
        runCatching { enhancer?.enabled = false }
        runCatching { enhancer?.release() }
        enhancer = null
        boundSessionId = UNSET_SESSION_ID
    }
}
