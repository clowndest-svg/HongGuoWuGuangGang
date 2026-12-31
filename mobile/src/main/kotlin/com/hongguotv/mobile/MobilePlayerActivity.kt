// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import android.app.Activity
import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.recyclerview.widget.GridLayoutManager
import com.hongguotv.core.CommentEmojiText
import com.hongguotv.core.PrefetchPolicy
import com.hongguotv.core.StreamLadder
import com.hongguotv.core.VideoTracks
import com.hongguotv.core.playbackKey
import com.hongguotv.core.stablePlaybackUrl
import android.text.TextUtils
import android.util.Rational
import android.view.GestureDetector
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.hongguotv.core.Detail
import com.hongguotv.core.PlaybackSpeed
import com.hongguotv.core.PublicComments
import com.hongguotv.core.RelatedWork
import com.hongguotv.core.RelatedWorks
import com.hongguotv.core.Rendition
import com.hongguotv.core.RequestScope
import com.hongguotv.core.Series
import com.hongguotv.core.TimedComments
import com.hongguotv.core.VideoFrameMode
import java.util.concurrent.Executors
import kotlin.math.abs
import org.json.JSONObject

/**
 * 手机与平板全屏短剧播放器（抖音级竖屏上下滑屏换集 + 预加载秒开 + 多重解码自愈）：
 * - `ViewPager2(ORIENTATION_VERTICAL)` + `TextureView` 渲染的 `PlayerView` 实现 60/120fps 跟手上下滑换集
 * - 解耦 `related()` 查询 + `first_episode_id` 与目录并发请求 + 邻集 32KB `moov` 预加载 + 单次挂载独立播放器
 * - 移除底部冗杂「下集」按钮，首次进入轻提示「上下滑屏切换上/下一集」，支持横滑进度定位+雪碧图、长按 2.0×、双击播停与防误触锁屏
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MobilePlayerActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val playbackExecutor = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "hg-mobile-play").apply { isDaemon = true }
    }
    private val auxExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "hg-mobile-aux").apply { isDaemon = true }
    }

    private lateinit var runtime: MobileRuntime
    private lateinit var series: Series
    private var detail: Detail? = null
    private var episodeIndex = 0
    private var episodePagerCount = 1
    private var initialPositionMs = 0L
    private var openEpisodesOnLoad = false
    private var intentFirstEpisodeId: String? = null
    private var currentAttachedEpisodeId: String? = null

    private var player: ExoPlayer? = null
    private var openedStream: MobileOpenedStream? = null
    private val audioEnhancer = MobileAudioEnhancer()
    private lateinit var seekPreview: MobileSeekPreview
    private lateinit var prefetcher: MobileEpisodePrefetcher
    private val timedComments by lazy { TimedComments(runtime.http) }
    private val publicComments by lazy { PublicComments(runtime.http) }

    private lateinit var rootFrame: PlayerGestureFrame
    internal lateinit var episodePager: ViewPager2
        private set
    private val episodeAdapter = EpisodePagerAdapter()
    private lateinit var playerView: MobileFrameModePlayerView
    private lateinit var danmakuView: MobileDanmakuView

    private lateinit var controlsOverlay: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var rightRail: LinearLayout
    private lateinit var bottomWrap: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var qualityBadge: TextView
    private lateinit var playPauseIcon: ImageView
    private lateinit var playPauseLabel: TextView
    private lateinit var speedBtn: TextView
    private lateinit var qualityChipBtn: TextView
    private lateinit var frameModeBtn: TextView
    private var activeFrameMode: VideoFrameMode = VideoFrameMode.FIT
    private lateinit var favRailIcon: ImageView
    private lateinit var favRailText: TextView
    private lateinit var lockRailIcon: ImageView
    private lateinit var lockRailText: TextView
    private lateinit var timeLabel: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var gestureHud: TextView
    private lateinit var swipeHintPill: TextView
    private lateinit var loadingBox: LinearLayout
    private lateinit var loadingText: TextView
    private lateinit var errorBox: LinearLayout
    private lateinit var errorDescText: TextView
    private lateinit var previewBox: LinearLayout
    private lateinit var previewThumb: ImageView
    private lateinit var previewTimeText: TextView
    private lateinit var upcomingBanner: LinearLayout
    private lateinit var upcomingText: TextView

    private var controlsVisible = true
    private var locked = false
    private var longPressSpeedActive = false
    private var activeSpeed = 1.0f
    private var userScrubbing = false
    private var suppressPagerCallback = false
    private var nextUpcoming: RelatedWork? = null
    private var relatedCache: List<RelatedWork> = emptyList()
    private var currentTiers: List<Rendition> = emptyList()
    private var availablePickerTiers: List<Rendition> = emptyList()
    private var activeRendition: Rendition? = null
    private var currentFullHdUnverified = false
    private var lastDanmakuLoadEp = ""
    private var nextDanmakuMs = 0L
    private var lastDanmakuPosition = 0L
    private var danmakuCursor = ""
    private var lastSeekSecond = -1L
    private var outroSkippedForEp = false
    private var casAppliedThisSession = false
    private var requestedEpisodeId: String? = null
    private var detailScope: RequestScope? = null
    private var recovery = MobileRecovery()
    private val supportsTrack: (VideoTracks.Track) -> Boolean = MobileStreamOpener::supportsTrack
    private var listener: Player.Listener? = null
    private var decoderName: String? = null
    private var softwareOnly = false
    private var suspendedStream: MobileOpenedStream? = null
    private var suspendedAfterFrame = false
    private var firstFrame = false
    private var ended = false
    private var stableSince = 0L
    private var waitingSince: Long? = null
    private var wantsPlay = true
    private var prefetchStarted = false
    private var outroSeconds = 0
    private var lastTime = -1L
    private var lastDuration = -1L
    private var danmakuEnabled = false
    private var previewEnabled = false
    private var lastPreviewMs = -100L
    private var cancelledScrub = false
    private var pendingEpisodeIndex = 0
    private var pendingPositionMs = 0L
    private var activePlayScope: RequestScope? = null
    private var detailGeneration = 0L
    @Volatile private var playGeneration = 0L
    @Volatile private var destroyed = false
    private var pausedByLifecycle = false
    private var pendingOpen: OpenRequest? = null
    private var inFlightOpen: OpenRequest? = null
    private var reportedError: MobileFailure? = null
    private var hotScope: RequestScope? = null
    private var castScope: CastScope? = null
    private var episodeGrid: RecyclerView? = null
    private var commentScope: RequestScope? = null
    private var lastSaved: Pair<String, Long>? = null
    internal var activeDialog: AlertDialog? = null
        private set
    private var pageChangeCallback: ViewPager2.OnPageChangeCallback? = null
    private var surfaceAttachedPosition = -1
    private var pausedByAudioFocus = false
    private var userMutatedSpeed = false
    private var userMutatedSkip = false
    private var userMutatedFrameMode = false
    private var initialPrefsLoaded = false

    private val hideHudRunnable = Runnable {
        if (!destroyed && ::gestureHud.isInitialized) {
            gestureHud.visibility = View.GONE
        }
    }

    private val hideSwipeHintRunnable = Runnable {
        if (!destroyed && ::swipeHintPill.isInitialized) {
            swipeHintPill.animate()
                .alpha(0f)
                .setDuration(350L)
                .withEndAction {
                    if (!destroyed && ::swipeHintPill.isInitialized) {
                        swipeHintPill.visibility = View.GONE
                    }
                }
                .start()
        }
    }

    /** 投屏的多个同步 POST 共用一次取消，调用返回响应头后仍可中断正文读取。 */
    private class CastScope {
        val requests = RequestScope()
        @Volatile var activeCall: okhttp3.Call? = null

        fun cancel() {
            requests.cancel()
            activeCall?.cancel()
        }
    }

    private data class OpenRequest(val exact: String?, val ladder: StreamLadder?, val fallback: Boolean)

    private val watchdog = Runnable {
        if (waitingSince != null && !pausedByLifecycle && wantsPlay) finishPlayback(MobileFailure.TIMEOUT)
    }

    private fun startWaiting() {
        if (waitingSince != null || !canPlay) return
        waitingSince = SystemClock.elapsedRealtime()
        main.postDelayed(watchdog, recovery.waitLimitMs)
    }

    private fun stopWaiting() {
        waitingSince?.let { recovery.charge(SystemClock.elapsedRealtime() - it) }
        waitingSince = null
        main.removeCallbacks(watchdog)
    }

    private val progressTicker = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (!p.isPlaying || !canPlay || !firstFrame) return
            if (!userScrubbing) {
                val pos = p.currentPosition.coerceAtLeast(0L)
                val dur = p.duration.coerceAtLeast(0L)
                if (lastTime != pos / 1000 || lastDuration != dur / 1000) {
                    lastTime = pos / 1000
                    lastDuration = dur / 1000
                    seekBar.max = lastDuration.toInt().coerceAtLeast(1)
                    seekBar.progress = lastTime.toInt().coerceIn(0, seekBar.max)
                    timeLabel.text = "${formatTime(pos)} / ${formatTime(dur)}"
                }
                if (danmakuEnabled) {
                    danmakuView.updateTime(pos)
                    if (pos + 3000L >= nextDanmakuMs || pos < lastDanmakuPosition - 1_500L ||
                        pos > lastDanmakuPosition + 5_000L) currentAttachedEpisodeId?.let(::loadDanmaku)
                    lastDanmakuPosition = pos
                }
                prefetchNextEpisodeIfNeeded(p, pos, dur)
                checkSkipOutro(pos, dur)
            }
            if (player === p && p.isPlaying) main.postDelayed(this, if (danmakuEnabled) 40L else 300L)
        }
    }

    private fun updateTicker() {
        main.removeCallbacks(progressTicker)
        if (player?.isPlaying == true && firstFrame && !pausedByLifecycle) {
            stableSince = SystemClock.elapsedRealtime()
            main.post(progressTicker)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runtime = MobileRuntime.get(this)
        MobileStyle.isDark = runtime.prefs.darkTheme
        MobileStyle.setupEdgeToEdge(this, darkSurface = true, transparentNavBar = true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        seekPreview = MobileSeekPreview(runtime.http)
        prefetcher = MobileEpisodePrefetcher(runtime.repository, runtime.http)

        val rawSeries = intent.getStringExtra("series_json")
        series = if (!rawSeries.isNullOrBlank()) {
            Series.fromJson(JSONObject(rawSeries))
        } else {
            finish()
            return
        }
        episodeIndex = intent.getIntExtra("episode_index", 0).coerceAtLeast(0)
        initialPositionMs = intent.getLongExtra("position_ms", 0L).coerceAtLeast(0L)
        pendingEpisodeIndex = episodeIndex
        pendingPositionMs = initialPositionMs
        openEpisodesOnLoad = intent.getBooleanExtra("open_episodes", false)
        intentFirstEpisodeId = intent.getStringExtra("first_episode_id")?.takeIf { it.isNotBlank() }
        episodePagerCount = maxOf(intent.getIntExtra("episode_count", 0), episodeIndex + 1, 1)
        danmakuEnabled = runtime.prefs.danmakuEnabled
        previewEnabled = runtime.prefs.seekPreviewEnabled
        activeFrameMode = runtime.prefs.defaultFrameMode
        buildUi()
        setContentView(rootFrame)
        applyImmersiveSystemBars()
        titleText.text = series.title
        // 进度和单剧设置均为 JSON，避免在界面线程解析历史列表。
        auxExecutor.execute {
            val saved = try {
                runtime.prefs.progressOf(series.id)
            } catch (_: InterruptedException) {
                // 页面销毁时辅助线程可能正在等待历史队列。
                Thread.currentThread().interrupt()
                return@execute
            }
            val settings = runtime.prefs.seriesOverride(series.id)
            main.post {
                if (destroyed || isFinishing || isDestroyed) return@post
                initialPrefsLoaded = true
                // 单剧覆写只要用户未显式改动，即使提前滑集或起播也必须生效，防止被竞态吞掉。
                if (!userMutatedSpeed) {
                    activeSpeed = settings?.speed ?: 1f
                    speedBtn.text = PlaybackSpeed.label(activeSpeed)
                    if (!longPressSpeedActive) {
                        player?.playbackParameters = PlaybackParameters(activeSpeed)
                    }
                }
                if (!userMutatedSkip) {
                    introSeconds = settings?.skipIntroSeconds ?: runtime.prefs.defaultSkipIntroSeconds
                    outroSeconds = settings?.skipOutroSeconds ?: runtime.prefs.defaultSkipOutroSeconds
                }
                if (!userMutatedFrameMode) {
                    activeFrameMode = settings?.frameMode ?: runtime.prefs.defaultFrameMode
                    frameModeBtn.text = activeFrameMode.shortLabel
                    playerView.applyFrameMode(activeFrameMode)
                }
                if (detailGeneration == 0L && requestedEpisodeId == null && !pendingSelection) {
                    if (!intent.hasExtra("episode_index")) episodeIndex = saved?.episodeIndex ?: episodeIndex
                    if (!intent.hasExtra("position_ms") && saved?.episodeIndex == episodeIndex) initialPositionMs = saved.positionMs
                    pendingEpisodeIndex = episodeIndex
                    pendingPositionMs = initialPositionMs
                    updatePagerEpisodeCount(maxOf(episodeIndex + 1, episodePagerCount))
                    selectPage(episodeIndex)
                }
                if (detailGeneration == 0L && canPlay) loadDetailAndPlay()
            }
        }
    }

    private var pendingSelection = false
    private var introSeconds = 0

    override fun onResume() {
        super.onResume()
        if (!::playerView.isInitialized) return
        refreshUpcomingBanner()
        resumePlayback()
    }

    private fun resumePlayback() {
        if (!pausedByLifecycle) return
        pausedByLifecycle = false
        continuePlayback()
    }

    private val canPlay get() = wantsPlay && !ended && !pausedByLifecycle && !recovery.terminal &&
        !destroyed && !isFinishing && !isDestroyed

    /** 目录可能在暂停期间到达。只在真正恢复时处理校正，不改变用户意图。 */
    private fun continuePlayback() {
        if (!canPlay) return
        val existing = player
        if (existing != null) {
            pausedByAudioFocus = false
            updatePlayPauseUi(true)
            existing.playWhenReady = true
            if (!firstFrame || existing.playbackState == Player.STATE_BUFFERING) startWaiting()
            updateTicker()
            updatePipParams()
            return
        }
        updatePlayPauseUi(true)
        loadingBox.visibility = View.VISIBLE
        if (correctFromDirectory()) return
        pendingOpen?.let {
            beginOpen(it)
            return
        }
        val stream = suspendedStream
        val id = requestedEpisodeId
        if (stream != null && id != null) {
            // 只有刚挂起的这次挂载出过首帧才能免费续播，历史首帧仅影响计时。
            if (!suspendedAfterFrame && !recovery.beginAttempt()) {
                finishPlayback(MobileFailure.TIMEOUT)
                return
            }
            suspendedStream = null
            suspendedAfterFrame = false
            startWaiting()
            attachOpenedStream(stream, id, ++playGeneration)
        } else if (id == null) {
            startWaiting()
            if (detailScope == null && (detailGeneration > 0L || initialPrefsLoaded)) loadDetailAndPlay()
        }
    }

    private fun pausePlayback() {
        if (pausedByLifecycle || !::playerView.isInitialized) return
        pausedByLifecycle = true
        suspendPlayback()
    }

    /** 立即断流，只保留已校验的索引或下次需要重新派发的请求。 */
    private fun suspendPlayback() {
        stopWaiting()
        prefetcher.cancel()
        loadingBox.visibility = View.GONE
        updatePlayPauseUi(false)
        if (ended || (firstFrame && player?.playbackState == Player.STATE_ENDED)) {
            ended = true
            wantsPlay = false
            saveCurrentProgress()
            releasePlayer()
            return
        }
        val error = reportedError ?: player?.playerError?.let(::mobileFailure)
        if (error != null) {
            handleFailure(error)
            return
        }
        if (player == null && openedStream == null && inFlightOpen == null && activePlayScope == null) {
            cancelSideRequests()
            updatePipParams()
            return
        }
        saveCurrentProgress()
        if (firstFrame) pendingPositionMs = player?.currentPosition?.coerceAtLeast(0L) ?: pendingPositionMs
        val resume = openedStream?.reopen(runtime.http)
        val rendered = firstFrame
        val request = if (resume != null) null else inFlightOpen ?: OpenRequest(activeRendition?.url, null, false)
        releasePlayer()
        suspendedStream = resume
        suspendedAfterFrame = resume != null && rendered
        pendingOpen = request
    }

    override fun onPause() {
        if (!isInPipMode()) pausePlayback()
        super.onPause()
    }

    override fun onStop() {
        pausePlayback()
        super.onStop()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        }
        handlePipModeChanged(isInPictureInPictureMode)
    }

    internal fun handlePipModeChanged(isInPictureInPictureMode: Boolean) {
        if (destroyed || !::controlsOverlay.isInitialized) return
        if (isInPictureInPictureMode) {
            dismissActiveDialog()
        }
        controlsOverlay.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        episodePager.isUserInputEnabled = !isInPictureInPictureMode && !locked
        if (isInPictureInPictureMode) resumePlayback() else renderControlsVisibility()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= 10 && ::seekPreview.isInitialized) {
            seekPreview.trimMemory()
        }
    }

    override fun onDestroy() {
        destroyed = true
        detailGeneration++
        detailScope?.cancel()
        commentScope?.cancel()
        dismissActiveDialog()
        main.removeCallbacks(hideHudRunnable)
        main.removeCallbacks(hideSwipeHintRunnable)
        if (::swipeHintPill.isInitialized) {
            swipeHintPill.animate().cancel()
        }
        saveCurrentProgress()
        prefetcher.cancelAndClear()
        releasePlayer()
        if (::episodePager.isInitialized) {
            pageChangeCallback?.let { episodePager.unregisterOnPageChangeCallback(it) }
            pageChangeCallback = null
            episodePager.adapter = null
        }
        seekPreview.destroy()
        playbackExecutor.shutdownNow()
        auxExecutor.shutdownNow()
        // 不清空整个 Handler，已排队的流交接必须执行代次检查并关闭过期流。
        super.onDestroy()
    }

    private fun buildUi() {
        val dp = { v: Int -> MobileStyle.dp(this, v) }
        rootFrame = PlayerGestureFrame(this).apply { setBackgroundColor(Color.BLACK) }

        playerView = (LayoutInflater.from(this).inflate(R.layout.mobile_player_view, rootFrame, false) as MobileFrameModePlayerView).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            applyFrameMode(activeFrameMode)
            addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
                if (l != ol || t != ot || r != or || b != ob) updatePipParams()
            }
        }
        danmakuView = MobileDanmakuView(this).apply {
            setDanmakuEnabled(runtime.prefs.danmakuEnabled)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        episodePager = ViewPager2(this).apply {
            orientation = ViewPager2.ORIENTATION_VERTICAL
            offscreenPageLimit = 1
            adapter = episodeAdapter
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            (getChildAt(0) as? RecyclerView)?.apply {
                overScrollMode = View.OVER_SCROLL_ALWAYS
                setItemViewCacheSize(2)
            }
            if (episodeIndex in 0 until episodePagerCount) {
                suppressPagerCallback = true
                setCurrentItem(episodeIndex, false)
                suppressPagerCallback = false
            }
            val callback = object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) {
                    if (suppressPagerCallback || position != episodePager.currentItem) return
                    if (position != episodeIndex) {
                        playEpisode(position, 0L)
                    } else {
                        attachPlayerSurfaceToPage(position)
                    }
                }
            }
            pageChangeCallback = callback
            registerOnPageChangeCallback(callback)
        }
        rootFrame.addView(episodePager)

        controlsOverlay = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        rootFrame.addView(controlsOverlay)

        // 1. 顶部渐层栏
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = MobileStyle.gradientBg(0xD805060A.toInt(), Color.TRANSPARENT)
            setPadding(dp(12), dp(10), dp(12), dp(16))
            MobileStyle.applySystemBarInsets(this, applyTop = true, applyLeft = true, applyRight = true)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            )
        }
        val backBtn = FrameLayout(this).apply {
            background = MobileStyle.roundedBg(MobileStyle.overlayPillFill, 22, this@MobilePlayerActivity, MobileStyle.overlayPillStroke)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(10) }
            setOnClickListener { finish() }
        }
        backBtn.addView(ImageView(this).apply {
            setImageDrawable(MobileIcons.drawable(this@MobilePlayerActivity, MobileIcons.Kind.BACK, 18, Color.WHITE))
            layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
        })
        topBar.addView(backBtn)

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        titleText = TextView(this).apply {
            text = "${series.title} · 第 ${episodeIndex + 1} 集"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        qualityBadge = TextView(this).apply {
            text = "正在协商高画质播放流…"
            textSize = 12f
            setTextColor(0xE6FFD0DE.toInt())
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(2) }
        }
        titleCol.addView(titleText)
        titleCol.addView(qualityBadge)
        topBar.addView(titleCol)

        topBar.addView(iconTopPill(MobileIcons.Kind.CAST) { castCurrentToTv() })
        if (Build.VERSION.SDK_INT >= 26) {
            topBar.addView(iconTopPill(MobileIcons.Kind.PIP) { enterPipMode() })
        }
        topBar.addView(iconTopPill(MobileIcons.Kind.ROTATE, last = true) { toggleOrientation() })
        controlsOverlay.addView(topBar)

        // 2. 右侧竖排悬浮互动栏
        rightRail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, 0, dp(10), 0)
            MobileStyle.applySystemBarInsets(this, applyRight = true)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL,
            )
        }
        val favPair = createPlayerRailButton(MobileIcons.Kind.HEART_OUTLINE, "追剧") {
            runtime.account.toggleFavorite(series) { _, msg ->
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                updateFavoriteRailState()
            }
        }
        favRailIcon = favPair.second
        favRailText = favPair.third
        rightRail.addView(favPair.first)

        rightRail.addView(createPlayerRailButton(MobileIcons.Kind.COMMENT, "弹幕热评") { showCommentsDialog() }.first)
        rightRail.addView(createPlayerRailButton(MobileIcons.Kind.QUALITY, "增强/更多") { showQualityAndEffectsDialog() }.first)
        val lockPair = createPlayerRailButton(MobileIcons.Kind.LOCK, "锁屏") {
            locked = !locked
            episodePager.isUserInputEnabled = !locked
            Toast.makeText(this, if (locked) "已锁定屏幕手势与翻页" else "已解锁屏幕手势与翻页", Toast.LENGTH_SHORT).show()
            updateLockRailState()
            renderControlsVisibility()
        }
        lockRailIcon = lockPair.second
        lockRailText = lockPair.third
        rightRail.addView(lockPair.first)
        updateFavoriteRailState()
        updateLockRailState()
        controlsOverlay.addView(rightRail)

        // 3. 底部渐层控制栏（精简 4 键：暂停/播放、倍速、画质、选集；去掉冗杂「下集」按钮，改用抖音式上下滑换集）
        bottomWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = MobileStyle.gradientBg(Color.TRANSPARENT, 0xE605060A.toInt())
            setPadding(dp(12), dp(14), dp(12), dp(12))
            MobileStyle.applySystemBarInsets(this, applyBottom = true, applyLeft = true, applyRight = true)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            )
        }

        upcomingBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = MobileStyle.roundedBg(0xB8181B26.toInt(), 16, this@MobilePlayerActivity, MobileStyle.overlayAccentBorder)
            setPadding(dp(10), dp(5), dp(12), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
            setOnClickListener {
                nextUpcoming?.let { work ->
                    if (runtime.account.isReserved(work.series.id) || runtime.account.isReserving(work.series.id)) {
                        return@setOnClickListener
                    }
                    runtime.account.reserveWork(work) { res ->
                        refreshUpcomingBanner()
                        res.onSuccess { msg -> Toast.makeText(this@MobilePlayerActivity, msg, Toast.LENGTH_LONG).show() }
                            .onFailure { err -> Toast.makeText(this@MobilePlayerActivity, err.message ?: "预约失败", Toast.LENGTH_SHORT).show() }
                    }
                    refreshUpcomingBanner()
                }
            }
        }
        upcomingBanner.addView(ImageView(this).apply {
            setImageDrawable(MobileIcons.drawable(this@MobilePlayerActivity, MobileIcons.Kind.BELL, 14, MobileStyle.accent))
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(6) }
        })
        upcomingText = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        upcomingBanner.addView(upcomingText)
        bottomWrap.addView(upcomingBanner)

        val seekRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        seekBar = SeekBar(this).apply {
            progressTintList = ColorStateList.valueOf(MobileStyle.accent)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            progressBackgroundTintList = ColorStateList.valueOf(0x4DFFFFFF)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser && (player?.duration ?: 0L) > 0) {
                        val ms = progress * 1000L
                        timeLabel.text = "${formatTime(ms)} / ${formatTime((player?.duration ?: 0L).coerceAtLeast(0L))}"
                        showSeekPreviewAt(ms)
                    }
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {
                    userScrubbing = true
                    cancelledScrub = false
                }

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    userScrubbing = false
                    hidePreview()
                    lastTime = -1L
                    if (!cancelledScrub && (player?.duration ?: 0L) > 0) player?.seekTo((sb?.progress ?: 0) * 1000L)
                }
            })
        }
        timeLabel = TextView(this).apply {
            text = "00:00 / 00:00"
            textSize = 12f
            fontFeatureSettings = "tnum"
            setTextColor(0xDDE8ECF5.toInt())
        }
        seekRow.addView(seekBar)
        seekRow.addView(timeLabel)
        bottomWrap.addView(seekRow)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        val playPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = MobileStyle.coralGradientBg(18, this@MobilePlayerActivity)
            setPadding(dp(16), dp(7), dp(16), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) }
            setOnClickListener { togglePlayPause() }
        }
        playPauseIcon = ImageView(this).apply {
            setImageDrawable(MobileIcons.drawable(this@MobilePlayerActivity, MobileIcons.Kind.PAUSE, 15, Color.WHITE))
            layoutParams = LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(4) }
        }
        playPauseLabel = TextView(this).apply {
            text = "暂停"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            isSingleLine = true
        }
        playPill.addView(playPauseIcon)
        playPill.addView(playPauseLabel)
        btnRow.addView(playPill)

        speedBtn = bottomPillButton(PlaybackSpeed.label(activeSpeed)) { showSpeedPickerDialog() }
        btnRow.addView(speedBtn)
        qualityChipBtn = bottomPillButton("${runtime.prefs.preferredQuality}P") { showQualityPickerDialog() }
        btnRow.addView(qualityChipBtn)
        frameModeBtn = bottomPillButton(activeFrameMode.shortLabel) { showFrameModeDialog() }
        btnRow.addView(frameModeBtn)
        btnRow.addView(bottomPillButton("选集", last = true) { showEpisodesDialog() })

        bottomWrap.addView(btnRow)
        controlsOverlay.addView(bottomWrap)

        // 4. 加载指示器、故障重试卡片、手势 HUD、雪碧图预览与轻滑屏提示
        loadingBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.VISIBLE
            background = MobileStyle.roundedBg(0x990D1018.toInt(), 14, this@MobilePlayerActivity)
            setPadding(dp(18), dp(14), dp(18), dp(14))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }
        loadingBox.addView(ProgressBar(this).apply {
            indeterminateTintList = ColorStateList.valueOf(MobileStyle.accent)
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
        })
        loadingText = TextView(this).apply {
            text = "正在加载正片画面…"
            textSize = 12.5f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        loadingBox.addView(loadingText)
        rootFrame.addView(loadingBox)

        errorBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            background = MobileStyle.roundedBg(0xE6141822.toInt(), 16, this@MobilePlayerActivity, 0x66FF4B3E)
            setPadding(dp(20), dp(18), dp(20), dp(18))
            layoutParams = FrameLayout.LayoutParams(dp(280), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        errorBox.addView(TextView(this).apply {
            text = "视频播放遇到问题"
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        })
        errorDescText = TextView(this).apply {
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(MobileStyle.overlayTextSecondary)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(6)
                bottomMargin = dp(14)
            }
        }
        errorBox.addView(errorDescText)
        val errBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        errBtns.addView(MobileStyle.button(this, "重试播放", primary = true) {
            playEpisode(pendingEpisodeIndex, pendingPositionMs)
        }.apply {
            textSize = 12.5f
            setPadding(dp(14), dp(7), dp(14), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) }
        })
        errBtns.addView(MobileStyle.button(this, "切换画质") {
            showQualityAndEffectsDialog()
        }.apply {
            textSize = 12.5f
            setTextColor(Color.WHITE)
            background = MobileStyle.roundedBg(
                MobileStyle.overlayBgSurface,
                10,
                this@MobilePlayerActivity,
                MobileStyle.overlayBorder,
            )
            setPadding(dp(12), dp(7), dp(12), dp(7))
        })
        errorBox.addView(errBtns)
        rootFrame.addView(errorBox)

        gestureHud = TextView(this).apply {
            visibility = View.GONE
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = MobileStyle.roundedBg(0xCC10141D.toInt(), 14, this@MobilePlayerActivity)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }
        rootFrame.addView(gestureHud)

        previewBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            background = MobileStyle.roundedBg(
                0xE0141822.toInt(),
                10,
                this@MobilePlayerActivity,
                MobileStyle.overlayBorder,
            )
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }
        previewThumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(dp(180), dp(102))
        }
        previewTimeText = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) }
        }
        previewBox.addView(previewThumb)
        previewBox.addView(previewTimeText)
        rootFrame.addView(previewBox)

        swipeHintPill = TextView(this).apply {
            text = "↕ 上下滑屏切换上/下一集"
            textSize = 12f
            setTextColor(Color.WHITE)
            background = MobileStyle.roundedBg(0x8810141D.toInt(), 16, this@MobilePlayerActivity, 0x33FFFFFF)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply { bottomMargin = dp(110) }
        }
        rootFrame.addView(swipeHintPill)
        main.removeCallbacks(hideSwipeHintRunnable)
        main.postDelayed(hideSwipeHintRunnable, 2200L)

    }

    private inner class EpisodePageHolder(
        val root: FrameLayout,
        val posterBg: ImageView,
        val playerSlot: FrameLayout,
        val watermark: TextView,
    ) : RecyclerView.ViewHolder(root)

    private inner class EpisodePagerAdapter : RecyclerView.Adapter<EpisodePageHolder>() {
        override fun getItemCount(): Int = episodePagerCount.coerceAtLeast(1)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EpisodePageHolder {
            val dp = { v: Int -> MobileStyle.dp(this@MobilePlayerActivity, v) }
            val container = FrameLayout(this@MobilePlayerActivity).apply {
                setBackgroundColor(Color.BLACK)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            }
            val posterBg = ImageView(this@MobilePlayerActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            container.addView(posterBg)
            container.addView(View(this@MobilePlayerActivity).apply {
                setBackgroundColor(0x66000000)
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            })
            val playerSlot = FrameLayout(this@MobilePlayerActivity).apply {
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            container.addView(playerSlot)
            val watermark = TextView(this@MobilePlayerActivity).apply {
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(0xCCFFFFFF.toInt())
                background = MobileStyle.roundedBg(0x6610141D, 14, this@MobilePlayerActivity)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                ).apply { topMargin = dp(76) }
            }
            container.addView(watermark)
            return EpisodePageHolder(container, posterBg, playerSlot, watermark)
        }

        override fun onBindViewHolder(holder: EpisodePageHolder, position: Int) {
            runtime.images.load(holder.posterBg, series.cover, 720, 1280)
            holder.watermark.text = "${series.title} · 第 ${position + 1} 集"
            holder.watermark.visibility = if (position == episodeIndex && firstFrame) View.GONE else View.VISIBLE
            if (position == episodeIndex) {
                bindSurfaceToHolder(holder, position)
            } else {
                if (playerView.parent === holder.playerSlot) {
                    if (playerView.player != null) playerView.player = null
                    surfaceAttachedPosition = -1
                }
                holder.playerSlot.removeAllViews()
            }
        }

        override fun onViewRecycled(holder: EpisodePageHolder) {
            super.onViewRecycled(holder)
            runtime.images.clear(holder.posterBg)
            if (destroyed || holder.bindingAdapterPosition != episodeIndex) {
                if (playerView.parent === holder.playerSlot) {
                    if (playerView.player != null) playerView.player = null
                    surfaceAttachedPosition = -1
                }
                holder.playerSlot.removeAllViews()
            }
        }
    }

    private fun attachViewToSlot(view: View, slot: FrameLayout) {
        val currentParent = view.parent as? ViewGroup
        if (currentParent === slot) return
        val reboundPlayer = if (view === playerView) playerView.player else null
        if (reboundPlayer != null) playerView.player = null
        currentParent?.removeView(view)
        slot.addView(
            view,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        if (reboundPlayer != null && reboundPlayer === player) {
            playerView.player = reboundPlayer
        }
    }

    private fun bindSurfaceToHolder(holder: EpisodePageHolder, position: Int) {
        if (destroyed || position != episodeIndex) return
        attachViewToSlot(playerView, holder.playerSlot)
        attachViewToSlot(danmakuView, holder.playerSlot)
        surfaceAttachedPosition = position
        holder.watermark.visibility = if (firstFrame) View.GONE else View.VISIBLE
        val active = player
        if (active != null && playerView.player !== active) {
            playerView.player = active
        }
    }

    private fun syncCurrentPageWatermark() {
        val rv = episodePager.getChildAt(0) as? RecyclerView ?: return
        val holder = rv.findViewHolderForAdapterPosition(episodeIndex) as? EpisodePageHolder ?: return
        holder.watermark.visibility = if (firstFrame) View.GONE else View.VISIBLE
    }

    private fun attachPlayerSurfaceToPage(position: Int) {
        val rv = episodePager.getChildAt(0) as? RecyclerView ?: return
        val holder = rv.findViewHolderForAdapterPosition(position) as? EpisodePageHolder
        if (holder != null) {
            bindSurfaceToHolder(holder, position)
        } else {
            // 跳集时目标页尚未布局完成，先在未绑定播放器时脱离旧页，杜绝活体 TextureView 迁移竞态。
            if (surfaceAttachedPosition != position) {
                if (playerView.player != null) playerView.player = null
                (playerView.parent as? ViewGroup)?.removeView(playerView)
                (danmakuView.parent as? ViewGroup)?.removeView(danmakuView)
                surfaceAttachedPosition = -1
            }
            rv.post {
                if (destroyed || position != episodeIndex) return@post
                val retryHolder = rv.findViewHolderForAdapterPosition(episodeIndex) as? EpisodePageHolder ?: return@post
                bindSurfaceToHolder(retryHolder, episodeIndex)
            }
        }
    }

    /** 外层手势容器：控栏区域优先响应点击；视频舞台横向拖动快进退，竖滑交由 ViewPager2 原生跟手翻页。 */
    private inner class PlayerGestureFrame(context: Context) : FrameLayout(context) {
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var forwardingToControl = false
        private var downX = 0f
        private var downY = 0f
        private var horizontalSeeking = false
        private var baseProgressMs = 0L
        private var targetSeekMs = 0L

        private val stageDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                controlsVisible = !controlsVisible
                renderControlsVisibility()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!locked) togglePlayPause()
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (!locked && !horizontalSeeking) {
                    longPressSpeedActive = true
                    episodePager.isUserInputEnabled = false
                    val boostSpeed = maxOf(2.0f, activeSpeed)
                    player?.playbackParameters = PlaybackParameters(boostSpeed)
                    showHud("${PlaybackSpeed.label(boostSpeed)} 快放中（松手恢复）", sticky = true)
                }
            }
        })

        private fun isPointInVisible(v: View, rawX: Float, rawY: Float): Boolean {
            if (v.visibility != View.VISIBLE || v.width <= 0 || v.height <= 0) return false
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            return rawX >= loc[0] && rawX <= loc[0] + v.width && rawY >= loc[1] && rawY <= loc[1] + v.height
        }

        private fun touchesInteractiveControl(ev: MotionEvent): Boolean {
            val x = ev.rawX
            val y = ev.rawY
            return isPointInVisible(errorBox, x, y) ||
                (controlsVisible && (
                    isPointInVisible(topBar, x, y) ||
                        isPointInVisible(rightRail, x, y) ||
                        isPointInVisible(bottomWrap, x, y) ||
                        isPointInVisible(upcomingBanner, x, y)
                    ))
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    forwardingToControl = touchesInteractiveControl(ev)
                    horizontalSeeking = false
                    downX = ev.x
                    downY = ev.y
                    baseProgressMs = (player?.currentPosition ?: 0L).coerceAtLeast(0L)
                    targetSeekMs = baseProgressMs
                    if (forwardingToControl) return super.dispatchTouchEvent(ev)
                    stageDetector.onTouchEvent(ev)
                    return super.dispatchTouchEvent(ev)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (forwardingToControl) return super.dispatchTouchEvent(ev)
                    stageDetector.onTouchEvent(ev)
                    if (locked || longPressSpeedActive) return true
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    if (!horizontalSeeking && abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.4f) {
                        horizontalSeeking = true
                        userScrubbing = true
                        val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                        episodePager.dispatchTouchEvent(cancel)
                        cancel.recycle()
                    }
                    if (horizontalSeeking) {
                        val w = width.coerceAtLeast(1)
                        val dur = player?.duration ?: return true
                        if (dur <= 0) return true
                        val deltaMs = (dx / w * minOf(dur, 120_000L)).toLong()
                        targetSeekMs = (baseProgressMs + deltaMs).coerceIn(0L, dur)
                        val durSec = (dur / 1000L).toInt().coerceAtLeast(1)
                        val targetSec = (targetSeekMs / 1000L).toInt().coerceIn(0, durSec)
                        seekBar.max = durSec
                        seekBar.progress = targetSec
                        timeLabel.text = "${formatTime(targetSeekMs)} / ${formatTime(dur)}"
                        showSeekPreviewAt(targetSeekMs)
                        if (lastSeekSecond != targetSeekMs / 1000L) {
                            lastSeekSecond = targetSeekMs / 1000L
                            showHud("定位：${formatTime(targetSeekMs)} / ${formatTime(dur)}", sticky = true)
                        }
                        return true
                    }
                    return super.dispatchTouchEvent(ev)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (forwardingToControl) {
                        cancelledScrub = ev.actionMasked == MotionEvent.ACTION_CANCEL
                        forwardingToControl = false
                        return super.dispatchTouchEvent(ev)
                    }
                    stageDetector.onTouchEvent(ev)
                    if (longPressSpeedActive) {
                        longPressSpeedActive = false
                        episodePager.isUserInputEnabled = !locked
                        player?.playbackParameters = PlaybackParameters(activeSpeed)
                        hideHudImmediately()
                    }
                    if (horizontalSeeking) {
                        horizontalSeeking = false
                        userScrubbing = false
                        lastTime = -1L
                        if (ev.actionMasked == MotionEvent.ACTION_UP && (player?.duration ?: 0L) > 0) player?.seekTo(targetSeekMs)
                        hidePreview()
                        scheduleHideHud(700L)
                        return true
                    }
                    return super.dispatchTouchEvent(ev)
                }
                else -> return super.dispatchTouchEvent(ev)
            }
        }
    }

    private fun iconTopPill(kind: MobileIcons.Kind, last: Boolean = false, onClick: () -> Unit): FrameLayout {
        val dp = { v: Int -> MobileStyle.dp(this, v) }
        return FrameLayout(this).apply {
            background = MobileStyle.roundedBg(MobileStyle.overlayPillFill, 22, this@MobilePlayerActivity, MobileStyle.overlayPillStroke)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                if (!last) marginEnd = dp(6)
            }
            setOnClickListener { onClick() }
            addView(ImageView(this@MobilePlayerActivity).apply {
                setImageDrawable(MobileIcons.drawable(this@MobilePlayerActivity, kind, 18, Color.WHITE))
                layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
            })
        }
    }

    private fun createPlayerRailButton(
        iconKind: MobileIcons.Kind,
        label: String,
        onClick: () -> Unit,
    ): Triple<LinearLayout, ImageView, TextView> {
        val dp = { v: Int -> MobileStyle.dp(this, v) }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
            setOnClickListener { onClick() }
        }
        val circle = FrameLayout(this).apply {
            background = MobileStyle.roundedBg(MobileStyle.overlayPillFill, 22, this@MobilePlayerActivity, MobileStyle.overlayPillStroke)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        }
        val iv = ImageView(this).apply {
            setImageDrawable(MobileIcons.drawable(this@MobilePlayerActivity, iconKind, 20, Color.WHITE))
            layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        }
        circle.addView(iv)
        wrap.addView(circle)
        val tv = TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(0xF0FFFFFF.toInt())
            setShadowLayer(4f, 0f, 1f, 0xCC000000.toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) }
        }
        wrap.addView(tv)
        return Triple(wrap, iv, tv)
    }

    private fun bottomPillButton(label: String, last: Boolean = false, onClick: () -> Unit): TextView {
        val dp = { v: Int -> MobileStyle.dp(this, v) }
        return TextView(this).apply {
            text = label
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = MobileStyle.roundedBg(MobileStyle.overlayPillFill, 18, this@MobilePlayerActivity, MobileStyle.overlayPillStroke)
            minimumHeight = dp(40)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (!last) marginEnd = dp(6)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun updateFavoriteRailState() {
        val isFav = if (runtime.account.signedIn) runtime.account.isCloudFavorite(series.id)
        else runtime.prefs.isLocalFavorite(series.id)
        favRailIcon.setImageDrawable(
            MobileIcons.drawable(
                this,
                if (isFav) MobileIcons.Kind.HEART_FILLED else MobileIcons.Kind.HEART_OUTLINE,
                20,
                if (isFav) MobileStyle.accent else Color.WHITE,
            ),
        )
        favRailText.text = if (isFav) "已追剧" else "追剧"
    }

    private fun updateLockRailState() {
        lockRailIcon.setImageDrawable(
            MobileIcons.drawable(
                this,
                if (locked) MobileIcons.Kind.UNLOCK else MobileIcons.Kind.LOCK,
                20,
                if (locked) MobileStyle.accent else Color.WHITE,
            ),
        )
        lockRailText.text = if (locked) "解锁" else "锁屏"
    }

    private fun updatePlayPauseUi(playing: Boolean) {
        playPauseIcon.setImageDrawable(
            MobileIcons.drawable(
                this,
                if (playing) MobileIcons.Kind.PAUSE else MobileIcons.Kind.PLAY,
                15,
                Color.WHITE,
            ),
        )
        playPauseLabel.text = if (playing) "暂停" else "播放"
    }

    private fun renderControlsVisibility() {
        if (!controlsVisible) {
            topBar.visibility = View.GONE
            bottomWrap.visibility = View.GONE
            rightRail.visibility = View.GONE
        } else {
            rightRail.visibility = View.VISIBLE
            topBar.visibility = if (locked) View.GONE else View.VISIBLE
            bottomWrap.visibility = if (locked) View.GONE else View.VISIBLE
            upcomingBanner.visibility = if (!locked && nextUpcoming != null) View.VISIBLE else View.GONE
            for (i in 0 until rightRail.childCount - 1) {
                rightRail.getChildAt(i).visibility = if (locked) View.GONE else View.VISIBLE
            }
        }
        applyImmersiveSystemBars()
    }

    private fun loadDetailAndPlay() {
        if (detailScope != null || destroyed) return
        val scope = RequestScope().also { detailScope = it }
        if (requestedEpisodeId == null) startWaiting()
        titleText.text = "${series.title} · 获取剧集中…"
        errorBox.visibility = View.GONE
        loadingBox.visibility = if (canPlay) View.VISIBLE else View.GONE
        loadingText.text = "正在获取剧集目录…"
        val ticket = ++detailGeneration

        // 1. 关联推荐（下一季/相关作品）完全解耦到辅助池，绝不阻塞正片起播
        if (!auxExecutor.isShutdown && !destroyed) {
            auxExecutor.execute {
                val rel = runCatching { runtime.repository.related(series.id) }.getOrDefault(emptyList())
                main.post {
                    if (destroyed || isFinishing || isDestroyed || ticket != detailGeneration) return@post
                    relatedCache = rel
                    nextUpcoming = RelatedWorks.nextUpcomingSeason(series, rel)
                    refreshUpcomingBanner()
                    renderControlsVisibility()
                }
            }
        }

        // 2. 携带了首集 vid 且起播第 0 集时，首集与详情并发启动，缩减首帧等待时间
        if (canPlay && intentFirstEpisodeId != null && episodeIndex == 0 && !pendingSelection && requestedEpisodeId == null) {
            openSelection(0, initialPositionMs)
        }

        if (playbackExecutor.isShutdown || destroyed) return
        playbackExecutor.execute {
            runCatching {
                scope.run {
                    RequestScope.withDeadline(System.nanoTime() + 20_000_000_000L) {
                        runtime.repository.detail(series.id, fresh = false)
                    }
                }
            }.onSuccess { loadedDetail ->
                main.post {
                    if (destroyed || isFinishing || isDestroyed || ticket != detailGeneration) return@post
                    detailScope = null
                    if (loadedDetail.episodes.isEmpty()) {
                        if (requestedEpisodeId == null && canPlay) finishPlayback(MobileFailure.UNSUPPORTED)
                        return@post
                    }
                    val merged = loadedDetail.copy(
                        series = loadedDetail.series.copy(
                            title = loadedDetail.series.title.ifBlank { series.title },
                            cover = loadedDetail.series.cover.ifBlank { series.cover },
                            description = loadedDetail.series.description.ifBlank { series.description },
                            badge = loadedDetail.series.badge.ifBlank { series.badge },
                            tags = loadedDetail.series.tags.ifBlank { series.tags },
                        ),
                    )
                    applyDirectory(merged)
                }
            }.onFailure {
                main.post {
                    if (destroyed || isFinishing || isDestroyed || ticket != detailGeneration) return@post
                    detailScope = null
                    if (requestedEpisodeId == null && canPlay) finishPlayback(MobileFailure.NETWORK)
                }
            }
        }
    }

    /** 目录回调只有校正权，不能重置预算、主动解除暂停或唤醒终态。 */
    private fun applyDirectory(loaded: Detail) {
        detail = loaded
        if (canPlay) correctFromDirectory()
    }

    private fun correctFromDirectory(): Boolean {
        val episodes = detail?.episodes ?: return false
        if (!canPlay) return false
        // 先同步合法下标，避免目录收缩触发的 ViewPager2 回调被当成手势切集。
        episodeIndex = episodeIndex.coerceIn(0, episodes.lastIndex)
        pendingEpisodeIndex = episodeIndex
        updatePagerEpisodeCount(episodes.size)
        val changed = episodes[episodeIndex] != requestedEpisodeId
        if (changed) {
            val position = if (firstFrame) player?.currentPosition else null
            openSelection(episodeIndex, position?.coerceAtLeast(0L) ?: pendingPositionMs)
        } else {
            titleText.text = "${series.title} · 第 ${episodeIndex + 1}/${episodes.size} 集"
        }
        if (openEpisodesOnLoad && canPlay) {
            openEpisodesOnLoad = false
            showEpisodesDialog()
        }
        return changed
    }

    private fun updatePagerEpisodeCount(newCount: Int) {
        val target = newCount.coerceAtLeast(1)
        if (target == episodePagerCount) return
        val oldCount = episodePagerCount
        episodePagerCount = target
        if (target > oldCount) {
            episodeAdapter.notifyItemRangeInserted(oldCount, target - oldCount)
        } else {
            episodeAdapter.notifyItemRangeRemoved(target, oldCount - target)
            if (episodeIndex in 0 until target) {
                suppressPagerCallback = true
                episodePager.setCurrentItem(episodeIndex, false)
                suppressPagerCallback = false
            }
            attachPlayerSurfaceToPage(episodeIndex)
        }
    }

    private fun selectPage(index: Int) {
        if (episodePager.currentItem == index) return
        suppressPagerCallback = true
        episodePager.setCurrentItem(index, false)
        suppressPagerCallback = false
    }

    /** 只有用户操作和切集创建新意图。首集不依赖目录，恢复不会重启目录请求。 */
    private fun playEpisode(index: Int, startMs: Long, exactUrl: String? = null) {
        if (destroyed || isFinishing) return
        stopWaiting()
        recovery = MobileRecovery()
        ended = false
        wantsPlay = true
        openSelection(index, startMs, exactUrl)
    }

    private fun openSelection(index: Int, startMs: Long, exactUrl: String? = null) {
        val episodes = detail?.episodes
        val target = if (episodes.isNullOrEmpty()) index else index.coerceIn(0, episodes.lastIndex)
        val id = episodes?.getOrNull(target) ?: intentFirstEpisodeId?.takeIf { target == 0 }
        saveCurrentProgress()
        releasePlayer()
        pendingEpisodeIndex = target
        val previous = episodeIndex
        episodeIndex = target
        if (!episodes.isNullOrEmpty()) updatePagerEpisodeCount(episodes.size)
        if (previous != target) episodeGrid?.adapter?.let { adapter ->
            if (previous in 0 until adapter.itemCount) adapter.notifyItemChanged(previous)
            adapter.notifyItemChanged(target)
        }
        pendingPositionMs = if (startMs == 0L) introSeconds * 1000L else startMs
        requestedEpisodeId = id
        softwareOnly = false
        updatePlayPauseUi(canPlay)
        pendingSelection = id == null
        currentTiers = emptyList()
        availablePickerTiers = emptyList()
        activeRendition = null
        currentFullHdUnverified = false
        outroSkippedForEp = false
        if (id != lastDanmakuLoadEp) {
            lastDanmakuLoadEp = ""
            danmakuView.setItems(emptyList())
        }
        seekPreview.clear()
        selectPage(target)
        attachPlayerSurfaceToPage(target)
        lastTime = -1
        timeLabel.text = "00:00 / 00:00"
        seekBar.progress = 0
        titleText.text = "${series.title} · 第 ${target + 1}/$episodePagerCount 集"
        errorBox.visibility = View.GONE
        loadingBox.visibility = if (canPlay) View.VISIBLE else View.GONE
        if (id == null) {
            prefetcher.cancel()
            startWaiting()
            loadingText.text = "正在获取剧集目录…"
            if (detailScope == null && detailGeneration > 0) loadDetailAndPlay()
            return
        }
        qualityBadge.text = "正在加载播放流…"
        loadingText.text = "正在准备第 ${target + 1} 集…"
        beginOpen(OpenRequest(exactUrl, null, false))
    }

    /** 未派发的请求只排队。每次真正派发（包括取消后重入）都在同一入口扣一次预算。 */
    private fun beginOpen(request: OpenRequest) {
        val id = requestedEpisodeId ?: return
        if (destroyed || isFinishing || recovery.terminal || ended) return
        if (!canPlay) {
            pendingOpen = request
            return
        }
        if (request.fallback && recovery.compatQueried) {
            finishPlayback(MobileFailure.UNSUPPORTED)
            return
        }
        if (!recovery.beginAttempt()) {
            finishPlayback(MobileFailure.TIMEOUT)
            return
        }
        pendingOpen = null
        val snapshot = recovery
        inFlightOpen = request
        softwareOnly = false
        val ticket = ++playGeneration
        val target = runtime.prefs.preferredQuality
        startWaiting()
        if (recovery.attempts == 1 && request.exact == null) {
            prefetcher.takeOpened(id, target)?.let {
                attachOpenedStream(it, id, ticket)
                return
            }
        } else prefetcher.cancel()
        val scope = RequestScope().also { activePlayScope = it }
        val end = System.nanoTime() + recovery.waitLimitMs * 1_000_000L
        val failed = recovery.failedTiers.toSet()
        val urls = recovery.failedUrls.toSet()
        val preferAvc = recovery.preferAvc
        playbackExecutor.execute {
            val result = runCatching {
                scope.run {
                    RequestScope.withDeadline(end) {
                        MobileStreamOpener.open(runtime.repository, runtime.http, id, target,
                            request.exact, urls, ladderOverride = request.ladder, failedTiers = failed,
                            preferAvc = preferAvc, decoderFallback = request.fallback,
                            recovery = snapshot, supports = supportsTrack)
                    }
                }
            }
            val stream = result.getOrNull()
            if (destroyed || ticket != playGeneration) {
                stream?.close()
                return@execute
            }
            val posted = main.post {
                if (destroyed || isFinishing || ticket != playGeneration) {
                    stream?.close()
                    return@post
                }
                activePlayScope = null
                inFlightOpen = null
                if (stream != null) attachOpenedStream(stream, id, ticket)
                else {
                    val err = result.exceptionOrNull()!!
                    val failure = err as? MobileOpenFailure
                    handleFailure(failure?.kind ?: mobileFailure(err), failure?.ladder, failure?.attempted,
                        failure?.rejectedTrack)
                }
            }
            if (!posted) stream?.close()
        }
    }

    /** 每次挂载独占播放器、监听器和媒体 ID，损坏的解码器不会跨档位复用。 */
    private fun attachOpenedStream(stream: MobileOpenedStream, epId: String, ticket: Long) {
        inFlightOpen = null
        if (stream.decoderFallbackUsed) recovery.compatQueried = true
        openedStream = stream
        activeRendition = stream.rendition
        currentTiers = stream.tiers
        availablePickerTiers = stream.allTiers.ifEmpty { stream.tiers }
        currentFullHdUnverified = stream.fullHdUnverified
        val badgeText = MobileStreamOpener.formatRenditionLabel(stream.rendition)
        qualityBadge.text = if (
            runtime.prefs.preferredQuality >= 1080 &&
            !stream.fullHdUnverified &&
            stream.rendition.quality in 1 until 1080 &&
            availablePickerTiers.none { it.quality >= 1080 }
        ) {
            "$badgeText（本集最高）"
        } else badgeText
        qualityChipBtn.text = if (stream.rendition.quality > 0) "${stream.rendition.quality}P" else "画质"
        if (recovery.attempts == 1) loadingText.text = "正在缓冲首帧画面…"
        val mediaId = "$epId-$ticket"
        try {
            val factory = mobilePlaybackSourceFactory { MobileVideoDataSource(stream.video) }
            val item = MediaItem.Builder().setUri(Uri.parse("https://mobile.hongguotv.local/$epId.mp4"))
                .setMediaId(mediaId).build()
            val renderQuality = maxOf(runtime.prefs.preferredQuality, stream.rendition.quality)
            val exo = ExoPlayer.Builder(this, mobilePlaybackRenderers(this, softwareOnly, renderQuality))
                .setLoadControl(mobileFastLoadControl()).build()
            player = exo
            exo.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            exo.setHandleAudioBecomingNoisy(true)
            if (runtime.prefs.casLevel != MobileCasLevel.OFF && !recovery.casDisabled) {
                casAppliedThisSession = true
                try {
                    exo.setVideoEffects(listOf(MobileCasSharpenEffect(runtime.prefs.casLevel.intensity)))
                } catch (_: RuntimeException) {
                    handleFailure(MobileFailure.EFFECT)
                    return
                }
            }
            val events = object : Player.Listener {
                private fun current() = !destroyed && !isFinishing && !ended && playGeneration == ticket &&
                    player === exo && exo.currentMediaItem?.mediaId == mediaId

                override fun onAudioSessionIdChanged(audioSessionId: Int) {
                    if (current()) audioEnhancer.apply(audioSessionId, runtime.prefs.audioLevel)
                }

                override fun onRenderedFirstFrame() {
                    if (!current()) return
                    stopWaiting()
                    firstFrame = true
                    playerView.setBackgroundColor(Color.BLACK)
                    recovery.markStarted()
                    if (exo.playbackState == Player.STATE_BUFFERING) startWaiting()
                    loadingBox.visibility = View.GONE
                    syncCurrentPageWatermark()
                    updateTicker()
                    updatePipParams()
                    if (!pausedByLifecycle) loadDanmaku(epId)
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (current()) updatePipParams()
                }

                override fun onPlaybackStateChanged(state: Int) {
                    if (!current()) return
                    when (state) {
                        Player.STATE_IDLE -> Unit // 错误由 onPlayerError 统一回收。
                        Player.STATE_BUFFERING -> {
                            startWaiting()
                            loadingBox.visibility = View.VISIBLE
                            if (prefetchStarted) {
                                prefetcher.cancel()
                                prefetchStarted = false
                            }
                        }
                        Player.STATE_READY -> if (firstFrame) {
                            stopWaiting()
                            loadingBox.visibility = View.GONE
                        }
                        Player.STATE_ENDED -> {
                            if (!firstFrame) {
                                main.post { if (current()) handleFailure(MobileFailure.RESOURCE) }
                                return
                            }
                            onPlaybackEnded()
                        }
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (!current()) return
                    updatePlayPauseUi(canPlay && !pausedByAudioFocus && exo.playbackState != Player.STATE_ENDED)
                    updateTicker()
                    updatePipParams()
                }

                override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                    if (!current() || pausedByLifecycle) return
                    val suppressedByFocus =
                        playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
                    pausedByAudioFocus = suppressedByFocus
                    if (suppressedByFocus) {
                        stopWaiting()
                        saveCurrentProgress()
                        updatePlayPauseUi(false)
                        updateTicker()
                        updatePipParams()
                    } else if (wantsPlay && exo.playWhenReady) {
                        updatePlayPauseUi(exo.playbackState != Player.STATE_ENDED)
                        if (!firstFrame || exo.playbackState == Player.STATE_BUFFERING) startWaiting()
                        updateTicker()
                        updatePipParams()
                    }
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (!current() || pausedByLifecycle) return
                    if (!playWhenReady && exo.playerError == null && reportedError == null) {
                        if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) {
                            // 音频焦点丢失采用暂停/恢复保留 ExoPlayer 实例，不销毁解码器。
                            pausedByAudioFocus = true
                            wantsPlay = false
                            stopWaiting()
                            saveCurrentProgress()
                            updatePlayPauseUi(false)
                            updateTicker()
                            updatePipParams()
                            return
                        }
                        // 耳机拔出或外部停止需要断流，避开播放器事件分发栈。
                        wantsPlay = false
                        main.post { if (current() && !wantsPlay) suspendPlayback() }
                    } else if (playWhenReady) {
                        pausedByAudioFocus = false
                        wantsPlay = true
                        updatePlayPauseUi(canPlay && exo.playbackState != Player.STATE_ENDED)
                        if (canPlay && (!firstFrame || exo.playbackState == Player.STATE_BUFFERING)) startWaiting()
                        updateTicker()
                        updatePipParams()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (!current()) return
                    val kind = mobileFailure(error)
                    reportedError = kind
                    if (!canPlay) handleFailure(kind)
                    else main.post { if (current()) handleFailure(kind) }
                }
            }
            exo.addAnalyticsListener(object : AnalyticsListener {
                override fun onVideoDecoderInitialized(
                    eventTime: AnalyticsListener.EventTime, decoderName: String,
                    initializedTimestampMs: Long, initializationDurationMs: Long,
                ) {
                    if (player === exo && ticket == playGeneration) this@MobilePlayerActivity.decoderName = decoderName
                }
            })
            listener = events
            exo.addListener(events)
            attachPlayerSurfaceToPage(episodeIndex)
            if (surfaceAttachedPosition == episodeIndex) {
                playerView.player = exo
            }
            exo.setMediaSource(factory.createMediaSource(item))
            currentAttachedEpisodeId = epId
            exo.playbackParameters = PlaybackParameters(activeSpeed)
            if (pendingPositionMs > 0L) exo.seekTo(pendingPositionMs)
            exo.prepare()
            exo.playWhenReady = wantsPlay && !pausedByLifecycle
            audioEnhancer.apply(exo.audioSessionId, runtime.prefs.audioLevel)
        } catch (err: RuntimeException) {
            handleFailure(mobileFailure(err))
        }
    }

    /** 无下一集时只允许用户手动重播，迟到目录和生命周期恢复都不能重启本集。 */
    private fun onPlaybackEnded() {
        stopWaiting()
        updatePlayPauseUi(false)
        if (canPlay && episodeIndex + 1 < (detail?.episodes?.size ?: 0)) {
            episodePager.setCurrentItem(episodeIndex + 1, true)
        } else {
            ended = true
            wantsPlay = false
            prefetcher.cancel()
        }
    }

    private fun handleFailure(
        kind: MobileFailure, model: StreamLadder? = null, attempted: Rendition? = null,
        rejectedTrack: VideoTracks.Track? = null,
    ) {
        if (destroyed || recovery.terminal || ended) return
        if (isFinishing) {
            prefetcher.cancel()
            releasePlayer()
            return
        }
        // 即使用户已暂停，也先提取失败上下文并释放全部资源。仅下一次派发可以延后。
        val stream = openedStream ?: suspendedStream
        val failed = attempted ?: stream?.rendition
        val ladder = model ?: stream?.let { StreamLadder(it.tiers, thumbs = it.thumbs, decoderFallbackUsed = it.decoderFallbackUsed) }
        if (ladder?.decoderFallbackUsed == true) recovery.compatQueried = true
        if (ladder != null) currentTiers = ladder.renditions
        if (firstFrame) {
            saveCurrentProgress()
            pendingPositionMs = player?.currentPosition?.coerceAtLeast(0L) ?: pendingPositionMs
        }
        val hadCas = casAppliedThisSession
        val canUseSoftware = kind == MobileFailure.VIDEO && !recovery.softwareRetried &&
            stream != null && stream.softwareDecoders.isNotEmpty() &&
            decoderName != null && decoderName !in stream.softwareDecoders
        val retryStream = if (canPlay && (canUseSoftware ||
                (kind == MobileFailure.EFFECT && hadCas && !recovery.casDisabled)))
            stream?.reopen(runtime.http) else null
        prefetcher.cancel()
        releasePlayer()
        if (recovery.exhausted) {
            retryStream?.close()
            finishPlayback(kind)
            return
        }
        val anotherTier = currentTiers.any {
            it.playbackKey() != failed?.playbackKey() && it.playbackKey() !in recovery.failedTiers &&
                stablePlaybackUrl(it.url) !in recovery.failedUrls
        }
        if (retryStream != null && (!canUseSoftware || !anotherTier) && recovery.beginAttempt()) {
            if (canUseSoftware) {
                recovery.exclude(retryStream.rendition, retryStream.track, resourceOnly = false)
                recovery.softwareRetried = true
                softwareOnly = true
            } else recovery.casDisabled = true
            if (!recovery.noticeShown) {
                recovery.noticeShown = true
                loadingText.text = if (canUseSoftware) "正在切换系统软件解码…" else "本次播放关闭画面锐化后重试…"
            }
            loadingBox.visibility = View.VISIBLE
            startWaiting()
            attachOpenedStream(retryStream, requestedEpisodeId!!, ++playGeneration)
            return
        }
        retryStream?.close()
        val next = when (kind) {
            MobileFailure.EFFECT -> if (hadCas && !recovery.casDisabled && failed != null) {
                recovery.casDisabled = true
                OpenRequest(failed.url, ladder, false)
            } else null
            MobileFailure.NETWORK, MobileFailure.EXPIRED -> if (!recovery.networkRefreshed) {
                recovery.networkRefreshed = true
                OpenRequest(failed?.url, null, false)
            } else null
            MobileFailure.VIDEO, MobileFailure.UNSUPPORTED, MobileFailure.RESOURCE -> {
                // 头部缺轨或模型误标不代表同规格的其他资源无法解码。
                if (failed != null) {
                    if (rejectedTrack != null) recovery.rejectTrack(failed, rejectedTrack)
                    else recovery.exclude(failed, stream?.track, resourceOnly = kind != MobileFailure.VIDEO)
                }
                val remaining = currentTiers.any {
                    it.playbackKey() !in recovery.failedTiers && stablePlaybackUrl(it.url) !in recovery.failedUrls
                }
                when {
                    failed != null && remaining -> OpenRequest(null, ladder, false)
                    ladder?.decoderFallbackUsed == false && !recovery.compatQueried -> OpenRequest(null, null, true)
                    else -> null
                }
            }
            else -> null
        }
        if (next == null) {
            finishPlayback(kind)
            return
        }
        if (!recovery.noticeShown) {
            recovery.noticeShown = true
            loadingText.text = when (kind) {
                MobileFailure.EFFECT -> "本次播放关闭画面锐化后重试…"
                MobileFailure.NETWORK, MobileFailure.EXPIRED -> "正在重新获取播放地址…"
                else -> "正在尝试其他可用画质…"
            }
        }
        loadingBox.visibility = if (canPlay) View.VISIBLE else View.GONE
        beginOpen(next)
    }

    private fun finishPlayback(kind: MobileFailure) {
        recovery.terminal = true
        wantsPlay = false
        prefetcher.cancel()
        releasePlayer()
        if (requestedEpisodeId == null) {
            detailGeneration++
            detailScope?.cancel()
            detailScope = null
        }
        loadingBox.visibility = View.GONE
        qualityBadge.text = "播放已停止"
        updatePlayPauseUi(false)
        if (kind != MobileFailure.CANCELLED) {
            errorDescText.text = kind.message
            errorBox.visibility = View.VISIBLE
        }
    }

    private fun prefetchNextEpisodeIfNeeded(p: Player, pos: Long, dur: Long) {
        if (prefetchStarted || !firstFrame || !canPlay) return
        val next = detail?.episodes?.getOrNull(episodeIndex + 1) ?: return
        if (!PrefetchPolicy.canStart(pos, dur, p.playbackParameters.speed,
                SystemClock.elapsedRealtime() - stableSince, p.bufferedPosition - pos)) return
        if (runtime.repository.shouldDeferPlaybackPrefetch()) return
        prefetchStarted = true
        prefetcher.prefetch(next, runtime.prefs.preferredQuality)
    }

    private fun cancelSideRequests() {
        hotScope?.cancel()
        hotScope = null
        castScope?.cancel()
        castScope = null
        commentScope?.cancel()
        commentScope = null
        if (::previewBox.isInitialized) hidePreview()
    }

    private fun releasePlayer() {
        playGeneration++
        cancelSideRequests()
        reportedError = null
        inFlightOpen = null
        activePlayScope?.cancel()
        activePlayScope = null
        pendingOpen = null
        stopWaiting()
        main.removeCallbacks(progressTicker)
        firstFrame = false
        pausedByAudioFocus = false
        userScrubbing = false
        if (::playerView.isInitialized) playerView.setBackgroundColor(Color.TRANSPARENT)
        if (::episodePager.isInitialized) syncCurrentPageWatermark()
        prefetchStarted = false
        currentAttachedEpisodeId = null
        decoderName = null
        suspendedStream?.close()
        suspendedStream = null
        suspendedAfterFrame = false
        casAppliedThisSession = false
        val old = player
        player = null
        val closing = openedStream
        openedStream = null
        val events = listener
        listener = null
        // #148：保留 Surface 到 release 完成。RemoteVideo.close 只取消所持 Call，不依赖即将停机的线程池。
        val start = SystemClock.elapsedRealtime()
        // 先取消在途分段读取，避免 release 等待阻塞中的网络线程。
        closing?.close()
        try {
            if (events != null) old?.removeListener(events)
            old?.release()
        } finally {
            try {
                if (old != null) playerView.player = null
            } finally {
                audioEnhancer.release()
            }
        }
        val elapsed = SystemClock.elapsedRealtime() - start
        if (elapsed > 200) android.util.Log.w("MobilePlayer", "播放器释放耗时 ${elapsed}ms")
        updatePipParams()
    }

    private fun checkSkipOutro(posMs: Long, durMs: Long) {
        // 跳过最多四分之一，至少实际播放十秒，避免片头定位后立即连续翻集。
        if (durMs <= 15_000L || posMs < 10_000L || outroSkippedForEp ||
            SystemClock.elapsedRealtime() - stableSince < 10_000L) return
        val outroSec = outroSeconds
        if (outroSec > 0 && durMs - posMs in 1..minOf(outroSec * 1000L, durMs / 4)) {
            outroSkippedForEp = true
            val total = detail?.episodes?.size ?: 0
            if (episodeIndex < total - 1) {
                Toast.makeText(this, "已为您自动跳过片尾", Toast.LENGTH_SHORT).show()
                episodePager.setCurrentItem(episodeIndex + 1, true)
            }
        }
    }

    private fun loadDanmaku(epId: String) {
        if (!danmakuEnabled || !canPlay) return
        val p = player ?: return
        val duration = p.duration.takeIf { it in 1..86_400_000L } ?: return
        val pos = p.currentPosition.coerceAtLeast(0L)
        if (lastDanmakuLoadEp != epId || pos < lastDanmakuPosition - 1_500L ||
            pos > lastDanmakuPosition + 5_000L) {
            // 跨窗口拖动时从目标时间重新请求，不逐页追赶或扫描整集。
            commentScope?.cancel()
            commentScope = null
            lastDanmakuLoadEp = epId
            nextDanmakuMs = (pos - 300L).coerceAtLeast(0L)
            danmakuCursor = ""
            danmakuView.setItems(emptyList())
        }
        lastDanmakuPosition = pos
        if (commentScope != null) return
        val start = nextDanmakuMs
        if (start >= duration || start > p.currentPosition + 3000L) return
        val cursor = danmakuCursor
        val scope = RequestScope().also { commentScope = it }
        auxExecutor.execute {
            val result = runCatching {
                val json = scope.run { timedComments.read(series.id, epId, start, duration, cursor) }
                val arr = json.getJSONArray("items")
                val items = List(arr.length()) { i ->
                    val item = arr.getJSONObject(i)
                    MobileDanmakuView.Item(item.getString("id"), item.getString("text"), item.getLong("timeMS"))
                }
                json to items
            }
            main.post {
                if (destroyed || isFinishing || commentScope !== scope || epId != requestedEpisodeId) return@post
                commentScope = null
                // 失败后停止本轮弹幕请求，不能由进度定时器反复重试。
                nextDanmakuMs = Long.MAX_VALUE
                result.onSuccess { (json, items) ->
                    if (start == 0L) danmakuView.setItems(items) else danmakuView.appendItems(items)
                    val next = json.optLong("nextMS")
                    if (next > start && next < duration) {
                        nextDanmakuMs = next
                        danmakuCursor = if (json.optBoolean("hasMore")) json.optString("nextCursor") else ""
                    }
                }
            }
        }
    }

    private fun hidePreview() {
        previewBox.visibility = View.GONE
        previewThumb.setImageDrawable(null)
        seekPreview.cancel()
        lastPreviewMs = -100L
        lastSeekSecond = -1L
    }

    private fun showSeekPreviewAt(positionMs: Long) {
        if (!canPlay || !previewEnabled || (player?.duration ?: 0L) <= 0) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastPreviewMs < 80L) return
        lastPreviewMs = now
        val thumbs = openedStream?.thumbs ?: return
        previewBox.visibility = View.VISIBLE
        previewTimeText.text = formatTime(positionMs)
        seekPreview.loadFrame(thumbs, positionMs) { bmp ->
            if (bmp != null) previewThumb.setImageBitmap(bmp)
        }
    }

    private fun isInPipMode(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode

    private fun dismissActiveDialog() {
        val current = activeDialog
        activeDialog = null
        if (current != null && current.isShowing) {
            runCatching { current.dismiss() }
        }
    }

    private fun showTrackedDialog(
        builder: AlertDialog.Builder,
        onDismiss: (() -> Unit)? = null,
    ): AlertDialog? {
        if (destroyed || isFinishing || isDestroyed || isInPipMode()) return null
        dismissActiveDialog()
        val dialog = MobileStyle.showDialog(builder)
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
            onDismiss?.invoke()
        }
        return dialog
    }

    private fun currentEpisodeIdOrNull(): String? =
        detail?.episodes?.getOrNull(episodeIndex)
            ?: requestedEpisodeId
            ?: intentFirstEpisodeId?.takeIf { episodeIndex == 0 }

    private fun showEpisodesDialog() {
        val d = detail
        if (d == null) {
            Toast.makeText(this, "正在加载剧集目录…", Toast.LENGTH_SHORT).show()
            return
        }
        val dp = { v: Int -> MobileStyle.dp(this, v) }
        val cols = if (resources.configuration.smallestScreenWidthDp >= 600) 8 else 5
        val grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(context, cols)
            setPadding(dp(10), dp(6), dp(10), dp(10))
            adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun getItemCount() = d.episodes.size

                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                    val label = TextView(parent.context).apply {
                        textSize = 14f
                        gravity = Gravity.CENTER
                        layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)).apply {
                            setMargins(dp(4), dp(4), dp(4), dp(4))
                        }
                    }
                    return object : RecyclerView.ViewHolder(label) {}
                }

                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                    val selected = position == episodeIndex
                    (holder.itemView as TextView).apply {
                        text = (position + 1).toString()
                        typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                        setTextColor(if (selected) Color.WHITE else MobileStyle.textPrimary)
                        background = if (selected) MobileStyle.coralGradientBg(8, context)
                            else MobileStyle.roundedBg(MobileStyle.bgSurface, 8, context, MobileStyle.border)
                        setOnClickListener {
                            dismissActiveDialog()
                            playEpisode(position, 0L)
                        }
                    }
                }
            }
            scrollToPosition(episodeIndex)
        }
        episodeGrid = grid
        val shown = showTrackedDialog(
            MobileStyle.dialogBuilder(this)
                .setTitle("选集（共 ${d.episodes.size} 集）")
                .setView(grid)
                .setNegativeButton("关闭", null),
            onDismiss = { if (episodeGrid === grid) episodeGrid = null },
        )
        if (shown == null && episodeGrid === grid) episodeGrid = null
    }

    private fun showSpeedPickerDialog() {
        val speeds = PlaybackSpeed.options
        showTrackedDialog(
            MobileStyle.dialogBuilder(this)
                .setTitle("选择播放倍速（仅本剧记忆）")
                .setItems(speeds.map { PlaybackSpeed.label(it) }.toTypedArray()) { _, i ->
                    userMutatedSpeed = true
                    activeSpeed = speeds[i]
                    speedBtn.text = PlaybackSpeed.label(activeSpeed)
                    player?.playbackParameters = PlaybackParameters(activeSpeed)
                    val old = runtime.prefs.seriesOverride(series.id) ?: MobileSeriesOverride()
                    runtime.prefs.saveSeriesOverride(series.id, old.copy(speed = activeSpeed))
                }
                .setNegativeButton("关闭", null),
        )
    }

    private fun showQualityPickerDialog() {
        val opts = mutableListOf<Pair<String, () -> Unit>>()
        val pickerTiers = availablePickerTiers.ifEmpty { currentTiers }
        pickerTiers.forEach { tier ->
            val currentFlag = if (tier.url == activeRendition?.url) " [当前]" else ""
            opts += ("${MobileStreamOpener.formatRenditionLabel(tier)}$currentFlag" to {
                if (tier.url == activeRendition?.url) {
                    Toast.makeText(this, "当前已是该清晰度", Toast.LENGTH_SHORT).show()
                } else {
                    val targetPref = when {
                        tier.quality > 720 -> 1080
                        tier.quality > 480 -> 720
                        tier.quality > 0 -> 480
                        else -> runtime.prefs.preferredQuality
                    }
                    runtime.prefs.preferredQuality = targetPref
                    prefetcher.cancel()
                    qualityChipBtn.text = if (tier.quality > 0) "${tier.quality}P" else "画质"
                    val pos = (player?.currentPosition ?: pendingPositionMs).coerceAtLeast(0L)
                    playEpisode(episodeIndex, pos, tier.url)
                }
            })
        }
        val missing1080 = pickerTiers.none { it.quality >= 1080 }
        MobilePrefsStore.qualityOptions.forEach { q ->
            if (q == 1080 && missing1080) {
                opts += ("优先 1080P 超清（重新获取超清片源）" to {
                    runtime.prefs.preferredQuality = 1080
                    prefetcher.cancel()
                    Toast.makeText(this, "正在切换并尝试获取 1080P 超清…", Toast.LENGTH_SHORT).show()
                    val pos = (player?.currentPosition ?: pendingPositionMs).coerceAtLeast(0L)
                    playEpisode(episodeIndex, pos, null)
                })
            } else if (pickerTiers.none { it.quality == q } || q != runtime.prefs.preferredQuality) {
                val prefFlag = if (q == runtime.prefs.preferredQuality) " [当前偏好]" else ""
                opts += ("默认画质：${q}P$prefFlag" to {
                    runtime.prefs.preferredQuality = q
                    prefetcher.cancel()
                    val pos = (player?.currentPosition ?: pendingPositionMs).coerceAtLeast(0L)
                    playEpisode(episodeIndex, pos, null)
                })
            }
        }
        if (opts.isEmpty()) {
            Toast.makeText(this, "当前暂无可切换的清晰度", Toast.LENGTH_SHORT).show()
            return
        }
        showTrackedDialog(
            MobileStyle.dialogBuilder(this)
                .setTitle("选择清晰度（当前偏好 ${runtime.prefs.preferredQuality}P）")
                .setItems(opts.map { it.first }.toTypedArray()) { _, i -> opts[i].second() }
                .setNegativeButton("关闭", null),
        )
    }

    private fun showQualityAndEffectsDialog() {
        val opts = mutableListOf<Pair<String, () -> Unit>>()
        val currentQualityLabel = activeRendition?.let(MobileStreamOpener::formatRenditionLabel)
            ?: "${runtime.prefs.preferredQuality}P"
        opts += ("清晰度切换：$currentQualityLabel  >" to { showQualityPickerDialog() })
        opts += ("画面铺设：${activeFrameMode.label}" to { showFrameModeDialog() })
        opts += ("CAS 画面锐化：${runtime.prefs.casLevel.label}" to {
            val levels = MobileCasLevel.entries
            val next = levels[(levels.indexOf(runtime.prefs.casLevel) + 1) % levels.size]
            runtime.prefs.casLevel = next
            val pos = (player?.currentPosition ?: pendingPositionMs).coerceAtLeast(0L)
            Toast.makeText(this, "CAS 锐化已设为「${next.label}」，正在重新应用…", Toast.LENGTH_SHORT).show()
            playEpisode(episodeIndex, pos, activeRendition?.url)
        })
        opts += ("人声清晰增益：${runtime.prefs.audioLevel.label}" to {
            val levels = MobileAudioLevel.entries
            val next = levels[(levels.indexOf(runtime.prefs.audioLevel) + 1) % levels.size]
            runtime.prefs.audioLevel = next
            player?.let { audioEnhancer.apply(it.audioSessionId, next) }
            Toast.makeText(this, "人声增益已设为：${next.label}", Toast.LENGTH_SHORT).show()
        })
        opts += ("倍速设置：${PlaybackSpeed.label(activeSpeed)}" to { showSpeedPickerDialog() })
        opts += ("本剧跳过片头片尾定制" to {
            val cur = runtime.prefs.seriesOverride(series.id)
            val skipOpts = MobilePrefsStore.skipOptions
            val labels = skipOpts.map { if (it == 0) "不跳过" else "跳过 ${it}s" }.toTypedArray()
            showTrackedDialog(
                MobileStyle.dialogBuilder(this)
                    .setTitle("设置本剧片头跳过")
                    .setItems(labels) { _, i ->
                        showTrackedDialog(
                            MobileStyle.dialogBuilder(this)
                                .setTitle("设置本剧片尾跳过")
                                .setItems(labels) { _, o ->
                                    userMutatedSkip = true
                                    runtime.prefs.saveSeriesOverride(
                                        series.id,
                                        (cur ?: MobileSeriesOverride()).copy(
                                            skipIntroSeconds = skipOpts[i],
                                            skipOutroSeconds = skipOpts[o],
                                        ),
                                    )
                                    introSeconds = skipOpts[i]
                                    outroSeconds = skipOpts[o]
                                    Toast.makeText(this, "已保存本剧专属片头片尾跳过设定", Toast.LENGTH_SHORT).show()
                                }
                                .setNegativeButton("取消", null),
                        )
                    }
                    .setNegativeButton("取消", null),
            )
        })
        opts += ("系列季与关联推荐" to { showRelatedDialog() })
        opts += ("添加当前时刻场景书签" to {
            val epId = currentEpisodeIdOrNull()
            if (epId.isNullOrBlank()) {
                Toast.makeText(this, "正在加载剧集目录…", Toast.LENGTH_SHORT).show()
                return@to
            }
            val pos = (player?.currentPosition ?: pendingPositionMs).coerceAtLeast(0L)
            runtime.prefs.addBookmark(MobileBookmark(series, episodeIndex, epId, pos, System.currentTimeMillis()))
            Toast.makeText(this, "已打标第 ${episodeIndex + 1} 集 ${formatTime(pos)} 精彩瞬间", Toast.LENGTH_SHORT).show()
        })

        showTrackedDialog(
            MobileStyle.dialogBuilder(this)
                .setTitle("画质与视听增强")
                .setItems(opts.map { it.first }.toTypedArray()) { _, i -> opts[i].second() }
                .setNegativeButton("关闭", null),
        )
    }

    private fun currentPage(ticket: Long) = !destroyed && !isFinishing && !isDestroyed &&
        !pausedByLifecycle && !isInPipMode() && playGeneration == ticket

    private fun showCommentsDialog() {
        val ticket = playGeneration
        val epId = currentEpisodeIdOrNull()
        val enabled = !runtime.prefs.danmakuEnabled
        val options = arrayOf(
            if (runtime.prefs.danmakuEnabled) "关闭实时弹幕" else "开启实时弹幕",
            "查看本剧精选评论与热议",
        )
        showTrackedDialog(
            MobileStyle.dialogBuilder(this)
                .setTitle("评论与弹幕")
                .setItems(options) { _, which ->
                    if (which == 0) {
                        runtime.prefs.danmakuEnabled = enabled
                        danmakuEnabled = enabled
                        danmakuView.setDanmakuEnabled(enabled)
                        if (enabled && firstFrame) currentAttachedEpisodeId?.let(::loadDanmaku)
                        else if (!enabled) {
                            commentScope?.cancel()
                            commentScope = null
                            lastDanmakuLoadEp = ""
                        }
                        Toast.makeText(this, if (enabled) "弹幕已开启" else "弹幕已关闭", Toast.LENGTH_SHORT).show()
                    } else {
                        if (epId.isNullOrBlank()) {
                            Toast.makeText(this, "正在加载剧集目录…", Toast.LENGTH_SHORT).show()
                            return@setItems
                        }
                        if (!currentPage(ticket) || (requestedEpisodeId != null && requestedEpisodeId != epId)) return@setItems
                        hotScope?.cancel()
                        val scope = RequestScope().also { hotScope = it }
                        Toast.makeText(this, "正在读取热门剧评…", Toast.LENGTH_SHORT).show()
                        auxExecutor.execute {
                            runCatching { scope.run { publicComments.read(series.id, epId) } }
                                .onSuccess { json ->
                                    val rating = json.optDouble("rating", 0.0)
                                    val ratingCount = json.optInt("ratingCount", 0)
                                    val lines = buildList {
                                        if (rating > 0.0 && ratingCount > 0) {
                                            add("★ 综合评分 ${String.format(java.util.Locale.CHINA, "%.1f", rating)} 分（${ratingCount} 条点评）")
                                        }
                                        val reviewArr = json.optJSONObject("reviews")?.optJSONArray("items")
                                        if (reviewArr != null && reviewArr.length() > 0) {
                                            add("── 剧集口碑点评 ──")
                                            for (i in 0 until reviewArr.length()) {
                                                val c = reviewArr.optJSONObject(i) ?: continue
                                                val author = c.optString("author").ifBlank { "观众" }
                                                val score = c.optString("scoreText").ifBlank {
                                                    val r = c.optDouble("rating", 0.0)
                                                    if (r > 0.0) "${r.toInt()}分" else ""
                                                }
                                                val likes = c.optInt("likes", 0)
                                                val meta = listOfNotNull(
                                                    score.takeIf { it.isNotBlank() }?.let { "评分 $it" },
                                                    likes.takeIf { it > 0 }?.let { "赞 $it" },
                                                ).joinToString(" · ")
                                                val text = CommentEmojiText.replaceBracketEmojis(c.optString("content"))
                                                add(if (meta.isNotEmpty()) "【$author】($meta)\n$text" else "【$author】\n$text")
                                            }
                                        }
                                        val arr = json.optJSONObject("comments")?.optJSONArray("items")
                                        if (arr != null && arr.length() > 0) {
                                            if (reviewArr != null && reviewArr.length() > 0) add("── 本集热评 ──")
                                            for (i in 0 until arr.length()) {
                                                val c = arr.optJSONObject(i) ?: continue
                                                val author = c.optString("author").ifBlank { "观众" }
                                                val likes = c.optInt("likes", 0)
                                                val likeTag = if (likes > 0) "（赞 $likes）" else ""
                                                val text = CommentEmojiText.replaceBracketEmojis(c.optString("content"))
                                                add("【$author】$likeTag\n$text")
                                            }
                                        }
                                    }
                                    val commentCount = (json.optJSONObject("reviews")?.optJSONArray("items")?.length() ?: 0) +
                                        (json.optJSONObject("comments")?.optJSONArray("items")?.length() ?: 0)
                                    main.post {
                                        if (!currentPage(ticket) || hotScope !== scope ||
                                            (requestedEpisodeId != null && requestedEpisodeId != epId)
                                        ) return@post
                                        hotScope = null
                                        val tv = TextView(this).apply {
                                            text = if (lines.isEmpty()) "暂无公开热评" else lines.joinToString("\n\n")
                                            textSize = 14f
                                            setLineSpacing(0f, 1.25f)
                                            setTextColor(MobileStyle.textPrimary)
                                            setPadding(
                                                MobileStyle.dp(this@MobilePlayerActivity, 16),
                                                MobileStyle.dp(this@MobilePlayerActivity, 12),
                                                MobileStyle.dp(this@MobilePlayerActivity, 16),
                                                MobileStyle.dp(this@MobilePlayerActivity, 12),
                                            )
                                        }
                                        showTrackedDialog(
                                            MobileStyle.dialogBuilder(this)
                                                .setTitle("热门剧评（${commentCount}）")
                                                .setView(ScrollView(this).apply { addView(tv) })
                                                .setPositiveButton("关闭", null),
                                        )
                                    }
                                }
                                .onFailure { err ->
                                    main.post {
                                        if (!currentPage(ticket) || hotScope !== scope ||
                                            (requestedEpisodeId != null && requestedEpisodeId != epId)
                                        ) return@post
                                        hotScope = null
                                        Toast.makeText(this, err.message ?: "读取失败", Toast.LENGTH_SHORT).show()
                                    }
                                }
                        }
                    }
                }
                .setNegativeButton("关闭", null),
        )
    }

    private fun refreshUpcomingBanner() {
        val work = nextUpcoming
        if (work == null) {
            upcomingText.text = ""
            return
        }
        val state = runtime.account.reservationLabel(work)
        val locked = state == "已预约" || state == "预约中…"
        upcomingText.text = when (state) {
            "已预约" -> "下一季《${work.series.title}》待上线 · ✓ 已预约"
            "预约中…" -> "下一季《${work.series.title}》· 预约中…"
            else -> "下一季《${work.series.title}》待上线 · 预约 ›"
        }
        upcomingBanner.isEnabled = !locked
        upcomingBanner.isClickable = !locked
        upcomingBanner.alpha = if (locked) 0.72f else 1f
        upcomingBanner.background = MobileStyle.roundedBg(
            if (locked) 0xB8142620.toInt() else 0xB8181B26.toInt(),
            16,
            this,
            if (locked) MobileStyle.overlaySuccessBorder else MobileStyle.overlayAccentBorder,
        )
    }

    private fun showRelatedDialog() {
        val list = relatedCache
        if (list.isEmpty()) {
            Toast.makeText(this, "暂无系列季或关联短剧", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = list.map { work ->
            if (work.upcoming) {
                val state = runtime.account.reservationLabel(work)
                val badge = if (state == "已预约") "✓ 已预约" else state
                "${work.series.title}（${listOf(work.season, badge).filter { it.isNotBlank() }.joinToString(" · ")}）"
            } else {
                "${work.series.title}（${work.label}）"
            }
        }.toTypedArray()
        showTrackedDialog(
            MobileStyle.dialogBuilder(this)
                .setTitle("系列季与关联推荐")
                .setItems(labels) { _, idx ->
                    val work = list[idx]
                    if (work.upcoming) {
                        if (runtime.account.isReserved(work.series.id)) {
                            Toast.makeText(this, "《${work.series.title}》已预约，上线后自动提醒", Toast.LENGTH_SHORT).show()
                        } else if (runtime.account.isReserving(work.series.id)) {
                            Toast.makeText(this, "正在预约《${work.series.title}》，请稍候", Toast.LENGTH_SHORT).show()
                        } else {
                            runtime.account.reserveWork(work) { res ->
                                refreshUpcomingBanner()
                                res.onSuccess { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
                                    .onFailure { Toast.makeText(this, it.message ?: "预约失败", Toast.LENGTH_SHORT).show() }
                            }
                            refreshUpcomingBanner()
                        }
                    } else {
                        runtime.openPlayer(this, work.series)
                        finish()
                    }
                }
                .setNegativeButton("关闭", null),
        )
    }

    private fun castCurrentToTv() {
        val url = runtime.prefs.tvConsoleUrl
        if (url.isBlank()) {
            Toast.makeText(this, "请先在主页「我的」配置电视控制台地址", Toast.LENGTH_SHORT).show()
            return
        }
        val ticket = playGeneration
        if (!currentPage(ticket)) return
        castScope?.cancel()
        val scope = CastScope().also { castScope = it }
        val client = TvCastClient(runtime.http.newBuilder().addInterceptor { chain ->
            // 先登记再校验，取消后禁止发送下一步请求。
            scope.activeCall = chain.call()
            RequestScope.ensureActive()
            chain.proceed(chain.request())
        }.build())
        Toast.makeText(this, "正在推送至电视端…", Toast.LENGTH_SHORT).show()
        auxExecutor.execute {
            val result = runCatching { scope.requests.run { client.castSeriesToTv(url, series) } }
            main.post {
                if (!currentPage(ticket) || castScope !== scope) return@post
                castScope = null
                val message = result.getOrElse { it.message ?: "投屏失败" }
                Toast.makeText(this, message, if (result.isSuccess) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun buildPipParams(autoEnter: Boolean): PictureInPictureParams {
        val params = PictureInPictureParams.Builder()
        val size = player?.videoSize
        if (size != null && size.width > 0 && size.height > 0) {
            val ratio = (size.width * size.pixelWidthHeightRatio / size.height).coerceIn(0.42f, 2.38f)
            params.setAspectRatio(Rational((ratio * 1000).toInt(), 1000))
        }
        if (::playerView.isInitialized && playerView.width > 0 && playerView.height > 0) {
            val sourceRect = Rect()
            if (playerView.getGlobalVisibleRect(sourceRect) && !sourceRect.isEmpty) {
                params.setSourceRectHint(sourceRect)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (autoEnter) {
                params.setAutoEnterEnabled(true)
            } else {
                params.setAutoEnterEnabled(false)
            }
        }
        return params.build()
    }

    private fun updatePipParams() {
        if (destroyed || isFinishing || isDestroyed) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        val autoEnter = canPlay && player?.isPlaying == true && !pausedByAudioFocus
        runCatching { setPictureInPictureParams(buildPipParams(autoEnter)) }
    }

    private fun enterPipMode() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            Toast.makeText(this, "当前设备不支持画中画", Toast.LENGTH_SHORT).show()
            return
        }
        dismissActiveDialog()
        if (!runCatching { enterPictureInPictureMode(buildPipParams(autoEnter = true)) }.getOrDefault(false)) {
            Toast.makeText(this, "暂时无法进入画中画", Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyAndSaveFrameMode(mode: VideoFrameMode, asDefault: Boolean = false) {
        userMutatedFrameMode = true
        activeFrameMode = mode
        if (::frameModeBtn.isInitialized) frameModeBtn.text = mode.shortLabel
        if (::playerView.isInitialized) playerView.applyFrameMode(mode)
        val cur = runtime.prefs.seriesOverride(series.id)
        if (asDefault) {
            runtime.prefs.defaultFrameMode = mode
            runtime.prefs.saveSeriesOverride(series.id, cur?.copy(frameMode = null))
            Toast.makeText(this, "已设为全局默认铺设：${mode.label}", Toast.LENGTH_SHORT).show()
        } else {
            runtime.prefs.saveSeriesOverride(
                series.id,
                (cur ?: MobileSeriesOverride()).copy(frameMode = mode),
            )
            Toast.makeText(this, "本剧画面铺设已切换为：${mode.label}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showFrameModeDialog() {
        val modes = VideoFrameMode.entries
        val labels = modes.map { mode ->
            val cur = if (mode == activeFrameMode) " [当前]" else ""
            "${mode.label}$cur — ${mode.description}"
        }.toTypedArray()
        showTrackedDialog(
            MobileStyle.dialogBuilder(this)
                .setTitle("视频铺设类型")
                .setItems(labels) { _, idx ->
                    applyAndSaveFrameMode(modes[idx], asDefault = false)
                }
                .setNeutralButton("设为全局默认") { _, _ ->
                    applyAndSaveFrameMode(activeFrameMode, asDefault = true)
                }
                .setNegativeButton("关闭", null),
        )
    }

    private fun applyImmersiveSystemBars() {
        val win = window ?: return
        val controller = WindowCompat.getInsetsController(win, win.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (isLandscape || locked || !controlsVisible) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyImmersiveSystemBars()
        if (::playerView.isInitialized) {
            playerView.post {
                if (!destroyed && ::playerView.isInitialized) {
                    playerView.applyFrameMode(activeFrameMode)
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveSystemBars()
    }

    private fun toggleOrientation() {
        requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    private fun togglePlayPause() {
        if (destroyed || isFinishing || pausedByLifecycle) return
        when {
            recovery.terminal -> playEpisode(pendingEpisodeIndex, pendingPositionMs)
            ended || player?.playbackState == Player.STATE_ENDED -> playEpisode(episodeIndex, 0L)
            wantsPlay -> {
                wantsPlay = false
                suspendPlayback()
            }
            else -> {
                wantsPlay = true
                continuePlayback()
            }
        }
    }

    private fun saveCurrentProgress() {
        val epId = currentAttachedEpisodeId ?: return
        val p = player ?: return
        if (!firstFrame || epId != requestedEpisodeId || p.currentMediaItem?.mediaId != "$epId-$playGeneration") return
        val pos = p.currentPosition
        val dur = p.duration
        if (pos <= 0 || dur <= 0 || pos > dur || lastSaved == (epId to pos)) return
        lastSaved = epId to pos
        val index = episodeIndex
        val item = series
        val store = runtime.prefs
        store.recordHistory(item, index, epId, pos)
        runtime.account.uploadProgress(item, epId, index, pos, dur, detail?.episodes?.size ?: 0)
    }

    private fun scheduleHideHud(delayMs: Long) {
        main.removeCallbacks(hideHudRunnable)
        main.postDelayed(hideHudRunnable, delayMs)
    }

    private fun hideHudImmediately() {
        main.removeCallbacks(hideHudRunnable)
        if (::gestureHud.isInitialized) gestureHud.visibility = View.GONE
    }

    private fun showHud(msg: String, sticky: Boolean = false) {
        main.removeCallbacks(hideHudRunnable)
        gestureHud.text = msg
        gestureHud.visibility = View.VISIBLE
        if (!sticky) scheduleHideHud(900L)
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val m = totalSec / 60L
        val s = totalSec % 60L
        return "%02d:%02d".format(m, s)
    }
}
