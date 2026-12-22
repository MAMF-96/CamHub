package com.camhub.app.ui.camera

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SdCard
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import com.camhub.app.ui.components.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import com.camhub.app.ui.components.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.camhub.app.integration.camera.runCatchingCancellable
import com.camhub.app.integration.camera.v720.V720CameraState
import com.camhub.app.integration.camera.v720.V720Command
import com.camhub.app.integration.camera.v720.V720Commands
import com.camhub.app.integration.camera.v720.V720LiveMode
import com.camhub.app.integration.camera.v720.V720SdState
import com.camhub.app.integration.camera.v720.V720Stream
import com.camhub.app.integration.camera.v720.V720Streams
import com.camhub.app.integration.camera.v720.V720WifiNetwork
import com.camhub.app.model.CameraAction
import com.camhub.app.model.DeviceCommand
import com.camhub.app.model.SmartDevice
import com.camhub.app.presentation.CamHubViewModel
import com.camhub.app.ui.components.GlassPanel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.TimeZone

/** Camera IDs starting with "22" have no phone→camera audio path in the vendor app's device table. */
fun v720MayLackSpeaker(deviceId: String?): Boolean = deviceId?.startsWith("22") == true

/** The camera id the integration put in the stream URL (`v720://host:port/<ID>`), blank/placeholder → null. */
fun SmartDevice.v720CameraId(): String? = streamUrl?.substringAfterLast('/')?.takeIf { it.isNotBlank() && it != "deadbeef" }

private val NO_INFO = MutableStateFlow(V720CameraState())
private val NO_LIVE = MutableStateFlow(V720LiveMode.AUDIO_VIDEO)
private val NO_ACCEL = MutableStateFlow<com.camhub.app.integration.camera.v720.V720Accel?>(null)
private val NO_SD = MutableStateFlow(V720SdState())

