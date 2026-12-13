// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import java.io.IOException
import java.nio.ByteBuffer

/** 仅改写 MP4 视频采样项及其配置盒的四字节类型，保留盒尺寸和所有采样偏移。 */
internal object MoovCodecBridge {
    private data class Box(val start: Long, val body: Long, val end: Long, val type: String) {
        val typeOffset get() = start + 4
    }

    internal data class Patch(val offset: Long, val replacement: ByteArray)

    /** 与 Core.headerEnd 一致。禁止扫描 mdat 后另取索引绕过解密和样本范围验证。 */
    fun locate(total: Long, read: (Long, Int) -> ByteArray): List<Patch> {
        fun header(at: Long): Box {
            if (at < 0 || total - at < 8) throw IOException("MP4 盒头缺失")
            val bytes = read(at, 8)
            if (bytes.size != 8 || ByteBuffer.wrap(bytes).int == 0) throw IOException("MP4 盒尺寸无效")
            return box(bytes, 0, at, total) ?: throw IOException("MP4 盒头无效")
        }
        val ftyp = header(0)
        if (ftyp.type != "ftyp" || ftyp.end > 256 * 1024 - 8) throw IOException("MP4 文件头无效")
        val index = header(ftyp.end)
        if (index.type != "moov" || index.end > 8 * 1024 * 1024)
            throw IOException("仅支持前置 moov 索引")
        val size = (index.end - index.start).toInt()
        val data = read(index.start, size)
        if (data.size != size) throw IOException("MP4 索引截断")
        return patches(data).map { it.copy(offset = index.start + it.offset) }
    }

    /** 返回应覆盖的绝对位置，读取 Range 时仅覆盖与当前字节窗重叠的部分。 */
    fun patches(moov: ByteArray): List<Patch> {
        val root = box(moov, 0, 0, moov.size.toLong()) ?: throw IOException("MP4 索引异常")
        if (root.type != "moov" || root.end != moov.size.toLong()) throw IOException("MP4 索引异常")
        var level = listOf(root)
        for (type in listOf("trak", "mdia", "minf", "stbl", "stsd")) {
            level = level.flatMap { children(moov, it.body, it.end).filter { child -> child.type == type } }
        }
        return level.flatMap { sampleTable ->
            // stsd 前 8 字节为版本/标志和 entry_count，VisualSampleEntry 固定字段占 78 字节。
            val entries = sampleTable.body + 8
            if (entries > sampleTable.end) throw IOException("MP4 样本表异常")
            children(moov, entries, sampleTable.end).filter { it.type == "bvc2" }.flatMap { entry ->
                val configuration = children(moov, entry.body + 78, entry.end).singleOrNull { it.type == "bv2C" }
                    ?: throw IOException("ByteVC2 配置缺失或重复")
                listOf(Patch(entry.typeOffset, "vvc1".toByteArray()), Patch(configuration.typeOffset, "vvcC".toByteArray()))
            }
        }
    }

    /** 按请求范围替换类型标签，即使 HTTP Range 从标签中间开始也保持正确。 */
    fun apply(bytes: ByteArray, start: Long, patches: List<Patch>, count: Int = bytes.size): ByteArray {
        for ((offset, replacement) in patches) {
            val from = maxOf(start, offset)
            val to = minOf(start + count, offset + replacement.size)
            if (from < to) replacement.copyInto(bytes, (from - start).toInt(), (from - offset).toInt(), (to - offset).toInt())
        }
        return bytes
    }

    private fun children(data: ByteArray, start: Long, end: Long): List<Box> = buildList {
        var offset = start
        while (offset < end) {
            if (size >= 65536) throw IOException("MP4 子盒过多")
            val child = box(data, offset.toInt(), offset, end) ?: throw IOException("MP4 子盒不完整")
            add(child)
            offset = child.end
        }
    }

    private fun box(data: ByteArray, index: Int, start: Long, end: Long): Box? {
        if (index < 0 || data.size - index < 8 || end - start < 8) return null
        val buffer = ByteBuffer.wrap(data)
        val size32 = Integer.toUnsignedLong(buffer.getInt(index))
        val header = if (size32 == 1L) 16 else 8
        val size = when (size32) {
            0L -> end - start
            1L -> if (data.size - index >= 16) buffer.getLong(index + 8) else return null
            else -> size32
        }
        if (size < header || size > end - start) return null
        return Box(start, start + header, start + size, String(data, index + 4, 4, Charsets.ISO_8859_1))
    }
}
