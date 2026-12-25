package com.camhub.app.di

import kotlinx.coroutines.coroutineScope
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationKind
import com.camhub.app.integration.camera.runCatchingCancellable
import com.camhub.app.integration.camera.HtcReLinks
import com.camhub.app.discovery.FoundCamera
import com.camhub.app.model.IntegrationHealth
import com.camhub.app.presentation.CameraFinder
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import com.camhub.app.platform.setBackgroundWatch
import com.camhub.app.integration.camera.watchMode
import com.camhub.app.integration.camera.CameraFrames
import com.camhub.app.guard.GuardStore
import com.camhub.app.guard.CameraGuard
import com.camhub.app.APP_VERSION
import com.camhub.app.CameraHub
import com.camhub.app.update.AppUpdater
import com.camhub.app.update.UpdateInstaller
import com.camhub.app.debug.DebugLogger
import com.camhub.app.discovery.CameraAutoScanner
import com.camhub.app.discovery.CameraDiscoveryStore
import com.camhub.app.discovery.LanCameraDetector
import com.camhub.app.platform.HapticFeedback
import com.camhub.app.platform.NoOpHaptics
import com.camhub.app.platform.SystemNotifier
import com.camhub.app.platform.createSystemNotifier
import com.camhub.app.platform.httpEngineFactory
import com.camhub.app.storage.PreferencesStorage
import com.camhub.app.storage.SettingsPreferencesStorage
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Manual DI graph. One instance per process (see platform entry points). */
class AppContainer(
    val haptics: HapticFeedback = NoOpHaptics,
    val preferences: PreferencesStorage = SettingsPreferencesStorage(),
    val systemNotifier: SystemNotifier = createSystemNotifier(),
    updateInstaller: UpdateInstaller? = null,
) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val logger = DebugLogger()

    val lanHttpClient = HttpClient(httpEngineFactory()) {
        expectSuccess = false
        install(HttpTimeout) { requestTimeoutMillis = 6_000; connectTimeoutMillis = 3_000 }
    }
    val hub = CameraHub(appScope, logger, preferences, lanHttpClient)

    private val cameraConfigs = hub.integrations.map { list -> list.map { it.config } }
        .stateIn(appScope, SharingStarted.Eagerly, hub.integrations.value.map { it.config })

    val cameraDiscoveryStore = CameraDiscoveryStore(preferences)

    val cameraDetector = LanCameraDetector(lanHttpClient, configuredHosts = { hub.integrations.value.map { it.config.host } })

    /** Finds cameras on the current Wi-Fi. */
    val cameraScanner = CameraAutoScanner(
        scope = appScope,
        store = cameraDiscoveryStore,
        integrations = cameraConfigs,
        detector = cameraDetector,
        notifier = systemNotifier,
        arabic = { preferences.languageCode.value == "ar" },
    )

    /** Names of cameras that were just added by themselves. */
    val connected = MutableSharedFlow<String>(extraBufferCapacity = 8)

    private suspend fun connect(found: List<FoundCamera>) = hub.addFound(found).forEach { connected.tryEmit(it.name) }

    /** Only where the user allowed Bluetooth already; the button in the search's result asks for it. */
    private suspend fun addHtcRe() {
        val phone = HtcReLinks.phone ?: return
        if (hub.configs.any { it.kind == IntegrationKind.HTC_RE } || !phone.allowed(ask = false) || !phone.near()) return
        if (hub.addHtcRe()) connected.tryEmit(IntegrationKind.HTC_RE.label)
    }

    /** Looks at once and adds what is there. */
    private suspend fun lookForCameras(removedToo: Boolean): CameraFinder.Outcome {
        // Before a running scan ends: what that one adds was found too.
        val before = hub.configs.mapTo(mutableSetOf()) { it.id }
        if (removedToo) cameraDiscoveryStore.resetDismissed()
        cameraScanner.scanning.first { !it }
        coroutineScope {
            if (removedToo) launch { runCatchingCancellable { addHtcRe() } }
            connect(cameraScanner.scanNow())
        }
        val here = hub.integrations.value.filter { it.config.host in cameraScanner.seenHosts }
        // Failed ones ask again only after a while.
        here.filter { it.config.enabled && it.health is IntegrationHealth.Failed }.forEach { hub.addIntegration(it.config) }
        return CameraFinder.Outcome(added = hub.configs.count { it.id !in before }, cameras = hub.configs.filter { it.host in cameraScanner.seenHosts }.mapTo(mutableSetOf()) { it.id })
    }

    val cameraFinder = CameraFinder(preferences, ::lookForCameras)

    /** The status bar follows it. */
    val cameraPageOpen = MutableStateFlow(false)

    val guardStore = GuardStore(preferences)

    /** Motion alerts, timed recording, time-lapse. */
    val guard = CameraGuard(
        scope = appScope,
        store = guardStore,
        cameras = hub.cameras,
        configs = cameraConfigs,
        frames = { d -> d.watchMode()?.let { CameraFrames.of(lanHttpClient, d, it) } },
        sounds = CameraFrames::sounds,
        notifier = systemNotifier,
        arabic = { preferences.languageCode.value == "ar" },
    )

    val updater = AppUpdater(appScope, lanHttpClient, preferences, APP_VERSION, updateInstaller)

    init {
        appScope.launch { hub.connect() }
        updater.start()
        guard.start()
        appScope.launch {
            combine(cameraScanner.found, cameraDiscoveryStore.settings.map { it.autoConnect }.distinctUntilChanged()) { found, on -> if (on) found else emptyList() }
                .collect { connect(it) }
        }
        appScope.launch { cameraScanner.lastScan.collect {
            if (it == null) return@collect
            hub.followMoved(cameraScanner.seen)
            cameraDiscoveryStore.settings.value.let { s -> if (s.autoConnect) hub.dropForRecorders(cameraScanner.seen, s.dismissed) }
            hub.dropMistaken(cameraDetector.devices.value.mapTo(mutableSetOf()) { d -> d.host }, cameraScanner.seenHosts)
        } }
        appScope.launch { guard.active.collect { setBackgroundWatch(it) } }
    }
}
