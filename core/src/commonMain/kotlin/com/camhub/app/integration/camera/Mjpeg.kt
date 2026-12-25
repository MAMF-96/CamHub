package com.camhub.app.integration.camera

import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.encodeURLParameter

/**
 * Incremental MJPEG frame splitter. Works for `multipart/x-mixed-replace` streams whatever the
 * boundary is (and for boundary-less raw MJPEG).
 *
 * A frame starts at a JPEG SOI (`FFD8`). Where it ends is decided, in order of preference, by:
 *  1. the part's `Content-Length` header (found just before the SOI), if the bytes at that offset end in `FFD9`;
 *  2. otherwise walking the JPEG structure: marker segments are skipped by their length (so an
 *     EXIF/APPn-embedded thumbnail, which has its own `FFD8 … FFD9`, is never mistaken for the frame
 *     end) until SOS, then the entropy-coded data is scanned for the real EOI. Inside entropy data
 *     `FF00` is a stuffed byte and `FFD0`–`FFD7` are restart markers; both are skipped.
 */
class MjpegFrameExtractor(private val maxFrameBytes: Int = 8 * 1024 * 1024) {
    private var buf = ByteArray(64 * 1024)
    private var len = 0
    /** Position of the current frame's SOI in [buf], or -1 while still looking for one. */
    private var start = -1
    /** Where to resume scanning (SOI search, or the structure walk inside a frame). */
    private var scan = 0
    /** True once the walk is past SOS, i.e. inside entropy-coded data. */
    private var inEntropy = false
    /** `Content-Length` of the current part, or 0 if it had none. */
    private var declared = 0

    /** Appends [count] bytes of [chunk] and returns every frame completed by them, oldest first. */
    fun feed(chunk: ByteArray, count: Int = chunk.size): List<ByteArray> {
        if (count <= 0) return emptyList()
        ensure(len + count)
        chunk.copyInto(buf, len, 0, count)
        len += count
        val frames = mutableListOf<ByteArray>()
        while (true) {
            if (start < 0) {
                val soi = indexOf(0xD8, scan)
                if (soi < 0) {
                    // Keep a little context: a part's Content-Length header may arrive before its SOI.
                    val keep = minOf(len, HEADER_LOOKBACK)
                    if (keep < len) { buf.copyInto(buf, 0, len - keep, len); scan = (scan - (len - keep)).coerceAtLeast(0); len = keep }
                    break
                }
                start = soi; declared = contentLengthBefore(soi).takeIf { it in 4..maxFrameBytes } ?: 0; scan = soi + 2; inEntropy = false
            }
            var end = -1
            if (declared > 0) {
                val want = start + declared
                if (len >= want) {
                    if (buf[want - 2] == FF && buf[want - 1] == 0xD9.toByte()) end = want else declared = 0
                } else if (len - start <= maxFrameBytes) {
                    compact(); break // wait for the rest of the declared frame
                }
            }
            if (end < 0 && declared == 0) end = walk()
            if (end == RESYNC) { scan = start + 2; start = -1; continue }
            if (end < 0) {
                compact()
                if (len > maxFrameBytes) { len = 0; start = -1; scan = 0 }
                break
            }
            frames += buf.copyOfRange(start, end)
            buf.copyInto(buf, 0, end, len)
            len -= end; start = -1; scan = 0; declared = 0
        }
        return frames
    }

    /**
     * Continues the structure walk of the current frame from [scan]. Returns the exclusive end of the
     * frame, -1 when more bytes are needed, or [RESYNC] when the data is not valid JPEG structure.
     */
    private fun walk(): Int {
        var i = scan
        while (true) {
            if (inEntropy) {
                while (i < len - 1) {
                    if (buf[i] != FF) { i++; continue }
                    val n = buf[i + 1].toInt() and 0xFF
                    when {
                        n == 0x00 || n in 0xD0..0xD7 -> i += 2
                        n == 0xFF -> i++ // fill byte before a marker
                        n == 0xD9 -> { scan = i + 2; return i + 2 }
                        else -> { inEntropy = false; break } // another marker (DHT, SOS of next scan…): back to segments
                    }
                }
                if (inEntropy) { scan = i; return -1 }
            }
            // Marker segment at i.
            if (i + 1 >= len) { scan = i; return -1 }
            if (buf[i] != FF) return RESYNC
            val m = buf[i + 1].toInt() and 0xFF
            when {
                m == 0xFF -> { i++; continue }
                m == 0xD9 -> { scan = i + 2; return i + 2 }
                m == 0xD8 || m == 0x01 || m in 0xD0..0xD7 -> { i += 2; continue } // standalone markers
                m == 0x00 -> return RESYNC
            }
            if (i + 3 >= len) { scan = i; return -1 }
            val segLen = ((buf[i + 2].toInt() and 0xFF) shl 8) or (buf[i + 3].toInt() and 0xFF)
            if (segLen < 2) return RESYNC
            i += 2 + segLen
            if (m == 0xDA) inEntropy = true
            if (i > start + maxFrameBytes) return RESYNC
            if (i > len) { scan = i; return -1 }
        }
    }

