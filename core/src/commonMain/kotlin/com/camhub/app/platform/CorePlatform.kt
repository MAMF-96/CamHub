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
 * collection and again whenever it may have changed. Android: ConnectivityManager callback. Desktop / iOS:
 * poll every 30 s. Web: never emits. Collectors should apply `distinctUntilChanged()`.
 */
expect fun networkChanges(): Flow<String?>

/**
 * OS-level notifications (Android notification channel "Camera discovery", desktop tray balloon,
 * iOS local notification). The web build is a no-op. Implementations live in composeApp.
 */
interface SystemNotifier {
    /** Shows a notification; silently does nothing if the OS permission was not granted. */
    fun notify(title: String, body: String)

    /** Asks the user for the notification permission where the OS needs one (Android 13+, iOS). Idempotent. */
    fun requestPermission()
}

object NoOpSystemNotifier : SystemNotifier {
    override fun notify(title: String, body: String) = Unit
    override fun requestPermission() = Unit
}
