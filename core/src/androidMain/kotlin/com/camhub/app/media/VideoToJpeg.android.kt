package com.camhub.app.media

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.io.ByteArrayOutputStream

/** 12 pictures a second at most: compressing each one costs far more than decoding it. */
private const val PICTURE_GAP_MS = 80
private const val MAX_WIDTH = 1920
private const val MAX_INPUT = 4 * 1024 * 1024

actual fun videoToJpeg(h265: Boolean, width: Int, height: Int): VideoToJpeg = CodecToJpeg(h265, width, height)

private class CodecToJpeg(h265: Boolean, width: Int, height: Int) : VideoToJpeg {
    private val codec: MediaCodec
    private val info = MediaCodec.BufferInfo()
    private var pts = 0L
    private var lastPicture = 0L

    init {
        val mime = if (h265) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        codec = MediaCodec.createDecoderByType(mime)
        try {
            codec.configure(MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT)
            }, null, null, 0)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw IllegalStateException("This phone can't play the camera's video format (${if (h265) "H.265" else "H.264"})", e)
        }
    }

    override fun feed(unit: ByteArray): List<ByteArray>? {
        val out = mutableListOf<ByteArray>()
        val until = System.nanoTime() + 500_000_000
        while (true) {
            drain(out)
            val i = codec.dequeueInputBuffer(10_000)
            if (i >= 0) {
                val buf = codec.getInputBuffer(i)!!
                val fits = unit.size <= buf.capacity()
                if (fits) { buf.clear(); buf.put(unit) }
                codec.queueInputBuffer(i, 0, if (fits) unit.size else 0, pts, 0)
                pts += 40_000
                if (!fits) return null
                break
            }
            if (System.nanoTime() > until) return null
        }
        drain(out)
        return out
    }

    private fun drain(out: MutableList<ByteArray>) {
        while (true) {
            val i = codec.dequeueOutputBuffer(info, 0)
            if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (i < 0) continue
            try {
                val now = System.nanoTime() / 1_000_000
                if (info.size > 0 && now - lastPicture >= PICTURE_GAP_MS) codec.getOutputImage(i)?.use { out += toJpeg(it); lastPicture = now }
            } finally {
                codec.releaseOutputBuffer(i, false)
            }
        }
    }

    /** Leaves out pixels of pictures wider than Full HD. */
    private fun toJpeg(image: Image): ByteArray {
        val crop = image.cropRect
        val step = (crop.width() + MAX_WIDTH - 1) / MAX_WIDTH
        val w = crop.width() / step / 2 * 2
        val h = crop.height() / step / 2 * 2
        val nv21 = ByteArray(w * h * 3 / 2)
        fun plane(index: Int, sub: Int, start: Int, outStep: Int) {
            val p = image.planes[index]
            val buf = p.buffer
            val row = ByteArray(p.rowStride)
            val base = buf.position()
            for (y in 0 until h / sub) {
                buf.position(base + (crop.top / sub + y * step) * p.rowStride)
                buf.get(row, 0, minOf(row.size, buf.remaining()))
                var from = crop.left / sub * p.pixelStride
                var to = start + y * (w / sub) * outStep
                repeat(w / sub) { nv21[to] = row[from]; from += step * p.pixelStride; to += outStep }
            }
        }
        plane(0, 1, 0, 1)
        plane(2, 2, w * h, 2)
        plane(1, 2, w * h + 1, 2)
        return ByteArrayOutputStream(w * h / 6).also { YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), 80, it) }.toByteArray()
    }

    override fun close() {
        runCatching { codec.stop() }
        codec.release()
    }
}
