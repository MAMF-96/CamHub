package com.camhub.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.camhub.app.ui.theme.HomeColors
import com.camhub.app.ui.theme.LocalGlass
import kotlin.math.max

/**
 * The reference design's `glass-surface` card: translucent slate panel (#0E1422 @ 68%), 1px white/10 hairline,
 * rounded-2xl. [strong] is `glass-surface-strong` (88%).
 */
@Composable
fun GlassPanel(
    modifier: Modifier = Modifier,
    strong: Boolean = false,
    contentPadding: Dp = 16.dp,
    /** Dialogs float over busy content: use a near-opaque surface for legibility. */
    opaque: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    val glass = LocalGlass.current
    val shape = RoundedCornerShape(16.dp)
    val fill = when {
        opaque -> MaterialTheme.colorScheme.surface.copy(alpha = 0.98f)
        strong -> glass.fillStrong
        else -> glass.fill
    }
    Box(
        modifier
            .clip(shape)
            .background(fill)
            .border(1.dp, if (strong || opaque) glass.borderStrong else glass.border, shape)
            .padding(contentPadding),
        content = content,
    )
}

/** Slate gradient backdrop with two faint coloured glows that the glass panels sit on. */
@Composable
fun AmbientBackground(content: @Composable BoxScope.() -> Unit) {
    val glass = LocalGlass.current
    Box(Modifier.fillMaxSize().background(glass.background)) {
        Box(
            Modifier.fillMaxSize().drawBehind {
                drawRect(
                    Brush.radialGradient(
                        listOf(HomeColors.Violet.copy(alpha = 0.10f), Color.Transparent),
                        center = Offset(size.width, size.height), radius = max(size.width, size.height) * 0.6f,
                    )
                )
                drawRect(
                    Brush.radialGradient(
                        listOf(HomeColors.Cyan.copy(alpha = 0.05f), Color.Transparent),
                        center = Offset(size.width * 0.35f, 0f), radius = max(size.width, size.height) * 0.5f,
                    )
                )
            }
        )
        content()
    }
}
