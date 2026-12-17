// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import org.json.JSONObject
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** 写临时文件后原子替换，避免程序退出时截断本地观看记录或账号凭据。 */
internal fun replaceFile(file: Path, contents: String) {
    val temp = Files.createTempFile(file.parent, file.fileName.toString(), ".tmp")
    try {
        Files.writeString(temp, contents)
        try {
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        Files.deleteIfExists(temp)
    }
}

internal fun JSONObject.id(field: String): String = getString(field).also(::validateId)

internal fun validateId(value: String) {
    require(value.matches(Regex("[A-Za-z0-9_-]{1,80}"))) { "标识无效" }
}

/** 预约条目可能携带 reservation:<数字> 命名空间前缀，单独校验避免误拒。 */
internal fun JSONObject.reservationId(field: String): String = getString(field).also(::validateReservationId)

internal fun validateReservationId(value: String) {
    val clean = value.removePrefix("reservation:")
    require(clean.matches(Regex("[0-9]{1,19}"))) { "预约标识无效" }
}

/** Windows 用户范围 DPAPI。密文和明文都只走匿名管道，命令行不含用户数据。 */
internal object UserSecrets {
    private const val PREFIX = "dpapi:v1:"
    fun protect(value: String) = PREFIX + transform(value, true)
    fun reveal(value: String): String {
        if (!value.startsWith(PREFIX)) throw java.io.IOException("凭据格式无效")
        return transform(value.removePrefix(PREFIX), false)
    }

    private fun transform(value: String, encrypt: Boolean): String {
        val system = System.getenv("SystemRoot") ?: throw java.io.IOException("无法使用 Windows 凭据保护")
        val exe = Path.of(system, "System32", "WindowsPowerShell", "v1.0", "powershell.exe")
        val action = if (encrypt) "Protect" else "Unprotect"
        val script = """
            ${'$'}ErrorActionPreference='Stop'
            Add-Type -AssemblyName System.Security
            ${'$'}bytes=[Convert]::FromBase64String([Console]::ReadLine())
            ${'$'}out=[Security.Cryptography.ProtectedData]::$action(${'$'}bytes,${'$'}null,[Security.Cryptography.DataProtectionScope]::CurrentUser)
            [Console]::Write([Convert]::ToBase64String(${'$'}out))
        """.trimIndent()
        val input = if (encrypt) java.util.Base64.getEncoder().encodeToString(value.toByteArray()) else value
        require(input.length <= 256 * 1024)
        val process = ProcessBuilder(exe.toString(), "-NoProfile", "-NonInteractive", "-Command", script)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            var result = ""
            val worker = kotlin.concurrent.thread(isDaemon = true, name = "credential-pipe") {
                runCatching {
                    process.outputStream.bufferedWriter(Charsets.US_ASCII).use { it.write(input + "\n") }
                    process.inputStream.use { result = String(it.readNBytes(512 * 1024), Charsets.US_ASCII) }
                }
            }
            if (!process.waitFor(8, java.util.concurrent.TimeUnit.SECONDS) || process.exitValue() != 0)
                throw java.io.IOException("凭据保护失败")
            worker.join(1000)
            if (worker.isAlive || result.isBlank()) throw java.io.IOException("未取得受保护凭据")
            return if (encrypt) result else String(java.util.Base64.getDecoder().decode(result), Charsets.UTF_8)
        } finally {
            if (process.isAlive) process.toHandle().destroyForcibly()
            runCatching { process.outputStream.close() }
            runCatching { process.inputStream.close() }
        }
    }
}

/** 损坏的原件单独保留，磁盘 IO 错误则中止写入，避免误覆盖。 */
internal fun recoverJson(file: Path): JSONObject {
    if (!Files.exists(file)) return JSONObject()
    return try {
        val parser = org.json.JSONTokener(Files.readString(file))
        JSONObject(parser).also { if (parser.nextClean() != '\u0000') throw org.json.JSONException("尾部数据异常") }
    } catch (_: org.json.JSONException) {
        Files.move(file, file.resolveSibling("${file.fileName}.corrupt-${newToken()}"))
        JSONObject()
    }
}

