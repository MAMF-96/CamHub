package com.camhub.app.presentation

import com.camhub.app.integration.camera.RingSignIn
import com.camhub.app.guard.GuardSettings
import com.camhub.app.guard.CameraWatch
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camhub.app.di.AppContainer
import com.camhub.app.discovery.FoundCamera
import com.camhub.app.integration.camera.HtcReLinks
import com.camhub.app.integration.camera.pv.PvCameras
import com.camhub.app.model.IntegrationKind
import com.camhub.app.model.DeviceCommand
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.PictureLook
import com.camhub.app.model.RoomId
import com.camhub.app.integration.camera.runCatchingCancellable
import com.camhub.app.integration.camera.v720.V720Commands
import com.camhub.app.integration.camera.v720.V720Streams
import com.camhub.app.model.SmartDevice
import com.camhub.app.platform.NearbyHotspot
import com.camhub.app.ui.camera.pvNoticeText
import com.camhub.app.ui.cameras.normalizeGridColumns
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

enum class AppTab { CAMERAS, SETTINGS }

data class UiMessage(val text: String, val isError: Boolean = false)

private const val KEY_CAMERA_COLUMNS = "camera_grid_columns"

class CamHubViewModel(private val c: AppContainer) : ViewModel() {
    private val hub = c.hub
    private val prefs = c.preferences
    private val haptics = c.haptics

    val cameras = hub.cameras
    val integrations = hub.integrations
    val languageCode = prefs.languageCode
    val isDarkTheme = prefs.isDarkTheme
    private val isArabic get() = languageCode.value == "ar"

    private val _tab = MutableStateFlow(AppTab.CAMERAS)
    val tab = _tab.asStateFlow()

    /** Switching tabs closes the open camera. */
    fun selectTab(t: AppTab) { if (_tab.value != t) selectDevice(null); _tab.value = t }

