package com.camhub.app.ui.camera

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.camhub.app.integration.camera.ExtraControl
import kotlin.math.roundToInt

/** One line for a value of the camera's own, waiting while it is [busy] with it; switches and actions are tiles of the page. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ExtraControlRow(c: ExtraControl, online: Boolean, busy: Boolean, arabic: Boolean, onSet: (key: String, value: Int) -> Unit) {
    val label = if (arabic) c.labelAr else c.label
    val enabled = online && !busy
    val wait = if (!busy) "" else if (arabic) "جارٍ التطبيق…" else "Applying…"
    @Composable
    fun Title(value: String) = Text(listOf(label, value, wait).filter { it.isNotEmpty() }.joinToString(" · "), style = MaterialTheme.typography.bodyMedium)
    when (c) {
        is ExtraControl.Choice -> FlowRow(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
            // The choices go below the name when they do not fit beside it.
            Title("")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                c.options.forEach { (value, text) -> FilterChip(selected = value == c.selected, enabled = enabled, onClick = { onSet(c.key, value) }, label = { Text(text) }) }
            }
        }
        is ExtraControl.Slider -> Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            // Follows the finger; sent once on release.
            var position by remember(c.value) { mutableStateOf(c.value.toFloat()) }
            Box(Modifier.weight(0.4f).clearAndSetSemantics { }) { Title("${position.roundToInt()}") }
            Slider(
                position, { position = it }, Modifier.weight(0.6f).semantics { contentDescription = label; stateDescription = "${position.roundToInt()} $wait" }, enabled = enabled,
                valueRange = c.min.toFloat()..c.max.toFloat(), onValueChangeFinished = { onSet(c.key, position.roundToInt()) },
            )
        }
        is ExtraControl.Toggle, is ExtraControl.Action -> Unit
    }
}
