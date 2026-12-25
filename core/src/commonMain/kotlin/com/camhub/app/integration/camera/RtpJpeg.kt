package com.camhub.app.integration.camera

/** Where the data of one RTP packet lies. */
internal class RtpPacket private constructor(val type: Int, val last: Boolean, val timestamp: Int, val start: Int, val end: Int) {
    companion object {
        fun of(p: ByteArray): RtpPacket? {
            fun u8(i: Int) = p[i].toInt() and 0xFF
            fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
            if (p.size < 12 || u8(0) shr 6 != 2) return null
            var at = 12 + 4 * (u8(0) and 0x0F)
            if (u8(0) and 0x10 != 0) { if (at + 4 > p.size) return null; at += 4 + 4 * u16(at + 2) }
            val end = p.size - if (u8(0) and 0x20 != 0) u8(p.size - 1) else 0
            return if (at >= end) null else RtpPacket(u8(1) and 0x7F, u8(1) and 0x80 != 0, (u16(4) shl 16) or u16(6), at, end)
        }
    }
}

/**
 * Rebuilds JPEG pictures from RTP packets (RFC 2435). RTP leaves out the JPEG headers; decoders need them back:
 * quantisation tables come from the packet (Q ≥ 128) or are computed (Q 1..99), Huffman tables are the standard ones.
 */
class RtpJpegAssembler(private val payloadType: Int = 26) {
    private var scan = ByteArray(64 * 1024)
    /** Bytes of the current picture; -1 = something was lost, wait for the next picture. */
    private var size = -1
    private var timestamp = 0
    /** Time of the picture last seen (90 kHz), and how many pictures had a hole. */
    var seen: Int? = null; private set
    var lost = 0; private set
    private var whole = true
    private var header = ByteArray(0)
    /** Tables sent in-band may be sent once and then only referred to by their Q. */
    private val tables = mutableMapOf<Int, ByteArray>()

    /** Feeds one RTP packet; returns a whole JPEG when it completes one. */
    fun feed(p: ByteArray): ByteArray? {
        fun u8(i: Int) = p[i].toInt() and 0xFF
        fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
        val rtp = RtpPacket.of(p)?.takeIf { it.type == payloadType } ?: return null
        var at = rtp.start
        val end = rtp.end
        val ts = rtp.timestamp
        // Left over from an earlier picture.
        if (seen?.let { ts - it in -90_000..-1 } == true) return null
        if (ts != seen) { if (!whole) lost++; seen = ts; whole = false }
        if (at + 8 > end) return null
        val offset = (u8(at + 1) shl 16) or u16(at + 2)
        val type = u8(at + 4)
        val q = u8(at + 5)
        val width = u8(at + 6) * 8
        val height = u8(at + 7) * 8
        at += 8
        // Types 64..127 carry the restart interval in every packet.
        var restart = 0
        if (type in 64..127) { if (at + 4 > end) return null; restart = u16(at); at += 4 }
        if (offset == 0) {
            size = -1
            if (q >= 128) {
                if (at + 4 > end) return null
                val length = u16(at + 2)
                val eightBit = u8(at + 1) == 0
                at += 4
                if (at + length > end) return null
                if (length >= 64 && eightBit) tables[q] = p.copyOfRange(at, at + length)
                at += length
            }
            val quant = (if (q >= 128) tables[q] else quantTables(q)) ?: return null
            // Only 4:2:2 (0) and 4:2:0 (1) are defined.
            if (type and 0x3F > 1 || width == 0 || height == 0) return null
            header = jpegHeader(type and 0x3F, width, height, quant, restart)
            timestamp = ts
            size = 0
        }
        val n = end - at
        if (size < 0 || ts != timestamp || offset != size || size + n > MAX_PICTURE) { size = -1; return null }
        if (size + n > scan.size) scan = scan.copyOf(maxOf(scan.size * 2, size + n))
        p.copyInto(scan, size, at, end)
        size += n
        if (!rtp.last) return null
        val done = size
        size = -1
        whole = true
        if (done < 2) return null
        val closed = scan[done - 2] == 0xFF.toByte() && scan[done - 1] == 0xD9.toByte()
        val jpeg = header.copyOf(header.size + done + if (closed) 0 else 2)
        scan.copyInto(jpeg, header.size, 0, done)
        if (!closed) { jpeg[jpeg.size - 2] = 0xFF.toByte(); jpeg[jpeg.size - 1] = 0xD9.toByte() }
        return jpeg
    }

    private companion object { const val MAX_PICTURE = 4 * 1024 * 1024 }
}

private fun ints(s: String) = s.trim().split(Regex("\\s+")).map(String::toInt)
private fun hex(s: String) = s.filterNot(Char::isWhitespace).chunked(2).map { it.toInt(16) }

