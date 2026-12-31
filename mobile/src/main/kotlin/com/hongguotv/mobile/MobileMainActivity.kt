// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat

/**
 * 安卓手机与平板端主入口（复刻哔哩哔哩安卓客户端设计系统）：
 * - 默认亮白双列卡片首页 + 一键深邃暗夜模式切换，支持 Edge-to-Edge 状态栏/导航栏亮暗自适应
 * - 手机端（<600dp）：底部四 Tab（首页 / 随心看 / 追剧 / 我的）配 B 站粉激活图标
 * - 平板端（>=600dp）：左侧导航栏 + 宽屏多列内容区
 */
class MobileMainActivity : Activity() {
    internal enum class NavTab(val label: String, val iconKind: MobileIcons.Kind) {
        THEATER("首页", MobileIcons.Kind.HOME),
        FEED("随心看", MobileIcons.Kind.FEED),
        LIBRARY("追剧", MobileIcons.Kind.LIBRARY),
        PROFILE("我的", MobileIcons.Kind.PROFILE),
    }

    private lateinit var runtime: MobileRuntime
    internal lateinit var updater: MobileAppUpdater
        private set
    private lateinit var feedTab: FeedTabView
    private lateinit var theaterTab: TheaterTabView
    private lateinit var libraryTab: LibraryTabView
    private lateinit var profileTab: ProfileTabView

    private lateinit var rootLayout: FrameLayout
    private lateinit var updateBanner: LinearLayout
    private lateinit var updateText: TextView
    private var dismissedUpdateBannerVersionCode = 0L
    private lateinit var bodyContainer: LinearLayout
    private lateinit var contentArea: LinearLayout
    private lateinit var navContainer: LinearLayout
    private lateinit var contentFrame: FrameLayout
    private var activeTab = NavTab.THEATER
    private var navState: List<Any>? = null
    private var resumed = false
    private val accountChanged: () -> Unit = {
        if (resumed) {
            renderNavItems()
            when (activeTab) {
                NavTab.FEED -> feedTab.refreshUi()
                NavTab.LIBRARY -> libraryTab.refreshUi()
                NavTab.PROFILE -> profileTab.refreshUi()
                NavTab.THEATER -> theaterTab.refreshHeader()
            }
        }
    }

    internal fun toggleThemeMode() {
        runtime.prefs.darkTheme = !runtime.prefs.darkTheme
        MobileStyle.isDark = runtime.prefs.darkTheme
        recreate()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("active_tab", activeTab.name)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runtime = MobileRuntime.get(this)
        MobileStyle.isDark = runtime.prefs.darkTheme
        savedInstanceState?.getString("active_tab")?.let { saved ->
            NavTab.entries.firstOrNull { it.name == saved }?.let { activeTab = it }
        }
        MobileStyle.setupEdgeToEdge(this, darkSurface = MobileStyle.isDark || activeTab == NavTab.FEED)
        updater = MobileAppUpdater(this)
        feedTab = FeedTabView(this, runtime)
        theaterTab = TheaterTabView(
            this,
            runtime,
            onOpenProfile = { selectTab(NavTab.PROFILE) },
            onToggleTheme = { toggleThemeMode() },
        )
        libraryTab = LibraryTabView(this, runtime)
        profileTab = ProfileTabView(this, runtime, updater, onToggleTheme = { toggleThemeMode() })

        buildShellLayout()
        setContentView(rootLayout)

        runtime.account.onChanged = accountChanged
        updater.onStateChanged = {
            renderUpdateBanner()
            if (activeTab == NavTab.PROFILE) profileTab.refreshUpdate()
        }
        updater.onUpdateFound = { update ->
            if (update.versionCode > runtime.prefs.promptedUpdateVersionCode) {
                runtime.prefs.promptedUpdateVersionCode = update.versionCode
                updater.showUpdateDialog(update)
            }
            renderUpdateBanner()
        }
        selectTab(activeTab)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        renderNavItems()
        if (activeTab == NavTab.FEED) feedTab.resume()
        updater.start()
        updater.onHostResume()
        if (activeTab == NavTab.THEATER) theaterTab.refreshHeader()
        if (activeTab == NavTab.LIBRARY) libraryTab.refreshUi()
        if (activeTab == NavTab.PROFILE) profileTab.refreshUi()
    }

