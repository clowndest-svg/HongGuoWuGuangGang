package com.hongguotv.core

import java.io.File
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SelfHostedOtaTest {
    @get:Rule val temp = TemporaryFolder()
    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val bytes = "signed fixture".toByteArray()
    private val name = "hongguotv-kotlin-1.0-android6.apk"
    private val payload = JSONObject().put("schema", 1).put("packageName", "com.hongguotv.xiaomi")
        .put("versionCode", 58).put("versionName", "1.0").put("tag", "kotlin-v1.0").put("minSdk", 23)
        .put("apk", JSONObject().put("name", name).put("size", bytes.size)
            .put("sha256", MessageDigest.getInstance("SHA-256").digest(bytes).hex())).toString()
    private fun envelope(body: String = payload, expires: Long = 200L): JSONObject {
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(keys.private)
        signer.update("$body|$expires".toByteArray(Charsets.UTF_8))
        return JSONObject().put("envelopeSchema", 1).put("expiresAt", expires)
            .put("payload", body).put("signature", signer.sign().base64())
    }

    @Test fun signedPayloadRequiresCurrentVersionPackageExpiryAndSignature() {
        fun parse(raw: JSONObject, min: Long = 1) = SignedUpdateEnvelope.parseAndVerify(
            raw.toString(), keys.public, nowMs = 100, minVersionCode = min)
        assertEquals(58L, parse(envelope(), 58).versionCode)
        val invalid = listOf(
            envelope().put("payload", "$payload "),
            envelope().put("signature", "AAAA"),
            envelope().apply { remove("signature") },
            envelope(expires = 100), envelope().put("expiresAt", 201),
            envelope(payload.replace("com.hongguotv.xiaomi", "com.hongguotv.nativeapp")),
            envelope().put("envelopeSchema", 2),
        )
        invalid.forEach { assertThrows(Exception::class.java) { parse(it) } }
        assertThrows(Exception::class.java) { parse(envelope(), 59) }
    }

    @Test fun equalMetadataKeepsItsOwnDownloadSourceAndVerifiesBytes() {
        MockWebServer().use { server ->
            server.start()
            var fallbackDownloads = 0
            var fallbackLatestCalls = 0
            var accepted = 0L
            var selfHostedEnabled = true
            val fallback = object : AppUpdateSource {
                override fun latest(): AppUpdate {
                    fallbackLatestCalls++
                    return AppUpdate.parse(payload)
                }
                override fun download(update: AppUpdate, file: File, progress: (Int) -> Unit) { fallbackDownloads++ }
                override fun cancel() {}
                override fun close() {}
            }
            SelfHostedUpdateSource(
                { keys.public },
                fallback,
                onAcceptedVersion = { accepted = it },
                host = server.hostName,
                port = server.port,
                clock = { 100 },
                useSelfHosted = { selfHostedEnabled },
            ).use { ota ->
                server.enqueue(MockResponse().setBody(envelope().toString()))
                val primary = ota.latest()
                assertEquals(58L, accepted)
                // Fail-Closed: primary HTTP error or malformed envelope must NEVER silently downgrade to unsigned fallback.
                server.enqueue(MockResponse().setResponseCode(503))
                assertThrows(IOException::class.java) { ota.latest() }
                server.enqueue(MockResponse().setBody("{}"))
                assertThrows(UpdateVerificationException::class.java) { ota.latest() }
                assertEquals(0, fallbackLatestCalls)
                assertEquals(0, fallbackDownloads)
                // Explicit manual route switch (useSelfHosted == false) routes to fallback and keeps separate binding.
                selfHostedEnabled = false
                val other = ota.latest()
                assertEquals(primary, other)
                assertNotSame(primary, other)
                ota.download(other, File(temp.root, "fallback")) {}
                assertEquals(1, fallbackLatestCalls)
                assertEquals(1, fallbackDownloads)
                selfHostedEnabled = true
                val file = File(temp.root, "test.apk")
                server.enqueue(MockResponse().setBody("x".repeat(bytes.size)))
                assertThrows(IOException::class.java) { ota.download(primary, file) {} }
                assertFalse(file.exists())
                server.enqueue(MockResponse().setBody(bytes.decodeToString()))
                val progress = mutableListOf<Int>()
                ota.download(primary, file, progress::add)
                assertEquals(0, progress.first())
                assertEquals(100, progress.last())
                assertArrayEquals(bytes, file.readBytes())
                assertThrows(IOException::class.java) { ota.download(primary.copy(), file) {} }
                assertEquals(List(3) { "/hongguotv/manifest.json" } + List(2) { "/hongguotv/$name" },
                    List(5) { server.takeRequest().path })
            }
        }
    }

    @Test fun redirectsAndRewrittenNetworkDestinationsAreRejected() {
        MockWebServer().use { server ->
            server.start()
            fun source(client: OkHttpClient) = SelfHostedUpdateSource({ keys.public }, host = server.hostName,
                port = server.port, clock = { 100 }, client = client)
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/elsewhere")))
            source(OkHttpClient()).use { assertThrows(IOException::class.java) { it.latest() } }
            for (url in listOf(server.url("/outside"), server.url("/hongguotv/manifest.json").newBuilder()
                .host(if (server.hostName == "localhost") "127.0.0.1" else "localhost").build())) {
                val client = OkHttpClient.Builder().addInterceptor { chain ->
                    chain.proceed(chain.request().newBuilder().url(url).build())
                }.build()
                source(client).use { assertThrows(IOException::class.java) { it.latest() } }
            }
            assertEquals(1, server.requestCount)
        }
    }
}
