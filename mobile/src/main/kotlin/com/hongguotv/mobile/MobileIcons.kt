// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * 手机与平板端轻量矢量图标绘制器：通过 Canvas/Path 生成锐利矢量图标，避免依赖字体缺字或杂乱系统符号。
 */
internal object MobileIcons {
    enum class Kind {
        HOME,
        BILI_TV,
        THEME,
        FEED,
        THEATER,
        LIBRARY,
        PROFILE,
        PLAY,
        PAUSE,
        NEXT,
        BACK,
        SEARCH,
        HEART_OUTLINE,
        HEART_FILLED,
        EPISODES,
        COMMENT,
        SETTINGS,
        LOCK,
        UNLOCK,
        CAST,
        PIP,
        ROTATE,
        REFRESH,
        CLOSE,
        BELL,
        SPEED,
        QUALITY,
    }

    fun drawable(context: Context, kind: Kind, sizeDp: Int, color: Int): Drawable {
        val px = MobileStyle.dp(context, sizeDp).coerceAtLeast(12)
        return VectorIconDrawable(kind, px, color)
    }

    private class VectorIconDrawable(
        private val kind: Kind,
        private val sizePx: Int,
        private var tintColor: Int,
    ) : Drawable() {
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = tintColor
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = tintColor
        }

        override fun getIntrinsicWidth(): Int = sizePx
        override fun getIntrinsicHeight(): Int = sizePx

