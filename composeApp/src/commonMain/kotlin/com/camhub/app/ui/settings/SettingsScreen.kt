package com.camhub.app.ui.settings

import com.camhub.app.guard.KEEP_GB
import com.camhub.app.guard.KEEP_DAYS
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.camhub.app.APP_VERSION
import com.camhub.app.discovery.CAMERA_SCAN_INTERVALS_MINUTES
import com.camhub.app.presentation.CamHubViewModel
import com.camhub.app.ui.components.Button
import com.camhub.app.ui.components.CardTitle
import com.camhub.app.ui.components.GlassPanel
import com.camhub.app.ui.components.PillButton
import com.camhub.app.ui.components.SegmentedTabs
import com.camhub.app.ui.components.SwitchRow
import com.camhub.app.ui.components.TextButton
import com.camhub.app.ui.discovery.formatClock
import com.camhub.app.ui.strings.LocalStrings
import com.camhub.app.ui.theme.Lucide
import com.camhub.app.ui.theme.mono

@Composable
fun SettingsScreen(vm: CamHubViewModel, arabic: Boolean) {
    val lang by vm.languageCode.collectAsState()
    val dark by vm.isDarkTheme.collectAsState()
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 24.dp),
    ) {
        Column(Modifier.widthIn(max = 1020.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            Text(LocalStrings.current.settings, style = MaterialTheme.typography.headlineSmall)
            AddedCamerasSection(vm, arabic)
            RecordingsSection(vm, arabic)
            CameraDiscoverySection(vm, arabic)
            SettingsCard(if (arabic) "المظهر واللغة" else "Appearance & language", Lucide.Globe) {
                FlowRow(
                    Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    SegmentedTabs(
                        items = listOf(true, false), selected = dark, onSelect = vm::setDarkTheme,
                        label = { if (it) (if (arabic) "داكن" else "Dark") else (if (arabic) "فاتح" else "Light") },
                        icon = { if (it) Lucide.Moon else Lucide.Sun },
                    )
                    SegmentedTabs(
                        items = listOf("en", "ar"), selected = lang, onSelect = vm::setLanguage,
                        label = { if (it == "en") "English" else "العربية" },
                    )
                }
            }
            UpdatesSection(vm, arabic)
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(if (arabic) "إصدار التطبيق" else "App version", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(APP_VERSION, fontFamily = mono, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun SettingsCard(title: String, icon: ImageVector, content: @Composable () -> Unit) {
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 20.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            CardTitle(title, icon = icon)
            content()
        }
    }
}

/** Every added camera with live health: tap to edit, pause, remove. */
@Composable
private fun AddedCamerasSection(vm: CamHubViewModel, arabic: Boolean) {
    val list by vm.integrations.collectAsState()
    var adding by remember { mutableStateOf(false) }
    if (adding) AddCameraFlow(vm, arabic) { adding = false }
    SettingsCard(if (arabic) "كاميراتي" else "My cameras", Lucide.Video) {
        if (list.isEmpty()) Text(
            if (arabic) "لا كاميرات بعد. يتصل التطبيق بكاميراتك مباشرة عبر Wi-Fi، بدون حساب ولا سحابة."
            else "No cameras yet. The app talks to your cameras directly over Wi-Fi: no account, no cloud.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        list.forEach { st -> key(st.config.id) { IntegrationRow(st, arabic, vm, editable = true) } }
        Text(
            if (arabic) "«إضافة كاميرا» في صفحة الكاميرات تجدها وتتصل بها وحدها. الإضافة اليدوية لكاميرات Ring، أو لمن يريد كتابة العنوان بنفسه."
            else "“Add camera” on the Cameras page finds and connects by itself. By hand is for Ring cameras, or when you want to enter the address yourself.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        PillButton(if (arabic) "إضافة يدوية" else "Add by hand", onClick = { adding = true }, icon = Lucide.Plus)
    }
}

/** Auto-scan toggle, interval, notifications, manual scan. */
@Composable
private fun CameraDiscoverySection(vm: CamHubViewModel, arabic: Boolean) {
    val cfg by vm.cameraDiscovery.collectAsState()
    val scanning by vm.cameraScanning.collectAsState()
    val last by vm.cameraLastScan.collectAsState()
    val found by vm.foundCameras.collectAsState()
    SettingsCard(if (arabic) "اكتشاف الكاميرات" else "Camera discovery", Lucide.Radar) {
        SwitchRow(
            if (arabic) "بحث تلقائي عن الكاميرات" else "Scan for cameras automatically",
            if (arabic) "يبحث عند فتح التطبيق وعند تغيّر شبكة Wi-Fi وبشكل دوري، ويستثني الكاميرات المضافة والمتجاهلة."
            else "On app start, when the Wi-Fi network changes, and periodically. Cameras you added or dismissed are skipped.",
            cfg.autoScan, onChange = vm::setCameraAutoScan,
        )
        SwitchRow(
            if (arabic) "اتصال تلقائي بالكاميرات الجديدة" else "Connect new cameras automatically",
            if (arabic) "تُضاف كل كاميرا يعثر عليها البحث دون سؤال. الكاميرات التي أزلتها لا تعود إلا بـ«إضافة كاميرا»." else "Every camera a scan finds is added without asking. Ones you removed only come back with “Add camera”.",
            cfg.autoConnect, onChange = vm::setCameraAutoConnect,
        )
        if (cfg.autoScan) {
            Text(if (arabic) "الفاصل الزمني" else "Scan every", style = MaterialTheme.typography.labelLarge)
            SegmentedTabs(
                items = CAMERA_SCAN_INTERVALS_MINUTES, selected = cfg.intervalMinutes,
                onSelect = vm::setCameraScanInterval, label = { m -> if (arabic) "$m د" else "$m min" },
            )
        }
        SwitchRow(
            if (arabic) "إشعار عند العثور على كاميرا جديدة" else "Notify me about new cameras",
            if (arabic) "إشعار من النظام لكل كاميرا جديدة تظهر لأول مرة." else "A system notification the first time a camera shows up.",
            cfg.notifications, onChange = vm::setCameraNotifications,
        )
        Text(
            if (arabic) "يعمل البحث فقط أثناء تشغيل CamHub، لذا لن تصلك إشعارات عن كاميرات جديدة والتطبيق مغلق."
            else "Scanning only runs while CamHub is running, so you won't be told about new cameras while the app is closed.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = vm::scanCamerasNow, enabled = !scanning) {
                Text(if (scanning) (if (arabic) "جارٍ البحث…" else "Scanning…") else if (arabic) "ابحث الآن" else "Scan now")
            }
            Text(
                (if (arabic) "آخر بحث: " else "Last scan: ") + (last?.let { formatClock(it) } ?: (if (arabic) "لم يتم بعد" else "not yet")) +
                    " · " + (if (arabic) "${found.size} جديدة" else "${found.size} new"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (last != null) com.camhub.app.ui.discovery.NetworkDevices(vm, arabic)
        if (cfg.dismissed.isNotEmpty()) TextButton(onClick = vm::resetDismissedCameras) {
            Text(if (arabic) "إظهار الكاميرات المتجاهلة (${cfg.dismissed.size})" else "Show dismissed cameras again (${cfg.dismissed.size})")
        }
    }
}

/** Date stamp, and how much of the automatic recordings is kept. */
@Composable
private fun RecordingsSection(vm: CamHubViewModel, arabic: Boolean) {
    val cfg by vm.guardSettings.collectAsState()
    SettingsCard(if (arabic) "التسجيلات" else "Recordings", Lucide.Film) {
        SwitchRow(
            if (arabic) "ختم التاريخ والوقت" else "Date and time stamp",
            if (arabic) "يُكتب على الصور ومقاطع الفيديو المحفوظة." else "Written on saved photos and videos.",
            cfg.stamp,
        ) { on -> vm.updateGuard { it.copy(stamp = on) } }
        SwitchRow(
            if (arabic) "الصوت في الفيديو" else "Sound in videos",
            if (arabic) "لكاميرات V720 وZ-IoT وXMEye التي فيها ميكروفون. التصوير المتتابع بلا صوت دائماً." else "For V720, Z-IoT and XMEye cameras with a microphone. Time-lapses never have sound.",
            cfg.sound,
        ) { on -> vm.updateGuard { it.copy(sound = on) } }
        Text(if (arabic) "حذف التسجيلات التلقائية القديمة" else "Delete old automatic recordings", style = MaterialTheme.typography.labelLarge)
        SegmentedTabs(
            items = KEEP_DAYS, selected = cfg.keepDays, onSelect = { d -> vm.updateGuard { it.copy(keepDays = d) } },
            label = { if (it == 0) (if (arabic) "أبداً" else "Never") else if (arabic) "$it يوم" else "$it days" },
        )
        Text(if (arabic) "أقصى مساحة لها" else "Most space they may use", style = MaterialTheme.typography.labelLarge)
        SegmentedTabs(
            items = KEEP_GB, selected = cfg.keepGb, onSelect = { g -> vm.updateGuard { it.copy(keepGb = g) } },
            label = { if (it == 0) (if (arabic) "بلا حد" else "No limit") else "$it GB" },
        )
        Text(
            if (arabic) "يُحذف الأقدم أولاً، ومن مقاطع الحركة والتسجيل المجدول فقط. صورك وتسجيلاتك اليدوية والتصوير المتتابع تبقى دائماً."
            else "Oldest first, and only motion clips and timed recordings. Your photos, your own recordings and time-lapses always stay.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
