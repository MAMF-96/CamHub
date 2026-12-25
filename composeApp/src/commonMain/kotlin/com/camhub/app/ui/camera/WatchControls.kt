package com.camhub.app.ui.camera

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TimeInput
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.camhub.app.guard.CameraWatch
import com.camhub.app.guard.TIMELAPSE_SECONDS
import com.camhub.app.integration.camera.CameraAlarms
import com.camhub.app.integration.camera.watchMode
import com.camhub.app.model.SmartDevice
import com.camhub.app.presentation.CamHubViewModel
import com.camhub.app.ui.components.FilledTonalButton
import com.camhub.app.ui.components.SegmentedTabs
import com.camhub.app.ui.components.SwitchRow
import com.camhub.app.ui.components.TextButton
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/** What the camera does by itself: motion alerts, recording at set hours, time-lapse. */
@Composable
fun WatchControls(d: SmartDevice, vm: CamHubViewModel, arabic: Boolean, onNotice: (CaptureNotice) -> Unit) {
    val settings by vm.guardSettings.collectAsState()
    val status = vm.guardStatus.collectAsState().value[d.id]
    val w = settings.cameras[d.id] ?: CameraWatch()
    val scope = rememberCoroutineScope()
    val hint = MaterialTheme.colorScheme.onSurfaceVariant
    fun set(f: (CameraWatch) -> CameraWatch) = vm.updateWatch(d.id, f)
    val own by remember(d.id) { CameraAlarms.observe(d.id) }.collectAsState(CameraAlarms.get(d.id))
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (own?.rings == true || w.ring) SwitchRow(
            if (arabic) "جرس الباب" else "Doorbell",
            if (arabic) "إشعار مع صورة عندما يضغط أحد الجرس." else "A notification with a picture when somebody rings.",
            w.ring,
        ) { on -> set { it.copy(ring = on) } }
        if (own != null || w.told) SwitchRow(
            if (arabic) "تنبيهات من الكاميرا أو المسجل" else "Alerts from the camera or recorder",
            if (arabic) "تكتشف الكاميرا أو المسجل الحركة بنفسه؛ أخف على البطارية. يجب تشغيل كشف الحركة هناك." else "It finds the motion itself, which saves the phone's battery. Motion detection has to be on there.",
            w.told,
        ) { on -> set { it.copy(told = on) } }
        if (d.isOnline && d.watchMode() == null && !w.watches) {
            Text(
                if (arabic) "غير متاحة لهذه الكاميرا: تعطي فيديو RTSP فقط بلا لقطات." else "Not available for this camera: it only gives RTSP video, no snapshots.",
                style = MaterialTheme.typography.bodySmall, color = hint,
            )
        } else {
        SwitchRow(
            if (arabic) "تنبيه الحركة" else "Motion alerts",
            if (arabic) "ينظر الهاتف إلى الصورة طوال الوقت: إشعار مع حفظ مقطع فيديو عند كل حركة." else "The phone watches the picture: a notification and a saved clip whenever something moves.",
            w.motion,
        ) { on -> set { it.copy(motion = on) } }
        if (w.motion) SegmentedTabs(
            items = listOf(1, 2, 3), selected = w.sensitivity, onSelect = { v -> set { it.copy(sensitivity = v) } },
            label = { when (it) { 1 -> if (arabic) "حساسية منخفضة" else "Low"; 2 -> if (arabic) "متوسطة" else "Medium"; else -> if (arabic) "عالية" else "High" } },
        )
        SwitchRow(
            if (arabic) "تسجيل في أوقات محددة" else "Timed recording",
            if (arabic) "كل يوم بين الوقتين، في مقاطع من 10 دقائق." else "Every day between two times, in 10-minute parts.",
            w.timed,
        ) { on -> set { it.copy(timed = on) } }
        if (w.timed) Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TimeField(if (arabic) "من" else "From", w.fromMinute, arabic) { v -> set { it.copy(fromMinute = v) } }
            TimeField(if (arabic) "إلى" else "To", w.toMinute, arabic) { v -> set { it.copy(toMinute = v) } }
            if (w.fromMinute == w.toMinute) Text(if (arabic) "طوال اليوم" else "All day", style = MaterialTheme.typography.bodySmall, color = hint)
        }
        SwitchRow(
            if (arabic) "تصوير متتابع" else "Time-lapse",
            if (arabic) "صورة كل بضع ثوانٍ؛ يصبح اليوم فيديو قصيراً واحداً." else "A picture every few seconds; each day becomes one short video.",
            w.timelapse,
        ) { on -> set { it.copy(timelapse = on) } }
        if (w.timelapse) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            SegmentedTabs(
                items = TIMELAPSE_SECONDS, selected = w.timelapseSeconds, onSelect = { v -> set { it.copy(timelapseSeconds = v) } },
                label = { if (arabic) "$it ث" else "$it s" },
            )
            FilledTonalButton(onClick = {
                scope.launch {
                    val r = captureScope.async { vm.finishTimelapse(d.id) }.await()
                    onNotice(r?.toNotice(arabic, if (arabic) "الفيديو" else "Time-lapse") ?: CaptureNotice(if (arabic) "لا توجد صور كافية بعد" else "Not enough pictures yet"))
                }
            }) { Text(if (arabic) "احفظ الآن" else "Save now") }
        }
        }
        if (w.active) {
            Text(
                if (arabic) "يعمل والشاشة مغلقة. يستهلك البطارية: الأفضل إبقاء الهاتف على الشاحن وعلى شبكة الكاميرا." else "Works with the screen off. Uses battery: best with the phone on its charger, on the camera's Wi-Fi.",
                style = MaterialTheme.typography.bodySmall, color = hint,
            )
            val now = listOfNotNull(
                (if (arabic) "يسجّل حركة" else "recording motion").takeIf { status?.motionClip == true },
                (if (arabic) "تسجيل مجدول" else "timed recording").takeIf { status?.timedClip == true },
            )
            if (now.isNotEmpty()) Text((if (arabic) "الآن: " else "Now: ") + now.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            status?.noPicture?.let { Text((if (arabic) "لا صورة من الكاميرا: " else "No picture from the camera: ") + it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            status?.problem?.let { Text((if (arabic) "تعذّر الحفظ: " else "Couldn't save: ") + it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimeField(label: String, minute: Int, arabic: Boolean, onChange: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    fun p(v: Int) = v.toString().padStart(2, '0')
    FilledTonalButton(onClick = { open = true }) { Text("$label ${p(minute / 60)}:${p(minute % 60)}") }
    if (open) {
        val state = rememberTimePickerState(minute / 60, minute % 60, is24Hour = true)
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(label) },
            text = { TimeInput(state) },
            confirmButton = { TextButton(onClick = { open = false; onChange(state.hour * 60 + state.minute) }) { Text(if (arabic) "حفظ" else "Save") } },
            dismissButton = { TextButton(onClick = { open = false }) { Text(if (arabic) "إلغاء" else "Cancel") } },
        )
    }
}
