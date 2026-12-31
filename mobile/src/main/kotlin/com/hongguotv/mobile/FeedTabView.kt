// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.hongguotv.core.CatalogPage
import com.hongguotv.core.DramaCategory
import com.hongguotv.core.DramaFeedState
import com.hongguotv.core.PlaybackDeviceSession
import com.hongguotv.core.RecommendationFeed
import com.hongguotv.core.Series
import java.util.concurrent.Executors

/**
 * 「随心看」Tab：抖音级丝滑竖屏 ViewPager2 短剧刷屏体验：
 * - `ViewPager2(ORIENTATION_VERTICAL)` + `offscreenPageLimit = 1` 原生阻尼与惯性吸附
 * - 相邻页由 ViewPager2 管理，不额外排队预热
 * - 单击海报或底部红果渐变按钮秒进正片（附带 `firstEpisodeId` 并发预开播），双击弹出点赞追剧红心动画
 */
internal class FeedTabView(
    private val activity: Activity,
    private val runtime: MobileRuntime,
) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hg-mobile-feed").apply { isDaemon = true }
    }
    private val state = DramaFeedState()
    private val root = FrameLayout(activity).apply {
        setBackgroundColor(Color.BLACK)
    }

    internal lateinit var viewPager: ViewPager2
        private set
    private lateinit var sourceRow: LinearLayout
    private lateinit var emptyOverlay: LinearLayout
    private lateinit var emptyText: TextView
    private lateinit var reloadBtn: TextView

    private val displayedItems = mutableListOf<Series>()
    private val pagerAdapter = FeedPagerAdapter()
    private var loading = false
    private var lastError: String? = null
    private var feedRequestSeq = 0L
    private var suppressPageCallback = false

    private var active = false
    private var destroyed = false
    private var request: com.hongguotv.core.RequestScope? = null
    private lateinit var pageCallback: ViewPager2.OnPageChangeCallback
    private var owner = runtime.account.credentials
    private var hidden = emptySet<String>()
    private var fillBudget = 2

    fun view(): FrameLayout {
        if (root.childCount == 0) buildUi()
        resume()
        return root
    }

    fun resume() {
        if (active || destroyed || !::viewPager.isInitialized) return
        active = true
        if (state.items.isNotEmpty()) hidden = runtime.prefs.hiddenIds()
        viewPager.adapter = pagerAdapter
        refreshUi()
        syncAdapterToState(false)
        if (!loading && state.hasMore && displayedItems.size - viewPager.currentItem < 4) loadNextPage(false)
    }

    private fun cancelPage() {
        feedRequestSeq++
        request?.cancel()
        request = null
        loading = false
    }

    fun pause() {
        active = false
        cancelPage()
        if (::viewPager.isInitialized) viewPager.adapter = null
        main.removeCallbacksAndMessages(null)
    }

    fun refreshUi() {
        if (!active) return
        if (owner !== runtime.account.credentials) {
            owner = runtime.account.credentials
            cancelPage()
            state.refresh(resetRecommendations = true, restartCurrentSource = true)
            syncAdapterToState(true)
            loadNextPage(true)
        } else if (displayedItems.isNotEmpty()) {
            pagerAdapter.notifyItemRangeChanged(0, displayedItems.size, "favorite")
        }
    }

    private fun buildUi() {
        val dp = { v: Int -> MobileStyle.dp(activity, v) }

        viewPager = ViewPager2(activity).apply {
            orientation = ViewPager2.ORIENTATION_VERTICAL
            offscreenPageLimit = 1
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            (getChildAt(0) as? RecyclerView)?.apply {
                overScrollMode = View.OVER_SCROLL_ALWAYS
                setItemViewCacheSize(0)
                itemAnimator = null
            }
            pageCallback = object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) {
                    if (!active || suppressPageCallback || position !in displayedItems.indices) return
                    val raw = state.items.indexOfFirst { it.id == displayedItems[position].id }
                    if (raw >= 0) state.move(raw - state.index)
                    if (position >= displayedItems.size - 4 && state.hasMore && !loading) loadNextPage(false)
                }
            }
            registerOnPageChangeCallback(pageCallback)
        }
        root.addView(viewPager)

        // 空状态与加载指示层
        emptyOverlay = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }
        emptyText = TextView(activity).apply {
            text = "正在为您挑选精彩短剧…"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(MobileStyle.overlayTextSecondary)
        }
        reloadBtn = MobileStyle.button(activity, "重新加载", primary = true) {
            fillBudget = 2
            if (!state.hasMore) state.refresh(restartCurrentSource = true)
            loadNextPage(reset = false)
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(14) }
        }
        emptyOverlay.addView(emptyText)
        emptyOverlay.addView(reloadBtn)
        root.addView(emptyOverlay)

        // 顶部渐变 + 悬浮频道栏（自动避开系统状态栏）
        val topHeaderWrap = FrameLayout(activity).apply {
            background = MobileStyle.gradientBg(0xC0000000.toInt(), Color.TRANSPARENT)
            MobileStyle.applySystemBarInsets(this, applyTop = true, applyLeft = true, applyRight = true)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            )
        }
        sourceRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(14), dp(14))
        }
        topHeaderWrap.addView(sourceRow)
        root.addView(topHeaderWrap)

        renderSourceTabs()
        syncEmptyOverlay()
    }

    private fun renderSourceTabs() {
        val dp = { v: Int -> MobileStyle.dp(activity, v) }
        sourceRow.removeAllViews()

        fun addTab(label: String, selected: Boolean, action: () -> Unit) {
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(8), dp(4), dp(8), dp(4))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(10) }
                setOnClickListener {
                    action()
                    renderSourceTabs()
                }
            }
            col.addView(TextView(activity).apply {
                text = label
                textSize = if (selected) 17f else 15.5f
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                isSingleLine = true
                maxLines = 1
                ellipsize = null
                setTextColor(if (selected) Color.WHITE else 0xB3FFFFFF.toInt())
                setShadowLayer(4f, 0f, 1f, 0x99000000.toInt())
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            })
            col.addView(View(activity).apply {
                background = MobileStyle.coralGradientBg(2, activity)
                visibility = if (selected) View.VISIBLE else View.INVISIBLE
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(3)).apply { topMargin = dp(4) }
            })
            sourceRow.addView(col)
        }

        fun switch(category: DramaCategory?) {
            cancelPage()
            fillBudget = 2
            if (category == null) state.recommend() else state.select(category)
            syncAdapterToState(false)
            if (displayedItems.isEmpty() && state.hasMore) loadNextPage(false)
        }
        addTab("推荐", state.recommendation) { switch(null) }
        addTab("真人", !state.recommendation && state.category == DramaCategory.REAL) { switch(DramaCategory.REAL) }
        addTab("漫剧", !state.recommendation && state.category == DramaCategory.COMIC) { switch(DramaCategory.COMIC) }

        sourceRow.addView(View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })

        val refreshBtn = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = MobileStyle.roundedBg(0x4D000000, 16, activity, 0x26FFFFFF)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener {
                state.refresh(resetRecommendations = false, restartCurrentSource = true)
                syncAdapterToState(forceRefresh = true)
                loadNextPage(reset = true)
            }
        }
        refreshBtn.addView(ImageView(activity).apply {
            setImageDrawable(MobileIcons.drawable(activity, MobileIcons.Kind.REFRESH, 14, Color.WHITE))
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(4) }
        })
        refreshBtn.addView(TextView(activity).apply {
            text = "换一批"
            textSize = 12f
            isSingleLine = true
            setTextColor(Color.WHITE)
        })
        sourceRow.addView(refreshBtn)
    }

    private fun loadNextPage(reset: Boolean) {
        if (!active || (loading && !reset)) return
        if (reset) {
            cancelPage()
            fillBudget = 2
        }
        val scope = com.hongguotv.core.RequestScope().also { request = it }
        val creds = runtime.account.credentials
        val seq = ++feedRequestSeq
        loading = true
        lastError = null
        syncEmptyOverlay()
        val requestPage = if (reset) 1 else state.page + 1
        val cursor = state.recommendationCursor
        val category = if (state.recommendation) null else state.category
        if (worker.isShutdown) return
        worker.execute {
            runCatching {
                scope.run { RecommendationFeed(
                    runtime.feedHttp,
                    creds,
                    cursor,
                    category,
                    PlaybackDeviceSession.shared,
                ).page(requestPage) }
            }.onSuccess { page ->
                val initialHidden = if (requestPage == 1) runtime.prefs.hiddenIds() else null
                main.post {
                    if (!active || seq != feedRequestSeq || requestPage != state.page + 1) return@post
                    loading = false
                    if (initialHidden != null) hidden = initialHidden
                    runtime.trialHints.putAll(page.trialHints.filterKeys { it !in hidden })
                    if (appendAndNeedsFill(page, requestPage)) loadNextPage(false)
                }
            }.onFailure { err ->
                main.post {
                    if (seq != feedRequestSeq) return@post
                    loading = false
                    lastError = err.message ?: "加载失败"
                    syncEmptyOverlay()
                }
            }
        }
    }

    internal fun appendAndNeedsFill(page: CatalogPage, requestPage: Int): Boolean {
        // 滑动窗口会淘汰头部作品，按追加前的原始 ID 判断本页是否带来可展示内容。
        val existing = state.items.mapTo(hashSetOf()) { it.id }
        val added = page.items.any { it.id !in existing && it.id !in hidden }
        state.append(page, requestPage)
        if (added) fillBudget = 2
        syncAdapterToState(false)
        if (added || !state.hasMore || loading || fillBudget == 0) return false
        fillBudget--
        return true
    }

    private fun syncAdapterToState(forceRefresh: Boolean) {
        val next = state.items.filterNot { it.id in hidden }
        val anchor = state.current?.id
        val index = next.indexOfFirst { it.id == anchor }.takeIf { it >= 0 }
            ?: viewPager.currentItem.coerceAtMost(next.lastIndex)
        suppressPageCallback = true
        if (forceRefresh || displayedItems != next) {
            val previous = displayedItems.toList()
            val diff = androidx.recyclerview.widget.DiffUtil.calculateDiff(object : androidx.recyclerview.widget.DiffUtil.Callback() {
                override fun getOldListSize() = previous.size
                override fun getNewListSize() = next.size
                override fun areItemsTheSame(i: Int, j: Int) = previous[i].id == next[j].id
                override fun areContentsTheSame(i: Int, j: Int) = previous[i] == next[j]
            }, false)
            displayedItems.clear()
            displayedItems.addAll(next)
            diff.dispatchUpdatesTo(pagerAdapter)
        }
        if (index >= 0) {
            state.move(state.items.indexOfFirst { it.id == next[index].id } - state.index)
            if (viewPager.currentItem != index) viewPager.setCurrentItem(index, false)
        }
        suppressPageCallback = false
        syncEmptyOverlay()
    }

    private fun syncEmptyOverlay() {
        if (displayedItems.isNotEmpty()) {
            emptyOverlay.visibility = View.GONE
            return
        }
        emptyOverlay.visibility = View.VISIBLE
        emptyText.text = when {
            loading -> "正在为您挑选精彩短剧…"
            lastError != null -> "推荐加载失败：$lastError"
            else -> "暂无推荐内容"
        }
        reloadBtn.visibility = if (!loading) View.VISIBLE else View.GONE
    }

    internal fun hide(series: Series) {
        runtime.prefs.hideSeries(series)
        hidden = hidden + series.id
        runtime.trialHints.remove(series.id)
        syncAdapterToState(false)
        if (state.hasMore && displayedItems.size - viewPager.currentItem < 4) loadNextPage(false)
    }

    private fun openSeriesPlayer(series: Series, openEpisodes: Boolean = false) {
        val hint = runtime.trialHints[series.id]
        runtime.openPlayer(
            context = activity,
            series = series,
            openEpisodes = openEpisodes,
            firstEpisodeId = hint?.episodeId,
            episodeCount = hint?.episodeCount ?: 0,
        )
    }

    private inner class PageHolder(
        val container: FrameLayout,
        val posterView: ImageView,
        val heartPopView: ImageView,
        val avatarView: ImageView,
        val favIcon: ImageView,
        val favLabel: TextView,
        val metaRow: LinearLayout,
        val titleView: TextView,
        val descView: TextView,
        val ctaBox: LinearLayout,
        val centerPlay: FrameLayout,
        val epBtn: View,
        val hideBtn: View,
    ) : RecyclerView.ViewHolder(container) {
        var bound: Series? = null
        var down: Series? = null
        var like: (() -> Unit)? = null
        private val detector = GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean { down = bound; return true }
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (active && down === bound) bound?.let { openSeriesPlayer(it) }
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (active && down === bound) like?.invoke()
                return true
            }
        })
        init {
            posterView.setOnTouchListener { _, event -> detector.onTouchEvent(event) }
            val dp = { v: Int -> MobileStyle.dp(activity, v) }
            repeat(3) { idx ->
                metaRow.addView(TextView(activity).apply {
                    textSize = 11f
                    setTextColor(if (idx == 0) 0xFFFFD699.toInt() else 0xFFE6E9F2.toInt())
                    background = MobileStyle.roundedBg(0x66161923, 6, activity)
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                    layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) }
                })
            }
        }
    }

    private inner class FeedPagerAdapter : RecyclerView.Adapter<PageHolder>() {
        override fun onBindViewHolder(holder: PageHolder, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty() && holder.bound === displayedItems[position]) refreshFavUi(holder, displayedItems[position])
            else onBindViewHolder(holder, position)
        }

        private fun refreshFavUi(holder: PageHolder, current: Series) {
            val isFav = if (runtime.account.signedIn) runtime.account.isCloudFavorite(current.id)
            else runtime.prefs.isLocalFavorite(current.id)
            holder.favIcon.setImageDrawable(
                MobileIcons.drawable(
                    activity,
                    if (isFav) MobileIcons.Kind.HEART_FILLED else MobileIcons.Kind.HEART_OUTLINE,
                    22,
                    if (isFav) MobileStyle.accent else Color.WHITE,
                ),
            )
            holder.favLabel.text = if (isFav) "已追剧" else "追剧"
        }

        override fun getItemCount(): Int = displayedItems.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
            val dp = { v: Int -> MobileStyle.dp(activity, v) }
            val container = FrameLayout(activity).apply {
                setBackgroundColor(Color.BLACK)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            }
            val isTablet = activity.resources.configuration.smallestScreenWidthDp >= 600
            val posterView = ImageView(activity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = if (isTablet) {
                    FrameLayout.LayoutParams(dp(390), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER)
                } else {
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                }
            }
            container.addView(posterView)

            container.addView(View(activity).apply {
                background = MobileStyle.gradientBg(Color.TRANSPARENT, 0xEE07080C.toInt())
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(320),
                    Gravity.BOTTOM,
                )
            })

            val centerPlay = FrameLayout(activity).apply {
                background = MobileStyle.roundedBg(0x660B0D14, 34, activity, 0x4DFFFFFF)
                layoutParams = FrameLayout.LayoutParams(dp(66), dp(66), Gravity.CENTER)
            }
            centerPlay.addView(ImageView(activity).apply {
                setImageDrawable(MobileIcons.drawable(activity, MobileIcons.Kind.PLAY, 28, Color.WHITE))
                layoutParams = FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER)
            })
            container.addView(centerPlay)

            // 双击点赞心形动效层
            val heartPopView = ImageView(activity).apply {
                setImageDrawable(MobileIcons.drawable(activity, MobileIcons.Kind.HEART_FILLED, 76, MobileStyle.accent))
                visibility = View.GONE
                layoutParams = FrameLayout.LayoutParams(dp(84), dp(84), Gravity.CENTER)
            }
            container.addView(heartPopView)

            // 右侧抖音式悬浮互动栏
            val rail = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                MobileStyle.applySystemBarInsets(this, applyRight = true)
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.END,
                ).apply { setMargins(0, 0, dp(12), dp(22)) }
            }
            val avatarView = ImageView(activity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = MobileStyle.roundedBg(MobileStyle.overlayBgSurface, 22, activity, Color.WHITE, 1)
                clipToOutline = true
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { bottomMargin = dp(18) }
            }
            rail.addView(avatarView)

            val (favWrap, favIcon, favLabel) = createRailButton(MobileIcons.Kind.HEART_OUTLINE, Color.WHITE, "追剧")
            rail.addView(favWrap)
            val (epBtn, _, _) = createRailButton(MobileIcons.Kind.EPISODES, Color.WHITE, "选集")
            rail.addView(epBtn)
            val (hideBtn, _, _) = createRailButton(MobileIcons.Kind.CLOSE, 0xD9FFFFFF.toInt(), "不看")
            rail.addView(hideBtn)
            container.addView(rail)

            // 左下角剧目信息与品牌主按钮
            val bottomInfo = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                MobileStyle.applySystemBarInsets(this, applyLeft = true)
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM,
                ).apply { setMargins(dp(16), 0, dp(76), dp(18)) }
            }
            val metaRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            }
            val titleView = TextView(activity).apply {
                textSize = 20f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                setShadowLayer(6f, 0f, 2f, 0xCC000000.toInt())
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val descView = TextView(activity).apply {
                textSize = 13f
                setTextColor(0xCCEEF1F7.toInt())
                setShadowLayer(4f, 0f, 1f, 0xBB000000.toInt())
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(6)
                }
            }
            val ctaBox = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                background = MobileStyle.coralGradientBg(22, activity)
                setPadding(dp(18), dp(10), dp(18), dp(10))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(12)
                }
            }
            ctaBox.addView(ImageView(activity).apply {
                setImageDrawable(MobileIcons.drawable(activity, MobileIcons.Kind.PLAY, 16, Color.WHITE))
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(6) }
            })
            ctaBox.addView(TextView(activity).apply {
                text = "观看完整短剧"
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
            })
            bottomInfo.addView(metaRow)
            bottomInfo.addView(titleView)
            bottomInfo.addView(descView)
            bottomInfo.addView(ctaBox)
            container.addView(bottomInfo)

            return PageHolder(
                container = container,
                posterView = posterView,
                heartPopView = heartPopView,
                avatarView = avatarView,
                favIcon = favIcon,
                favLabel = favLabel,
                metaRow = metaRow,
                titleView = titleView,
                descView = descView,
                ctaBox = ctaBox,
                centerPlay = centerPlay,
                epBtn = epBtn,
                hideBtn = hideBtn,
            )
        }

        override fun onBindViewHolder(holder: PageHolder, position: Int) {
            val current = displayedItems[position]

            runtime.images.load(holder.posterView, current.cover, 720, 1280)
            runtime.images.load(holder.avatarView, current.cover, 140, 180)
            holder.heartPopView.animate().cancel()
            holder.heartPopView.visibility = View.GONE

            holder.titleView.text = current.title
            if (current.description.isNotBlank()) {
                holder.descView.visibility = View.VISIBLE
                holder.descView.text = current.description
            } else {
                holder.descView.visibility = View.GONE
            }

            holder.bound = current
            holder.down = null
            val metaParts = listOf(current.badge, current.tags)
                .flatMap { it.split("·") }
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
                .take(3)
            holder.metaRow.visibility = if (metaParts.isEmpty()) View.GONE else View.VISIBLE
            repeat(3) { i ->
                val chip = holder.metaRow.getChildAt(i) as TextView
                chip.text = metaParts.getOrNull(i)
                chip.visibility = if (i < metaParts.size) View.VISIBLE else View.GONE
            }


            refreshFavUi(holder, current)

            fun toggleFavWithAnim(forceAdd: Boolean) {
                val alreadyFav = if (runtime.account.signedIn) runtime.account.isCloudFavorite(current.id)
                else runtime.prefs.isLocalFavorite(current.id)
                if (forceAdd) {
                    holder.heartPopView.apply {
                        animate().cancel()
                        visibility = View.VISIBLE
                        scaleX = 0.5f
                        scaleY = 0.5f
                        alpha = 1f
                        animate().scaleX(1.25f).scaleY(1.25f).alpha(0f).setDuration(600L).withEndAction {
                            visibility = View.GONE
                        }.start()
                    }
                    if (alreadyFav) return
                }
                runtime.account.toggleFavorite(current) { _, msg ->
                    if (!active || holder.bound !== current) return@toggleFavorite
                    Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                    refreshFavUi(holder, current)
                }
            }

            holder.like = { toggleFavWithAnim(true) }
            holder.centerPlay.setOnClickListener { openSeriesPlayer(current) }
            holder.avatarView.setOnClickListener { openSeriesPlayer(current) }
            holder.ctaBox.setOnClickListener { openSeriesPlayer(current) }
            (holder.favIcon.parent?.parent as? View)?.setOnClickListener { toggleFavWithAnim(forceAdd = false) }
            holder.epBtn.setOnClickListener { openSeriesPlayer(current, openEpisodes = true) }
            holder.hideBtn.setOnClickListener {
                hide(current)
                Toast.makeText(activity, "已隐藏《${current.title}》", Toast.LENGTH_SHORT).show()
            }
        }

        override fun onViewRecycled(holder: PageHolder) {
            super.onViewRecycled(holder)
            holder.bound = null
            holder.down = null
            holder.like = null
            holder.centerPlay.setOnClickListener(null)
            holder.avatarView.setOnClickListener(null)
            holder.ctaBox.setOnClickListener(null)
            holder.epBtn.setOnClickListener(null)
            holder.hideBtn.setOnClickListener(null)
            (holder.favIcon.parent?.parent as? View)?.setOnClickListener(null)
            runtime.images.clear(holder.posterView)
            runtime.images.clear(holder.avatarView)
            holder.titleView.text = null
            holder.descView.text = null
            holder.heartPopView.animate().cancel()
            holder.heartPopView.visibility = View.GONE
        }
    }

    private fun createRailButton(
        iconKind: MobileIcons.Kind,
        tint: Int,
        label: String,
    ): Triple<LinearLayout, ImageView, TextView> {
        val dp = { v: Int -> MobileStyle.dp(activity, v) }
        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(16) }
        }
        val circle = FrameLayout(activity).apply {
            background = MobileStyle.roundedBg(MobileStyle.overlayPillFill, 22, activity, MobileStyle.overlayPillStroke)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        }
        val iv = ImageView(activity).apply {
            setImageDrawable(MobileIcons.drawable(activity, iconKind, 22, tint))
            layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
        }
        circle.addView(iv)
        val tv = TextView(activity).apply {
            text = label
            textSize = 12f
            setTextColor(Color.WHITE)
            setShadowLayer(4f, 0f, 1f, 0xCC000000.toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) }
        }
        wrap.addView(circle)
        wrap.addView(tv)
        return Triple(wrap, iv, tv)
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        pause()
        if (::viewPager.isInitialized) viewPager.unregisterOnPageChangeCallback(pageCallback)
        displayedItems.clear()
        worker.shutdownNow()
    }
}
