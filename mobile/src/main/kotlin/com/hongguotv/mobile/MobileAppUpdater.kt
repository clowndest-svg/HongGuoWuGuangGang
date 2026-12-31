// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import com.hongguotv.core.AppUpdate
import com.hongguotv.core.AppUpdateSource
import com.hongguotv.core.SelfHostedUpdateSource
import com.hongguotv.core.UpdateFiles
import java.io.File
import java.io.IOException
import java.security.PublicKey
import java.security.cert.CertificateFactory
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * 手机/平板端 RSA-2048 签名自动更新器（主源 https://www.scientificexploration.art/hongguotv/mobile/manifest.json，备用 http://124.220.54.64/hongguotv/mobile/manifest.json）。
 */
internal class MobileAppUpdater(
    private val activity: Activity,
    sourceOverride: AppUpdateSource? = null,
) {
    companion object {
        @Suppress("DEPRECATION")
        fun signingPublicKey(context: Context): PublicKey? = runCatching {
            val flags = PackageManager.GET_SIGNATURES or
                (if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else 0)
            val info = context.packageManager.getPackageInfo(context.packageName, flags)
            val certs = (if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else null)
                ?.takeIf { it.isNotEmpty() } ?: info.signatures
            val signer = certs?.singleOrNull() ?: return null
            CertificateFactory.getInstance("X.509").generateCertificate(signer.toByteArray().inputStream()).publicKey
        }.getOrNull()

        @Suppress("DEPRECATION")
        fun verifySameSigner(
            context: Context,
            candidatePath: String,
            expectedPackageName: String = context.packageName,
            minVersionCode: Long = 0L,
        ) {
            val flags = PackageManager.GET_SIGNATURES or
                (if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else 0)
            val installed = context.packageManager.getPackageInfo(context.packageName, flags)
            val candidate = context.packageManager.getPackageArchiveInfo(candidatePath, flags)
                ?: throw IOException("无法解析下载的安装包")
            if (candidate.packageName != expectedPackageName) {
                throw IOException("安装包标识不匹配（${candidate.packageName}），已阻止安装")
            }
            val candVersionCode = if (Build.VERSION.SDK_INT >= 28) {
                candidate.longVersionCode
            } else {
                candidate.versionCode.toLong()
            }
            if (minVersionCode > 0L && candVersionCode != minVersionCode) {
                throw IOException("安装包版本号与清单不符（$candVersionCode / $minVersionCode），已阻止安装")
            }
            fun sigs(p: PackageInfo): Set<String> {
                val arr = (if (Build.VERSION.SDK_INT >= 28) p.signingInfo?.apkContentsSigners else null)
                    ?.takeIf { it.isNotEmpty() } ?: p.signatures
                return arr?.map { it.toCharsString() }?.toSet().orEmpty()
            }
            val cur = sigs(installed)
            val cand = sigs(candidate)
            if (cur.isEmpty() || cand.isEmpty() || cur != cand) {
                throw IOException("新版本签名证书与当前应用不一致，已阻止安装")
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hg-mobile-updater").apply { isDaemon = true }
    }
    private val prefs = activity.getSharedPreferences("mobile_updates", Activity.MODE_PRIVATE)
    private val updatesDir by lazy { File(activity.cacheDir, "updates") }
    private val apkFile by lazy { File(updatesDir, "mobile-update.apk") }

    internal fun cleanupUpdateApks(keep: File? = null) {
        val files = updatesDir.listFiles() ?: return
        for (file in files) {
            if (keep != null && file.absolutePath == keep.absolutePath) continue
            if (file.isFile && (file.name.endsWith(".apk", ignoreCase = true) || file.name.endsWith(".tmp", ignoreCase = true))) {
                runCatching { file.delete() }
            }
        }
    }

    private val source: AppUpdateSource = sourceOverride ?: SelfHostedUpdateSource(
        publicKeyProvider = { signingPublicKey(activity) },
        fallback = null,
        highWaterMark = { prefs.getLong("high_water", BuildConfig.VERSION_CODE.toLong()) },
        onAcceptedVersion = { ver ->
            prefs.edit().putLong("high_water", maxOf(ver, prefs.getLong("high_water", 0L))).apply()
        },
        host = SelfHostedUpdateSource.DEFAULT_FALLBACK_HOST,
        port = 80,
        basePath = "/hongguotv/mobile",
        sdk = Build.VERSION.SDK_INT,
        expectedPackageName = "com.hongguotv.mobile",
        apkFileRegex = Regex("hongguotv-mobile-[0-9][0-9A-Za-z.+-]{0,80}-android[568]\\.apk"),
    )

    @Volatile var availableUpdate: AppUpdate? = null
        private set
    @Volatile var statusText: String = "当前版本 v${BuildConfig.VERSION_NAME}"
        private set
    @Volatile var busy: Boolean = false
        private set
    private var currentTask: Future<*>? = null
    private var activeDialog: AlertDialog? = null
    private var pendingInstallPermission = false
    private var started = false
    @Volatile private var destroyed = false
    private var verified: AppUpdate? = null
    private var deferred = false
    private val foreground get() = started && !destroyed && !activity.isFinishing && !activity.isDestroyed

    private fun post(action: () -> Unit) {
        if (!destroyed) main.post { if (!destroyed) action() }
    }
    var onStateChanged: (() -> Unit)? = null
    var onUpdateFound: ((AppUpdate) -> Unit)? = null

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!started) return
            check(manual = false)
            main.postDelayed(this, 60_000L)
        }
    }

    private val initialCheckRunnable = Runnable {
        if (started) check(manual = false)
    }

    fun start() {
        if (destroyed || started) return
        started = true
        main.removeCallbacks(initialCheckRunnable)
        main.removeCallbacks(pollRunnable)
        main.postDelayed(initialCheckRunnable, 2500L)
        main.postDelayed(pollRunnable, 60_000L)
    }

    fun pause() {
        started = false
        main.removeCallbacks(initialCheckRunnable)
        main.removeCallbacks(pollRunnable)
    }

    fun destroy() {
        destroyed = true
        started = false
        onStateChanged = null
        onUpdateFound = null
        main.removeCallbacksAndMessages(null)
        activeDialog?.dismiss()
        activeDialog = null
        currentTask?.cancel(true)
        worker.shutdownNow()
        runCatching { source.close() }
    }

    fun check(manual: Boolean = true) {
        if (destroyed || busy) return
        if (!manual) {
            if (!foreground || deferred || pendingInstallPermission) return
            val last = prefs.getLong("last_check", 0L)
            if (last > 0 && System.currentTimeMillis() - last in 0L until 900_000L) return
        }
        busy = true
        if (manual) updateStatus("正在检查服务器最新版本…")
        currentTask = worker.submit {
            try {
                val update = source.latest()
                // 仅在远端清单拉取成功后记录检查时间，离线启动失败不会静默屏蔽后续 15 分钟更新检测。
                prefs.edit().putLong("last_check", System.currentTimeMillis()).apply()
                val hasNewer = update.newerThan(BuildConfig.VERSION_CODE.toLong(), Build.VERSION.SDK_INT)
                if (!hasNewer) {
                    cleanupUpdateApks()
                }
                post {
                    busy = false
                    if (hasNewer) {
                        availableUpdate = update
                        updateStatus("发现新版本 v${update.versionName}")
                        if (manual) {
                            if (foreground) showUpdateDialog(update)
                        } else if (foreground) {
                            onUpdateFound?.invoke(update)
                        }
                    } else {
                        availableUpdate = null
                        updateStatus("已是最新版本 v${BuildConfig.VERSION_NAME}")
                        // 无新版不弹窗，仅手动检查时轻 Toast 反馈。
                        if (manual && foreground) {
                            Toast.makeText(activity, "当前 v${BuildConfig.VERSION_NAME} 已是最新版本", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } catch (error: Exception) {
                post {
                    busy = false
                    val msg = error.message ?: "更新检查失败"
                    updateStatus("更新检查失败：$msg")
                    if (manual && foreground) {
                        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    fun showUpdateDialog(update: AppUpdate) {
        if (!foreground) return
        activeDialog?.dismiss()
        val notes = update.notes.ifBlank { "包含清晰度提升、扩展功能优化与稳定性改进。" }
        activeDialog = MobileStyle.showDialog(
            MobileStyle.dialogBuilder(activity)
                .setTitle("发现新版本 v${update.versionName}")
                .setMessage("大小：${"%.2f".format(update.size / 1024.0 / 1024.0)} MB\n\n$notes")
                .setPositiveButton("立即下载安装") { _, _ -> downloadAndInstall(update) }
                .setNegativeButton("稍后再说", null),
        )
    }

    fun downloadAndInstall(update: AppUpdate) {
        if (busy || !foreground || update !== availableUpdate ||
            !update.newerThan(BuildConfig.VERSION_CODE.toLong(), Build.VERSION.SDK_INT)) return
        verified = null
        deferred = false
        busy = true
        updateStatus("正在下载 v${update.versionName} (0%)…")
        currentTask = worker.submit {
            try {
                cleanupUpdateApks()
                // 仅临时断流或超时重试一次，校验失败直接停止。
                for (attempt in 0..1) {
                    try {
                        source.download(update, apkFile) { pct ->
                            post { updateStatus("正在下载 v${update.versionName} (${pct.coerceIn(0, 100)}%)…") }
                        }
                        break
                    } catch (error: IOException) {
                        if (attempt > 0 || destroyed || Thread.currentThread().isInterrupted ||
                            error !is java.net.SocketTimeoutException && error !is java.net.SocketException &&
                            error !is java.io.EOFException) throw error
                    }
                }
                verify(update)
                post {
                    busy = false
                    verified = update
                    deferred = true
                    updateStatus("下载校验完成，等待安装")
                    if (foreground) launchInstaller()
                }
            } catch (error: Exception) {
                cleanupUpdateApks()
                post {
                    busy = false
                    val msg = error.message ?: "下载失败"
                    updateStatus("更新失败：$msg")
                    showInfo("更新失败", msg)
                }
            }
        }
    }

    private fun verify(update: AppUpdate) {
        if (update.versionCode < prefs.getLong("high_water", 0L) || !UpdateFiles.verify(apkFile, update))
            throw IOException("安装包校验失败")
        verifySameSigner(activity, apkFile.absolutePath, activity.packageName, update.versionCode)
    }

    private fun launchInstaller() {
        if (!foreground || verified == null || verified !== availableUpdate) return
        deferred = false
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            activeDialog = MobileStyle.showDialog(
                MobileStyle.dialogBuilder(activity)
                    .setTitle("需要开启安装权限")
                    .setMessage("请在系统设置中允许「红果短剧」安装未知应用，授权后将自动继续升级。")
                    .setPositiveButton("去开启") { _, _ ->
                        if (!foreground) return@setPositiveButton
                        pendingInstallPermission = true
                        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
                        runCatching { activity.startActivity(intent) }
                            .onFailure {
                                pendingInstallPermission = false
                                updateStatus("无法打开安装权限页面，请手动前往系统设置，为红果短剧开启「安装未知应用」权限后重试")
                            }
                    }
                    .setNegativeButton("取消") { _, _ -> pendingInstallPermission = false },
            )
            return
        }
        runCatching {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.updatefileprovider", apkFile)
            activity.startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }.onFailure { showInfo("安装失败", "无法调起系统安装器") }
    }

    fun onHostResume() {
        if (!foreground || busy || (!deferred && !pendingInstallPermission)) return
        val update = verified ?: return
        if (pendingInstallPermission) {
            pendingInstallPermission = false
            if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
                updateStatus("未授权安装，可点击更新重试")
                return
            }
        }
        busy = true
        currentTask = worker.submit {
            val valid = runCatching { verify(update) }.isSuccess
            if (!valid) cleanupUpdateApks()
            post {
                busy = false
                deferred = valid
                if (valid) launchInstaller() else {
                    verified = null
                    updateStatus("安装包校验失败，请重新下载")
                }
            }
        }
    }

    private fun updateStatus(text: String) {
        if (destroyed) return
        statusText = text
        onStateChanged?.invoke()
    }

    private fun showInfo(title: String, message: String) {
        if (!foreground) return
        activeDialog?.dismiss()
        activeDialog = MobileStyle.showDialog(
            MobileStyle.dialogBuilder(activity)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("知道了", null),
        )
    }
}