    override fun onPause() {
        resumed = false
        pauseTab()
        super.onPause()
        updater.pause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        arrangeOrientationContainers()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (runtime.account.onChanged === accountChanged) runtime.account.onChanged = null
        libraryTab.destroy()
        updater.destroy()
        feedTab.destroy()
        theaterTab.destroy()
        profileTab.destroy()
    }

    internal fun isTabletLayout(): Boolean =
        resources.configuration.smallestScreenWidthDp >= 600

    internal fun currentTabName(): String = activeTab.name

    private fun buildShellLayout() {
        val dp = { v: Int -> MobileStyle.dp(this, v) }
        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(MobileStyle.bgPrimary)
        }

        bodyContainer = LinearLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        contentArea = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        navContainer = LinearLayout(this).apply {
            setBackgroundColor(if (MobileStyle.isDark || activeTab == NavTab.FEED) 0xFF14161D.toInt() else MobileStyle.bgCard)
        }
        contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

        // 无遮挡内联更新条：置于内容区底部与导航栏之间，绝不遮挡任何顶部标题或搜索栏
        updateBanner = LinearLayout(this).apply {
            visibility = View.GONE
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = MobileStyle.coralGradientBg(14, this@MobileMainActivity)
            setPadding(dp(12), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                setMargins(dp(12), dp(4), dp(12), dp(6))
            }
            setOnClickListener {
                updater.availableUpdate?.let { updater.showUpdateDialog(it) }
            }
        }
        updateText = TextView(this).apply {
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val dismissUpdateBtn = TextView(this).apply {
            text = "稍后"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(0xF2FFFFFF.toInt())
            background = MobileStyle.roundedBg(0x33000000, 10, this@MobileMainActivity)
            minimumHeight = dp(36)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener {
                dismissedUpdateBannerVersionCode = updater.availableUpdate?.versionCode ?: dismissedUpdateBannerVersionCode
                updateBanner.visibility = View.GONE
            }
        }
        updateBanner.addView(updateText)
        updateBanner.addView(dismissUpdateBtn)

        contentArea.addView(contentFrame)
        contentArea.addView(updateBanner)

        rootLayout.addView(bodyContainer)
        arrangeOrientationContainers()
    }

