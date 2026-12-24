package com.camhub.app.platform

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

actual object CameraHotspot {
    actual val supported = false
    actual val state: StateFlow<HotspotState> = MutableStateFlow(HotspotState.OFF)
    actual fun join(ssid: String, password: String, exact: Boolean) = Unit
    actual val mayLook = false
    actual suspend fun nearby(ask: Boolean): HotspotSearch = HotspotSearch.Unsupported
    actual fun openWifiSettings() = Unit
    actual fun leave() = Unit
}

actual val backgroundWatchSupported = false
actual fun setBackgroundWatch(on: Boolean) = Unit
