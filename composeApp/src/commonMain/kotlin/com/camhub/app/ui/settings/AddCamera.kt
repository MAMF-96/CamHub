package com.camhub.app.ui.settings

import com.camhub.app.ui.components.PillStyle
import com.camhub.app.ui.components.PillButton
import com.camhub.app.platform.V720_HOTSPOT_PREFIX
import com.camhub.app.platform.ZIOT_HOTSPOT_PREFIX
import com.camhub.app.platform.HotspotState
import com.camhub.app.platform.CameraHotspot
import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.camhub.app.integration.camera.SCOPE_MODELS
import com.camhub.app.model.CameraProtocol
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationHealth
import com.camhub.app.model.IntegrationKind
import com.camhub.app.model.IntegrationStatus
import com.camhub.app.model.normalizeV720DeviceId
import com.camhub.app.presentation.CamHubViewModel
import com.camhub.app.ui.discovery.LoginDialog
import com.camhub.app.ui.components.Button
import com.camhub.app.ui.components.GlassPanel
import com.camhub.app.ui.components.IconTile
import com.camhub.app.ui.components.SegmentedTabs
import com.camhub.app.ui.components.Switch
import com.camhub.app.ui.components.TextButton
import com.camhub.app.ui.theme.HomeColors
import com.camhub.app.ui.theme.Lucide
import com.camhub.app.ui.theme.mono

private fun IntegrationKind.label(arabic: Boolean) = if (arabic) labelAr else label

private fun IntegrationKind.blurb(arabic: Boolean) = if (!arabic) blurb else when (this) {
    IntegrationKind.CAMERA -> "كاميرات ومسجلات (DVR وNVR) من أي علامة تدعم ONVIF أو RTSP، وكاميرات MJPEG واللقطات"
    IntegrationKind.V720 -> "كاميرات A9 / Naxclow الصغيرة عبر نقطة الاتصال الخاصة بها (تجريبي)"
    IntegrationKind.PV_NOVATEK -> "كاميرات LawMate PV (تطبيق PV Cam Viewer، مثل كوب القهوة PV-CC10W) عبر شبكة Wi-Fi الخاصة بها"
    IntegrationKind.ZIOT -> "كاميرات تطبيق Z-IOT CAM الصغيرة عبر نقطة الاتصال الخاصة بها (تجريبي)"
    IntegrationKind.PPPP -> "الكاميرات الصغيرة X5 وA9 وأمثالها من تطبيقات LookCam وYsxLite وFtyCamPro… (تجريبي)"
    IntegrationKind.JIELI -> "كاميرات لعب وطائرات ومناظير بشريحة Jieli عبر نقطة الاتصال الخاصة بها (تجريبي)"
    IntegrationKind.DVRIP -> "كاميرات ومسجلات Xiongmai من تطبيقي XMEye وiCSee (بروتوكول DVRIP)"
    IntegrationKind.GOPRO -> "GoPro HERO5 وHERO7 وHERO9 وغيرها عبر شبكة Wi-Fi الخاصة بها"
    IntegrationKind.REOLINK -> "مسجلات Reolink وكاميراتها الموصولة بالكهرباء دائماً (ليس طرازات البطارية)"
    IntegrationKind.SCOPE -> "مناظير الأذن وكاميرات الفحص والمجاهر عبر نقطة الاتصال الخاصة بها (تجريبي)"
    IntegrationKind.HTC_RE -> "كاميرا HTC RE عبر البلوتوث وWi-Fi Direct (تجريبي)"
    IntegrationKind.AMBARELLA -> "كاميرات SJCAM SJ8 Pro وXiaomi Yi الرياضية وأمثالها عبر شبكة Wi-Fi الخاصة بها (تجريبي)"
    IntegrationKind.SONY -> "كاميرات Sony Alpha وRX وHX وQX وAction Cam عبر شبكة Wi-Fi الخاصة بها"
    IntegrationKind.ESEE -> "كاميرات ومسجلات تطبيقي EseeCloud وIP Pro"
    IntegrationKind.RING -> "يعمل في كل مكان عبر حسابك في Ring (تجريبي)"
    IntegrationKind.DOORBIRD -> "أجراس الباب DoorBird: صورة وصوت وتحدث"
    IntegrationKind.HIKVISION -> "كل كاميرات مسجل Hikvision دفعة واحدة، كما في تطبيق Hik-Connect"
    IntegrationKind.DAHUA -> "كل كاميرات مسجل Dahua أو Amcrest أو Lorex دفعة واحدة"
    IntegrationKind.GO2RTC -> "كل كاميرات خادم go2rtc أو Frigate دفعة واحدة"
}

