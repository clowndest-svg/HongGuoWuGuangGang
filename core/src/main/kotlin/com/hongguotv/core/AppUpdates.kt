// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.OkHttpClient
import okhttp3.Request
import okio.ByteString.Companion.decodeBase64
import org.json.JSONObject
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.PublicKey
import java.security.Signature
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class AppUpdate(val versionCode: Long, val versionName: String, val minSdk: Int,
                     val tag: String, val fileName: String, val size: Long, val sha256: String, val notes: String) {
    fun newerThan(installed: Long, sdk: Int) = versionCode > installed && minSdk <= sdk
    val downloadUrl get() = "$RELEASES/download/$tag/$fileName"
    companion object {
        const val REPOSITORY = "N3urda/hongguoTV"
        const val RELEASES = "https://github.com/$REPOSITORY/releases"
        const val MAX_APK_BYTES = 80L * 1024 * 1024
        fun parse(json: String, sdk: Int = 21): AppUpdate {
            val o = JSONObject(json)
            require(
                o.getInt("schema") == 1 &&
                    o.getString("packageName") in setOf("com.hongguotv.nativeapp", "com.hongguotv.xiaomi", "com.hongguotv.mobile")
            ) { "更新信息不匹配" }
            val platform = if (sdk >= 23) o.optJSONObject("platformApk") else null
            val apk = platform ?: o.getJSONObject("apk")
            val update = AppUpdate(o.getLong("versionCode"), o.getString("versionName"), if (platform != null) 23 else o.getInt("minSdk"),
                o.getString("tag"), apk.getString("name"), apk.getLong("size"), apk.getString("sha256").lowercase(), o.optString("notes").take(1500))
            require(update.versionCode in 1..Int.MAX_VALUE.toLong() && update.minSdk in 21..100)
            require(update.versionName.matches(Regex("[0-9][0-9A-Za-z.+-]{0,63}")))
            require(update.tag.matches(Regex("(?:kotlin|mobile)-v[0-9][0-9A-Za-z.+-]{0,80}")))
            require(update.fileName.matches(Regex("hongguotv-(?:kotlin|mobile)-[0-9][0-9A-Za-z.+-]{0,80}-android[568]\\.apk")))
            if (platform != null) require(update.fileName.endsWith("-android6.apk"))
            require(update.size in 1..MAX_APK_BYTES && update.sha256.matches(Regex("[0-9a-f]{64}")))
            return update
        }
    }
}

/** Streaming validation also protects a cached APK from partial downloads and stale metadata. */
object UpdateFiles {
    fun verify(file: File, update: AppUpdate): Boolean {
        if (!file.isFile || file.length() != update.size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val buf = ByteArray(32768); while (true) { val n = input.read(buf); if (n < 0) break; digest.update(buf, 0, n) } }
        return digest.digest().joinToString("") { "%02x".format(it) } == update.sha256
    }
    fun receive(input: InputStream, destination: File, update: AppUpdate, progress: (Int) -> Unit = {}) {
        val partial = File(destination.parentFile, destination.name + ".part")
        destination.parentFile?.mkdirs()
        try {
            partial.outputStream().use { output ->
                val buffer = ByteArray(32768); var total = 0L; var last = -1
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw IOException("下载已取消")
                    val n = input.read(buffer); if (n < 0) break
                    total += n
                    if (total > update.size) throw IOException("安装包长度异常")
                    output.write(buffer, 0, n)
                    val percent = (total * 100 / update.size).toInt()
                    if (percent != last) { last = percent; progress(percent) }
                }
                output.fd.sync()
            }
            if (!verify(partial, update)) throw IOException("安装包校验未通过，请重新下载")
            if (!partial.renameTo(destination) && (!destination.delete() || !partial.renameTo(destination))) throw IOException("无法保存安装包")
        } finally { partial.delete() }
    }
}

interface AppUpdateSource : java.io.Closeable {
    fun latest(): AppUpdate
    fun download(update: AppUpdate, file: File, progress: (Int) -> Unit)
    fun cancel()
}

enum class AppUpdateRoute(val label: String, internal val mirrorHost: String? = null) {
    AUTOMATIC("自动线路"),
    GITHUB("GitHub 直连"),
    GHFAST("ghfast.top", "ghfast.top"),
    GH_PROXY("gh-proxy.org", "gh-proxy.org");

    companion object {
        fun fromPreference(value: String?): AppUpdateRoute =
            entries.firstOrNull { it.name == value } ?: AUTOMATIC
    }
}

/** Public release files only. The updater uses its own client with no account credentials. */
internal object UpdateDownloadSources {
    private val automaticRoutes = AppUpdateRoute.entries.filter { it != AppUpdateRoute.AUTOMATIC }

    fun urls(origin: String, selection: AppUpdateRoute): List<String> =
        (if (selection == AppUpdateRoute.AUTOMATIC) automaticRoutes else listOf(selection)).map { route ->
            route.mirrorHost?.let { "https://$it/$origin" } ?: origin
        }

