// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

enum class VideoFrameMode(
    val label: String,
    val shortLabel: String = label,
    val description: String = "",
    val lockedAspectRatio: Float? = null,
) {
    FIT("完整画面", "原始", "保持原始比例，不拉伸不变形（默认）"),
    ZOOM("等比铺满", "铺满", "等比放大铺满屏幕，裁切边缘不拉伸"),
    FILL("拉伸铺满", "拉伸", "强制拉满整屏，人物比例会变形"),
    PORTRAIT_9_16("9:16 竖屏", "9:16", "锁定 9:16 竖屏居中，修复被拉宽的竖屏短剧", 9f / 16f),
    WIDE_16_9("16:9 宽屏", "16:9", "锁定 16:9 宽屏比例，修复被压扁的横屏剧", 16f / 9f),
    CLASSIC_4_3("4:3 比例", "4:3", "锁定 4:3 比例居中，适配方屏/老剧", 4f / 3f);

    companion object {
        fun fromStoredOrNull(value: String?): VideoFrameMode? =
            entries.firstOrNull { it.name == value }

        fun fromStored(value: String?): VideoFrameMode =
            fromStoredOrNull(value) ?: FIT
    }
}

/** Session-only timer driven by a monotonic clock, independent of playback speed. */
class SleepTimer(private val now: () -> Long) {
    private var deadline: Long? = null
    var episodesLeft = 0
        private set

    val active
        get() = deadline != null || episodesLeft > 0

    fun cancel() {
        deadline = null
        episodesLeft = 0
    }

    fun afterMinutes(minutes: Int) {
        require(minutes in 1..180)
        cancel()
        deadline = now() + minutes * 60_000L
    }

    fun afterEpisodes(count: Int) {
        require(count in 1..10)
        cancel()
        episodesLeft = count
    }

    fun remainingMillis() = deadline?.let { (it - now()).coerceAtLeast(0) }

    fun poll(): Boolean {
        if (deadline?.let { now() >= it } != true) return false
        cancel()
        return true
    }

    fun episodeEnded(): Boolean {
        if (poll()) return true
        if (episodesLeft <= 0) return false
        episodesLeft--
        return episodesLeft == 0
    }

    fun label(): String =
        remainingMillis()?.let { "${(it+59_999)/60_000} 分钟后" }
            ?: if (episodesLeft > 0) "再播完 $episodesLeft 集" else "关闭"
}
