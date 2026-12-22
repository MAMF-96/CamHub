package com.camhub.app.ui.discovery

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.camhub.app.di.AppContainer
import com.camhub.app.discovery.FoundCamera
import com.camhub.app.integration.net.platformSupportsLocalHub
import com.camhub.app.presentation.CamHubViewModel
import com.camhub.app.ui.components.GlassPanel
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/** Starts the automatic camera scan and keeps it in step with the app being in the foreground. Renders nothing. */
@Composable
fun CameraDiscoveryEffects(container: AppContainer) {
    if (!platformSupportsLocalHub) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(container) { container.cameraScanner.start() }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ -> container.cameraScanner.setForeground(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); container.cameraScanner.setForeground(false) }
    }
    val settings by container.cameraDiscoveryStore.settings.collectAsState()
    LaunchedEffect(settings.autoScan, settings.notifications) {
        if (settings.autoScan && settings.notifications) container.systemNotifier.requestPermission()
    }
}

/** "New cameras found" card for the top of the grid. Draws nothing when there is nothing new. */
@Composable
fun NewCamerasCard(vm: CamHubViewModel, arabic: Boolean) {
    val found by vm.foundCameras.collectAsState()
    val adding by vm.addingCamera.collectAsState()
    if (found.isEmpty()) return
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 20.dp) {
        Column {
            Text(
                (if (arabic) "تم العثور على كاميرات جديدة" else "New cameras found on network") + " (${found.size})",
                style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(bottom = 8.dp),
            )
            found.forEachIndexed { i, cam ->
                if (i > 0) com.camhub.app.ui.components.HairlineDivider()
                FoundCameraRow(cam, adding == cam.id, adding != null, arabic, { vm.addFoundCamera(cam) }, { vm.dismissFoundCamera(cam.id) })
            }
        }
    }
}

@Composable
private fun FoundCameraRow(cam: FoundCamera, busy: Boolean, anyBusy: Boolean, arabic: Boolean, onAdd: () -> Unit, onDismiss: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(cam.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(cam.detail, fontFamily = com.camhub.app.ui.theme.mono, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        com.camhub.app.ui.components.PillButton(if (arabic) "تجاهل" else "Dismiss", onClick = onDismiss, enabled = !anyBusy, style = com.camhub.app.ui.components.PillStyle.Ghost)
        Spacer(Modifier.width(8.dp))
        com.camhub.app.ui.components.PillButton(if (busy) "…" else if (arabic) "إضافة" else "Add", onClick = onAdd, enabled = !anyBusy, icon = com.camhub.app.ui.theme.Lucide.Check)
    }
}

/** `HH:mm` in the device's time zone. */
fun formatClock(epochMillis: Long): String {
    val t = Instant.fromEpochMilliseconds(epochMillis).toLocalDateTime(TimeZone.currentSystemDefault())
    return "${t.hour.toString().padStart(2, '0')}:${t.minute.toString().padStart(2, '0')}"
}