    val hosts = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com") +
        automaticRoutes.mapNotNull { it.mirrorHost }
}

class AppUpdateRepository internal constructor(
    private val http: OkHttpClient,
    private val sdk: Int = 21,
    private val route: () -> AppUpdateRoute = { AppUpdateRoute.AUTOMATIC },
) : AppUpdateSource {
    constructor(sdk: Int = 21, route: () -> AppUpdateRoute = { AppUpdateRoute.AUTOMATIC }) : this(
        OkHttpClient.Builder()
            .dns(ResilientDns.shared)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.MINUTES)
            .followSslRedirects(false)
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val url = request.url
                // Restrict redirects as well as initial requests to known HTTPS download hosts.
                if (url.scheme != "https" || url.host !in UpdateDownloadSources.hosts)
                    throw IOException("更新下载地址不受支持")
                chain.proceed(request)
            }
            .build(),
        sdk,
        route,
    )

    private val cancellation = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val activeCalls = java.util.concurrent.ConcurrentHashMap.newKeySet<okhttp3.Call>()
    private val generation = java.util.concurrent.atomic.AtomicLong()
    private fun request(url: String) = Request.Builder().url(url).header("User-Agent", "HongguoTV-Updater")
        .header("Cache-Control", "no-cache").build()

    private fun <T> fromSources(origin: String, seconds: Long, action: (okhttp3.Response) -> T): T {
        val ticket = generation.get()
        var failure: IOException? = null
        for (url in UpdateDownloadSources.urls(origin, route())) {
            if (Thread.currentThread().isInterrupted || generation.get() != ticket) throw IOException("下载已取消")
            val call = http.newCall(request(url))
            call.timeout().timeout(seconds, TimeUnit.SECONDS)
            activeCalls.add(call)
            try {
                if (generation.get() != ticket || Thread.currentThread().isInterrupted) throw IOException("下载已取消")
                return call.execute().use { response ->
                    if (generation.get() != ticket || Thread.currentThread().isInterrupted) throw IOException("下载已取消")
                    if (!response.isSuccessful) throw IOException("更新源暂不可用，请稍后重试")
                    action(response)
                }
            } catch (error: IOException) {
                if (generation.get() != ticket || Thread.currentThread().isInterrupted) throw error
                failure = error
            } finally {
                activeCalls.remove(call)
            }
        }
        throw failure ?: IOException("更新源暂不可用，请稍后重试")
    }

    override fun latest(): AppUpdate = fromSources("${AppUpdate.RELEASES}/latest/download/update.json", 15) { response ->
        val bytes = response.body?.byteStream()?.use { input ->
            val out = ByteArrayOutputStream(); val buffer = ByteArray(4096)
            while (true) { val n = input.read(buffer); if (n < 0) break; if (out.size() + n > 65536) throw IOException("更新信息过大"); out.write(buffer, 0, n) }
            out.toByteArray()
        } ?: throw IOException("更新信息为空")
        try { AppUpdate.parse(bytes.toString(Charsets.UTF_8), sdk) } catch (_: Exception) { throw IOException("更新信息格式不正确") }
    }

    override fun download(update: AppUpdate, file: File, progress: (Int) -> Unit) {
        if (UpdateFiles.verify(file, update)) return
        fromSources(update.downloadUrl, 300) { response ->
            val body = response.body ?: throw IOException("安装包为空")
            if (body.contentLength() >= 0 && body.contentLength() != update.size) throw IOException("安装包长度异常")
            progress(0)
            body.byteStream().use { UpdateFiles.receive(it, file, update, progress) }
        }
    }
    override fun cancel() {
        generation.incrementAndGet()
        // Snapshot before dispatch: a delayed cancellation must not cancel a new request.
        // Socket/TLS teardown can block, so never perform it on the UI thread.
        val calls = activeCalls.toList()
        if (calls.isNotEmpty()) cancellation.execute { calls.forEach { it.cancel() } }
    }
    override fun close() {
        cancel()
        cancellation.shutdown()
        http.connectionPool.evictAll()
        http.dispatcher.executorService.shutdown()
    }
}

/** 有效期和发布内容一起签名，校验后才能选择安装包。 */
object SignedUpdateEnvelope {
    fun parseAndVerify(raw: String, publicKey: PublicKey, sdk: Int = 21,
                       nowMs: Long = System.currentTimeMillis(), expectedPackageName: String = "com.hongguotv.xiaomi",
                       minVersionCode: Long = 1L): AppUpdate {
        val envelope = JSONObject(raw)
        require(envelope.getInt("envelopeSchema") == 1)
        val expires = envelope.getLong("expiresAt")
        require(expires > nowMs) { "更新清单已过期" }
        val payload = envelope.getString("payload")
        val verifier = Signature.getInstance("SHA256withRSA")
        verifier.initVerify(publicKey)
        verifier.update("$payload|$expires".toByteArray(Charsets.UTF_8))
        val sigBytes = envelope.getString("signature").decodeBase64()?.toByteArray()
            ?: throw IllegalArgumentException("更新清单签名格式错误")
        require(verifier.verify(sigBytes)) { "更新清单签名不匹配" }
        require(JSONObject(payload).getString("packageName") == expectedPackageName)
        return AppUpdate.parse(payload, sdk).also { require(it.versionCode >= minVersionCode) }
    }
}

