package com.camhub.app.di

import com.camhub.app.CameraHub
import com.camhub.app.debug.DebugLogger
import com.camhub.app.discovery.CameraAutoScanner
import com.camhub.app.discovery.CameraDiscoveryStore
import com.camhub.app.discovery.LanCameraDetector
import com.camhub.app.integration.net.platformSupportsLocalHub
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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Manual DI graph. One instance per process (see platform entry points). */
class AppContainer(
    val haptics: HapticFeedback = NoOpHaptics,
    val preferences: PreferencesStorage = SettingsPreferencesStorage(),
    val systemNotifier: SystemNotifier = createSystemNotifier(),
) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val logger = DebugLogger()

    val lanHttpClient = HttpClient(httpEngineFactory()) {
        expectSuccess = false
        install(HttpTimeout) { requestTimeoutMillis = 6_000; connectTimeoutMillis = 3_000 }
    }
    val hub = CameraHub(appScope, logger, preferences, lanHttpClient)

    val cameraDiscoveryStore = CameraDiscoveryStore(preferences)

    /** Finds cameras on the current Wi-Fi; inactive in the browser, which can't open LAN sockets. */
    val cameraScanner = CameraAutoScanner(
        scope = appScope,
        store = cameraDiscoveryStore,
        integrations = hub.integrations.map { list -> list.map { it.config } }
            .stateIn(appScope, SharingStarted.Eagerly, hub.integrations.value.map { it.config }),
        detector = LanCameraDetector(lanHttpClient, configuredHosts = { hub.integrations.value.map { it.config.host } }),
        notifier = systemNotifier,
        active = flowOf(platformSupportsLocalHub),
        arabic = { preferences.languageCode.value == "ar" },
    )

    init { appScope.launch { hub.connect() } }
}
