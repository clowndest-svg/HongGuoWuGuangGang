// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import java.io.Closeable
import java.net.Inet4Address
import java.net.InetAddress
import java.util.Queue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/** 通过 NSD/mDNS 发现局域网内的果映伴机（伴机侧以 jmdns 注册 _guoying-relay._tcp）。 */
internal object RelayDiscovery {
    const val SERVICE_TYPE = "_guoying-relay._tcp."

    internal interface NsdDriver {
        fun discoverServices(serviceType: String, protocolType: Int, listener: NsdManager.DiscoveryListener)
        fun stopServiceDiscovery(listener: NsdManager.DiscoveryListener)
        fun resolveService(serviceInfo: NsdServiceInfo, listener: NsdManager.ResolveListener)
    }

    private class AndroidNsdDriver(private val nsd: NsdManager) : NsdDriver {
        override fun discoverServices(
            serviceType: String,
            protocolType: Int,
            listener: NsdManager.DiscoveryListener,
        ) = nsd.discoverServices(serviceType, protocolType, listener)

        override fun stopServiceDiscovery(listener: NsdManager.DiscoveryListener) =
            nsd.stopServiceDiscovery(listener)

        @Suppress("DEPRECATION")
        override fun resolveService(
            serviceInfo: NsdServiceInfo,
            listener: NsdManager.ResolveListener,
        ) = nsd.resolveService(serviceInfo, listener)
    }

    /** 仅接受 RFC1918 私有 IPv4 与 1024..65535 端口，屏蔽回环/公网/未括号 IPv6。 */
    internal fun formatTarget(host: InetAddress?, port: Int): String? {
        if (host !is Inet4Address) return null
        if (port !in 1024..65535) return null
        if (host.isLoopbackAddress || host.isAnyLocalAddress || host.isLinkLocalAddress || host.isMulticastAddress) {
            return null
        }
        if (!host.isSiteLocalAddress) return null
        val address = host.hostAddress?.takeIf { it.isNotBlank() } ?: return null
        return "$address:$port"
    }

    /**
     * 扫描 [timeoutMs] 后回调结果（"ip:port" 列表，可能为空）；返回可随时取消扫描的 [Closeable]，
     * 返回 null 表示设备不支持 NSD 或启动失败。
     * 必须在主线程调用；API 28 的 resolveService 不可并发，内部按队列串行解析。
     */
    fun discover(
        context: Context,
        timeoutMs: Long = 5_000,
        onResult: (List<String>) -> Unit,
    ): Closeable? {
        val nsd = (context.getSystemService(Context.NSD_SERVICE) as? NsdManager) ?: return null
        return discoverWith(AndroidNsdDriver(nsd), timeoutMs, onResult)
    }

    internal fun discoverWith(
        driver: NsdDriver,
        timeoutMs: Long = 5_000,
        onResult: (List<String>) -> Unit,
    ): Closeable? {
        val main = Handler(Looper.getMainLooper())
        val found: MutableSet<String> =
            java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())
        val finished = AtomicBoolean(false)
        val resolving = AtomicBoolean(false)
        val queue: Queue<NsdServiceInfo> = ConcurrentLinkedQueue()

        fun resolveNext() {
            while (!finished.get()) {
                if (!resolving.compareAndSet(false, true)) return
                val info = queue.poll()
                if (info == null) {
                    resolving.set(false)
                    if (queue.isEmpty()) return
                    continue
                }
                val submitted =
                    runCatching {
                        driver.resolveService(
                            info,
                            object : NsdManager.ResolveListener {
                                override fun onResolveFailed(failedInfo: NsdServiceInfo, errorCode: Int) {
                                    resolving.set(false)
                                    resolveNext()
                                }

                                @Suppress("DEPRECATION")
                                override fun onServiceResolved(resolvedInfo: NsdServiceInfo) {
                                    val target =
                                        if (android.os.Build.VERSION.SDK_INT >= 34) {
                                            resolvedInfo.hostAddresses.firstNotNullOfOrNull {
                                                formatTarget(it, resolvedInfo.port)
                                            }
                                        } else {
                                            formatTarget(resolvedInfo.host, resolvedInfo.port)
                                        }
                                    target?.let { found += it }
                                    resolving.set(false)
                                    resolveNext()
                                }
                            },
                        )
                        true
                    }.getOrDefault(false)
                if (!submitted) {
                    resolving.set(false)
                    continue
                }
                return
            }
        }

        val discovery =
            object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {}

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    if (finished.get()) return
                    queue.add(serviceInfo)
                    resolveNext()
                }

                override fun onServiceLost(serviceInfo: NsdServiceInfo) {}

                override fun onDiscoveryStopped(serviceType: String) {}

                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    if (finished.compareAndSet(false, true)) {
                        runCatching { driver.stopServiceDiscovery(this) }
                        main.post { onResult(emptyList()) }
                    }
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }

        val started =
            runCatching {
                driver.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery)
                true
            }.getOrDefault(false)
        if (!started) return null

        val timeoutTask = Runnable {
            if (finished.compareAndSet(false, true)) {
                queue.clear()
                runCatching { driver.stopServiceDiscovery(discovery) }
                onResult(found.toList().sorted())
            }
        }
        main.postDelayed(timeoutTask, timeoutMs)

        return Closeable {
            main.removeCallbacks(timeoutTask)
            if (finished.compareAndSet(false, true)) {
                queue.clear()
                runCatching { driver.stopServiceDiscovery(discovery) }
            }
        }
    }
}
