// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// 首页试播的数据与播放器适配：将内容接口和 Media3 播放实现接入试播组件。

import android.content.Context
import android.view.View
import androidx.media3.common.*
import androidx.media3.exoplayer.*
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager
import androidx.media3.exoplayer.source.preload.TargetPreloadStatusControl
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.hongguotv.core.*
import java.io.Closeable
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

internal data class TrialClip(
    val detail: Detail,
    val video: RemoteVideo,
    val episodeCount: Int = detail.episodes.size,
    val track: VideoTracks.Track? = null,
    // 实际试播集的集内序号（1 起）：bytevc2 锁定集后移换集后 >1，界面据此改文案。
    val trialEpisodeIndex: Int = 1,
    val rendition: Rendition? = null,
    val tiers: List<Rendition> = emptyList(),
    val verified: VerifiedVideo? = null,
) : Closeable {
    val episodeId
        get() = detail.episodes.first()

    override fun close() = video.close()
}

internal interface FeedBackend : Closeable {
    fun catalog(category: DramaCategory, page: Int): CatalogPage

    fun categoryRecommendations(
        category: DramaCategory,
        page: Int,
        cursor: RecommendationCursor,
    ): CatalogPage = catalog(category, page)

    fun recommendations(page: Int, cursor: RecommendationCursor): CatalogPage =
        catalog(DramaCategory.COMIC, page)

    /** 仅供无新推荐后的主动恢复；category=null 表示推荐来源。 */
    fun resetRecommendations(category: DramaCategory? = null) = Unit

    fun related(series: Series): List<RelatedWork>? = null

    fun detail(series: Series): Detail

    fun prepare(detail: Detail): TrialClip

    fun prefetch(detail: Detail): TrialClip = prepare(detail)

    fun trial(series: Series): TrialClip = prepare(detail(series))

    /** Open an exact episode for uninterrupted homepage watching. */
    fun episode(series: Series, index: Int): TrialClip {
        val full = detail(series)
        require(index in full.episodes.indices) { "该集暂不可用" }
        val prepared = prepare(full.copy(episodes = listOf(full.episodes[index])))
        return prepared.copy(episodeCount = full.episodes.size, trialEpisodeIndex = index + 1)
    }

    fun preload(series: Series): TrialClip = prefetch(detail(series))

    fun shouldDeferPlaybackPrefetch(): Boolean = false

    fun lowerSoftwareQuality(clip: TrialClip): Boolean = false

    fun prefetchEpisode(series: Series, index: Int): TrialClip = episode(series, index)

    /** 首页展示过一部作品时通知后端，供下次冷启动跳过重复内容。 */
    fun noteDisplayed(
        series: Series,
        cursor: RecommendationCursor,
        category: DramaCategory? = null,
    ) = Unit
}

