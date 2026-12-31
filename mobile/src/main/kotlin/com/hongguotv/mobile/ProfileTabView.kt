// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.hongguotv.core.VideoFrameMode
import java.util.EnumMap
import java.util.concurrent.Executors

/**
 * 「我的」Tab（高仿红果个人中心）：
 * - 顶部安全 inset + 红果风格暗红渐变账户头卡 + 四格追剧统计
 * - 圆角分组设置卡：画质与视听 / 局域网电视投屏 / 软件版本与在线更新
 */
internal class ProfileTabView(
    private val activity: Activity,
    private val runtime: MobileRuntime,
    private val updater: MobileAppUpdater,
    private val onToggleTheme: (() -> Unit)? = null,
) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hg-mobile-profile").apply { isDaemon = true }
    }
    private val scroll = ScrollView(activity).apply {
        setBackgroundColor(MobileStyle.bgPrimary)
        MobileStyle.applySystemBarInsets(this, applyTop = true, applyLeft = true, applyRight = true)
    }
    private val host = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val p = MobileStyle.dp(activity, 14)
        setPadding(p, p, p, p)
    }

    internal enum class SettingKey {
        PREFERRED_QUALITY,
        DEFAULT_FRAME_MODE,
        CAS_LEVEL,
        AUDIO_LEVEL,
        SEEK_PREVIEW,
        DANMAKU,
        SKIP_DEFAULTS,
    }

    private var cancelRead: (() -> Unit)? = null
    private var cast: com.hongguotv.core.RequestScope? = null
    private var dialog: AlertDialog? = null
    private val counts = mutableListOf<TextView>()
    private lateinit var version: TextView
    private lateinit var upgrade: TextView
    private lateinit var userName: TextView
    private lateinit var userStatus: TextView
    private lateinit var login: TextView
    private lateinit var address: TextView
    private val settingValues = EnumMap<SettingKey, TextView>(SettingKey::class.java)

    internal fun settingValueText(key: SettingKey): String? = settingValues[key]?.text?.toString()

    private fun formatSettingValue(key: SettingKey, prefs: MobilePrefsStore): String = when (key) {
        SettingKey.PREFERRED_QUALITY ->
            "${prefs.preferredQuality}P" + if (prefs.preferredQuality == 1080) "（高码率）" else ""
        SettingKey.DEFAULT_FRAME_MODE ->
            "${prefs.defaultFrameMode.label}（${prefs.defaultFrameMode.shortLabel}）"
        SettingKey.CAS_LEVEL -> prefs.casLevel.label
        SettingKey.AUDIO_LEVEL -> prefs.audioLevel.label
        SettingKey.SEEK_PREVIEW -> if (prefs.seekPreviewEnabled) "开启" else "关闭"
        SettingKey.DANMAKU -> if (prefs.danmakuEnabled) "开启" else "关闭"
        SettingKey.SKIP_DEFAULTS ->
            "${prefs.defaultSkipIntroSeconds}s / ${prefs.defaultSkipOutroSeconds}s"
    }

    fun view(): ScrollView {
        if (scroll.childCount == 0) scroll.addView(host)
        render()
        return scroll
    }

    fun refreshUi() {
        if (scroll.childCount > 0) render()
    }

    private fun render() {
        if (host.childCount == 0) build()
        val account = runtime.account
        val prefs = runtime.prefs
        val p = account.profile
        userName.text = if (account.signedIn) p?.nickname ?: "红果剧友" else "点击登录红果账号"
        userStatus.text = if (account.signedIn) "ID: ${p?.id ?: "—"} · ${account.reservationState.message}"
            else "登录后可同步收藏、历史与新季上线提醒"
        login.text = if (account.signedIn) "退出" else "立即登录"
        address.text = TvCastClient.parseEndpoint(prefs.tvConsoleUrl)?.let { "${it.origin}/••••••" }
            ?: "未配置地址（请打开电视版「手机控制台」查看 URL）"
        SettingKey.entries.forEach { key ->
            settingValues[key]?.text = "${formatSettingValue(key, prefs)} ›"
        }
        cancelRead?.invoke()
        cancelRead = prefs.readLibrary { data ->
            counts[0].text = (if (account.signedIn) account.favorites.size else data.favorites.size).toString()
            counts[1].text = (account.history.size + data.history.size).toString()
            counts[2].text = account.reservationState.rows.size.toString()
            counts[3].text = data.bookmarks.size.toString()
        }
        refreshUpdate()
    }

    fun refreshUpdate() {
        if (!::version.isInitialized) return
        version.text = "当前版本：v${BuildConfig.VERSION_NAME} (Code ${BuildConfig.VERSION_CODE})\n状态：${updater.statusText}"
        val update = updater.availableUpdate
        upgrade.visibility = if (update == null) android.view.View.GONE else android.view.View.VISIBLE
        upgrade.isEnabled = !updater.busy
        if (update != null) upgrade.text = "立即更新 v${update.versionName}"
    }

    private fun build() {
        val dp = { v: Int -> MobileStyle.dp(activity, v) }
        val accBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = MobileStyle.roundedBg(MobileStyle.bgCard, 14, activity, MobileStyle.border, 1)
            if (!MobileStyle.isDark) elevation = dp(2).toFloat()
            setPadding(dp(16), dp(16), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }
        if (onToggleTheme != null) {
            val topTools = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(10) }
            }
            topTools.addView(ImageView(activity).apply {
                setImageDrawable(MobileIcons.drawable(activity, MobileIcons.Kind.BILI_TV, 20, MobileStyle.accent))
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(6) }
            })
            topTools.addView(TextView(activity).apply {
                text = "红果短剧"
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(MobileStyle.textPrimary)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            val themeBtn = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val baseBg = MobileStyle.roundedBg(MobileStyle.bgSurface, 18, activity, MobileStyle.border, 1)
                background = MobileStyle.ripple(activity, baseBg, 18)
                minimumHeight = dp(36)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnClickListener { onToggleTheme.invoke() }
            }
            themeBtn.addView(ImageView(activity).apply {
                setImageDrawable(MobileIcons.drawable(activity, MobileIcons.Kind.THEME, 15, MobileStyle.accentText))
                layoutParams = LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(6) }
            })
            themeBtn.addView(TextView(activity).apply {
                text = if (MobileStyle.isDark) "切亮白" else "切暗夜"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(MobileStyle.textPrimary)
            })
            topTools.addView(themeBtn)
            accBox.addView(topTools)
        }
        val topProfileRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val avatarCircle = FrameLayout(activity).apply {
            background = MobileStyle.coralGradientBg(24, activity)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(12) }
        }
        avatarCircle.addView(ImageView(activity).apply {
            setImageDrawable(MobileIcons.drawable(activity, MobileIcons.Kind.PROFILE, 26, Color.WHITE))
            layoutParams = FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER)
        })
        topProfileRow.addView(avatarCircle)

        val userCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        userCol.addView(TextView(activity).apply {
            userName = this
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(MobileStyle.textPrimary)
        })
        userCol.addView(TextView(activity).apply {
            userStatus = this
            textSize = 12f
            setTextColor(MobileStyle.textSecondary)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(3) }
        })
        topProfileRow.addView(userCol)

        login = MobileStyle.button(activity, "立即登录", primary = true) {
            if (runtime.account.signedIn) runtime.account.signOut()
            else dialog = MobileLoginDialog.show(activity, runtime.account) { render() }
        }
        topProfileRow.addView(login)
        accBox.addView(topProfileRow)

        val statsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(14) }
        }
        listOf("在追", "历史", "预约", "书签").forEach { label ->
            val cell = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            cell.addView(TextView(activity).apply {
                counts.add(this)
                text = "—"
                textSize = 17f
                typeface = Typeface.DEFAULT_BOLD
                fontFeatureSettings = "tnum"
                setTextColor(MobileStyle.textPrimary)
            })
            cell.addView(TextView(activity).apply {
                text = label
                textSize = 12f
                setTextColor(MobileStyle.textMuted)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(2) }
            })
            statsRow.addView(cell)
        }
        accBox.addView(statsRow)
        host.addView(accBox)

        // 2. 画质与视听设置
        val playBox = card()
        playBox.addView(sectionTitle("画质与视听增强"))
        addSettingRow(
            playBox,
            SettingKey.PREFERRED_QUALITY,
            "默认最高清晰度",
            formatSettingValue(SettingKey.PREFERRED_QUALITY, runtime.prefs),
        ) {
            val opts = MobilePrefsStore.qualityOptions
            val labels = opts.map { if (it == 1080) "1080P（高码率优先）" else "${it}P" }.toTypedArray()
            dialog = MobileStyle.showDialog(
                MobileStyle.dialogBuilder(activity)
                    .setTitle("选择默认最高清晰度")
                    .setItems(labels) { _, idx ->
                        runtime.prefs.preferredQuality = opts[idx]
                        render()
                    }
                    .setNegativeButton("取消", null),
            )
        }
        addSettingRow(
            playBox,
            SettingKey.DEFAULT_FRAME_MODE,
            "默认视频铺设类型",
            formatSettingValue(SettingKey.DEFAULT_FRAME_MODE, runtime.prefs),
        ) {
            val modes = VideoFrameMode.entries
            val labels = modes.map { "${it.label} — ${it.description}" }.toTypedArray()
            dialog = MobileStyle.showDialog(
                MobileStyle.dialogBuilder(activity)
                    .setTitle("选择默认视频铺设类型")
                    .setItems(labels) { _, idx ->
                        runtime.prefs.defaultFrameMode = modes[idx]
                        render()
                    }
                    .setNegativeButton("取消", null),
            )
        }
        addSettingRow(
            playBox,
            SettingKey.CAS_LEVEL,
            "CAS 画面自适应锐化",
            formatSettingValue(SettingKey.CAS_LEVEL, runtime.prefs),
        ) {
            val entries = MobileCasLevel.entries
            dialog = MobileStyle.showDialog(
                MobileStyle.dialogBuilder(activity)
                    .setTitle("CAS 画面自适应锐化")
                    .setItems(entries.map { it.label }.toTypedArray()) { _, idx ->
                        runtime.prefs.casLevel = entries[idx]
                        render()
                    }
                    .setNegativeButton("取消", null),
            )
        }
        addSettingRow(
            playBox,
            SettingKey.AUDIO_LEVEL,
            "人声清晰增益（Loudness）",
            formatSettingValue(SettingKey.AUDIO_LEVEL, runtime.prefs),
        ) {
            val entries = MobileAudioLevel.entries
            dialog = MobileStyle.showDialog(
                MobileStyle.dialogBuilder(activity)
                    .setTitle("人声清晰增益")
                    .setItems(entries.map { it.label }.toTypedArray()) { _, idx ->
                        runtime.prefs.audioLevel = entries[idx]
                        render()
                    }
                    .setNegativeButton("取消", null),
            )
        }
        addSettingRow(
            playBox,
            SettingKey.SEEK_PREVIEW,
            "进度条雪碧图预览",
            formatSettingValue(SettingKey.SEEK_PREVIEW, runtime.prefs),
        ) {
            runtime.prefs.seekPreviewEnabled = !runtime.prefs.seekPreviewEnabled
            render()
        }
        addSettingRow(
            playBox,
            SettingKey.DANMAKU,
            "实时定时弹幕",
            formatSettingValue(SettingKey.DANMAKU, runtime.prefs),
        ) {
            runtime.prefs.danmakuEnabled = !runtime.prefs.danmakuEnabled
            render()
        }
        addSettingRow(
            playBox,
            SettingKey.SKIP_DEFAULTS,
            "全局跳过片头 / 片尾",
            formatSettingValue(SettingKey.SKIP_DEFAULTS, runtime.prefs),
            isLast = true,
        ) {
            val opts = MobilePrefsStore.skipOptions
            val labels = opts.map { if (it == 0) "不跳过" else "跳过 ${it} 秒" }.toTypedArray()
            dialog = MobileStyle.showDialog(
                MobileStyle.dialogBuilder(activity)
                    .setTitle("设置默认跳过片头")
                    .setItems(labels) { _, introIdx ->
                        dialog = MobileStyle.showDialog(
                            MobileStyle.dialogBuilder(activity)
                                .setTitle("设置默认跳过片尾")
                                .setItems(labels) { _, outroIdx ->
                                    runtime.prefs.saveSkipDefaults(opts[introIdx], opts[outroIdx])
                                    render()
                                }
                                .setNegativeButton("取消", null),
                        )
                    }
                    .setNegativeButton("取消", null),
            )
        }
        host.addView(playBox)

        // 3. 局域网电视投屏
        val tvBox = card()
        tvBox.addView(sectionTitle("局域网电视投屏"))
        tvBox.addView(TextView(activity).apply {
            address = this
            textSize = 12.5f
            setTextColor(MobileStyle.textSecondary)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        })
        val tvBtns = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        tvBtns.addView(MobileStyle.button(activity, "配置电视地址", primary = false) {
            val input = MobileStyle.input(
                activity,
                "例如 http://192.168.1.25:38910/xxxx",
                android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
                256,
            ).apply {
                setText(runtime.prefs.tvConsoleUrl)
            }
            val wrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(10), dp(20), dp(4))
                addView(input)
            }
            dialog = MobileStyle.showDialog(
                MobileStyle.dialogBuilder(activity)
                    .setTitle("配置局域网电视控制台地址")
                    .setView(wrap)
                    .setPositiveButton("保存") { _, _ ->
                        val raw = input.text.toString().trim()
                        val endpoint = TvCastClient.parseEndpoint(raw)
                        if (raw.isNotEmpty() && endpoint == null) {
                            Toast.makeText(activity, "请输入完整的电视控制台地址和令牌", Toast.LENGTH_SHORT).show()
                            return@setPositiveButton
                        }
                        cast?.cancel()
                        cast = null
                        runtime.prefs.tvConsoleUrl = endpoint?.baseUrl.orEmpty()
                        render()
                    }
                    .setNegativeButton("取消", null),
            )
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) }
        })
        tvBtns.addView(MobileStyle.button(activity, "检测连通") {
            val url = runtime.prefs.tvConsoleUrl
            if (url.isBlank()) {
                Toast.makeText(activity, "请先配置电视地址", Toast.LENGTH_SHORT).show()
                return@button
            }
            cast?.cancel()
            val scope = com.hongguotv.core.RequestScope().also { cast = it }
            worker.execute {
                val message = runCatching { scope.run { runtime.castClient.checkStatus(url) } }
                    .fold({ "电视端连接成功，可随时投屏" }, { it.message ?: "无法连接电视" })
                main.post {
                    if (cast === scope && scroll.isShown && !activity.isDestroyed && !activity.isFinishing) {
                        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        })
        tvBox.addView(tvBtns)
        host.addView(tvBox)

        // 4. 软件版本与在线更新
        val updateBox = card()
        updateBox.addView(sectionTitle("软件版本与在线更新"))
        updateBox.addView(TextView(activity).apply {
            version = this
            textSize = 12.5f
            setTextColor(MobileStyle.textSecondary)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        })
        val uBtns = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        uBtns.addView(MobileStyle.button(activity, "检查最新版本", primary = false) {
            updater.check(manual = true)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) }
        })
        upgrade = MobileStyle.button(activity, "立即更新", primary = true) {
            updater.availableUpdate?.let { updater.showUpdateDialog(it) }
        }
        uBtns.addView(upgrade)
        updateBox.addView(uBtns)
        host.addView(updateBox)
    }

    private fun card(): LinearLayout {
        val dp = { v: Int -> MobileStyle.dp(activity, v) }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = MobileStyle.roundedBg(MobileStyle.bgCard, 14, activity, MobileStyle.border)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }
    }

    private fun sectionTitle(title: String): TextView = TextView(activity).apply {
        text = title
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(MobileStyle.textPrimary)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = MobileStyle.dp(activity, 8) }
    }

    private fun addSettingRow(
        parent: LinearLayout,
        key: SettingKey,
        title: String,
        value: String,
        isLast: Boolean = false,
        onClick: () -> Unit,
    ) {
        val dp = { v: Int -> MobileStyle.dp(activity, v) }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(11), 0, dp(11))
            setOnClickListener { onClick() }
        }
        row.addView(TextView(activity).apply {
            text = title
            textSize = 14f
            setTextColor(MobileStyle.textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(TextView(activity).apply {
            settingValues[key] = this
            text = "$value ›"
            textSize = 13f
            setTextColor(MobileStyle.accent)
        })
        parent.addView(row)
        if (!isLast) parent.addView(MobileStyle.divider(activity))
    }

    fun pause() {
        cast?.cancel()
        cast = null
        cancelRead?.invoke()
        cancelRead = null
    }

    fun destroy() {
        pause()
        dialog?.dismiss()
        main.removeCallbacksAndMessages(null)
        worker.shutdownNow()
    }
}