/** Start of the Wi-Fi name of cameras that are reached on their own hotspot. */
private val IntegrationKind.hotspotPrefix: String? get() = when (this) {
    IntegrationKind.V720 -> V720_HOTSPOT_PREFIX
    IntegrationKind.ZIOT -> ZIOT_HOTSPOT_PREFIX
    else -> null
}

/** "Add camera": pick a camera kind, then fill in its form. */
@Composable
fun AddCameraFlow(vm: CamHubViewModel, arabic: Boolean, onDismiss: () -> Unit) {
    var kind by remember { mutableStateOf<IntegrationKind?>(null) }
    val k = kind
    if (k == IntegrationKind.RING) { RingDialog(vm, null, arabic, onDismiss); return }
    if (k != null) {
        IntegrationDialog(
            initial = IntegrationConfig("", k, k.label(arabic), k.defaultHost),
            arabic = arabic,
            onSave = { vm.addIntegration(it); onDismiss() },
            onDismiss = onDismiss,
        )
        return
    }
    Dialog(onDismissRequest = onDismiss) {
        GlassPanel(Modifier.widthIn(max = 480.dp).fillMaxWidth(), opaque = true, contentPadding = 16.dp) {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (arabic) "إضافة كاميرا" else "Add a camera", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                IntegrationKind.entries.forEach { c ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable { kind = c }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        KindBadge()
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                            Text(c.label(arabic), fontWeight = FontWeight.SemiBold)
                            Text(c.blurb(arabic), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { TextButton(onClick = onDismiss) { Text(if (arabic) "إلغاء" else "Cancel") } }
            }
        }
    }
}

@Composable
private fun KindBadge() = IconTile(Lucide.Video, MaterialTheme.colorScheme.primary, size = 40.dp, iconSize = 18.dp)

/** One added camera with its live health: tap to edit (where [editable]), switch to pause, bin to remove (asks first). */
@Composable
internal fun IntegrationRow(st: IntegrationStatus, arabic: Boolean, vm: CamHubViewModel, editable: Boolean = false, onDialog: (open: Boolean) -> Unit = {}) {
    var editing by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    var loggingIn by remember { mutableStateOf(false) }
    LaunchedEffect(editing, removing, loggingIn) { onDialog(editing || removing || loggingIn) }
    val name = st.config.name
    val ring = st.config.kind == IntegrationKind.RING
    if (editing) IntegrationDialog(st.config, arabic, onSave = { vm.addIntegration(it); editing = false }, onDismiss = { editing = false })
    if (loggingIn && ring) RingDialog(vm, st.config, arabic) { loggingIn = false }
    else if (loggingIn) LoginDialog(name, st.config.username, arabic, isRe = st.config.kind == IntegrationKind.HTC_RE, isRecorder = st.config.kind == IntegrationKind.HIKVISION || st.config.kind == IntegrationKind.DAHUA, onDismiss = { loggingIn = false }) { u, p -> loggingIn = false; vm.setLogin(st.config.id, u, p) }
    if (removing) AlertDialog(
        onDismissRequest = { removing = false },
        title = { Text(if (arabic) "إزالة «$name»؟" else "Remove “$name”?") },
        text = { Text(if (arabic) "ستُنسى إعدادات الكاميرا. الصور ومقاطع الفيديو المحفوظة تبقى." else "Its settings are forgotten. Saved photos and videos stay.") },
        confirmButton = { TextButton(onClick = { removing = false; vm.removeIntegration(st.config.id) }) { Text(if (arabic) "إزالة" else "Remove", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { removing = false }) { Text(if (arabic) "إلغاء" else "Cancel") } },
    )
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val (color, health) = when (val h = st.health) {
        IntegrationHealth.Online -> (if (MaterialTheme.colorScheme.surface.luminance() > 0.5f) Color(0xFF15803D) else HomeColors.Mint) to (if (arabic) "متصلة" else "Online")
        IntegrationHealth.Connecting -> MaterialTheme.colorScheme.tertiary to (if (arabic) "جارٍ الاتصال…" else "Connecting…")
        is IntegrationHealth.Failed -> MaterialTheme.colorScheme.error to (if (h.wrongLogin && ring) (if (arabic) "سجّل الدخول إلى Ring" else "Wants you to sign in") else if (h.wrongLogin) (if (arabic) "تطلب كلمة مرور" else "Wants a password") else (if (arabic) "لا تستجيب: " else "Not reachable: ") + h.message)
        IntegrationHealth.Stopped -> muted to (if (st.config.enabled) (if (arabic) "متوقفة" else "Stopped") else (if (arabic) "موقوفة مؤقتاً" else "Paused"))
    }
    GlassPanel(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(enabled = editable && !ring, onClickLabel = if (arabic) "تعديل" else "Edit") { editing = true }, contentPadding = 14.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            KindBadge()
            Column(Modifier.weight(1f).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (ring) st.config.host else "${st.config.host}:${st.config.port}", fontFamily = mono, fontSize = 12.sp, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(health, style = MaterialTheme.typography.bodySmall, color = color, maxLines = 8, overflow = TextOverflow.Ellipsis)
                val failed = st.health as? IntegrationHealth.Failed
                if (failed != null && !failed.wrongLogin && st.config.kind == IntegrationKind.HTC_RE) PillButton(if (arabic) "اتصال" else "Connect", onClick = vm::connectHtcRe, icon = Lucide.Radar, style = PillStyle.Outline)
                else if (failed?.wrongLogin == true) PillButton(if (ring) (if (arabic) "تسجيل الدخول" else "Sign in") else if (arabic) "أدخل كلمة المرور" else "Enter password", onClick = { loggingIn = true })
                // Lives on its own hotspot: go there.
                else if (failed != null && !ring && st.config.kind.defaultHost.isNotEmpty() && (st.config.host == st.config.kind.defaultHost || st.config.kind == IntegrationKind.SCOPE)) PillButton(if (arabic) "اتصال" else "Connect", onClick = { vm.reachCamera(st.config.id) }, icon = Lucide.Radar, style = PillStyle.Outline)
            }
            Switch(
                checked = st.config.enabled, onCheckedChange = { vm.setIntegrationEnabled(st.config.id, it) },
                modifier = Modifier.semantics { contentDescription = if (arabic) "تشغيل $name" else "$name enabled" },
            )
            Box(Modifier.padding(start = 4.dp).size(44.dp).clip(RoundedCornerShape(12.dp)).clickable { removing = true }, contentAlignment = Alignment.Center) {
                Icon(Lucide.Trash2, if (arabic) "إزالة $name" else "Remove $name", Modifier.size(16.dp), tint = muted)
            }
        }
    }
}

/** An IPv4 address or a host name; not a URL. */
internal fun isValidHost(host: String): Boolean {
    val parts = host.split('.')
    return if (parts.all { p -> p.isNotEmpty() && p.all { it in '0'..'9' } }) parts.size == 4 && parts.all { it.length <= 3 && it.toInt() <= 255 }
    else Regex("[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*\\.?").matches(host)
}

private val LOGIN_KINDS = setOf(IntegrationKind.CAMERA, IntegrationKind.GO2RTC, IntegrationKind.PPPP, IntegrationKind.DVRIP, IntegrationKind.REOLINK, IntegrationKind.ESEE, IntegrationKind.DOORBIRD, IntegrationKind.HIKVISION, IntegrationKind.DAHUA, IntegrationKind.HTC_RE)

@Composable
private fun IntegrationDialog(initial: IntegrationConfig, arabic: Boolean, onSave: (IntegrationConfig) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(initial.name) }
    var host by remember { mutableStateOf(initial.host) }
    var port by remember { mutableStateOf(initial.port.toString()) }
    var user by remember { mutableStateOf(initial.username) }
    var pass by remember { mutableStateOf(initial.password) }
    var camProto by remember { mutableStateOf(initial.cameraProtocol) }
    var streamPath by remember { mutableStateOf(initial.streamPath) }
    var snapPath by remember { mutableStateOf(initial.snapshotPath) }
    var v720Id by remember { mutableStateOf(initial.v720DeviceId) }
    var away by remember { mutableStateOf(initial.awayHost) }
    var awayPort by remember { mutableStateOf(initial.awayPort.toString()) }
    var awayRtsp by remember { mutableStateOf(initial.awayRtspPort.toString()) }
    val awayPorts = listOf(awayPort, awayRtsp).map { p -> p.toIntOrNull()?.takeIf { it in 1..65535 } }
    val k = initial.kind
    val portNumber = port.toIntOrNull()?.takeIf { it in 1..65535 }
    val hostError = host.isNotEmpty() && !isValidHost(host)
    Dialog(onDismissRequest = onDismiss) {
        GlassPanel(Modifier.widthIn(max = 480.dp).fillMaxWidth(), opaque = true, contentPadding = 16.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        KindBadge(); Spacer(Modifier.width(12.dp))
                        Text(k.label(arabic), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    }
                    Text(
                        when (k) {
                            IntegrationKind.CAMERA -> if (arabic) "أدخل عنوان IP للكاميرا أو المسجل. «تلقائي» يجرّب ONVIF ثم مسارات MJPEG واللقطات الشائعة ثم عناوين RTSP لعلامات كثيرة، ويضيف كل كاميرات المسجل. اسم المستخدم وكلمة المرور هما حساب الكاميرا (ONVIF/RTSP)."
                                else "Enter the IP of the camera or recorder. Auto tries ONVIF, then common MJPEG & snapshot paths, then the RTSP addresses of many brands; all cameras of a recorder are added. Username/password are the device's own (ONVIF/RTSP) account."
                            // Has a dialog of its own.
                            IntegrationKind.RING -> k.blurb(arabic)
                            IntegrationKind.V720 -> if (arabic) "اربط شبكة Wi-Fi لهذا الجهاز بنقطة اتصال الكاميرا (اسمها عادةً يبدأ بـ Nax_ أو بمعرّف الكاميرا، مثل Nax_22000A000001)، ثم أضِفها. العنوان الافتراضي 192.168.169.1 والمنفذ 6123. ميزة تجريبية: الفيديو والاستماع والتحدث والأشعة تحت الحمراء والقلب وبطاقة SD."
                                else "Connect this device's Wi-Fi to the camera hotspot (name usually starts with Nax_ or the camera ID, e.g. Nax_22000A000001), then add. Default address 192.168.169.1, port 6123. Experimental: video, listen, talk, IR, flip, SD card."
                            IntegrationKind.PV_NOVATEK -> if (arabic) "اربط شبكة Wi-Fi لهذا الجهاز بشبكة الكاميرا (كلمة المرور الافتراضية 88888888)، ثم أضِفها. العنوان الافتراضي 192.168.1.254 والمنفذ 80، بلا اسم مستخدم أو كلمة مرور. يدعم البث المباشر (على أندرويد فقط) والتسجيل والتصوير على بطاقة الكاميرا وتصفح البطاقة وتنزيل الملفات. يكتشف تلقائياً طرازات Novatek (33 طرازاً، منها PV-CC10W) وطرازات HiSilicon (PV-WT20W وPW-350 على 192.168.0.1). طرازات iCatch (مثل PV-1000AHD وPV-DY40UW وUHD-300W) والطرازات القديمة على 192.168.100.x تستخدم مكتبات مغلقة وغير مدعومة."
                                else "Join this device's Wi-Fi to the camera's network (password 88888888 by default; Viofo dashcams, which work the same way in part, 12345678), then add. Default address 192.168.1.254, port 80, no username or password. Live view (Android only), record & photo onto the camera's SD card, SD browser and downloads. Detects Novatek models (33, incl. PV-CC10W) and HiSilicon models (PV-WT20W, PW-350 on 192.168.0.1) automatically. iCatch models (PV-1000AHD, PV-DY40UW, UHD-300W…) and the older 192.168.100.x P2P models use closed native SDKs and aren't supported."
                            IntegrationKind.ZIOT -> if (arabic) "شغّل الكاميرا واربط Wi-Fi لهذا الجهاز بنقطة اتصالها (اسمها يبدأ بـ ZIOT)، ثم أضِفها. العنوان الافتراضي 192.168.1.1 والمنفذ 7070. ميزة تجريبية. إن كانت الكاميرا مربوطة بشبكة المنزل فأعد ضبطها أولاً: هناك لا تتصل إلا بخادم الشركة."
                                else "Switch the camera on, connect this device's Wi-Fi to its hotspot (name starts with ZIOT), then add. Default address 192.168.1.1, port 7070. Experimental. If the camera was put on your home Wi-Fi, reset it first: there it only talks to its maker's cloud."
                            IntegrationKind.PPPP -> if (arabic) "اربط Wi-Fi لهذا الجهاز بشبكة الكاميرا (اسمها عادةً رقمها مثل DGOK-123456-ABCDE) أو أدخل عنوانها على شبكة المنزل. المنفذ 32108. اتركه بلا مستخدم وكلمة مرور لاستخدام كلمة المصنع."
                                else "Join this device's Wi-Fi to the camera's (usually named after its ID, like DGOK-123456-ABCDE) or enter its address at home. Port 32108. Leave user and password empty for the maker's own."
                            IntegrationKind.JIELI -> if (arabic) "اربط Wi-Fi لهذا الجهاز بنقطة اتصال الكاميرا، ثم أضِفها. العنوان الافتراضي 192.168.80.1 والمنفذ 3333."
                                else "Join this device's Wi-Fi to the camera's hotspot, then add. Default address 192.168.80.1, port 3333."
                            IntegrationKind.DVRIP -> if (arabic) "أدخل عنوان IP للكاميرا. المنفذ 34567. اسم المستخدم admin عادةً، وكلمة المرور هي كلمة الكاميرا في XMEye أو iCSee."
                                else "Enter the camera's IP. Port 34567. The username is usually admin, the password the camera's own from XMEye or iCSee."
                            IntegrationKind.GOPRO -> if (arabic) "شغّل الاتصال اللاسلكي في GoPro واربط Wi-Fi لهذا الجهاز بها. الاسم وكلمة المرور على شاشتها (التفضيلات ← الاتصالات)."
                                else "Switch on wireless in the GoPro and join this device's Wi-Fi to it. Name and password are on its screen (Preferences › Connections)."
                            IntegrationKind.HTC_RE -> if (arabic) "أبقِ العنوان bluetooth: يوقظ التطبيق الكاميرا عبر البلوتوث ويصلها بشبكة Wi-Fi Direct من الهاتف. كلمة المرور هي التي اخترتها في تطبيق RE؛ اتركها فارغة للكاميرا الجديدة أو اختر لها كلمة من 8 إلى 15 حرفاً. أغلق تطبيق RE."
                                else "Leave the address at bluetooth: the app wakes the camera over Bluetooth and puts it on a Wi-Fi Direct group of the phone. The password is the one you chose in the RE app; leave it empty for a new or reset camera, or choose one of 8 to 15 characters. Close the RE app."
                            IntegrationKind.REOLINK -> if (arabic) "أدخل عنوان IP للكاميرا وكلمة مرور admin من تطبيق Reolink. المنفذ 9000."
                                else "Enter the camera's IP and the admin password from the Reolink app. Port 9000."
                            IntegrationKind.SCOPE -> if (arabic) "اربط Wi-Fi لهذا الجهاز بنقطة اتصال المنظار، ثم اختر نوعه. لكل نوع عنوان ومنفذ خاصان به."
                                else "Join this device's Wi-Fi to the scope's hotspot, then pick its type. Each has an address and port of its own."
                            IntegrationKind.AMBARELLA -> if (arabic) "شغّل Wi-Fi في الكاميرا واربط هذا الجهاز بها (كلمة المرور الافتراضية 12345678 لـ SJCAM و1234567890 لـ Yi). المنفذ 7878. أغلق تطبيق الشركة: تقبل الكاميرا هاتفاً واحداً."
                                else "Switch on the camera's Wi-Fi and join it (factory password 12345678 for SJCAM, 1234567890 for Yi). Port 7878. Close the maker's app: the camera takes one phone at a time."
                            IntegrationKind.SONY -> if (arabic) "افتح في الكاميرا «التحكم بالهاتف الذكي» (Smart Remote) واربط Wi-Fi لهذا الجهاز بشبكتها؛ كلمة المرور على شاشتها. المنفذ 8080، وفي Action Cam ‏10000."
                                else "Open Smart Remote (\"Ctrl w/ Smartphone\") on the camera and join its Wi-Fi; the password is on its screen. Port 8080, Action Cam 10000."
                            IntegrationKind.ESEE -> if (arabic) "أدخل عنوان IP للكاميرا. المنفذ 80. اسم المستخدم admin عادةً، وكلمة المرور هي كلمة الكاميرا في تطبيقها (فارغة غالباً)."
                                else "Enter the camera's IP. Port 80. The username is usually admin, the password the camera's own from its app (often empty)."
                            IntegrationKind.DOORBIRD -> if (arabic) "أدخل عنوان IP للجرس واسم مستخدم وكلمة مرور من تطبيق DoorBird، لمستخدم مسموح له بالمشاهدة."
                                else "Enter the station's IP and a user name and password from the DoorBird app, of a user who may watch."
                            IntegrationKind.HIKVISION -> if (arabic) "أدخل عنوان IP للمسجل (في قائمته: الإعدادات ← الشبكة). المنفذ 80. اسم المستخدم admin عادةً، وكلمة المرور هي التي تفتح بها المسجل على شاشته، وليست كلمة حساب Hik-Connect."
                                else "Enter the recorder's IP (in its own menu under Network). Port 80. The username is usually admin; the password is the one that unlocks the recorder on its own screen, not that of your Hik-Connect account."
                            IntegrationKind.DAHUA -> if (arabic) "أدخل عنوان IP للمسجل (في قائمته: الشبكة). المنفذ 80. اسم المستخدم admin عادةً، وكلمة المرور هي التي تفتح بها المسجل على شاشته."
                                else "Enter the recorder's IP (in its own menu under Network). Port 80. The username is usually admin; the password is the one that unlocks the recorder on its own screen."
                            IntegrationKind.GO2RTC -> if (arabic) "أدخل عنوان IP للخادم الذي يشغّل go2rtc أو Frigate (المنفذ 1984). تُضاف كل بثوثه ككاميرات. العرض المباشر عبر RTSP على المنفذ 8554. اسم المستخدم وكلمة المرور فقط إن كان الخادم يطلبهما. في Frigate يجب فتح المنفذين 1984 و8554."
                                else "Enter the IP of the machine running go2rtc or Frigate (port 1984). Every stream it has is added as a camera. Live view uses RTSP on port 8554. Username/password only if the server asks for them. With Frigate, ports 1984 and 8554 must be exposed."
                        },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(name, { name = it }, label = { Text(if (arabic) "الاسم" else "Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(host, { host = it.trim() }, label = { Text(if (arabic) "العنوان" else "IP / host") }, singleLine = true,
                            placeholder = { Text("192.168.1.50") }, modifier = Modifier.weight(2f), isError = hostError,
                            supportingText = if (hostError) ({ Text(if (arabic) "أدخل عنوان IP أو اسم مضيف فقط، مثل 192.168.1.50" else "Enter just an IP or host name, like 192.168.1.50") }) else null)
                        OutlinedTextField(port, { port = it.filter(Char::isDigit) }, label = { Text(if (arabic) "المنفذ" else "Port") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f), isError = portNumber == null,
                            supportingText = if (portNumber == null) ({ Text("1–65535") }) else null)
                    }
                    if (k in LOGIN_KINDS) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(user, { user = it }, label = { Text(if (arabic) "المستخدم" else "Username") }, singleLine = true, modifier = Modifier.weight(1f))
                            OutlinedTextField(pass, { pass = it }, label = { Text(if (arabic) "كلمة المرور" else "Password") }, singleLine = true,
                                visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.weight(1f))
                        }
                    }
                    if (k == IntegrationKind.SCOPE) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SCOPE_MODELS.forEach { m -> FilterChip(selected = port == m.port.toString(), onClick = { host = m.host; port = m.port.toString() }, label = { Text(m.name) }) }
                    }
                    if (k == IntegrationKind.CAMERA) CameraFields(arabic, camProto, { camProto = it }, streamPath, { streamPath = it }, snapPath, { snapPath = it })
                    if (k == IntegrationKind.V720) V720Fields(arabic, v720Id, { v720Id = it }, pass) { pass = it }
                    if (k == IntegrationKind.HIKVISION || k == IntegrationKind.DAHUA) {
                        Text(if (arabic) "خارج المنزل (اختياري)" else "Away from home (optional)", style = MaterialTheme.typography.labelLarge)
                        Text(
                            if (arabic) "مع VPN إلى منزلك (Tailscale أو WireGuard في الراوتر) اترك هذا فارغاً: يعمل العنوان نفسه في كل مكان، وهو الأكثر أماناً. وإلا أدخل عنوان الراوتر من الإنترنت والمنافذ التي يوجّهها إلى المسجل. عندها لا يكون الفيديو مشفّراً وتكون حماية كلمة المرور ضعيفة."
                            else "With a VPN into your home (Tailscale, or WireGuard in the router) leave this empty: the same address works everywhere, and that is the safest. Otherwise enter your router's internet address and the ports it forwards to the recorder. Then the video is not encrypted and the password only weakly protected.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedTextField(away, { away = it.trim() }, singleLine = true, modifier = Modifier.fillMaxWidth(), isError = away.isNotEmpty() && !isValidHost(away),
                            label = { Text(if (arabic) "عنوان الإنترنت" else "Internet address") }, placeholder = { Text("myhome.ddns.net") })
                        if (away.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(awayPort, { awayPort = it.trim() }, singleLine = true, modifier = Modifier.weight(1f), isError = awayPorts[0] == null, label = { Text(if (arabic) "منفذ HTTP" else "HTTP port") })
                            OutlinedTextField(awayRtsp, { awayRtsp = it.trim() }, singleLine = true, modifier = Modifier.weight(1f), isError = awayPorts[1] == null, label = { Text(if (arabic) "منفذ RTSP" else "RTSP port") })
                        }
                    }
                    if (k == IntegrationKind.ZIOT) HotspotFields(arabic, ZIOT_HOTSPOT_PREFIX, pass) { pass = it }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text(if (arabic) "إلغاء" else "Cancel") }
                    Button(enabled = isValidHost(host) && portNumber != null && (away.isEmpty() || isValidHost(away) && null !in awayPorts), onClick = {
                        onSave(initial.copy(
                            name = name.trim().ifBlank { k.label(arabic) }, host = host, port = portNumber ?: k.defaultPort,
                            username = user, password = pass,
                            cameraProtocol = camProto, streamPath = streamPath.trim(), snapshotPath = snapPath.trim(),
                            v720DeviceId = normalizeV720DeviceId(v720Id),
                            awayHost = away, awayPort = awayPorts[0] ?: 80, awayRtspPort = awayPorts[1] ?: 554,
                        ))
                    }) { Text(if (arabic) "حفظ والاتصال" else "Save & connect") }
                }
            }
        }
    }
}

