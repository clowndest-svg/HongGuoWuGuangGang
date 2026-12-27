// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PhoneCoverLoaderTest {
    @Test
    fun blocksRedirectsAndPrivateOrLoopbackTargets() {
        val requests = AtomicInteger(0)
        val redirectHttp =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    requests.incrementAndGet()
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "http://127.0.0.1/internal")
                        .body("".toResponseBody())
                        .build()
                }
                .build()
        val loader = PhoneCoverLoader(redirectHttp)
        try {
            // Redirect response must NOT be followed.
            assertThrows(IllegalStateException::class.java) {
                loader.load("https://cdn.example.com/poster.jpg")
            }
            assertEquals(1, requests.get())

            // Direct loopback / private / link-local / IPv6 literals are rejected before network.
            val blockedUrls = listOf(
                "http://127.0.0.1/a.jpg",
                "http://localhost/a.jpg",
                "http://192.168.1.5/a.jpg",
                "http://10.0.0.2/a.jpg",
                "http://169.254.169.254/latest/meta-data",
                "http://[::1]/a.jpg",
            )
            for (url in blockedUrls) {
                assertThrows("Expected SSRF block for $url", IllegalArgumentException::class.java) {
                    loader.load(url)
                }
            }
            assertEquals("Blocked host literals must not hit transport", 1, requests.get())
        } finally {
            loader.close()
        }
    }

    @Test
    fun customDnsBlocksPrivateLoopbackCgnatAndIpv4MappedIpv6Addresses() {
        val blocked = listOf(
            "127.0.0.1",
            "10.0.0.1",
            "172.16.5.4",
            "192.168.0.1",
            "169.254.169.254",
            "100.64.0.1",
            "0.0.0.0",
            "::1",
            "fc00::1",
            "fe80::1",
        )
        for (ip in blocked) {
            val addr = InetAddress.getByName(ip)
            assertFalse("Expected $ip to be rejected", PublicCoverDns.isPublicAddress(addr))
            val fixedDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(addr)
            }
            val dns = PublicCoverDns(fixedDns)
            assertThrows(UnknownHostException::class.java) { dns.lookup("rebind.example.com") }
        }
        val publicAddr = InetAddress.getByName("93.184.216.34")
        assertTrue(PublicCoverDns.isPublicAddress(publicAddr))
        val publicDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(publicAddr)
        }
        assertEquals(listOf(publicAddr), PublicCoverDns(publicDns).lookup("cdn.example.com"))
    }

    @Test
    fun enforces4MbCapOnBothDeclaredAndChunkedStreamingBodies() {
        val overLimitBytes = PhoneCoverLoader.MAX_BODY_BYTES + 64 * 1024
        val http =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val path = chain.request().url.encodedPath
                    val body =
                        if (path == "/declared") {
                            object : ResponseBody() {
                                override fun contentType() = "image/jpeg".toMediaType()
                                override fun contentLength() = overLimitBytes.toLong()
                                override fun source(): BufferedSource = Buffer()
                            }
                        } else {
                            // Unknown content-length (chunked transfer) streaming > 4 MB.
                            object : ResponseBody() {
                                override fun contentType() = "image/jpeg".toMediaType()
                                override fun contentLength() = -1L
                                override fun source(): BufferedSource =
                                    object : Source {
                                        private var remaining = overLimitBytes
                                        override fun read(sink: Buffer, byteCount: Long): Long {
                                            if (remaining <= 0) return -1L
                                            val chunk = minOf(byteCount, remaining.toLong(), 8192L).toInt()
                                            sink.write(ByteArray(chunk))
                                            remaining -= chunk
                                            return chunk.toLong()
                                        }

                                        override fun timeout(): Timeout = Timeout.NONE
                                        override fun close() = Unit
                                    }.buffer()
                            }
                        }
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(body)
                        .build()
                }
                .build()
        val loader = PhoneCoverLoader(http)
        try {
            assertThrows(IllegalArgumentException::class.java) {
                loader.load("https://cdn.example.com/declared")
            }
            assertThrows(IllegalArgumentException::class.java) {
                loader.load("https://cdn.example.com/chunked")
            }
        } finally {
            loader.close()
        }
    }

    @Test
    fun closeUsesIsolatedDispatcherAndDoesNotCancelSharedAppHttpClient() {
        val server = MockWebServer()
        val executor = Executors.newSingleThreadExecutor()
        val sharedHttp = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
        val loader = PhoneCoverLoader(sharedHttp)
        try {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.start()
            val sharedCall = sharedHttp.newCall(Request.Builder().url(server.url("/tv-catalog")).build())
            val pending = executor.submit { runCatching { sharedCall.execute().close() } }
            assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))

            loader.close()
            assertFalse("PhoneCoverLoader.close() must not cancel shared app HTTP calls", sharedCall.isCanceled())
            assertFalse(sharedHttp.dispatcher.executorService.isShutdown)

            sharedCall.cancel()
            pending.get(3, TimeUnit.SECONDS)
        } finally {
            loader.close()
            sharedHttp.dispatcher.cancelAll()
            sharedHttp.dispatcher.executorService.shutdown()
            executor.shutdownNow()
            server.shutdown()
        }
    }
}
