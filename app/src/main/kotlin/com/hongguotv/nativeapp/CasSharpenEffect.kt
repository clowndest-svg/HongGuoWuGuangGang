// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.opengl.GLES20
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram

/**
 * 轻量级对比度自适应锐化（CAS）视频着色器：专门抑制低码率短剧的人物边缘与字幕发虚；
 * 对大面积肤色/平坦背景自动衰减增益，避免产生噪点或白边。
 * 低内存/32位设备应在调用侧保持 OFF（不挂载 VideoEffects）。
 */
@UnstableApi
internal class CasSharpenEffect(private val sharpness: Float) : GlEffect {
    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = sharpness <= 0.01f

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        CasSharpenShaderProgram(useHdr, sharpness.coerceIn(0f, 1f))
}

@UnstableApi
private class CasSharpenShaderProgram(
    useHdr: Boolean,
    private val sharpness: Float,
) : BaseGlShaderProgram(useHdr, 1) {
    private val program: GlProgram
    private var texelWidth = 1f / 1080f
    private var texelHeight = 1f / 1920f

    init {
        var created: GlProgram? = null
        try {
            created = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER).also {
                it.setBufferAttribute(
                    "aFramePosition",
                    GlUtil.getNormalizedCoordinateBounds(),
                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                )
                it.setBufferAttribute(
                    "aTexSamplingCoord",
                    GlUtil.getTextureCoordinateBounds(),
                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                )
            }
            program = created
        } catch (error: Exception) {
            runCatching { created?.delete() }
            throw VideoFrameProcessingException(error)
        }
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        val w = inputWidth.coerceAtLeast(1)
        val h = inputHeight.coerceAtLeast(1)
        texelWidth = 1f / w
        texelHeight = 1f / h
        return Size(w, h)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            program.setFloatsUniform("uTexelSize", floatArrayOf(texelWidth, texelHeight))
            program.setFloatUniform("uSharpness", sharpness)
            program.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        } catch (error: Exception) {
            throw VideoFrameProcessingException(error)
        }
    }

    override fun release() {
        super.release()
        try {
            program.delete()
        } catch (error: Exception) {
            throw VideoFrameProcessingException(error)
        }
    }

    private companion object {
        private const val VERTEX_SHADER = """
            attribute vec4 aFramePosition;
            attribute vec4 aTexSamplingCoord;
            varying vec2 vTexSamplingCoord;
            void main() {
                gl_Position = aFramePosition;
                vTexSamplingCoord = aTexSamplingCoord.xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            precision mediump float;
            uniform sampler2D uTexSampler;
            uniform vec2 uTexelSize;
            uniform float uSharpness;
            varying vec2 vTexSamplingCoord;
            void main() {
                vec4 center = texture2D(uTexSampler, vTexSamplingCoord);
                vec3 n = texture2D(uTexSampler, vTexSamplingCoord + vec2(0.0, -uTexelSize.y)).rgb;
                vec3 s = texture2D(uTexSampler, vTexSamplingCoord + vec2(0.0, uTexelSize.y)).rgb;
                vec3 w = texture2D(uTexSampler, vTexSamplingCoord + vec2(-uTexelSize.x, 0.0)).rgb;
                vec3 e = texture2D(uTexSampler, vTexSamplingCoord + vec2(uTexelSize.x, 0.0)).rgb;
                vec3 mn = min(center.rgb, min(min(n, s), min(w, e)));
                vec3 mx = max(center.rgb, max(max(n, s), max(w, e)));
                vec3 amp = clamp(min(mn, 1.0 - mx) / max(mx, vec3(0.001)), 0.0, 1.0);
                float weight = -0.18 * uSharpness;
                vec3 localWeight = sqrt(amp) * weight;
                vec3 sharpened = (center.rgb + (n + s + w + e) * localWeight) / (1.0 + 4.0 * localWeight);
                gl_FragColor = vec4(clamp(sharpened, 0.0, 1.0), center.a);
            }
        """
    }
}
