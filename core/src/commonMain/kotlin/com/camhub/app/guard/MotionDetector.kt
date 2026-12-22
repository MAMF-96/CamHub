package com.camhub.app.guard

import kotlin.math.abs

/**
 * Finds movement in small brightness pictures ([W]×[H]) by comparing each with a slowly learnt background. A change of
 * the overall brightness (auto exposure, clouds) is subtracted; a change of nearly everything (light switched on,
 * night mode) is learnt at once instead of reported. Two moving pictures in a row are needed, so one bad frame is not motion.
 */
class MotionDetector {
    private var background: FloatArray? = null
    private var movingInARow = 0

    /** [sensitivity] 1 (big movements only) … 3 (small ones too). */
    fun accept(luma: ByteArray, sensitivity: Int): Boolean {
        val now = FloatArray(luma.size) { (luma[it].toInt() and 0xFF).toFloat() }
        val bg = background ?: run { background = now; return false }
        val shift = now.average().toFloat() - bg.average().toFloat()
        val threshold = when (sensitivity) { 1 -> 32f; 2 -> 24f; else -> 16f }
        val changed = now.indices.count { abs(now[it] - bg[it] - shift) > threshold } / now.size.toFloat()
        if (changed > 0.7f) { background = now; movingInARow = 0; return false }
        for (i in bg.indices) bg[i] += (now[i] - bg[i]) * 0.1f
        movingInARow = if (changed > when (sensitivity) { 1 -> 0.04f; 2 -> 0.015f; else -> 0.005f }) movingInARow + 1 else 0
        return movingInARow >= 2
    }

    companion object { const val W = 64; const val H = 36 }
}
