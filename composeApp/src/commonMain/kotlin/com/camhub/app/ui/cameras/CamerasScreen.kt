package com.camhub.app.ui.cameras

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import com.camhub.app.ui.components.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.camhub.app.integration.net.platformSupportsLocalHub
import com.camhub.app.media.MediaItem
import com.camhub.app.media.MediaLibrary
import com.camhub.app.media.MediaSaver
import com.camhub.app.media.groupMediaByCamera
import com.camhub.app.model.RoomId
import com.camhub.app.model.SmartDevice
import com.camhub.app.model.onlineCameraCount
import com.camhub.app.presentation.CamHubViewModel
import com.camhub.app.ui.camera.CameraFeedView
import com.camhub.app.ui.camera.CameraRecorder
import com.camhub.app.ui.camera.CameraThumbnail
import com.camhub.app.ui.camera.RecordingBadge
import com.camhub.app.ui.camera.captureScope
import com.camhub.app.ui.camera.rememberCameraFeed
import com.camhub.app.ui.camera.savePhoto
import com.camhub.app.ui.camera.toNotice
import com.camhub.app.ui.components.GlassPanel
import com.camhub.app.ui.device.CameraPanel
import com.camhub.app.ui.discovery.NewCamerasCard
import com.camhub.app.ui.settings.AddCameraFlow
import com.camhub.app.ui.settings.IntegrationRow
import com.camhub.app.ui.strings.LocalStrings
import com.camhub.app.ui.theme.HomeColors
import com.camhub.app.ui.theme.LocalGlass
import com.camhub.app.ui.theme.Lucide
import com.camhub.app.ui.theme.mono
import com.camhub.app.ui.components.PillButton
import com.camhub.app.ui.components.PillStyle
import com.camhub.app.ui.components.SegmentedTabs
import androidx.compose.foundation.border
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/**
 * The Cameras tab: live grid, discovery card, media library. Phones show a camera full-page (with back);
 * wide layouts keep the camera in the side inspector (see App.kt) and this screen stays the grid.
 */
