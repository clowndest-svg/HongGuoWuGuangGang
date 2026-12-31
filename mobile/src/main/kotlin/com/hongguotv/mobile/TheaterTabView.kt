// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hongguotv.core.CatalogPage
import com.hongguotv.core.DiscoveryCursor
import com.hongguotv.core.DiscoveryGroup
import com.hongguotv.core.DiscoverySelection
import com.hongguotv.core.RankBoard
import com.hongguotv.core.RankSnapshot
import com.hongguotv.core.RequestScope
import com.hongguotv.core.Series
import com.hongguotv.core.SeriesHeat
import java.util.concurrent.Executors

/**
 * 「剧场」Tab（红果短剧风格 + 智能排序 + RecyclerView 高性能渲染）：
 * - 修复顶部子 Tab 文字被压窄成单字的排版 Bug，完整显示「找剧 / 热播榜 / 搜索结果」
 * - 300ms 搜索防抖、独立线程池、`RequestScope` 切词秒取消旧请求、90s 本地结果缓存
 * - 搜索结果默认「系列聚合 + 爆火优先 + 同系列第1季→第N季升序」，支持一键切换平铺列表
 * - 热播榜采用红果风云榜纵向排行大卡；找剧采用 3/5 列 3:4 无边框海报墙并支持触底自动续页
 */