        override fun setAlpha(alpha: Int) {
            strokePaint.alpha = alpha
            fillPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            strokePaint.colorFilter = colorFilter
            fillPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        private val path = Path()
        private val scratch = RectF()
        private fun rectFor(left: Float, top: Float, right: Float, bottom: Float): RectF {
            scratch.set(left, top, right, bottom)
            return scratch
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val side = minOf(b.width(), b.height()).toFloat().takeIf { it > 0f } ?: sizePx.toFloat()
            val cx = b.centerX().toFloat()
            val cy = b.centerY().toFloat()
            val s = side / 24f
            strokePaint.strokeWidth = (1.85f * s).coerceAtLeast(1.5f)

            canvas.save()
            canvas.translate(cx - 12f * s, cy - 12f * s)
            when (kind) {
                Kind.HOME -> {
                    val roof = path.apply {
                        rewind()
                        moveTo(3.8f * s, 11.2f * s)
                        lineTo(12f * s, 4.2f * s)
                        lineTo(20.2f * s, 11.2f * s)
                    }
                    canvas.drawPath(roof, strokePaint)
                    val walls = path.apply {
                        rewind()
                        moveTo(6.2f * s, 10.2f * s)
                        lineTo(6.2f * s, 19.5f * s)
                        lineTo(17.8f * s, 19.5f * s)
                        lineTo(17.8f * s, 10.2f * s)
                    }
                    canvas.drawPath(walls, strokePaint)
                    canvas.drawLine(10.2f * s, 19.5f * s, 10.2f * s, 14.2f * s, strokePaint)
                    canvas.drawLine(13.8f * s, 19.5f * s, 13.8f * s, 14.2f * s, strokePaint)
                    canvas.drawLine(10.2f * s, 14.2f * s, 13.8f * s, 14.2f * s, strokePaint)
                }
                Kind.BILI_TV -> {
                    canvas.drawLine(7.5f * s, 4f * s, 10.5f * s, 7.2f * s, strokePaint)
                    canvas.drawLine(16.5f * s, 4f * s, 13.5f * s, 7.2f * s, strokePaint)
                    canvas.drawRoundRect(rectFor(3.5f * s, 7.2f * s, 20.5f * s, 19.8f * s), 3.4f * s, 3.4f * s, strokePaint)
                    canvas.drawLine(8.2f * s, 12.2f * s, 10.2f * s, 14.2f * s, strokePaint)
                    canvas.drawLine(15.8f * s, 12.2f * s, 13.8f * s, 14.2f * s, strokePaint)
                }
                Kind.THEME -> {
                    canvas.drawCircle(12f * s, 12f * s, 4.5f * s, strokePaint)
                    canvas.drawLine(12f * s, 3.8f * s, 12f * s, 5.6f * s, strokePaint)
                    canvas.drawLine(12f * s, 18.4f * s, 12f * s, 20.2f * s, strokePaint)
                    canvas.drawLine(3.8f * s, 12f * s, 5.6f * s, 12f * s, strokePaint)
                    canvas.drawLine(18.4f * s, 12f * s, 20.2f * s, 12f * s, strokePaint)
                    canvas.drawLine(6.2f * s, 6.2f * s, 7.5f * s, 7.5f * s, strokePaint)
                    canvas.drawLine(16.5f * s, 16.5f * s, 17.8f * s, 17.8f * s, strokePaint)
                    canvas.drawLine(17.8f * s, 6.2f * s, 16.5f * s, 7.5f * s, strokePaint)
                    canvas.drawLine(7.5f * s, 16.5f * s, 6.2f * s, 17.8f * s, strokePaint)
                }
                Kind.FEED -> {
                    canvas.drawCircle(12f * s, 12f * s, 9f * s, strokePaint)
                    val p = path.apply {
                        rewind()
                        moveTo(10f * s, 8.5f * s)
                        lineTo(16.2f * s, 12f * s)
                        lineTo(10f * s, 15.5f * s)
                        close()
                    }
                    canvas.drawPath(p, fillPaint)
                }
                Kind.THEATER -> {
                    val box = 7f * s
                    canvas.drawRoundRect(rectFor(4f * s, 4f * s, 4f * s + box, 4f * s + box), 2f * s, 2f * s, strokePaint)
                    canvas.drawRoundRect(rectFor(13f * s, 4f * s, 13f * s + box, 4f * s + box), 2f * s, 2f * s, strokePaint)
                    canvas.drawRoundRect(rectFor(4f * s, 13f * s, 4f * s + box, 13f * s + box), 2f * s, 2f * s, strokePaint)
                    canvas.drawRoundRect(rectFor(13f * s, 13f * s, 13f * s + box, 13f * s + box), 2f * s, 2f * s, strokePaint)
                }
                Kind.LIBRARY -> drawHeart(canvas, s, strokePaint)
                Kind.HEART_OUTLINE -> drawHeart(canvas, s, strokePaint)
                Kind.HEART_FILLED -> drawHeart(canvas, s, fillPaint)
                Kind.PROFILE -> {
                    canvas.drawCircle(12f * s, 8f * s, 3.6f * s, strokePaint)
                    val arc = path.apply {
                        rewind()
                        moveTo(5.2f * s, 19.5f * s)
                        quadTo(12f * s, 13.5f * s, 18.8f * s, 19.5f * s)
                    }
                    canvas.drawPath(arc, strokePaint)
                }
                Kind.PLAY -> {
                    val p = path.apply {
                        rewind()
                        moveTo(7.5f * s, 5.5f * s)
                        lineTo(18.5f * s, 12f * s)
                        lineTo(7.5f * s, 18.5f * s)
                        close()
                    }
                    canvas.drawPath(p, fillPaint)
                }
                Kind.PAUSE -> {
                    canvas.drawRoundRect(rectFor(7f * s, 6f * s, 10.2f * s, 18f * s), 1.2f * s, 1.2f * s, fillPaint)
                    canvas.drawRoundRect(rectFor(13.8f * s, 6f * s, 17f * s, 18f * s), 1.2f * s, 1.2f * s, fillPaint)
                }
                Kind.NEXT -> {
                    val p = path.apply {
                        rewind()
                        moveTo(5.5f * s, 6.5f * s)
                        lineTo(14.5f * s, 12f * s)
                        lineTo(5.5f * s, 17.5f * s)
                        close()
                    }
                    canvas.drawPath(p, fillPaint)
                    canvas.drawRoundRect(rectFor(16.5f * s, 6.5f * s, 18.8f * s, 17.5f * s), 1f * s, 1f * s, fillPaint)
                }
                Kind.BACK -> {
                    val p = path.apply {
                        rewind()
                        moveTo(15f * s, 5.5f * s)
                        lineTo(8.5f * s, 12f * s)
                        lineTo(15f * s, 18.5f * s)
                    }
                    canvas.drawPath(p, strokePaint)
                }
                Kind.SEARCH -> {
                    canvas.drawCircle(10.5f * s, 10.5f * s, 6.2f * s, strokePaint)
                    canvas.drawLine(15.2f * s, 15.2f * s, 19.6f * s, 19.6f * s, strokePaint)
                }
                Kind.EPISODES -> {
                    canvas.drawLine(5f * s, 7f * s, 19f * s, 7f * s, strokePaint)
                    canvas.drawLine(5f * s, 12f * s, 19f * s, 12f * s, strokePaint)
                    canvas.drawLine(5f * s, 17f * s, 14f * s, 17f * s, strokePaint)
                }
                Kind.COMMENT -> {
                    val rect = rectFor(4f * s, 5f * s, 20f * s, 16.5f * s)
                    canvas.drawRoundRect(rect, 4f * s, 4f * s, strokePaint)
                    val tail = path.apply {
                        rewind()
                        moveTo(8f * s, 16.5f * s)
                        lineTo(7f * s, 20f * s)
                        lineTo(12f * s, 16.5f * s)
                    }
                    canvas.drawPath(tail, strokePaint)
                }
                Kind.SETTINGS, Kind.QUALITY -> {
                    canvas.drawCircle(12f * s, 12f * s, 3.2f * s, strokePaint)
                    canvas.drawCircle(12f * s, 12f * s, 7.6f * s, strokePaint)
                }
                Kind.LOCK -> {
                    canvas.drawRoundRect(rectFor(6f * s, 10.5f * s, 18f * s, 19.5f * s), 2.5f * s, 2.5f * s, strokePaint)
                    val shackle = path.apply {
                        rewind()
                        addArc(rectFor(8.2f * s, 4.5f * s, 15.8f * s, 12.5f * s), 180f, 180f)
                    }
                    canvas.drawPath(shackle, strokePaint)
                }
                Kind.UNLOCK -> {
                    canvas.drawRoundRect(rectFor(6f * s, 10.5f * s, 18f * s, 19.5f * s), 2.5f * s, 2.5f * s, strokePaint)
                    val shackle = path.apply {
                        rewind()
                        addArc(rectFor(8.2f * s, 4.2f * s, 15.8f * s, 12.2f * s), 180f, 150f)
                    }
                    canvas.drawPath(shackle, strokePaint)
                }
                Kind.CAST -> {
                    canvas.drawRoundRect(rectFor(4f * s, 5.5f * s, 20f * s, 17.5f * s), 2.5f * s, 2.5f * s, strokePaint)
                    canvas.drawLine(8.5f * s, 20f * s, 15.5f * s, 20f * s, strokePaint)
                }
                Kind.PIP -> {
                    canvas.drawRoundRect(rectFor(3.8f * s, 5.2f * s, 20.2f * s, 18.8f * s), 2.5f * s, 2.5f * s, strokePaint)
                    canvas.drawRoundRect(rectFor(11.5f * s, 11.2f * s, 18f * s, 16.2f * s), 1.2f * s, 1.2f * s, fillPaint)
                }
                Kind.ROTATE -> {
                    canvas.drawRoundRect(rectFor(4.5f * s, 6.5f * s, 16f * s, 18f * s), 2f * s, 2f * s, strokePaint)
                    val arrow = path.apply {
                        rewind()
                        addArc(rectFor(12f * s, 5f * s, 19.5f * s, 12.5f * s), 270f, 130f)
                    }
                    canvas.drawPath(arrow, strokePaint)
                }
                Kind.REFRESH -> {
                    val arc = path.apply {
                        rewind()
                        addArc(rectFor(5.5f * s, 5.5f * s, 18.5f * s, 18.5f * s), -40f, 290f)
                    }
                    canvas.drawPath(arc, strokePaint)
                    canvas.drawLine(17f * s, 5.5f * s, 18.8f * s, 9.5f * s, strokePaint)
                }
                Kind.CLOSE -> {
                    canvas.drawLine(7f * s, 7f * s, 17f * s, 17f * s, strokePaint)
                    canvas.drawLine(17f * s, 7f * s, 7f * s, 17f * s, strokePaint)
                }
                Kind.BELL -> {
                    val p = path.apply {
                        rewind()
                        moveTo(7f * s, 15.5f * s)
                        lineTo(7f * s, 11f * s)
                        quadTo(7f * s, 5.5f * s, 12f * s, 5.5f * s)
                        quadTo(17f * s, 5.5f * s, 17f * s, 11f * s)
                        lineTo(17f * s, 15.5f * s)
                        close()
                    }
                    canvas.drawPath(p, strokePaint)
                    canvas.drawLine(5.5f * s, 16f * s, 18.5f * s, 16f * s, strokePaint)
                    canvas.drawCircle(12f * s, 19f * s, 1.4f * s, fillPaint)
                }
                Kind.SPEED -> {
                    val p = path.apply {
                        rewind()
                        moveTo(5.5f * s, 7f * s)
                        lineTo(12.2f * s, 12f * s)
                        lineTo(5.5f * s, 17f * s)
                        close()
                        moveTo(12.5f * s, 7f * s)
                        lineTo(19.2f * s, 12f * s)
                        lineTo(12.5f * s, 17f * s)
                        close()
                    }
                    canvas.drawPath(p, fillPaint)
                }
            }
            canvas.restore()
        }

        private fun drawHeart(canvas: Canvas, s: Float, paint: Paint) {
            val p = path.apply {
                rewind()
                moveTo(12f * s, 19.6f * s)
                cubicTo(5.2f * s, 14.8f * s, 3.8f * s, 10.6f * s, 5.2f * s, 7.6f * s)
                cubicTo(6.3f * s, 5.3f * s, 9.6f * s, 5.2f * s, 12f * s, 7.8f * s)
                cubicTo(14.4f * s, 5.2f * s, 17.7f * s, 5.3f * s, 18.8f * s, 7.6f * s)
                cubicTo(20.2f * s, 10.6f * s, 18.8f * s, 14.8f * s, 12f * s, 19.6f * s)
                close()
            }
            canvas.drawPath(p, paint)
        }
    }
}