    private val _selectedId = MutableStateFlow<String?>(null)
    /** The open camera, with live updates; null once it is removed or paused. */
    val selectedDevice: StateFlow<SmartDevice?> = combine(cameras, _selectedId) { list, id -> list.firstOrNull { it.id == id } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    fun selectDevice(id: String?) { _selectedId.value = id }

    private val _messages = Channel<UiMessage>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    /** Shows [text] in the app snackbar (e.g. a camera recording saved after its panel was closed). */
    fun notify(text: String, isError: Boolean = false) { _messages.trySend(UiMessage(text, isError)) }

    private fun fail(e: Throwable) {
        haptics.error()
        notify(e.message ?: if (isArabic) "حدث خطأ" else "Something went wrong", isError = true)
    }

    init {
        viewModelScope.launch { c.connected.collect { name -> haptics.success(); notify((if (isArabic) "أُضيفت الكاميرا: " else "Camera added: ") + name) } }
        viewModelScope.launch {
            // On its hotspot last time: go back there, unless some camera answers anyway.
            delay(8_000)
            if (cameras.value.none { it.isOnline }) cameraFinder.rejoin(viewModelScope, hub.configs.filter { it.enabled }.mapTo(mutableSetOf()) { it.id })
        }
        viewModelScope.launch { PvCameras.notices.collect { n -> pvNoticeText(n, isArabic)?.let { (text, error) -> notify(text, error) } } }
    }

    private val _cameraColumns = MutableStateFlow(normalizeGridColumns(prefs.readBlob(KEY_CAMERA_COLUMNS)?.trim()?.toIntOrNull()))
    /** Cameras grid layout (1, 2 or 4 columns), persisted. */
    val cameraColumns = _cameraColumns.asStateFlow()
    fun setCameraColumns(n: Int) {
        val v = normalizeGridColumns(n)
        _cameraColumns.value = v
        prefs.writeBlob(KEY_CAMERA_COLUMNS, v.toString())
    }

    fun send(cmd: DeviceCommand) {
        haptics.tick()
        viewModelScope.launch { hub.sendCommand(cmd).onFailure(::fail) }
    }

    // ---- discovery ------------------------------------------------------------------------
    val foundCameras = c.cameraScanner.found
    val cameraScanning = c.cameraScanner.scanning
    val cameraLastScan = c.cameraScanner.lastScan
    val cameraDiscovery = c.cameraDiscoveryStore.settings
    private val _addingCamera = MutableStateFlow<String?>(null)
    val addingCamera = _addingCamera.asStateFlow()

    val cameraFinder = c.cameraFinder
    /** Finds a camera on this network or its own hotspot and connects, without asking for anything it can find out. */
    fun connectCamera() = cameraFinder.start(viewModelScope)
    /** For an added camera that lives on its own hotspot; the Cameras tab shows how it goes. */
    fun reachCamera(id: String) { selectTab(AppTab.CAMERAS); cameraFinder.reach(viewModelScope, id) }
    /** Asks for Bluetooth, looks for an HTC RE and adds it, or tries the added one again. */
    fun connectHtcRe() {
        selectTab(AppTab.CAMERAS)
        cameraFinder.close()
        viewModelScope.launch {
            val phone = HtcReLinks.phone
            if (phone?.allowed(ask = true) != true) return@launch notify(if (isArabic) "يحتاج إذن الأجهزة القريبة (البلوتوث)" else "Needs the permission for nearby devices (Bluetooth)", isError = true)
            notify(if (isArabic) "جارٍ البحث عن HTC RE. أبقها قريبة وشغّالة، قد يستغرق الاتصال دقيقة." else "Looking for the HTC RE. Keep it on and close; connecting can take a minute.")
            val added = hub.configs.any { it.kind == IntegrationKind.HTC_RE && it.host == HtcReLinks.HOST }
            runCatchingCancellable { added || phone.near() }
                .onSuccess { if (it) hub.addHtcRe() else notify(if (isArabic) "لا توجد HTC RE قريبة" else "No HTC RE near", isError = true) }
                .onFailure(::fail)
        }
    }
    /** "Reconnect" on the page of an offline camera. */
    fun reconnect(deviceId: String) {
        viewModelScope.launch {
            if (integrations.value.any { deviceId.startsWith("${it.config.id}:") && it.config.kind == IntegrationKind.HTC_RE }) HtcReLinks.phone?.allowed(ask = true)
            hub.retry(deviceId)
        }
    }
    fun joinCamera(h: NearbyHotspot, password: String? = null) = cameraFinder.join(viewModelScope, h, password)
    fun setCameraAutoConnect(on: Boolean) = c.cameraDiscoveryStore.setAutoConnect(on)
    fun setCameraPageOpen(open: Boolean) { c.cameraPageOpen.value = open }

    /** Everything that answered on this Wi-Fi in the last search. */
    val networkDevices get() = c.cameraDetector.devices

    fun scanCamerasNow() {
        viewModelScope.launch {
            if (c.cameraScanner.scanNow(force = true).isEmpty()) notify(if (isArabic) "لم يُعثر على كاميرات جديدة" else "No new cameras found")
        }
    }
    fun setCameraAutoScan(on: Boolean) = c.cameraDiscoveryStore.setAutoScan(on)
    fun setCameraScanInterval(minutes: Int) = c.cameraDiscoveryStore.setIntervalMinutes(minutes)
    fun setCameraNotifications(on: Boolean) { c.cameraDiscoveryStore.setNotifications(on); if (on) c.systemNotifier.requestPermission() }
    fun dismissFoundCamera(id: String) = c.cameraDiscoveryStore.dismiss(id)
    fun resetDismissedCameras() = c.cameraDiscoveryStore.resetDismissed()

    /** Adds a discovered camera, then opens it on the Cameras tab. */
    fun addFoundCamera(cam: FoundCamera) {
        if (_addingCamera.value != null) return
        _addingCamera.value = cam.id
        viewModelScope.launch {
            hub.pair(cam.pairAddress, "${cam.kind.label} · ${cam.label}")
                .onSuccess { d -> haptics.success(); _tab.value = AppTab.CAMERAS; selectDevice(d.id); notify((if (isArabic) "أُضيفت: " else "Added: ") + d.name) }
                .onFailure(::fail)
            _addingCamera.value = null
        }
    }

    // ---- automatic recording --------------------------------------------------------------
    val guardSettings = c.guardStore.settings
    val guardStatus = c.guard.status
    /** Date and time go on photos and videos. */
    val stampCaptures: Boolean get() = guardSettings.value.stamp
    val soundInVideos: Boolean get() = guardSettings.value.sound
    fun updateGuard(f: (GuardSettings) -> GuardSettings) = c.guardStore.update(f)
    fun updateWatch(id: String, f: (CameraWatch) -> CameraWatch) {
        c.guardStore.updateCamera(id, f)
        if (guardSettings.value.cameras[id]?.active == true) c.systemNotifier.requestPermission()
    }
    suspend fun finishTimelapse(id: String) = c.guard.finishTimelapse(id)

    val updater = c.updater

    // ---- added cameras --------------------------------------------------------------------
    fun addIntegration(cfg: IntegrationConfig) = viewModelScope.launch {
        hub.addIntegration(cfg)
        haptics.success()
        notify((if (isArabic) "تم الحفظ: " else "Saved: ") + cfg.name)
    }
    fun removeIntegration(id: String) = viewModelScope.launch {
        if (_selectedId.value?.startsWith("$id:") == true) selectDevice(null)
        // Or the next scan would bring it back.
        hub.configs.firstOrNull { it.id == id }?.let { cfg -> 
            c.cameraDiscoveryStore.dismiss("${cfg.kind.name.lowercase()}://${cfg.host}")
            if (cfg.kind == IntegrationKind.PPPP) c.cameraDiscoveryStore.dismiss("pppp://${cfg.name}")
        }
        hub.removeIntegration(id)
    }
    /** For a camera that refused the login. */
    fun setLogin(id: String, user: String, password: String) = viewModelScope.launch {
        hub.configs.firstOrNull { it.id == id }?.let { hub.addIntegration(it.copy(username = user, password = password)) }
    }
    /** Goes on when the dialog closes: half of it would leave a phone signed in that nobody knows of. */
    suspend fun addRing(signIn: RingSignIn, end: String, id: String?): Result<Unit> = viewModelScope.async { hub.addRing(signIn, end, id) }.await()
    fun setIntegrationEnabled(id: String, on: Boolean) = viewModelScope.launch { hub.setIntegrationEnabled(id, on) }

    fun updateDevice(id: String, name: String?, room: RoomId?) = viewModelScope.launch {
        hub.updateDevice(id, name, room).onSuccess { haptics.success() }.onFailure(::fail)
    }

    /** V720 only. */
    fun powerOff(id: String) = viewModelScope.launch {
        runCatchingCancellable { (V720Streams.get(id) ?: error(if (isArabic) "الكاميرا غير متصلة" else "Camera not connected")).command(V720Commands.powerOff()) }
            .onSuccess { notify(if (isArabic) "أُرسل أمر الإطفاء" else "Power-off sent") }.onFailure(::fail)
    }
    fun setLook(id: String, look: PictureLook) { haptics.tick(); hub.setLook(id, look) }

    fun setLanguage(code: String) = prefs.setLanguageCode(code)
    fun setDarkTheme(dark: Boolean) = prefs.setDarkTheme(dark)
}
