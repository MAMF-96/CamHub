package com.camhub.app.ui.device

import com.camhub.app.ui.camera.HoldToTalkButton
import com.camhub.app.integration.camera.CameraTalks
import com.camhub.app.ui.camera.decodeJpeg
import com.camhub.app.integration.camera.pv.PvFamily
import com.camhub.app.media.MediaItem
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.key
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Flip
import androidx.compose.material.icons.rounded.FlipCameraAndroid
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Timelapse
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.OpenWith
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Rotate90DegreesCw
import androidx.compose.material.icons.rounded.SdCard
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.camhub.app.integration.camera.CameraExtras
import com.camhub.app.integration.camera.CameraFileCards
import com.camhub.app.integration.camera.CameraFiles
import com.camhub.app.integration.camera.RecordedCameras
import com.camhub.app.ui.camera.RecordingsPanel
import com.camhub.app.ui.camera.Replay
import kotlinx.datetime.LocalTime
import com.camhub.app.integration.camera.ExtraControl
import com.camhub.app.integration.camera.PtzCameras
import com.camhub.app.integration.camera.pv.PvCamera
import com.camhub.app.integration.camera.pv.PvCameras
import com.camhub.app.integration.camera.pv.PvState
import com.camhub.app.integration.camera.redactCredentials
import com.camhub.app.integration.camera.runCatchingCancellable
import com.camhub.app.integration.camera.v720.V720Streams
import com.camhub.app.media.MediaLibrary
import com.camhub.app.media.cameraOfFileName
import com.camhub.app.media.captureFileName
import com.camhub.app.media.captureStamp
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.IntegrationHealth
import com.camhub.app.model.RoomId
import com.camhub.app.model.SmartDevice
import com.camhub.app.presentation.CamHubViewModel
import com.camhub.app.ui.camera.CameraFeedView
import com.camhub.app.ui.camera.CameraRecorder
import com.camhub.app.ui.camera.CameraView
import com.camhub.app.ui.camera.CaptureNotice
import com.camhub.app.ui.camera.CaptureNoticeBar
import com.camhub.app.ui.camera.ExtraControlRow
import com.camhub.app.ui.camera.LocalNightBoost
import com.camhub.app.ui.camera.PtzControls
import com.camhub.app.ui.camera.PvSdCardDialog
import com.camhub.app.ui.camera.RecordingBadge
import com.camhub.app.ui.camera.V720Controls
import com.camhub.app.ui.camera.V720DayNight
import com.camhub.app.ui.camera.V720Part
import com.camhub.app.ui.camera.WatchControls
import com.camhub.app.ui.camera.captureScope
import com.camhub.app.ui.camera.formatBytesShort
import com.camhub.app.ui.camera.issueText
import com.camhub.app.ui.camera.pvBatteryLabel
import com.camhub.app.ui.camera.rememberCameraFeed
import com.camhub.app.ui.camera.rememberPlayerFeed
import com.camhub.app.ui.camera.rememberReplayFeed
import com.camhub.app.ui.camera.rememberElapsed
import com.camhub.app.ui.camera.rememberTalkController
import com.camhub.app.ui.camera.savePhoto
import com.camhub.app.ui.camera.toNotice
import com.camhub.app.ui.camera.zoomable
import com.camhub.app.ui.cameras.SystemBackHandler
import com.camhub.app.ui.components.FilledTonalButton
import com.camhub.app.ui.strings.LocalStrings
import com.camhub.app.ui.camera.isArabic
import com.camhub.app.ui.theme.CamHubTheme
import com.camhub.app.ui.theme.HomeColors
import com.camhub.app.ui.theme.LocalGlass
import com.camhub.app.ui.theme.Lucide
import com.camhub.app.ui.theme.glassStyle
import com.camhub.app.ui.theme.mono
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * One camera, black in both themes: the live picture stays on top with photo, video, sound and talk right below it; everything
 * else this very camera can do is stacked under that, ready to use. Full page on phones ([backArrow]), side panel on wide
 * screens, where [onFullscreen] switches the panel to the whole window and back.
 */
@Composable
fun CameraPage(
    device: SmartDevice, vm: CamHubViewModel, arabic: Boolean, onClose: () -> Unit, modifier: Modifier = Modifier,
    backArrow: Boolean = true, fullscreen: Boolean = false, onFullscreen: (() -> Unit)? = null,
) {
    CamHubTheme(dark = true, arabic) {
        CompositionLocalProvider(LocalGlass provides glassStyle(true), LocalContentColor provides Color.White) {
            Page(device, vm, arabic, onClose, modifier, backArrow, fullscreen, onFullscreen)
        }
    }
}

