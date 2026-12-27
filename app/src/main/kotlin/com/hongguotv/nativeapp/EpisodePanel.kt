// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.view.View
import android.widget.LinearLayout

/** Inline playback expansion using the detail page's episode selector. */
class EpisodePanel(
    private val activity: Activity,
    private val count: Int,
    private val current: Int,
    private val locate: (Int, View, (Int) -> Unit) -> Unit,
    private val select: (Int) -> Unit,
    private val closed: () -> Unit,
    private val lastWatched: Int? = null,
    private val lastCompleted: Boolean = false,
    private val columns: Int = 10,
    private val touchMode: Boolean = false,
) {
    private var group = if (count > 0) current.coerceIn(0, count - 1) / 20 else 0
    private var host: LinearLayout? = null
    private lateinit var anchor: View
    private val content = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, (12 * resources.displayMetrics.density).toInt(), 0, 0)
    }
    private val downPaths = mutableListOf<Pair<View, Int>>()

    fun show(host: LinearLayout, anchor: View) {
        if (this.host != null || count <= 0) return
        this.host = host
        this.anchor = anchor
        val menu = host.getChildAt(0) as? LinearLayout
        if (menu != null) for (i in 0 until menu.childCount) {
            val button = menu.getChildAt(i)
            downPaths += button to button.nextFocusDownId
        }
        host.addView(content, minOf(1, host.childCount))
        render()
    }

    fun dismiss() {
        val parent = host ?: return
        host = null
        parent.removeView(content)
        downPaths.forEach { (view, id) -> view.nextFocusDownId = id }
        downPaths.clear()
        if (anchor.isAttachedToWindow) anchor.requestFocus()
        closed()
    }

    private fun render(focusGroup: Boolean = false) {
        content.removeAllViews()
        if (count <= 0) return
        val safeCurrent = current.coerceIn(0, count - 1)
        val maxGroup = (count - 1) / 20
        group = group.coerceIn(0, maxGroup)
        val selector = EpisodeSelectorView(
            activity, count, safeCurrent, group, lastWatched, lastCompleted,
            onGroup = { next -> group = next; render(focusGroup = true) },
            onJump = { focusedEpisode, view -> locate(focusedEpisode, view) { target -> if (target in 0 until count) select(target) } },
            onSelect = select,
            transparent = true,
            showJump = false,
            columns = columns,
            touchMode = touchMode,
        )
        content.addView(selector)
        selector.groupButtons.forEach { it.nextFocusUpId = anchor.id }
        selector.jump.nextFocusUpId = anchor.id
        val activeGroup = selector.groupButtons.getOrNull(group) ?: selector.groupButtons.firstOrNull()
        if (activeGroup != null) {
            downPaths.forEach { (view, _) -> view.nextFocusDownId = activeGroup.id }
        }
        if (focusGroup) activeGroup?.requestFocus()
        else (selector.episodes.getOrNull(safeCurrent - group * 20)
            ?: selector.episodes.firstOrNull()
            ?: activeGroup)?.requestFocus()
    }
}
