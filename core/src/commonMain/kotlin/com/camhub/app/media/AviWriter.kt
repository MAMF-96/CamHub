package com.camhub.app.media

import kotlin.math.roundToLong

/** Append-only byte storage: the AVI writer streams its `movi` chunks here and reads them back once in [AviMjpegWriter.finish]. */
interface AppendStore {
    val size: Long
    fun append(b: ByteArray, off: Int = 0, len: Int = b.size)
    /** Drops everything after the first [size] bytes. */
    fun truncate(size: Long)
    /** Calls [block] with the stored bytes, in order, a chunk at a time (`block(buffer, count)`). */
    fun readAll(block: (ByteArray, Int) -> Unit)
}

/** In-memory [AppendStore] (tests). */
class MemoryAppendStore(initial: Int = 64 * 1024) : AppendStore {
    private var buf = ByteArray(initial)
    private var len = 0
    override val size: Long get() = len.toLong()
    override fun append(b: ByteArray, off: Int, len: Int) {
        if (this.len + len > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, this.len + len))
        b.copyInto(buf, this.len, off, off + len)
        this.len += len
    }
    override fun truncate(size: Long) { len = size.toInt() }
    override fun readAll(block: (ByteArray, Int) -> Unit) { if (len > 0) block(buf, len) }
}

/**
 * Minimal AVI 1.0 (RIFF) muxer: one MJPEG video stream (`00dc` chunks = the camera's JPEG frames, untouched) and an
 * optional PCM stream (`01wb`, 16-bit mono, [audioSampleRate] Hz — the V720's A-law microphone decoded), plus the
 * `idx1` index. Frames are written to [movi] as they come; [finish] writes headers (frame rate measured from the frame
 * timestamps, size from the first JPEG's SOF marker), the stored `movi` list and the index to its sink.
 * Not thread-safe: feed it from one coroutine.
 */
