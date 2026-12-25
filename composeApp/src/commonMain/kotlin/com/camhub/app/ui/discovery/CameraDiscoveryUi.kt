package com.camhub.app.ui.discovery

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.camhub.app.platform.CameraHotspot
import com.camhub.app.platform.HotspotState
import com.camhub.app.presentation.CameraFinder.Problem
import com.camhub.app.presentation.CameraFinder.State
import com.camhub.app.ui.components.PillButton
import com.camhub.app.ui.components.PillStyle
import com.camhub.app.ui.components.TextButton
import com.camhub.app.ui.theme.Lucide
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
import androidx.compose.foundation.text.selection.SelectionContainer
import com.camhub.app.discovery.FoundCamera
import com.camhub.app.discovery.NetworkDevice.Guess
import com.camhub.app.presentation.CamHubViewModel
import com.camhub.app.ui.components.GlassPanel
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/** Starts the automatic camera scan and keeps it in step with the app being in the foreground. Renders nothing. */
@Composable
fun CameraDiscoveryEffects(container: AppContainer) {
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

/** What "Add camera" is doing, and the little it may have to ask. Draws nothing while there is nothing to say. */
@Composable
fun ConnectCard(vm: CamHubViewModel, arabic: Boolean) {
    fun t(en: String, ar: String) = if (arabic) ar else en
    val state by vm.cameraFinder.state.collectAsState()
    val wifi by CameraHotspot.state.collectAsState()
    if (state == State.Idle && wifi != HotspotState.JOINED) return
    val hint = MaterialTheme.colorScheme.onSurfaceVariant
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 20.dp) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            when (val s = state) {
                State.Idle -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(t("On the camera's own Wi-Fi", "متصل بشبكة الكاميرا"), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = { CameraHotspot.leave() }) { Text(t("Leave camera Wi-Fi", "اترك شبكة الكاميرا")) }
                }
                State.Searching, is State.Joining -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(if (s is State.Joining) t("Connecting to ${s.ssid}…", "جارٍ الاتصال بـ ${s.ssid}…") else t("Looking for cameras…", "جارٍ البحث عن كاميرات…"), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = vm.cameraFinder::close) { Text(t("Cancel", "إلغاء")) }
                }
                is State.Choose -> {
                    Text(t("Several cameras are near. Which one?", "عدة كاميرات قريبة. أيّها؟"), style = MaterialTheme.typography.titleSmall)
                    s.hotspots.forEach { h -> PillButton(h.ssid, onClick = { vm.joinCamera(h) }, icon = Lucide.Video, style = PillStyle.Outline) }
                    TextButton(onClick = vm.cameraFinder::close) { Text(t("Cancel", "إلغاء")) }
                }
                is State.AskPassword -> {
                    var password by remember(s) { mutableStateOf("") }
                    Text(
                        if (s.wrong) t("Couldn't join ${s.hotspot.ssid}. Is the password right?", "تعذّر الاتصال بـ ${s.hotspot.ssid}. هل كلمة المرور صحيحة؟")
                        else t("${s.hotspot.ssid} has a password. It is on the camera or in its manual.", "شبكة ${s.hotspot.ssid} لها كلمة مرور. تجدها على الكاميرا أو في دليلها."),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    PasswordField(password, t("Camera Wi-Fi password", "كلمة مرور شبكة الكاميرا")) { password = it }
                    Row {
                        PillButton(t("Connect", "اتصال"), onClick = { vm.joinCamera(s.hotspot, password) }, enabled = password.length >= 8)
                        TextButton(onClick = vm.cameraFinder::close) { Text(t("Cancel", "إلغاء")) }
                    }
                }
                is State.Failed -> {
                    Text(
                        when (s.problem) {
                            Problem.NOTHING_FOUND -> t("No new camera found. Switch it on, bring it close and try again.", "لم يُعثر على كاميرا جديدة. شغّلها وقرّبها ثم حاول من جديد.")
                            Problem.NO_PERMISSION -> t("No camera on this Wi-Fi. To see the cameras' own hotspots, Android wants the location permission; the app never reads your position. Or join the camera's Wi-Fi in the phone's settings.", "لا كاميرا على هذه الشبكة. لرؤية نقاط اتصال الكاميرات يطلب أندرويد إذن الموقع، والتطبيق لا يقرأ موقعك أبداً. أو اتصل بشبكة الكاميرا من إعدادات الهاتف.")
                            Problem.WIFI_OR_LOCATION_OFF -> t("Switch on Wi-Fi and Location in the phone, then try again.", "فعّل Wi-Fi والموقع في الهاتف ثم حاول من جديد.")
                            Problem.UNSUPPORTED -> t("No camera on this Wi-Fi. If yours has its own hotspot, join it in the phone's Wi-Fi settings and come back.", "لا كاميرا على هذه الشبكة. إن كان لكاميرتك نقطة اتصال فاتصل بها من إعدادات Wi-Fi ثم عُد.")
                            Problem.NOT_JOINED -> t("The phone didn't join the camera's Wi-Fi. Bring it close and try again.", "لم يتصل الهاتف بشبكة الكاميرا. قرّبها وحاول من جديد.")
                            Problem.NO_ANSWER -> t("Joined, but nothing there speaks a language the app knows.", "تم الاتصال بالشبكة، لكن لا شيء فيها يتحدث لغة يعرفها التطبيق.")
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        PillButton(t("Try again", "حاول من جديد"), onClick = vm::connectCamera, icon = Lucide.Radar)
                        PillButton(t("HTC RE camera", "كاميرا HTC RE"), onClick = vm::connectHtcRe, style = PillStyle.Outline)
                        PillButton(t("Phone Wi-Fi settings", "إعدادات Wi-Fi"), onClick = { CameraHotspot.openWifiSettings() }, style = PillStyle.Outline)
                        TextButton(onClick = vm.cameraFinder::close) { Text(t("Close", "إغلاق")) }
                    }
                    NetworkDevices(vm, arabic)
                    Text(t("You can also enter a camera by hand in Settings.", "يمكنك أيضاً إدخال كاميرا يدوياً من الإعدادات."), style = MaterialTheme.typography.bodySmall, color = hint)
                }
            }
        }
    }
}

