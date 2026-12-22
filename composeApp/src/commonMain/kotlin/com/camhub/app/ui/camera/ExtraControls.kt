package com.camhub.app.ui.camera

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.camhub.app.integration.camera.CameraExtras
import com.camhub.app.integration.camera.ExtraCamera
import com.camhub.app.integration.camera.ExtraControl
import com.camhub.app.integration.camera.runCatchingCancellable
import com.camhub.app.ui.components.FilledTonalButton
import com.camhub.app.ui.components.Switch
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/** Settings the camera itself offers (light, resolution, torch…); shows nothing when there are none. */
@Composable
fun ExtraControls(deviceId: String, enabled: Boolean, arabic: Boolean, onNotice: (CaptureNotice) -> Unit) {
    key(deviceId) {
        val camera by remember { CameraExtras.observe(deviceId) }.collectAsState(CameraExtras.get(deviceId))
        camera?.let { ExtraPanel(it, enabled, arabic, onNotice) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExtraPanel(camera: ExtraCamera, enabled: Boolean, arabic: Boolean, onNotice: (CaptureNotice) -> Unit) {
    val controls by camera.controls.collectAsState()
    val scope = rememberCoroutineScope()
    if (controls.isEmpty()) return

    fun run(en: String, ar: String, block: suspend () -> Unit) {
        scope.launch {
            runCatchingCancellable { block() }.onFailure { onNotice(CaptureNotice((if (arabic) "$ar: " else "$en: ") + (it.message ?: ""), isError = true)) }
        }
    }
    fun set(key: String, value: Int = 1) = run("Camera didn't change the setting", "لم تغيّر الكاميرا الإعداد") { camera.set(key, value) }
    LaunchedEffect(camera) { run("Couldn't read the camera's settings", "تعذّرت قراءة إعدادات الكاميرا") { camera.refresh() } }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(if (arabic) "إعدادات الكاميرا" else "Camera settings", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        controls.forEach { c ->
            val label = if (arabic) c.labelAr else c.label
            when (c) {
                is ExtraControl.Toggle -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Switch(c.on, { set(c.key, if (it) 1 else 0) }, Modifier.semantics { contentDescription = label }, enabled = enabled)
                }
                is ExtraControl.Choice -> Column {
                    Text(label, style = MaterialTheme.typography.bodyMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        c.options.forEach { (value, text) -> FilterChip(selected = value == c.selected, enabled = enabled, onClick = { set(c.key, value) }, label = { Text(text) }) }
                    }
                }
                is ExtraControl.Slider -> Column {
                    // Follows the finger; sent once on release.
                    var position by remember(c.value) { mutableStateOf(c.value.toFloat()) }
                    Text("$label: ${position.roundToInt()}", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        position, { position = it }, Modifier.semantics { contentDescription = label }, enabled = enabled,
                        valueRange = c.min.toFloat()..c.max.toFloat(), onValueChangeFinished = { set(c.key, position.roundToInt()) },
                    )
                }
                is ExtraControl.Action -> Unit
            }
        }
        val actions = controls.filterIsInstance<ExtraControl.Action>()
        if (actions.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            actions.forEach { a -> FilledTonalButton(enabled = enabled, onClick = { set(a.key) }) { Text(if (arabic) a.labelAr else a.label) } }
        }
    }
}
