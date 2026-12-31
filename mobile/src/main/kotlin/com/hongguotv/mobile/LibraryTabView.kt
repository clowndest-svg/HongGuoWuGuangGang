// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.DiffUtil
import android.widget.TextView
import android.widget.Toast
import com.hongguotv.core.Series

/**
 * 「追剧」Tab（红果风格海报书架 + 带封面卡片）：
 * - 在追：3 列 3:4 无边框海报书架（长按可快捷移出）
 * - 历史 / 预约 / 书签与隐藏：带 3:4 封面的现代卡片 + 状态徽章
 */
internal class LibraryTabView(
    private val activity: Activity,
    private val runtime: MobileRuntime,
) {
    private enum class SubTab(val label: String) {
        FAVORITES("在追"),
        HISTORY("历史"),
        RESERVATIONS("预约"),
        EXTRAS("书签"),
    }

    private var currentTab = SubTab.FAVORITES
    private val root = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(MobileStyle.bgPrimary)
    }
    private lateinit var subTabRow: LinearLayout
    private lateinit var syncBtn: LinearLayout
    private val list = RecyclerView(activity)
    private val rows = LibraryAdapter()
    private var cancelRead: (() -> Unit)? = null
    private var lastTab: SubTab? = null
    private var tabState: Pair<SubTab, Boolean>? = null
    private var lastOwner = runtime.account.credentials
    private var dialog: AlertDialog? = null

    fun pause() {
        cancelRead?.invoke()
        cancelRead = null
        dialog?.dismiss()
    }

    fun destroy() {
        pause()
        list.adapter = null
    }

    private fun toast(message: String) {
        if (root.isShown && !activity.isFinishing && !activity.isDestroyed)
            Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    fun view(): LinearLayout {
        if (root.childCount == 0) buildUi()
        render()
        return root
    }

    fun refreshUi() {
        if (root.childCount > 0) render()
    }

    private fun buildUi() {
        val dp = { v: Int -> MobileStyle.dp(activity, v) }
        val topHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(MobileStyle.bgCard)
            setPadding(dp(14), dp(10), dp(14), dp(4))
            MobileStyle.applySystemBarInsets(this, applyTop = true, applyLeft = true, applyRight = true)
        }
        val titleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        titleRow.addView(TextView(activity).apply {
            text = "追剧"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(MobileStyle.textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        run {
            syncBtn = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = MobileStyle.roundedBg(MobileStyle.bgSurface, 16, activity, MobileStyle.border)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                setOnClickListener {
                    runtime.account.refreshCloud(silent = false) { err ->
                        toast(err ?: "云端数据已同步")
                    }
                }
            }
            syncBtn.addView(ImageView(activity).apply {
                setImageDrawable(MobileIcons.drawable(activity, MobileIcons.Kind.REFRESH, 14, MobileStyle.accent))
                layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(4) }
            })
            syncBtn.addView(TextView(activity).apply {
                text = "云端同步"
                textSize = 12f
                setTextColor(MobileStyle.textPrimary)
            })
            titleRow.addView(syncBtn)
        }
        topHeader.addView(titleRow)

        subTabRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topHeader.addView(subTabRow)

        val grid = GridLayoutManager(activity, 2)
        grid.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) =
                if (rows.currentList.getOrNull(position)?.poster == true) 1 else grid.spanCount
        }
        list.layoutManager = grid
        list.itemAnimator = null
        list.adapter = rows
        list.layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        list.setPadding(dp(6), dp(6), dp(6), dp(12))
        MobileStyle.applySystemBarInsets(list, applyLeft = true, applyRight = true)
        list.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val usable = v.width - v.paddingLeft - v.paddingRight
            val cols = if (usable < dp(560)) 2 else (usable / dp(170)).coerceIn(3, 5)
            if (grid.spanCount != cols) grid.spanCount = cols
        }
        root.addView(topHeader)
        root.addView(MobileStyle.divider(activity))
        root.addView(list)
    }

    private fun render() {
        val hasNewOnline = runtime.account.newlyOnlineIds.isNotEmpty()
        val state = currentTab to hasNewOnline
        if (tabState != state) {
            tabState = state
            renderTabs(hasNewOnline)
        }
        syncBtn.visibility = if (runtime.account.signedIn) View.VISIBLE else View.GONE
        syncBtn.isEnabled = !runtime.account.reservationState.loading
        cancelRead?.invoke()
        if (lastTab != currentTab || lastOwner !== runtime.account.credentials) {
            rows.submitList(null)
            lastTab = currentTab
            lastOwner = runtime.account.credentials
        }
        cancelRead = runtime.prefs.readLibrary { snapshot ->
            if (!activity.isDestroyed && !activity.isFinishing) rows.submitList(buildRows(snapshot))
        }
    }

    private fun renderTabs(hasNewOnline: Boolean) {
        val dp = { v: Int -> MobileStyle.dp(activity, v) }
        subTabRow.removeAllViews()
        SubTab.entries.forEach { tab ->
            val selected = currentTab == tab
            val label = if (tab == SubTab.RESERVATIONS && hasNewOnline) "${tab.label} •" else tab.label
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(4), dp(2), dp(4), dp(2))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(20) }
                setOnClickListener {
                    currentTab = tab
                    if (tab == SubTab.RESERVATIONS && hasNewOnline) runtime.account.markNewlyOnlineSeen()
                    render()
                }
            }
            col.addView(TextView(activity).apply {
                text = label
                textSize = if (selected) 15.5f else 14f
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                isSingleLine = true
                setTextColor(if (selected) MobileStyle.accentText else MobileStyle.textSecondary)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            })
            col.addView(View(activity).apply {
                background = MobileStyle.coralGradientBg(2, activity)
                visibility = if (selected) View.VISIBLE else View.INVISIBLE
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(3)).apply { topMargin = dp(4) }
            })
            subTabRow.addView(col)
        }
    }

    private data class Row(
        val key: String, val subtitle: String, val series: Series? = null,
        val poster: Boolean = false, val status: String = "", val color: Int = MobileStyle.accent,
        val primary: String? = null, val secondary: String? = null,
        val episode: Int? = null, val position: Long? = null, val bookmark: MobileBookmark? = null,
    )

    private fun buildRows(data: MobilePrefsStore.LibrarySnapshot): List<Row> = buildList {
        val account = runtime.account
        fun header(message: String) { add(Row("header:$message", message)) }
        when (currentTab) {
            SubTab.FAVORITES -> {
                val items = if (account.signedIn) account.favorites.map { it.series } else data.favorites
                if (items.isEmpty()) header("暂无追剧收藏，点击「追剧」即可收藏到这里。")
                items.forEach { s ->
                    val saved = data.progress[s.id]
                    add(Row("fav:${s.id}", saved?.let { "看到第 ${it.episodeIndex + 1} 集" } ?: s.badge, s, poster = true))
                }
            }
            SubTab.HISTORY -> {
                if (account.history.isNotEmpty()) header("云端同步记录（${account.history.size}）")
                account.history.forEach {
                    add(Row("cloud:${it.series.id}:${it.episodeId}", progress(it.episodeIndex, it.position), it.series,
                        primary = "续播", episode = it.episodeIndex, position = it.position))
                }
                if (data.history.isNotEmpty()) header("本机最近播放（${data.history.size}）")
                data.history.forEach {
                    add(Row("local:${it.series.id}", progress(it.episodeIndex, it.positionMs), it.series,
                        primary = "续播", secondary = "删除", episode = it.episodeIndex, position = it.positionMs))
                }
                if (isEmpty()) header("暂无观看历史")
            }
            SubTab.RESERVATIONS -> {
                val state = account.reservationState
                header(if (account.signedIn) state.message else "请先在「我的」登录红果账号")
                state.rows.forEach {
                    add(Row("reserve:${it.series.id}", it.series.tags.ifBlank { it.series.description }, it.series,
                        status = if (it.online) "已上线 · 可开播" else it.publishText.ifBlank { "待上线 · 已预约" },
                        color = if (it.online) MobileStyle.success else MobileStyle.warning,
                        primary = if (it.online) "立即观看" else null, secondary = "取消预约"))
                }
                if (state.hasMore && !state.loading) add(Row("more", "加载更多预约"))
            }
            SubTab.EXTRAS -> {
                header("精彩场景书签（${data.bookmarks.size}）")
                data.bookmarks.forEach {
                    add(Row("mark:${it.series.id}:${it.createdAt}", progress(it.episodeIndex, it.positionMs), it.series,
                        primary = "空降", secondary = "删除", episode = it.episodeIndex, position = it.positionMs, bookmark = it))
                }
                header("已隐藏作品（${data.hidden.size}）")
                data.hidden.forEach { add(Row("hidden:${it.id}", "已从推荐与剧场隐藏", it, primary = "恢复显示")) }
            }
        }
    }

    private fun progress(index: Int, ms: Long) = "第 ${index + 1} 集 · ${formatSec((ms / 1000).toInt())}"

    private inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        var row: Row? = null
        init {
            view.layoutParams = RecyclerView.LayoutParams(-1, -2).apply { bottomMargin = MobileStyle.dp(activity, 8) }
            view.setOnClickListener { row?.let { open(it) } }
            if (view is MobileMediaCard) {
                view.primary.setOnClickListener { row?.let { open(it) } }
                view.secondary.setOnClickListener { row?.let { remove(it) } }
            }
            if (view is MobilePoster) view.setOnLongClickListener {
                val s = row?.series ?: return@setOnLongClickListener false
                dialog = MobileStyle.showDialog(
                    MobileStyle.dialogBuilder(activity).setTitle(s.title)
                        .setItems(arrayOf("继续观看", "移出追剧")) { _, index ->
                            if (index == 0) runtime.openPlayer(activity, s)
                            else runtime.account.toggleFavorite(s) { _, msg -> toast(msg) }
                        }
                        .setNegativeButton("取消", null),
                )
                true
            }
        }
    }

    private fun open(row: Row) {
        val s = row.series
        when {
            row.key == "more" -> runtime.account.loadMoreReservations { it?.let(::toast) }
            s == null -> return
            row.key.startsWith("hidden:") -> {
                runtime.prefs.unhideSeries(s.id)
                toast("已恢复《${s.title}》")
                render()
            }
            row.poster || row.primary != null -> runtime.openPlayer(activity, s, row.episode, row.position)
        }
    }

    private fun remove(row: Row) {
        val s = row.series ?: return
        when {
            row.bookmark != null -> runtime.prefs.removeBookmarkAsync(row.bookmark)
            row.key.startsWith("local:") -> runtime.prefs.removeHistory(s.id)
            else -> {
                runtime.account.unreserveSeries(s) { result -> toast(result.getOrDefault("取消失败")) }
                return
            }
        }
        render()
    }

    private inner class LibraryAdapter : ListAdapter<Row, Holder>(object : DiffUtil.ItemCallback<Row>() {
        override fun areItemsTheSame(a: Row, b: Row) = a.key == b.key
        override fun areContentsTheSame(a: Row, b: Row) = a == b
    }) {
        override fun getItemViewType(position: Int) = getItem(position).let {
            if (it.series == null) 0 else if (it.poster) 1 else 2
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(when (viewType) {
            1 -> MobilePoster(activity)
            2 -> MobileMediaCard(activity)
            else -> TextView(activity).apply {
                val pad = MobileStyle.dp(activity, 10)
                setPadding(pad, pad, pad, pad)
            }
        })

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val row = getItem(position)
            holder.row = row
            when (val v = holder.itemView) {
                is TextView -> {
                    v.text = row.subtitle
                    v.textSize = 13f
                    v.setTextColor(if (row.key == "more") MobileStyle.accentText else MobileStyle.textSecondary)
                }
                is MobilePoster -> v.bind(runtime, requireNotNull(row.series), null, row.subtitle)
                is MobileMediaCard -> v.bind(runtime, requireNotNull(row.series), row.subtitle, row.status,
                    row.primary, row.secondary, row.color)
            }
        }

        override fun onViewRecycled(holder: Holder) {
            holder.row = null
            when (val v = holder.itemView) {
                is MobilePoster -> runtime.images.clear(v.cover)
                is MobileMediaCard -> runtime.images.clear(v.cover)
            }
        }
    }

    private fun formatSec(totalSeconds: Int): String {
        val s = totalSeconds.coerceAtLeast(0)
        return "%02d:%02d".format(s / 60, s % 60)
    }
}
