// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import java.io.File

/** 将已校验安装包交给系统会话，避免依赖厂商安装器组件名及外部文件读取权限。 */
internal object UpdateInstallSession {
    fun submit(context: Context, apk: File): Int {
        if (Thread.currentThread().isInterrupted) {
            throw java.io.InterruptedIOException("安装准备已取消")
        }
        val installer = context.packageManager.packageInstaller
        val preferences = context.getSharedPreferences("update_install_session", Context.MODE_PRIVATE)
        val previous = preferences.getInt("active", -1)
        if (previous >= 0) runCatching { installer.abandonSession(previous) }
        // 清理遗留孤儿会话，防止多次更新中断后耗尽系统会话配额。
        runCatching { installer.mySessions }.getOrDefault(emptyList()).forEach { existing ->
            runCatching { installer.abandonSession(existing.sessionId) }
        }
        preferences.edit().remove("active").remove("result_text").apply()
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        params.setSize(apk.length())
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { output ->
                    apk.inputStream().use { input ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            if (Thread.currentThread().isInterrupted) {
                                throw java.io.InterruptedIOException("安装准备已取消")
                            }
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                        }
                    }
                    if (Thread.currentThread().isInterrupted) {
                        throw java.io.InterruptedIOException("安装准备已取消")
                    }
                    session.fsync(output)
                }
                // 使用非导出 BroadcastReceiver 接收回调，兼容 Android 15/16 BAL 限制，确保终态必清 active。
                val callback = Intent(context, UpdateInstallResultReceiver::class.java)
                    .putExtra(PackageInstaller.EXTRA_SESSION_ID, id)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val pending = PendingIntent.getBroadcast(context, id, callback, flags)
                check(preferences.edit().putInt("active", id).commit()) { "保存安装会话失败" }
                if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("安装准备已取消")
                session.commit(pending.intentSender)
            }
            return id
        } catch (error: Exception) {
            runCatching { installer.abandonSession(id) }
            preferences.edit().remove("active").apply()
            throw error
        }
    }
}

@Suppress("DEPRECATION")
internal fun handleUpdateInstallResult(context: Context, intent: Intent?, fromActivity: Boolean) {
    if (intent == null) return
    val preferences = context.getSharedPreferences("update_install_session", Context.MODE_PRIVATE)
    val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
    if (id < 0 || preferences.getInt("active", -1) != id) return
    val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
    if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
        val rawConfirmation =
            if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            else intent.getParcelableExtra(Intent.EXTRA_INTENT)
        val opened =
            rawConfirmation != null &&
                runCatching {
                    val launch = if (fromActivity) rawConfirmation else Intent(rawConfirmation).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launch)
                }.isSuccess
        if (!opened) {
            preferences.edit().remove("active").apply()
            runCatching { context.packageManager.packageInstaller.abandonSession(id) }
            val message = "系统安装会话无法打开确认页，请返回更新页选择常规安装或保存安装包"
            preferences.edit().putString("result_text", message).apply()
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    } else {
        preferences.edit().remove("active").apply()
        // 仅记录状态码，不记录可能包含文件路径的系统错误正文。
        android.util.Log.i("HongguoTV", "Update session result status=$status")
        if (status != PackageInstaller.STATUS_SUCCESS) {
            val message = installResultMessage(status)
            preferences.edit().putString("result_text", message).apply()
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }
}

/** 不对外导出；通过 BroadcastReceiver 处理系统安装会话结果，避免 Android 15/16 BAL 丢失终态回调。 */
class UpdateInstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        handleUpdateInstallResult(context, intent, fromActivity = false)
    }
}

/** 不对外导出；保留兼容入口，复用统一会话结果处理逻辑。 */
class UpdateInstallResultActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        handleUpdateInstallResult(this, intent, fromActivity = true)
        finish()
    }
}

internal fun installResultMessage(status: Int): String = when (status) {
    PackageInstaller.STATUS_FAILURE_ABORTED -> "安装已取消，可返回更新页重试或保存安装包。"
    PackageInstaller.STATUS_FAILURE_BLOCKED -> "系统阻止安装，请允许未知来源，或保存安装包后用文件管理器打开。"
    PackageInstaller.STATUS_FAILURE_STORAGE -> "存储空间不足，请清理空间后重试。"
    PackageInstaller.STATUS_FAILURE_CONFLICT -> "安装包与已安装应用冲突，请确认旧版来源和签名；无需先卸载，可保存安装包排查。"
    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "系统认为安装包不兼容，可返回更新页保存安装包并检查系统版本。"
    else -> "系统安装未完成（状态 $status），可返回更新页选择其他安装方式或保存安装包。"
}
