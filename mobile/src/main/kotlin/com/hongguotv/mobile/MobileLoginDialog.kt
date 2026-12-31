// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.hongguotv.core.PhoneLogin
import com.hongguotv.core.WebLogin
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 手机与平板端账号登录弹窗：支持官网 App Passport 短信验证码登录与红果 App 扫码/跳转授权登录。
 * 与桌面端、TV 端共享统一的红果影院暗色视觉体系。
 */
internal object MobileLoginDialog {
    enum class Mode { SMS, QR }

    private data class RegionOption(val code: String, val name: String)

    private val regions = listOf(
        RegionOption("86", "中国大陆"),
        RegionOption("852", "中国香港"),
        RegionOption("853", "中国澳门"),
        RegionOption("886", "中国台湾"),
        RegionOption("65", "新加坡"),
        RegionOption("60", "马来西亚"),
        RegionOption("81", "日本"),
        RegionOption("82", "韩国"),
        RegionOption("1", "美国 / 加拿大"),
        RegionOption("44", "英国"),
        RegionOption("61", "澳大利亚"),
    )

    /** 主线程切换登录方式，工作线程只读取代次，跳过排队期间已失效的请求。 */
    class Session(private val worker: java.util.concurrent.Executor) {
        @Volatile var generation = 0
            private set
        private var mode: Mode? = null
        private var requesting = false
        private var smsSent = false

        fun begin(next: Mode): Int? {
            if (requesting && mode == next) return null
            generation++
            mode = next
            requesting = true
            smsSent = false
            return generation
        }

        fun ready(id: Int, success: Boolean) {
            if (id != generation) return
            requesting = false
            smsSent = mode == Mode.SMS && success
        }

        fun verify(): Int? {
            if (mode != Mode.SMS || !smsSent || requesting) return null
            requesting = true
            return ++generation
        }

        fun retryVerification() { requesting = false }

        fun execute(id: Int, request: () -> Unit) {
            worker.execute { if (id == generation) request() }
        }

        fun cancel() {
            generation++
            requesting = false
            smsSent = false
        }
    }

    internal fun statusTextColor(tone: Int, isDark: Boolean = MobileStyle.isDark): Int = when (tone) {
        1 -> if (isDark) 0xFF6EE7B7.toInt() else 0xFF059669.toInt()
        2 -> if (isDark) 0xFFFCA5A5.toInt() else 0xFFDC2626.toInt()
        else -> if (isDark) 0xFF9EA5B8.toInt() else 0xFF61666D.toInt()
    }

    fun show(
        activity: Activity,
        accountManager: MobileAccountManager,
        onSuccess: () -> Unit,
    ): AlertDialog = showInternal(activity, accountManager, onSuccess = onSuccess)

    internal fun showInternal(
        activity: Activity,
        accountManager: MobileAccountManager,
        worker: ExecutorService = Executors.newSingleThreadExecutor(),
        onSuccess: () -> Unit,
    ): AlertDialog {
        val main = Handler(Looper.getMainLooper())
        var webLogin: WebLogin? = null
        var phoneLogin: PhoneLogin? = null
        val session = Session(worker)
        var dialog: AlertDialog? = null
        var countryCode = "86"
        var cooldownUntilMs = 0L
        var countdownRunnable: Runnable? = null

        val dp = { v: Int -> MobileStyle.dp(activity, v) }

        val cardRoot = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = MobileStyle.roundedBg(MobileStyle.bgCard, 16, activity, MobileStyle.border, 1)
            setPadding(dp(18), dp(16), dp(18), dp(18))
        }

