package com.camhub.app.platform

import io.ktor.client.engine.HttpClientEngineFactory
import kotlinx.coroutines.flow.Flow

/**
 * Platform primitives the core (integrations, camera hub) needs. UI-facing services
 * (haptics, voice input, notifications) live in composeApp.
 */
expect fun httpEngineFactory(): HttpClientEngineFactory<*>

expect fun currentTimeMillis(): Long

/** This device's private IPv4 address on the LAN (used to pick the subnet to scan), or null if unknown. */
expect fun localIpv4(): String?

/** [n] cryptographically secure random bytes (nonces, cnonces) from the platform CSPRNG. */
expect fun secureRandomBytes(n: Int): ByteArray

/**
 * Emits an identity of the current network (the local IPv4, or null when offline / unknown) right away on
 * collection and again whenever it may have changed. Android: ConnectivityManager callback. iOS:
 * poll every 30 s. Collectors should apply `distinctUntilChanged()`.
 */
expect fun networkChanges(): Flow<String?>

/**
 * OS-level notifications (Android notification channel "Camera discovery",
 * iOS local notification). Implementations live in composeApp.
 */
interface SystemNotifier {
    /** Shows a notification in place of the last one with the same [tag] (`motion:…` = a motion alert), with an optional JPEG; silently does nothing if the OS permission was not granted. */
    fun notify(title: String, body: String, tag: String = "camera_discovery", image: ByteArray? = null)

    /** Asks the user for the notification permission where the OS needs one (Android 13+, iOS). Idempotent. */
    fun requestPermission()
}

object NoOpSystemNotifier : SystemNotifier {
    override fun notify(title: String, body: String, tag: String, image: ByteArray?) = Unit
    override fun requestPermission() = Unit
}

/** This phone's addresses on Wi-Fi networks, a joined camera hotspot included. */
expect fun wifiIpv4s(): List<String>

/** AES-128 in CFB mode (128-bit segments). */
expect fun aesCfb(key: ByteArray, iv: ByteArray, data: ByteArray, encrypt: Boolean): ByteArray
