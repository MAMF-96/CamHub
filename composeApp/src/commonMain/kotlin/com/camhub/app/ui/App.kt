package com.camhub.app.ui

import com.camhub.app.model.SmartDevice
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.camhub.app.di.AppContainer
import com.camhub.app.presentation.AppTab
import com.camhub.app.presentation.CamHubViewModel
import com.camhub.app.ui.camera.LocalCameraHttpClient
import com.camhub.app.ui.cameras.CamerasScreen
import com.camhub.app.ui.components.AmbientBackground
import com.camhub.app.ui.components.GlassPanel
import com.camhub.app.ui.components.HairlineDivider
import com.camhub.app.ui.device.CameraPage
import com.camhub.app.ui.discovery.CameraDiscoveryEffects
import com.camhub.app.ui.settings.SettingsScreen
import com.camhub.app.ui.strings.ArStrings
import com.camhub.app.ui.strings.EnStrings
import com.camhub.app.ui.strings.LocalStrings
import com.camhub.app.ui.strings.Strings
import com.camhub.app.ui.theme.CamHubTheme
import com.camhub.app.ui.theme.HomeColors
import com.camhub.app.ui.theme.LocalGlass
import com.camhub.app.ui.theme.Lucide
import com.camhub.app.ui.theme.display
import com.camhub.app.ui.theme.glassStyle
import com.camhub.app.ui.theme.mono

private val EXPANDED_WIDTH = 840.dp
/** Wide enough for sidebar + content + a persistent inspector column. */
private val WIDE_WIDTH = 1200.dp
private val LOW_HEIGHT = 480.dp

@Composable
fun App(container: AppContainer) {
    val vm: CamHubViewModel = viewModel { CamHubViewModel(container) }
    val lang by vm.languageCode.collectAsState()
    val dark by vm.isDarkTheme.collectAsState()
    val arabic = lang == "ar"

    CamHubTheme(dark, arabic) {
        CompositionLocalProvider(
            LocalStrings provides if (arabic) ArStrings else EnStrings,
            LocalLayoutDirection provides if (arabic) LayoutDirection.Rtl else LayoutDirection.Ltr,
            LocalGlass provides glassStyle(dark),
            LocalContentColor provides MaterialTheme.colorScheme.onBackground,
            LocalCameraHttpClient provides container.lanHttpClient,
        ) {
            CameraDiscoveryEffects(container)
            AmbientBackground {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    // One page for both shells: turning the device moves it, with its stream, talk and recording.
                    val page = remember(vm) { movableContentOf<PageUse> { p -> CameraPage(p.camera, vm, p.arabic, p.onClose, p.modifier, p.backArrow, p.fullscreen, p.onFullscreen) } }
                    // A phone held sideways is wide, but too low for the side panel.
                    if (maxWidth >= EXPANDED_WIDTH && maxHeight >= LOW_HEIGHT) ExpandedShell(vm, arabic, wide = maxWidth >= WIDE_WIDTH, page) else CompactShell(vm, arabic, page)
                }
            }
        }
    }
}

private class PageUse(
    val camera: SmartDevice, val arabic: Boolean, val onClose: () -> Unit, val modifier: Modifier = Modifier,
    val backArrow: Boolean = true, val fullscreen: Boolean = false, val onFullscreen: (() -> Unit)? = null,
)

private class Dest(val tab: AppTab, val icon: ImageVector, val label: (Strings) -> String)

private val Destinations = listOf(
    Dest(AppTab.CAMERAS, Lucide.Video) { it.cameras },
    Dest(AppTab.SETTINGS, Lucide.Settings) { it.settings },
)

