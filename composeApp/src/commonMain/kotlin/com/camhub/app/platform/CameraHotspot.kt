package com.camhub.app.platform

import kotlinx.coroutines.flow.StateFlow

enum class HotspotState { OFF, JOINING, JOINED, FAILED }

/** Joins a camera's own Wi-Fi hotspot from inside the app (Android 10+). On iOS that needs a paid-account entitlement, so it is not [supported]. */
expect object CameraHotspot {
    val supported: Boolean
    val state: StateFlow<HotspotState>
    /** The system shows the hotspots whose name starts with [ssidPrefix] and the user picks one. The connection lasts until [leave] or the app ends. */
    fun join(ssidPrefix: String, password: String = "")
    fun leave()
}

/** Every V720 / A9 camera names its hotspot `Nax_<ID>`. */
const val V720_HOTSPOT_PREFIX = "Nax_"
/** Z-IoT cameras: `ZIOTA_<ID>`. */
const val ZIOT_HOTSPOT_PREFIX = "ZIOT"

/** Keeps the app working while it is not on screen, where the platform allows it (Android foreground service). */
expect val backgroundWatchSupported: Boolean
expect fun setBackgroundWatch(on: Boolean)
