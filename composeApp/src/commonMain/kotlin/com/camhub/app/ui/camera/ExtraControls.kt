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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.camhub.app.integration.camera.ExtraControl
import kotlin.math.roundToInt

/** The control for a setting the camera itself offers; switches and actions are buttons of the camera page's strip. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ExtraControlRow(c: ExtraControl, enabled: Boolean, arabic: Boolean, onSet: (key: String, value: Int) -> Unit) {
    when (c) {
        is ExtraControl.Choice -> FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            c.options.forEach { (value, text) -> FilterChip(selected = value == c.selected, enabled = enabled, onClick = { onSet(c.key, value) }, label = { Text(text) }) }
        }
        is ExtraControl.Slider -> Column {
            val label = if (arabic) c.labelAr else c.label
            // Follows the finger; sent once on release.
            var position by remember(c.value) { mutableStateOf(c.value.toFloat()) }
            Text("${position.roundToInt()}", style = MaterialTheme.typography.bodyMedium)
            Slider(
                position, { position = it }, Modifier.semantics { contentDescription = label }, enabled = enabled,
                valueRange = c.min.toFloat()..c.max.toFloat(), onValueChangeFinished = { onSet(c.key, position.roundToInt()) },
            )
        }
        is ExtraControl.Toggle, is ExtraControl.Action -> Unit
    }
}
