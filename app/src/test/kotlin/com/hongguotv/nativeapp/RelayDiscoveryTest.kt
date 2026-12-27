// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
@LooperMode(LooperMode.Mode.PAUSED)
class RelayDiscoveryTest {
    @Suppress("DEPRECATION")
    private fun service(name: String, host: String, port: Int): NsdServiceInfo =
        NsdServiceInfo().apply {
            serviceName = name
            this.host = InetAddress.getByName(host)
            this.port = port
        }

    @Test
    fun sequentialServicesDoNotDeadlockAndRecoverFromResolveFailureOrException() {
        var discoveryListener: NsdManager.DiscoveryListener? = null
        var stopped = 0
        val resolvedOrder = mutableListOf<String>()
        val driver =
            object : RelayDiscovery.NsdDriver {
                override fun discoverServices(
                    serviceType: String,
                    protocolType: Int,
                    listener: NsdManager.DiscoveryListener,
                ) {
                    discoveryListener = listener
                }

                override fun stopServiceDiscovery(listener: NsdManager.DiscoveryListener) {
                    stopped++
                }

                override fun resolveService(
                    serviceInfo: NsdServiceInfo,
                    listener: NsdManager.ResolveListener,
                ) {
                    resolvedOrder += serviceInfo.serviceName
                    when (serviceInfo.serviceName) {
                        "fail-callback" -> listener.onResolveFailed(serviceInfo, NsdManager.FAILURE_INTERNAL_ERROR)
                        "throw-error" -> throw IllegalArgumentException("binder busy")
                        else -> listener.onServiceResolved(serviceInfo)
                    }
                }
            }

        var results: List<String>? = null
        val cancel = RelayDiscovery.discoverWith(driver, timeoutMs = 5_000) { results = it }
        assertNotNull(cancel)
        val listener = requireNotNull(discoveryListener)

        // First service resolves and drains queue (previously left resolving=true permanently!).
        listener.onServiceFound(service("relay-1", "192.168.1.10", 46521))
        // Second service arrives AFTER first service drained queue: must still resolve!
        listener.onServiceFound(service("fail-callback", "192.168.1.11", 46521))
        listener.onServiceFound(service("throw-error", "192.168.1.12", 46521))
        listener.onServiceFound(service("relay-2", "10.0.0.25", 46522))
        // Non-LAN / IPv6 / privileged port entries must be filtered out.
        listener.onServiceFound(service("public-ip", "8.8.8.8", 46521))
        listener.onServiceFound(service("loopback", "127.0.0.1", 46521))
        listener.onServiceFound(service("ipv6", "fe80::1", 46521))
        listener.onServiceFound(service("low-port", "192.168.1.20", 80))

        ShadowLooper.idleMainLooper(5_000, TimeUnit.MILLISECONDS)
        assertEquals(listOf("10.0.0.25:46522", "192.168.1.10:46521"), results)
        assertEquals(1, stopped)
        assertTrue(resolvedOrder.containsAll(listOf("relay-1", "fail-callback", "throw-error", "relay-2")))
    }

    @Test
    fun formatTargetAllowsOnlyPrivateIpv4AndUnprivilegedPorts() {
        assertEquals("192.168.1.8:46521", RelayDiscovery.formatTarget(InetAddress.getByName("192.168.1.8"), 46521))
        assertEquals("10.1.2.3:1024", RelayDiscovery.formatTarget(InetAddress.getByName("10.1.2.3"), 1024))
        assertEquals("172.16.0.5:65535", RelayDiscovery.formatTarget(InetAddress.getByName("172.16.0.5"), 65535))

        assertNull(RelayDiscovery.formatTarget(InetAddress.getByName("127.0.0.1"), 46521))
        assertNull(RelayDiscovery.formatTarget(InetAddress.getByName("169.254.1.1"), 46521))
        assertNull(RelayDiscovery.formatTarget(InetAddress.getByName("8.8.8.8"), 46521))
        assertNull(RelayDiscovery.formatTarget(InetAddress.getByName("::1"), 46521))
        assertNull(RelayDiscovery.formatTarget(InetAddress.getByName("fd00::1"), 46521))
        assertNull(RelayDiscovery.formatTarget(InetAddress.getByName("192.168.1.8"), 1023))
        assertNull(RelayDiscovery.formatTarget(InetAddress.getByName("192.168.1.8"), 65536))
        assertNull(RelayDiscovery.formatTarget(null, 46521))
    }

    @Test
    fun closingCancelHandleStopsDiscoveryAndSuppressesCallback() {
        var stopped = 0
        val driver =
            object : RelayDiscovery.NsdDriver {
                override fun discoverServices(
                    serviceType: String,
                    protocolType: Int,
                    listener: NsdManager.DiscoveryListener,
                ) = Unit

                override fun stopServiceDiscovery(listener: NsdManager.DiscoveryListener) {
                    stopped++
                }

                override fun resolveService(
                    serviceInfo: NsdServiceInfo,
                    listener: NsdManager.ResolveListener,
                ) = Unit
            }

        var invoked = false
        val cancel = requireNotNull(RelayDiscovery.discoverWith(driver, timeoutMs = 5_000) { invoked = true })
        cancel.close()
        cancel.close() // Idempotent
        ShadowLooper.idleMainLooper(6_000, TimeUnit.MILLISECONDS)
        assertEquals(1, stopped)
        assertEquals(false, invoked)
    }
}
