// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// TV 界面的公共颜色及背景样式（默认采用哔哩哔哩 TV 云视听小电视暗夜粉蓝配色）。

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import androidx.core.graphics.ColorUtils

/** Shared native colors and shapes; no live blur or focus animation. */
object TvStyle {
    private val DARK_INK = Color.parseColor("#0F1118")
    private val LIGHT_DARK_ACCENT = Color.parseColor("#FF8FB1")

    /** Picks white or near-black ink with the higher WCAG contrast ratio on [background]. */
    fun contrastInk(background: Int, lightInk: Int = Color.WHITE, darkInk: Int = DARK_INK): Int {
        val opaque = Color.rgb(Color.red(background), Color.green(background), Color.blue(background))
        val bgLum = ColorUtils.calculateLuminance(opaque)
        val lightLum = ColorUtils.calculateLuminance(lightInk)
        val darkLum = ColorUtils.calculateLuminance(darkInk)
        val lightContrast = (maxOf(bgLum, lightLum) + 0.05) / (minOf(bgLum, lightLum) + 0.05)
        val darkContrast = (maxOf(bgLum, darkLum) + 0.05) / (minOf(bgLum, darkLum) + 0.05)
        return if (lightContrast >= darkContrast) lightInk else darkInk
    }

    data class Palette(
        val id: String, val label: String, val background: Int, val surface: Int,
        val raised: Int, val accent: Int, val text: Int, val muted: Int, val outline: Int,
        val accentSecondary: Int = Color.parseColor("#00AEEC"),
        val onAccent: Int = contrastInk(accent),
    )
    private fun palette(id: String, label: String, vararg colors: String) =
        colors.map { Color.parseColor(it) }.let {
            val accentColor = it[3]
            Palette(
                id, label, it[0], it[1], it[2], accentColor, it[4], it[5], it[6],
                if (it.size > 7) it[7] else Color.parseColor("#00AEEC"),
                contrastInk(accentColor),
            )
        }
    val themes = listOf(
        palette("dark", "小电视夜色", "#0F1118", "#191D2A", "#282E42", "#FB7299", "#F6F7FA", "#9BA3B8", "#2F374E", "#00AEEC"),
        palette("crimson", "经典红果黑", "#0B0C10", "#141720", "#1E2434", "#FF4B3E", "#F5F7FA", "#9CA7BD", "#2B3346", "#FF8566"),
        palette("light", "纯净白", "#F3F5F8", "#FFFFFF", "#E4E8F0", "#B82353", "#18191C", "#525860", "#D1D5DB", "#0077A8"),
        palette("sand", "暖米色", "#F4EFE5", "#FFFBF2", "#E8DDC9", "#A3284A", "#332A20", "#5D5040", "#C7B89D", "#1E6B8A"),
        palette("forest", "森林绿", "#101E1A", "#192D26", "#2A4539", "#88D5A7", "#EFF8F1", "#AAC1B2", "#4B6858", "#5EC2B7"),
        palette("ocean", "深海蓝", "#0D1626", "#152338", "#203452", "#00AEEC", "#F0F6FF", "#9FB4CF", "#2E4566", "#FB7299"),
    )
    var current: Palette = themes.first()
        private set
    fun load(context: Context) {
        val id = context.getSharedPreferences("appearance", Context.MODE_PRIVATE).getString("theme", "dark")
        current = themes.firstOrNull { it.id == id } ?: themes.first()
    }
    fun select(context: Context, palette: Palette) {
        current = palette
        context.getSharedPreferences("appearance", Context.MODE_PRIVATE).edit().putString("theme", palette.id).apply()
    }
    val background get() = current.background
    val surface get() = current.surface
    val raised get() = current.raised
    val accent get() = current.accent
    val onAccent get() = current.onAccent
    val accentSecondary get() = current.accentSecondary
    val text get() = current.text
    val muted get() = current.muted
    val outline get() = current.outline
    val isLightSurface get() = ColorUtils.calculateLuminance(current.surface) > 0.5
    val onDarkAccent get() = if (ColorUtils.calculateLuminance(current.accent) < 0.25) LIGHT_DARK_ACCENT else current.accent
    const val POSTER_ASPECT = .7f

    fun shape(context: Context, color: Int, border: Int = Color.TRANSPARENT, radius: Int = 10, borderWidthDp: Int = 2) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius * context.resources.displayMetrics.density
            setStroke(
                (borderWidthDp * context.resources.displayMetrics.density).toInt()
                    .coerceAtLeast(if (border == Color.TRANSPARENT) 0 else 1),
                border,
            )
        }

    fun gradientShape(
        context: Context,
        startColor: Int,
        endColor: Int,
        border: Int = Color.TRANSPARENT,
        radius: Int = 10,
        borderWidthDp: Int = 2,
        orientation: GradientDrawable.Orientation = GradientDrawable.Orientation.LEFT_RIGHT,
    ) = GradientDrawable(orientation, intArrayOf(startColor, endColor)).apply {
        cornerRadius = radius * context.resources.displayMetrics.density
        setStroke(
            (borderWidthDp * context.resources.displayMetrics.density).toInt()
                .coerceAtLeast(if (border == Color.TRANSPARENT) 0 else 1),
            border,
        )
    }

    fun card(context: Context, focused: Boolean, selected: Boolean = false) =
        GradientDrawable().apply {
            setColor(if (focused) raised else if (selected) raised else surface)
            cornerRadius = 11 * context.resources.displayMetrics.density
            setStroke(
                maxOf(1, ((if (focused) 3 else 1) * context.resources.displayMetrics.density).toInt()),
                if (focused) text else if (selected) accent else outline,
            )
        }
}