    /** Value of the last `Content-Length` header within [HEADER_LOOKBACK] bytes before [soi] (0 if none). */
    private fun contentLengthBefore(soi: Int): Int {
        val from = (soi - HEADER_LOOKBACK).coerceAtLeast(0)
        val text = buildString { for (k in from until soi) append((buf[k].toInt() and 0x7F).toChar()) }
        return Regex("""content-length:\s*(\d+)""", RegexOption.IGNORE_CASE).findAll(text).lastOrNull()
            ?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    /** Index of the `FF <marker>` pair starting at or after [from], or -1. */
    private fun indexOf(marker: Int, from: Int): Int {
        var i = from.coerceAtLeast(0)
        val m = marker.toByte()
        while (i < len - 1) {
            if (buf[i] == FF && buf[i + 1] == m) return i
            i++
        }
        // Resume one byte back next time so a pair split across chunks is still found.
        scan = (len - 1).coerceAtLeast(from.coerceAtLeast(0))
        return -1
    }

    private fun compact() {
        if (start <= 0) return
        buf.copyInto(buf, 0, start, len)
        len -= start; scan -= start; start = 0
    }

    private fun ensure(size: Int) {
        if (size <= buf.size) return
        var n = buf.size
        while (n < size) n *= 2
        buf = buf.copyOf(n)
    }

    private companion object {
        const val FF = 0xFF.toByte()
        const val RESYNC = -2
        const val HEADER_LOOKBACK = 512
    }
}

/** `boundary` parameter of a `multipart/x-mixed-replace; boundary=…` content type (without leading `--`). */
fun multipartBoundary(contentType: String?): String? =
    contentType?.let { Regex("""boundary\s*=\s*"?([^";]+)"?""", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)?.trim()?.removePrefix("--") }

fun isJpeg(bytes: ByteArray): Boolean = bytes.size > 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()

/** Width from a JPEG's frame header, or null when there is none. */
fun jpegWidth(b: ByteArray): Int? {
    if (!isJpeg(b)) return null
    fun byte(i: Int) = b[i].toInt() and 0xFF
    var i = 2
    while (i + 8 < b.size && byte(i) == 0xFF) {
        val marker = byte(i + 1)
        if (marker == 0xFF) { i++; continue }
        // SOF0..SOF15 except the table markers sharing that range.
        if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) return byte(i + 7) * 256 + byte(i + 8)
        i += 2 + byte(i + 2) * 256 + byte(i + 3)
    }
    return null
}

/** A URL with its `user:pass@` userinfo split off, so HTTP clients can send Basic auth instead. */
data class CredentialedUrl(val url: String, val username: String?, val password: String?)

fun splitCredentials(url: String): CredentialedUrl {
    val parsed = runCatching { Url(url) }.getOrNull() ?: return CredentialedUrl(url, null, null)
    val user = parsed.user?.ifEmpty { null } ?: return CredentialedUrl(url, null, null)
    val clean = URLBuilder(parsed).apply { this.user = null; this.password = null }.buildString()
    return CredentialedUrl(clean, user, parsed.password ?: "")
}

/**
 * Inserts `user:pass@` into [url] (any scheme) unless it already carries credentials or [username] is blank.
 * With [onlyHost] set, credentials are added only when the URL's host equals it, so a camera that
 * advertises a URL on some other host (ONVIF `GetStreamUri`, redirects…) never receives them.
 */
fun withCredentials(url: String, username: String, password: String, onlyHost: String? = null): String {
    if (username.isBlank()) return url
    val scheme = url.substringBefore("://", missingDelimiterValue = "")
    if (scheme.isEmpty()) return url
    if (onlyHost != null && !hostPortOf(url)?.first.equals(onlyHost, ignoreCase = true)) return url
    val rest = url.substringAfter("://")
    if (rest.substringBefore('/').contains('@')) return url
    return "$scheme://${username.encodeURLParameter()}:${password.encodeURLParameter()}@$rest"
}

/** Same URL without credentials — safe to show on screen. Some recorders want them in the path, see [RecorderPaths]. */
fun redactCredentials(url: String): String =
    Regex("""(user|password)=.*?(?=[&_](?:password|channel)=|$)""").replace(Regex("""^(\w+://)[^@/]*@""").replace(url, "$1"), "$1=***")
