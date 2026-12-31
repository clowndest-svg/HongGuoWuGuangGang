// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.File
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SelfHostedOtaSecurityTest {
    @get:Rule val temp = TemporaryFolder()

    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val apkBytes = "signed-ota-apk-fixture-bytes".toByteArray()
    private val tvApkName = "hongguotv-kotlin-0.16.54-android6.apk"
    private val mobileApkName = "hongguotv-mobile-1.0.14-android6.apk"

    private fun payload(
        packageName: String = "com.hongguotv.xiaomi",
        versionCode: Long = 76L,
        versionName: String = "0.16.54",
        tag: String = "kotlin-v0.16.54",
        fileName: String = tvApkName,
    ): String = JSONObject()
        .put("schema", 1)
        .put("packageName", packageName)
        .put("versionCode", versionCode)
        .put("versionName", versionName)
        .put("tag", tag)
        .put("minSdk", 23)
        .put(
            "apk",
            JSONObject()
                .put("name", fileName)
                .put("size", apkBytes.size)
                .put("sha256", MessageDigest.getInstance("SHA-256").digest(apkBytes).hex()),
        )
        .toString()

    private fun signedEnvelope(body: String = payload(), expires: Long = 200L): JSONObject {
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(keys.private)
        signer.update("$body|$expires".toByteArray(Charsets.UTF_8))
        return JSONObject()
            .put("envelopeSchema", 1)
            .put("expiresAt", expires)
            .put("payload", body)
            .put("signature", signer.sign().base64())
    }

    private fun unsignedFallbackSpy(calls: AtomicInteger) = object : AppUpdateSource {
        override fun latest(): AppUpdate {
            calls.incrementAndGet()
            return AppUpdate.parse(payload())
        }

        override fun download(update: AppUpdate, file: File, progress: (Int) -> Unit) {
            calls.incrementAndGet()
        }

        override fun cancel() {}
        override fun close() {}
    }

    @Test
    fun defaultOriginsPreferHttpsDomainThenSignedIpAndValidateOriginTuples() {
        SelfHostedUpdateSource({ keys.public }).use { tv ->
            assertEquals(
                listOf(
                    "https://www.scientificexploration.art/hongguotv/",
                    "http://124.220.54.64/hongguotv/",
                ),
                tv.originUrls,
            )
            assertTrue(tv.isAllowedUrl("https://www.scientificexploration.art/hongguotv/manifest.json".toHttpUrl()))
            assertTrue(tv.isAllowedUrl("http://124.220.54.64/hongguotv/manifest.json".toHttpUrl()))
            assertTrue(tv.isAllowedUrl("https://www.scientificexploration.art/hongguotv/$tvApkName".toHttpUrl()))
            assertTrue(tv.isAllowedUrl("http://124.220.54.64/hongguotv/$tvApkName".toHttpUrl()))

            // Reject apex host, scheme downgrade, port mismatch, query params, foreign hosts, and non-matching APK names.
            assertFalse(tv.isAllowedUrl("https://scientificexploration.art/hongguotv/manifest.json".toHttpUrl()))
            assertFalse(tv.isAllowedUrl("http://www.scientificexploration.art/hongguotv/manifest.json".toHttpUrl()))
            assertFalse(tv.isAllowedUrl("https://www.scientificexploration.art:8443/hongguotv/manifest.json".toHttpUrl()))
            assertFalse(tv.isAllowedUrl("https://124.220.54.64/hongguotv/manifest.json".toHttpUrl()))
            assertFalse(tv.isAllowedUrl("http://124.220.54.64:8080/hongguotv/manifest.json".toHttpUrl()))
            assertFalse(tv.isAllowedUrl("https://www.scientificexploration.art/hongguotv/manifest.json?foo=bar".toHttpUrl()))
            assertFalse(tv.isAllowedUrl("https://www.scientificexploration.art/hongguotv/evil.apk".toHttpUrl()))
            assertFalse(tv.isAllowedUrl("https://attacker.example/hongguotv/manifest.json".toHttpUrl()))
        }

        SelfHostedUpdateSource(
            { keys.public },
            basePath = "/hongguotv/mobile",
            expectedPackageName = "com.hongguotv.mobile",
        ).use { mobile ->
            assertEquals(
                listOf(
                    "https://www.scientificexploration.art/hongguotv/mobile/",
                    "http://124.220.54.64/hongguotv/mobile/",
                ),
                mobile.originUrls,
            )
            assertTrue(mobile.isAllowedUrl("https://www.scientificexploration.art/hongguotv/mobile/$mobileApkName".toHttpUrl()))
            assertFalse(mobile.isAllowedUrl("https://scientificexploration.art/hongguotv/mobile/$mobileApkName".toHttpUrl()))
            assertFalse(mobile.isAllowedUrl("https://www.scientificexploration.art/hongguotv/mobile/$tvApkName".toHttpUrl()))
        }
    }

    @Test
    fun httpsPrimaryServesSignedManifestAndApkWithoutTouchingFallback() {
        val fallbackCalls = AtomicInteger()
        val seenUrls = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url.toString()
            seenUrls += url
            val body = when (url) {
                "https://www.scientificexploration.art/hongguotv/manifest.json" -> signedEnvelope().toString().toByteArray()
                "https://www.scientificexploration.art/hongguotv/$tvApkName" -> apkBytes
                else -> throw IOException("Unexpected request: $url")
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()

        SelfHostedUpdateSource(
            { keys.public },
            fallback = unsignedFallbackSpy(fallbackCalls),
            clock = { 100L },
            client = client,
        ).use { ota ->
            val update = ota.latest()
            assertEquals(76L, update.versionCode)
            val file = File(temp.root, "tv-https.apk")
            val progress = mutableListOf<Int>()
            ota.download(update, file, progress::add)
            assertArrayEquals(apkBytes, file.readBytes())
            assertEquals(0, progress.first())
            assertEquals(100, progress.last())
        }
        assertEquals(0, fallbackCalls.get())
        assertEquals(
            listOf(
                "https://www.scientificexploration.art/hongguotv/manifest.json",
                "https://www.scientificexploration.art/hongguotv/$tvApkName",
            ),
            seenUrls,
        )
    }

    @Test
    fun transportOrHttpFailureOnHttpsPrimaryFallsBackToSignedHttpSecondary() {
        val fallbackCalls = AtomicInteger()
        val seenUrls = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url.toString()
            seenUrls += url
            when (url) {
                "https://www.scientificexploration.art/hongguotv/manifest.json" ->
                    throw IOException("simulated TLS timeout")
                "http://124.220.54.64/hongguotv/manifest.json" ->
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(signedEnvelope().toString().toResponseBody()).build()
                "http://124.220.54.64/hongguotv/$tvApkName" ->
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(apkBytes.toResponseBody()).build()
                else -> throw IOException("Unexpected URL: $url")
            }
        }.build()

        SelfHostedUpdateSource(
            { keys.public },
            fallback = unsignedFallbackSpy(fallbackCalls),
            clock = { 100L },
            client = client,
        ).use { ota ->
            val update = ota.latest()
            assertEquals(76L, update.versionCode)
            val file = File(temp.root, "tv-fallback.apk")
            val progress = mutableListOf<Int>()
            ota.download(update, file, progress::add)
            assertArrayEquals(apkBytes, file.readBytes())
            assertEquals(0, progress.first())
            assertEquals(100, progress.last())
        }
        assertEquals(0, fallbackCalls.get())
        assertEquals(
            listOf(
                "https://www.scientificexploration.art/hongguotv/manifest.json",
                "http://124.220.54.64/hongguotv/manifest.json",
                "http://124.220.54.64/hongguotv/$tvApkName",
            ),
            seenUrls,
        )
    }

    @Test
    fun failClosedImmediatelyOnVerificationRollbackExpiryOrPackageFailureNeverFallsBack() {
        val invalidManifests = listOf(
            "bad-signature" to signedEnvelope().put("signature", "AAAA").toString(),
            "tampered-payload" to signedEnvelope().put("payload", "${payload()} ").toString(),
            "expired" to signedEnvelope(expires = 100L).toString(),
            "wrong-package" to signedEnvelope(payload(packageName = "com.hongguotv.nativeapp")).toString(),
            "rollback" to signedEnvelope(payload(versionCode = 75L)).toString(),
            "malformed-json" to "<html>captive-portal</html>",
        )

        for ((label, rawManifest) in invalidManifests) {
            val fallbackCalls = AtomicInteger()
            val seenUrls = mutableListOf<String>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val url = chain.request().url.toString()
                seenUrls += url
                val body = if (url.startsWith("https://www.scientificexploration.art/")) {
                    rawManifest
                } else {
                    signedEnvelope().toString()
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody()).build()
            }.build()

            SelfHostedUpdateSource(
                { keys.public },
                fallback = unsignedFallbackSpy(fallbackCalls),
                highWaterMark = { 76L },
                clock = { 100L },
                client = client,
            ).use { ota ->
                assertThrows("case=$label must fail closed", UpdateVerificationException::class.java) {
                    ota.latest()
                }
            }
            assertEquals("case=$label must never touch unsigned fallback", 0, fallbackCalls.get())
            assertEquals(
                "case=$label must stop after verification error without trying secondary origin",
                listOf("https://www.scientificexploration.art/hongguotv/manifest.json"),
                seenUrls,
            )
        }
    }

    @Test
    fun failClosedWhenAllSignedOriginsReturnHttpErrorNeverDowngradesToUnsignedFallback() {
        val fallbackCalls = AtomicInteger()
        val seenUrls = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            seenUrls += chain.request().url.toString()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(503)
                .message("Service Unavailable").body("down".toResponseBody()).build()
        }.build()

        SelfHostedUpdateSource(
            { keys.public },
            fallback = unsignedFallbackSpy(fallbackCalls),
            clock = { 100L },
            client = client,
            useSelfHosted = { true },
        ).use { ota ->
            assertThrows(IOException::class.java) { ota.latest() }
        }
        assertEquals(0, fallbackCalls.get())
        assertEquals(
            listOf(
                "https://www.scientificexploration.art/hongguotv/manifest.json",
                "http://124.220.54.64/hongguotv/manifest.json",
            ),
            seenUrls,
        )
    }

    @Test
    fun enforcesNoCookiesJarAndNonBlockingAsyncCancel() {
        MockWebServer().use { server ->
            server.start()
            val leakyCookieJar = object : CookieJar {
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {}
                override fun loadForRequest(url: HttpUrl): List<Cookie> =
                    listOf(Cookie.Builder().name("sessionid").value("secret-token").domain(url.host).build())
            }
            val clientWithCookies = OkHttpClient.Builder().cookieJar(leakyCookieJar).build()
            server.enqueue(MockResponse().setBody(signedEnvelope().toString()))
            SelfHostedUpdateSource(
                { keys.public },
                host = "127.0.0.1",
                port = server.port,
                clock = { 100L },
                client = clientWithCookies,
            ).use { ota ->
                ota.latest()
                val req = server.takeRequest()
                assertNull("SelfHostedUpdateSource must force CookieJar.NO_COOKIES", req.getHeader("Cookie"))
            }

            // Non-blocking cancel offloaded onto daemon executor interrupts an in-flight call.
            val started = CountDownLatch(1)
            val trackingClient = OkHttpClient.Builder().addInterceptor { chain ->
                started.countDown()
                chain.proceed(chain.request())
            }.build()
            server.enqueue(MockResponse().setHeadersDelay(2, TimeUnit.SECONDS).setBody(signedEnvelope().toString()))
            SelfHostedUpdateSource(
                { keys.public },
                host = "127.0.0.1",
                port = server.port,
                clock = { 100L },
                client = trackingClient,
            ).use { ota ->
                val errorRef = AtomicReference<Throwable?>()
                val worker = Thread {
                    try {
                        ota.latest()
                    } catch (t: Throwable) {
                        errorRef.set(t)
                    }
                }.apply { isDaemon = true; start() }
                assertTrue("request did not start in time", started.await(3, TimeUnit.SECONDS))
                ota.cancel()
                worker.join(3_000L)
                assertFalse("worker should abort promptly after cancel()", worker.isAlive)
                assertTrue("expected IOException on cancel, got ${errorRef.get()}", errorRef.get() is IOException)
            }
        }
    }

    @Test
    fun mobileExpectedPackageUsesMobileApkRegexByDefault() {
        MockWebServer().use { server ->
            server.start()
            val mobilePayload = payload(
                packageName = "com.hongguotv.mobile",
                versionCode = 14L,
                versionName = "1.0.14",
                tag = "mobile-v1.0.14",
                fileName = mobileApkName,
            )
            server.enqueue(MockResponse().setBody(signedEnvelope(mobilePayload).toString()))
            server.enqueue(MockResponse().setBody(apkBytes.decodeToString()))
            SelfHostedUpdateSource(
                { keys.public },
                host = "127.0.0.1",
                port = server.port,
                basePath = "/hongguotv/mobile",
                clock = { 100L },
                expectedPackageName = "com.hongguotv.mobile",
            ).use { ota ->
                val update = ota.latest()
                val file = File(temp.root, "mobile.apk")
                ota.download(update, file) {}
                assertArrayEquals(apkBytes, file.readBytes())
            }
        }
    }
}
