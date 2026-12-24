package com.camhub.app.ui.device

import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.withFrameNanos
import com.camhub.app.ui.camera.WatchControls
import com.camhub.app.ui.camera.LocalNightBoost
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Flip
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Rotate90DegreesCw
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.camhub.app.integration.camera.pv.PvCamera
import com.camhub.app.integration.camera.pv.PvCameras
import com.camhub.app.integration.camera.pv.PvState
import com.camhub.app.integration.camera.redactCredentials
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.RoomId
import com.camhub.app.model.SmartDevice
import com.camhub.app.presentation.CamHubViewModel
import com.camhub.app.ui.camera.CameraFeedView
import com.camhub.app.ui.camera.CameraRecorder
import com.camhub.app.ui.camera.CameraView
import com.camhub.app.ui.camera.CaptureNotice
import com.camhub.app.ui.camera.CaptureNoticeBar
import com.camhub.app.ui.camera.ExtraControls
import com.camhub.app.ui.camera.HoldToTalkButton
import com.camhub.app.ui.camera.PtzControls
import com.camhub.app.ui.camera.PvSdCardDialog
import com.camhub.app.ui.camera.RecordingBadge
import com.camhub.app.ui.camera.V720Controls
import com.camhub.app.ui.camera.V720DayNight
import com.camhub.app.ui.camera.captureScope
import com.camhub.app.ui.camera.formatBytesShort
import com.camhub.app.ui.camera.issueText
import com.camhub.app.ui.camera.micCaptureSupported
import com.camhub.app.ui.camera.nativeVideoSupported
import com.camhub.app.ui.camera.pcmPlaybackSupported
import com.camhub.app.ui.camera.pvBatteryLabel
import com.camhub.app.ui.camera.rememberCameraFeed
import com.camhub.app.ui.camera.rememberElapsed
import com.camhub.app.ui.camera.rememberTalkController
import com.camhub.app.ui.camera.savePhoto
import com.camhub.app.ui.camera.toNotice
import com.camhub.app.ui.camera.zoomable
import com.camhub.app.ui.components.FilledTonalButton
import com.camhub.app.ui.components.GlassPanel
import com.camhub.app.ui.components.IconTile
import com.camhub.app.ui.strings.LocalStrings
import com.camhub.app.ui.theme.HomeColors
import com.camhub.app.ui.theme.Lucide
import com.camhub.app.ui.theme.mono
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/** One camera: header (name, edit, close), picture and controls. Full page on phones, side panel on wide screens. */
@Composable
fun CameraPanel(device: SmartDevice, vm: CamHubViewModel, arabic: Boolean, onClose: (() -> Unit)?, modifier: Modifier = Modifier) {
    var editing by remember(device.id) { mutableStateOf(false) }
    if (editing) CameraEditDialog(device, arabic, onSave = { n, r -> vm.updateDevice(device.id, n, r); editing = false }, onDismiss = { editing = false })
    Column(
        modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconTile(Lucide.Video, MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(device.displayName(arabic), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    listOf(device.ipAddress, device.firmwareVersion.orEmpty()).filter { it.isNotBlank() }.joinToString(" · "),
                    fontFamily = mono, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            SquareIconButton(Lucide.Pencil, if (arabic) "تعديل" else "Edit") { editing = true }
            if (onClose != null) SquareIconButton(Lucide.X, LocalStrings.current.close, onClose)
        }
        CameraControls(device, vm, arabic)
    }
}

/** 36dp rounded-xl icon button (close / edit in the inspector header). */
@Composable
private fun SquareIconButton(icon: androidx.compose.ui.graphics.vector.ImageVector, description: String, onClick: () -> Unit) {
    Box(
        Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, description, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp)) }
}

/** Flat inspector section: muted label on the start, mono value on the end, then the control. */
@Composable
private fun Section(title: String, trailing: String? = null, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            trailing?.let { Text(it, fontFamily = mono, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface) }
        }
        content()
    }
}