/**
 * Everything the Naxclow V720 can do in AP mode, grouped: Live, Talk, Image, Detection, Recording/SD, Network, System,
 * and an expandable Experimental block for cloud-only / unverified codes (sent through the `502` wrapper).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun V720Controls(d: SmartDevice, vm: CamHubViewModel, arabic: Boolean, talk: TalkController, onNotice: (CaptureNotice) -> Unit) {
    var confirm by remember(d.id) { mutableStateOf<Confirm?>(null) }
    var sdOpen by remember(d.id) { mutableStateOf(false) }
    var wifiOpen by remember(d.id) { mutableStateOf(false) }
    var apPwdOpen by remember(d.id) { mutableStateOf(false) }
    var expOpen by remember(d.id) { mutableStateOf(false) }
    val stream by remember(d.id) { V720Streams.observe(d.id) }.collectAsState(V720Streams.get(d.id))
    val info by (stream?.info ?: NO_INFO).collectAsState()
    val live by (stream?.liveMode ?: NO_LIVE).collectAsState()
    val accel by (stream?.accel ?: NO_ACCEL).collectAsState()
    val sd by (stream?.sdState ?: NO_SD).collectAsState()
    val scope = rememberCoroutineScope()
    val ready = d.isOnline && stream != null
    // Stream a PTZ direction was sent to and not yet stopped. Leaving the screen mid-press still stops the motor.
    var ptzHeld by remember(d.id) { mutableStateOf<V720Stream?>(null) }
    DisposableEffect(d.id) { onDispose { ptzHeld?.let { ptzHeld = null; ptzSend(it, V720Commands.PTZ_STOP) } } }

    fun run(ok: String? = null, block: suspend (V720Stream) -> Unit) {
        val st = stream ?: return
        scope.launch {
            runCatchingCancellable { block(st) }
                .onSuccess { ok?.let { onNotice(CaptureNotice(it)) } }
                .onFailure { if (it !is kotlinx.coroutines.CancellationException) onNotice(CaptureNotice(it.message ?: "Error", isError = true)) }
        }
    }
    fun cmd(c: V720Command, ok: String? = null) = run(ok) { it.command(c) }

    stream?.let { st -> if (sdOpen) V720SdCardDialog(st, d.displayName(arabic), arabic, onDismiss = { sdOpen = false }, onNotice = onNotice) }
    if (wifiOpen) stream?.let { st -> V720WifiDialog(st, arabic, onDismiss = { wifiOpen = false }, onNotice = onNotice) }
    if (apPwdOpen) V720ApPasswordDialog(arabic, onDismiss = { apPwdOpen = false }) { pwd ->
        apPwdOpen = false
        confirm = Confirm(
            if (arabic) "تغيير كلمة مرور نقطة الاتصال؟" else "Change the camera's hotspot password?",
            if (arabic) "ستفصل الكاميرا الاتصال وتحتاج كلمة المرور الجديدة للاتصال بها." else "The camera will drop the connection; you'll need the new password to join its hotspot again.",
            if (arabic) "تغيير" else "Change",
        ) { cmd(V720Commands.setApPassword(pwd)) }
    }
    confirm?.let { c ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(c.title) }, text = { Text(c.text) },
            confirmButton = { TextButton(onClick = { confirm = null; c.action() }) { Text(c.confirmLabel) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(if (arabic) "إلغاء" else "Cancel") } },
        )
    }

    GlassPanel(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row {
                Text(if (arabic) "كاميرا V720" else "V720 camera", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                Text(if (arabic) "تجريبي" else "Experimental", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            }

            // ---------------------------------------------------------------- Live
            Group(if (arabic) "البث المباشر" else "Live") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Chip(if (arabic) "صوت + فيديو" else "Audio + video", live == V720LiveMode.AUDIO_VIDEO, ready) { run { it.setLiveMode(V720LiveMode.AUDIO_VIDEO) } }
                    Chip(if (arabic) "فيديو فقط" else "Video only", live == V720LiveMode.VIDEO_ONLY, ready) { run { it.setLiveMode(V720LiveMode.VIDEO_ONLY) } }
                    Chip(if (arabic) "صوت فقط" else "Audio only", live == V720LiveMode.AUDIO_ONLY, ready) { run { it.setLiveMode(V720LiveMode.AUDIO_ONLY) } }
                }
                if (info.hasPtz) {
                    Text(if (arabic) "التحريك (PTZ) — اضغط مطولاً" else "Pan / tilt — hold to move", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    PtzPad(
                        arabic, ready,
                        onPress = { dir ->
                            stream?.let { st ->
                                ptzHeld = st
                                ptzSend(st, dir) { e -> onNotice(CaptureNotice(e.message ?: "Error", isError = true)) }
                            }
                        },
                        onRelease = { ptzHeld?.let { ptzHeld = null; ptzSend(it, V720Commands.PTZ_STOP) } },
                    )
                }
                if (info.isDual) {
                    val cam = info.int("camId")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(if (arabic) "العدسة:" else "Lens:", style = MaterialTheme.typography.bodySmall)
                        for (id in 0..1) Chip((if (arabic) "عدسة " else "Lens ") + (id + 1), cam == id, ready) { cmd(V720Commands.selectCamera(id)) }
                    }
                }
            }

            // ---------------------------------------------------------------- Talk
            Group(if (arabic) "التحدث" else "Talk") {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    HoldToTalkButton(talk, arabic, enabled = ready && micCaptureSupported)
                    Text(
                        talk.issueText(arabic)
                            ?: if (!micCaptureSupported) (if (arabic) "التحدث غير مدعوم على هذه المنصة بعد" else "Talk-back isn't supported on this platform yet")
                            else if (arabic) "كتم صوت الكاميرا أثناء التحدث (اتجاه واحد)" else "Camera audio is muted while you talk (half-duplex)",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (talk.issue != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (v720MayLackSpeaker(d.v720CameraId())) Text(
                    if (arabic) "قد لا تحتوي كاميرتك (المعرّف يبدأ بـ 22) على مكبّر صوت — التطبيق الرسمي يعطّل التحدث لها."
                    else "Your camera (ID prefix 22) may not have a speaker — official app disables talk for it.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                var vol by remember(d.id) { mutableFloatStateOf(info.int("setSpkVol")?.toFloat() ?: 50f) }
                Text((if (arabic) "مستوى مكبّر الكاميرا (تجريبي): " else "Camera speaker volume (experimental): ") + vol.toInt(), style = MaterialTheme.typography.labelMedium)
                com.camhub.app.ui.components.HomeSlider(vol, { vol = it }, valueRange = 0f..100f, enabled = ready, onValueChangeFinished = { cmd(V720Commands.speakerVolume(vol.toInt())) })
            }

            // ---------------------------------------------------------------- Image
            Group(if (arabic) "الصورة" else "Image") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Chip(if (arabic) "قلب الصورة" else "Flip image", d.imageFlipped == true, ready) { vm.send(DeviceCommand(d.id, cameraAction = if (d.imageFlipped == true) CameraAction.FLIP_OFF else CameraAction.FLIP_ON)) }
                    Chip(if (arabic) "ضوء الحالة" else "Status LED", info.flag("instLed") == true, ready) { cmd(V720Commands.statusLed(info.flag("instLed") != true)) }
                    Chip(if (arabic) "ضوء إضاءة" else "Fill light", info.flag("ledEI") == true, ready) { cmd(V720Commands.fillLight(info.flag("ledEI") != true)) }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (arabic) "الجودة:" else "Quality:", style = MaterialTheme.typography.bodySmall)
                    Chip(if (arabic) "عادية" else "Standard", info.int("speedGrade") == 1, ready) { cmd(V720Commands.quality(1)) }
                    Chip("HD", info.int("speedGrade") == 2, ready) { cmd(V720Commands.quality(2)) }
                }
            }

            // ---------------------------------------------------------------- Detection
            Group(if (arabic) "الكشف" else "Detection") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Chip(if (arabic) "كشف الحركة" else "Motion detection", info.flag("moveAlert") == true, ready) { cmd(V720Commands.motionDetection(info.flag("moveAlert") != true)) }
                    Text(if (arabic) "الحساسية:" else "Sensitivity:", style = MaterialTheme.typography.bodySmall)
                    for (g in 1..3) Chip(g.toString(), info.int("moveGrade") == g, ready && info.flag("moveAlert") == true) { cmd(V720Commands.motionSensitivity(g)) }
                }
            }

            // ---------------------------------------------------------------- Recording / SD
            Group(if (arabic) "التسجيل وبطاقة SD" else "Recording / SD") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(enabled = ready && !sd.busy, onClick = { sdOpen = true }) {
                        Icon(Icons.Rounded.SdCard, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(if (arabic) "بطاقة SD" else "SD card")
                    }
                    Chip(if (arabic) "التسجيل على بطاقة الكاميرا" else "Record on camera SD", sd.recording == true, ready && sd.present != false) {
                        run { st -> st.setSdRecording(sd.recording != true) }
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (arabic) "وضع التسجيل:" else "Record mode:", style = MaterialTheme.typography.bodySmall)
                    Chip(if (arabic) "طوال اليوم" else "Full day", info.int("sdMoveMode") == 0, ready && sd.present != false) { cmd(V720Commands.sdRecordMode(0)) }
                    Chip(if (arabic) "عند الحركة" else "On motion", info.int("sdMoveMode") == 1, ready && sd.present != false) { cmd(V720Commands.sdRecordMode(1)) }
                    Chip(if (arabic) "وضع 4" else "Mode 4", info.int("sdMoveMode") == 4, ready && sd.present != false) { cmd(V720Commands.sdRecordMode(4)) }
                    TextButton(enabled = ready && sd.present == true, onClick = {
                        confirm = Confirm(
                            if (arabic) "تهيئة بطاقة SD؟" else "Format the SD card?",
                            if (arabic) "سيتم حذف جميع التسجيلات على بطاقة الكاميرا نهائياً." else "This permanently erases every recording on the camera's SD card.",
                            if (arabic) "تهيئة" else "Format",
                        ) { cmd(V720Commands.sdFormat()) }
                    }) { Text(if (arabic) "تهيئة البطاقة" else "Format SD") }
                }
            }

            // ---------------------------------------------------------------- Network
            Group(if (arabic) "الشبكة" else "Network") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(enabled = ready, onClick = { wifiOpen = true }) {
                        Icon(Icons.Rounded.Wifi, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(if (arabic) "الاتصال بواي فاي المنزل" else "Join home Wi-Fi")
                    }
                    TextButton(enabled = ready, onClick = { apPwdOpen = true }) { Text(if (arabic) "كلمة مرور النقطة" else "Hotspot password") }
                    TextButton(enabled = ready, onClick = {
                        confirm = Confirm(
                            if (arabic) "التبديل إلى وضع AP؟" else "Switch to AP mode?",
                            if (arabic) "ستعود الكاميرا إلى نقطة الاتصال الخاصة بها وتترك شبكة الراوتر." else "The camera goes back to its own hotspot and leaves your router's network.",
                            if (arabic) "تبديل" else "Switch",
                        ) { cmd(V720Commands.switchToAp()) }
                    }) { Text(if (arabic) "وضع AP" else "AP mode") }
                }
            }

            // ---------------------------------------------------------------- System
            Group(if (arabic) "النظام" else "System") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled = ready, onClick = { cmd(V720Commands.battery()) }) {
                        Icon(Icons.Rounded.Refresh, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text(if (arabic) "تحديث البطارية" else "Battery")
                    }
                    TextButton(enabled = ready, onClick = {
                        confirm = Confirm(
                            if (arabic) "إعادة تشغيل الكاميرا؟" else "Reboot camera?", "", if (arabic) "إعادة تشغيل" else "Reboot",
                        ) { vm.send(DeviceCommand(d.id, cameraAction = CameraAction.REBOOT)) }
                    }) { Text(if (arabic) "إعادة تشغيل" else "Reboot") }
                    TextButton(enabled = ready, onClick = {
                        confirm = Confirm(
                            if (arabic) "إيقاف تشغيل الكاميرا؟" else "Power off the camera?",
                            if (arabic) "ستنطفئ الكاميرا ولن تتصل حتى تشغّلها يدوياً." else "The camera shuts down and stays offline until you switch it on by hand.",
                            if (arabic) "إيقاف" else "Power off",
                        ) { cmd(V720Commands.powerOff()) }
                    }) { Text(if (arabic) "إيقاف التشغيل" else "Power off", color = MaterialTheme.colorScheme.error) }
                }
                listOfNotNull(
                    d.v720CameraId()?.let { (if (arabic) "معرّف الكاميرا: " else "Camera ID: ") + it },
                    d.model?.let { (if (arabic) "الطراز: " else "Model: ") + it },
                    (if (arabic) "البرنامج الثابت: " else "Firmware: ") + (d.firmwareVersion ?: if (arabic) "غير معروف" else "unknown"),
                    d.batteryPercent?.let { (if (arabic) "البطارية: " else "Battery: ") + "$it%" },
                    (if (arabic) "بطاقة SD: " else "SD card: ") + when (sd.present) {
                        true -> if (arabic) "موجودة" else "inserted"
                        false -> if (arabic) "غير موجودة" else "not detected"
                        null -> if (arabic) "غير معروف" else "unknown"
                    } + if (sd.busy) (if (arabic) " · قيد الاستخدام (البث متوقف)" else " · in use (live view paused)") else "",
                    accel?.let { "G-sensor: x=${it.x} y=${it.y} z=${it.z}" },
                    if (pcmPlaybackSupported) (if (arabic) "الصوت: ميكروفون الكاميرا (G.711، 8 كيلوهرتز)" else "Audio: camera microphone (G.711, 8 kHz)")
                    else (if (arabic) "الاستماع غير مدعوم على هذه المنصة بعد" else "Listening isn't supported on this platform yet"),
                    if (arabic) "«التسجيل على بطاقة الكاميرا» يرسل الأمر 209 (sdCardReco) — لم يُختبر في وضع AP." else "\"Record on camera SD\" sends command 209 (sdCardReco) — untested in AP mode.",
                ).forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }

            // ---------------------------------------------------------------- Experimental
            TextButton(onClick = { expOpen = !expOpen }) {
                Text((if (expOpen) "▾ " else "▸ ") + (if (arabic) "تجريبي (قد يحتاج السحابة)" else "Experimental (may need cloud)"))
            }
            if (expOpen) Group(if (arabic) "أوامر سحابية / غير مؤكدة" else "Cloud-only / unverified commands") {
                Text(
                    if (arabic) "هذه الأوامر موثّقة لوضع السحابة (MQTT) وتُرسل هنا داخل غلاف 502؛ قد تتجاهلها الكاميرا في وضع AP."
                    else "These codes are documented for cloud (MQTT) mode and are sent here inside the 502 wrapper; the camera may ignore them in AP mode.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Chip("PIR (213)", info.flag("pirAlert") == true, ready) { cmd(V720Commands.pirAlert(info.flag("pirAlert") != true)) }
                    Chip(if (arabic) "عكس الصورة (256)" else "Image inverted (256)", info.flag("camInvertedDev") == true, ready) { cmd(V720Commands.imageInverted(info.flag("camInvertedDev") != true)) }
                    Chip(if (arabic) "إضاءة IR (243)" else "IR lighting (243)", info.int("irLighting").let { it != null && it != 0 }, ready) { cmd(V720Commands.irLighting(if (info.int("irLighting").let { it != null && it != 0 }) 0 else 1)) }
                    Chip("OSD (244)", info.flag("humanOsd") == true, ready) { cmd(V720Commands.humanOsd(info.flag("humanOsd") != true)) }
                    Chip(if (arabic) "تتبع (248)" else "Tracker (248)", info.flag("tracker") == true, ready) { cmd(V720Commands.tracker(info.flag("tracker") != true)) }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (arabic) "حساسية PIR (215):" else "PIR sensitivity (215):", style = MaterialTheme.typography.bodySmall)
                    for (g in 1..3) Chip(g.toString(), info.int("pirGrade") == g, ready) { cmd(V720Commands.pirSensitivity(g)) }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (arabic) "درجة IR (214):" else "IR grade (214):", style = MaterialTheme.typography.bodySmall)
                    for (g in 1..3) Chip(g.toString(), info.int("lightGrade") == g, ready) { cmd(V720Commands.irGrade(g)) }
                    TextButton(enabled = ready, onClick = { cmd(V720Commands.timeZone(TimeZone.currentSystemDefault().id)) }) {
                        Text(if (arabic) "مزامنة المنطقة الزمنية (245)" else "Sync time zone (245)")
                    }
                }
            }
        }
    }
}

private class Confirm(val title: String, val text: String, val confirmLabel: String, val action: () -> Unit)

@Composable
private fun Group(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
        content()
    }
}

/**
 * Color or infrared picture. Two buttons, not a switch: a switch that is wrong about the camera's state sends the opposite of
 * what is wanted; these always send what they say.
 */