internal class PublicFeedBackend(
    private val quality: Int,
    private val http: OkHttpClient =
        OkHttpClient.Builder()
            .dns(com.hongguotv.core.ResilientDns.shared)
            .connectionPool(feedPool)
            .cookieJar(com.hongguotv.core.MemoryCookies())
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(35, TimeUnit.SECONDS)
            .build(),
    account: AccountCredentials? = null,
    private val startupCache: FeedStartupCache? = null,
    private val playbackSession: PlaybackDeviceSession = PlaybackDeviceSession.shared,
    private val recentSources: PlaybackSourceCache = PlaybackSourceCache(),
    private val safety: PlaybackSafetyPolicy = PlaybackSafetyPolicy(),
    private val decoderMode: ((String) -> VideoDecoderMode)? = null,
    private val qualityRecovery: PlaybackQualityRecovery = PlaybackQualityRecovery(),
    private val autoQualityDowngrade: Boolean = true,
) : FeedBackend {
    companion object {
        // Reuse idle public TLS connections across homepage visits. Dispatchers remain per backend,
        // so cancelling an old page cannot cancel its replacement page's requests.
        private val feedPool = okhttp3.ConnectionPool(3, 2, TimeUnit.MINUTES)
    }

    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    private val repository = ContentRepository(http, playbackSession = playbackSession)
    override fun related(series: Series) = RelatedWorks.ordered(series, repository.related(series.id))

    private val recommendationAccount = account
    private val cacheIdentity =
        account?.let {
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(it.cookie.toByteArray(Charsets.UTF_8))
                .joinToString("") { b -> "%02x".format(b.toInt() and 255) }
        } ?: "guest"
    private data class CachedTrialHint(val hint: TrialHint, val verifiedAt: Long? = null)
    private val trialHints = linkedMapOf<String, CachedTrialHint>()
    private val startupPages = mutableMapOf<String, CatalogPage>()

    private fun rememberHints(page: CatalogPage): CatalogPage {
        synchronized(trialHints) {
            for ((id, hint) in page.trialHints) {
                val previous = trialHints[id]
                val verifiedAt = previous?.verifiedAt?.takeIf { previous.hint.episodeId == hint.episodeId }
                trialHints[id] = CachedTrialHint(hint, verifiedAt)
            }
            while (trialHints.size > 72) trialHints.remove(trialHints.keys.first())
        }
        return page
    }

    private fun <T> timed(stage: String, action: () -> T): T {
        val start = android.os.SystemClock.elapsedRealtime()
        try {
            return action()
        } finally {
            android.util.Log.i(
                "HongguoTV",
                "Home $stage elapsedMs=${android.os.SystemClock.elapsedRealtime()-start}",
            )
        }
    }

    private fun page(
        source: String,
        page: Int,
        cursor: RecommendationCursor,
        fetch: () -> CatalogPage,
    ): CatalogPage {
        if (page == 1) {
            // 冷启动先接上次的分页游标：服务端在没有 session_id 时永远返回同一批冷启动内容，
            // 只有把会话和 offset 带过去才能「下次进来接着刷」。
            if (!cursor.hasProgress) {
                startupCache?.loadCursor(cacheIdentity, source)?.let { saved ->
                    val ok = cursor.restore(saved)
                    android.util.Log.i("HongguoTV", "Home cursor-restore ok=$ok snapshotChars=${saved.length}")
                }
            }
            val resumed = cursor.hasProgress
            android.util.Log.i("HongguoTV", "Home cursor resumed=$resumed")
            if (!resumed)
                startupCache?.load(cacheIdentity, source)?.let { cached ->
                    if (cursor.restoreStarter(cached)) {
                        synchronized(trialHints) { startupPages[source] = cached }
                        android.util.Log.i("HongguoTV", "Home starter-cache hit")
                        return rememberHints(cached)
                    }
                }
        }
        val result = rememberHints(fetch())
        if (page == 1) {
            synchronized(trialHints) { startupPages[source] = result }
            startupCache?.save(cacheIdentity, source, result)
        }
        startupCache?.saveCursor(cacheIdentity, source, cursor.snapshot())
        android.util.Log.i("HongguoTV", "Home cursor-save bytes=${cursor.snapshot().length}")
        return result
    }

    override fun resetRecommendations(category: DramaCategory?) {
        if (closed.get()) return
        val source = category?.route ?: "recommend"
        synchronized(trialHints) { startupPages.remove(source) }
        startupCache?.clearSource(cacheIdentity, source)
    }

    override fun recommendations(page: Int, cursor: RecommendationCursor) =
        timed("recommendations") {
            page("recommend", page, cursor) {
                RecommendationFeed(http, recommendationAccount, cursor, playbackSession = playbackSession).page(page)
            }
        }

    override fun categoryRecommendations(
        category: DramaCategory,
        page: Int,
        cursor: RecommendationCursor,
    ) =
        timed("category") {
            page(category.route, page, cursor) {
                RecommendationFeed(http, recommendationAccount, cursor, category).page(page)
            }
        }

    override fun catalog(category: DramaCategory, page: Int) =
        repository.discover(category, page = page)

    override fun noteDisplayed(
        series: Series,
        cursor: RecommendationCursor,
        category: DramaCategory?,
    ) {
        if (closed.get()) return
        cursor.markSeen(series.id)
        // Update the shared snapshot immediately; disk persistence must not block D-pad input.
        startupCache?.saveCursor(cacheIdentity, category?.route ?: "recommend", cursor.snapshot())
    }

    override fun detail(series: Series) = timed("detail") { repository.detail(series.id) }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun open(id: String, speculative: Boolean = false): OpenedStream {
        val mode = decoderMode?.invoke(id)
        val failureScope = "$id/${mode?.name}"
        return openStream(
            http,
            repository,
            id,
            if (autoQualityDowngrade) qualityRecovery.maximum(id, safety.maxQuality(quality, mode == VideoDecoderMode.SOFTWARE_ONLY)) else quality,
            { !autoQualityDowngrade || safety.accepts(it) && CodecCapabilities.supports(it, failureScope) },
            recentSources,
            initialBytes = 32 * 1024,
            speculative = speculative,
            allowQualityFallback = autoQualityDowngrade,
            preferFullHd = !speculative && quality >= 1080,
            playbackMode = mode,
        ) {
            (!autoQualityDowngrade || qualityRecovery.accepts(id, it)) &&
                (mode == null || acceptsPlaybackTrack(it, safety, mode, failureScope, autoQualityDowngrade))
        } ?: throw java.io.IOException("该作品暂时没有可试播的剧集")
    }

    override fun lowerSoftwareQuality(clip: TrialClip): Boolean =
        autoQualityDowngrade && qualityRecovery.reduce(clip.episodeId, clip.rendition?.quality ?: 0, clip.track, clip.tiers) {
            safety.accepts(it) && CodecCapabilities.supportsCachedOrAssume(it, "${clip.episodeId}/${(decoderMode?.invoke(clip.episodeId) ?: VideoDecoderMode.AUTOMATIC).name}")
        }

    /** 试播集打开结果：流 + 实际集 id + 界面展示序号（1 起）。 */
    private data class OpenedTrial(
        val opened: OpenedStream,
        val episodeId: String,
        val displayIndex: Int,
    )

    // 第一集优先；bytevc2 锁定集（该集无电视可解码档）后移，最多探到第三集并回报实际序号。
    // 全部不可解时给确定性文案，不再报「暂时没有可试播的剧集」。
    private fun openTrialEpisode(series: Series, hint: TrialHint, speculative: Boolean): OpenedTrial {
        try {
            return OpenedTrial(timed("play-address") { open(hint.episodeId, speculative) }, hint.episodeId, 1)
        } catch (problem: NoPlayableQualityException) {
            val full = detail(series)
            val found =
                firstPlayableEpisode(full.episodes, 1) { open(it, speculative) }
                    ?: throw java.io.IOException("该剧暂无电视可解码的清晰度")
            return OpenedTrial(found.first, full.episodes[found.second], found.second + 1)
        }
    }

    override fun prepare(detail: Detail): TrialClip {
        if (detail.episodes.isEmpty()) throw java.io.IOException("该作品暂时没有可试播的剧集")
        val found =
            firstPlayableEpisode(detail.episodes, 0) { open(it) }
                ?: throw java.io.IOException("该剧暂无电视可解码的清晰度")
        return found.first.toTrialClip(detail.copy(episodes = listOf(detail.episodes[found.second])),
            detail.episodes.size, found.second + 1)
    }

    private fun OpenedStream.toTrialClip(detail: Detail, count: Int, index: Int) =
        TrialClip(detail, video, count, track, index, rendition, tiers, verified)

    override fun trial(series: Series): TrialClip = trial(series, speculative = false)

    private fun verifyTrialHint(series: Series): CachedTrialHint? {
        val full = detail(series)
        val first = full.episodes.firstOrNull() ?: return null
        val hint = TrialHint(first, full.episodes.size)
        val verified = CachedTrialHint(hint, android.os.SystemClock.elapsedRealtime())
        val updates = synchronized(trialHints) {
            trialHints[series.id] = verified
            while (trialHints.size > 72) trialHints.remove(trialHints.keys.first())
            startupPages.filterValues { page -> page.items.any { it.id == series.id } }
                .map { (key, page) ->
                    val updated = page.copy(trialHints = page.trialHints + (series.id to hint))
                    startupPages[key] = updated
                    key to updated
                }
        }
        updates.forEach { (source, page) -> startupCache?.savePreservingTimestamp(cacheIdentity, source, page) }
        return verified
    }

    private fun trial(series: Series, speculative: Boolean): TrialClip {
        val cached = synchronized(trialHints) { trialHints[series.id] }
            ?: verifyTrialHint(series)
            ?: throw java.io.IOException("该作品暂时没有可试播的剧集")
        val hint = cached.hint
        val openedTrial = try {
            openTrialEpisode(series, hint, speculative)
        } catch (problem: EmptyPlaybackResponseException) {
            // A catalog hint can be obsolete. Verify it once within the fast recovery window.
            val now = android.os.SystemClock.elapsedRealtime()
            val recentlyVerified = cached.verifiedAt?.let { now - it in 0 until 20_000L } == true
            if (speculative || recentlyVerified) throw problem
            val verified = verifyTrialHint(series)?.hint ?: throw problem
            if (verified.episodeId == hint.episodeId) throw problem
            openTrialEpisode(series, verified, false)
        }
        return openedTrial.opened.toTrialClip(
            Detail(series, listOf(openedTrial.episodeId)),
            synchronized(trialHints) { trialHints[series.id] }?.hint?.episodeCount ?: hint.episodeCount,
            openedTrial.displayIndex,
        )
    }

    override fun shouldDeferPlaybackPrefetch(): Boolean = repository.shouldDeferPlaybackPrefetch()

    override fun episode(series: Series, index: Int): TrialClip {
        val full = detail(series)
        val id = full.episodes.getOrNull(index) ?: throw java.io.IOException("该集暂不可用")
        val opened = open(id)
        return opened.toTrialClip(full.copy(episodes = listOf(id)), full.episodes.size, index + 1)
    }

    override fun prefetchEpisode(series: Series, index: Int): TrialClip {
        val full = detail(series)
        val id = full.episodes.getOrNull(index) ?: throw java.io.IOException("该集暂不可用")
        val opened = open(id, speculative = true)
        try {
            opened.video.warm(512 * 1024)
            return opened.toTrialClip(full.copy(episodes = listOf(id)), full.episodes.size, index + 1)
        } catch (error: Throwable) { opened.video.close(); throw error }
    }

    // 后台只轻量准备一次，不消耗前台恢复额度；成功后立即交付视频索引。
    override fun preload(series: Series): TrialClip {
        val prepared = trial(series, speculative = true)
        try {
            prepared.video.warm(512 * 1024)
            return prepared
        } catch (error: Throwable) { prepared.close(); throw error }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Idle TLS socket closure may write close_notify. Never do it on Android's UI thread.
        Thread(
                {
                    http.dispatcher.cancelAll()
                    if (http.connectionPool !== feedPool) http.connectionPool.evictAll()
                    http.dispatcher.executorService.shutdown()
                },
                "hongguotv-feed-cleanup",
            )
            .start()
    }
}