private const val SETTINGS = "settings"

@Composable
private fun Page(
    d: SmartDevice, vm: CamHubViewModel, arabic: Boolean, onClose: () -> Unit, modifier: Modifier,
    backArrow: Boolean, fullscreen: Boolean, onFullscreen: (() -> Unit)?,
) {
    fun t(en: String, ar: String) = if (arabic) ar else en
    var muted by remember(d.id) { mutableStateOf(true) }
    var boost by remember(d.id) { mutableStateOf(false) }
    var notice by remember(d.id) { mutableStateOf<CaptureNotice?>(null) }
    var localFull by remember(d.id) { mutableStateOf(false) }
    val full = if (onFullscreen != null) fullscreen else localFull
    fun toggleFull() { if (onFullscreen != null) onFullscreen() else localFull = !localFull }
    var busy by remember(d.id) { mutableStateOf(emptySet<String>()) }
    var sure by remember(d.id) { mutableStateOf<ExtraControl.Action?>(null) }
    val scroll = key(d.id) { rememberScrollState() }
    var toSettings by remember(d.id) { mutableStateOf(0) }
    // Groups that are folded out.
    var opened by remember(d.id) { mutableStateOf(emptySet<String>()) }
    var replay by remember(d.id) { mutableStateOf<Replay?>(null) }
    var replayed by remember(replay) { mutableStateOf(0L) }
    var files by remember(d.id) { mutableStateOf<CameraFiles?>(null) }
    var newest by remember(d.id) { mutableStateOf<MediaItem?>(null) }
    var last by remember(d.id) { mutableStateOf<ImageBitmap?>(null) }
    val statuses by vm.integrations.collectAsState()
    val health = statuses.firstOrNull { d.id.startsWith("${it.config.id}:") }?.health
    val scope = rememberCoroutineScope()
    val flash = remember { Animatable(0f) }
    val name = d.displayName(arabic)
    val native = d.streamKind == CameraStreamKind.RTSP || d.streamKind == CameraStreamKind.HLS
    val v720 = d.streamKind == CameraStreamKind.V720

    // Half-duplex talk-back: the camera's own audio is muted while the mic button is held.
    val talk = rememberTalkController(d.id)
    // Above the layout: turning the phone or opening a panel never touches the stream or a recording.
    val feed = rememberCameraFeed(d, muted || talk.talking, maxFps = 30)
    val replayFeed = rememberReplayFeed(d, replay, muted || talk.talking) { replayed = it }
    val canListen = if (replayFeed != null) replayFeed.audio != null else (native && d.hasAudio != false) || feed?.audio != null
    val talkIssue = talk.issue
    val recorder = remember(d.id) { CameraRecorder() }
    val shown = rememberPlayerFeed(d, recorder.recording)
    LaunchedEffect(talkIssue) { if (talkIssue != null) talk.issueText(arabic)?.let { notice = CaptureNotice(it, isError = true) } }

    // Leaving mid-recording still saves the clip (reported through the app snackbar).
    DisposableEffect(recorder) {
        onDispose {
            if (recorder.recording) captureScope.launch {
                val r = recorder.stop()
                vm.notify(r.toNotice(arabic, t("Video", "الفيديو")).text, r.isFailure)
            }
        }
    }

    val pv by remember(d.id) { PvCameras.observe(d.id) }.collectAsState(PvCameras.get(d.id))
    val pvState = remember(pv) { pv?.state ?: MutableStateFlow(null) }.collectAsState().value
    val recordings by remember(d.id) { RecordedCameras.observe(d.id) }.collectAsState(RecordedCameras.get(d.id))
    val card by remember(d.id) { CameraFileCards.observe(d.id) }.collectAsState(CameraFileCards.get(d.id))
    val ptz by remember(d.id) { PtzCameras.observe(d.id) }.collectAsState(PtzCameras.get(d.id))
    val extra by remember(d.id) { CameraExtras.observe(d.id) }.collectAsState(CameraExtras.get(d.id))
    val extras by remember(extra) { extra?.controls ?: MutableStateFlow(emptyList()) }.collectAsState()
    val speaker by remember(d.id) { CameraTalks.observe(d.id) }.collectAsState(CameraTalks.get(d.id))
    val v720Info = remember(d.id) { V720Streams.observe(d.id) }.collectAsState(V720Streams.get(d.id)).value.let { st -> remember(st) { st?.info ?: MutableStateFlow(null) }.collectAsState().value }

    // Once they are folded out, which makes the list longer.
    LaunchedEffect(toSettings) { if (toSettings > 0) { repeat(3) { withFrameNanos { } }; scroll.scrollTo(scroll.maxValue) } }

    fun tell(n: CaptureNotice) { notice = n }
    val mine = remember(name) { cameraOfFileName(captureFileName(name, captureStamp(), "jpg")) }
    // Again after every notice: something may have been saved.
    LaunchedEffect(mine, notice) {
        newest = MediaLibrary.list().filter { cameraOfFileName(it.name) == mine }.maxByOrNull { it.modifiedMs }
        last = newest?.let { MediaLibrary.thumbnail(it) }?.let { decodeJpeg(it) }
    }
    fun ask(en: String, ar: String, block: suspend () -> Unit) {
        scope.launch { runCatchingCancellable { block() }.onFailure { notice = CaptureNotice(t(en, ar) + ": " + (it.message ?: ""), isError = true) } }
    }
    fun set(key: String, value: Int = 1) {
        val e = extra ?: return
        busy += key
        ask("Camera didn't change the setting", "لم تغيّر الكاميرا الإعداد") { try { e.set(key, value) } finally { busy -= key } }
    }
    LaunchedEffect(extra) { extra?.let { e -> ask("Couldn't read the camera's settings", "تعذّرت قراءة إعدادات الكاميرا") { e.refresh() } } }

    // ---- shutter: PV cameras take the picture themselves, onto their card
    val pvReady = d.isOnline && pvState?.connected == true && !pvState.busy
    // Action cameras seen only through the player: the same by way of their own controls.
    val ownPhoto = feed == null && d.isOnline && extras.any { it.key == "photo" }
    val ownRecord = if (feed == null && d.isOnline) extras.firstOrNull { it.key == "record" } as? ExtraControl.Toggle else null
    // What the phone itself can save. PV cameras do it on their card.
    val source = replayFeed ?: feed ?: shown.takeIf { native && pv == null && d.isOnline }
    val canPhoto = source != null || ownPhoto || (pvReady && pvState?.recording != true)
    val canRecord = source?.canRecord == true || ownRecord != null || pvReady
    val recording = recorder.recording || ownRecord?.on == true || (feed == null && pvState?.recording == true)
    fun photo() {
        scope.launch { flash.snapTo(0.7f); flash.animateTo(0f, tween(250)) }
        val f = source
        if (ownPhoto) ask("The camera took no photo", "لم تلتقط الكاميرا صورة") { extra?.set("photo"); notice = CaptureNotice(t("Photo taken on the camera", "تم التقاط صورة على الكاميرا")) }
        else if (f != null) scope.launch {
            notice = runCatching { savePhoto(f, name, vm.stampCaptures) }.toNotice(arabic, t("Photo", "الصورة"))
        } else pv?.let { cam -> pvRun(scope, ::tell, t("Photo taken on the camera's SD card", "تم التقاط صورة على بطاقة الكاميرا")) { cam.takePhoto() } }
    }
    fun toggleRecord() {
        val f = source
        // stop() runs on captureScope so leaving the screen mid-save can't cancel it half-way.
        if (recorder.recording) scope.launch { notice = captureScope.async { recorder.stop() }.await().toNotice(arabic, t("Video", "الفيديو")) }
        else if (ownRecord != null) set("record", if (ownRecord.on) 0 else 1)
        else if (f == null) pv?.let { cam -> pvRun(scope, ::tell) { cam.setRecording(!cam.state.value.recording) } }
        else recorder.start(f, name, vm.stampCaptures, vm.soundInVideos) { r -> notice = r.toNotice(arabic, t("Video", "الفيديو")) }
    }
    fun openLast() {
        val item = newest
        // PV cameras save onto their own card.
        if (feed == null && pv != null) files = pv
        else if (item == null) notice = CaptureNotice(t("No photo or video of this camera yet", "لا صور أو فيديو من هذه الكاميرا بعد"))
        else if (!MediaLibrary.canOpen || !MediaLibrary.open(item)) notice = CaptureNotice(t("No app on this phone opens ", "لا تطبيق على هذا الهاتف يفتح ") + item.name, isError = true)
    }

    // One video holds either: the live picture or a recording.
    LaunchedEffect(replay) { if (recorder.recording) notice = captureScope.async { recorder.stop() }.await().toNotice(arabic, t("Video", "الفيديو")) }
    SystemBackHandler { if (full) toggleFull() else if (replay != null) replay = null else onClose() }

    // A quick drop mends itself: only what lasts is worth a word over a good picture.
    val error = if (replayFeed != null) null else feed?.error
    var problem by remember(feed) { mutableStateOf<String?>(null) }
    LaunchedEffect(error) { problem = null; if (error != null) { delay(3_000); problem = error } }

    sure?.let { c ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { sure = null },
            title = { Text((if (arabic) c.labelAr else c.label) + t("?", "؟")) },
            confirmButton = { com.camhub.app.ui.components.TextButton(onClick = { sure = null; set(c.key) }) { Text(if (arabic) c.labelAr else c.label) } },
            dismissButton = { com.camhub.app.ui.components.TextButton(onClick = { sure = null }) { Text(t("Cancel", "إلغاء")) } },
        )
    }
    files?.let { PvSdCardDialog(it, name, arabic, onDismiss = { files = null }, onNotice = ::tell) }

    @Composable
    fun Top() = Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { if (full) toggleFull() else onClose() }) { Icon(if (backArrow) Lucide.ArrowLeft else Lucide.X, if (backArrow) t("Back", "رجوع") else LocalStrings.current.close) }
        Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
            Text(name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!d.isOnline) Text(LocalStrings.current.offline, fontSize = 11.sp, color = HomeColors.Coral)
        }
        IconButton(onClick = { if (full) toggleFull(); opened += SETTINGS; toSettings++ }) {
            Icon(Lucide.Settings, t("Camera settings", "إعدادات الكاميرا"), Modifier.size(20.dp))
        }
        BatteryBadge(d, pvState, arabic)
    }

    @Composable
    fun StatusCard() {
        if (d.isOnline) return
        val why = health as? IntegrationHealth.Failed
        // Those two try again by themselves all the time.
        val button = pv == null && !v720
        if (why == null && !button) return
        com.camhub.app.ui.components.GlassPanel(Modifier.fillMaxWidth(), strong = true) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (why != null) Text(redactCredentials(why.message), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)
                if (button) FilledTonalButton(onClick = { vm.reconnect(d.id) }, enabled = why != null) { Text(if (why != null) t("Reconnect", "إعادة الاتصال") else t("Connecting…", "جارٍ الاتصال…")) }
            }
        }
    }

    @Composable
    fun Picture(modifier: Modifier) = Box(modifier) {
        CompositionLocalProvider(LocalNightBoost provides boost) {
            val zoomed = Modifier.fillMaxSize().zoomable(d.id)
            // Recorders often keep a picture at half its width (960 x 1080).
            if (replayFeed != null) CameraFeedView(replayFeed, zoomed, if (replayFeed.frame?.let { it.width < it.height } == true && d.look.turn % 180 == 0) ContentScale.FillBounds else ContentScale.Fit)
            else if (feed != null) CameraFeedView(feed, zoomed, quiet = feed.frame != null) else CameraView(d, zoomed, muted = muted, playerFeed = shown)
        }
        if (flash.value > 0f) Box(Modifier.fillMaxSize().background(Color.White.copy(alpha = flash.value)))
        // Below the name, which lies on the picture then.
        val badge = Modifier.align(Alignment.TopCenter).padding(top = if (full) 66.dp else 10.dp)
        RecordingBadge(recorder, arabic, badge)
        replay?.let { r ->
            val at = LocalTime.fromSecondOfDay(r.at(replayed).time.toSecondOfDay())
            Text(
                t("Recording", "تسجيل") + " ${r.from.date} $at", badge.clip(RoundedCornerShape(12.dp)).background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 10.dp, vertical = 4.dp),
                style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
            )
        }
        if (feed == null && pvState?.recording == true) Text(
            "● REC " + pvElapsed(pvState), badge.clip(RoundedCornerShape(12.dp)).background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 10.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
        )
        // Clear of the button beside it.
        Column(Modifier.align(Alignment.BottomCenter).widthIn(max = 560.dp).padding(start = 8.dp, end = 56.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (full) StatusCard()
            if (feed?.frame != null) problem?.let {
                Text(it, Modifier.clip(RoundedCornerShape(8.dp)).background(Color.Black.copy(alpha = 0.6f)).padding(8.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
            }
            CaptureNoticeBar(notice, arabic, onDismiss = { notice = null }, Modifier.fillMaxWidth())
        }
        IconButton(onClick = ::toggleFull, Modifier.align(Alignment.BottomEnd).padding(4.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.45f))) {
            Icon(if (full) Icons.Rounded.FullscreenExit else Lucide.Maximize, if (full) t("Exit fullscreen", "إغلاق ملء الشاشة") else t("Fullscreen", "ملء الشاشة"), Modifier.size(20.dp))
        }
    }

    @Composable
    fun Options() {
        StatusCard()
        // The big buttons do these two already.
        val own = extras.filterNot { it.key == "photo" && ownPhoto || it.key == "record" && ownRecord != null }
        Card {
            Tiles(buildList {
                own.forEach { c ->
                    val label = if (arabic) c.labelAr else c.label
                    if (c is ExtraControl.Toggle) add(Tile(extraIcon(c), label, d.isOnline, c.key in busy, on = c.on) { set(c.key, if (c.on) 0 else 1) })
                    if (c is ExtraControl.Action) add(Tile(extraIcon(c), label, d.isOnline, c.key in busy) { if (c.key == "reboot" || c.key == "sleep") sure = c else set(c.key) })
                }
                add(Tile(Lucide.Moon, t("Night boost", "تفتيح ليلي"), on = boost) { boost = !boost })
                add(Tile(Icons.Rounded.Flip, t("Mirror", "مرآة"), on = d.look.mirror) { vm.setLook(d.id, d.look.copy(mirror = !d.look.mirror)) })
                add(Tile(Icons.Rounded.Rotate90DegreesCw, t("Rotate", "تدوير"), note = if (d.look.turn != 0) "${d.look.turn}°" else null) { vm.setLook(d.id, d.look.turned()) })
            })
        }
        val values = own.filter { it is ExtraControl.Choice || it is ExtraControl.Slider }
        if (values.isNotEmpty()) Card { values.forEach { c -> key(c.key) { ExtraControlRow(c, d.isOnline, c.key in busy, arabic, ::set) } } }

        val watching = vm.guardSettings.collectAsState().value.cameras[d.id]?.active == true
        @Composable
        fun Group(id: String, title: String, icon: ImageVector, note: String? = null, content: @Composable () -> Unit) =
            Fold(title, icon, note, id in opened, { opened = if (id in opened) opened - id else opened + id }, content = content)
        @Composable
        fun V720(part: V720Part, icon: ImageVector) = Group("v720" + part.name, t(part.label, part.labelAr), icon) { V720Controls(d, vm, arabic, talk, part, onNotice = ::tell) }

        if (ptz != null) Group("move", t("Move", "تحريك"), Icons.Rounded.OpenWith) { PtzControls(d.id, d.isOnline, arabic, onNotice = ::tell) }
        if (v720 && v720Info?.hasPtz == true) V720(V720Part.MOVE, Icons.Rounded.OpenWith)
        if (v720) { Group("night", t("Night", "ليلي"), Lucide.Moon) { V720DayNight(d, vm, arabic) }; V720(V720Part.IMAGE, Lucide.Image) }
        pv?.let { cam -> Group("pv", t("Camera", "الكاميرا"), Icons.Rounded.Tune) { PvControls(d, cam, arabic, onNotice = ::tell) } }
        (pv ?: card)?.let { c ->
            // Opens the files at once: there is nothing else to it.
            Fold(t("SD card", "بطاقة SD"), Icons.Rounded.SdCard, null, null, { files = c }, enabled = d.isOnline && (pv == null || pvState?.connected == true)) { }
        }
        recordings?.let { r -> Group("recordings", t("Recordings", "التسجيلات"), Icons.Rounded.VideoLibrary, t("On the recorder", "على المسجل")) { RecordingsPanel(r, replay, replayed / 1000, arabic) { replay = it } } }
        Group("auto", t("Automatic", "تلقائي"), Icons.Rounded.NotificationsActive, if (watching) t("On", "يعمل") else t("Off", "متوقف")) { WatchControls(d, vm, arabic, onNotice = ::tell) }
        if (v720) {
            V720(V720Part.DETECTION, Icons.Rounded.NotificationsActive); V720(V720Part.CARD, Icons.Rounded.SdCard); V720(V720Part.TALK, Icons.Rounded.Mic)
            V720(V720Part.LIVE, Lucide.Video); V720(V720Part.NETWORK, Icons.Rounded.Wifi); V720(V720Part.SYSTEM, Icons.Rounded.Tune); V720(V720Part.MORE, Icons.Rounded.MoreHoriz)
        }
        Group(SETTINGS, t("Settings", "الإعدادات"), Lucide.Settings) { PageSettings(d, source === shown && ownRecord == null && d.hasAudio != false, feed?.canRecord == false, vm, arabic) }
    }

    // The shutter in the middle, whatever this camera has beside it.
    val lastPhoto = @Composable {
        Box(
            Modifier.size(48.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.14f)).clickable(onClickLabel = t("Last photo", "آخر صورة"), onClick = ::openLast)
                .semantics { contentDescription = t("Last photo", "آخر صورة") },
            contentAlignment = Alignment.Center,
        ) { last?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) } ?: Icon(Lucide.Image, null, Modifier.size(20.dp)) }
    }
    val shutter = @Composable {
        Box(
            Modifier.size(64.dp).clip(CircleShape).border(3.dp, Color.White.copy(alpha = if (canPhoto) 1f else 0.3f), CircleShape)
                .clickable(enabled = canPhoto, role = Role.Button, onClick = ::photo).semantics { contentDescription = t("Photo", "صورة") },
            contentAlignment = Alignment.Center,
        ) { Box(Modifier.size(52.dp).clip(CircleShape).background(Color.White.copy(alpha = if (canPhoto) 1f else 0.3f))) }
    }
    val video = @Composable {
        val able = (canRecord || recording) && !recorder.saving
        Box(
            Modifier.size(48.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.14f)).clickable(enabled = able, role = Role.Button, onClick = ::toggleRecord)
                .semantics { contentDescription = if (recording) t("Stop recording", "إيقاف التسجيل") else t("Record", "تسجيل") },
            contentAlignment = Alignment.Center,
        ) { Box(Modifier.size(if (recording) 18.dp else 22.dp).clip(if (recording) RoundedCornerShape(4.dp) else CircleShape).background(HomeColors.Coral.copy(alpha = if (able) 1f else 0.3f))) }
    }

    val sound = @Composable {
        if (canListen) IconButton(onClick = { muted = !muted }, Modifier.size(48.dp).clip(CircleShape).background(Color.White.copy(alpha = if (muted) 0.14f else 0.32f))) {
            Icon(if (muted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp, if (muted) t("Listen", "استماع") else t("Mute", "كتم"), Modifier.size(22.dp))
        }
    }
    val speak = @Composable { if (v720 || speaker != null) HoldToTalkButton(talk, arabic, Modifier.sizeIn(48.dp, 48.dp), enabled = d.isOnline, compact = true) }
    val actions = listOf(lastPhoto, sound, shutter, speak, video)
    @Composable
    fun ActionRow() = Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        actions.forEach { Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { it() } }
    }

    // Moved, not made anew, when the phone turns: a player, the zoom and an open dialog live in it.
    val draw = rememberUpdatedState<@Composable (Modifier) -> Unit> { m -> Picture(m) }
    val picture = remember { movableContentOf<Modifier> { m -> draw.value(m) } }
    val list = rememberUpdatedState<@Composable (Modifier) -> Unit> { m ->
        // All of it at once, not lazy: scrolling must never take away a key that is held.
        Column(m.verticalScroll(scroll).padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { Options() }
    }
    val options = remember { movableContentOf<Modifier> { m -> list.value(m) } }
    BoxWithConstraints(modifier.fillMaxSize().background(Color.Black)) {
        val wide = maxWidth > maxHeight
        when {
            full -> {
                picture(Modifier.fillMaxSize().padding(end = if (wide) 80.dp else 0.dp, bottom = if (wide) 0.dp else 84.dp))
                Box(Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.35f))) { Top() }
                if (wide) Column(Modifier.align(Alignment.CenterEnd).width(80.dp).fillMaxHeight().padding(top = 56.dp, bottom = 8.dp), verticalArrangement = Arrangement.SpaceEvenly, horizontalAlignment = Alignment.CenterHorizontally) { actions.asReversed().forEach { it() } }
                else Box(Modifier.align(Alignment.BottomCenter)) { ActionRow() }
            }
            wide -> Row(Modifier.fillMaxSize()) {
                Column(Modifier.weight(1f).fillMaxHeight()) { Top(); picture(Modifier.fillMaxWidth().weight(1f)); ActionRow() }
                options(Modifier.width(minOf(this@BoxWithConstraints.maxWidth * 0.45f, 400.dp)).fillMaxHeight())
            }
            else -> Column(Modifier.fillMaxSize()) {
                Top()
                picture(Modifier.fillMaxWidth().height(minOf(this@BoxWithConstraints.maxWidth * 9 / 16, this@BoxWithConstraints.maxHeight * 0.4f)))
                ActionRow()
                options(Modifier.fillMaxWidth().weight(1f))
            }
        }
    }
}

