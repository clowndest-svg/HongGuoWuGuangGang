// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.content.Context
import android.util.Base64
import com.hongguotv.core.AccountCredentials
import com.hongguotv.core.CloudAccountClient
import com.hongguotv.core.CloudReservation
import com.hongguotv.core.RelatedWork
import com.hongguotv.core.ReservationSuppressionGuard
import com.hongguotv.core.Series
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.ProviderException
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class AccountControllerTest {
    private fun freshAesKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private class FakeKeyBackend(
        private val aesProvider: (alias: String, attempt: Int) -> SecretKey = { _, _ ->
            KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        },
        private val legacyProvider: (
            rsaAlias: String,
            wrappedKey: String?,
            saveWrappedKey: (String) -> Unit,
            attempt: Int,
        ) -> SecretKey = { _, _, _, _ ->
            throw IllegalStateException("legacy key unavailable")
        },
    ) : AccountKeyBackend {
        val deletedAliases = mutableListOf<String>()
        var aesCalls = 0
        var legacyCalls = 0

        override fun loadOrCreateAesKey(alias: String): SecretKey = aesProvider(alias, ++aesCalls)

        override fun loadOrCreateLegacyKey(
            rsaAlias: String,
            wrappedKey: String?,
            saveWrappedKey: (String) -> Unit,
        ): SecretKey = legacyProvider(rsaAlias, wrappedKey, saveWrappedKey, ++legacyCalls)

        override fun deleteAliases(vararg aliases: String) {
            deletedAliases.addAll(aliases)
        }
    }

    @Test
    fun accountStoreRetainsApplicationContextInsteadOfActivity() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val store = AccountStore(activity, sdkInt = 26, backend = FakeKeyBackend())
            val appContext =
                AccountStore::class.java
                    .getDeclaredField("appContext")
                    .apply { isAccessible = true }
                    .get(store)
            assertSame(activity.applicationContext, appContext)
            assertNotSame(activity, appContext)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun api23SaveDropsStaleWrappedKeyFromD2DRestoreSoReloginSucceeds() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("cloud_account_secure", Context.MODE_PRIVATE)
        prefs.edit()
            .clear()
            .putString("wrapped_key", "stale-d2d-wrapped-key")
            .putString("session", "corrupted-session")
            .commit()

        val activeKey = freshAesKey()
        val backend = FakeKeyBackend(
            aesProvider = { _, _ -> activeKey },
            legacyProvider = { _, wrapped, _, _ ->
                check(wrapped == null) { "账号加密密钥已丢失，请重新登录" }
                activeKey
            },
        )
        val store = AccountStore(app, sdkInt = 31, backend = backend)

        // Initial read sees stale wrapped_key without matching RSA key and fails cleanly.
        assertThrows(IllegalStateException::class.java) { store.read() }

        // Re-login drops stale wrapped_key on API 23+, uses fresh AES Keystore key, and persists.
        val expected = AccountCredentials("sessionid=recovered", deviceId = "dev-1", installId = "ins-1")
        store.save(expected)
        assertFalse(prefs.contains("wrapped_key"))
        assertTrue(backend.deletedAliases.contains("hongguotv.cloud.account.v1.rsa"))
        assertEquals(expected, store.read())
    }

    @Test
    fun api23SaveRecoversOnceFromCorruptedKeystoreExceptionsAndInvalidKey() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("cloud_account_secure", Context.MODE_PRIVATE)
        val expected = AccountCredentials("sessionid=relogin", deviceId = "dev-2")

        // 1) InvalidKeyException (GeneralSecurityException) thrown by Cipher.init on broken SecretKey
        // 2) ProviderException thrown by Keystore daemon
        // 3) IllegalStateException thrown by invalidated Keystore entry
        val failures: List<(Int, SecretKey) -> SecretKey> = listOf(
            { attempt, good ->
                if (attempt == 1) SecretKeySpec(byteArrayOf(1, 2, 3), "AES") else good
            },
            { attempt, good ->
                if (attempt == 1) throw ProviderException("Keystore operation failed") else good
            },
            { attempt, good ->
                if (attempt == 1) throw IllegalStateException("Key permanently invalidated") else good
            },
            { attempt, good ->
                if (attempt == 1) throw InvalidKeyException("Invalidated key") else good
            },
        )

        for (behavior in failures) {
            prefs.edit().clear().putString("session", "stale-cipher").commit()
            val goodKey = freshAesKey()
            val backend = FakeKeyBackend(aesProvider = { _, attempt -> behavior(attempt, goodKey) })
            val store = AccountStore(app, sdkInt = 26, backend = backend)
            store.save(expected)
            assertEquals(2, backend.aesCalls)
            assertTrue(backend.deletedAliases.contains("hongguotv.cloud.account.v1"))
            assertTrue(backend.deletedAliases.contains("hongguotv.cloud.account.v1.rsa"))
            assertEquals(expected, store.read())
        }
    }

    @Test
    fun legacySaveRecoversMissingRsaAliasAndPermanentFailureDoesNotLoop() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("cloud_account_secure", Context.MODE_PRIVATE)
        prefs.edit()
            .clear()
            .putString("wrapped_key", "orphaned-wrapped")
            .putString("session", "unreadable")
            .commit()

        val freshLegacyKey = freshAesKey()
        val legacyBackend = FakeKeyBackend(
            legacyProvider = { _, wrapped, saveWrapped, attempt ->
                if (attempt == 1) {
                    check(wrapped == null) { "账号加密密钥已丢失，请重新登录" }
                }
                check(wrapped == null) { "Expected prefs cleared before retry" }
                saveWrapped(Base64.encodeToString(freshLegacyKey.encoded, Base64.NO_WRAP))
                freshLegacyKey
            },
        )
        val legacyStore = AccountStore(app, sdkInt = 22, backend = legacyBackend)
        val expected = AccountCredentials("sessionid=api22-ok")
        legacyStore.save(expected)
        assertEquals(2, legacyBackend.legacyCalls)
        assertTrue(prefs.contains("wrapped_key"))
        assertTrue(legacyBackend.deletedAliases.contains("hongguotv.cloud.account.v1.rsa"))

        // Read back with a backend that unwraps our stored wrapped_key.
        val readBackend = FakeKeyBackend(
            legacyProvider = { _, wrapped, _, _ ->
                SecretKeySpec(Base64.decode(requireNotNull(wrapped), Base64.NO_WRAP), "AES")
            },
        )
        assertEquals(expected, AccountStore(app, sdkInt = 22, backend = readBackend).read())

        // Persistent Keystore failure retries exactly once and propagates.
        val brokenBackend = FakeKeyBackend(
            aesProvider = { _, _ -> throw GeneralSecurityException("Hardware Keystore dead") },
        )
        val brokenStore = AccountStore(app, sdkInt = 26, backend = brokenBackend)
        assertThrows(GeneralSecurityException::class.java) { brokenStore.save(expected) }
        assertEquals(2, brokenBackend.aesCalls)
    }

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun getField(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun flushController(account: AccountController) {
        (getField(account, "worker") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
        ShadowLooper.idleMainLooper()
    }

    @Test
    @LooperMode(LooperMode.Mode.PAUSED)
    fun unreserveEnforcesBothGroupReadbackAnd15sSuppressionGuard() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val account = AccountController(controller.get()) {}
        try {
            flushController(account)
            var nowMs = 10_000L
            account.reservationGuard = ReservationSuppressionGuard(ttlMs = 15_000L) { nowMs }
            var failOnline = true
            var laggingReplicaReturns202 = false
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val body = when {
                    req.method == "POST" -> """{"code":0}"""
                    req.url.queryParameter("is_online") == "true" -> {
                        if (failOnline) throw java.io.IOException("online group timeout")
                        """{"code":0,"data":{"has_more":false,"subscribe_items":[]}}"""
                    }
                    else -> {
                        val items = if (laggingReplicaReturns202) {
                            """[{"subscribe_data":{"series_id":"202","title":"回弹测试剧"}}]"""
                        } else {
                            "[]"
                        }
                        """{"code":0,"data":{"has_more":false,"subscribe_items":$items}}"""
                    }
                }
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body(body.toResponseBody()).build()
            }.build()
            setField(account, "client", CloudAccountClient(http))
            setField(account, "credentials", AccountCredentials("test-only"))
            setField(
                account,
                "reservations",
                mapOf(
                    false to ReservationState(
                        listOf(
                            CloudReservation(Series("reservation:101", "待上线A"), false, 0, itemId = "101"),
                            CloudReservation(Series("202", "回弹测试剧"), false, 0, itemId = "202"),
                        ),
                        loaded = true,
                    ),
                    true to ReservationState(emptyList(), loaded = true),
                ),
            )

            // When online readback fails (only pending succeeds), unreserve must NOT claim confirmed success.
            var msg1 = ""
            account.unreserve("reservation:101") { msg1 = it }
            flushController(account)
            assertEquals("取消预约已提交，正在同步", msg1)
            assertTrue(account.reservationGuard.isSuppressed("101"))

            // When both online & pending readbacks succeed without target, report confirmed success.
            failOnline = false
            var msg2 = ""
            account.unreserve("202") { msg2 = it }
            flushController(account)
            assertEquals("已取消预约", msg2)
            assertTrue(account.reservationGuard.isSuppressed("202"))

            // Immediate refresh from a lagging replica returning 202 must NOT resurrect 202 within 15s.
            laggingReplicaReturns202 = true
            nowMs += 5_000L
            account.refreshReservations()
            flushController(account)
            assertTrue(account.reservationState(false).rows.none { it.series.id == "202" })
            assertTrue(account.reservationGuard.isSuppressed("202"))

            // After 15s TTL expires, suppression lifts cleanly.
            nowMs += 11_000L
            assertFalse(account.reservationGuard.isSuppressed("202"))
        } finally {
            account.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    @LooperMode(LooperMode.Mode.PAUSED)
    fun unreservePreservesPaginationOver20HandlesBusyAndReservePreservesHasMore() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val account = AccountController(controller.get()) {}
        try {
            flushController(account)
            val page0AfterDelete = (2..21).joinToString(",") { i ->
                """{"subscribe_data":{"series_id":"$i","title":"预约剧$i"}}"""
            }
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val body = when {
                    req.method == "POST" -> """{"code":0}"""
                    req.url.queryParameter("is_online") == "true" ->
                        """{"code":0,"data":{"has_more":false,"subscribe_items":[]}}"""
                    else ->
                        """{"code":0,"data":{"has_more":true,"subscribe_items":[$page0AfterDelete]}}"""
                }
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body(body.toResponseBody()).build()
            }.build()
            setField(account, "client", CloudAccountClient(http))
            setField(account, "credentials", AccountCredentials("test-only"))

            // 25 rows loaded across 2 pages; unreserve must preserve tail pages (>20) and hasMore.
            val initial25 = (1..25).map { i -> CloudReservation(Series("$i", "预约剧$i"), false, 0) }
            setField(
                account,
                "reservations",
                mapOf(
                    false to ReservationState(initial25, loaded = true, hasMore = true),
                    true to ReservationState(emptyList(), loaded = true, hasMore = false),
                ),
            )

            // Guard busy == true: must invoke callback instead of silently dropping it.
            setField(account, "busy", true)
            var busyMsg = ""
            account.unreserve("1") { busyMsg = it }
            assertEquals("正在处理，请稍候", busyMsg)
            setField(account, "busy", false)

            var msg = ""
            account.unreserve("1") { msg = it }
            flushController(account)
            assertEquals("已取消预约", msg)
            val pendingAfter = account.reservationState(false)
            assertEquals(24, pendingAfter.rows.size)
            assertTrue(pendingAfter.rows.none { it.series.id == "1" })
            assertTrue(pendingAfter.rows.any { it.series.id == "25" })
            assertTrue(pendingAfter.hasMore)

            // reserve() preserves hasMore from reservationsPage instead of hardcoding false.
            setField(account, "reservations", emptyMap<Boolean, ReservationState>())
            var reserveMsg = ""
            account.reserve(RelatedWork(Series("2", "预约剧2"), "第二季", true)) { reserveMsg = it }
            flushController(account)
            assertEquals("已预约", reserveMsg)
            assertTrue(account.hasMoreReservations(false))
        } finally {
            account.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    @LooperMode(LooperMode.Mode.PAUSED)
    fun phoneHttpDisablesSslDowngradeAndLogoutGuardsOnStoreClear() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val account = AccountController(activity) {}
        try {
            flushController(account)
            val phoneHttp = getField(account, "phoneHttp") as OkHttpClient
            assertFalse("phoneHttp must disallow HTTPS->HTTP SSL redirects", phoneHttp.followSslRedirects)

            setField(account, "credentials", AccountCredentials("keep-if-clear-fails"))
            account.reservationGuard.markUnreserved("555")

            // Failing store.clear() must NOT clear in-memory session.
            val failingStore = object : AccountStore(activity, sdkInt = 26, backend = FakeKeyBackend()) {
                override fun clear() {
                    throw IllegalStateException("storage write failed")
                }
            }
            setField(account, "store", failingStore)
            AccountController::class.java.getDeclaredMethod("logout").apply { isAccessible = true }.invoke(account)
            assertTrue("Session must remain intact when store.clear() fails", account.signedIn)
            assertTrue(account.historyStatus.contains("清除登录态失败"))

            // Succeeding store.clear() wipes session & suppression guard cleanly.
            val okStore = AccountStore(activity, sdkInt = 26, backend = FakeKeyBackend())
            setField(account, "store", okStore)
            AccountController::class.java.getDeclaredMethod("logout").apply { isAccessible = true }.invoke(account)
            assertFalse(account.signedIn)
            assertTrue(account.reservationGuard.activeKeys().isEmpty())
        } finally {
            account.destroy()
            controller.pause().stop().destroy()
        }
    }
}
