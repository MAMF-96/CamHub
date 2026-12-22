package com.camhub.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import com.camhub.app.ui.camera.zoomable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A 40px red square centred in a 200px picture: how much red is visible tells the zoom, where it is tells the pan. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
class ZoomTest {
    private fun ComposeUiTest.redRow(): List<Int> =
        onNodeWithTag("pic").picture().asImageBitmap().toPixelMap().let { m -> (0 until m.width).filter { m[it, m.height / 2].let { c -> c.red > 0.8f && c.green < 0.2f } } }

    private fun ComposeUiTest.picture() = setContent {
        Box(Modifier.testTag("pic").size(200.dp)) {
            Box(Modifier.fillMaxSize().zoomable("k").background(Color.White), Alignment.Center) { Box(Modifier.size(40.dp).background(Color.Red)) }
        }
    }

    @Test fun doubleTapZoomsDragPansAndDoubleTapResets() = runComposeUiTest {
        picture()
        assertEquals(40, redRow().size)
        onNodeWithTag("pic").performTouchInput { doubleClick() }; waitForIdle()
        assertTrue(redRow().size in 98..102, "2.5x: ${redRow().size}")
        val before = redRow().first()
        onNodeWithTag("pic").performTouchInput { swipe(Offset(150f, 100f), Offset(100f, 100f)) }; waitForIdle()
        assertTrue(redRow().first() < before, "dragging left moves the picture left")
        onNodeWithTag("pic").performTouchInput { doubleClick() }; waitForIdle()
        assertEquals(80, redRow().first()); assertEquals(40, redRow().size)
    }

    @Test fun pinchIsLimitedToFiveTimes() = runComposeUiTest {
        picture()
        repeat(4) { onNodeWithTag("pic").performTouchInput { pinch(Offset(90f, 100f), Offset(10f, 100f), Offset(110f, 100f), Offset(190f, 100f)) }; waitForIdle() }
        assertEquals(200, redRow().size, "5x of 40px fills the picture exactly")
    }
}