/** Phones: top bar + bottom bar; a camera opens full-page inside the Cameras tab. Insets handled by Scaffold (edge-to-edge / iOS safe area). */
@Composable
private fun CompactShell(vm: CamHubViewModel, arabic: Boolean, page: @Composable (PageUse) -> Unit) {
    val s = LocalStrings.current
    val tab by vm.tab.collectAsState()
    val newCameras = vm.foundCameras.collectAsState().value.size
    val camera = vm.selectedDevice.collectAsState().value.takeIf { tab == AppTab.CAMERAS }
    val snackbar = remember { SnackbarHostState() }
    Messages(vm, snackbar)
    CameraBars(vm, camera != null)
    if (camera != null) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            page(PageUse(camera, arabic, { vm.selectDevice(null) }, Modifier.windowInsetsPadding(WindowInsets.safeDrawing)))
            Box(Modifier.align(Alignment.BottomCenter).navigationBarsPadding()) { HomeSnackbarHost(snackbar) }
        }
        return
    }

    Scaffold(
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
        snackbarHost = { HomeSnackbarHost(snackbar) },
        topBar = {
            Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))) {
                Logo(Modifier.padding(horizontal = 20.dp, vertical = 12.dp))
                HairlineDivider()
            }
        },
        bottomBar = {
            Column(Modifier.background(LocalGlass.current.fillStrong)) {
                HairlineDivider()
                Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 4.dp, vertical = 8.dp)) {
                    Destinations.forEach { d ->
                        val sel = tab == d.tab
                        val color = if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        Column(
                            Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).selectable(sel, role = Role.Tab) { vm.selectTab(d.tab) }.padding(vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Box {
                                Icon(d.icon, null, tint = color, modifier = Modifier.size(20.dp))
                                if (d.tab == AppTab.CAMERAS && newCameras > 0) Box(
                                    Modifier.align(Alignment.TopEnd).size(8.dp).clip(CircleShape).background(HomeColors.Coral)
                                )
                            }
                            Text(d.label(s), fontSize = 11.sp, fontWeight = FontWeight.Medium, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) { TabContent(vm, tab, arabic, expanded = false) }
    }
}

/** Tablets: labelled sidebar + content + camera side panel. */
@Composable
private fun ExpandedShell(vm: CamHubViewModel, arabic: Boolean, wide: Boolean, page: @Composable (PageUse) -> Unit) {
    val tab by vm.tab.collectAsState()
    val selected by vm.selectedDevice.collectAsState()
    val newCameras = vm.foundCameras.collectAsState().value.size
    val snackbar = remember { SnackbarHostState() }
    Messages(vm, snackbar)

    var enlarged by remember { mutableStateOf(false) }
    if (selected == null) enlarged = false
    val full = tab == AppTab.CAMERAS && selected != null && enlarged
    CameraBars(vm, full)

    Scaffold(containerColor = if (full) Color.Black else Color.Transparent, contentColor = MaterialTheme.colorScheme.onBackground, snackbarHost = { HomeSnackbarHost(snackbar) }) { padding ->
        Row(Modifier.padding(padding).fillMaxSize()) {
            if (!full) Sidebar(vm, tab, newCameras)
            if (!full) Box(Modifier.weight(1f).fillMaxHeight()) { TabContent(vm, tab, arabic, expanded = true) }
            // One place in the tree for both sizes: the stream and a recording go on.
            if (tab == AppTab.CAMERAS && (wide || selected != null)) {
                GlassPanel(
                    if (full) Modifier.fillMaxSize() else Modifier.width(if (wide) 360.dp else 340.dp).fillMaxHeight().padding(16.dp),
                    strong = true, contentPadding = 0.dp,
                ) {
                    selected?.let {
                        page(PageUse(it, arabic, { if (enlarged) enlarged = false else vm.selectDevice(null) }, backArrow = full, fullscreen = full, onFullscreen = { enlarged = !enlarged }))
                    } ?: EmptyInspector(arabic)
                }
            }
        }
    }
}

/** Light status bar icons over the black page. */
@Composable
private fun CameraBars(vm: CamHubViewModel, open: Boolean) = DisposableEffect(open) { vm.setCameraPageOpen(open); onDispose { vm.setCameraPageOpen(false) } }

@Composable
private fun EmptyInspector(arabic: Boolean) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(LocalStrings.current.cameras, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(8.dp))
        Text(
            if (arabic) "اختر كاميرا لعرضها" else "Select a camera to open it",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun Logo(modifier: Modifier = Modifier) {
    Text(
        "CamHub", modifier, fontFamily = display, fontWeight = FontWeight.Bold, fontSize = 18.sp, letterSpacing = (-0.3).sp,
        color = MaterialTheme.colorScheme.primary, maxLines = 1,
    )
}

@Composable
private fun Sidebar(vm: CamHubViewModel, tab: AppTab, newCameras: Int) {
    val s = LocalStrings.current
    val glass = LocalGlass.current
    Row(Modifier.fillMaxHeight()) {
        Column(Modifier.width(220.dp).fillMaxHeight().background(glass.fill).padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Logo(Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 24.dp))
            Destinations.forEach { d ->
                val sel = tab == d.tab
                val fg = if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .background(if (sel) MaterialTheme.colorScheme.primary.copy(alpha = 0.15f) else Color.Transparent)
                        .selectable(sel, role = Role.Tab) { vm.selectTab(d.tab) }
                        .padding(horizontal = 14.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(d.icon, null, tint = fg, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(12.dp))
                    Text(d.label(s), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = fg)
                    if (d.tab == AppTab.CAMERAS && newCameras > 0) Text(
                        "$newCameras", fontFamily = mono, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = HomeColors.Coral,
                    )
                }
            }
        }
        Box(Modifier.width(1.dp).fillMaxHeight().background(glass.divider))
    }
}

@Composable
private fun TabContent(vm: CamHubViewModel, tab: AppTab, arabic: Boolean, expanded: Boolean) {
    AnimatedContent(tab, transitionSpec = { fadeIn() togetherWith fadeOut() }) { t ->
        when (t) {
            AppTab.CAMERAS -> CamerasScreen(vm, arabic, expanded)
            AppTab.SETTINGS -> SettingsScreen(vm, arabic)
        }
    }
}

/** Toast-style snackbar: rounded-xl slate card with a hairline border. */
@Composable
private fun HomeSnackbarHost(host: SnackbarHostState) {
    SnackbarHost(host) { data ->
        Snackbar(
            data, shape = RoundedCornerShape(12.dp),
            containerColor = HomeColors.Panel.copy(alpha = 0.96f), contentColor = HomeColors.Ink,
            modifier = Modifier.padding(12.dp),
        )
    }
}

@Composable
private fun Messages(vm: CamHubViewModel, host: SnackbarHostState) {
    LaunchedEffect(vm) { vm.messages.collect { host.showSnackbar(it.text, duration = if (it.isError) SnackbarDuration.Long else SnackbarDuration.Short) } }
}
