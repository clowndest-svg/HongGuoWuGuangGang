// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.text.TextPaint
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ListAdapter
import android.widget.Switch
import android.widget.TextView
import android.widget.WrapperListAdapter

/** Shared visual language for browsing pages, modal panels and playback controls. */
internal object TvVisual {
    val accent get() = TvStyle.accent
    val value get() = TvStyle.muted
    val primary get() = TvStyle.text
    val focusedValue get() = TvStyle.text

    fun panel(context: Context, modal: Boolean = false) = TvStyle.shape(
        context, TvStyle.surface,
        if (modal) TvStyle.outline else Color.TRANSPARENT,
        radius = if (modal) 16 else 10,
        borderWidthDp = 1,
    )

    fun buttonBackground(context: Context, primaryAction: Boolean = false): StateListDrawable {
        val focusedFill = if (primaryAction) TvStyle.accent else TvStyle.raised
        val normalFill = if (primaryAction) TvStyle.raised else TvStyle.surface
        val normalBorder = if (primaryAction) TvStyle.accent else TvStyle.outline
        return StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_focused),
                TvStyle.shape(context, focusedFill, TvStyle.text, radius = 10, borderWidthDp = 2),
            )
            addState(
                intArrayOf(),
                TvStyle.shape(context, normalFill, normalBorder, radius = 10, borderWidthDp = 1),
            )
        }
    }

    fun buttonTextColor(primaryAction: Boolean = false): ColorStateList {
        val focusedColor = if (primaryAction) TvStyle.onAccent else TvStyle.text
        return ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
            intArrayOf(focusedColor, TvStyle.text),
        )
    }

    /** 统一 TV 端弹窗与表单按钮风格：10dp 圆角 + 清晰遥控器焦点高对比边框。 */
    fun button(context: Context, label: String, primaryAction: Boolean = false): Button {
        val d = context.resources.displayMetrics.density
        return Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            typeface = if (primaryAction) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            setTextColor(buttonTextColor(primaryAction))
            backgroundTintList = null
            background = buttonBackground(context, primaryAction)
            minimumHeight = (44 * d).toInt()
            setPadding((16 * d).toInt(), (10 * d).toInt(), (16 * d).toInt(), (10 * d).toInt())
        }
    }

    /** 统一 TV 端圆角暗色输入框：去除原生下划线，焦点态高亮品牌强调边框。 */
    fun input(
        context: Context,
        hintText: String,
        inputTypeFlags: Int = InputType.TYPE_CLASS_TEXT,
    ): EditText {
        val d = context.resources.displayMetrics.density
        return EditText(context).apply {
            hint = hintText
            inputType = inputTypeFlags
            isSingleLine = true
            textSize = 15f
            setTextColor(TvStyle.text)
            setHintTextColor(TvStyle.muted)
            minimumHeight = (46 * d).toInt()
            setPadding((14 * d).toInt(), (10 * d).toInt(), (14 * d).toInt(), (10 * d).toInt())
            background = StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_focused),
                    TvStyle.shape(context, TvStyle.raised, TvStyle.accent, radius = 10, borderWidthDp = 2),
                )
                addState(
                    intArrayOf(),
                    TvStyle.shape(context, TvStyle.background, TvStyle.outline, radius = 10, borderWidthDp = 1),
                )
            }
        }
    }

    private fun applyDialogListTextColor(view: View, color: Int) {
        if (view is TextView) {
            view.setTextColor(color)
        } else if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                applyDialogListTextColor(view.getChildAt(i), color)
            }
        }
    }

    private class ThemedDialogListAdapter(
        private val delegate: ListAdapter,
        private val itemTextColor: Int,
    ) : ListAdapter by delegate, WrapperListAdapter {
        override fun getWrappedAdapter(): ListAdapter = delegate

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = delegate.getView(position, convertView, parent)
            applyDialogListTextColor(view, itemTextColor)
            return view
        }
    }

    fun styleAlertDialog(dialog: AlertDialog) {
        val context = dialog.context
        val d = context.resources.displayMetrics.density
        dialog.findViewById<TextView>(android.R.id.message)?.apply {
            setTextColor(TvStyle.text)
            textSize = 15f
            setLineSpacing(3 * d, 1.25f)
        }
        val titleId = context.resources.getIdentifier("alertTitle", "id", "android")
        if (titleId != 0) dialog.findViewById<TextView>(titleId)?.apply {
            setTextColor(TvStyle.text)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
        }
        // 统一为列表弹窗注入当前主题文字色与分割线，防止纯净白/暖米色等浅色主题出现白底白字。
        dialog.listView?.let { listView ->
            listView.cacheColorHint = Color.TRANSPARENT
            listView.divider = ColorDrawable(TvStyle.outline)
            listView.dividerHeight = (1 * d).toInt().coerceAtLeast(1)
            val original = listView.adapter
            if (original != null) {
                val base = if (original is ThemedDialogListAdapter) original.getWrappedAdapter() else original
                val checked = listView.checkedItemPositions?.clone()
                listView.adapter = ThemedDialogListAdapter(base, TvStyle.text)
                if (checked != null) {
                    for (i in 0 until checked.size()) {
                        if (checked.valueAt(i)) listView.setItemChecked(checked.keyAt(i), true)
                    }
                }
            }
            for (i in 0 until listView.childCount) {
                applyDialogListTextColor(listView.getChildAt(i), TvStyle.text)
            }
        }
        for (which in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)) {
            dialog.getButton(which)?.apply {
                val primaryBtn = which == AlertDialog.BUTTON_POSITIVE
                isAllCaps = false
                setTextColor(buttonTextColor(primaryBtn))
                typeface = if (primaryBtn) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                backgroundTintList = null
                background = buttonBackground(context, primaryAction = primaryBtn)
                setPadding((16 * d).toInt(), (8 * d).toInt(), (16 * d).toInt(), (8 * d).toInt())
            }
        }
        dialog.window?.setBackgroundDrawable(panel(context, modal = true))
        // Some TV frameworks draw their own opaque panels over the window background.
        fun frameworkPanel(name: String): View? {
            val id = context.resources.getIdentifier(name, "id", "android")
            return if (id == 0) null else dialog.findViewById(id)
        }
        frameworkPanel("parentPanel")?.apply {
            background = panel(context, modal = true)
            for (part in listOf("topPanel", "contentPanel", "customPanel", "buttonPanel")) {
                frameworkPanel(part)?.background = null
            }
        }
        dialog.window?.setDimAmount(.74f)
    }

    fun row(context: Context, focused: Boolean, selected: Boolean = false, category: Boolean = false): Drawable =
        TvStyle.shape(context,
            if (focused) TvStyle.raised else if (selected || category) TvStyle.surface else Color.TRANSPARENT,
            if (focused) TvStyle.text else if (selected) TvStyle.accent else Color.TRANSPARENT,
            radius = 7)

    fun tab(context: Context, focused: Boolean, selected: Boolean): Drawable =
        TvStyle.shape(context,
            if (focused) TvStyle.raised else if (selected) TvStyle.surface else Color.TRANSPARENT,
            if (focused) TvStyle.text else if (selected) TvStyle.accent else Color.TRANSPARENT,
            radius = 7)

    fun backdrop(context: Context): Drawable = android.graphics.drawable.ColorDrawable(TvStyle.background)

}