@Composable
fun V720DayNight(d: SmartDevice, vm: CamHubViewModel, arabic: Boolean) {
    fun set(a: CameraAction) = vm.send(DeviceCommand(d.id, cameraAction = a))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Chip(if (arabic) "نهاري (ألوان)" else "Day (color)", d.irLedOn == false, d.isOnline) { set(CameraAction.IR_OFF) }
        Chip(if (arabic) "ليلي (IR)" else "Night IR", d.irLedOn == true, d.isOnline) { set(CameraAction.IR_ON) }
    }
}

@Composable
private fun Chip(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) =
    FilterChip(selected = selected, enabled = enabled, onClick = onClick, label = { Text(label) })

/**
 * PTZ commands run on a scope that outlives the screen, so the stop after a press is sent even when the composition (and its
 * scope) is already gone; otherwise the motor keeps turning. [ptzLock] is fair and taken in call order (UNDISPATCHED), so a
 * stop can never overtake the direction it ends.
 */
private val ptzScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
private val ptzLock = Mutex()
private const val PTZ_SEND_TIMEOUT_MS = 5_000L

private fun ptzSend(st: V720Stream, dir: Int, onError: ((Throwable) -> Unit)? = null) {
    ptzScope.launch(start = CoroutineStart.UNDISPATCHED) {
        ptzLock.withLock {
            runCatchingCancellable { withTimeout(PTZ_SEND_TIMEOUT_MS) { st.command(V720Commands.ptz(dir)) } }
                .onFailure { e -> onError?.invoke(e) }
        }
    }
}