class AviMjpegWriter(
    private val movi: AppendStore,
    private val withAudio: Boolean,
    private val audioSampleRate: Int = 8_000,
) {
    private var idxIds = IntArray(1024)
    private var idxOffsets = LongArray(1024)
    private var idxSizes = IntArray(1024)
    private var idxCount = 0

    var videoFrames = 0; private set
    private var audioBytes = 0L
    private var firstFrameMs = -1L
    private var lastFrameMs = -1L
    private var width = 0
    private var height = 0
    private var maxVideoChunk = 0
    private var maxAudioChunk = 0
    private var videoBytes = 0L

    /** Bytes written so far (≈ final file size minus headers and index). */
    val bytesWritten: Long get() = movi.size

    /** Recorded duration from the frame timestamps. */
    val durationMs: Long get() = if (videoFrames < 2) 0 else lastFrameMs - firstFrameMs

    fun addVideoFrame(jpeg: ByteArray, timestampMs: Long) {
        if (jpeg.isEmpty()) return
        if (videoFrames == 0) {
            jpegSize(jpeg)?.let { (w, h) -> width = w; height = h }
            firstFrameMs = timestampMs
        }
        lastFrameMs = maxOf(timestampMs, lastFrameMs)
        writeChunk(VIDEO_ID, jpeg)
        videoFrames++
        videoBytes += jpeg.size
        maxVideoChunk = maxOf(maxVideoChunk, jpeg.size)
    }

    /**
     * [timestampMs] = when the last sample was heard. Sound that went missing is replaced by silence, or everything
     * after the hole would be heard too early.
     */
    fun addAudio(pcm: ShortArray, timestampMs: Long? = null) {
        if (!withAudio || pcm.isEmpty() || videoFrames == 0) return // audio before the first frame would lead the picture
        if (timestampMs != null) {
            val missing = (timestampMs - firstFrameMs) * audioSampleRate / 1000 - audioBytes / 2 - pcm.size
            // Up to 0.3 s is only the network's jitter.
            if (missing > audioSampleRate * 3 / 10) repeat((missing / audioSampleRate).toInt() + 1) { i ->
                pcmChunk(ByteArray(2 * minOf(audioSampleRate.toLong(), missing - i * audioSampleRate).toInt()))
            }
        }
        val b = ByteArray(pcm.size * 2)
        for (i in pcm.indices) { val v = pcm[i].toInt(); b[2 * i] = v.toByte(); b[2 * i + 1] = (v shr 8).toByte() }
        pcmChunk(b)
    }

    private fun pcmChunk(b: ByteArray) {
        if (b.isEmpty()) return
        writeChunk(AUDIO_ID, b)
        audioBytes += b.size
        maxAudioChunk = maxOf(maxAudioChunk, b.size)
    }

    /** Measured video rate (frames per second), 1…60; 10 when fewer than two frames were recorded. */
    val fps: Double
        get() = if (videoFrames < 2 || lastFrameMs <= firstFrameMs) 10.0
        else ((videoFrames - 1) * 1000.0 / (lastFrameMs - firstFrameMs)).coerceIn(1.0, 60.0)

    private fun writeChunk(id: Int, data: ByteArray) {
        val offset = movi.size + 4 // idx1 offsets count from the `movi` FOURCC
        val h = ByteArray(8)
        putFourcc(h, 0, if (id == VIDEO_ID) "00dc" else "01wb")
        putLe32(h, 4, data.size.toLong())
        movi.append(h)
        movi.append(data)
        if (data.size % 2 == 1) movi.append(PAD)
        index(id, offset, data.size)
    }

    private fun index(id: Int, offset: Long, size: Int) {
        if (idxCount == idxIds.size) {
            idxIds = idxIds.copyOf(idxCount * 2); idxOffsets = idxOffsets.copyOf(idxCount * 2); idxSizes = idxSizes.copyOf(idxCount * 2)
        }
        idxIds[idxCount] = id; idxOffsets[idxCount] = offset; idxSizes[idxCount] = size
        idxCount++
    }

    /**
     * Continues a video-only [movi] an earlier writer left behind (the app was closed), as if its frames had come every
     * [frameMs]. Whatever follows the last whole frame (half a frame, the zeros a power cut leaves) is dropped.
     */
    fun resume(frameMs: Long) {
        if (movi.size == 0L) return
        val header = ByteArray(8)
        var got = 0          // header bytes read of the current chunk
        var left = 0L        // data + padding still to skip
        var size = 0
        var pos = 0L
        var good = 0L        // end of the last whole chunk
        var first = ByteArray(0); var firstLen = 0
        var broken = false
        movi.readAll { b, n ->
            var i = 0
            while (i < n && !broken) {
                if (got < 8) {
                    header[got++] = b[i++]; pos++
                    if (got == 8) {
                        size = (0..3).sumOf { (header[4 + it].toInt() and 0xFF) shl (8 * it) }
                        if (size <= 0 || header[0] != '0'.code.toByte() || header[2] != 'd'.code.toByte()) { broken = true; continue }
                        left = size + (size and 1).toLong()
                        if (videoFrames == 0) first = ByteArray(size.coerceIn(0, 1 shl 20))
                    }
                    continue
                }
                val take = minOf(left, (n - i).toLong()).toInt()
                if (videoFrames == 0) { val c = minOf(take, first.size - firstLen); b.copyInto(first, firstLen, i, i + c); firstLen += c }
                i += take; pos += take; left -= take
                if (left == 0L) { index(VIDEO_ID, good + 4, size); videoFrames++; videoBytes += size; maxVideoChunk = maxOf(maxVideoChunk, size); good = pos; got = 0 }
            }
        }
        if (good != movi.size) movi.truncate(good)
        if (videoFrames == 0) return
        jpegSize(first)?.let { (w, h) -> width = w; height = h }
        firstFrameMs = 0; lastFrameMs = (videoFrames - 1) * frameMs
    }

    /** Writes the complete AVI file to [out] (`out(buffer, offset, length)`). */
    fun finish(out: (ByteArray, Int, Int) -> Unit) {
        val fps = fps
        // A camera whose microphone stayed silent: no empty sound track, some players refuse it.
        val withAudio = audioBytes > 0
        val streams = if (withAudio) 2 else 1
        val strlVideo = 12 + (8 + 56) + (8 + 40)
        val strlAudio = 12 + (8 + 56) + (8 + 18)
        val hdrlSize = 4 + (8 + 56) + strlVideo + (if (withAudio) strlAudio else 0) // LIST payload
        val moviSize = 4 + movi.size // LIST payload: "movi" + chunks
        val idx1Size = 16L * idxCount
        val riffSize = 4 + (8 + hdrlSize) + (8 + moviSize) + (8 + idx1Size)
        val durationS = (durationMs.coerceAtLeast(1)) / 1000.0

        val h = Bytes()
        h.fourcc("RIFF"); h.u32(riffSize); h.fourcc("AVI ")
        h.fourcc("LIST"); h.u32(hdrlSize.toLong()); h.fourcc("hdrl")
        // avih: MainAVIHeader
        h.fourcc("avih"); h.u32(56)
        h.u32((1_000_000 / fps).roundToLong())                       // dwMicroSecPerFrame
        h.u32(((videoBytes + audioBytes) / durationS).roundToLong()) // dwMaxBytesPerSec (average)
        h.u32(0)                                                     // dwPaddingGranularity
        h.u32(AVIF_HASINDEX or AVIF_ISINTERLEAVED)                   // dwFlags
        h.u32(videoFrames.toLong())                                  // dwTotalFrames
        h.u32(0)                                                     // dwInitialFrames
        h.u32(streams.toLong())                                      // dwStreams
        h.u32(maxOf(maxVideoChunk, maxAudioChunk).toLong() + 8)      // dwSuggestedBufferSize
        h.u32(width.toLong()); h.u32(height.toLong())
        repeat(4) { h.u32(0) }
        // video stream
        h.fourcc("LIST"); h.u32((strlVideo - 8).toLong()); h.fourcc("strl")
        h.fourcc("strh"); h.u32(56)
        h.fourcc("vids"); h.fourcc("MJPG")
        h.u32(0); h.u16(0); h.u16(0); h.u32(0)                       // flags, priority, language, initial frames
        h.u32(1000); h.u32((fps * 1000).roundToLong())               // dwScale, dwRate → fps = rate / scale
        h.u32(0); h.u32(videoFrames.toLong())                        // dwStart, dwLength
        h.u32(maxVideoChunk.toLong()); h.u32(0xFFFFFFFFL); h.u32(0)  // suggested buffer, quality (-1), sample size
        h.u16(0); h.u16(0); h.u16(width); h.u16(height)              // rcFrame
        h.fourcc("strf"); h.u32(40)                                  // BITMAPINFOHEADER
        h.u32(40); h.u32(width.toLong()); h.u32(height.toLong()); h.u16(1); h.u16(24)
        h.fourcc("MJPG"); h.u32(width.toLong() * height * 3); h.u32(0); h.u32(0); h.u32(0); h.u32(0)
        if (withAudio) {
            h.fourcc("LIST"); h.u32((strlAudio - 8).toLong()); h.fourcc("strl")
            h.fourcc("strh"); h.u32(56)
            h.fourcc("auds"); h.u32(0)
            h.u32(0); h.u16(0); h.u16(0); h.u32(0)
            h.u32(BLOCK_ALIGN.toLong()); h.u32(audioSampleRate.toLong() * BLOCK_ALIGN) // scale = block align, rate = bytes/s
            h.u32(0); h.u32(audioBytes / BLOCK_ALIGN)                  // length in samples
            h.u32(maxAudioChunk.toLong()); h.u32(0xFFFFFFFFL); h.u32(BLOCK_ALIGN.toLong())
            h.u16(0); h.u16(0); h.u16(0); h.u16(0)
            h.fourcc("strf"); h.u32(18)                              // WAVEFORMATEX
            h.u16(1); h.u16(1); h.u32(audioSampleRate.toLong()); h.u32(audioSampleRate.toLong() * BLOCK_ALIGN)
            h.u16(BLOCK_ALIGN); h.u16(16); h.u16(0)
        }
        h.fourcc("LIST"); h.u32(moviSize); h.fourcc("movi")
        out(h.buf, 0, h.len)
        movi.readAll { b, n -> out(b, 0, n) }

        val idx = Bytes(8 + 16 * idxCount)
        idx.fourcc("idx1"); idx.u32(idx1Size)
        for (i in 0 until idxCount) {
            idx.fourcc(if (idxIds[i] == VIDEO_ID) "00dc" else "01wb")
            idx.u32(AVIIF_KEYFRAME); idx.u32(idxOffsets[i]); idx.u32(idxSizes[i].toLong())
        }
        out(idx.buf, 0, idx.len)
    }

    private class Bytes(initial: Int = 512) {
        var buf = ByteArray(initial); var len = 0
        private fun room(n: Int) { if (len + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + n)) }
        fun fourcc(s: String) { room(4); putFourcc(buf, len, s); len += 4 }
        fun u32(v: Long) { room(4); putLe32(buf, len, v); len += 4 }
        fun u16(v: Int) { room(2); buf[len] = v.toByte(); buf[len + 1] = (v shr 8).toByte(); len += 2 }
    }

    companion object {
        private const val VIDEO_ID = 0
        private const val AUDIO_ID = 1
        private const val BLOCK_ALIGN = 2
        private const val AVIF_HASINDEX = 0x10L
        private const val AVIF_ISINTERLEAVED = 0x100L
        private const val AVIIF_KEYFRAME = 0x10L
        private val PAD = ByteArray(1)
        /** AVI 1.0 offsets are 32-bit and players dislike RIFF files over 1 GB: callers should stop before this. */
        const val MAX_BYTES = 1_000_000_000L
    }
}