@Composable
private fun CameraFields(
    arabic: Boolean,
    protocol: CameraProtocol, onProtocol: (CameraProtocol) -> Unit,
    streamPath: String, onStreamPath: (String) -> Unit,
    snapshotPath: String, onSnapshotPath: (String) -> Unit,
) {
    Text(if (arabic) "البروتوكول" else "Protocol", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    SegmentedTabs(
        items = CameraProtocol.entries, selected = protocol, onSelect = onProtocol,
        label = { p -> if (arabic && p == CameraProtocol.AUTO) "تلقائي" else if (p == CameraProtocol.SNAPSHOT) (if (arabic) "لقطة" else "Snap") else p.label },
    )
    Text(
        when (protocol) {
            CameraProtocol.AUTO -> if (arabic) "الأسهل: يكتشف الإعداد بنفسه." else "Easiest: figures the camera out by itself."
            CameraProtocol.MJPEG -> if (arabic) "بث JPEG متتابع عبر HTTP (ESP32-CAM، تطبيق IP Webcam…)." else "HTTP motion-JPEG (ESP32-CAM, IP Webcam app…)."
            CameraProtocol.SNAPSHOT -> if (arabic) "صورة ثابتة كل ثانية — الأخف على الشبكة." else "A still every second — lightest on the network."
            CameraProtocol.RTSP -> if (arabic) "فيديو وصوت كاملان." else "Full video + audio."
            CameraProtocol.ONVIF -> if (arabic) "يقرأ عناوين البث واللقطات من الكاميرا (Hikvision وDahua وReolink وTapo…). في Tapo أنشئ أولاً «حساب الكاميرا» من الإعدادات المتقدمة في تطبيقها." else "Asks the camera for its stream & snapshot URLs (Hikvision, Dahua, Reolink, Tapo…). Tapo: first make a “Camera Account” in the Tapo app, Advanced settings."
        },
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (protocol != CameraProtocol.SNAPSHOT && protocol != CameraProtocol.ONVIF) OutlinedTextField(
        streamPath, onStreamPath, singleLine = true, modifier = Modifier.fillMaxWidth(),
        label = { Text(if (arabic) "مسار البث (اختياري)" else "Stream path (optional)") },
        placeholder = { Text(if (protocol == CameraProtocol.RTSP) "/live  ·  /h264  ·  /11  ·  /stream1" else "/video  ·  /mjpeg  ·  rtsp://…") },
    )
    OutlinedTextField(
        snapshotPath, onSnapshotPath, singleLine = true, modifier = Modifier.fillMaxWidth(),
        label = { Text(if (arabic) "مسار اللقطة (اختياري)" else "Snapshot path (optional)") },
        placeholder = { Text("/snapshot.jpg  ·  /cgi-bin/snapshot.cgi") },
    )
    Text(
        if (arabic) "كاميرا V720 / A9 (Naxclow) بنقطة اتصال خاصة بها؟ ارجع واختر «كاميرا V720 (نقطة اتصال)»."
        else "V720 / A9 (Naxclow) camera with its own hotspot? Go back and pick “V720 camera (AP)”.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary,
    )
}

@Composable
private fun V720Fields(arabic: Boolean, deviceId: String, onDeviceId: (String) -> Unit, password: String, onPassword: (String) -> Unit) {
    HotspotFields(arabic, V720_HOTSPOT_PREFIX, password, onPassword)
    OutlinedTextField(
        deviceId, onDeviceId, singleLine = true, modifier = Modifier.fillMaxWidth(),
        label = { Text(if (arabic) "معرّف الكاميرا (اختياري)" else "Camera ID (optional)") },
        placeholder = { Text("Nax_22000A000001") },
        supportingText = {
            Text(
                if (deviceId.isBlank()) (if (arabic) "اتركه فارغاً ليُقرأ من الكاميرا. يمكنك لصق اسم الشبكة Nax_…" else "Leave blank to read it from the camera. You can paste the Nax_… hotspot name.")
                else (if (arabic) "سيُستخدم: " else "Will use: ") + normalizeV720DeviceId(deviceId),
            )
        },
    )
    Text(
        if (arabic) "الكاميرات التي يبدأ معرّفها بـ 22 قد لا تحتوي على مكبّر صوت."
        else "Cameras whose ID starts with 22 may not have a speaker.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary,
    )
}

@Composable
private fun HotspotFields(arabic: Boolean, ssidPrefix: String, password: String, onPassword: (String) -> Unit) {
    if (!CameraHotspot.supported) return
    HotspotButton(arabic, ssidPrefix, password)
    OutlinedTextField(password, onPassword, singleLine = true, modifier = Modifier.fillMaxWidth(),
        label = { Text(if (arabic) "كلمة مرور نقطة الاتصال (إن وُجدت)" else "Hotspot password (if it has one)") },
        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
}

/** Joins the camera's own Wi-Fi without a trip to the phone's settings. */
@Composable
private fun HotspotButton(arabic: Boolean, ssidPrefix: String, password: String) {
    val state by CameraHotspot.state.collectAsState()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (state == HotspotState.JOINED) TextButton(onClick = { CameraHotspot.leave() }) { Text(if (arabic) "اترك شبكة الكاميرا" else "Leave camera Wi-Fi") }
        else PillButton(
            if (state == HotspotState.JOINING) (if (arabic) "جارٍ الاتصال…" else "Joining…") else if (arabic) "اتصل بشبكة الكاميرا" else "Join camera Wi-Fi",
            onClick = { CameraHotspot.join(ssidPrefix, password) }, enabled = state != HotspotState.JOINING, icon = Lucide.Radar, style = PillStyle.Outline,
        )
        when (state) {
            HotspotState.JOINED -> if (arabic) "متصل بشبكة الكاميرا." else "Connected to the camera's Wi-Fi."
            HotspotState.FAILED -> if (arabic) "لم يتم الاتصال. شغّل الكاميرا وقرّبها، وتأكد أن Wi-Fi والموقع مفعّلان في الهاتف." else "Not joined. Switch the camera on and bring it close; Wi-Fi and Location must be on in the phone."
            else -> null
        }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}
