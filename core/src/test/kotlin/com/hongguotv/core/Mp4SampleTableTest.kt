// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class Mp4SampleTableTest {
    private fun box(type: String, body: ByteArray): ByteArray =
        be32(body.size + 8) + type.toByteArray(Charsets.US_ASCII) + body

    private fun be16(value: Int): ByteArray =
        byteArrayOf(((value ushr 8) and 0xFF).toByte(), (value and 0xFF).toByte())

    private fun be64(value: Long): ByteArray = ByteArray(8) { i -> ((value ushr ((7 - i) * 8)) and 0xFF).toByte() }

    private fun fullBox(type: String, version: Int, payload: ByteArray): ByteArray =
        box(type, byteArrayOf(version.toByte(), 0, 0, 0) + payload)

    private fun stsdBox(fourcc: String = "avc1", width: Int = 1080, height: Int = 1920): ByteArray {
        val entryBody = ByteArray(24) + be16(width) + be16(height) + ByteArray(50)
        val entry = box(fourcc, entryBody)
        return fullBox("stsd", 0, be32(1) + entry)
    }

    private fun mdhdBox(version: Int, timescale: Int): ByteArray =
        if (version == 1) {
            fullBox("mdhd", 1, be64(0L) + be64(0L) + be32(timescale) + be64(0L))
        } else {
            fullBox("mdhd", 0, be32(0) + be32(0) + be32(timescale) + be32(0))
        }

    private fun hdlrBox(handler: String = "vide"): ByteArray =
        fullBox("hdlr", 0, be32(0) + handler.toByteArray(Charsets.US_ASCII) + ByteArray(12))

    private fun buildMp4(
        mdhd: ByteArray = mdhdBox(version = 0, timescale = 1000),
        stsd: ByteArray = stsdBox(),
        stsz: ByteArray = fullBox("stsz", 0, be32(0) + be32(3) + be32(100) + be32(200) + be32(150)),
        stsc: ByteArray = fullBox("stsc", 0, be32(2) + be32(1) + be32(2) + be32(1) + be32(2) + be32(1) + be32(1)),
        chunks: ByteArray = fullBox("stco", 0, be32(2) + be32(1000) + be32(2000)),
        stts: ByteArray? = fullBox("stts", 0, be32(1) + be32(3) + be32(40)),
        ctts: ByteArray? = fullBox("ctts", 0, be32(2) + be32(1) + be32(80) + be32(2) + be32(-40)),
        stss: ByteArray? = fullBox("stss", 0, be32(2) + be32(1) + be32(3)),
        leadingAudioTrack: Boolean = false,
    ): ByteArray {
        val stblChildren = buildList {
            add(stsd)
            add(stsz)
            add(stsc)
            add(chunks)
            if (stts != null) add(stts)
            if (ctts != null) add(ctts)
            if (stss != null) add(stss)
        }
        val stbl = box("stbl", stblChildren.fold(byteArrayOf()) { acc, b -> acc + b })
        val minf = box("minf", stbl)
        val mdia = box("mdia", hdlrBox("vide") + mdhd + minf)
        val videoTrak = box("trak", mdia)
        val audioTrak = if (leadingAudioTrack) box("trak", box("mdia", hdlrBox("soun"))) else byteArrayOf()
        val ftyp = box("ftyp", "isom0000".toByteArray(Charsets.US_ASCII))
        return ftyp + box("moov", audioTrak + videoTrak)
    }

    @Test
    fun parsesValidProgressiveMp4WithMdhdV0Co32CttsAndStss() {
        val table = Mp4SampleTable.parse(buildMp4(leadingAudioTrack = true))
        assertNotNull(table)
        val parsed = table!!
        assertEquals("avc1", parsed.fourcc)
        assertEquals(1080, parsed.width)
        assertEquals(1920, parsed.height)
        assertEquals(1000L, parsed.timescale)
        assertEquals(listOf(0, 2), parsed.syncSamples)
        assertEquals(3, parsed.samples.size)
        assertEquals(Mp4SampleTable.Sample(1000L, 100, 0L, 80_000L), parsed.samples[0])
        assertEquals(Mp4SampleTable.Sample(1100L, 200, 40_000L, 0L), parsed.samples[1])
        assertEquals(Mp4SampleTable.Sample(2000L, 150, 80_000L, 40_000L), parsed.samples[2])
    }

    @Test
    fun parsesValidMdhdV1AndCo64Offsets() {
        val co64 = fullBox("co64", 0, be32(1) + be64(5_000_000_000L))
        val stsz = fullBox("stsz", 0, be32(512) + be32(2))
        val stsc = fullBox("stsc", 0, be32(1) + be32(1) + be32(2) + be32(1))
        val table = Mp4SampleTable.parse(
            buildMp4(
                mdhd = mdhdBox(version = 1, timescale = 90_000),
                stsd = stsdBox("hvc1", 720, 1280),
                stsz = stsz,
                stsc = stsc,
                chunks = co64,
                stts = fullBox("stts", 0, be32(1) + be32(2) + be32(3000)),
                ctts = null,
                stss = null,
            )
        )
        assertNotNull(table)
        val parsed = table!!
        assertEquals("hvc1", parsed.fourcc)
        assertEquals(720, parsed.width)
        assertEquals(1280, parsed.height)
        assertEquals(90_000L, parsed.timescale)
        assertEquals(emptyList<Int>(), parsed.syncSamples)
        assertEquals(5_000_000_000L, parsed.samples[0].offset)
        assertEquals(5_000_000_512L, parsed.samples[1].offset)
        assertEquals(33_333L, parsed.samples[1].dts)
        assertEquals(33_333L, parsed.samples[1].cts)
    }

    @Test
    fun rejectsTruncatedMdhdV1AndTruncatedStsdWithoutAioobe() {
        // mdhd v1 仅给 16 字节（不足 24 字节读取 +20..+24）
        val truncatedMdhdV1 = fullBox("mdhd", 1, ByteArray(12))
        assertNull(Mp4SampleTable.parse(buildMp4(mdhd = truncatedMdhdV1)))

        // stsd 仅给 20 / 36 字节（均不足 44 字节读取 width/height +40..+44）
        val truncatedStsd20 = fullBox("stsd", 0, ByteArray(16))
        val truncatedStsd36 = fullBox("stsd", 0, ByteArray(32))
        assertNull(Mp4SampleTable.parse(buildMp4(stsd = truncatedStsd20)))
        assertNull(Mp4SampleTable.parse(buildMp4(stsd = truncatedStsd36)))

        // 截断的 stsz / stsc / stco / stts / ctts / stss 头
        assertNull(Mp4SampleTable.parse(buildMp4(stsz = box("stsz", ByteArray(6)))))
        assertNull(Mp4SampleTable.parse(buildMp4(stsc = box("stsc", ByteArray(4)))))
        assertNull(Mp4SampleTable.parse(buildMp4(chunks = box("stco", ByteArray(4)))))
        assertNull(Mp4SampleTable.parse(buildMp4(stts = box("stts", ByteArray(4)))))
        assertNull(Mp4SampleTable.parse(buildMp4(ctts = box("ctts", ByteArray(4)))))
        assertNull(Mp4SampleTable.parse(buildMp4(stss = box("stss", ByteArray(4)))))
    }

    @Test
    fun rejectsHugeTableCountsWithoutOomOrAioobe() {
        val hugeCounts = listOf(0x7FFF_FFFF, 500_001, 100_000)
        for (huge in hugeCounts) {
            assertNull(Mp4SampleTable.parse(buildMp4(stsz = fullBox("stsz", 0, be32(0) + be32(huge)))))
            assertNull(Mp4SampleTable.parse(buildMp4(stsc = fullBox("stsc", 0, be32(huge)))))
            assertNull(Mp4SampleTable.parse(buildMp4(chunks = fullBox("stco", 0, be32(huge)))))
            assertNull(Mp4SampleTable.parse(buildMp4(chunks = fullBox("co64", 0, be32(huge)))))
            assertNull(Mp4SampleTable.parse(buildMp4(stts = fullBox("stts", 0, be32(huge)))))
            assertNull(Mp4SampleTable.parse(buildMp4(ctts = fullBox("ctts", 0, be32(huge)))))
            assertNull(Mp4SampleTable.parse(buildMp4(stss = fullBox("stss", 0, be32(huge)))))
        }
    }

    @Test
    fun rejectsLargeSize64BitOverflowBoxCleanly() {
        val overflowBox = be32(1) + "moov".toByteArray(Charsets.US_ASCII) + be64(Long.MAX_VALUE)
        assertNull(Mp4SampleTable.parse(overflowBox))
    }
}