internal enum class TrialStatus {
    BUFFERING,
    AWAITING_FRAME,
    READY,
    ENDED,
    ERROR,
}

internal interface TrialPlayback {
    val view: View
    var status: ((TrialStatus) -> Unit)?

    fun load(clip: TrialClip, position: Long, autoplay: Boolean)

    /** 仅在当前片源已选择视频轨后轮询，播放时钟前进不能证明出画。 */
    fun hasRenderedFrame(): Boolean = false

    fun setCurrentIndex(index: Int) {}

    fun queue(clip: TrialClip, index: Int) {}

    fun remove(seriesId: String) {}

    fun removeClip(clip: TrialClip) {}

    fun select(clip: TrialClip, position: Long, autoplay: Boolean): Boolean = false

    fun canPrefetch(): Boolean = true

    fun suspendPrefetch() {}

    fun pause()

    fun resume()

    fun restart()

    fun duration(): Long = 0

    fun position(): Long

    fun clear()

    fun trySoftwareFallback(clip: TrialClip, error: PlaybackException): Boolean = false

    fun setFrameMode(mode: VideoFrameMode) {}

    fun release()

    /** 播放器级错误（含错误码），供上层做解码经验学习；status(ERROR) 仍会触发。默认 no-op。 */
    var onError: ((PlaybackException) -> Unit)?
        get() = null
        set(_) {}

