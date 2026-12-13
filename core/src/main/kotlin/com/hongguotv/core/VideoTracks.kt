// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * Reads the coded video size from a decrypted MP4 header. MediaCodec checks the coded dimensions,
 * so a portrait 720P stream is 720x1280 even when displayed differently.
 */
object VideoTracks {
    data class Track(val fourcc: String, val width: Int, val height: Int, val codecs: String? = null)

    /** 按轨道顺序展开全部视频样本描述。任一轨道无法判定时，禁止只交付已读出的前缀。 */
    fun parseAll(header: ByteArray): List<Track> {
        fun invalid(): Nothing = throw VideoResourceException("视频轨道或样本描述不完整")
        fun child(parent: MediaCrypto.Box, type: String): MediaCrypto.Box? {
            var found: MediaCrypto.Box? = null
            var at = parent.body
            while (at < parent.end) {
                val box = MediaCrypto.box(header, at, parent.end) ?: invalid()
                if (box.type == type) {
                    if (found != null) invalid()
                    found = box
                }
                at = box.end
            }
            return found
        }

        val ftyp = MediaCrypto.box(header, 0) ?: invalid()
        val moov = MediaCrypto.box(header, ftyp.end) ?: invalid()
        if (ftyp.type != "ftyp" || moov.type != "moov") invalid()
        val tracks = mutableListOf<Track>()
        var cursor = moov.body
        while (cursor < moov.end) {
            val trak = MediaCrypto.box(header, cursor, moov.end) ?: invalid()
            cursor = trak.end
            if (trak.type != "trak") continue
            val mdia = child(trak, "mdia") ?: invalid()
            val minf = child(mdia, "minf") ?: invalid()
            val handler = child(mdia, "hdlr")?.let {
                if (it.end - it.body < 12) invalid()
                String(header, it.body + 8, 4, Charsets.US_ASCII)
            }
            if (child(minf, "vmhd") == null && handler != "vide") {
                if (handler in setOf("soun", "text", "sbtl", "subt", "clcp", "meta") ||
                    (handler == null && child(minf, "smhd") != null)) continue
                invalid()
            }
            if (handler != null && handler != "vide") invalid()
            val stbl = child(minf, "stbl") ?: invalid()
            val stsd = child(stbl, "stsd") ?: invalid()
            if (stsd.end - stsd.body < 8 || header.u32(stsd.body) != 0L) invalid()
            var at = stsd.body + 8
            val count = header.u32(stsd.body + 4)
            if (count == 0L || count > (stsd.end - at) / 8) invalid()
            repeat(count.toInt()) {
                val entry = MediaCrypto.box(header, at, stsd.end) ?: invalid()
                if (entry.end - entry.body < 78) invalid()
                val children = entry.copy(body = entry.body + 78)
                val codecs = when (entry.type) {
                    "hvc1", "hev1" -> child(children, "hvcC")?.let {
                        hevcCodecs(header, it.body, it.end, entry.type) ?: invalid()
                    }
                    "avc1", "avc3" -> child(children, "avcC")?.let {
                        if (it.end - it.body < 7 || header[it.body].u() != 1) invalid()
                        val start = it.body
                        "%s.%02X%02X%02X".format(entry.type, header[start + 1].u(),
                            header[start + 2].u(), header[start + 3].u())
                    }
                    else -> null
                }
                tracks += readTrack(header, entry, codecs) ?: invalid()
                at = entry.end
            }
            if (at != stsd.end) invalid()
        }
        return tracks
    }

    fun videoTrack(header: ByteArray): Track? {
        if (header.size < 32 || String(header, 4, 4, Charsets.US_ASCII) != "ftyp") return null
        val moov = MediaCrypto.box(header, header.u32(0).toInt()) ?: return null
        if (moov.type != "moov") return null
        var cursor = moov.body
        while (cursor < moov.end) {
            val trak = MediaCrypto.box(header, cursor, moov.end) ?: break
            cursor = trak.end
            if (trak.type != "trak") continue
            val mdia = MediaCrypto.find(header, "mdia", trak.body, trak.end) ?: continue
            val minf = MediaCrypto.find(header, "minf", mdia.body, mdia.end) ?: continue
            if (MediaCrypto.find(header, "vmhd", minf.body, minf.end) == null)
                continue // audio track
            val stbl = MediaCrypto.find(header, "stbl", minf.body, minf.end) ?: continue
            val stsd = MediaCrypto.find(header, "stsd", stbl.body, stbl.end) ?: continue
            // VisualSampleEntry: coded width/height are 16-bit fields at offsets 32/34.
            val entry = MediaCrypto.box(header, stsd.body + 8, stsd.end) ?: continue
            val fourcc = entry.type
            val codecs = if (fourcc == "hvc1" || fourcc == "hev1") {
                // VisualSampleEntry has 78 fixed payload bytes before its child boxes.
                MediaCrypto.find(header, "hvcC", entry.start + 86, entry.end)?.let { config ->
                    hevcCodecs(header, config.body, config.end, fourcc)
                }
            } else null
            return readTrack(header, entry, codecs) ?: continue
        }
        return null
    }

    private fun readTrack(header: ByteArray, entry: MediaCrypto.Box, codecs: String?): Track? {
        if (entry.end - entry.body < 28) return null
        val width = (header[entry.body + 24].u() shl 8) or header[entry.body + 25].u()
        val height = (header[entry.body + 26].u() shl 8) or header[entry.body + 27].u()
        if (width == 0 || height == 0) return null
        return Track(entry.type, width, height, codecs)
    }

    /** RFC 6381 codec string from HEVCDecoderConfigurationRecord; never rewrites the bitstream. */
    private fun hevcCodecs(data: ByteArray, start: Int, end: Int, fourcc: String): String? {
        if (end - start < 23 || data[start].u() != 1) return null
        val profile = data[start + 1].u()
        val space = listOf("", "A", "B", "C")[profile ushr 6]
        val compatibility = Integer.toHexString(Integer.reverse(data.u32(start + 2).toInt())).uppercase()
        val tier = if (profile and 0x20 != 0) "H" else "L"
        val constraints = (6..11).map { data[start + it].u() }.dropLastWhile { it == 0 }
        return buildString {
            append("$fourcc.$space${profile and 31}.$compatibility.$tier${data[start + 12].u()}")
            constraints.forEach { append(".%02X".format(it)) }
        }
    }
}
