package com.camhub.app.platform

import kotlinx.coroutines.flow.StateFlow

enum class HotspotState { OFF, JOINING, JOINED, FAILED }

/** Joins a camera's own Wi-Fi hotspot from inside the app (Android 10+). On iOS that needs a paid-account entitlement, so it is not [supported]. */
expect object CameraHotspot {
    val supported: Boolean
    val state: StateFlow<HotspotState>
    /**
     * The system shows the hotspots whose name starts with [ssid] and the user picks one; with [exact] it is that one, asked
     * about only the first time. The connection lasts until [leave] or the app ends.
     */
    fun join(ssid: String, password: String = "", exact: Boolean = false)
    fun leave()
    /** Whether [nearby] works without asking the user. */
    val mayLook: Boolean
    /** Wi-Fi networks in reach; asks for the location permission first where that is needed and [ask]. */
    suspend fun nearby(ask: Boolean): HotspotSearch
    fun openWifiSettings()
}

data class NearbyHotspot(val ssid: String, val secured: Boolean)

sealed interface HotspotSearch {
    data class Found(val hotspots: List<NearbyHotspot>) : HotspotSearch
    data object NoPermission : HotspotSearch
    /** Wi-Fi or location is switched off in the phone. */
    data object Off : HotspotSearch
    data object Unsupported : HotspotSearch
}

/** Names cameras give their hotspots. Joining is confirmed by the user, so a miss does no harm. */
fun isCameraHotspot(ssid: String): Boolean = CAMERA_HOTSPOTS.any { it.containsMatchIn(ssid) }

private val CAMERA_HOTSPOTS = listOf(
    Regex("^(Nax_|ZIOT|PV-|VIOFO)"),
    Regex("^(GP\\d{6,}|GoPro|HERO\\d)", RegexOption.IGNORE_CASE),
    // Ear scopes, borescopes, microscopes.
    Regex("^(HNDEC|Soulear|SUEAR|i4season|inskam|Enjoy-|JesHome|iTiMO|jetion_|AIR-ES|Maxsee|MAX-?VIEW|JH-|YPC|GoSky|Kerui|Depstech|EarFairy)", RegexOption.IGNORE_CASE),
    Regex("^(SJCAM|SJ\\d{1,2}|YDXJ|YIAC|DIRECT-.*:(ILCE|DSC|NEX|HDR|FDR|ZV))", RegexOption.IGNORE_CASE),
    // PPPP mini cameras use their device id.
    Regex("^[A-Z]{3,4}-?\\d{6}-?[A-Z]{5}$"),
    Regex("(wi-?fi|ip|mini|sky)[ _-]?cam|camera", RegexOption.IGNORE_CASE),
)

/** Passwords the makers print in their manuals. */
fun factoryHotspotPassword(ssid: String): String? = when {
    ssid.startsWith("PV-") -> "88888888"
    ssid.startsWith("VIOFO") -> "12345678"
    // WIFI TOOL borescopes.
    ssid == "WIFICAMERA" -> "88888888"
    ssid.startsWith("SJ") -> "12345678"
    ssid.startsWith("YDXJ") -> "1234567890"
    else -> null
}

/** Every V720 / A9 camera names its hotspot `Nax_<ID>`. */
const val V720_HOTSPOT_PREFIX = "Nax_"
/** Z-IoT cameras: `ZIOTA_<ID>`. */
const val ZIOT_HOTSPOT_PREFIX = "ZIOT"

/** Keeps the app working while it is not on screen, where the platform allows it (Android foreground service). */
expect val backgroundWatchSupported: Boolean
expect fun setBackgroundWatch(on: Boolean)
