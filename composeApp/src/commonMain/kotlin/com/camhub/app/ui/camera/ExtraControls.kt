package com.camhub.app.ui.camera

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.camhub.app.integration.camera.ExtraControl
import com.camhub.app.ui.components.SwitchRow
import kotlin.math.roundToInt

/** The control for a setting the camera itself offers, waiting while it is [busy] with it; actions are buttons of their own. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ExtraControlRow(c: ExtraControl, online: Boolean, busy: Boolean, arabic: Boolean, onSet: (key: String, value: Int) -> Unit) {
    val label = if (arabic) c.labelAr else c.label
    val enabled = online && !busy
    val wait = if (!busy) "" else if (arabic) "جارٍ التطبيق…" else "Applying…"
    @Composable
    fun Title(value: String) = Text(listOf(label, value, wait).filter { it.isNotEmpty() }.joinToString(" · "), style = MaterialTheme.typography.bodyMedium)
    when (c) {
        is ExtraControl.Toggle -> SwitchRow(label, wait, c.on, enabled) { onSet(c.key, if (it) 1 else 0) }
        is ExtraControl.Choice -> Column {
            Title("")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                c.options.forEach { (value, text) -> FilterChip(selected = value == c.selected, enabled = enabled, onClick = { onSet(c.key, value) }, label = { Text(text) }) }
            }
        }
        is ExtraControl.Slider -> Column {
            // Follows the finger; sent once on release.
            var position by remember(c.value) { mutableStateOf(c.value.toFloat()) }
            Title("${position.roundToInt()}")
            Slider(
                position, { position = it }, Modifier.semantics { contentDescription = label }, enabled = enabled,
                valueRange = c.min.toFloat()..c.max.toFloat(), onValueChangeFinished = { onSet(c.key, position.roundToInt()) },
            )
        }
        is ExtraControl.Action -> Unit
    }
}