@Composable
private fun Card(content: @Composable () -> Unit) =
    com.camhub.app.ui.components.GlassPanel(Modifier.fillMaxWidth(), strong = true, contentPadding = 8.dp) { Column(verticalArrangement = Arrangement.spacedBy(4.dp)) { content() } }

/** One line; a tap folds its [content] out below. [open] = null: it only does something ([onClick]). */
@Composable
private fun Fold(title: String, icon: ImageVector, note: String?, open: Boolean?, onClick: () -> Unit, enabled: Boolean = true, content: @Composable () -> Unit) =
    com.camhub.app.ui.components.GlassPanel(Modifier.fillMaxWidth(), strong = true, contentPadding = 0.dp) {
        Column {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = enabled, role = Role.Button, onClick = onClick).alpha(if (enabled) 1f else 0.4f)
                    .semantics { if (open == true) collapse { onClick(); true } else if (open == false) expand { onClick(); true } }.padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                if (note != null) Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Icon(if (open == null) Icons.AutoMirrored.Rounded.KeyboardArrowRight else if (open) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (open == true) Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
        }
    }

/** A switch when [on] is given, a button otherwise. */
private class Tile(val icon: ImageVector, val label: String, val enabled: Boolean = true, val busy: Boolean = false, val on: Boolean? = null, val note: String? = null, val act: () -> Unit)