/** Keeps the complete label as accessible text; draws label and current value separately. */
internal class SettingsValueView(context: Context) : TextView(context) {
    private val ink = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val fontMetrics = Paint.FontMetrics()
    init { setSingleLine(true) }
    override fun onDraw(canvas: Canvas) {
        val parts = text.toString().split("  ·  ", limit = 2)
        val right = parts.getOrNull(1) ?: "›"
        ink.typeface = typeface
        ink.textSize = textSize
        val available = (width - paddingLeft - paddingRight).toFloat().coerceAtLeast(0f)
        val valueText = TextUtils.ellipsize(right, ink, available * .45f, TextUtils.TruncateAt.END).toString()
        val valueWidth = ink.measureText(valueText)
        val gap = 18 * resources.displayMetrics.density
        val title = TextUtils.ellipsize(parts[0], ink,
            (available - valueWidth - gap).coerceAtLeast(0f), TextUtils.TruncateAt.END).toString()
        ink.getFontMetrics(fontMetrics)
        val baseline = height / 2f - (fontMetrics.ascent + fontMetrics.descent) / 2
        ink.color = TvVisual.primary
        canvas.drawText(title, paddingLeft.toFloat(), baseline, ink)
        ink.color = if (hasFocus()) TvVisual.focusedValue else TvVisual.value
        canvas.drawText(valueText, width - paddingRight - valueWidth, baseline, ink)
    }
}

/** One focus target per settings row; this child only displays the boolean value. */
internal class SettingsSwitch(context: Context) : Switch(context) {
    var rowFocused: Boolean = false
        set(value) { field = value; invalidate() }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackRect = RectF()
    private val focusRect = RectF()
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val d = resources.displayMetrics.density
        setMeasuredDimension(resolveSize((54 * d).toInt(), widthMeasureSpec), resolveSize((30 * d).toInt(), heightMeasureSpec))
    }
    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val h = minOf(height.toFloat(), 26 * d)
        val top = (height - h) / 2
        val inset = 2 * d
        val trackColor = if (isChecked) TvVisual.accent else TvStyle.outline
        trackRect.set(inset, top + inset, width - inset, top + h - inset)
        ink.color = trackColor
        canvas.drawRoundRect(trackRect, h / 2, h / 2, ink)
        if (rowFocused) {
            ink.style = Paint.Style.STROKE
            ink.strokeWidth = d
            ink.color = TvVisual.focusedValue
            focusRect.set(d / 2, top + d / 2, width - d / 2, top + h - d / 2)
            canvas.drawRoundRect(focusRect, h / 2, h / 2, ink)
            ink.style = Paint.Style.FILL
        }
        val radius = h / 2 - 5 * d
        ink.color = TvStyle.contrastInk(trackColor)
        canvas.drawCircle(if (isChecked) width - h / 2 else h / 2, height / 2f, radius, ink)
    }
}
