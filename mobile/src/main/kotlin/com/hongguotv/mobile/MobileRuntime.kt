// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import android.content.Context
import android.content.Intent
import com.hongguotv.core.ContentRepository
import com.hongguotv.core.MemoryCookies
import com.hongguotv.core.PlaybackDeviceSession
import com.hongguotv.core.RankBoard
import com.hongguotv.core.RankPosition
import com.hongguotv.core.Series
import com.hongguotv.core.TrialHint
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient

/**
 * 手机与平板端进程级共享运行时，确保主壳层与全屏播放器复用同一套网络池、账号、设置与图片缓存。
 */
internal class MobileRuntime private constructor(appContext: Context) {
    private val sharedPool = ConnectionPool(12, 5, TimeUnit.MINUTES)

    val http: OkHttpClient = OkHttpClient.Builder()
        .dns(com.hongguotv.core.ResilientDns.shared)
        .connectionPool(sharedPool)
        .dispatcher(Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 12
        })
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .cookieJar(MemoryCookies())
        .build()

    // 推荐请求仅使用本次显式身份，避免同域响应在切换账号后覆盖 Cookie。
    val feedHttp = http.newBuilder().cookieJar(okhttp3.CookieJar.NO_COOKIES).build()

    private val imageHttp: OkHttpClient = http.newBuilder()
        .dispatcher(Dispatcher().apply {
            maxRequests = 24
            maxRequestsPerHost = 6
        })
        .build()

    val repository = ContentRepository(
        http = http,
        playbackSession = PlaybackDeviceSession.shared,
    )
    val prefs = MobilePrefsStore(appContext)
    val images = MobileImageLoader(imageHttp, appContext)
    val account = MobileAccountManager(appContext, http, prefs)
    val castClient = TvCastClient(http)
    val hotRankPositions = ConcurrentHashMap<String, RankPosition>()
    val trialHints: MutableMap<String, TrialHint> = Collections.synchronizedMap(
        object : LinkedHashMap<String, TrialHint>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TrialHint>?) = size > 128
        }
    )
    private val warmExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "hg-mobile-warm").apply { isDaemon = true }
    }

    init {
        appContext.registerComponentCallbacks(object : android.content.ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: android.content.res.Configuration) = Unit
            override fun onLowMemory() = trim()
            override fun onTrimMemory(level: Int) {
                if (level >= 10) trim()
            }
            private fun trim() {
                images.trim()
                trialHints.clear()
                hotRankPositions.clear()
            }
        })
        prefs.warmLists()
        account.init()
        prewarmStartupAsync()
    }

    private fun prewarmStartupAsync() {
        warmExecutor.execute {
            runCatching { repository.warmPlaybackSession() }
        }
        warmExecutor.execute {
            runCatching {
                val page = repository.warmRankPage(RankBoard.ALL, 1)
                page.ranking?.positions?.let { hotRankPositions.putAll(it) }
            }
            runCatching { repository.warmDiscovery() }
        }
        warmExecutor.shutdown()
    }

    fun openPlayer(
        context: Context,
        series: Series,
        initialEpisodeIndex: Int? = null,
        initialPositionMs: Long? = null,
        openEpisodes: Boolean = false,
        firstEpisodeId: String? = null,
        episodeCount: Int = 0,
    ) {
        val hint = trialHints[series.id]
        val resolvedFirstEp = firstEpisodeId?.takeIf { it.isNotBlank() } ?: hint?.episodeId
        val resolvedCount = if (episodeCount > 0) episodeCount else (hint?.episodeCount ?: 0)
        val intent = Intent(context, MobilePlayerActivity::class.java).apply {
            putExtra("series_json", series.toJson().toString())
            if (initialEpisodeIndex != null) putExtra("episode_index", initialEpisodeIndex)
            if (initialPositionMs != null) putExtra("position_ms", initialPositionMs)
            if (openEpisodes) putExtra("open_episodes", true)
            if (!resolvedFirstEp.isNullOrBlank()) putExtra("first_episode_id", resolvedFirstEp)
            if (resolvedCount > 0) putExtra("episode_count", resolvedCount)
        }
        context.startActivity(intent)
    }

    companion object {
        @Volatile private var instance: MobileRuntime? = null

        fun get(context: Context): MobileRuntime =
            instance ?: synchronized(this) {
                instance ?: MobileRuntime(context.applicationContext).also { instance = it }
            }
    }
}
