package com.camhub.app.ui.camera

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize

private const val MAX_ZOOM = 5f

/** Digital zoom: pinch, or double-tap / double-click; drag to pan. At 1x drags pass through, so the page still scrolls. */
@Composable
fun Modifier.zoomable(key: Any): Modifier {
    var scale by remember(key) { mutableFloatStateOf(1f) }
    var offset by remember(key) { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    fun zoom(to: Float, pan: Offset) {
        val next = to.coerceIn(1f, MAX_ZOOM)
        val moved = offset * (next / scale) + pan
        val maxX = size.width * (next - 1) / 2; val maxY = size.height * (next - 1) / 2
        offset = Offset(moved.x.coerceIn(-maxX, maxX), moved.y.coerceIn(-maxY, maxY))
        scale = next
    }
    val state = rememberTransformableState { zoomChange, pan, _ -> zoom(scale * zoomChange, pan) }
    return this.onSizeChanged { size = it }.clipToBounds()
        .pointerInput(key) { detectTapGestures(onDoubleTap = { zoom(if (scale > 1f) 1f else 2.5f, Offset.Zero) }) }
        .transformable(state, canPan = { scale > 1f })
        .graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y }
}
