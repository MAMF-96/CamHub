package com.camhub.app.ui.camera

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.camhub.app.model.PictureLook
import kotlin.math.roundToInt

/** How the pictures below are turned and mirrored. */
val LocalPictureLook = compositionLocalOf { PictureLook() }

/** Draws [image] turned: its size is the turned one, so fitting and cropping work as for any picture. */
internal class LookPainter(private val image: ImageBitmap, private val look: PictureLook) : Painter() {
    private var filter: ColorFilter? = null
    override val intrinsicSize = if (look.sideways) Size(image.height.toFloat(), image.width.toFloat()) else Size(image.width.toFloat(), image.height.toFloat())
    override fun applyColorFilter(colorFilter: ColorFilter?): Boolean { filter = colorFilter; return true }
    override fun DrawScope.onDraw() {
        val (w, h) = if (look.sideways) size.height to size.width else size.width to size.height
        // The last one called is applied to the picture first: turned, then mirrored.
        withTransform({ if (look.mirror) scale(-1f, 1f, center); rotate(look.turn.toFloat(), center) }) {
            drawImage(
                image, dstOffset = IntOffset((center.x - w / 2).roundToInt(), (center.y - h / 2).roundToInt()),
                dstSize = IntSize(w.roundToInt(), h.roundToInt()), colorFilter = filter,
            )
        }
    }
}

/** The same for a platform video view. */
internal fun Modifier.look(look: PictureLook): Modifier = if (look.plain) this else this
    .graphicsLayer { scaleX = if (look.mirror) -1f else 1f }
    .layout { m, c ->
        val p = m.measure(if (look.sideways) Constraints(c.minHeight, c.maxHeight, c.minWidth, c.maxWidth) else c)
        val (w, h) = if (look.sideways) p.height to p.width else p.width to p.height
        layout(w, h) { p.place((w - p.width) / 2, (h - p.height) / 2) }
    }
    .graphicsLayer { rotationZ = look.turn.toFloat() }