/** Rename a camera and move it to another room (kept in the app; nothing is sent to the camera). */
@Composable
private fun CameraEditDialog(device: SmartDevice, arabic: Boolean, onSave: (String, RoomId) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(device.displayName(arabic)) }
    var room by remember { mutableStateOf(device.room) }
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        com.camhub.app.ui.components.GlassPanel(Modifier.widthIn(max = 440.dp).fillMaxWidth(), strong = true, opaque = true, contentPadding = 20.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (arabic) "تعديل الكاميرا" else "Edit camera", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                androidx.compose.material3.OutlinedTextField(name, { name = it }, label = { Text(if (arabic) "الاسم" else "Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Text(if (arabic) "الغرفة" else "Room", style = MaterialTheme.typography.labelLarge)
                androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    RoomId.entries.filter { it != RoomId.ALL }.forEach { r ->
                        androidx.compose.material3.FilterChip(selected = room == r, onClick = { room = r }, label = { Text(if (arabic) r.labelAr else r.labelEn) })
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    com.camhub.app.ui.components.TextButton(onClick = onDismiss) { Text(if (arabic) "إلغاء" else "Cancel") }
                    com.camhub.app.ui.components.Button(onClick = { onSave(name.trim(), room) }, enabled = name.isNotBlank()) { Text(if (arabic) "حفظ" else "Save") }
                }
            }
        }
    }
}