internal class TheaterTabView(
    private val activity: Activity,
    private val runtime: MobileRuntime,
    private val searchSource: (String, Int) -> CatalogPage = { word, page ->
        runtime.repository.searchAll(word, page, parallelTabs = true, skipBlockedWebsite = true)
    },
    private val rankSource: (RankBoard) -> RankSnapshot = { runtime.repository.rankSnapshot(it, fresh = false) },
    private val onOpenProfile: (() -> Unit)? = null,
    private val onToggleTheme: (() -> Unit)? = null,
) {
    private enum class Mode { DISCOVERY, RANKING, SEARCH }

    private data class CachedSearch(val page: CatalogPage, val savedAtMs: Long)

    internal sealed class TheaterRow {
        data class FilterHeader(
            val groups: List<DiscoveryGroup>, val selection: DiscoverySelection, val expanded: Boolean,
            val board: RankBoard?, val topics: List<String>, val topic: String,
        ) : TheaterRow()
        data class Notice(val text: String, val grouped: Boolean) : TheaterRow()
        data class GroupCard(val group: MobileSeriesOrganizer.SeriesGroup, val expanded: Boolean) : TheaterRow()
        data class SearchFlatCard(
            val series: Series,
            val heatLabel: String,
            val seasonBadge: String,
        ) : TheaterRow()
        data class RankCard(
            val series: Series,
            val rank: Int,
            val heatText: String,
            val metricsText: String,
        ) : TheaterRow()
        data class PosterTile(val series: Series, val bottomMeta: String) : TheaterRow()
        data class Footer(val loading: Boolean, val canLoadMore: Boolean, val emptyOrError: String) : TheaterRow()
    }

    private val main = Handler(Looper.getMainLooper())
    private val suggestionExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hg-mobile-suggest").apply { isDaemon = true }
    }
    private val loadExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "hg-mobile-theater").apply { isDaemon = true }
    }
    private val root = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        isFocusable = true
        isFocusableInTouchMode = true
        descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        setBackgroundColor(MobileStyle.bgPrimary)
    }

    private var mode = Mode.DISCOVERY
    private var discoverySelection = DiscoverySelection()
    private var discoveryGroups: List<DiscoveryGroup> = emptyList()
    private var discoveryItems: List<Series> = emptyList()
    private val discoveryHeats = linkedMapOf<String, SeriesHeat>()
    private var discoveryCursor: DiscoveryCursor? = null
    private var filtersExpanded = false

    private var rankBoard = RankBoard.ALL
    private var rankTopic = ""
    private val rankings = mutableMapOf<RankBoard, RankSnapshot>()
    internal val rankSnapshot get() = rankings[rankBoard]?.takeIf { it.board == rankBoard }

    private var searchKeyword = ""
    internal var searchPage = 0
        private set
    internal var searchItems: List<Series> = emptyList()
        private set
    private val searchHeats = linkedMapOf<String, SeriesHeat>()
    private var searchHasMore = false
    private var groupedSearchMode = true
    private val expandedGroupKeys = hashSetOf<String>()

    private var loading = false
    private var theaterRequestSeq = 0L
    private var activeScope: RequestScope? = null
    private var statusMessage = ""
    private var pendingSuggestionRunnable: Runnable? = null
    private var suppressNextSuggestion = false

    private val searchCache = object : LinkedHashMap<String, CachedSearch>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedSearch>?): Boolean = size > 20
    }

    private lateinit var searchInput: EditText
    private lateinit var clearSearchBtn: ImageView
    private var avatarBtn: TextView? = null
    private lateinit var suggestionStrip: HorizontalScrollView
    private lateinit var suggestionRow: LinearLayout
    internal lateinit var modeBar: LinearLayout
        private set
    private val filterScrollX = mutableMapOf<String, Int>()
    internal lateinit var recyclerView: RecyclerView
        private set
    private val adapter = TheaterAdapter()
    private val currentRows: List<TheaterRow> get() = adapter.currentList
    private val organizer = Executors.newSingleThreadExecutor()
    private var sorting: java.util.concurrent.Future<*>? = null
    private var renderSeq = 0L
    private var suggestionScope: RequestScope? = null
    private var actionScope: RequestScope? = null
    private var dialog: AlertDialog? = null
    private var destroyed = false
    private var failed = false
    private var restartSearch = false
    private var cols = 2
    private var groups = emptyList<MobileSeriesOrganizer.SeriesGroup>()
    private var body = emptyList<TheaterRow>()
    private var topics = emptyList<String>()
    private var renderedMode: Mode? = null

    private fun stopSuggestions() {
        suggestionScope?.cancel()
        suggestionScope = null
        pendingSuggestionRunnable?.let { main.removeCallbacks(it) }
        pendingSuggestionRunnable = null
        if (::suggestionStrip.isInitialized) suggestionStrip.visibility = View.GONE
    }

    private fun invalidateRequest() {
        theaterRequestSeq++
        activeScope?.cancel()
        activeScope = null
        stopSuggestions()
        cancelAction()
        statusMessage = ""
        failed = false
        loading = false
    }

    private fun cancelAction() {
        actionScope?.cancel()
        actionScope = null
    }

    fun pause() {
        stopSuggestions()
        cancelAction()
        dialog?.dismiss()
    }

    fun view(): LinearLayout {
        if (root.childCount == 0) buildUi()
        hideKeyboard()
        if (discoveryItems.isEmpty() && mode == Mode.DISCOVERY && !loading) {
            loadDiscovery(reset = true)
        } else renderContent()
        return root
    }

    private fun hideKeyboard() {
        if (::searchInput.isInitialized) searchInput.clearFocus()
        root.requestFocus()
        val token = (if (::searchInput.isInitialized) searchInput.windowToken else null) ?: root.windowToken
        if (token != null) {
            (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(token, 0)
        }
    }

    fun refreshHeader() {
        avatarBtn?.apply {
            val signed = runtime.account.signedIn
            val trimmed = runtime.account.profile?.nickname?.trim().orEmpty()
            val initial = if (trimmed.isEmpty()) "红" else String(Character.toChars(trimmed.codePointAt(0)))
            text = if (signed) initial else "登"
            background = if (signed) MobileStyle.coralGradientBg(18, activity)
            else MobileStyle.roundedBg(MobileStyle.accentBlue, 18, activity)
        }
    }

    private fun buildUi() {
        val dp = { v: Int -> MobileStyle.dp(activity, v) }

        val topArea = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(MobileStyle.bgCard)
            setPadding(dp(12), dp(8), dp(12), dp(4))
            MobileStyle.applySystemBarInsets(this, applyTop = true, applyLeft = true, applyRight = true)
        }

        // 复刻哔哩哔哩安卓顶栏：左侧圆形头像 + 居中圆角浅灰搜索胶囊 + 右侧亮暗切换/小电视图标
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val avatar = TextView(activity).apply {
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(android.graphics.Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(10) }
            setOnClickListener { onOpenProfile?.invoke() }
        }
        avatarBtn = avatar
        refreshHeader()
        headerRow.addView(avatar)

        val searchPill = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = MobileStyle.roundedBg(MobileStyle.bgSurface, 20, activity, MobileStyle.border, 1)
            setPadding(dp(11), dp(2), dp(4), dp(2))
            minimumHeight = dp(36)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        searchPill.addView(ImageView(activity).apply {
            setImageDrawable(MobileIcons.drawable(activity, MobileIcons.Kind.SEARCH, 16, MobileStyle.textMuted))
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(6) }
        })
        searchInput = EditText(activity).apply {
            filters = arrayOf(android.text.InputFilter.LengthFilter(80))
            hint = "搜短剧、演员、热门题材…"
            textSize = 13.5f
            setSingleLine(true)
            background = null
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setTextColor(MobileStyle.textPrimary)
            setHintTextColor(MobileStyle.textMuted)
            setPadding(0, dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    runSearch(text.toString(), page = 1)
                    true
                } else false
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val kw = s?.toString()?.trim().orEmpty()
                    clearSearchBtn.visibility = if (kw.isEmpty()) View.GONE else View.VISIBLE
                    stopSuggestions()
                    if (suppressNextSuggestion) {
                        suppressNextSuggestion = false
                        return
                    }
                    if (kw.length < 2) {
                        suggestionStrip.visibility = View.GONE
                    } else {
                        val task = Runnable { fetchSuggestions(kw) }
                        pendingSuggestionRunnable = task
                        main.postDelayed(task, 300L)
                    }
                }
            })
        }
        clearSearchBtn = ImageView(activity).apply {
            visibility = View.GONE
            setImageDrawable(MobileIcons.drawable(activity, MobileIcons.Kind.CLOSE, 15, MobileStyle.textSecondary))
            setPadding(dp(5), dp(5), dp(5), dp(5))
            setOnClickListener {
                pendingSuggestionRunnable?.let { main.removeCallbacks(it) }
                searchInput.setText("")
                suggestionStrip.visibility = View.GONE
                hideKeyboard()
                if (mode == Mode.SEARCH) {
                    invalidateRequest()
                    mode = Mode.DISCOVERY
                    renderModeBar()
                    if (discoveryItems.isEmpty()) loadDiscovery(reset = true) else renderContent()
                }
            }
        }
        searchPill.addView(searchInput)
        searchPill.addView(clearSearchBtn)
        searchPill.addView(TextView(activity).apply {
            text = "搜索"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(android.graphics.Color.WHITE)
            background = MobileStyle.coralGradientBg(15, activity)
            setPadding(dp(11), dp(4), dp(11), dp(4))
            setOnClickListener { runSearch(searchInput.text.toString(), page = 1) }
        })
        headerRow.addView(searchPill)

        if (onToggleTheme != null) {
            val themeBtn = ImageView(activity).apply {
                setImageDrawable(MobileIcons.drawable(activity, MobileIcons.Kind.THEME, 20, MobileStyle.accent))
                setPadding(dp(6), dp(6), dp(6), dp(6))
                contentDescription = if (MobileStyle.isDark) "切换亮白模式" else "切换暗夜模式"
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginStart = dp(6) }
                setOnClickListener { onToggleTheme.invoke() }
            }
            headerRow.addView(themeBtn)
        }
        topArea.addView(headerRow)

        suggestionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(2))
        }
        suggestionStrip = HorizontalScrollView(activity).apply {
            visibility = View.GONE
            isHorizontalScrollBarEnabled = false
            addView(suggestionRow)
        }
        topArea.addView(suggestionStrip)

        modeBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(8), dp(2), dp(2))
        }
        topArea.addView(modeBar)

        recyclerView = RecyclerView(activity).apply {
            setBackgroundColor(MobileStyle.bgPrimary)
            setPadding(dp(6), dp(6), dp(6), dp(18))
            MobileStyle.applySystemBarInsets(this, applyLeft = true, applyRight = true)
            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                val usable = v.width - v.paddingLeft - v.paddingRight
                // 手机端复刻哔哩哔哩双列大气视频卡，平板端自动 3~5 列。
                val count = if (usable < dp(560)) 2 else (usable / dp(170)).coerceIn(3, 5)
                if (cols != count) {
                    cols = count
                    (layoutManager as? GridLayoutManager)?.spanCount = count
                }
            }
            clipToPadding = false
            itemAnimator = null
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            adapter = this@TheaterTabView.adapter
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_DRAGGING) hideKeyboard()
                }

                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (dy <= 0 || loading || failed) return
                    val lm = rv.layoutManager
                    val lastVisible = when (lm) {
                        is GridLayoutManager -> lm.findLastVisibleItemPosition()
                        is LinearLayoutManager -> lm.findLastVisibleItemPosition()
                        else -> return
                    }
                    if (lastVisible >= currentRows.size - 5) {
                        when {
                            mode == Mode.DISCOVERY && discoveryCursor != null -> loadDiscovery(reset = false)
                            mode == Mode.SEARCH && searchHasMore -> runSearch(searchKeyword, searchPage + 1)
                        }
                    }
                }
            })
        }

        root.addView(topArea)
        root.addView(MobileStyle.divider(activity))
        root.addView(recyclerView)

        renderModeBar()
        hideKeyboard()
    }

    internal fun renderModeBar() {
        val dp = { v: Int -> MobileStyle.dp(activity, v) }
        modeBar.removeAllViews()

        fun addTab(label: String, selected: Boolean, onClick: () -> Unit) {
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                minimumHeight = dp(36)
                setPadding(dp(6), dp(6), dp(6), dp(4))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(16) }
                setOnClickListener { onClick() }
            }
            val labelView = TextView(activity).apply {
                text = label
                textSize = if (selected) 16f else 14.5f
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                isSingleLine = true
                maxLines = 1
                ellipsize = null
                setTextColor(if (selected) MobileStyle.accentText else MobileStyle.textSecondary)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            col.addView(labelView)
            col.addView(View(activity).apply {
                background = MobileStyle.coralGradientBg(2, activity)
                visibility = if (selected) View.VISIBLE else View.INVISIBLE
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(3)).apply { topMargin = dp(4) }
            })
            modeBar.addView(col)
        }

        addTab("推荐", mode == Mode.DISCOVERY) {
            hideKeyboard()
            if (mode != Mode.DISCOVERY) {
                invalidateRequest()
                mode = Mode.DISCOVERY
                renderModeBar()
                if (discoveryItems.isEmpty()) loadDiscovery(reset = true) else renderContent()
            }
        }
        addTab("热门", mode == Mode.RANKING) {
            hideKeyboard()
            if (mode != Mode.RANKING) {
                invalidateRequest()
                mode = Mode.RANKING
                renderModeBar()
                if (rankSnapshot == null) loadRanking(rankBoard) else renderContent()
            }
        }
        if (searchItems.isNotEmpty() || mode == Mode.SEARCH) {
            addTab("搜索结果", mode == Mode.SEARCH) {
                hideKeyboard()
                if (mode != Mode.SEARCH) {
                    invalidateRequest()
                    mode = Mode.SEARCH
                    renderModeBar()
                    renderContent()
                }
            }
        }
    }

    private fun fetchSuggestions(kw: String) {
        val dp = { v: Int -> MobileStyle.dp(activity, v) }
        if (suggestionExecutor.isShutdown) return
        val scope = RequestScope().also { suggestionScope = it }
        suggestionExecutor.execute {
            val words = runCatching { scope.run { runtime.repository.searchSuggestions(kw) } }.getOrDefault(emptyList())
            main.post {
                if (destroyed || suggestionScope !== scope || searchInput.text.toString().trim() != kw) return@post
                suggestionRow.removeAllViews()
                if (words.isEmpty()) {
                    suggestionStrip.visibility = View.GONE
                    return@post
                }
                words.take(8).forEach { w ->
                    suggestionRow.addView(MobileStyle.chip(activity, w, false) {
                        suppressNextSuggestion = true
                        searchInput.setText(w)
                        suggestionStrip.visibility = View.GONE
                        runSearch(w, 1)
                    }.apply {
                        textSize = 12f
                        setPadding(dp(10), dp(4), dp(10), dp(4))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { marginEnd = dp(6) }
                    })
                }
                suggestionStrip.visibility = View.VISIBLE
            }
        }
    }

    internal fun runSearch(keyword: String, page: Int) {
        if (destroyed) return
        val kw = keyword.trim()
        if (kw.length !in 1..80) {
            Toast.makeText(activity, "请输入 1 至 80 字关键词", Toast.LENGTH_SHORT).show()
            return
        }
        if (page !in 1..100 || page > 1 && (loading || kw != searchKeyword || page != searchPage + 1)) return
        invalidateRequest()
        hideKeyboard()
        val seq = theaterRequestSeq
        mode = Mode.SEARCH
        searchKeyword = kw
        restartSearch = false
        if (page == 1) {
            expandedGroupKeys.clear()
            searchItems = emptyList()
            searchHeats.clear()
            searchPage = 0
            searchHasMore = false
        }
        if (page == 1) {
            groups = emptyList()
            body = emptyList()
            adapter.submitList(null)
        }
        renderModeBar()
        // 只缓存首页，后续页必须逐页推进 Core 当前关键词的搜索游标。
        if (page == 1) {
            val cached = searchCache[kw]
            if (cached != null && SystemClock.elapsedRealtime() - cached.savedAtMs <= 90_000L) {
                finishSearch(seq, kw, page, Result.success(cached.page))
                return
            }
            searchCache.remove(kw)
        }
        loading = true
        statusMessage = if (page == 1) "正在全网检索「$kw」…" else "正在加载第 $page 页…"
        if (page == 1) renderContent() else publish()
        val scope = RequestScope().also { activeScope = it }
        loadExecutor.execute {
            val result = runCatching { scope.run { searchSource(kw, page) } }
            main.post {
                if (finishSearch(seq, kw, page, result) && page == 1) {
                    result.onSuccess { searchCache[kw] = CachedSearch(it, SystemClock.elapsedRealtime()) }
                }
            }
        }
    }

    private fun finishSearch(seq: Long, kw: String, page: Int, result: Result<CatalogPage>): Boolean {
        if (seq != theaterRequestSeq || mode != Mode.SEARCH || kw != searchKeyword || page != searchPage + 1) return false
        loading = false
        result.onSuccess {
            searchPage = page
            searchHeats.putAll(it.heats)
            searchItems = (searchItems + it.items).distinctBy { s -> s.id }
            searchHasMore = it.hasMore && page < 100
            statusMessage = if (searchItems.isEmpty()) "未找到与「$kw」相关的短剧" else ""
            renderContent()
        }.onFailure {
            failed = true
            restartSearch = it is com.hongguotv.core.SearchSessionExpiredException
            if (restartSearch) searchCache.clear()
            statusMessage = if (restartSearch) "搜索结果已过期，点击从第一页恢复" else "第 $page 页加载失败，点击重试"
            publish()
        }
        return true
    }

    private fun loadDiscovery(reset: Boolean) {
        if (loading && !reset) return
        invalidateRequest()
        val seq = theaterRequestSeq
        loading = true
        if (reset) {
            discoveryCursor = null
            discoveryItems = emptyList()
            discoveryHeats.clear()
        }
        val selection = discoverySelection
        val cursor = discoveryCursor
        statusMessage = if (discoveryItems.isEmpty()) "正在加载精彩片库…" else ""
        if (reset) renderContent() else publish()
        if (loadExecutor.isShutdown) return
        val scope = RequestScope().also { activeScope = it }
        loadExecutor.execute {
            runCatching {
                scope.run { runtime.repository.filteredDiscovery(selection, cursor) }
            }.onSuccess { page ->
                val clean = page.items
                main.post {
                    if (seq != theaterRequestSeq) return@post
                    loading = false
                    if (page.groups.isNotEmpty()) discoveryGroups = page.groups
                    discoveryHeats.putAll(page.heats)
                    discoveryItems = (if (reset) clean else discoveryItems + clean).distinctBy { it.id }
                    discoveryCursor = page.next
                    statusMessage = if (discoveryItems.isEmpty()) "该筛选条件下暂无作品" else ""
                    renderContent()
                }
            }.onFailure {
                main.post {
                    if (seq != theaterRequestSeq) return@post
                    loading = false
                    failed = true
                    statusMessage = "加载失败，点击重试"
                    renderContent()
                }
            }
        }
    }

    internal fun loadRanking(board: RankBoard) {
        if (destroyed) return
        invalidateRequest()
        val seq = theaterRequestSeq
        mode = Mode.RANKING
        loading = true
        if (rankBoard != board) adapter.submitList(null)
        rankBoard = board
        rankTopic = ""
        statusMessage = "正在加载${board.label}榜单…"
        renderContent()
        val scope = RequestScope().also { activeScope = it }
        loadExecutor.execute {
            val result = runCatching { scope.run { rankSource(board) }.also { check(it.board == board) } }
            main.post {
                if (seq != theaterRequestSeq || mode != Mode.RANKING || board != rankBoard) return@post
                loading = false
                result.onSuccess {
                    rankings[board] = it
                    if (board == RankBoard.ALL) runtime.hotRankPositions.putAll(it.ranking.positions)
                    statusMessage = ""
                }.onFailure {
                    failed = true
                    statusMessage = "${board.label}榜加载失败，点击重试"
                }
                renderContent()
            }
        }
    }

    // 只把不可变输入交给整理线程。展开、收起和加载提示不触发标题解析及排序。
    private fun renderContent() {
        if (destroyed) return
        val seq = ++renderSeq
        sorting?.cancel(false)
        val source = mode
        val input = when (source) {
            Mode.SEARCH -> searchItems
            Mode.DISCOVERY -> discoveryItems
            Mode.RANKING -> emptyList()
        }
        val heats = when (source) {
            Mode.SEARCH -> searchHeats.toMap()
            Mode.DISCOVERY -> discoveryHeats.toMap()
            Mode.RANKING -> emptyMap()
        }
        val query = searchKeyword
        val rank = rankSnapshot
        val topic = rankTopic
        if (renderedMode != source || input.isEmpty()) {
            body = emptyList()
            groups = emptyList()
            topics = emptyList()
            if (renderedMode != source) {
                adapter.submitList(null)
                renderedMode = source
                configureLayout()
            }
            publish()
        }
        if (input.isEmpty() && (source != Mode.RANKING || rank == null)) return
        sorting = organizer.submit {
            val hidden = runtime.prefs.hiddenIds()
            val organized = if (source == Mode.RANKING) emptyList() else MobileSeriesOrganizer.organizeGroups(
                input.filterNot { it.id in hidden }, heats, runtime.hotRankPositions,
                if (source == Mode.SEARCH) query else "",
            )
            val choices = if (source == Mode.RANKING) rank?.topics.orEmpty().take(12) else emptyList()
            val rows = when (source) {
                Mode.RANKING -> rank?.filtered(topic).orEmpty().filterNot { it.id in hidden }.mapIndexed { i, s ->
                    val pos = rank?.ranking?.positions?.get(s.id)
                    TheaterRow.RankCard(s, pos?.rank ?: (i + 1), pos?.heat.orEmpty(), pos?.metrics.orEmpty())
                }
                Mode.DISCOVERY -> organized.flatMap { it.seasons }.map { entry ->
                    val s = entry.series
                    val heat = entry.heatLabel.takeIf { SeriesHeat(entry.heatScore, it).isDisplayablePopularity() }
                    TheaterRow.PosterTile(s, heat ?: s.badge.ifBlank { s.tags.substringBefore(" · ") })
                }
                Mode.SEARCH -> emptyList()
            }
            main.post {
                if (destroyed || seq != renderSeq || mode != source) return@post
                groups = organized
                body = rows
                topics = choices
                publish()
            }
        }
    }

    private fun publish() {
        if (destroyed) return
        val rows = mutableListOf<TheaterRow>()
        if (mode == Mode.RANKING || mode == Mode.DISCOVERY && discoveryGroups.isNotEmpty()) {
            rows += TheaterRow.FilterHeader(discoveryGroups, discoverySelection, filtersExpanded,
                if (mode == Mode.RANKING) rankBoard else null, topics, rankTopic)
        }
        if (mode == Mode.SEARCH && groups.isNotEmpty()) {
            rows += TheaterRow.Notice(if (groupedSearchMode) "按热度排序 · 同系列按季序归并" else "平铺浏览 · 按热度与季序排列", groupedSearchMode)
            for (group in groups) {
                if (groupedSearchMode && group.seasons.size > 1) {
                    val expanded = group.franchiseKey in expandedGroupKeys
                    rows += TheaterRow.GroupCard(group, expanded)
                    if (!expanded) continue
                }
                for (season in group.seasons) {
                    rows += TheaterRow.SearchFlatCard(season.series, season.heatLabel,
                        listOf(season.seasonLabel, season.seasonSubtitle).filter { it.isNotBlank() }.joinToString(" · "))
                }
            }
        } else rows.addAll(body)
        val more = when (mode) {
            Mode.SEARCH -> searchHasMore
            Mode.DISCOVERY -> discoveryCursor != null
            Mode.RANKING -> false
        }
        if (loading || more || statusMessage.isNotEmpty() || failed || rows.none { it !is TheaterRow.FilterHeader }) {
            val message = statusMessage.ifEmpty { if (!more && !loading) "暂无可显示的作品" else "" }
            rows += TheaterRow.Footer(loading, more || failed, message)
        }
        adapter.submitList(rows)
    }

    private fun configureLayout() {
        if (mode != Mode.DISCOVERY) {
            recyclerView.layoutManager = LinearLayoutManager(activity)
            return
        }
        val grid = GridLayoutManager(activity, cols)
        grid.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) =
                if (currentRows.getOrNull(position) is TheaterRow.PosterTile) 1 else grid.spanCount
        }
        recyclerView.layoutManager = grid
    }

    private fun dp(n: Int) = MobileStyle.dp(activity, n)

    private fun label() = TextView(activity).apply {
        textSize = 12.5f
        gravity = Gravity.CENTER
        setTextColor(MobileStyle.textSecondary)
        setPadding(dp(10), dp(6), dp(10), dp(6))
    }

    private abstract inner class RowHolder(view: View) : RecyclerView.ViewHolder(view) {
        init { view.layoutParams = RecyclerView.LayoutParams(-1, -2).apply { bottomMargin = dp(8) } }
        abstract fun bind(row: TheaterRow)
        open fun recycle() = Unit
    }

    private inner class TileHolder(val tile: MobilePoster) : RowHolder(tile) {
        private var item: Series? = null
        init {
            tile.setOnClickListener { item?.let { runtime.openPlayer(activity, it) } }
            tile.setOnLongClickListener { item?.let(::showSeriesMenu); true }
        }
        override fun bind(row: TheaterRow) {
            row as TheaterRow.PosterTile
            item = row.series
            tile.bind(runtime, row.series, null, row.bottomMeta)
        }
        override fun recycle() {
            item = null
            runtime.images.clear(tile.cover)
        }
    }

    private inner class ActionHolder(val line: TextView) : RowHolder(line) {
        private var item: TheaterRow? = null
        init {
            line.setOnClickListener {
                when (val value = item) {
                    is TheaterRow.Notice -> {
                        groupedSearchMode = !groupedSearchMode
                        publish()
                    }
                    is TheaterRow.Footer -> if (!loading && value.canLoadMore) when (mode) {
                        Mode.SEARCH -> runSearch(searchKeyword, if (restartSearch) 1 else searchPage + 1)
                        Mode.RANKING -> loadRanking(rankBoard)
                        Mode.DISCOVERY -> loadDiscovery(discoveryCursor == null)
                    }
                    else -> Unit
                }
            }
        }
        override fun bind(row: TheaterRow) {
            item = row
            line.text = when (row) {
                is TheaterRow.Notice -> row.text + if (row.grouped) "   切换平铺" else "   系列聚合"
                is TheaterRow.Footer -> row.emptyOrError.ifBlank { if (row.loading) "正在加载更多…" else "加载更多短剧" }
                else -> ""
            }
        }
    }

    private inner class SeasonHolder(val pill: TextView) : RecyclerView.ViewHolder(pill) {
        var series: Series? = null
        init {
            pill.layoutParams = RecyclerView.LayoutParams(-2, -2).apply { marginEnd = dp(6) }
            pill.setOnClickListener { series?.let { runtime.openPlayer(activity, it) } }
            pill.setOnLongClickListener { series?.let(::showSeriesMenu); true }
        }
    }

    private inner class Seasons : RecyclerView.Adapter<SeasonHolder>() {
        var group: MobileSeriesOrganizer.SeriesGroup? = null
        override fun getItemCount() = group?.seasons?.size ?: 0
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = SeasonHolder(label())
        override fun onBindViewHolder(holder: SeasonHolder, position: Int) {
            val current = requireNotNull(group)
            val entry = current.seasons[position]
            holder.series = entry.series
            holder.pill.text = listOf(entry.seasonLabel.ifBlank { entry.series.title.take(8) },
                entry.seasonSubtitle.take(6), entry.series.badge).filter { it.isNotBlank() }.joinToString(" · ")
            holder.pill.setTextColor(if (current.representative.id == entry.series.id) MobileStyle.accent else MobileStyle.textPrimary)
        }
    }

    private inner class MediaHolder(val box: LinearLayout, grouped: Boolean) : RowHolder(box) {
        private val card = MobileMediaCard(activity)
        private val seasons = if (grouped) Seasons() else null
        private val strip = if (grouped) RecyclerView(activity) else null
        private val expand = if (grouped) label() else null
        private var item: Series? = null
        init {
            box.orientation = LinearLayout.VERTICAL
            box.addView(card, LinearLayout.LayoutParams(-1, -2))
            card.setOnClickListener { item?.let { runtime.openPlayer(activity, it) } }
            card.primary.setOnClickListener { card.performClick() }
            card.setOnLongClickListener { item?.let(::showSeriesMenu); true }
            if (strip != null && expand != null) {
                strip.layoutManager = LinearLayoutManager(activity, RecyclerView.HORIZONTAL, false)
                strip.adapter = seasons
                strip.itemAnimator = null
                box.addView(strip, LinearLayout.LayoutParams(-1, dp(42)))
                box.addView(expand, LinearLayout.LayoutParams(-1, -2))
                expand.setOnClickListener {
                    val key = seasons?.group?.franchiseKey ?: return@setOnClickListener
                    if (!expandedGroupKeys.add(key)) expandedGroupKeys.remove(key)
                    publish()
                }
            }
        }

        override fun bind(row: TheaterRow) {
            val s = when (row) {
                is TheaterRow.GroupCard -> row.group.representative
                is TheaterRow.RankCard -> row.series
                is TheaterRow.SearchFlatCard -> row.series
                else -> return
            }
            item = s
            val status = when (row) {
                is TheaterRow.GroupCard -> listOf("共 ${row.group.seasons.size} 季", row.group.groupHeatLabel)
                is TheaterRow.RankCard -> listOf("TOP ${row.rank}", row.heatText, row.metricsText)
                is TheaterRow.SearchFlatCard -> listOf(row.seasonBadge, row.heatLabel)
                else -> emptyList()
            }
            val detail = listOf(s.tags, s.badge, s.description).filter { it.isNotBlank() }.joinToString(" · ")
            card.bind(runtime, s, detail, status.filter { it.isNotBlank() }.joinToString(" · "), "立即观看")
            if (row is TheaterRow.GroupCard && seasons != null) {
                card.title.text = row.group.displayTitle
                if (seasons.group != row.group) {
                    val previous = seasons.itemCount
                    seasons.group = row.group
                    seasons.notifyItemRangeRemoved(0, previous)
                    seasons.notifyItemRangeInserted(0, seasons.itemCount)
                    strip?.scrollToPosition(row.group.seasons.indexOfFirst { it.series.id == s.id }.coerceAtLeast(0))
                }
                expand?.text = if (row.expanded) "收起各季详情 ▴" else "展开查看各季详情 ▾"
            }
        }
        override fun recycle() {
            item = null
            runtime.images.clear(card.cover)
        }
    }

    // 筛选栏复用行和标签，仅当新增选项超出原有数量时扩容。
    private inner class FilterHolder(val box: LinearLayout) : RowHolder(box) {
        private val toggle = label()
        private val bars = List(4) { index ->
            val scroll = HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false }
            val row = LinearLayout(activity)
            scroll.addView(row)
            val bar = LinearLayout(activity)
            bar.addView(scroll, LinearLayout.LayoutParams(0, -2, 1f))
            if (index == 0) bar.addView(toggle)
            box.addView(bar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(5) })
            row
        }
        init {
            box.orientation = LinearLayout.VERTICAL
            toggle.setOnClickListener { filtersExpanded = !filtersExpanded; publish() }
        }

        private fun options(index: Int, key: String, labels: List<String>, selected: Int, choose: (Int) -> Unit) {
            val row = bars[index]
            val scroll = row.parent as HorizontalScrollView
            (scroll.parent as View).visibility = View.VISIBLE
            if (scroll.tag != key) {
                scroll.tag = key
                scroll.scrollTo(filterScrollX[key] ?: 0, 0)
                scroll.setOnScrollChangeListener { _, x, _, _, _ -> filterScrollX[key] = x }
            }
            while (row.childCount < labels.size) row.addView(label().apply {
                isSingleLine = true
                background = MobileStyle.roundedBg(MobileStyle.bgCard, 14, activity)
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
            repeat(row.childCount) { i ->
                val chip = row.getChildAt(i) as TextView
                chip.visibility = if (i in labels.indices) View.VISIBLE else View.GONE
                chip.text = labels.getOrNull(i)
                chip.setTextColor(if (i == selected) MobileStyle.accent else MobileStyle.textSecondary)
                chip.setOnClickListener { hideKeyboard(); choose(i) }
            }
        }

        override fun bind(row: TheaterRow) {
            row as TheaterRow.FilterHeader
            repeat(box.childCount) { box.getChildAt(it).visibility = View.GONE }
            toggle.visibility = if (row.board == null && row.groups.size > 2) View.VISIBLE else View.GONE
            toggle.text = if (row.expanded) "收起 ▴" else "筛选 ▾"
            if (row.board != null) {
                options(0, "board", RankBoard.entries.map { it.label }, row.board.ordinal) { loadRanking(RankBoard.entries[it]) }
                if (row.topics.isNotEmpty()) {
                    options(1, "topic", listOf("全部题材") + row.topics, row.topics.indexOf(row.topic) + 1) {
                        rankTopic = row.topics.getOrNull(it - 1).orEmpty()
                        renderContent()
                    }
                }
            } else {
                row.groups.take(if (row.expanded) 4 else 2).forEachIndexed { i, group ->
                    val opts = group.options.take(14)
                    val selected = opts.indexOfFirst { it.id == row.selection.values[group.type].orEmpty() }
                    options(i, group.type, opts.map { it.label }, selected) {
                        discoverySelection = discoverySelection.choose(group.type, if (it == selected) "" else opts[it].id)
                        loadDiscovery(true)
                    }
                }
            }
        }
    }

    private class RowDiff : DiffUtil.ItemCallback<TheaterRow>() {
        private fun key(row: TheaterRow): String = when (row) {
            is TheaterRow.GroupCard -> row.group.franchiseKey
            is TheaterRow.PosterTile -> row.series.id
            is TheaterRow.SearchFlatCard -> row.series.id
            is TheaterRow.RankCard -> row.series.id
            else -> ""
        }
        override fun areItemsTheSame(a: TheaterRow, b: TheaterRow) = a.javaClass == b.javaClass && key(a) == key(b)
        override fun areContentsTheSame(a: TheaterRow, b: TheaterRow) = a == b
    }

    private inner class TheaterAdapter : ListAdapter<TheaterRow, RowHolder>(RowDiff()) {
        override fun getItemViewType(position: Int) = when (getItem(position)) {
            is TheaterRow.Notice -> 0
            is TheaterRow.GroupCard -> 1
            is TheaterRow.SearchFlatCard -> 2
            is TheaterRow.RankCard -> 3
            is TheaterRow.PosterTile -> 4
            is TheaterRow.Footer -> 5
            is TheaterRow.FilterHeader -> 6
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder = when (viewType) {
            4 -> TileHolder(MobilePoster(activity))
            6 -> FilterHolder(LinearLayout(activity))
            1, 2, 3 -> MediaHolder(LinearLayout(activity), viewType == 1)
            else -> ActionHolder(label())
        }
        override fun onBindViewHolder(holder: RowHolder, position: Int) = holder.bind(getItem(position))
        override fun onViewRecycled(holder: RowHolder) = holder.recycle()
    }

    private fun showSeriesMenu(series: Series) {
        val actions = arrayOf("立即播放", "查看出品方更多作品", "加入/取消追剧", "投屏到局域网电视", "隐藏此剧")
        cancelAction()
        dialog = MobileStyle.showDialog(
            MobileStyle.dialogBuilder(activity)
                .setTitle(series.title)
                .setItems(actions) { _, which ->
                    when (which) {
                        0 -> runtime.openPlayer(activity, series)
                        1 -> showProducerWorks(series)
                        2 -> runtime.account.toggleFavorite(series) { _, msg ->
                            if (root.isShown && !destroyed) Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                        }
                        3 -> castToTv(series)
                        4 -> {
                            runtime.prefs.hideSeries(series)
                            Toast.makeText(activity, "已隐藏《${series.title}》", Toast.LENGTH_SHORT).show()
                            renderContent()
                        }
                    }
                }
                .setNegativeButton("取消", null),
        )
    }

    private fun showProducerWorks(series: Series) {
        Toast.makeText(activity, "正在查询出品方…", Toast.LENGTH_SHORT).show()
        val scope = RequestScope().also { actionScope = it }
        loadExecutor.execute {
            val result = runCatching { scope.run {
                val p = runtime.repository.producer(series.id) ?: error("暂无出品方信息")
                p to runtime.repository.relatedProducerWorks(p, series)
            } }
            main.post {
                if (!canPresent(scope)) return@post
                result.onSuccess { (producer, works) ->
                    if (works.isEmpty()) {
                        Toast.makeText(activity, "出品方「${producer.name}」暂无更多短剧", Toast.LENGTH_SHORT).show()
                    } else {
                        val names = works.map { it.title }.toTypedArray()
                        dialog = MobileStyle.showDialog(
                            MobileStyle.dialogBuilder(activity)
                                .setTitle("出品方：${producer.name}")
                                .setItems(names) { _, idx -> runtime.openPlayer(activity, works[idx]) }
                                .setNegativeButton("关闭", null),
                        )
                    }
                }.onFailure { err ->
                    Toast.makeText(activity, err.message ?: "查询失败", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun castToTv(series: Series) {
        val url = runtime.prefs.tvConsoleUrl
        if (url.isBlank()) {
            Toast.makeText(activity, "请先在「我的」页面配置电视端控制台地址", Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(activity, "正在投屏到电视…", Toast.LENGTH_SHORT).show()
        val scope = RequestScope().also { actionScope = it }
        loadExecutor.execute {
            val message = runCatching { scope.run { runtime.castClient.castSeriesToTv(url, series) } }
                .getOrElse { it.message ?: "投屏失败" }
            main.post { if (canPresent(scope)) Toast.makeText(activity, message, Toast.LENGTH_LONG).show() }
        }
    }

    private fun canPresent(scope: RequestScope) = scope === actionScope && !destroyed && root.isShown &&
        !activity.isDestroyed && !activity.isFinishing

    fun destroy() {
        destroyed = true
        invalidateRequest()
        pause()
        main.removeCallbacksAndMessages(null)
        if (::recyclerView.isInitialized) recyclerView.adapter = null
        suggestionExecutor.shutdownNow()
        organizer.shutdownNow()
        loadExecutor.shutdownNow()
    }
}
