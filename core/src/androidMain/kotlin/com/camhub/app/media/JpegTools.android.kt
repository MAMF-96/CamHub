package com.camhub.app.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import com.camhub.app.model.PictureLook
import java.io.ByteArrayOutputStream

actual object JpegTools {
    actual fun luma(jpeg: ByteArray, w: Int, h: Int): ByteArray? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        // Decoding small is what makes looking at every camera several times a second affordable.
        opts.inSampleSize = Integer.highestOneBit(minOf(opts.outWidth / w, opts.outHeight / h).coerceAtLeast(1))
        opts.inJustDecodeBounds = false
        val full = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: return null
        val small = Bitmap.createScaledBitmap(full, w, h, true)
        val px = IntArray(w * h).also { small.getPixels(it, 0, w, 0, 0, w, h) }
        if (small !== full) small.recycle()
        full.recycle()
        return ByteArray(px.size) { i -> val p = px[i]; ((Color.red(p) * 77 + Color.green(p) * 150 + Color.blue(p) * 29) shr 8).toByte() }
    }

    actual fun draw(jpeg: ByteArray, text: String?, look: PictureLook): ByteArray {
        val raw = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inMutable = true }) ?: return jpeg
        val b = if (look.plain) raw else {
            val m = Matrix().apply { postRotate(look.turn.toFloat()); if (look.mirror) postScale(-1f, 1f) }
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, false).also { raw.recycle() }
        }
        if (text != null) write(b, text)
        val out = ByteArrayOutputStream(jpeg.size + 4096)
        b.compress(Bitmap.CompressFormat.JPEG, 85, out)
        b.recycle()
        return out.toByteArray()
    }

    private fun write(b: Bitmap, text: String) {
        val size = (b.height / 24f).coerceAtLeast(10f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size; typeface = Typeface.MONOSPACE; color = Color.argb(140, 0, 0, 0) }
        val pad = size / 3
        Canvas(b).apply {
            drawRect(0f, b.height - size - 2 * pad, paint.measureText(text) + 2 * pad, b.height.toFloat(), paint)
            drawText(text, pad, b.height - pad - paint.descent() / 2, paint.apply { color = Color.WHITE })
        }
    }
}