/** D-pad: press sends the direction, release (or cancellation) sends stop (`motorState` 0), as the vendor app does. */
@Composable
internal fun PtzPad(arabic: Boolean, enabled: Boolean, onPress: (Int) -> Unit, onRelease: () -> Unit) {
    @Composable
    fun Key(icon: ImageVector, desc: String, dir: Int) = HoldKey(icon, desc, enabled, { onPress(dir) }, onRelease)
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Key(Icons.Rounded.KeyboardArrowUp, if (arabic) "أعلى" else "Up", V720Commands.PTZ_UP)
        // Physical directions: the pad must not mirror in RTL.
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) { Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Key(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, if (arabic) "يسار" else "Left", V720Commands.PTZ_LEFT)
            Spacer(Modifier.size(44.dp))
            Key(Icons.AutoMirrored.Rounded.KeyboardArrowRight, if (arabic) "يمين" else "Right", V720Commands.PTZ_RIGHT)
        } }
        Key(Icons.Rounded.KeyboardArrowDown, if (arabic) "أسفل" else "Down", V720Commands.PTZ_DOWN)
    }
}

/** A button that acts while held. [onPress] and [onRelease] must read current state: they are captured until [enabled] changes. */
@Composable
internal fun HoldKey(icon: ImageVector, desc: String, enabled: Boolean, onPress: () -> Unit, onRelease: () -> Unit) {
    Surface(
        Modifier.size(44.dp).pointerInput(enabled, desc) {
            if (!enabled) return@pointerInput
            detectTapGestures(onPress = { onPress(); try { tryAwaitRelease() } finally { onRelease() } })
        },
        shape = RoundedCornerShape(12.dp), color = if (enabled) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant,
    ) { androidx.compose.foundation.layout.Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) { Icon(icon, desc) } }
}