/** Width × height from a JPEG's SOFn marker, or null. */
fun jpegSize(b: ByteArray): Pair<Int, Int>? {
    if (b.size < 4 || b[0] != 0xFF.toByte() || b[1] != 0xD8.toByte()) return null
    var i = 2
    while (i + 9 < b.size) {
        if (b[i] != 0xFF.toByte()) { i++; continue }
        val m = b[i + 1].toInt() and 0xFF
        if (m == 0xFF) { i++; continue }
        if (m == 0xD8 || m == 0x01 || m in 0xD0..0xD7) { i += 2; continue }
        val len = ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)
        if (m in 0xC0..0xCF && m != 0xC4 && m != 0xC8 && m != 0xCC) {
            val h = ((b[i + 5].toInt() and 0xFF) shl 8) or (b[i + 6].toInt() and 0xFF)
            val w = ((b[i + 7].toInt() and 0xFF) shl 8) or (b[i + 8].toInt() and 0xFF)
            return if (w > 0 && h > 0) w to h else null
        }
        if (m == 0xDA || len < 2) return null
        i += 2 + len
    }
    return null
}

private fun putFourcc(b: ByteArray, o: Int, s: String) { for (k in 0 until 4) b[o + k] = s[k].code.toByte() }

private fun putLe32(b: ByteArray, o: Int, v: Long) {
    b[o] = (v and 0xFF).toByte(); b[o + 1] = ((v shr 8) and 0xFF).toByte()
    b[o + 2] = ((v shr 16) and 0xFF).toByte(); b[o + 3] = ((v shr 24) and 0xFF).toByte()
}