@Composable
fun CamerasScreen(vm: CamHubViewModel, arabic: Boolean, expanded: Boolean) {
    val selected by vm.selectedDevice.collectAsState()
    val sel = selected
    if (!expanded && sel != null) {
        SystemBackHandler { vm.selectDevice(null) }
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { vm.selectDevice(null) }) { Icon(com.camhub.app.ui.theme.Lucide.ArrowLeft, if (arabic) "رجوع" else "Back") }
                Text(LocalStrings.current.cameras, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            CameraPanel(sel, vm, arabic, onClose = null, modifier = Modifier.weight(1f))
        }
        return
    }
    CamerasHome(vm, arabic, expanded, focusedId = sel?.id)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CamerasHome(vm: CamHubViewModel, arabic: Boolean, expanded: Boolean, focusedId: String?) {
    val cameras by vm.cameras.collectAsState()
    val scanning by vm.cameraScanning.collectAsState()
    var section by remember { mutableIntStateOf(0) }
    var adding by remember { mutableStateOf(false) }
    if (adding) AddCameraFlow(vm, arabic) { adding = false }

    val pad = if (expanded) 32.dp else 20.dp
    val columns by vm.cameraColumns.collectAsState()
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(start = pad, end = pad, top = pad, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            val online = cameras.onlineCameraCount()
            FlowRow(
                Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(12.dp), itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(LocalStrings.current.cameras, style = MaterialTheme.typography.headlineSmall)
                    Text(
                        if (arabic) "$online متصلة من ${cameras.size}" else "$online online of ${cameras.size}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (platformSupportsLocalHub) PillButton(
                        if (scanning) (if (arabic) "جارٍ البحث…" else "Scanning…") else if (arabic) "ابحث الآن" else "Scan now",
                        onClick = vm::scanCamerasNow, enabled = !scanning, icon = if (scanning) Lucide.LoaderCircle else Lucide.Radar, style = PillStyle.Outline,
                    )
                    PillButton(if (arabic) "إضافة كاميرا" else "Add camera", onClick = { adding = true }, icon = Lucide.Plus)
                }
            }
            FlowRow(
                Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(12.dp), itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                SegmentedTabs(
                    items = listOf(0, 1), selected = section, onSelect = { section = it },
                    label = { if (it == 0) (if (arabic) "مباشر" else "Live") else (if (arabic) "الوسائط" else "Media") },
                    icon = { if (it == 0) Lucide.Video else Lucide.Image },
                )
                if (section == 0) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(if (arabic) "التخطيط" else "Layout", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(
                        Modifier.clip(RoundedCornerShape(10.dp)).background(LocalGlass.current.well).padding(3.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        CAMERA_GRID_COLUMNS.forEach { n ->
                            val sel = columns == n
                            Text(
                                "$n",
                                Modifier.clip(RoundedCornerShape(7.dp)).background(if (sel) LocalGlass.current.wellSelected else Color.Transparent)
                                    .clickable { vm.setCameraColumns(n) }.padding(horizontal = 10.dp, vertical = 4.dp),
                                fontFamily = mono, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                                color = if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
        if (section == 0) LiveGrid(vm, arabic, cameras, focusedId, pad, Modifier.weight(1f)) else CameraMediaSection(arabic, pad, Modifier.weight(1f))
    }
}

@Composable
private fun LiveGrid(vm: CamHubViewModel, arabic: Boolean, cameras: List<SmartDevice>, focusedId: String?, pad: androidx.compose.ui.unit.Dp, modifier: Modifier) {
    val columns by vm.cameraColumns.collectAsState()
    val found by vm.foundCameras.collectAsState()
    // Added cameras without a picture (paused, or not answering yet): list them with what is wrong. A row with an
    // open dialog stays even if its camera answers meanwhile, so nothing typed is lost.
    var dialogOn by remember { mutableStateOf<String?>(null) }
    val silent = vm.integrations.collectAsState().value.filter { it.deviceCount == 0 || it.config.id == dialogOn }
    val state = rememberLazyGridState()
    val visibleIds by remember(state) { derivedStateOf { state.layoutInfo.visibleItemsInfo.map { it.key as? String ?: "" } } }
    val live = remember(cameras, visibleIds, focusedId) { planLiveTiles(cameras, visibleIds, focusedId) }

    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        state = state,
        contentPadding = PaddingValues(start = pad, end = pad, top = 4.dp, bottom = 40.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = modifier.fillMaxSize(),
    ) {
        if (found.isNotEmpty()) item(key = "found", span = { GridItemSpan(maxLineSpan) }) { NewCamerasCard(vm, arabic) }
        if (cameras.isEmpty() && silent.isEmpty()) item(key = "empty", span = { GridItemSpan(maxLineSpan) }) { EmptyCameras(arabic) }
        items(silent, key = { "silent:" + it.config.id }, span = { GridItemSpan(maxLineSpan) }) { st ->
            IntegrationRow(st, arabic, vm, onDialog = { open -> if (open) dialogOn = st.config.id else if (dialogOn == st.config.id) dialogOn = null })
        }
        items(cameras, key = { it.id }) { d ->
            CameraTile(d, live = d.id in live, selected = d.id == focusedId, arabic = arabic, vm = vm, onClick = { vm.selectDevice(d.id) })
        }
    }
}

@Composable
private fun EmptyCameras(arabic: Boolean) {
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 28.dp) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            com.camhub.app.ui.components.IconTile(Lucide.Video, HomeColors.Cyan)
            Text(if (arabic) "لا كاميرات بعد" else "No cameras yet", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                if (!platformSupportsLocalHub) (if (arabic) "اضغط «إضافة كاميرا» لإضافة كاميرا IP." else "Tap “Add camera” to add an IP camera.")
                else if (arabic) "اضغط «ابحث الآن» أو «إضافة كاميرا» (كاميرا IP أو V720 أو PV)." else "Tap “Scan now” or “Add camera” (IP camera, V720 or PV).",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** One camera: picture (live for V720/MJPEG within the limit, thumbnail otherwise) plus name / status / battery / REC / quick actions. */
@Composable
private fun CameraTile(d: SmartDevice, live: Boolean, selected: Boolean, arabic: Boolean, vm: CamHubViewModel, onClick: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Box(
        Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(shape).background(Color.Black)
            .border(1.dp, if (selected) HomeColors.Cyan.copy(alpha = 0.65f) else LocalGlass.current.border, shape)
            .clickable(onClick = onClick),
    ) {
        if (live) LiveLayer(d, arabic, vm) else CameraThumbnail(d, Modifier.fillMaxSize())
        Row(
            Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.75f), Color.Black.copy(alpha = 0.3f), Color.Transparent)))
                .padding(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (!d.isOnline) { Box(Modifier.size(7.dp).clip(CircleShape).background(HomeColors.Coral)); Spacer(Modifier.width(6.dp)) }
                    Text(d.displayName(arabic), color = Color.White, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(
                    if (!d.isOnline) LocalStrings.current.offline
                    else listOfNotNull(d.streamKind?.name, d.areaName ?: d.room.takeIf { it != RoomId.ALL && it != RoomId.OTHER }?.let { if (arabic) it.labelAr else it.labelEn }).joinToString(" · "),
                    color = Color.White.copy(alpha = 0.8f), fontFamily = mono, fontSize = 10.sp, maxLines = 1,
                )
            }
            d.batteryPercent?.let { b ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(if (b < 20) Lucide.BatteryLow else Lucide.Battery, null, Modifier.size(14.dp), tint = if (b < 20) HomeColors.Amber else Color.White)
                    Text("$b%", color = Color.White, fontFamily = mono, fontSize = 10.sp)
                }
            }
        }
    }
}

/** Live picture + REC badge + Photo / Record quick buttons for one tile. Owns its own feed, so it only exists while the tile is within the live limit. */
@Composable
private fun BoxScope.LiveLayer(d: SmartDevice, arabic: Boolean, vm: CamHubViewModel) {
    val feed = rememberCameraFeed(d, muted = true, maxFps = 8) ?: return
    val recorder = remember(d.id) { CameraRecorder() }
    val scope = rememberCoroutineScope()
    val name = d.displayName(arabic)
    val photoWord = if (arabic) "الصورة" else "Photo"
    val videoWord = if (arabic) "الفيديو" else "Video"
    // A clip still recording when the tile leaves composition (scrolled away, tab switched) is finished and saved.
    DisposableEffect(recorder) {
        onDispose {
            if (recorder.recording) captureScope.launch {
                val r = recorder.stop()
                vm.notify(r.toNotice(arabic, videoWord).text, r.isFailure)
            }
        }
    }
    CameraFeedView(feed, Modifier.fillMaxSize(), ContentScale.Crop)
    RecordingBadge(recorder, arabic, Modifier.align(Alignment.BottomStart).padding(8.dp))
    Row(Modifier.align(Alignment.BottomEnd).padding(6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TileButton(Lucide.Camera, photoWord, enabled = feed.latestJpeg != null) {
            scope.launch {
                val n = runCatching { savePhoto(feed, name) }.toNotice(arabic, photoWord)
                vm.notify(n.text, n.isError)
            }
        }
        if (feed.canRecord && MediaSaver.supportsRecording) TileButton(
            if (recorder.recording) Lucide.Square else Lucide.CircleDot,
            if (recorder.recording) (if (arabic) "إيقاف" else "Stop") else if (arabic) "تسجيل" else "Record",
            enabled = !recorder.saving, tint = HomeColors.Coral,
        ) {
            if (recorder.recording) scope.launch {
                val r = captureScope.async { recorder.stop() }.await()
                vm.notify(r.toNotice(arabic, videoWord).text, r.isFailure)
            } else recorder.start(feed, name) { r -> vm.notify(r.toNotice(arabic, videoWord).text, r.isFailure) }
        }
    }
}

@Composable
private fun TileButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, enabled: Boolean = true, tint: Color = Color.White, onClick: () -> Unit) {
    Box(
        Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(Color.Black.copy(alpha = 0.55f)).clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, Modifier.size(16.dp), tint = if (enabled) tint else tint.copy(alpha = 0.4f)) }
}

// ------------------------------------------------------------------ media

@Composable
private fun CameraMediaSection(arabic: Boolean, pad: androidx.compose.ui.unit.Dp, modifier: Modifier) {
    if (!MediaLibrary.supported) {
        Box(modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Text(
                if (arabic) "الصور والفيديو تُحفظ في مجلد التنزيلات في المتصفح." else "In the browser, photos and videos go straight to your downloads folder.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    var items by remember { mutableStateOf<List<MediaItem>?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var deleting by remember { mutableStateOf<MediaItem?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(reload) { items = MediaLibrary.list() }

    deleting?.let { item ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(if (arabic) "حذف الملف؟" else "Delete this file?") },
            text = { Text(item.name) },
            confirmButton = { TextButton(onClick = { deleting = null; scope.launch { MediaLibrary.delete(item); reload++ } }) { Text(if (arabic) "حذف" else "Delete", color = HomeColors.Coral) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(if (arabic) "إلغاء" else "Cancel") } },
        )
    }

    val list = items
    when {
        list == null -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        list.isEmpty() -> Box(modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Text(
                if (arabic) "لا صور أو فيديو محفوظة بعد. التقط صورة أو سجّل من أي كاميرا." else "No saved photos or videos yet. Take a photo or record from any camera.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        else -> {
            val groups = remember(list) { groupMediaByCamera(list) }
            androidx.compose.foundation.lazy.LazyColumn(
                modifier.fillMaxSize(), contentPadding = PaddingValues(start = pad, end = pad, top = 4.dp, bottom = 40.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                groups.forEach { (camera, files) ->
                    item(key = "h_$camera") {
                        Text(
                            (camera.ifEmpty { if (arabic) "أخرى" else "Other" }) + " · ${files.size}",
                            style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                    items(files.size, key = { "m_" + files[it].ref }) { i ->
                        MediaRow(files[i], arabic, onDelete = { deleting = files[i] })
                    }
                }
            }
        }
    }
}

@Composable
private fun MediaRow(item: MediaItem, arabic: Boolean, onDelete: () -> Unit) {
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 10.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            com.camhub.app.ui.components.IconTile(if (item.isVideo) Lucide.Film else Lucide.Image, if (item.isVideo) HomeColors.Amber else HomeColors.Cyan, size = 36.dp, iconSize = 16.dp, radius = 10.dp)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(formatMediaDate(item.modifiedMs), fontWeight = FontWeight.SemiBold, maxLines = 1)
                Text(
                    "${if (item.isVideo) (if (arabic) "فيديو" else "Video") else (if (arabic) "صورة" else "Photo")} · ${formatSize(item.sizeBytes)} · ${item.name}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            if (MediaLibrary.canOpen) IconButton(onClick = { MediaLibrary.open(item) }) { Icon(Icons.AutoMirrored.Rounded.OpenInNew, if (arabic) "فتح" else "Open") }
            if (MediaLibrary.canDelete) IconButton(onClick = onDelete) { Icon(Icons.Rounded.Delete, if (arabic) "حذف" else "Delete") }
        }
    }
}

/** `2026-01-05 16:36` in the device's time zone. */
internal fun formatMediaDate(epochMillis: Long): String {
    if (epochMillis <= 0) return "—"
    val t = Instant.fromEpochMilliseconds(epochMillis).toLocalDateTime(TimeZone.currentSystemDefault())
    fun p(v: Int) = v.toString().padStart(2, '0')
    return "${t.year}-${p(t.monthNumber)}-${p(t.dayOfMonth)} ${p(t.hour)}:${p(t.minute)}"
}

internal fun formatSize(bytes: Long): String = when {
    bytes >= 1_000_000 -> "${(bytes / 100_000) / 10.0} MB"
    bytes >= 1_000 -> "${bytes / 1_000} KB"
    else -> "$bytes B"
}