class SelfHostedUpdateSource(
    private val publicKeyProvider: () -> PublicKey?,
    private val fallback: AppUpdateSource? = null,
    private val highWaterMark: () -> Long = { 1L },
    private val onAcceptedVersion: (Long) -> Unit = {},
    host: String = "124.220.54.64",
    port: Int = 80,
    basePath: String = "/hongguotv",
    private val sdk: Int = 21,
    private val clock: () -> Long = System::currentTimeMillis,
    client: OkHttpClient? = null,
    private val useSelfHosted: () -> Boolean = { true },
    private val expectedPackageName: String = "com.hongguotv.xiaomi",
    apkFileRegex: Regex = Regex("hongguotv-kotlin-[0-9][0-9A-Za-z.+-]{0,80}-android[568]\\.apk"),
) : AppUpdateSource {
    private val origin = "http://$host:$port$basePath/"
    private val http = (client?.newBuilder() ?: OkHttpClient.Builder())
        .dispatcher(okhttp3.Dispatcher())
        .connectionPool(okhttp3.ConnectionPool())
        .followRedirects(false).followSslRedirects(false)
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).callTimeout(5, TimeUnit.MINUTES)
        .addNetworkInterceptor { chain ->
            val url = chain.request().url
            if (url.scheme != "http" || url.host != host || url.port != port || url.query != null ||
                !(url.encodedPath == "$basePath/manifest.json" ||
                    (url.encodedPath.startsWith("$basePath/") && apkFileRegex.matches(url.encodedPath.removePrefix("$basePath/")))))
                throw IOException("更新下载地址不受支持")
            chain.proceed(chain.request())
        }.build()
    private val generation = java.util.concurrent.atomic.AtomicLong()
    // 弱引用允许旧页面释放元数据；按对象身份区分内容相同的不同来源。
    private val bindings = mutableListOf<Pair<java.lang.ref.WeakReference<AppUpdate>, Boolean>>()

    private fun fetch(name: String, timeoutSeconds: Long): okhttp3.Response {
        val call = http.newCall(Request.Builder().url(origin + name).header("Cache-Control", "no-cache").build())
        call.timeout().timeout(timeoutSeconds, TimeUnit.SECONDS)
        val response = call.execute()
        if (response.code == 200) return response
        response.close()
        throw IOException("更新源返回 HTTP ${response.code}")
    }

    override fun latest(): AppUpdate {
        val ticket = generation.get()
        var primary = useSelfHosted()
        val update = if (primary) try {
            val key = publicKeyProvider() ?: throw IOException("无法读取签名证书")
            fetch("manifest.json", 15L).use { response ->
                val source = response.body!!.source()
                if (source.request(131073L)) throw IOException("更新清单过大")
                SignedUpdateEnvelope.parseAndVerify(source.readUtf8(), key, sdk, clock(),
                    expectedPackageName = expectedPackageName, minVersionCode = highWaterMark())
            }
        } catch (failure: Exception) {
            if (ticket != generation.get() || Thread.currentThread().isInterrupted) throw IOException("更新已取消", failure)
            primary = false
            fallback?.latest() ?: throw failure
        } else requireNotNull(fallback).latest()
        synchronized(bindings) {
            if (ticket != generation.get() || Thread.currentThread().isInterrupted) throw IOException("更新已取消")
            if (primary) onAcceptedVersion(update.versionCode)
            bindings.removeAll { it.first.get() == null }
            bindings.add(java.lang.ref.WeakReference(update) to primary)
        }
        return update
    }

    override fun download(update: AppUpdate, file: File, progress: (Int) -> Unit) {
        val primary = synchronized(bindings) { bindings.lastOrNull { it.first.get() === update }?.second }
            ?: throw IOException("请重新检查更新")
        if (!primary) return requireNotNull(fallback).download(update, file, progress)
        if (UpdateFiles.verify(file, update)) return
        fetch(update.fileName, 300L).use { response ->
            val body = response.body ?: throw IOException("安装包为空")
            if (body.contentLength() >= 0 && body.contentLength() != update.size) throw IOException("安装包长度异常")
            body.byteStream().use { UpdateFiles.receive(it, file, update, progress) }
        }
    }

    override fun cancel() {
        generation.incrementAndGet()
        http.dispatcher.cancelAll()
        fallback?.cancel()
    }

    override fun close() {
        cancel()
        fallback?.close()
        http.connectionPool.evictAll()
        http.dispatcher.executorService.shutdown()
        synchronized(bindings) { bindings.clear() }
    }
}