    private fun arrangeOrientationContainers() {
        val dp = { v: Int -> MobileStyle.dp(this, v) }
        val tablet = isTabletLayout()
        navState = null
        navContainer.setTag(R.id.tag_base_insets_padding, null)
        contentArea.setTag(R.id.tag_base_insets_padding, null)
        contentArea.setPadding(0, 0, 0, 0)
        MobileStyle.applySystemBarInsets(contentArea, applyBottom = tablet)
        bodyContainer.removeAllViews()
        if (tablet) {
            bodyContainer.orientation = LinearLayout.HORIZONTAL
            navContainer.orientation = LinearLayout.VERTICAL
            navContainer.layoutParams = LinearLayout.LayoutParams(dp(86), ViewGroup.LayoutParams.MATCH_PARENT)
            navContainer.setPadding(dp(8), dp(14), dp(8), dp(14))
            MobileStyle.applySystemBarInsets(navContainer, applyTop = true, applyBottom = true, applyLeft = true)
            contentArea.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            bodyContainer.addView(navContainer)
            bodyContainer.addView(View(this).apply {
                setBackgroundColor(MobileStyle.dividerColor)
                layoutParams = LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), ViewGroup.LayoutParams.MATCH_PARENT)
            })
            bodyContainer.addView(contentArea)
        } else {
            bodyContainer.orientation = LinearLayout.VERTICAL
            contentArea.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            navContainer.orientation = LinearLayout.HORIZONTAL
            navContainer.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            navContainer.setPadding(dp(4), dp(7), dp(4), dp(7))
            MobileStyle.applySystemBarInsets(navContainer, applyBottom = true, applyLeft = true, applyRight = true)
            bodyContainer.addView(contentArea)
            bodyContainer.addView(MobileStyle.divider(this))
            bodyContainer.addView(navContainer)
        }
        renderNavItems()
    }

    private fun renderNavItems() {
        val dp = { v: Int -> MobileStyle.dp(this, v) }
        val tablet = isTabletLayout()
        val hasReservationAlert = runtime.account.newlyOnlineIds.isNotEmpty()
        val hasUpdate = updater.availableUpdate != null

        val darkSurface = MobileStyle.isDark || activeTab == NavTab.FEED
        navContainer.setBackgroundColor(if (darkSurface) 0xFF14161D.toInt() else MobileStyle.bgCard)
        val state = listOf(activeTab, tablet, hasReservationAlert, hasUpdate, darkSurface)
        if (state == navState) return
        navState = state
        navContainer.removeAllViews()
        NavTab.entries.forEach { tab ->
            val selected = activeTab == tab
            val showDot = (tab == NavTab.LIBRARY && hasReservationAlert) || (tab == NavTab.PROFILE && hasUpdate)
            val tint = if (selected) MobileStyle.accent else if (darkSurface) 0xFF9EA5B8.toInt() else 0xFF61666D.toInt()

            val item = FrameLayout(this).apply {
                background = if (selected && tablet) MobileStyle.roundedBg(MobileStyle.accentSoft, 12, this@MobileMainActivity) else null
                setPadding(dp(4), dp(4), dp(4), dp(4))
                layoutParams = if (tablet) {
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(10)
                    }
                } else {
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                setOnClickListener { selectTab(tab) }
            }

            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            col.addView(ImageView(this).apply {
                setImageDrawable(MobileIcons.drawable(this@MobileMainActivity, tab.iconKind, 22, tint))
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
            })
            col.addView(TextView(this).apply {
                text = tab.label
                textSize = 11f
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                gravity = Gravity.CENTER
                setTextColor(if (selected) MobileStyle.accent else if (darkSurface) 0xFF9EA5B8.toInt() else 0xFF61666D.toInt())
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(3)
                }
            })
            item.addView(col)

            if (showDot) {
                item.addView(View(this).apply {
                    background = MobileStyle.roundedBg(MobileStyle.accent, 4, this@MobileMainActivity)
                    layoutParams = FrameLayout.LayoutParams(dp(7), dp(7), Gravity.TOP or Gravity.END).apply {
                        setMargins(0, dp(2), dp(14), 0)
                    }
                })
            }
            navContainer.addView(item)
        }
    }

    private fun renderUpdateBanner() {
        val latest = updater.availableUpdate
        if (latest != null && latest.versionCode != dismissedUpdateBannerVersionCode) {
            updateBanner.visibility = View.VISIBLE
            val message = "发现新版本 v${latest.versionName} · 点击升级"
            if (updateText.text != message) updateText.text = message
        } else {
            updateBanner.visibility = View.GONE
        }
        renderNavItems()
    }

    private fun pauseTab() {
        when (activeTab) {
            NavTab.FEED -> feedTab.pause()
            NavTab.THEATER -> theaterTab.pause()
            NavTab.LIBRARY -> libraryTab.pause()
            NavTab.PROFILE -> profileTab.pause()
        }
    }

    internal fun selectTab(tab: NavTab) {
        if (contentFrame.childCount > 0) {
            if (tab == activeTab) return
            pauseTab()
        }
        currentFocus?.let { focused ->
            focused.clearFocus()
            (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(focused.windowToken, 0)
        }
        activeTab = tab
        MobileStyle.setupEdgeToEdge(this, darkSurface = MobileStyle.isDark || tab == NavTab.FEED)
        contentFrame.removeAllViews()
        val child: View = when (tab) {
            NavTab.FEED -> feedTab.view()
            NavTab.THEATER -> theaterTab.view()
            NavTab.LIBRARY -> libraryTab.view()
            NavTab.PROFILE -> profileTab.view()
        }
        contentFrame.addView(
            child,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        ViewCompat.requestApplyInsets(child)
        renderNavItems()
    }
}