/** What is on this Wi-Fi, and what to do where it looks like a camera that is closed to other apps. */
@Composable
fun NetworkDevices(vm: CamHubViewModel, arabic: Boolean) {
    fun t(en: String, ar: String) = if (arabic) ar else en
    val devices by vm.networkDevices.collectAsState()
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = !open }) { Text(t("What is on this Wi-Fi (${devices.size})", "ما على هذه الشبكة (${devices.size})")) }
    if (!open) return
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(t("Missing your camera here? It is off, on another Wi-Fi (guest network?), or the router keeps devices apart. Many cameras only talk to their own app.", "كاميرتك ليست هنا؟ إما مطفأة أو على شبكة أخرى (شبكة الضيوف؟) أو أن الموجّه يعزل الأجهزة. وكثير من الكاميرات لا تتحدث إلا مع تطبيقها."), style = MaterialTheme.typography.bodySmall)
            devices.forEach { d ->
                val guess = when (d.guess) {
                    Guess.TAPO -> t("Tapo? Allow third-party apps and make a Camera Account in the Tapo app", "Tapo؟ اسمح بتطبيقات الطرف الثالث وأنشئ «حساب الكاميرا» في تطبيق Tapo")
                    Guess.DAHUA -> t("Dahua / Imou? Switch on ONVIF or RTSP in its app", "Dahua / Imou؟ فعّل ONVIF أو RTSP في تطبيقها")
                    Guess.HIKVISION -> t("Hikvision / EZVIZ? Switch on HTTP and RTSP in its network settings (EZVIZ: LAN live view in its app)", "Hikvision / EZVIZ؟ فعّل HTTP وRTSP في إعدادات الشبكة (EZVIZ: العرض المحلي في تطبيقها)")
                    Guess.TUYA -> t("Tuya / Smart Life device: usually only talks to its own app", "جهاز Tuya / Smart Life: غالباً لا يتحدث إلا مع تطبيقه")
                    null -> null
                }
                Text("\u200E${d.host} · " + (if (d.ports.isEmpty()) t("closed", "مغلق") else d.ports.joinToString(" ")) + (guess?.let { "\n$it" } ?: ""), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** User name and password for a camera that refused the login: nothing else. */
@Composable
fun LoginDialog(name: String, user: String, arabic: Boolean, isRe: Boolean = false, isRecorder: Boolean = false, onDismiss: () -> Unit, onSave: (String, String) -> Unit) {
    var u by remember { mutableStateOf(user.ifEmpty { "admin" }) }
    var p by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (arabic) "«$name» تطلب كلمة مرور" else "“$name” wants a password") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (isRe) {
                        if (arabic) "كلمة المرور التي اخترتها في تطبيق RE. نسيتها؟ افتح غطاء بطاقة microSD، واضغط زر الغالق مع الضغط بمشبك ورق على زر Reset، ثم اترك Reset وأبقِ الغالق مضغوطاً حتى تسمع صوت التشغيل. الصور على البطاقة تبقى. بعدها اترك الحقل فارغاً، أو اختر كلمة جديدة من 8 إلى 15 حرفاً."
                        else "The one you chose in the RE app. Forgotten? Open the microSD cover, hold the shutter button and push a paperclip onto Reset; let go of Reset and keep holding the shutter until you hear the startup sound. Files on the card stay. Then leave this empty, or choose a new password of 8 to 15 characters."
                    } else if (isRecorder) {
                        if (arabic) "كلمة المرور التي تفتح بها المسجل أو الكاميرا نفسها، وليست كلمة حساب تطبيق مثل Hik-Connect. المستخدم admin عادةً. لا تخمّن: بعد عدة محاولات خاطئة يُقفل المسجل لبعض الوقت."
                        else "The password that unlocks the recorder (or camera) itself, not that of an app account like Hik-Connect. The username is usually admin. Don't guess: after several wrong tries it locks for a while."
                    } else if (arabic) "نفس ما تستخدمه في تطبيق الكاميرا. كاميرات Tapo: «حساب الكاميرا» من الإعدادات المتقدمة في تطبيق Tapo." else "The one of the camera's own app. Tapo: the “Camera Account” from Advanced settings in the Tapo app.",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (!isRe) OutlinedTextField(u, { u = it }, singleLine = true, modifier = Modifier.fillMaxWidth(), label = { Text(if (arabic) "المستخدم" else "Username") })
                PasswordField(p, if (arabic) "كلمة المرور" else "Password") { p = it }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(if (isRe) "" else u.trim(), p) }) { Text(if (arabic) "اتصال" else "Connect") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(if (arabic) "إلغاء" else "Cancel") } },
    )
}

@Composable
private fun PasswordField(value: String, label: String, onChange: (String) -> Unit) = OutlinedTextField(
    value, onChange, singleLine = true, modifier = Modifier.fillMaxWidth(), label = { Text(label) },
    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
)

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