/** Like a phone's quick settings: as many in a row as fit, fewer with large letters. */
@Composable
private fun Tiles(tiles: List<Tile>) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    val inRow = (maxWidth / (84.dp * LocalDensity.current.fontScale)).toInt().coerceIn(2, 6)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        tiles.chunked(inRow).forEach { row ->
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { TileView(it, Modifier.weight(1f).fillMaxHeight()) }
                repeat(inRow - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun TileView(o: Tile, modifier: Modifier) {
    val able = o.enabled && !o.busy
    val on = o.on == true
    val wait = if (LocalStrings.current.isArabic) "جارٍ التطبيق…" else "Applying…"
    val primary = MaterialTheme.colorScheme.primary
    Column(
        modifier.clip(RoundedCornerShape(12.dp)).background(if (on) primary.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.06f))
            .border(1.dp, if (on) primary else Color.Transparent, RoundedCornerShape(12.dp))
            .then(if (o.on != null) Modifier.toggleable(on, able, Role.Switch) { o.act() } else Modifier.clickable(able, role = Role.Button, onClick = o.act))
            .semantics { if (o.busy) stateDescription = wait }
            .heightIn(min = 60.dp).padding(horizontal = 4.dp, vertical = 8.dp).alpha(if (o.enabled) 1f else 0.4f),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        if (o.busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        else Icon(o.icon, null, Modifier.size(20.dp), tint = if (on) primary else Color.White)
        Text(o.label, fontSize = 11.sp, lineHeight = 13.sp, textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis)
        if (o.note != null) Text(o.note, fontSize = 11.sp, lineHeight = 13.sp, color = primary)
    }
}

/** Next to each other as far as there is room. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun Buttons(content: @Composable () -> Unit) =
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) { content() }

/** What the camera says about its battery; mains cameras say nothing and show nothing. */
@Composable
private fun BatteryBadge(d: SmartDevice, pv: PvState?, arabic: Boolean) {
    val percent = d.batteryPercent ?: pv?.batteryPercent
    val charging = pv?.charging == true || pv?.batteryLevel == 4
    // These PV models only know full / medium / low / empty: the percentage is rough.
    val levels = pv != null && pv.family != PvFamily.HISILICON
    val text = percent?.let { if (levels) "~$it%" else "$it%" } ?: pv?.batteryLevel?.let { pvBatteryLabel(it, arabic) } ?: return
    val low = pv?.batteryLevel == 2 || pv?.batteryLevel == 3 || (percent != null && percent < 20)
    val what = (if (arabic) "بطارية الكاميرا " else "Camera battery ") + text
    Row(Modifier.padding(start = 4.dp).semantics(mergeDescendants = true) { contentDescription = what }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        val color = if (low) HomeColors.Coral else Color.White
        Icon(if (charging) Icons.Rounded.BatteryChargingFull else if (low) Lucide.BatteryLow else Lucide.Battery, null, Modifier.size(18.dp), tint = color)
        Text(text, color = color, fontFamily = mono, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

private fun extraIcon(c: ExtraControl): ImageVector = when {
    c.key == "record" -> Lucide.CircleDot
    c.key == "photo" -> Lucide.Camera
    c.key == "sleep" -> Icons.Rounded.PowerSettingsNew
    c.key == "reboot" -> Icons.Rounded.RestartAlt
    c.key == "timelapse" -> Icons.Rounded.Timelapse
    c.key == "motion" -> Icons.Rounded.NotificationsActive
    c.key == "FLIP" -> Icons.Rounded.FlipCameraAndroid
    c.key == "locate" -> Icons.AutoMirrored.Rounded.VolumeUp
    c.key == "ir" || "night" in c.key -> Lucide.Moon
    c.key == "quality" || c.key == "framesize" -> Icons.Rounded.HighQuality
    listOf("light", "led", "torch", "white").any { it in c.key } -> Icons.Rounded.Lightbulb
    else -> Icons.Rounded.Tune
}

/** Name and room, turning off, and what is known about the connection. */
@Composable
private fun PageSettings(d: SmartDevice, silentVideos: Boolean, photosOnly: Boolean, vm: CamHubViewModel, arabic: Boolean) {
    var editing by remember(d.id) { mutableStateOf(false) }
    var turningOff by remember(d.id) { mutableStateOf(false) }
    if (editing) CameraEditDialog(d, arabic, onSave = { n, r -> vm.updateDevice(d.id, n, r); editing = false }, onDismiss = { editing = false })
    if (turningOff) TurnOffDialog(d, vm, arabic) { turningOff = false }
    Buttons {
        FilledTonalButton(onClick = { editing = true }) {
            Icon(Lucide.Pencil, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text(if (arabic) "الاسم والغرفة" else "Name & room")
        }
        FilledTonalButton(onClick = { turningOff = true }) {
            Icon(Icons.Rounded.PowerSettingsNew, null, Modifier.size(18.dp), tint = HomeColors.Coral); Spacer(Modifier.width(6.dp)); Text(if (arabic) "إيقاف الكاميرا" else "Turn off")
        }
    }
    listOfNotNull(
        listOf(d.ipAddress, d.model.orEmpty(), d.firmwareVersion.orEmpty()).filter { it.isNotBlank() }.joinToString(" · ").ifEmpty { null },
        d.streamUrl?.let { (if (arabic) "الفيديو: " else "Video: ") + redactCredentials(it) },
        d.snapshotUrl?.let { (if (arabic) "اللقطة: " else "Snapshot: ") + redactCredentials(it) },
        if (photosOnly) (if (arabic) "هذه الكاميرا تعطي لقطات فقط: التقاط الصور متاح، وتسجيل الفيديو غير متاح." else "This camera gives snapshots only: photos work, video recording doesn't.") else null,
        if (silentVideos) (if (arabic) "الفيديو المسجل من هذه الكاميرا على الهاتف يُحفظ بلا صوت." else "Videos you record from this camera on the phone have no sound.") else null,
    ).forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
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

/** Powers a V720 off; every other camera can only be let go by the app: no network command switches it off. */
@Composable
private fun TurnOffDialog(d: SmartDevice, vm: CamHubViewModel, arabic: Boolean, onDismiss: () -> Unit) {
    val v720 = d.streamKind == CameraStreamKind.V720
    // One server can bring several cameras; they stop together.
    val together = vm.cameras.collectAsState().value.filter { it.id != d.id && it.id.substringBefore(':') == d.id.substringBefore(':') }.joinToString { it.displayName(arabic) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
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
                if (v720) com.camhub.app.ui.components.TextButton(enabled = d.isOnline, onClick = { onDismiss(); vm.powerOff(d.id) }) {
                    Text(if (arabic) "إطفاء الكاميرا" else "Power off", color = MaterialTheme.colorScheme.error)
                }
                com.camhub.app.ui.components.TextButton(onClick = { onDismiss(); vm.setIntegrationEnabled(d.id.substringBefore(':'), false) }) { Text(if (arabic) "إيقاف في التطبيق" else "Stop in app") }
            }
        },
        dismissButton = { com.camhub.app.ui.components.TextButton(onClick = onDismiss) { Text(if (arabic) "إلغاء" else "Cancel") } },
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

/** LawMate PV camera: settings, battery and card status. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun PvControls(d: SmartDevice, cam: PvCamera, arabic: Boolean, onNotice: (CaptureNotice) -> Unit) {
    val st by cam.state.collectAsState()
    val paused by cam.streamPaused.collectAsState()
    val scope = rememberCoroutineScope()
    var confirmFormat by remember(d.id) { mutableStateOf(false) }
    val ready = d.isOnline && st.connected && !st.busy
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
        Buttons {
            Text(if (arabic) "الدقة" else "Resolution", style = MaterialTheme.typography.labelMedium)
            caps.resolutions.forEachIndexed { i, label ->
                androidx.compose.material3.FilterChip(selected = s.resolution == i, enabled = ready && !st.recording,
                    onClick = { pvRun(scope, onNotice) { cam.setResolution(i) } }, label = { Text(label) })
            }
        }
        val fpsOptions = caps.fpsOptions(s.resolution)
        if (fpsOptions.size > 1) Buttons {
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
