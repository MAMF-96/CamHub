package com.camhub.app.ui.camera

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.unit.dp
import com.camhub.app.integration.camera.OnvifPreset
import com.camhub.app.integration.camera.OnvifPtz
import com.camhub.app.integration.camera.PtzCameras
import com.camhub.app.integration.camera.runCatchingCancellable
import com.camhub.app.integration.camera.v720.V720Commands
import com.camhub.app.ui.components.GlassPanel
import com.camhub.app.ui.components.TextButton
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

private const val PAN_TILT_SPEED = 0.5f
private const val ZOOM_SPEED = 0.5f
private const val PRESET_NAME_MAX = 64 // ONVIF's limit for a preset name

/** Pan / tilt / zoom and saved positions of an ONVIF camera; shows nothing for cameras without PTZ. */
@Composable
fun PtzControls(deviceId: String, enabled: Boolean, arabic: Boolean, onNotice: (CaptureNotice) -> Unit) {
    // Keyed: the hold buttons capture their callbacks, which must never point at another camera.
    key(deviceId) {
        val ptz by remember { PtzCameras.observe(deviceId) }.collectAsState(PtzCameras.get(deviceId))
        ptz?.let { PtzPanel(it, enabled, arabic, onNotice) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PtzPanel(camera: OnvifPtz, enabled: Boolean, arabic: Boolean, onNotice: (CaptureNotice) -> Unit) {
    // State, not the parameter: a re-resolved camera must reach the already captured callbacks.
    var current by remember { mutableStateOf(camera) }
    current = camera
    // Camera a move was sent to and not yet stopped. Leaving the screen mid-press still stops the motor.
    var held by remember { mutableStateOf<OnvifPtz?>(null) }
    var presets by remember { mutableStateOf(emptyList<OnvifPreset>()) }
    var editing by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<OnvifPreset?>(null) }
    val scope = rememberCoroutineScope()

    fun report(e: Throwable, en: String, ar: String) = onNotice(CaptureNotice((if (arabic) "$ar: " else "$en: ") + (e.message ?: ""), isError = true))

    // captureScope outlives the screen, so the stop is sent even when the composition is gone. UNDISPATCHED keeps call order.
    fun motion(en: String, ar: String, block: suspend () -> Unit) {
        captureScope.launch(start = CoroutineStart.UNDISPATCHED) { runCatchingCancellable { block() }.onFailure { report(it, en, ar) } }
    }
    fun press(pan: Float, tilt: Float, zoom: Float) {
        val p = current
        held = p
        motion("Camera didn't move", "لم تتحرك الكاميرا") { p.move(pan, tilt, zoom) }
    }
    fun release() {
        val p = held ?: return
        held = null
        motion("Couldn't stop the camera", "تعذّر إيقاف الكاميرا") { p.stop() }
    }
    DisposableEffect(Unit) { onDispose { release() } }

    suspend fun reload() {
        runCatchingCancellable { current.presets() }
            .onSuccess { presets = it }
            .onFailure { report(it, "Couldn't load saved positions", "تعذّر تحميل المواضع المحفوظة") }
    }
    LaunchedEffect(camera) { reload() }

    fun edit(en: String, ar: String, block: suspend (OnvifPtz) -> Unit) {
        scope.launch {
            runCatchingCancellable { block(current) }.onFailure { report(it, en, ar) }
            reload()
        }
    }

    if (naming) PresetNameDialog(arabic, onDismiss = { naming = false }) { name ->
        naming = false
        edit("Couldn't save the position", "تعذّر حفظ الموضع") { it.savePreset(name) }
    }
    deleting?.let { preset ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(if (arabic) "حذف «${preset.name}»؟" else "Delete \"${preset.name}\"?") },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    edit("Couldn't delete the position", "تعذّر حذف الموضع") { it.removePreset(preset.token) }
                }) { Text(if (arabic) "حذف" else "Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(if (arabic) "إلغاء" else "Cancel") } },
        )
    }

    GlassPanel(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(if (arabic) "التحريك (PTZ) — اضغط مطولاً" else "Pan / tilt / zoom — hold to move", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(32.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
                PtzPad(
                    arabic, enabled,
                    onPress = { dir ->
                        when (dir) {
                            V720Commands.PTZ_UP -> press(0f, PAN_TILT_SPEED, 0f)
                            V720Commands.PTZ_DOWN -> press(0f, -PAN_TILT_SPEED, 0f)
                            V720Commands.PTZ_LEFT -> press(-PAN_TILT_SPEED, 0f, 0f)
                            V720Commands.PTZ_RIGHT -> press(PAN_TILT_SPEED, 0f, 0f)
                        }
                    },
                    onRelease = ::release,
                )
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HoldKey(Icons.Rounded.Add, if (arabic) "تقريب" else "Zoom in", enabled, { press(0f, 0f, ZOOM_SPEED) }, ::release)
                    HoldKey(Icons.Rounded.Remove, if (arabic) "إبعاد" else "Zoom out", enabled, { press(0f, 0f, -ZOOM_SPEED) }, ::release)
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                presets.forEach { preset ->
                    AssistChip(
                        enabled = enabled,
                        onClick = {
                            if (editing) deleting = preset
                            else motion("Couldn't go to the position", "تعذّر الانتقال إلى الموضع") { current.gotoPreset(preset.token) }
                        },
                        label = { Text(if (editing) "✕ ${preset.name}" else preset.name) },
                    )
                }
                TextButton(enabled = enabled, onClick = { naming = true }) { Text(if (arabic) "حفظ الموضع" else "Save position") }
                if (presets.isNotEmpty() || editing) TextButton(enabled = enabled, onClick = { editing = !editing }) {
                    Text(if (editing) (if (arabic) "تم" else "Done") else if (arabic) "حذف المواضع" else "Delete positions")
                }
            }
        }
    }
}

@Composable
private fun PresetNameDialog(arabic: Boolean, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (arabic) "حفظ الموضع الحالي" else "Save current position") },
        text = {
            OutlinedTextField(
                name, { name = it.take(PRESET_NAME_MAX) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                label = { Text(if (arabic) "اسم الموضع" else "Position name") },
            )
        },
        confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = { onSave(name.trim()) }) { Text(if (arabic) "حفظ" else "Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(if (arabic) "إلغاء" else "Cancel") } },
    )
}