    var onSoftwareOverload: (() -> Unit)?
        get() = null
        set(_) {}
}

/** 试播自愈的迭代上限：竖屏首播通常 1080P→720P→480P 两轮收敛，3 轮留出余量。 */
internal const val TRIAL_SELF_HEAL_LIMIT = 3

/**
 * 试播自愈判定：解码类失败 + 有可学习的轨道信息 + 该剧本次会话自愈次数未达上限。网络类错误
 * 与缺失轨道（无法定位学习键）不自愈。
 */
internal fun shouldSelfHealTrial(
    errorCode: Int?,
    hasTrack: Boolean,
    attempts: Int,
): Boolean =
    errorCode != null &&
        errorCode in PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED &&
        hasTrack &&
        attempts < TRIAL_SELF_HEAL_LIMIT

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class Media3TrialPlayback(
    context: Context,
    private val speed: Float = 1f,
    private val frame: VideoFrameMode = VideoFrameMode.FIT,
    private val decoderRecovery: PlaybackDecoderRecovery = PlaybackDecoderRecovery(),
    private val compatTextureRender: Boolean = false,
    private val limitedPreloading: Boolean = false,
    private val videoDecoderMode: () -> VideoDecoderMode = { VideoDecoderMode.AUTOMATIC },
) : TrialPlayback {
    private var currentIndex = 0
    private var preloading = false
    private val constrained = PlaybackSafetyPolicy.from(context).constrained
    @Volatile private var activeMode = videoDecoderMode()
    private val diagnostics = PlaybackDiagnostics("feed")
    private val preloadBuilder =
        DefaultPreloadManager.Builder(
                context,
                TargetPreloadStatusControl<Int, DefaultPreloadManager.PreloadStatus> { index ->
                    // Keep parsed tracks and existing samples during hand-off; NOT_PRELOADED clears
                    // them.
                    if (limitedPreloading) {
                        if (index == currentIndex) DefaultPreloadManager.PreloadStatus.TRACKS_SELECTED else null
                    } else if (!preloading || index == currentIndex)
                        DefaultPreloadManager.PreloadStatus.TRACKS_SELECTED
                    else
                        when (index - currentIndex) {
                            1 -> DefaultPreloadManager.PreloadStatus.specifiedRangeLoaded(3000L)
                            -1 -> DefaultPreloadManager.PreloadStatus.specifiedRangeLoaded(1000L)
                            2,
                            3 -> DefaultPreloadManager.PreloadStatus.TRACKS_SELECTED
                            else -> null
                        }
                },
            )
            .setRenderersFactory(playbackRenderers(context, diagnostics, constrained = constrained) {
                activeMode
            })
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                        if (limitedPreloading) 2000 else 2500,
                        if (limitedPreloading) 6000 else 10000,
                        500,
                        1000,
                    )
                    .setTargetBufferBytes(if (limitedPreloading) 4 * 1024 * 1024 else 6 * 1024 * 1024)
                    // High-bitrate clips can fill the byte budget before enough playback time
                    // is buffered. Keep loading to the minimum duration to avoid a stall.
                    .setPrioritizeTimeOverSizeThresholds(true)
                    .build()
            )
    private val preloadManager = preloadBuilder.build()
    private var rendererSoftwareMode = activeMode == VideoDecoderMode.SOFTWARE_ONLY
    private var player: ExoPlayer = buildConfiguredPlayer()
    private data class ItemMeta(
        val video: RemoteVideo,
        val softwareOnly: Boolean,
    )
    // null 只登记选择身份，不能交给 Media3 预加载。select 处理该项时由 play 明确通知 ERROR。
    private val items = linkedMapOf<String, MediaItem?>()
    private val itemMeta = mutableMapOf<String, ItemMeta>()
    private val surface =
        (if (compatTextureRender) {
            android.view.LayoutInflater.from(context).inflate(R.layout.video_player, null, false) as FrameModePlayerView
        } else {
            FrameModePlayerView(context)
        }).apply {
            useController = false
            isFocusable = false
            applyFrameMode(frame)
            setKeepContentOnPlayerReset(true)
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            this.player = this@Media3TrialPlayback.player
        }

    private fun buildConfiguredPlayer(): ExoPlayer =
        preloadBuilder.buildExoPlayer().also { next ->
            if (!limitedPreloading) next.setForegroundMode(true)
            next.addAnalyticsListener(diagnostics)
            next.pauseAtEndOfMediaItems = true
            next.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true,
            )
            next.setHandleAudioBecomingNoisy(true)
            next.addAnalyticsListener(
                PlaybackAudioRecovery(
                    next,
                    enabled = android.os.Build.VERSION.SDK_INT <= 22,
                    minGapMs = 150L,
                ) {
                    activeId != null && player === next && next.currentMediaItem?.mediaId == activeId
                },
            )
            next.addAnalyticsListener(
                SoftwareVideoFallback(next, diagnostics) {
                    if (activeId != null && player === next && next.currentMediaItem?.mediaId == activeId) {
                        onSoftwareOverload?.invoke()
                    }
                },
            )
        }

    private fun ensurePlayerForMode(mode: VideoDecoderMode) {
        val wantSoftware = mode == VideoDecoderMode.SOFTWARE_ONLY
        if (wantSoftware == rendererSoftwareMode) return
        val previous = player
        listener?.let(previous::removeListener)
        listener = null
        surface.player = null
        runCatching { previous.release() }.onFailure {
            android.util.Log.w("HongguoTV", "Feed player rebuild release failed", it)
        }
        rendererSoftwareMode = wantSoftware
        player = buildConfiguredPlayer()
        surface.player = player
    }

    override fun setFrameMode(mode: VideoFrameMode) {
        surface.applyFrameMode(mode)
    }

    override fun canPrefetch(): Boolean {
        if (limitedPreloading) return false
        val allowed = player.isPlaying && player.totalBufferedDuration >= 3000 &&
            activeMode == videoDecoderMode()
        if (allowed != preloading) {
            preloading = allowed
            preloadManager.invalidate()
        }
        return allowed
    }

    override fun suspendPrefetch() {
        if (!preloading) return
        preloading = false
        preloadManager.invalidate()
    }

    override val view: View
        get() = surface

    override var status: ((TrialStatus) -> Unit)? = null
    override var onError: ((PlaybackException) -> Unit)? = null
    override var onSoftwareOverload: (() -> Unit)? = null
    private var activeId: String? = null
    private var startedAt = 0L
    private var listener: Player.Listener? = null
    private var firstFrame = false
    private var baseline: DecoderCounters? = null
    private var baselineFrames = 0

    override fun hasRenderedFrame(): Boolean {
        if (firstFrame) return true
        if (activeId == null || player.currentMediaItem?.mediaId != activeId ||
            player.playbackState != Player.STATE_READY || !player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) return false
        val counters = player.videoDecoderCounters ?: return false
        counters.ensureUpdated()
        if (baseline === counters && counters.renderedOutputBufferCount > baselineFrames) firstFrame = true
        baseline = counters
        baselineFrames = counters.renderedOutputBufferCount
        return firstFrame
    }

    private fun observeClip() {
        val observer = object : Player.Listener {
            private fun active() =
                listener === this && activeId != null && player.currentMediaItem?.mediaId == activeId

            override fun onPlaybackStateChanged(value: Int) {
                if (!active()) return
                when (value) {
                    Player.STATE_IDLE -> Unit
                    Player.STATE_BUFFERING -> status?.invoke(TrialStatus.BUFFERING)
                    Player.STATE_READY -> {
                        if (!player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
                            onError?.invoke(PlaybackException("资源没有可解码的视频轨道", null,
                                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))
                            status?.invoke(TrialStatus.ERROR)
                        } else status?.invoke(if (hasRenderedFrame()) TrialStatus.READY else TrialStatus.AWAITING_FRAME)
                    }
                    Player.STATE_ENDED -> ended()
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (
                    active() &&
                        !playWhenReady &&
                        reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM
                )
                    ended()
            }
            // 短片只有音频走到结尾时仍需等待首帧超时，禁止误判看完并跳集。
            private fun ended() {
                status?.invoke(if (firstFrame) TrialStatus.ENDED else TrialStatus.AWAITING_FRAME)
            }

            override fun onPlayerError(error: PlaybackException) {
                if (active()) {
                    // 先于 status(ERROR)：上层处理错误状态时需要已拿到错误码。
                    onError?.invoke(error)
                    status?.invoke(TrialStatus.ERROR)
                }
            }

            override fun onRenderedFirstFrame() {
                if (!active()) return
                firstFrame = true
                if (player.playbackState == Player.STATE_READY && player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO))
                    status?.invoke(TrialStatus.READY)
                android.util.Log.i("HongguoTV",
                    "Home first-frame elapsedMs=${android.os.SystemClock.elapsedRealtime()-startedAt}")
            }
        }
        listener = observer
        player.addListener(observer)
    }

    private fun key(clip: TrialClip) = clip.detail.series.id + ":" + clip.episodeId

    private fun modeFor(clip: TrialClip): VideoDecoderMode =
        decoderRecovery.mode(clip.episodeId, videoDecoderMode())

    private fun source(clip: TrialClip, softwareOnly: Boolean) =
        playbackSourceFactory(
            { verifiedVideoSource(clip.video, clip.verified) },
            softwareOnly = softwareOnly,
        )
            .createMediaSource(
                MediaItem.Builder()
                    .setMediaId(key(clip))
                    .setUri("hongguotv://trial/${clip.episodeId}")
                    .setMimeType(MimeTypes.VIDEO_MP4)
                    .build()
            )

    override fun setCurrentIndex(index: Int) {
        currentIndex = index
        preloading = false
        preloadManager.setCurrentPlayingIndex(index)
        preloadManager.invalidate()
    }

    private fun evictEntry(id: String, existingItem: MediaItem) {
        if (activeId == id || player.currentMediaItem?.mediaId == id) {
            activeId = null
            player.stop()
            player.clearMediaItems()
        }
        items.remove(id)
        itemMeta.remove(id)
        preloadManager.remove(existingItem)
    }

    private fun register(clip: TrialClip, index: Int, softwareOnly: Boolean): MediaItem {
        val id = key(clip)
        val existingItem = items[id]
        val existingMeta = itemMeta[id]
        if (
            existingItem != null &&
                existingMeta != null &&
                existingMeta.video === clip.video &&
                existingMeta.softwareOnly == softwareOnly
        ) {
            return existingItem
        }
        if (existingItem != null) {
            evictEntry(id, existingItem)
        }
        val source = source(clip, softwareOnly)
        preloadManager.add(source, index)
        items[id] = source.mediaItem
        itemMeta[id] = ItemMeta(clip.video, softwareOnly)
        return source.mediaItem
    }

    private fun TrialClip.verifiedFor(mode: VideoDecoderMode) =
        verified != null && verified.mode == mode && verified.tracks.isNotEmpty()

    private fun play(clip: TrialClip, position: Long, autoplay: Boolean) {
        listener?.let(player::removeListener)
        listener = null
        firstFrame = false
        baseline = null
        val mode = modeFor(clip)
        if (!clip.verifiedFor(mode)) {
            activeId = null
            player.stop()
            player.clearMediaItems()
            status?.invoke(TrialStatus.ERROR)
            return
        }
        activeMode = mode
        ensurePlayerForMode(mode)
        surface.setKeepContentOnPlayerReset(true)
        val item = register(clip, currentIndex, mode == VideoDecoderMode.SOFTWARE_ONLY)
        activeId = key(clip)
        startedAt = android.os.SystemClock.elapsedRealtime()
        player.setMediaSource(
            checkNotNull(preloadManager.getMediaSource(item)),
            position.coerceAtLeast(0),
        )
        observeClip()
        player.prepare()
        val prevSpeed = player.playbackParameters.speed
        player.setPlaybackSpeed(speed)
        if (
            kotlin.math.abs(prevSpeed - speed) > 0.01f &&
            android.os.Build.VERSION.SDK_INT <= 22 &&
            player.playbackState == Player.STATE_READY &&
            player.currentPosition > 500L &&
            player.totalBufferedDuration >= 800L
        ) {
            player.seekTo((player.currentPosition - 1L).coerceAtLeast(0L))
        }
        player.playWhenReady = autoplay
    }

    override fun load(clip: TrialClip, position: Long, autoplay: Boolean) =
        play(clip, position, autoplay)

    override fun trySoftwareFallback(clip: TrialClip, error: PlaybackException): Boolean {
        if (activeId != key(clip)) return false
        val shortEdge = clip.track?.let { minOf(it.width, it.height) } ?: 0
        val highResBlocked = shortEdge > 720 && !constrained
        return decoderRecovery.trySoftware(
            clip.episodeId,
            videoDecoderMode(),
            error,
            diagnostics.lastVideoDecoder,
            clip.verified?.softwareAvailable == true,
            highResSoftwareFallbackDisabled = highResBlocked,
        )
    }

    override fun queue(clip: TrialClip, index: Int) {
        val id = key(clip)
        val mode = modeFor(clip)
        if (!clip.verifiedFor(mode)) {
            if (id != activeId) {
                itemMeta.remove(id)
                items.remove(id)?.let { preloadManager.remove(it) }
                items[id] = null
            }
            return
        }
        if (id == activeId) return
        register(clip, index, mode == VideoDecoderMode.SOFTWARE_ONLY)
        preloadManager.invalidate()
    }

    override fun remove(seriesId: String) {
        val prefix = "$seriesId:"
        val inactive = items.keys.filter { it.startsWith(prefix) && it != activeId }
        for (id in inactive) {
            itemMeta.remove(id)
            items.remove(id)?.let { preloadManager.remove(it) }
        }
    }

    override fun removeClip(clip: TrialClip) {
        val id = key(clip)
        if (id != activeId) {
            val meta = itemMeta[id]
            if (meta == null || meta.video === clip.video) {
                itemMeta.remove(id)
                items.remove(id)?.let { preloadManager.remove(it) }
            }
        }
    }

    // 返回值仅表示已处理选择，播放结果通过 status 通知，防止上层对拒绝的片源重复 load。
    override fun select(clip: TrialClip, position: Long, autoplay: Boolean): Boolean {
        if (key(clip) !in items) return false
        play(clip, position, autoplay)
        return true
    }

    override fun pause() {
        player.pause()
        preloading = false
        preloadManager.invalidate()
    }

    override fun resume() = player.play()

    override fun restart() {
        player.seekTo(0)
        player.play()
    }

    override fun duration() = player.duration.coerceAtLeast(0)

    override fun position() = player.currentPosition.coerceAtLeast(0)

    override fun clear() {
        // Leaving a series must not leave its last frame over another title or an error.
        surface.setKeepContentOnPlayerReset(false)
        activeId = null
        listener?.let(player::removeListener)
        listener = null
        baseline = null
        firstFrame = false
        preloading = false
        player.stop()
        player.clearMediaItems()
        preloadManager.reset()
        items.clear()
        itemMeta.clear()
    }

    override fun release() {
        status = null
        onError = null
        onSoftwareOverload = null
        listener = null
        val startMs = android.os.SystemClock.elapsedRealtime()
        runCatching { player.release() }.onFailure {
            android.util.Log.w("HongguoTV", "Feed player.release failed", it)
        }
        surface.player = null
        runCatching { preloadManager.release() }.onFailure {
            android.util.Log.w("HongguoTV", "Feed preloadManager.release failed", it)
        }
        val elapsedMs = android.os.SystemClock.elapsedRealtime() - startMs
        if (elapsedMs > 200L) {
            android.util.Log.w("HongguoTV", "Feed playback release slow elapsedMs=$elapsedMs")
        }
        items.clear()
        itemMeta.clear()
    }
}
