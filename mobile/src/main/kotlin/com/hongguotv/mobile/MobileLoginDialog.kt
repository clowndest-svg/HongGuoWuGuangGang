// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.hongguotv.core.WebLogin
import java.util.concurrent.Executors

/**
 * 手机与平板端账号登录弹窗：支持手机号短信验证码登录与红果 App 跳转/扫码授权登录。
 */
internal object MobileLoginDialog {
    enum class Mode { SMS, QR }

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

        fun cancel() { generation++ }
    }

    fun show(
        activity: Activity,
        accountManager: MobileAccountManager,
        onSuccess: () -> Unit,
    ): AlertDialog {
        val worker = Executors.newSingleThreadExecutor()
        val main = Handler(Looper.getMainLooper())
        var webLogin: WebLogin? = null
        val session = Session(worker)
        var dialog: AlertDialog? = null

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val p = MobileStyle.dp(activity, 16)
            setPadding(p, p, p, p)
        }

        val statusView = TextView(activity).apply {
            text = "使用短信验证码或红果 App 扫码授权登录，同步追剧收藏、观看历史与新季预约。"
            textSize = 13f
            setTextColor(MobileStyle.textSecondary)
        }
        val qrImage = ImageView(activity).apply {
            val side = MobileStyle.dp(activity, 170)
            layoutParams = LinearLayout.LayoutParams(side, side).apply { gravity = Gravity.CENTER_HORIZONTAL }
        }

        fun active(id: Int) = id == session.generation && dialog?.isShowing == true &&
            !activity.isDestroyed && !activity.isFinishing

        fun begin(): WebLogin {
            main.removeCallbacksAndMessages(null)
            webLogin?.cancel()
            qrImage.setImageDrawable(null)
            return accountManager.newLogin().also { webLogin = it }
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
                    statusView.text = "读取账号信息失败，请重新登录"
                }
            }
        }

        val phoneInput = EditText(activity).apply {
            hint = "输入手机号（11位）"
            inputType = InputType.TYPE_CLASS_PHONE
            setTextColor(MobileStyle.textPrimary)
            setHintTextColor(MobileStyle.textMuted)
        }
        val codeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val codeInput = EditText(activity).apply {
            hint = "短信验证码"
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(MobileStyle.textPrimary)
            setHintTextColor(MobileStyle.textMuted)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val sendBtn = MobileStyle.button(activity, "发送验证码", primary = false) {
            val mobile = phoneInput.text.toString().trim()
            if (!mobile.matches(Regex("1[0-9]{10}"))) {
                Toast.makeText(activity, "请输入 11 位手机号", Toast.LENGTH_SHORT).show()
                return@button
            }
            val id = session.begin(Mode.SMS) ?: return@button
            val login = begin()
            statusView.text = "正在发送验证码…"
            session.execute(id) {
                val result = runCatching { login.send(mobile) }
                main.post {
                    if (!active(id)) return@post
                    session.ready(id, result.isSuccess)
                    statusView.text = result.fold(
                        { "验证码已发送至 ${it.maskedMobile}" }, { "发送失败，请重试" })
                }
            }
        }
        codeRow.addView(codeInput)
        codeRow.addView(sendBtn)

        val verifyBtn = MobileStyle.button(activity, "短信验证码登录", primary = true) {
            val code = codeInput.text.toString().trim()
            val login = webLogin
            val id = if (login != null && code.length >= 4) session.verify() else null
            if (login == null || id == null) {
                Toast.makeText(activity, "请先发送并填写验证码", Toast.LENGTH_SHORT).show()
                return@button
            }
            main.removeCallbacksAndMessages(null)
            statusView.text = "正在校验登录…"
            session.execute(id) {
                val result = runCatching { login.verify(code) }
                main.post {
                    if (!active(id)) return@post
                    result.onSuccess { complete(id, it) }.onFailure {
                        session.retryVerification()
                        statusView.text = "验证码校验失败"
                    }
                }
            }
        }

        val appJumpBtn = MobileStyle.button(activity, "获取二维码 / 一键拉起红果 App 授权") {
            val id = session.begin(Mode.QR) ?: return@button
            val login = begin()
            statusView.text = "正在获取授权二维码…"
            session.execute(id) {
                val result = runCatching {
                    val qr = login.qr()
                    qr to checkNotNull(BitmapFactory.decodeByteArray(qr.image, 0, qr.image.size))
                }
                main.post ready@{
                    if (!active(id)) return@ready
                    session.ready(id, result.isSuccess)
                    val (qr, bitmap) = result.getOrNull() ?: run {
                        statusView.text = "获取二维码失败"
                        return@ready
                    }
                    qrImage.setImageBitmap(bitmap)
                    statusView.text = "请用另一台设备扫码，或跳转红果 App 授权"
                    if (qr.appUrl.isNotBlank() && dialog?.window?.decorView?.hasWindowFocus() == true) {
                        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(qr.appUrl))) }
                    }
                    val deadline = android.os.SystemClock.elapsedRealtime() + qr.expiresIn.coerceIn(1, 300) * 1000L
                    val poll = object : Runnable {
                        override fun run() {
                            if (!active(id)) return
                            if (android.os.SystemClock.elapsedRealtime() >= deadline) {
                                statusView.text = "二维码已过期，请刷新"
                                return
                            }
                            session.execute(id) {
                                val response = runCatching { if (login.poll()) login.credentials() else null }
                                main.post reply@{
                                    if (!active(id)) return@reply
                                    response.onSuccess {
                                        if (it == null) main.postDelayed(this, 2000L) else complete(id, it)
                                    }.onFailure { statusView.text = "授权失败，请刷新二维码" }
                                }
                            }
                        }
                    }
                    main.postDelayed(poll, 2000L)
                }
            }
        }

        root.addView(statusView)
        root.addView(phoneInput)
        root.addView(codeRow)
        root.addView(verifyBtn.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = MobileStyle.dp(activity, 8)
                bottomMargin = MobileStyle.dp(activity, 8)
            }
        })
        root.addView(appJumpBtn)
        root.addView(qrImage)

        dialog = AlertDialog.Builder(activity)
            .setTitle("登录红果账号")
            .setView(root)
            .setNegativeButton("关闭", null)
            .setOnDismissListener {
                session.cancel()
                main.removeCallbacksAndMessages(null)
                webLogin?.cancel()
                worker.shutdownNow()
            }
            .show()
        return requireNotNull(dialog)
    }
}
