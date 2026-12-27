// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [21, 23, 26, 33])
class UpdateInstallSessionTest {
    @Test
    fun sessionSubmissionUsesNonExportedBroadcastReceiverAndAbandonsOrphans() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            val installer = activity.packageManager.packageInstaller
            val orphanId = installer.createSession(
                PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            )
            assertNotNull(installer.getSessionInfo(orphanId))

            val file = File(activity.cacheDir, "session-test.apk").apply { writeText("安装会话测试") }
            val id = UpdateInstallSession.submit(activity, file)
            assertNull("Orphaned previous session must be abandoned", installer.getSessionInfo(orphanId))
            assertNotNull(installer.getSessionInfo(id))
            assertEquals(id, activity.getSharedPreferences("update_install_session", 0).getInt("active", -1))

            val pending = PendingIntent.getBroadcast(
                activity,
                id,
                Intent(activity, UpdateInstallResultReceiver::class.java),
                PendingIntent.FLAG_NO_CREATE,
            )
            assertNotNull(pending)
            assertFalse(shadowOf(pending).isImmutable)
            assertEquals(UpdateInstallResultReceiver::class.java.name, shadowOf(pending).savedIntent.component!!.className)
            assertFalse(
                activity.packageManager.getReceiverInfo(
                    android.content.ComponentName(activity, UpdateInstallResultReceiver::class.java),
                    0,
                ).exported
            )
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun unreadableApkAbandonsSessionAndClearsPendingState() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            assertThrows(java.io.IOException::class.java) {
                UpdateInstallSession.submit(activity, File(activity.cacheDir, "missing.apk"))
            }
            assertTrue(activity.packageManager.packageInstaller.mySessions.isEmpty())
            assertEquals(-1, activity.getSharedPreferences("update_install_session", 0).getInt("active", -1))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun interruptedThreadAbortsApkCopyAndAbandonsSession() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            val file = File(activity.cacheDir, "interrupted-test.apk").apply { writeBytes(ByteArray(64 * 1024) { 1 }) }
            Thread.currentThread().interrupt()
            try {
                assertThrows(java.io.InterruptedIOException::class.java) {
                    UpdateInstallSession.submit(activity, file)
                }
            } finally {
                Thread.interrupted()
            }
            assertTrue(activity.packageManager.packageInstaller.mySessions.isEmpty())
            assertEquals(-1, activity.getSharedPreferences("update_install_session", 0).getInt("active", -1))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun broadcastReceiverHandlesConfirmationAndTerminalResultForBalCompatibility() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val preferences = app.getSharedPreferences("update_install_session", 0)
        preferences.edit().putInt("active", 11).remove("result_text").commit()
        val receiver = UpdateInstallResultReceiver()

        // Untracked session ID is ignored.
        receiver.onReceive(
            app,
            Intent(app, UpdateInstallResultReceiver::class.java)
                .putExtra(PackageInstaller.EXTRA_SESSION_ID, 99)
                .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                .putExtra(Intent.EXTRA_INTENT, Intent("test.UNTRACKED_CONFIRM")),
        )
        assertNull(shadowOf(app).nextStartedActivity)

        // Tracked PENDING_USER_ACTION launches confirmation with NEW_TASK flag.
        receiver.onReceive(
            app,
            Intent(app, UpdateInstallResultReceiver::class.java)
                .putExtra(PackageInstaller.EXTRA_SESSION_ID, 11)
                .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                .putExtra(Intent.EXTRA_INTENT, Intent("test.RECEIVER_CONFIRM")),
        )
        val launched = shadowOf(app).nextStartedActivity
        assertNotNull(launched)
        assertEquals("test.RECEIVER_CONFIRM", launched.action)
        assertTrue((launched.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        assertEquals(11, preferences.getInt("active", -1))

        // Terminal failure clears active and records result_text without needing Activity BAL.
        receiver.onReceive(
            app,
            Intent(app, UpdateInstallResultReceiver::class.java)
                .putExtra(PackageInstaller.EXTRA_SESSION_ID, 11)
                .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_BLOCKED),
        )
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(-1, preferences.getInt("active", -1))
        assertTrue(preferences.getString("result_text", "").orEmpty().contains("系统阻止安装"))
    }

    @Test
    fun onlyTrackedSessionCanOpenSystemConfirmation() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        app.getSharedPreferences("update_install_session", 0).edit().putInt("active", 7).commit()
        val confirmation = Intent("test.SYSTEM_CONFIRM")
        fun result(id: Int) = Intent(app, UpdateInstallResultActivity::class.java)
            .putExtra(PackageInstaller.EXTRA_SESSION_ID, id)
            .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
            .putExtra(Intent.EXTRA_INTENT, confirmation)
        val rejected = Robolectric.buildActivity(UpdateInstallResultActivity::class.java, result(8)).create()
        assertNull(shadowOf(rejected.get()).nextStartedActivity)
        rejected.destroy()
        val accepted = Robolectric.buildActivity(UpdateInstallResultActivity::class.java, result(7)).create()
        assertEquals("test.SYSTEM_CONFIRM", shadowOf(accepted.get()).nextStartedActivity.action)
        accepted.destroy()
        assertFalse(app.packageManager.getActivityInfo(
            android.content.ComponentName(app, UpdateInstallResultActivity::class.java), 0).exported)
    }

    @Test
    fun terminalFailureClearsTrackedSessionWithoutLaunchingConfirmation() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val preferences = app.getSharedPreferences("update_install_session", 0)
        preferences.edit().putInt("active", 7).commit()
        val intent = Intent(app, UpdateInstallResultActivity::class.java)
            .putExtra(PackageInstaller.EXTRA_SESSION_ID, 7)
            .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_BLOCKED)
        val controller = Robolectric.buildActivity(UpdateInstallResultActivity::class.java, intent).create()
        assertNull(shadowOf(controller.get()).nextStartedActivity)
        assertEquals(-1, preferences.getInt("active", -1))
        controller.destroy()
    }
}