/** RFC 2435 appendix A, zig-zag order. */
private val LUMA_Q = ints(
    """16 11 12 14 12 10 16 14 13 14 18 17 16 19 24 40 26 24 22 22 24 49 35 37 29 40 58 51 61 60 57 51
       56 55 64 72 92 78 64 68 87 69 55 56 80 109 81 87 95 98 103 104 103 62 77 113 121 112 100 120 92 101 103 99""",
)
private val CHROMA_Q = ints("17 18 18 24 21 24 47 26 26 47 99 66 56 66 99 99") + List(48) { 99 }

internal fun quantTables(q: Int): ByteArray? {
    if (q !in 1..99) return null
    val scale = if (q < 50) 5000 / q else 200 - 2 * q
    return (LUMA_Q + CHROMA_Q).map { ((it * scale + 50) / 100).coerceIn(1, 255).toByte() }.toByteArray()
}

/** The four standard Huffman tables (ITU T.81 annex K.3), each as class/id, 16 code counts, values. */
private val HUFFMAN: List<List<Int>> = listOf(
    hex("00 00010501010101010100000000000000 000102030405060708090A0B"),
    hex("01 00030101010101010101010000000000 000102030405060708090A0B"),
    hex(
        """10 0002010303020403050504040000017D
        01020300041105122131410613516107227114328191A1082342B1C11552D1F02433627282090A161718191A25262728292A34353637
        38393A434445464748494A535455565758595A636465666768696A737475767778797A838485868788898A92939495969798999AA2A3
        A4A5A6A7A8A9AAB2B3B4B5B6B7B8B9BAC2C3C4C5C6C7C8C9CAD2D3D4D5D6D7D8D9DAE1E2E3E4E5E6E7E8E9EAF1F2F3F4F5F6F7F8F9FA""",
    ),
    hex(
        """11 00020102040403040705040400010277
        000102031104052131061241510761711322328108144291A1B1C109233352F0156272D10A162434E125F11718191A262728292A3536
        3738393A434445464748494A535455565758595A636465666768696A737475767778797A82838485868788898A92939495969798999A
        A2A3A4A5A6A7A8A9AAB2B3B4B5B6B7B8B9BAC2C3C4C5C6C7C8C9CAD2D3D4D5D6D7D8D9DAE2E3E4E5E6E7E8E9EAF2F3F4F5F6F7F8F9FA""",
    ),
)

/** When to show pictures that come over Wi-Fi in bunches: a little later, and evenly, as they were taken. */
internal class Playout(private val aheadMs: Long = 200) {
    private var last = 0
    private var due = 0L

    /** [time] of the picture in 90 kHz; the answer is on the clock of [now]. */
    fun due(time: Int, now: Long): Long {
        val step = (time - last) / 90L
        last = time
        due = if (due == 0L || step !in 0..1_000) now + aheadMs else due + step
        // Late: show it at once, and the ones after it as much later. That is won back bit by bit.
        if (due < now) due = now else if (due > now + 500) due = now + aheadMs else if (due > now + aheadMs) due -= 2 + maxOf(0, due - now - aheadMs - 100) / 8
        return due
    }
}

/** Headers for cameras that leave them out altogether: no colour subsampling, standard tables at [quality] percent. */
internal fun plainJpegHeader(width: Int, height: Int, quality: Int): ByteArray =
    jpegHeader(-1, width, height, quantTables(quality) ?: ByteArray(128) { 1 }, 0)

/** [type] as in RFC 2435; -1 = all colours in full. */
private fun jpegHeader(type: Int, width: Int, height: Int, quant: ByteArray, restart: Int): ByteArray = buildList {
    fun segment(marker: Int, body: List<Int>) { add(0xFF); add(marker); add((body.size + 2) shr 8); add((body.size + 2) and 0xFF); addAll(body) }
    fun table(from: Int) = quant.asList().subList(from, from + 64).map { it.toInt() and 0xFF }
    add(0xFF); add(0xD8)
    segment(0xDB, listOf(0) + table(0))
    // A single table serves brightness and colour.
    segment(0xDB, listOf(1) + table(if (quant.size >= 128) 64 else 0))
    if (restart > 0) segment(0xDD, listOf(restart shr 8, restart and 0xFF))
    segment(0xC0, listOf(8, height shr 8, height and 0xFF, width shr 8, width and 0xFF, 3, 1, when (type) { -1 -> 0x11; 0 -> 0x21; else -> 0x22 }, 0, 2, 0x11, 1, 3, 0x11, 1))
    HUFFMAN.forEach { segment(0xC4, it) }
    segment(0xDA, listOf(3, 1, 0x00, 2, 0x11, 3, 0x11, 0, 63, 0))
}.map(Int::toByte).toByteArray()
