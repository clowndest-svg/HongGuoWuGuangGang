// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.os.Looper
import com.hongguotv.core.AppUpdate
import com.hongguotv.core.AppUpdateRoute
import com.hongguotv.core.AppUpdateSource
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23])
@LooperMode(LooperMode.Mode.PAUSED)
class AppUpdaterBackgroundTest {
    @Test
    fun selectedRouteSurvivesRecreationAndAllowsAFreshCheck() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val preferences = activity.getSharedPreferences("app_updates", 0)
        preferences.edit().putString("route", "unknown-route").putLong("last_attempt", 1234L)
            .putBoolean("automatic", false).commit()
        val updater = AppUpdater(activity) { false }
        try {
            assertEquals(AppUpdateRoute.AUTOMATIC, updater.updateRoute)
            updater.updateRoute = AppUpdateRoute.GH_PROXY
            assertFalse(preferences.contains("last_attempt"))
            assertFalse(preferences.getBoolean("automatic", true))

            val recreated = AppUpdater(activity) { false }
            try {
                assertEquals(AppUpdateRoute.GH_PROXY, recreated.updateRoute)
            } finally {
                recreated.destroy()
            }
        } finally {
            updater.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun automaticCheckDoesNotOpenDialogOrStealBrowsingFocus() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val called = CountDownLatch(1)
        val source = object : AppUpdateSource {
            override fun latest(): AppUpdate {
                called.countDown()
                throw java.io.IOException("test offline")
            }
            override fun download(update: AppUpdate, file: File, progress: (Int) -> Unit) = Unit
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val updater = AppUpdater(activity, source) { true }
        try {
            activity.getSharedPreferences("app_updates", 0).edit().clear().putBoolean("automatic", true).commit()
            updater.resume()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
            assertTrue(called.await(5, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(updater.showing)
            updater.show(null)
            assertTrue(updater.showing)
        } finally {
            updater.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun returningWithInstallResultDoesNotOpenUpdateDialog() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val updater = AppUpdater(activity) { false }
        try {
            activity.getSharedPreferences("update_install_session", 0).edit()
                .putString("result_text", "安装已取消").commit()
            updater.resume()
            assertFalse(updater.showing)
            assertFalse(activity.getSharedPreferences("update_install_session", 0).contains("result_text"))
        } finally {
            updater.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Config(sdk = [26])
    @Test fun activityPromptsOnceForNewUpdateOnCatalogWhileKeepingBannerUsable() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        fun field(owner: Any, name: String) = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }
        try {
            val library = requireNotNull(field(activity, "library").get(activity))
            val account = requireNotNull(field(activity, "cloudAccount").get(activity))
            for ((owner, name) in listOf(library to "loader", account to "worker"))
                (field(owner, name).get(owner) as java.util.concurrent.ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            val updater = field(activity, "updater").get(activity) as AppUpdater
            val tools = field(activity, "tvTools").get(activity) as TvTools
            val extras = field(activity, "extras").get(activity) as LocalExtrasStore
            field(activity, "foreground").set(activity, true)
            field(activity, "screen").set(activity, "catalog")
            field(activity, "tab").set(activity, 8)
            val container = android.widget.LinearLayout(activity)
            activity.setContentView(container)
            val card = android.widget.Button(activity)
            container.addView(card)
            activity.javaClass.getDeclaredMethod("renderGlobalUpdateBanner", android.widget.LinearLayout::class.java)
                .apply { isAccessible = true }.invoke(activity, container)
            val banner = container.getChildAt(1) as android.widget.TextView
            card.requestFocus()
            val update = AppUpdate(BuildConfig.VERSION_CODE + 1L, "1.1", 23, "kotlin-v1.1",
                "hongguotv-kotlin-1.1-android6.apk", 1L, "a".repeat(64), "")
            field(updater, "available").set(updater, update)
            updater.onUpdateAvailableChanged!!.invoke()
            // 随心看 Tab 8 不弹升级确认框
            assertFalse(tools.showing)
            assertEquals(android.view.View.VISIBLE, banner.visibility)
            assertTrue(banner.text.contains("1.1"))

            // 切换到普通目录 Tab 时自动弹窗一次，并记录已提示版本号
            field(activity, "tab").set(activity, 1)
            updater.onUpdateAvailableChanged!!.invoke()
            assertTrue(tools.showing)
            assertEquals(update.versionCode, extras.promptedUpdateVersionCode)
            tools.close()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(tools.showing)

            // 同一版本状态变化不会重复弹窗
            field(updater, "downloading").set(updater, true)
            updater.onDownloadStateChanged!!.invoke()
            assertTrue(banner.text.contains("正在下载"))
            updater.interrupt()
            assertFalse(banner.text.contains("正在下载"))
            field(updater, "ready").set(updater, true)
            updater.onUpdateAvailableChanged!!.invoke()
            assertFalse(tools.showing)
            assertTrue(banner.text.contains("已下载就绪"))
            assertFalse(updater.showing)
            updater.resume()
            banner.performClick()
            assertTrue(updater.showing)
            updater.updateRoute = AppUpdateRoute.GH_PROXY
            assertEquals(android.view.View.GONE, banner.visibility)
        } finally {
            controller.destroy()
        }
    }

}
