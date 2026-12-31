// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.Dialog
import android.graphics.*
import android.os.Handler
import android.os.Looper
import android.view.*
import android.widget.*
import androidx.media3.common.Player
import com.hongguotv.core.*
import java.util.concurrent.Executors
import org.json.JSONObject

/** Owns only anonymous social reads. Playback and account writes are independent. */
class TvSocial(
    private val activity: Activity,
    private val player: () -> Player?,
    private val identity: () -> Pair<String, String>?,
    private val readComments: (String, String, String) -> JSONObject = AppCommentPages()::read,
    private val readReviews: (String, String) -> JSONObject =
        PublicComments(okhttp3.OkHttpClient.Builder().dns(ResilientDns.shared).build())::read,
    private val lowMemoryMode: Boolean = false,
    private val readTimed: ((String, String, Long, Long, String) -> JSONObject)? = null,
) {
    private companion object {
        const val DEFAULT_FONT_DP = 24
        const val MIN_FONT_DP = 8
        const val MAX_FONT_DP = 40
        const val DEFAULT_TRAVEL_MS = 9000
        const val DEFAULT_OPACITY = 90
        const val DEFAULT_STROKE_DP = 2
        const val DEFAULT_LINE_HEIGHT_TENTHS = 16
        const val MAX_LANES = 12
        const val LOW_MEMORY_MAX_VISIBLE = 6
        const val LOW_MEMORY_VSYNC_STRIDE = 3
    }

    private val emoji = CommentEmoji(activity)
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newFixedThreadPool(2)
    private val timed = TimedComments()
    private val prefs = activity.getSharedPreferences("social", 0)
    private var active = false
    private var key: Pair<String, String>? = null
    private var scope: RequestScope? = null
    private var commentScope: RequestScope? = null
    private var generation = 0
    private var commentGeneration = 0
    private var dialog: Dialog? = null
    private var explicitCommentDialog = false
    val showing: Boolean get() = dialog?.isShowing == true
    private var overlay: BulletView? = null
    private var loading = false
    private var failedAt = 0L
    private var timedStatus = "尚未读取"
    private val pages = linkedMapOf<Long, JSONObject>()
    private val window = DanmakuWindow()
    private var lastTickRunning = false
    private var lastTickEnabled = true
    private var lastTickPosition = Long.MIN_VALUE
    private var lastTickSpeed = 1f

    private fun dp(n: Int) = (n * activity.resources.displayMetrics.density).toInt()

    private val tick =
        object : Runnable {
            override fun run() {
                if (!active) return
                val next = identity()
                if (next != key) {
                    reset(keepDialog = explicitCommentDialog)
                    key = next
                }
                val p = player()
                val enabled = prefs.getBoolean("enabled", true)
                val playing = p?.isPlaying == true
                val pos = p?.currentPosition ?: 0L
                val speed = p?.playbackParameters?.speed ?: 1f
                val rowsUpdated = updateOverlayRows()
                val maxStep = maxOf(1_500L, (speed * 900f).toLong())
                val jumped = lastTickPosition != Long.MIN_VALUE && kotlin.math.abs(pos - lastTickPosition) > maxStep
                val stateChanged = playing != lastTickRunning ||
                    enabled != lastTickEnabled ||
                    kotlin.math.abs(speed - lastTickSpeed) > 0.01f
                lastTickRunning = playing
                lastTickEnabled = enabled
                lastTickPosition = pos
                lastTickSpeed = speed
                overlay?.setPlaybackRunning(playing, forceRedraw = rowsUpdated || stateChanged || jumped)
                if (
                    p != null &&
                        next != null &&
                        enabled &&
                        !loading &&
                        p.duration in 1..86400000 &&
                        p.currentPosition < p.duration &&
                        (failedAt == 0L ||
                            android.os.SystemClock.elapsedRealtime() - failedAt > 15000)
                ) {
                    TimedCommentWindows.next(pages.values.toList(), p.currentPosition, p.duration)
                        ?.let { loadTimed(next, it, p.duration) }
                }
                main.postDelayed(this, 500)
            }
        }

    fun attach(root: android.widget.FrameLayout) {
        overlay?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        lastTickRunning = false
        overlay = BulletView().also { root.addView(it, FrameLayout.LayoutParams(-1, -1)) }
        updateOverlayRows(force = true)
        if (active && player()?.isPlaying == true) {
            overlay?.setPlaybackRunning(true, forceRedraw = true)
        }
    }

    fun foreground(value: Boolean) {
        active = value
        main.removeCallbacks(tick)
        if (value) {
            lastTickPosition = Long.MIN_VALUE
            main.post(tick)
        } else {
            reset(forceCloseDialog = true)
            lastTickRunning = false
            lastTickPosition = Long.MIN_VALUE
            overlay?.setPlaybackRunning(false, forceRedraw = true)
        }
    }

    fun reset(keepDialog: Boolean = false, forceCloseDialog: Boolean = false) {
        generation++
        scope?.cancel()
        scope = null
        val preserveDialog = !forceCloseDialog && (keepDialog || explicitCommentDialog)
        if (!preserveDialog) {
            commentGeneration++
            commentScope?.cancel()
            commentScope = null
        }
        loading = false
        failedAt = 0
        lastTickPosition = Long.MIN_VALUE
        pages.clear()
        timedStatus = "尚未读取"
        window.clear()
        overlay?.displayItems(emptyList())
        if (!preserveDialog) {
            dialog?.dismiss()
            dialog = null
            explicitCommentDialog = false
        }
        key = if (keepDialog) identity() else null
    }

    fun destroy() {
        foreground(false)
        worker.shutdownNow()
    }

    private fun updateOverlayRows(force: Boolean = false): Boolean {
        val view = overlay ?: return false
        val now = player()?.currentPosition ?: 0L
        val rows = window.move(now, force) ?: return false
        view.displayItems(rows, now)
        return true
    }

    private fun parseRows(values: List<JSONObject>) = values.mapNotNull {
        val text = it.optString("text").trim()
        val at = it.optLong("timeMS", -1)
        if (text.isEmpty() || at < 0) null else DanmakuItem(it.optString("id"), text, at)
    }

    private fun loadTimed(ids: Pair<String, String>, start: Long, duration: Long) {
        loading = true
        val ticket = generation
        val request = RequestScope()
        scope = request
        // 在主线程取相邻区间游标，工作线程不读取正在变化的页面缓存。
        val cursor = pages.values.filter { it.optLong("nextMS") == start }
            .maxByOrNull { it.optLong("startMS") }?.optString("nextCursor").orEmpty()
        worker.submit {
            try {
                val page = request.run {
                    readTimed?.invoke(ids.first, ids.second, start, duration, cursor)
                        ?: timed.read(ids.first, ids.second, start, duration, cursor)
                }
                val nextMs = page.optLong("nextMS", -1L)
                val pageStart = page.optLong("startMS", start)
                if (nextMs <= start || pageStart > start) {
                    throw IllegalStateException("弹幕时间段未推进")
                }
                val rows = page.getJSONArray("items")
                val items = parseRows(List(rows.length()) { rows.getJSONObject(it) })
                main.post {
                    if (ticket != generation || !active) return@post
                    loading = false
                    pages[start] = page
                    window.replace(start, items)
                    timedStatus = "最近区间 ${start / 1000}–${nextMs / 1000} 秒：接口 ${page.optInt("rawCount", -1)} 条，有效 ${items.size} 条"
                    while (pages.size > 128) {
                        val evicted = pages.keys.maxBy { kotlin.math.abs(it - start) }
                        pages.remove(evicted)
                        window.replace(evicted, emptyList())
                    }
                    updateOverlayRows()
                }
            } catch (_: Exception) {
                main.post {
                    if (ticket == generation) {
                        loading = false
                        failedAt = android.os.SystemClock.elapsedRealtime().coerceAtLeast(1L)
                        timedStatus = "读取失败，等待重试"
                    }
                }
            }
        }
    }

    private fun label(text: String, size: Float = 18f) =
        TextView(activity).apply {
            this.text = text
            textSize = size
            setTextColor(TvStyle.text)
            setPadding(dp(12), dp(9), dp(12), dp(9))
        }

    private fun button(text: String, action: () -> Unit) =
        label(text).apply {
            isFocusable = true
            isFocusableInTouchMode = false
            minHeight = dp(48)
            background = TvStyle.card(activity, false)
            setOnFocusChangeListener { _, focus -> background = TvStyle.card(activity, focus) }
            setOnClickListener { action() }
        }

    fun settings(anchor: View) {
        dialog?.dismiss()
        commentScope?.cancel()
        commentScope = null
        explicitCommentDialog = false
        val d = Dialog(activity)
        dialog = d
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val body =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(14), dp(18), dp(14))
                background = TvVisual.panel(activity, modal = true)
            }
        body.addView(label("弹幕设置", 20f).apply { setTypeface(null, Typeface.BOLD) })
        val refreshers = mutableListOf<() -> Unit>()
        fun refreshOptions() {
            refreshers.forEach { it() }
            overlay?.updateLayout()
        }
        fun option(title: () -> String, parent: LinearLayout = body, action: () -> Unit): TextView {
            val row = button(title()) {
                action()
                refreshOptions()
            }
            refreshers += { row.text = title() }
            parent.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
            return row
        }
        fun <T> cycle(
            steps: List<T>,
            current: () -> T,
            title: (T) -> String,
            parent: LinearLayout = body,
            save: (T) -> Unit,
        ) {
            fun step(direction: Int) {
                val index = steps.indexOf(current())
                val next = if (index >= 0) (index + direction + steps.size) % steps.size
                    else if (direction > 0) 0 else steps.lastIndex
                save(steps[next])
            }
            option({ title(current()) }, parent) { step(1) }.setOnKeyListener { _, key, event ->
                val direction = when (key) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> -1
                    KeyEvent.KEYCODE_DPAD_RIGHT -> 1
                    else -> return@setOnKeyListener false
                }
                if (event.action == KeyEvent.ACTION_DOWN) {
                    step(direction)
                    refreshOptions()
                }
                true
            }
        }
        fun numberOption(
            key: String,
            default: Int,
            steps: Iterable<Int>,
            title: (Int) -> String,
            parent: LinearLayout = body,
        ) {
            cycle(steps.toList(), { prefs.getInt(key, default) }, title, parent) {
                prefs.edit().putInt(key, it).apply()
            }
        }
        fun section(title: String): LinearLayout {
            val content = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
                setPadding(dp(10), 0, 0, 0)
            }
            lateinit var opener: TextView
            opener = button("$title ▸") {
                val expanded = content.visibility != View.VISIBLE
                content.visibility = if (expanded) View.VISIBLE else View.GONE
                opener.text = "$title ${if (expanded) "▾" else "▸"}"
            }
            body.addView(opener)
            body.addView(content)
            return content
        }
        option({ "弹幕：${if(prefs.getBoolean("enabled",true)) "开" else "关"}" }) {
            prefs.edit().putBoolean("enabled", !prefs.getBoolean("enabled", true)).apply()
        }
        cycle(DanmakuArea.entries, { DanmakuArea.fromPreference(prefs.getString("area", null)) },
            { "显示区域：${it.label}" }) {
            prefs.edit().putString("area", it.preference).apply()
        }
        numberOption("lanes", 0, 0..MAX_LANES, { "行数上限：${if (it > 0) "$it 行" else "自动"}" })
        cycle(DanmakuDensity.entries, { DanmakuDensity.fromPreference(prefs.getString("density", null)) },
            { "密度：${it.label}" }) {
            prefs.edit().putString("density", it.preference).apply()
        }
        numberOption("font", DEFAULT_FONT_DP, MIN_FONT_DP..MAX_FONT_DP step 2, { "字号：$it" })
        numberOption("alpha", DEFAULT_OPACITY, 20..100 step 5, { "不透明度：$it%" })
        numberOption("travel", DEFAULT_TRAVEL_MS, listOf(5000, 7000, 9000, 12000, 15000),
            { "滚动时长：${it / 1000} 秒" })
        option({ "防重叠：${if (prefs.getBoolean("avoidOverlap", true)) "开" else "关"}" }) {
            prefs.edit().putBoolean("avoidOverlap", !prefs.getBoolean("avoidOverlap", true)).apply()
        }
        val advanced = section("更多设置")
        numberOption("lineHeight", DEFAULT_LINE_HEIGHT_TENTHS, 12..20 step 2,
            { "弹幕行高：${it / 10f}×" }, advanced)
        numberOption("stroke", DEFAULT_STROKE_DP, 0..3, { "描边粗细：${if (it == 0) "关" else it}" }, advanced)
        option({ "相同弹幕合并：${if (prefs.getBoolean("merge", true)) "开" else "关"}" }, advanced) {
            prefs.edit().putBoolean("merge", !prefs.getBoolean("merge", true)).apply()
        }
        val troubleshooting = section("弹幕排查")
        troubleshooting.addView(
            button("重新读取弹幕") {
                timed.clearCache()
                reset(keepDialog = true)
            }
        )
        troubleshooting.addView(button("查看读取诊断") {
            // 仅用户主动打开诊断时统计跨页去重数，不参与播放排程。
            val counts = pages.values.asSequence().flatMap { page ->
                val rows = page.getJSONArray("items")
                (0 until rows.length()).asSequence().map { rows.getJSONObject(it).optString("id") }
            }.distinct().count()
            val report = "弹幕诊断 D3\n$timedStatus\n缓存 ${pages.size} 段，去重 $counts 条\n" +
                (overlay?.diagnostics() ?: "画布尚未创建")
            val diagnostics = android.app.AlertDialog.Builder(activity).setTitle("弹幕读取诊断")
                .setMessage(report).setPositiveButton("关闭", null).show()
            TvVisual.styleAlertDialog(diagnostics)
        })
        body.addView(label("方向键左右调节选项", 14f))
        body.addView(button("关闭") { d.dismiss() })
        d.setContentView(ScrollView(activity).apply { addView(body) })
        d.setOnDismissListener {
            if (dialog === d) {
                dialog = null
                explicitCommentDialog = false
            }
            if (anchor.isAttachedToWindow) anchor.requestFocus()
        }
        d.show()
        d.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        d.window?.setDimAmount(0.74f)
        d.window?.setLayout(minOf(dp(440), activity.resources.displayMetrics.widthPixels), -2)
        body.getChildAt(1).requestFocus()
    }

    fun showComments(anchor: View, target: Pair<String, String>? = null) {
        val ids = target ?: identity() ?: return
        val hasEpisodeId = ids.second.isNotBlank()
        val explicitTarget = target != null
        dialog?.dismiss()
        commentScope?.cancel()
        // 仅在播放器/详情隐式读取时与弹幕 identity 同步，首页/随心看显式传入 target 时
        // 绝不污染弹幕 key，避免 500ms tick 轮询误判 identity 变化而把抽屉自动关闭。
        if (!explicitTarget) key = ids
        val commentTicket = ++commentGeneration
        val d = Dialog(activity)
        dialog = d
        explicitCommentDialog = explicitTarget
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        var cursor = ""
        var more = true
        var busy = false
        var reviewMode = !hasEpisodeId
        var disposed = false
        var pageGeneration = 0
        val seen = mutableSetOf<String>()
        val cursors = mutableSetOf<String>()
        val body =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(14), dp(18), dp(14))
                // 跟随全局主题背景，保证纯净白/暖米色等浅色主题下标题与卡片均高对比可读。
                background = TvStyle.shape(
                    activity,
                    TvStyle.background,
                    TvStyle.outline,
                    radius = 16,
                    borderWidthDp = 1,
                )
            }
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        headerRow.addView(
            View(activity).apply { background = TvStyle.shape(activity, TvStyle.accent, radius = 3) },
            LinearLayout.LayoutParams(dp(4), dp(20)).apply { rightMargin = dp(10) },
        )
        headerRow.addView(
            label("评论与剧评", 21f).apply {
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, 0, 0, 0)
            },
        )
        body.addView(headerRow)
        val tabs = LinearLayout(activity).apply { setPadding(0, 0, 0, dp(6)) }
        body.addView(tabs)
        val status = label("匿名读取 · 点赞数量只读", 13f).apply {
            setTextColor(TvStyle.muted)
            setPadding(dp(4), dp(2), dp(4), dp(8))
        }
        body.addView(status)
        val scroll = ScrollView(activity).apply { isVerticalScrollBarEnabled = false }
        val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list)
        body.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        lateinit var load: TextView
        lateinit var read: () -> Unit
        lateinit var selectMode: (Boolean, Boolean) -> Unit
        val avatarPalette = intArrayOf(
            Color.parseColor("#FB7299"),
            Color.parseColor("#00AEEC"),
            Color.parseColor("#8B5CF6"),
            Color.parseColor("#F59E0B"),
            Color.parseColor("#10B981"),
        )
        fun addRow(row: JSONObject) {
            val created = row.optLong("created")
            val date =
                if (created > 0)
                    java.text
                        .SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA)
                        .format(java.util.Date(created * 1000))
                else ""
            val author = row.optString("author").ifBlank { "红果用户" }
            val content = row.optString("content")
            val card =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    isFocusable = true
                    isFocusableInTouchMode = false
                    setPadding(dp(12), dp(10), dp(12), dp(12))
                    background = TvStyle.card(activity, false)
                    contentDescription = "$author，$content"
                    setOnFocusChangeListener { _, focused ->
                        background = TvStyle.card(activity, focused)
                    }
                }
            val rating = row.optDouble("rating", 0.0).takeIf { it.isFinite() && it > 0.0 } ?: 0.0
            val scoreText = row.optString("scoreText").trim()
            val metaRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(8))
            }
            val initial = author.trim().firstOrNull()?.toString() ?: "红"
            val avatarColor = avatarPalette[(author.hashCode() and Int.MAX_VALUE) % avatarPalette.size]
            metaRow.addView(
                TextView(activity).apply {
                    text = initial
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    background = TvStyle.shape(activity, avatarColor, radius = 14)
                },
                LinearLayout.LayoutParams(dp(26), dp(26)).apply { rightMargin = dp(8) },
            )
            val metaParts = buildList {
                add(author)
                if (rating > 0.0) {
                    val formatted = if (rating % 1.0 == 0.0) "${rating.toInt()}分" else "${"%.1f".format(rating)}分"
                    add("评分 $formatted")
                }
                if (scoreText.isNotEmpty()) add(scoreText)
                add("赞 ${row.optLong("likes")}")
                if (date.isNotEmpty()) add(date)
            }
            metaRow.addView(
                label(metaParts.joinToString("  ·  "), 13f).apply {
                    setTextColor(TvStyle.muted)
                    setPadding(0, 0, 0, 0)
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            card.addView(metaRow)
            card.addView(
                label("", 18f).apply {
                    text = emoji.render(content, textSize * 1.2f)
                    setPadding(0, 0, 0, 0)
                    setLineSpacing(dp(5).toFloat(), 1f)
                }
            )
            card.setOnClickListener {
                val expanded =
                    android.app.AlertDialog.Builder(activity)
                        .setTitle(author)
                        .setMessage(emoji.render(content, dp(24).toFloat()))
                        .setPositiveButton("关闭", null)
                        .create()
                expanded.setOnDismissListener { if (card.isAttachedToWindow) card.requestFocus() }
                expanded.show()
                TvVisual.styleAlertDialog(expanded)
            }
            list.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        }
        read = {
            if (!busy && more && !disposed) {
                busy = true
                load.text = "正在读取…"
                val sent = cursor
                val mode = reviewMode
                val batch = pageGeneration
                val request = RequestScope()
                commentScope = request
                worker.submit {
                    try {
                        val page =
                            request.run {
                                if (mode || !hasEpisodeId)
                                    readReviews(ids.first, ids.second.ifBlank { ids.first }).getJSONObject("reviews")
                                else readComments(ids.first, ids.second, sent)
                            }
                        main.post {
                            if (
                                disposed ||
                                    commentTicket != commentGeneration ||
                                    batch != pageGeneration ||
                                    mode != reviewMode
                            )
                                return@post
                            busy = false
                            val previousScroll = scroll.scrollY
                            val rows = page.getJSONArray("items")
                            for (i in 0 until rows.length()) {
                                val row = rows.getJSONObject(i)
                                if (seen.add(row.getString("id"))) addRow(row)
                            }
                            scroll.post { if (!disposed) scroll.scrollTo(0, previousScroll) }
                            more = !mode && page.getBoolean("hasMore")
                            if (more) {
                                val next = page.getString("nextCursor")
                                if (!cursors.add(next)) {
                                    more = false
                                    status.text = "游标重复，停止自动加载；可重新打开重试。"
                                }
                                cursor = next
                            }
                            if (seen.isEmpty() && !more) {
                                list.addView(
                                    label(if (mode) "暂无整剧剧评" else "本集暂时还没有评论", 16f).apply {
                                        setTextColor(TvStyle.muted)
                                        setPadding(dp(8), dp(20), dp(8), dp(12))
                                    }
                                )
                                if (!mode) {
                                    list.addView(
                                        button("切换到整剧剧评查看口碑 ›") { selectMode(true, true) },
                                        LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) },
                                    )
                                }
                            }
                            status.text =
                                if (mode) "精选剧评 ${seen.size} 条 / 共 ${page.optLong("total")} 条"
                                else "已加载 ${seen.size} 条 / 共 ${page.optLong("total")} 条"
                            load.text = if (more) "加载更多评论" else if (mode) "整剧剧评已读完" else "已到末尾"
                        }
                    } catch (_: Exception) {
                        main.post {
                            if (
                                !disposed &&
                                    commentTicket == commentGeneration &&
                                    batch == pageGeneration &&
                                    mode == reviewMode
                            ) {
                                busy = false
                                load.text = "加载失败，按确认重试"
                                status.text = "保留已有评论，重试使用原游标"
                            }
                        }
                    }
                }
            }
        }
        lateinit var epTab: TextView
        lateinit var reviewTab: TextView
        fun updateTabStyles() {
            epTab.isSelected = !reviewMode
            reviewTab.isSelected = reviewMode
            epTab.background = TvStyle.card(activity, epTab.hasFocus(), !reviewMode)
            reviewTab.background = TvStyle.card(activity, reviewTab.hasFocus(), reviewMode)
            epTab.setTextColor(if (!reviewMode) TvStyle.accent else TvStyle.text)
            reviewTab.setTextColor(if (reviewMode) TvStyle.accent else TvStyle.text)
            epTab.typeface = if (!reviewMode) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            reviewTab.typeface = if (reviewMode) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        selectMode = { mode, transferFocus ->
            if (!mode && !hasEpisodeId) {
                status.text = "当前仅可查看整剧剧评，播放具体分集后可查看本集评论"
            } else {
                val focusWasInList = list.hasFocus()
                pageGeneration++
                commentScope?.cancel()
                reviewMode = mode
                busy = false
                cursor = ""
                more = true
                seen.clear()
                cursors.clear()
                list.removeAllViews()
                if (transferFocus || focusWasInList || d.currentFocus == null) {
                    (if (mode) reviewTab else epTab).requestFocus()
                }
                updateTabStyles()
                read()
            }
        }
        epTab = button("本集评论") { selectMode(false, false) }.apply {
            gravity = Gravity.CENTER
            setOnFocusChangeListener { _, _ -> updateTabStyles() }
        }
        reviewTab = button("整剧剧评") { selectMode(true, false) }.apply {
            gravity = Gravity.CENTER
            setOnFocusChangeListener { _, _ -> updateTabStyles() }
        }
        tabs.addView(epTab, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
        tabs.addView(reviewTab, LinearLayout.LayoutParams(0, -2, 1f))
        updateTabStyles()
        load = button("加载更多评论") { read() }.apply { gravity = Gravity.CENTER }
        body.addView(load, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        body.addView(label("上下浏览，到底继续加载。发送、回复未接入。", 12f).apply { setTextColor(TvStyle.muted) })
        body.addView(button("关闭") { d.dismiss() }.apply { gravity = Gravity.CENTER })
        scroll.viewTreeObserver.addOnScrollChangedListener {
            val y = scroll.scrollY
            if (!reviewMode && y > 0 && y + scroll.height >= list.height - dp(80)) read()
        }
        d.setContentView(body)
        d.setOnDismissListener {
            disposed = true
            commentScope?.cancel()
            if (dialog === d) {
                dialog = null
                explicitCommentDialog = false
            }
            if (anchor.isAttachedToWindow) anchor.requestFocus()
        }
        d.show()
        val display = activity.resources.displayMetrics
        val width = if (player() != null && display.widthPixels > display.heightPixels) display.widthPixels / 3
            else display.widthPixels * 65 / 100
        d.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setGravity(Gravity.END)
            setDimAmount(0.28f)
            setLayout(minOf(dp(520), width), -1)
        }
        (if (reviewMode) reviewTab else epTab).requestFocus()
        read()
    }

    private inner class BulletView : View(activity) {
        var running = false
        private val fill = Paint(if (lowMemoryMode) Paint.ANTI_ALIAS_FLAG else Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
            color = Color.WHITE
        }
        private val outline = Paint(fill).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            color = Color.BLACK
        }
        private var items: List<DanmakuItem> = emptyList()
        private var scheduled: List<ScheduledDanmaku> = emptyList()
        private var region = DanmakuRegion(0, 0)
        private var travelMs = DEFAULT_TRAVEL_MS
        private var firstBaseline = 0f
        private var lineHeightPx = 0
        private var choreographerPosted = false
        private var remainingVsyncs = 0
        private val wakeRunnable = Runnable {
            if (running && isAttachedToWindow) invalidate()
        }
        /** 低内存 4K 电视按 3 倍 VSync（严格 20Hz）锁相刷新，既省 ~66% GPU/DDR 合成带宽，又消除 33ms 非对齐拍频重影。 */
        private val lowMemVsyncCallback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                choreographerPosted = false
                if (!running || !isAttachedToWindow) return
                if (--remainingVsyncs > 0) {
                    choreographerPosted = true
                    Choreographer.getInstance().postFrameCallback(this)
                } else {
                    invalidate()
                }
            }
        }

        private fun cancelScheduledFrames() {
            removeCallbacks(wakeRunnable)
            if (choreographerPosted) {
                choreographerPosted = false
                runCatching { Choreographer.getInstance().removeFrameCallback(lowMemVsyncCallback) }
            }
        }

        private fun scheduleNextActiveFrame() {
            if (!running || !isAttachedToWindow) return
            if (lowMemoryMode) {
                if (!choreographerPosted) {
                    remainingVsyncs = LOW_MEMORY_VSYNC_STRIDE
                    choreographerPosted = true
                    runCatching { Choreographer.getInstance().postFrameCallback(lowMemVsyncCallback) }
                        .onFailure {
                            choreographerPosted = false
                            postInvalidateDelayed(50L)
                        }
                }
            } else {
                postInvalidateOnAnimation()
            }
        }

        fun setPlaybackRunning(playing: Boolean, forceRedraw: Boolean) {
            val wasRunning = running
            running = playing
            if (!playing) {
                cancelScheduledFrames()
                if (forceRedraw) invalidate()
                return
            }
            if (forceRedraw || !wasRunning) {
                cancelScheduledFrames()
                invalidate()
            }
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (running) invalidate()
        }

        override fun onDetachedFromWindow() {
            cancelScheduledFrames()
            super.onDetachedFromWindow()
        }

        fun setRows(values: List<JSONObject>) = displayItems(parseRows(values))

        private var windowBucket: Long? = null

        fun displayItems(values: List<DanmakuItem>, now: Long? = null) {
            cancelScheduledFrames()
            val bucket = now?.div(10_000L)
            val boundary = if (bucket != null && scheduled.isNotEmpty() &&
                (windowBucket == bucket - 1 || windowBucket == bucket)) bucket * 10_000L else null
            windowBucket = bucket
            items = values
            scheduleWindow(boundary)
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            updateLayout()
        }

        fun updateLayout() {
            cancelScheduledFrames()
            scheduleWindow(null)
        }

        private fun scheduleWindow(resumeAtMs: Long?) {
            val textSizePx = dp(prefs.getInt("font", DEFAULT_FONT_DP).coerceIn(MIN_FONT_DP, MAX_FONT_DP))
            val strokePx = dp(prefs.getInt("stroke", DEFAULT_STROKE_DP).coerceIn(0, 3))
            val alpha = prefs.getInt("alpha", DEFAULT_OPACITY).coerceIn(20, 100) * 255 / 100
            fill.textSize = textSizePx.toFloat()
            fill.alpha = alpha
            outline.textSize = fill.textSize
            outline.alpha = minOf(255, (alpha * 1.15f).toInt())
            outline.strokeWidth =
                if (lowMemoryMode) minOf(strokePx, dp(1)).toFloat()
                else strokePx * 1.45f

            val metrics = fill.fontMetricsInt
            val textHeightPx = (metrics.bottom - metrics.top + strokePx).coerceAtLeast(1)
            val lineHeightTenths = prefs.getInt("lineHeight", DEFAULT_LINE_HEIGHT_TENTHS).coerceIn(12, 20)
            lineHeightPx = maxOf(textHeightPx, (textSizePx * lineHeightTenths + 9) / 10)
            region = DanmakuArea.fromPreference(prefs.getString("area", null)).region(
                viewHeightPx = height,
                topInsetPx = minOf(dp(65), height / 8),
                bottomInsetPx = minOf(dp(44), height / 8),
                textHeightPx = textHeightPx,
            )
            // 防止顶部贴边弹幕被电视边框或顶部栏裁切，同时保持 DanmakuArea.region() 坐标契约不变。
            val safeTopPx = maxOf(region.topPx, minOf(dp(14), height / 36))
            firstBaseline = safeTopPx - metrics.top + strokePx / 2f
            travelMs = prefs.getInt("travel", DEFAULT_TRAVEL_MS).coerceIn(1000, 30000)
            val configured = prefs.getInt("lanes", 0)
            val configuredMax = if (configured > 0) minOf(configured, MAX_LANES) else MAX_LANES
            val maxRows = if (lowMemoryMode) minOf(configuredMax, 3) else configuredMax
            val lanes = region.laneCount(textHeightPx, lineHeightPx, maxRows)
            val iconSizePx = fill.textSize * 1.15f
            scheduled = DanmakuLayout.assign(
                items = items,
                lanes = lanes,
                travelMs = travelMs,
                viewportWidthPx = width,
                gapPx = dp(8) + strokePx,
                merge = prefs.getBoolean("merge", true),
                allowOverlap = !prefs.getBoolean("avoidOverlap", true),
                density = DanmakuDensity.fromPreference(prefs.getString("density", null)),
                previousSchedule = scheduled,
                resumeAtMs = resumeAtMs,
                measureText = { text -> emoji.measureCanvasWidth(text, fill, iconSizePx) },
            )
            invalidate()
        }

        fun diagnostics(): String {
            val now = player()?.currentPosition ?: 0
            val visible = DanmakuLayout.firstStartingAfter(scheduled, now) -
                DanmakuLayout.firstStartingAfter(scheduled, now - travelMs)
            return "合并排程 ${scheduled.size} 条，当前时间范围内 $visible 条\n播放 ${now / 1000} 秒，画布 ${width}×${height}"
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val p = player() ?: return
            if (!active || scheduled.isEmpty() || !prefs.getBoolean("enabled", true)) {
                cancelScheduledFrames()
                return
            }
            val now = p.currentPosition
            val first = DanmakuLayout.firstStartingAfter(scheduled, now - travelMs)
            val end = DanmakuLayout.firstStartingAfter(scheduled, now)
            if (first < end) {
                val saveCount = canvas.save()
                canvas.clipRect(0, region.topPx, width, region.topPx + region.heightPx)
                val hasOutline = outline.strokeWidth > 0f
                val iconSizePx = fill.textSize * 1.15f
                val drawEnd = if (lowMemoryMode) minOf(end, first + LOW_MEMORY_MAX_VISIBLE) else end
                for (index in first until drawEnd) {
                    val item = scheduled[index]
                    val rawX = item.xAt(now, width)
                    val x = if (lowMemoryMode) kotlin.math.round(rawX) else rawX
                    val y = firstBaseline + item.lane * lineHeightPx
                    emoji.drawCanvasText(canvas, item.text, x, y, iconSizePx, fill, outline, hasOutline)
                }
                canvas.restoreToCount(saveCount)
                scheduleNextActiveFrame()
            } else if (running && isAttachedToWindow && end < scheduled.size) {
                // 当前无可见弹幕时彻底停止空刷，按下一条弹幕的出场时刻精准唤醒。
                cancelScheduledFrames()
                val speed = p.playbackParameters.speed.coerceAtLeast(0.25f)
                val waitMs = ((scheduled[end].startMs - now) / speed).toLong().coerceIn(50L, 10_000L)
                postDelayed(wakeRunnable, waitMs)
            } else {
                cancelScheduledFrames()
            }
        }
    }
}
