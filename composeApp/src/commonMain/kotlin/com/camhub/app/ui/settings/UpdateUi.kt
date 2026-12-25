package com.camhub.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.camhub.app.presentation.CamHubViewModel
import com.camhub.app.ui.components.CardTitle
import com.camhub.app.ui.components.GlassPanel
import com.camhub.app.ui.components.PillButton
import com.camhub.app.ui.components.SwitchRow
import com.camhub.app.ui.components.TextButton
import com.camhub.app.ui.theme.Lucide
import com.camhub.app.update.AppUpdater.Step
import com.camhub.app.update.UpdateRefused.Why

/** "A new version is ready" on top of the Cameras page, until the user takes it or says later. */
@Composable
fun UpdateCard(vm: CamHubViewModel, arabic: Boolean) {
    val release by vm.updater.release.collectAsState()
    val later by vm.updater.later.collectAsState()
    if (release == null || release?.version == later) return
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) { NewVersion(vm, arabic, withLater = true) }
}

/** Card in Settings. */
@Composable
fun UpdatesSection(vm: CamHubViewModel, arabic: Boolean) {
    if (!vm.updater.supported) return
    fun t(en: String, ar: String) = if (arabic) ar else en
    val auto by vm.updater.auto.collectAsState()
    val step by vm.updater.step.collectAsState()
    val release by vm.updater.release.collectAsState()
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 20.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            CardTitle(t("App updates", "تحديثات التطبيق"), icon = Lucide.Download)
            SwitchRow(
                t("Look for updates automatically", "البحث عن التحديثات تلقائياً"),
                t("Asks GitHub for a newer version while the app is open. Nothing about you or your cameras is sent.", "يسأل GitHub عن إصدار أحدث أثناء فتح التطبيق. لا يُرسل شيء عنك أو عن كاميراتك."),
                auto, onChange = vm.updater::setAuto,
            )
            if (release != null) NewVersion(vm, arabic, withLater = false)
            else FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                PillButton(if (step == Step.Checking) t("Checking…", "جارٍ البحث…") else t("Check now", "ابحث الآن"), onClick = vm.updater::checkNow, enabled = step != Step.Checking)
                val said = when (val s = step) {
                    Step.UpToDate -> t("You have the newest version.", "لديك أحدث إصدار.")
                    is Step.CheckFailed -> if (s.busy) t("GitHub is busy. Try again in an hour.", "‏GitHub مشغول. حاول بعد ساعة.") else t("GitHub can't be reached. Is the phone on a Wi-Fi without internet, such as a camera's?", "تعذّر الوصول إلى GitHub. هل الهاتف على شبكة بلا إنترنت، مثل شبكة كاميرا؟") + if (s.why.isEmpty()) "" else "\n(${s.why})"
                    else -> null
                }
                if (said != null) Text(said, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun NewVersion(vm: CamHubViewModel, arabic: Boolean, withLater: Boolean) {
    fun t(en: String, ar: String) = if (arabic) ar else en
    val r = vm.updater.release.collectAsState().value ?: return
    val step = vm.updater.step.collectAsState().value
    val hint = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(t("Version ${r.version} is ready", "الإصدار ${r.version} جاهز"), style = MaterialTheme.typography.titleSmall)
        if (r.notes.isNotEmpty()) Text(r.notes, style = MaterialTheme.typography.bodySmall, color = hint, maxLines = if (withLater) 4 else 20, overflow = TextOverflow.Ellipsis)
        when (step) {
            is Step.Downloading -> {
                LinearProgressIndicator(progress = { step.part }, Modifier.fillMaxWidth())
                Text(t("Downloading… ", "جارٍ التنزيل… ") + "${(step.part * 100).toInt()}%", style = MaterialTheme.typography.bodySmall, color = hint)
            }
            Step.Asking -> Text(
                t("Android asks now if it may install. The first time, allow installing from CamHub.", "يسأل أندرويد الآن عن التثبيت. في المرة الأولى اسمح بالتثبيت من CamHub."),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall, color = hint,
            )
            is Step.Failed -> Text(
                when (step.why) {
                    Why.DAMAGED -> t("The download was damaged. Try again.", "الملف المُنزَّل تالف. حاول من جديد.")
                    Why.NO_SPACE -> t("Not enough space on the phone.", "لا توجد مساحة كافية في الهاتف.")
                    Why.OTHER_KEY -> t("Android won't put this version over the installed one. Remove CamHub, then install the new version from GitHub. Your added cameras are forgotten; saved photos and videos stay.", "لا يسمح أندرويد بتثبيت هذا الإصدار فوق الحالي. أزل CamHub ثم ثبّت الإصدار الجديد من GitHub. ستُنسى الكاميرات المضافة، وتبقى الصور ومقاطع الفيديو المحفوظة.")
                    Why.CANCELLED, Why.FAILED -> t("Android did not install it. Try again.", "لم يثبّته أندرويد. حاول من جديد.")
                    null -> t("The download failed. Check the internet and try again.", "فشل التنزيل. تحقق من الإنترنت وحاول من جديد.")
                },
                Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
            )
            else -> Unit
        }
        if (step !is Step.Downloading) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            PillButton(if (step is Step.Failed || step == Step.Asking) t("Try again", "حاول من جديد") else t("Update", "تحديث"), onClick = vm.updater::update, icon = Lucide.Download)
            if (withLater) TextButton(onClick = vm.updater::later) { Text(t("Later", "لاحقاً")) }
        }
    }
}