/** Scans for routers (`211`), then asks for the password and sends `204 {s,p}` after a confirmation. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun V720WifiDialog(stream: V720Stream, arabic: Boolean, onDismiss: () -> Unit, onNotice: (CaptureNotice) -> Unit) {
    var networks by remember { mutableStateOf<List<V720WifiNetwork>?>(null) }
    var scanning by remember { mutableStateOf(true) }
    var scanError by remember { mutableStateOf<String?>(null) }
    var scanTick by remember { mutableStateOf(0) }
    var ssid by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var confirming by remember { mutableStateOf(false) }
    val ssidError = when {
        ssid.isEmpty() -> null // nothing typed yet: the disabled button says enough
        !V720Commands.isValidSsid(ssid) -> if (arabic) "اسم الشبكة يجب ألا يتجاوز 32 بايت" else "Network name must be at most 32 bytes"
        else -> null
    }
    val passError = if (V720Commands.isValidWifiPassword(pass)) null
        else if (arabic) "كلمة المرور: فارغة أو من 8 إلى 36 حرفاً" else "Password: empty, or 8 to 36 characters"
    val credentialsValid = V720Commands.isValidSsid(ssid) && V720Commands.isValidWifiPassword(pass)
    val scope = rememberCoroutineScope()
    LaunchedEffect(scanTick) {
        scanning = true; scanError = null
        runCatchingCancellable { stream.scanWifi() }
            .onSuccess { networks = it }
            .onFailure { if (it !is kotlinx.coroutines.CancellationException) scanError = it.message }
        scanning = false
    }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(if (arabic) "الاتصال بـ «$ssid»؟" else "Join \"$ssid\"?") },
            text = {
                Text(
                    if (arabic) "ستترك الكاميرا وضع AP وتنضم إلى الراوتر: ستنقطع الجلسة الحالية وتختفي شبكة Nax_… ويجب أن تجد الكاميرا بعنوانها الجديد على الشبكة (أضفها من جديد بعنوان IP)."
                    else "The camera leaves AP mode and joins your router: this session ends and its Nax_… hotspot disappears. Afterwards the camera has a new LAN address — add it again by IP.",
                )
            },
            confirmButton = {
                TextButton(enabled = credentialsValid, onClick = {
                    confirming = false
                    scope.launch {
                        runCatchingCancellable { stream.command(com.camhub.app.integration.camera.v720.V720Commands.setWifi(ssid, pass)) }
                            .onSuccess { onNotice(CaptureNotice(if (arabic) "أُرسلت إعدادات الواي فاي؛ الكاميرا ستعيد الاتصال" else "Wi-Fi sent; the camera is switching networks")); onDismiss() }
                            .onFailure { onNotice(CaptureNotice(it.message ?: "Error", isError = true)) }
                    }
                }) { Text(if (arabic) "اتصال" else "Join") }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text(if (arabic) "إلغاء" else "Cancel") } },
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (arabic) "الاتصال بواي فاي المنزل" else "Join home Wi-Fi") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (scanning) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(
                        when {
                            scanning -> if (arabic) "جارٍ البحث عن الشبكات…" else "Scanning…"
                            scanError != null -> (if (arabic) "فشل البحث: " else "Scan failed: ") + scanError
                            networks.isNullOrEmpty() -> if (arabic) "لا توجد شبكات؛ اكتب الاسم يدوياً" else "No networks found; type the name"
                            else -> if (arabic) "اختر شبكة:" else "Pick a network:"
                        },
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f),
                    )
                    TextButton(enabled = !scanning, onClick = { scanTick++ }) { Text(if (arabic) "إعادة" else "Rescan") }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    networks.orEmpty().take(12).forEach { n ->
                        AssistChip(onClick = { ssid = n.ssid }, label = { Text(n.ssid + (n.signal?.let { " ($it)" } ?: "")) })
                    }
                }
                OutlinedTextField(
                    ssid, { ssid = it }, label = { Text(if (arabic) "اسم الشبكة" else "Network name") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    isError = ssidError != null, supportingText = ssidError?.let { e -> { Text(e) } },
                )
                OutlinedTextField(
                    pass, { if (it.length <= V720Commands.PASSWORD_LENGTH.last) pass = it }, label = { Text(if (arabic) "كلمة المرور" else "Password") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
                    isError = passError != null,
                    supportingText = {
                        Text(
                            passError ?: if (arabic) "اتركها فارغة لشبكة مفتوحة، أو 8–36 حرفاً (حد الكاميرا؛ WPA يسمح حتى 63 لكن الأطول غير مضمون)"
                            else "Leave empty for an open network, or 8–36 characters (the camera's limit; WPA allows up to 63, longer ones aren't known to work)",
                        )
                    },
                )
                Text(
                    if (arabic) "ملاحظة: الكاميرا ستغادر وضع AP." else "Note: the camera will leave AP mode.",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(enabled = credentialsValid, onClick = { confirming = true }) { Text(if (arabic) "متابعة" else "Continue") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(if (arabic) "إلغاء" else "Cancel") } },
    )
}

@Composable
private fun V720ApPasswordDialog(arabic: Boolean, onDismiss: () -> Unit, onSet: (String) -> Unit) {
    var pwd by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (arabic) "كلمة مرور نقطة اتصال الكاميرا" else "Camera hotspot password") },
        text = {
            OutlinedTextField(
                pwd, { if (it.length <= V720Commands.PASSWORD_LENGTH.last) pwd = it }, singleLine = true,
                label = { Text(if (arabic) "كلمة المرور الجديدة (8–36 حرفاً)" else "New password (8–36 characters)") },
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
                isError = pwd.isNotEmpty() && !V720Commands.isValidApPassword(pwd),
                supportingText = {
                    Text(if (arabic) "${pwd.length}/36 — الحد الأدنى 8 أحرف" else "${pwd.length}/36 — at least 8 characters")
                },
            )
        },
        confirmButton = { TextButton(enabled = V720Commands.isValidApPassword(pwd), onClick = { onSet(pwd) }) { Text(if (arabic) "متابعة" else "Continue") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(if (arabic) "إلغاء" else "Cancel") } },
    )
}