/** 历史独立保存，短时间内同一剧集的进度只落盘最后一次。 */
internal class LocalState(directory: Path) : java.io.Closeable {
    private val file = directory.resolve("state.json")
    private val historyFile = directory.resolve("history.json")
    private val castFile = directory.resolve("tv.dpapi")
    private var state = recoverJson(file)
    private val history = recoverJson(historyFile)
    private val writer = timer("history-save")
    private var dirty = false
    private var scheduled = false
    private var closed = false
    private var cast = if (Files.exists(castFile)) runCatching {
        UserSecrets.reveal(Files.readString(castFile))
    }.getOrDefault("") else ""

    init {
        val oldHistory = state.optJSONObject("localHistory")
        if (oldHistory != null) {
            oldHistory.keySet().forEach { if (!history.has(it)) history.put(it, oldHistory.get(it)) }
            replaceFile(historyFile, history.toString())
            edit { it.remove("localHistory") }
        }
        if (state.has("tvUrl")) {
            val old = state.optString("tvUrl")
            runCatching {
                if (old.isNotBlank() && !Files.exists(castFile)) setCastUrl(old)
                edit { it.remove("tvUrl") }
            }.onFailure { System.err.println("电视凭据迁移未完成，已保留旧文件") }
        }
    }

    @Synchronized
    fun snapshot() = JSONObject(state.toString()).apply { remove("tvUrl") }

    @Synchronized
    fun values(section: String): List<JSONObject> {
        val root = if (section == "localHistory") history else state.optJSONObject(section) ?: return emptyList()
        return root.keys().asSequence().mapNotNull(root::optJSONObject).toList()
    }

    @Synchronized
    fun hidden(id: String) = state.optJSONObject("hidden")?.has(id) == true

    @Synchronized
    fun set(section: String, id: String, value: Any?) {
        check(!closed)
        if (section == "localHistory") {
            if (value == null) history.remove(id) else history.put(id, value)
            dirty = true
            if (!scheduled) {
                scheduled = true
                writer.schedule(Runnable {
                    runCatching { flush() }.onFailure { System.err.println("历史记录保存失败") }
                }, 500, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
            return
        }
        edit { next ->
            val entries = next.optJSONObject(section) ?: JSONObject().also { next.put(section, it) }
            if (value == null) entries.remove(id) else entries.put(id, value)
        }
    }

    @Synchronized
    fun clearHistory() {
        check(!closed)
        history.keySet().toList().forEach { history.remove(it) }
        dirty = true
        if (!scheduled) {
            scheduled = true
            writer.schedule(Runnable {
                runCatching { flush() }.onFailure { System.err.println("历史记录保存失败") }
            }, 200, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    @Synchronized
    fun setCastUrl(value: String) {
        check(!closed)
        if (value == castUrl()) return
        if (value.isBlank()) Files.deleteIfExists(castFile) else {
            TvCastApi.validate(value)
            replaceFile(castFile, UserSecrets.protect(value))
        }
        cast = value
    }

    @Synchronized
    fun castUrl() = if (cast.isEmpty()) "" else cast.trimEnd('/').substringBeforeLast('/') + "/********"

    @Synchronized
    fun resolveCast(value: String) = if (value == castUrl()) cast else value

    private fun edit(change: (JSONObject) -> Unit) {
        val next = JSONObject(state.toString())
        change(next)
        replaceFile(file, next.toString())
        state = next
    }

    @Synchronized
    private fun flush() {
        scheduled = false
        if (!dirty) return
        replaceFile(historyFile, history.toString())
        dirty = false
    }

    @Synchronized
    override fun close() {
        closed = true
        writer.shutdownNow()
        flush()
    }
}