        // 顶部品牌标题栏
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val brandBadge = TextView(activity).apply {
            text = "红果"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = MobileStyle.coralGradientBg(8, activity)
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
            }
        }
        titleCol.addView(TextView(activity).apply {
            text = "登录红果账号"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(MobileStyle.textPrimary)
        })
        titleCol.addView(TextView(activity).apply {
            text = "同步追剧收藏、观看历史与新季上线提醒"
            textSize = 12f
            setTextColor(MobileStyle.textSecondary)
            setPadding(0, dp(2), 0, 0)
        })
        val closeBtn = android.widget.FrameLayout(activity).apply {
            contentDescription = "关闭登录弹窗"
            background = MobileStyle.ripple(activity, MobileStyle.roundedBg(MobileStyle.bgSurface, 22, activity, MobileStyle.border, 1), 22)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            addView(ImageView(activity).apply {
                setImageDrawable(MobileIcons.drawable(activity, MobileIcons.Kind.CLOSE, 18, MobileStyle.textSecondary))
                layoutParams = android.widget.FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
            })
            setOnClickListener { dialog?.dismiss() }
        }
        headerRow.addView(brandBadge)
        headerRow.addView(titleCol)
        headerRow.addView(closeBtn)
        cardRoot.addView(headerRow)

        // 分段标签栏：手机验证码 vs App 扫码授权
        val tabsBox = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = MobileStyle.roundedBg(MobileStyle.bgPrimary, 11, activity, MobileStyle.border, 1)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(14)
                bottomMargin = dp(14)
            }
        }
        val tabSms = TextView(activity).apply {
            text = "手机验证码登录"
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tabQr = TextView(activity).apply {
            text = "App 扫码 / 授权"
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        tabsBox.addView(tabSms)
        tabsBox.addView(tabQr)
        cardRoot.addView(tabsBox)

        val smsPane = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val qrPane = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
        }

        // 状态提示横幅
        val statusBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = MobileStyle.roundedBg(MobileStyle.bgSurface, 10, activity, MobileStyle.border, 1)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
        }
        val statusView = TextView(activity).apply {
            text = "输入手机号获取官方短信验证码，无需手动识别网页滑块"
            textSize = 12.5f
            setLineSpacing(dp(2).toFloat(), 1.2f)
            setTextColor(MobileStyle.textSecondary)
        }
        val quickSwitchQr = TextView(activity).apply {
            text = "一键切换至红果 App 扫码登录 →"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(MobileStyle.accent)
            setPadding(0, dp(6), 0, 0)
            visibility = View.GONE
        }
        statusBox.addView(statusView)
        statusBox.addView(quickSwitchQr)

        fun setStatus(message: String, tone: Int = 0, offerQrSwitch: Boolean = false) {
            statusView.text = message
            when (tone) {
                1 -> {
                    val fill = if (MobileStyle.isDark) 0x1E34D399 else 0x1A059669
                    val stroke = if (MobileStyle.isDark) 0x5534D399 else 0x55059669
                    statusBox.background = MobileStyle.roundedBg(fill, 10, activity, stroke, 1)
                    statusView.setTextColor(statusTextColor(1))
                }
                2 -> {
                    val fill = if (MobileStyle.isDark) 0x1FF87171 else 0x1ADC2626
                    val stroke = if (MobileStyle.isDark) 0x5CF87171 else 0x55DC2626
                    statusBox.background = MobileStyle.roundedBg(fill, 10, activity, stroke, 1)
                    statusView.setTextColor(statusTextColor(2))
                }
                else -> {
                    statusBox.background = MobileStyle.roundedBg(MobileStyle.bgSurface, 10, activity, MobileStyle.border, 1)
                    statusView.setTextColor(statusTextColor(0))
                }
            }
            quickSwitchQr.visibility = if (offerQrSwitch) View.VISIBLE else View.GONE
        }

        val qrImage = ImageView(activity).apply {
            val side = dp(164)
            layoutParams = LinearLayout.LayoutParams(side, side)
        }
        val qrFrame = LinearLayout(activity).apply {
            background = MobileStyle.roundedBg(Color.WHITE, 14, activity)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(10)
            }
            visibility = View.GONE
            addView(qrImage)
        }

        fun active(id: Int) = id == session.generation && dialog?.isShowing == true &&
            !activity.isDestroyed && !activity.isFinishing

        fun cancelPendingNetwork() {
            countdownRunnable?.let(main::removeCallbacks)
            countdownRunnable = null
            main.removeCallbacksAndMessages(null)
            webLogin?.cancel()
            webLogin = null
            phoneLogin = null
            accountManager.cancelPhoneLogin()
            qrImage.setImageDrawable(null)
            qrFrame.visibility = View.GONE
        }

        fun complete(id: Int, creds: com.hongguotv.core.AccountCredentials) {
            if (!active(id)) return
            accountManager.applyCredentials(creds, { active(id) }) { result ->
                result.onSuccess {
                    Toast.makeText(activity, "欢迎回来，${it.nickname}", Toast.LENGTH_SHORT).show()
                    dialog?.dismiss()
                    onSuccess()
                }.onFailure {
                    session.retryVerification()
                    setStatus(it.message ?: "读取账号信息失败，请重新登录", tone = 2, offerQrSwitch = true)
                }
            }
        }

        // --- SMS 面板 ---
        fun fieldLabel(title: String) = TextView(activity).apply {
            text = title
            textSize = 12f
            setTextColor(MobileStyle.textSecondary)
            setPadding(0, 0, 0, dp(6))
        }

        val countryBtn = TextView(activity).apply {
            text = "+86 ▾"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(MobileStyle.textPrimary)
            background = MobileStyle.roundedBg(MobileStyle.bgSurface, 10, activity, MobileStyle.border, 1)
            setPadding(dp(12), dp(10), dp(10), dp(10))
            minimumHeight = dp(42)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) }
        }
        val phoneInput = MobileStyle.input(
            activity,
            "输入手机号（大陆 11 位）",
            InputType.TYPE_CLASS_PHONE,
            24,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val phoneRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
            addView(countryBtn)
            addView(phoneInput)
        }
        countryBtn.setOnClickListener {
            val labels = regions.map { "${it.name}  +${it.code}" }.toTypedArray()
            MobileStyle.showDialog(
                MobileStyle.dialogBuilder(activity)
                    .setTitle("选择国家 / 地区区号")
                    .setItems(labels) { _, which ->
                        countryCode = regions[which].code
                        countryBtn.text = "+$countryCode ▾"
                    }
                    .setNegativeButton("取消", null),
            )
        }

        val codeInput = MobileStyle.input(
            activity,
            "4~8 位短信验证码",
            InputType.TYPE_CLASS_NUMBER,
            8,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        lateinit var sendBtn: TextView
        fun refreshCountdown() {
            countdownRunnable?.let(main::removeCallbacks)
            countdownRunnable = null
            val gateLeft = accountManager.phoneRetryGate.remainingSeconds().toLong() * 1000L
            val targetUntil = maxOf(cooldownUntilMs, SystemClock.elapsedRealtime() + gateLeft)
            val tick = object : Runnable {
                override fun run() {
                    if (dialog?.isShowing != true) return
                    val leftSec = ((targetUntil - SystemClock.elapsedRealtime() + 999) / 1000).coerceAtLeast(0L)
                    if (leftSec > 0) {
                        sendBtn.isEnabled = false
                        sendBtn.alpha = 0.58f
                        sendBtn.text = "${leftSec}s 后重发"
                        main.postDelayed(this, 1000L)
                    } else {
                        sendBtn.isEnabled = true
                        sendBtn.alpha = 1f
                        sendBtn.text = "获取验证码"
                    }
                }
            }
            countdownRunnable = tick
            tick.run()
        }

        sendBtn = MobileStyle.button(activity, "获取验证码", primary = false, radiusDp = 10) {
            val gateWait = accountManager.phoneRetryGate.remainingSeconds()
            val localWait = ((cooldownUntilMs - SystemClock.elapsedRealtime() + 999) / 1000).coerceAtLeast(0L).toInt()
            val wait = maxOf(gateWait, localWait)
            if (wait > 0) {
                setStatus("请等待 ${wait} 秒后再重试发送验证码", tone = 2)
                refreshCountdown()
                return@button
            }
            val typed = phoneInput.text.toString().trim()
            val formatted = runCatching {
                if (typed.startsWith("+")) PhoneLogin.parse(typed) else PhoneLogin.format(countryCode, typed)
            }.getOrElse { err ->
                setStatus(err.message ?: "请输入正确的手机号", tone = 2)
                return@button
            }
            val id = session.begin(Mode.SMS) ?: return@button
            cancelPendingNetwork()
            val login = accountManager.newPhoneLogin().also { phoneLogin = it }
            sendBtn.isEnabled = false
            sendBtn.text = "发送中…"
            setStatus("正在请求发送官方短信验证码…", tone = 0)
            session.execute(id) {
                val result = runCatching { login.send(formatted) }
                main.post {
                    if (!active(id)) return@post
                    session.ready(id, result.isSuccess)
                    sendBtn.isEnabled = true
                    result.onSuccess { sent ->
                        cooldownUntilMs = SystemClock.elapsedRealtime() + sent.retrySeconds.coerceAtLeast(30) * 1000L
                        refreshCountdown()
                        setStatus("验证码已发送至 ${sent.maskedMobile}，请查收短信", tone = 1)
                    }.onFailure { err ->
                        val retrySec = (err as? PhoneLogin.Failure)?.retrySeconds ?: 0
                        if (retrySec > 0) {
                            cooldownUntilMs = maxOf(cooldownUntilMs, SystemClock.elapsedRealtime() + retrySec * 1000L)
                        }
                        refreshCountdown()
                        val msg = err.message ?: "验证码发送失败，请稍后重试"
                        setStatus(msg, tone = 2, offerQrSwitch = msg.contains("滑块") || msg.contains("扫码"))
                    }
                }
            }
        }.apply {
            minimumWidth = dp(104)
        }

        val codeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(14) }
            addView(codeInput)
            addView(sendBtn)
        }

        val verifyBtn = MobileStyle.button(activity, "立即验证登录", primary = true, radiusDp = 10) {
            val code = codeInput.text.toString().trim()
            val login = phoneLogin
            if (login == null) {
                setStatus("请先输入手机号并点击「获取验证码」", tone = 2)
                return@button
            }
            if (!code.matches(Regex("[0-9]{4,8}"))) {
                setStatus("请输入 4~8 位数字短信验证码", tone = 2)
                return@button
            }
            val id = session.verify() ?: return@button
            setStatus("正在校验短信验证码…", tone = 0)
            session.execute(id) {
                val result = runCatching { login.verify(code) }
                main.post {
                    if (!active(id)) return@post
                    result.onSuccess { complete(id, it) }.onFailure { err ->
                        session.retryVerification()
                        val failure = err as? PhoneLogin.Failure
                        if (failure != null && !failure.canRetryCode) {
                            phoneLogin = null
                        }
                        if (failure != null && failure.retrySeconds > 0) {
                            cooldownUntilMs = maxOf(cooldownUntilMs, SystemClock.elapsedRealtime() + failure.retrySeconds * 1000L)
                            refreshCountdown()
                        }
                        val msg = err.message ?: "验证码校验失败，请重试"
                        setStatus(msg, tone = 2, offerQrSwitch = msg.contains("滑块") || msg.contains("扫码"))
                    }
                }
            }
        }

        smsPane.addView(fieldLabel("手机号码"))
        smsPane.addView(phoneRow)
        smsPane.addView(fieldLabel("短信验证码"))
        smsPane.addView(codeRow)
        smsPane.addView(verifyBtn)

        // --- QR / App 授权面板 ---
        val qrGuide = TextView(activity).apply {
            text = "可使用另一台设备打开红果 App 扫码确认，\n或在本机一键拉起红果 App 授权登录"
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(MobileStyle.textSecondary)
            setLineSpacing(dp(2).toFloat(), 1.2f)
            setPadding(0, 0, 0, dp(12))
        }
        val appJumpBtn = MobileStyle.button(activity, "获取二维码 / 拉起红果 App 授权", primary = true, radiusDp = 10) {
            val id = session.begin(Mode.QR) ?: return@button
            cancelPendingNetwork()
            val login = accountManager.newLogin().also { webLogin = it }
            setStatus("正在获取授权二维码…", tone = 0)
            session.execute(id) {
                val result = runCatching {
                    val qr = login.qr()
                    qr to checkNotNull(BitmapFactory.decodeByteArray(qr.image, 0, qr.image.size))
                }
                main.post ready@{
                    if (!active(id)) return@ready
                    session.ready(id, result.isSuccess)
                    val (qr, bitmap) = result.getOrElse { err ->
                        setStatus(err.message ?: "获取二维码失败，请点击重试", tone = 2)
                        return@ready
                    }
                    qrImage.setImageBitmap(bitmap)
                    qrFrame.visibility = View.VISIBLE
                    setStatus("请使用另一台设备扫码，或在已跳转的红果 App 中确认", tone = 1)
                    if (qr.appUrl.isNotBlank() && dialog?.window?.decorView?.hasWindowFocus() == true) {
                        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(qr.appUrl))) }
                    }
                    val deadline = SystemClock.elapsedRealtime() + qr.expiresIn.coerceIn(1, 300) * 1000L
                    val poll = object : Runnable {
                        override fun run() {
                            if (!active(id)) return
                            if (SystemClock.elapsedRealtime() >= deadline) {
                                setStatus("二维码已过期，请点击下方按钮重新获取", tone = 2)
                                return
                            }
                            session.execute(id) {
                                val response = runCatching { if (login.poll()) login.credentials() else null }
                                main.post reply@{
                                    if (!active(id)) return@reply
                                    response.onSuccess {
                                        if (it == null) main.postDelayed(this, 2000L) else complete(id, it)
                                    }.onFailure { err ->
                                        setStatus(err.message ?: "授权状态查询失败，请刷新二维码", tone = 2)
                                    }
                                }
                            }
                        }
                    }
                    main.postDelayed(poll, 2000L)
                }
            }
        }
        qrPane.addView(qrFrame)
        qrPane.addView(qrGuide)
        qrPane.addView(appJumpBtn.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        })

        var currentMode: Mode? = null
        fun selectMode(mode: Mode) {
            val isSms = mode == Mode.SMS
            if (isSms && currentMode == Mode.SMS) return
            currentMode = mode
            tabSms.background = if (isSms) MobileStyle.roundedBg(MobileStyle.bgElevated, 8, activity, MobileStyle.border, 1) else null
            tabSms.setTextColor(if (isSms) MobileStyle.textPrimary else MobileStyle.textSecondary)
            tabSms.typeface = if (isSms) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

            tabQr.background = if (!isSms) MobileStyle.roundedBg(MobileStyle.bgElevated, 8, activity, MobileStyle.border, 1) else null
            tabQr.setTextColor(if (!isSms) MobileStyle.textPrimary else MobileStyle.textSecondary)
            tabQr.typeface = if (!isSms) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

            smsPane.visibility = if (isSms) View.VISIBLE else View.GONE
            qrPane.visibility = if (!isSms) View.VISIBLE else View.GONE
            if (isSms) {
                session.cancel()
                cancelPendingNetwork()
                if (dialog?.isShowing == true) refreshCountdown()
                setStatus("输入手机号获取官方短信验证码，支持大陆及常用境外号码", tone = 0)
            } else {
                appJumpBtn.performClick()
            }
        }
        tabSms.setOnClickListener { selectMode(Mode.SMS) }
        tabQr.setOnClickListener { selectMode(Mode.QR) }
        quickSwitchQr.setOnClickListener { selectMode(Mode.QR) }

        cardRoot.addView(smsPane)
        cardRoot.addView(qrPane)
        cardRoot.addView(statusBox)
        selectMode(Mode.SMS)

        val scroller = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            addView(cardRoot)
        }
        dialog = MobileStyle.dialogBuilder(activity)
            .setView(scroller)
            .setOnDismissListener {
                session.cancel()
                cancelPendingNetwork()
                worker.shutdownNow()
            }
            .create()
            .also { created ->
                created.show()
                created.window?.apply {
                    setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                    setDimAmount(0.76f)
                }
                refreshCountdown()
            }
        return requireNotNull(dialog)
    }
}
