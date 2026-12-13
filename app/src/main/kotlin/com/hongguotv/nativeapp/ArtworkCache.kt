// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import java.io.File
import java.security.MessageDigest

/** Public artwork only, bounded to 24 MiB. All calls run on the image workers. */
class ArtworkCache(private val directory: File) {
    private fun file(url: String) =
        File(
            directory,
            MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") {
                "%02x".format(it)
            },
        )

    private companion object {
        const val MAX_FILE = 4 * 1024 * 1024
        const val MAX_TOTAL = 24L * 1024 * 1024
        const val MAX_AGE = 7L * 24 * 60 * 60 * 1000
        val KEY = Regex("[0-9a-f]{64}")
    }

    // 只在首次使用时扫描，按写入时间淘汰。索引与文件变更共用同一把锁。
    private data class Entry(val file: File, val modified: Long, val size: Long)
    private val ordered = java.util.TreeSet(compareBy<Entry> { it.modified }.thenBy { it.file.name })
    private val entries = mutableMapOf<File, Entry>()
    private var total = 0L
    private var indexed = false
    private val pendingDeletes = mutableSetOf<File>()

    // 删除失败的文件仍计入限额，下次访问重试，避免同一轮反复淘汰同一文件。
    private fun evict(file: File): Boolean {
        if (!file.exists() || file.delete()) {
            forget(file)
            return true
        }
        pendingDeletes.add(file)
        return false
    }

    private fun forget(file: File) {
        pendingDeletes.remove(file)
        entries.remove(file)?.let {
            ordered.remove(it)
            total -= it.size
        }
    }

    private fun record(file: File, modified: Long, size: Long, pending: Boolean = false) {
        forget(file)
        if (pending) pendingDeletes.add(file)
        val entry = Entry(file, modified, size)
        entries[file] = entry
        ordered.add(entry)
        total += size
        while (total > MAX_TOTAL || entries.size > 100) {
            val oldest = ordered.firstOrNull { it.file !in pendingDeletes } ?: break
            evict(oldest.file)
        }
    }

    private fun index() {
        if (indexed) {
            pendingDeletes.toList().forEach { evict(it) }
            return
        }
        val now = System.currentTimeMillis()
        directory.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val size = file.length()
            val modified = file.lastModified()
            val invalid = !KEY.matches(file.name) || size !in 1L..MAX_FILE.toLong() || now - modified !in 0L..MAX_AGE
            if (invalid && evict(file)) return@forEach
            record(file, modified, size, invalid)
        }
        indexed = true
    }

    @Synchronized
    fun get(url: String): ByteArray? = runCatching {
        index()
        val f = file(url)
        if (f in pendingDeletes) return@runCatching null
        val length = f.length()
        if (!f.isFile || length !in 1L..MAX_FILE.toLong() ||
            System.currentTimeMillis() - f.lastModified() !in 0L..MAX_AGE) {
            if (!f.isDirectory) evict(f)
            return@runCatching null
        }
        val bytes = ByteArray(length.toInt())
        java.io.DataInputStream(f.inputStream()).use {
            it.readFully(bytes)
            if (it.read() != -1) return@runCatching null
        }
        bytes
    }.getOrNull()

    @Synchronized
    fun remove(url: String) {
        val f = file(url)
        if (!f.isDirectory) evict(f)
    }

    @Synchronized
    fun put(url: String, bytes: ByteArray) {
        if (bytes.size !in 1..MAX_FILE) return
        runCatching {
            directory.mkdirs()
            index()
            val dest = file(url)
            if (dest.isDirectory) return
            val temp = File.createTempFile("art", ".tmp", directory)
            try {
                temp.writeBytes(bytes)
                if (!temp.renameTo(dest)) {
                    if (!dest.delete()) return
                    forget(dest)
                    if (!temp.renameTo(dest)) return
                }
                // 同一毫秒写入时仍保留最新插入的封面。
                val time = maxOf(dest.lastModified(), (if (ordered.isEmpty()) 0L else ordered.last().modified) + 1)
                record(dest, time, bytes.size.toLong())
            } finally {
                temp.delete()
            }
        }
    }

    @Synchronized
    fun sizeBytes(): Long =
        directory.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L

    @Synchronized
    fun clear(): Long {
        var freed = 0L
        directory.listFiles()?.forEach { file ->
            if (file.isFile) {
                val len = file.length()
                if (file.delete()) freed += len
            }
        }
        indexed = false
        pendingDeletes.clear()
        entries.clear()
        ordered.clear()
        total = 0L
        return freed
    }
}