@Composable
private fun CameraControls(d: SmartDevice, vm: CamHubViewModel, arabic: Boolean) {
    var muted by remember(d.id) { mutableStateOf(true) }
    var fullscreen by remember(d.id) { mutableStateOf(false) }
    var boost by remember(d.id) { mutableStateOf(false) }
    var notice by remember(d.id) { mutableStateOf<CaptureNotice?>(null) }
    val scope = rememberCoroutineScope()
    val native = d.streamKind == CameraStreamKind.RTSP || d.streamKind == CameraStreamKind.HLS
    val v720 = d.streamKind == CameraStreamKind.V720
    val pvCam by remember(d.id) { PvCameras.observe(d.id) }.collectAsState(PvCameras.get(d.id))
    // One picture source for the inline view AND the fullscreen dialog (V720 / MJPEG / snapshots): opening fullscreen
    // reuses it instead of tearing the stream down and re-subscribing — that hand-over is what left fullscreen spinning.
    // Half-duplex talk-back: the camera's own audio is muted while the mic button is held.
    val talk = rememberTalkController(d.id)
    val feed = rememberCameraFeed(d, muted || talk.talking)
    val canListen = (native && nativeVideoSupported && d.hasAudio != false) || (feed?.audio != null && pcmPlaybackSupported)
    val talkIssue = talk.issue
    LaunchedEffect(talkIssue) { if (talkIssue != null) talk.issueText(arabic)?.let { notice = CaptureNotice(it, isError = true) } }
    val recorder = remember(d.id) { CameraRecorder() }
    val name = d.displayName(arabic)
    val recordingText = if (arabic) "الفيديو" else "Video"
    // Closing the panel mid-recording still saves the clip (reported through the app snackbar).
    DisposableEffect(recorder) {
        onDispose {
            if (recorder.recording) captureScope.launch {
                val r = recorder.stop()
                vm.notify(r.toNotice(arabic, recordingText).text, r.isFailure)
            }
        }
    }
    val canPhoto = feed != null
    val canRecord = feed?.canRecord == true
    fun photo() {
        val f = feed ?: return
        scope.launch { notice = runCatching { savePhoto(f, name, vm.stampCaptures) }.toNotice(arabic, if (arabic) "الصورة" else "Photo") }
    }
    fun toggleRecord() {
        val f = feed ?: return
        // stop() runs on captureScope so leaving the screen mid-save can't cancel it half-way.
        if (recorder.recording) scope.launch { notice = captureScope.async { recorder.stop() }.await().toNotice(arabic, recordingText) }
        else recorder.start(f, name, vm.stampCaptures, vm.soundInVideos) { r -> notice = r.toNotice(arabic, recordingText) }
    }

    @Composable
    fun Picture(modifier: Modifier) {
        val zoomed = modifier.zoomable(d.id)
        CompositionLocalProvider(LocalNightBoost provides boost) {
            if (feed != null) CameraFeedView(feed, zoomed) else CameraView(d, zoomed, muted = muted)
        }
    }

    Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp)).background(Color.Black).border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(12.dp))) {
        // RTSP/HLS: only one platform player at a time, so the inline one is released while fullscreen plays.
        if (!fullscreen || feed != null) Picture(Modifier.fillMaxSize())
        RecordingBadge(recorder, arabic, Modifier.align(Alignment.TopStart).padding(10.dp))
    }
    if (fullscreen) {
        Dialog(
            onDismissRequest = { fullscreen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
        ) {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                Picture(Modifier.fillMaxSize())
                RecordingBadge(recorder, arabic, Modifier.align(Alignment.TopStart).padding(16.dp))
                Row(Modifier.align(Alignment.TopEnd).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (v720) HoldToTalkButton(talk, arabic, enabled = d.isOnline && micCaptureSupported, compact = true)
                    if (canListen) FilledTonalIconButton(onClick = { muted = !muted }) {
                        Icon(if (muted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp, if (muted) (if (arabic) "استماع" else "Listen") else (if (arabic) "كتم" else "Mute"))
                    }
                    if (canPhoto) FilledTonalIconButton(onClick = ::photo) { Icon(Icons.Rounded.PhotoCamera, if (arabic) "التقاط صورة" else "Take photo") }
                    pvCam?.let { cam -> PvFullscreenButtons(cam, arabic) { notice = it } }
                    if (canRecord) FilledTonalIconButton(enabled = !recorder.saving, onClick = ::toggleRecord) {
                        Icon(if (recorder.recording) Icons.Rounded.Stop else Icons.Rounded.FiberManualRecord, if (recorder.recording) (if (arabic) "إيقاف التسجيل" else "Stop recording") else (if (arabic) "تسجيل فيديو" else "Record video"),
                            tint = if (recorder.recording) HomeColors.Coral else LocalContentColor.current)
                    }
                    FilledTonalIconButton(onClick = { boost = !boost }) {
                        Icon(Lucide.Moon, if (arabic) "تفتيح الصورة الليلية" else "Night boost", tint = if (boost) HomeColors.Amber else LocalContentColor.current)
                    }
                    FilledTonalIconButton(onClick = { fullscreen = false }) { Icon(Icons.Rounded.FullscreenExit, if (arabic) "إغلاق ملء الشاشة" else "Exit fullscreen") }
                }
                CaptureNoticeBar(notice, arabic, onDismiss = { notice = null }, Modifier.align(Alignment.BottomCenter).padding(16.dp).widthIn(max = 520.dp))
            }
        }
    }
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (canListen) FilledTonalButton(onClick = { muted = !muted }) {
            Icon(if (muted) Lucide.VolumeX else Lucide.Volume2, null, Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(if (muted) (if (arabic) "استماع" else "Listen") else (if (arabic) "كتم" else "Mute"))
        }
        FilledTonalButton(onClick = { fullscreen = true }) {
            Icon(Lucide.Maximize, null, Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(if (arabic) "ملء الشاشة" else "Fullscreen")
        }
        FilledTonalButton(onClick = { boost = !boost }) {
            Icon(Lucide.Moon, null, Modifier.size(16.dp), tint = if (boost) HomeColors.Amber else LocalContentColor.current)
            Spacer(Modifier.width(6.dp))
            Text(if (boost) (if (arabic) "إيقاف التفتيح" else "Boost off") else if (arabic) "تفتيح ليلي" else "Night boost")
        }
        if (canPhoto) FilledTonalButton(onClick = ::photo) {
            Icon(Lucide.Camera, null, Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(if (arabic) "صورة" else "Photo")
        }
        if (canRecord) FilledTonalButton(enabled = !recorder.saving, onClick = ::toggleRecord) {
            Icon(if (recorder.recording) Icons.Rounded.Stop else Icons.Rounded.FiberManualRecord, null, Modifier.size(18.dp), tint = HomeColors.Coral)
            Spacer(Modifier.width(6.dp))
            Text(
                if (recorder.recording) (if (arabic) "إيقاف " else "Stop ") + rememberElapsed(recorder.startedAtMs, true)
                else if (arabic) "تسجيل" else "Record",
            )
        }
        FilledTonalButton(onClick = { vm.setLook(d.id, d.look.turned()) }) {
            Icon(Icons.Rounded.Rotate90DegreesCw, null, Modifier.size(18.dp), tint = if (d.look.turn != 0) HomeColors.Amber else LocalContentColor.current)
            Spacer(Modifier.width(6.dp))
            Text(if (arabic) "تدوير" else "Rotate")
        }
        FilledTonalButton(onClick = { vm.setLook(d.id, d.look.copy(mirror = !d.look.mirror)) }) {
            Icon(Icons.Rounded.Flip, null, Modifier.size(18.dp), tint = if (d.look.mirror) HomeColors.Amber else LocalContentColor.current)
            Spacer(Modifier.width(6.dp))
            Text(if (arabic) "مرآة" else "Mirror")
        }
        TurnOffButton(d, vm, arabic)
    }
    if (v720) V720DayNight(d, vm, arabic)
    // The buttons further down answer up here: scroll to it, or it would go unseen.
    val noticePlace = remember { BringIntoViewRequester() }
    LaunchedEffect(notice) { if (notice != null) { withFrameNanos { }; noticePlace.bringIntoView() } }
    if (!fullscreen) CaptureNoticeBar(notice, arabic, onDismiss = { notice = null }, Modifier.fillMaxWidth().bringIntoViewRequester(noticePlace))
    if (feed != null && !feed.canRecord) Text(
        if (arabic) "هذه الكاميرا تعطي لقطات فقط: التقاط الصور متاح، وتسجيل الفيديو يحتاج بث MJPEG." else "This camera gives snapshots only: photos work, video recording needs an MJPEG stream.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (native && pvCam == null) Text(
        if (arabic) "الصور والتسجيل متاحة لكاميرات V720 وMJPEG؛ بث RTSP/HLS يُعرض فقط." else "Photo and recording work for V720 and MJPEG cameras; RTSP/HLS streams are view-only.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    PtzControls(d.id, d.isOnline, arabic, onNotice = { notice = it })
    ExtraControls(d.id, d.isOnline, arabic, onNotice = { notice = it })
    WatchControls(d, vm, arabic, onNotice = { notice = it })
    val pv = pvCam
    if (v720) V720Controls(d, vm, arabic, talk, onNotice = { notice = it })
    else if (pv != null) PvControls(d, pv, vm, arabic, onNotice = { notice = it })
    else Section(if (arabic) "البث" else "Stream", d.streamKind?.name) {
        listOfNotNull(
            d.streamUrl?.let { (if (arabic) "الفيديو: " else "Video: ") + redactCredentials(it) },
            d.snapshotUrl?.let { (if (arabic) "اللقطة: " else "Snapshot: ") + redactCredentials(it) },
            if (d.hasAudio == true) (if (arabic) "الكاميرا تدعم الصوت (الميكروفون)" else "Camera has audio (microphone)") else null,
            if (native && !nativeVideoSupported) (if (arabic) "البث المباشر RTSP متاح على أندرويد؛ هنا تُعرض لقطات." else "RTSP live view plays on Android; this platform shows snapshots.") else null,
        ).forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

/** Powers a V720 off; every other camera can only be let go by the app: no network command switches it off. */
@Composable
private fun TurnOffButton(d: SmartDevice, vm: CamHubViewModel, arabic: Boolean) {
    var asking by remember(d.id) { mutableStateOf(false) }
    FilledTonalButton(onClick = { asking = true }) {
        Icon(Icons.Rounded.PowerSettingsNew, null, Modifier.size(18.dp), tint = HomeColors.Coral)
        Spacer(Modifier.width(6.dp))
        Text(if (arabic) "إيقاف الكاميرا" else "Turn off")
    }
    if (!asking) return
    val v720 = d.streamKind == CameraStreamKind.V720
    // One server can bring several cameras; they stop together.
    val together = vm.cameras.collectAsState().value.filter { it.id != d.id && it.id.substringBefore(':') == d.id.substringBefore(':') }.joinToString { it.displayName(arabic) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text(if (arabic) "إيقاف «${d.displayName(arabic)}»؟" else "Turn off “${d.displayName(arabic)}”?") },
        text = {
            Text(
                (if (!v720) (if (arabic) "لا يمكن إطفاء هذه الكاميرا عن بُعد؛ افصل عنها الكهرباء لتنطفئ.\n\n" else "This camera can't be powered off over the network; unplug it for that.\n\n")
                else if (arabic) "«إطفاء الكاميرا»: تنطفئ حتى تشغّلها بيدك.\n\n" else "Power off: the camera shuts down until you switch it on by hand.\n\n") +
                    (if (arabic) "«إيقاف في التطبيق»: لا بث ولا تسجيل ولا تنبيهات من هذا الجهاز. للتشغيل من جديد استخدم المفتاح في صفحة الكاميرات."
                    else "Stop in app: no picture, recording or alerts on this phone. Turn it on again with the switch on the Cameras page.") +
                    if (together.isEmpty()) "" else if (arabic) "\n\nتتوقف معها: $together" else "\n\nStops with it: $together",
            )
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                if (v720) com.camhub.app.ui.components.TextButton(enabled = d.isOnline, onClick = { asking = false; vm.powerOff(d.id) }) {
                    Text(if (arabic) "إطفاء الكاميرا" else "Power off", color = MaterialTheme.colorScheme.error)
                }
                com.camhub.app.ui.components.TextButton(onClick = { asking = false; vm.setIntegrationEnabled(d.id.substringBefore(':'), false) }) { Text(if (arabic) "إيقاف في التطبيق" else "Stop in app") }
            }
        },
        dismissButton = { com.camhub.app.ui.components.TextButton(onClick = { asking = false }) { Text(if (arabic) "إلغاء" else "Cancel") } },
    )
}

/** Runs a PV camera command, reporting failures (and optional success text) in the panel's notice bar. */
private fun pvRun(scope: kotlinx.coroutines.CoroutineScope, onNotice: (CaptureNotice) -> Unit, ok: String? = null, block: suspend () -> Unit) {
    scope.launch {
        runCatching { block() }
            .onSuccess { ok?.let { onNotice(CaptureNotice(it)) } }
            .onFailure { if (it !is kotlinx.coroutines.CancellationException) onNotice(CaptureNotice(it.message ?: "Error", isError = true)) }
    }
}

/** Elapsed camera-side recording time, ticking locally between polls. */
@Composable
private fun pvElapsed(st: PvState): String =
    rememberElapsed(st.recordingSampledAt - (st.recordSeconds ?: 0) * 1000, st.recording)

/** Record / photo in the fullscreen view (the picture is the camera's own RTSP stream; files land on its SD card). */
@Composable
private fun PvFullscreenButtons(cam: PvCamera, arabic: Boolean, onNotice: (CaptureNotice) -> Unit) {
    val st by cam.state.collectAsState()
    val scope = rememberCoroutineScope()
    FilledTonalIconButton(enabled = st.connected && !st.busy, onClick = {
        pvRun(scope, onNotice, if (arabic) "تم التقاط صورة على بطاقة الكاميرا" else "Photo taken on the camera's SD card") { cam.takePhoto() }
    }) { Icon(Icons.Rounded.PhotoCamera, if (arabic) "التقاط صورة" else "Take photo") }
    FilledTonalIconButton(enabled = st.connected && !st.busy, onClick = { pvRun(scope, onNotice) { cam.setRecording(!st.recording) } }) {
        Icon(if (st.recording) Icons.Rounded.Stop else Icons.Rounded.FiberManualRecord, if (st.recording) (if (arabic) "إيقاف التسجيل" else "Stop recording") else (if (arabic) "تسجيل فيديو" else "Record video"), tint = HomeColors.Coral)
    }
}

/** LawMate PV (Novatek) camera: record / photo onto its SD card, settings, battery & card status, SD browser. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun PvControls(d: SmartDevice, cam: PvCamera, vm: CamHubViewModel, arabic: Boolean, onNotice: (CaptureNotice) -> Unit) {
    val st by cam.state.collectAsState()
    val paused by cam.streamPaused.collectAsState()
    val scope = rememberCoroutineScope()
    var sdOpen by remember(d.id) { mutableStateOf(false) }
    var confirmFormat by remember(d.id) { mutableStateOf(false) }
    val ready = d.isOnline && st.connected && !st.busy
    if (sdOpen) PvSdCardDialog(cam, d.displayName(arabic), arabic, onDismiss = { sdOpen = false }, onNotice = onNotice)
    Section(if (arabic) "كاميرا PV" else "PV camera", st.model ?: "Novatek") {
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(enabled = ready, onClick = { pvRun(scope, onNotice) { cam.setRecording(!st.recording) } }) {
                Icon(if (st.recording) Icons.Rounded.Stop else Icons.Rounded.FiberManualRecord, null, Modifier.size(18.dp), tint = HomeColors.Coral)
                Spacer(Modifier.width(6.dp))
                Text(if (st.recording) (if (arabic) "إيقاف " else "Stop ") + pvElapsed(st) else if (arabic) "تسجيل على البطاقة" else "Record to SD")
            }
            FilledTonalButton(enabled = ready && !st.recording, onClick = {
                pvRun(scope, onNotice, if (arabic) "تم التقاط صورة على بطاقة الكاميرا" else "Photo taken on the camera's SD card") { cam.takePhoto() }
            }) {
                Icon(Lucide.Camera, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (arabic) "صورة" else "Photo")
            }
            FilledTonalButton(enabled = d.isOnline && st.connected, onClick = { sdOpen = true }) {
                Icon(Lucide.Download, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (arabic) "بطاقة SD" else "SD card")
            }
        }
        if (paused || st.busy) Text(
            if (arabic) "يُرسَل الأمر للكاميرا… يتوقف البث المباشر لحظة ثم يعود." else "Sending to the camera… live view pauses for a moment, then reconnects.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary,
        )
        val s = st.settings
        val caps = st.capabilities
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            androidx.compose.material3.FilterChip(selected = s.micOn == true, enabled = ready, onClick = { pvRun(scope, onNotice) { cam.setMic(s.micOn != true) } },
                label = { Text(if (arabic) "الميكروفون في التسجيل" else "Record audio") })
            androidx.compose.material3.FilterChip(selected = s.datestampOn == true, enabled = ready, onClick = { pvRun(scope, onNotice) { cam.setDatestamp(s.datestampOn != true) } },
                label = { Text(if (arabic) "ختم التاريخ" else "Date stamp") })
            if (caps.motion) androidx.compose.material3.FilterChip(selected = s.motionOn == true, enabled = ready, onClick = { pvRun(scope, onNotice) { cam.setMotion(s.motionOn != true) } },
                label = { Text(if (arabic) "كشف الحركة" else "Motion detection") })
            if (caps.led) androidx.compose.material3.FilterChip(selected = st.ledOn == true, enabled = ready, onClick = { pvRun(scope, onNotice) { cam.setLed(st.ledOn != true) } },
                label = { Text(if (arabic) "ضوء الحالة (LED)" else "Status LED") })
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (arabic) "الدقة" else "Resolution", style = MaterialTheme.typography.labelMedium)
            caps.resolutions.forEachIndexed { i, label ->
                androidx.compose.material3.FilterChip(selected = s.resolution == i, enabled = ready && !st.recording,
                    onClick = { pvRun(scope, onNotice) { cam.setResolution(i) } }, label = { Text(label) })
            }
        }
        val fpsOptions = caps.fpsOptions(s.resolution)
        if (fpsOptions.size > 1) Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (arabic) "الإطارات" else "Frame rate", style = MaterialTheme.typography.labelMedium)
            fpsOptions.forEachIndexed { i, label ->
                androidx.compose.material3.FilterChip(selected = s.fps == i, enabled = ready && !st.recording,
                    onClick = { pvRun(scope, onNotice) { cam.setFps(i) } }, label = { Text(label) })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            com.camhub.app.ui.components.TextButton(enabled = ready, onClick = {
                pvRun(scope, onNotice, if (arabic) "تم ضبط ساعة الكاميرا" else "Camera clock set") { cam.syncTime() }
            }) { Text(if (arabic) "مزامنة الوقت" else "Sync time") }
            com.camhub.app.ui.components.TextButton(enabled = ready && !st.recording, onClick = { confirmFormat = true }) {
                Text(if (arabic) "تهيئة البطاقة" else "Format SD", color = MaterialTheme.colorScheme.error)
            }
        }
        listOfNotNull(
            (if (arabic) "الطراز: " else "Model: ") + (st.model ?: if (arabic) "غير معروف" else "unknown") + (st.family?.let { " · ${it.label}" } ?: ""),
            st.firmware?.let { (if (arabic) "البرنامج الثابت: " else "Firmware: ") + it },
            (if (arabic) "البطارية: " else "Battery: ") + when {
                st.family == com.camhub.app.integration.camera.pv.PvFamily.HISILICON && st.batteryPercent != null -> "${st.batteryPercent}%"
                else -> pvBatteryLabel(st.batteryLevel, arabic)
            } + if (st.charging == true && st.batteryLevel != 4) (if (arabic) " · قيد الشحن" else " · charging") else "",
            (if (arabic) "بطاقة SD: " else "SD card: ") + when {
                st.sdFull == true -> if (arabic) "ممتلئة" else "full"
                st.sdPresent == false -> if (arabic) "غير موجودة" else "not inserted"
                st.freeBytes != null && st.totalBytes != null && st.totalBytes!! > 0 ->
                    (if (arabic) "متاح " else "") + formatBytesShort(st.freeBytes!!) + (if (arabic) " من " else " free of ") + formatBytesShort(st.totalBytes!!)
                st.freeBytes != null -> formatBytesShort(st.freeBytes!!) + if (arabic) " متاح" else " free"
                else -> if (arabic) "غير معروف" else "unknown"
            },
            (if (arabic) "التسجيل: " else "Recording: ") + if (st.recording) (if (arabic) "يعمل " else "on · ") + pvElapsed(st) else (if (arabic) "متوقف" else "off"),
            if (!caps.events) (if (arabic) "الحالة تُحدَّث كل 15 ثانية" else "Status refreshes every 15 s")
            else if (st.eventsConnected) (if (arabic) "إشعارات الكاميرا: متصلة" else "Camera notifications: connected")
            else (if (arabic) "إشعارات الكاميرا (المنفذ 3333): غير متصلة" else "Camera notifications (port 3333): not connected"),
            if (arabic) "البث المباشر RTSP بلا صوت؛ يمكن تسجيل الصوت على البطاقة. التحدث عبر الكاميرا غير مدعوم." else "Live view is RTSP video without sound; audio can be recorded to the card. No talk-back.",
            if (!nativeVideoSupported) (if (arabic) "البث المباشر RTSP متاح على أندرويد؛ التحكم والبطاقة تعمل هنا." else "RTSP live view plays on Android; controls and the SD card work here.") else null,
        ).forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = if (st.sdFull == true && it.contains("SD")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) }
    }
    if (confirmFormat) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmFormat = false },
            title = { Text(if (arabic) "تهيئة بطاقة SD؟" else "Format the SD card?") },
            text = { Text(if (arabic) "سيُحذف كل ما على بطاقة الكاميرا نهائياً." else "Everything on the camera's card will be erased for good.") },
            confirmButton = {
                com.camhub.app.ui.components.TextButton(onClick = {
                    confirmFormat = false
                    pvRun(scope, onNotice, if (arabic) "تمت تهيئة البطاقة" else "SD card formatted") { cam.formatSd() }
                }) { Text(if (arabic) "تهيئة" else "Format", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { com.camhub.app.ui.components.TextButton(onClick = { confirmFormat = false }) { Text(if (arabic) "إلغاء" else "Cancel") } },
        )
    }
}
