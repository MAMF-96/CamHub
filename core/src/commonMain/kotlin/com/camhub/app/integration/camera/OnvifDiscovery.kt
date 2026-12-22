package com.camhub.app.integration.camera

import com.camhub.app.platform.secureRandomBytes

/**
 * Sends [message] as one UDP datagram to the WS-Discovery multicast group (239.255.255.250:3702)
 * and returns every reply received within [timeoutMs]. Empty on the web (browsers have no UDP).
 */
expect suspend fun wsDiscoveryExchange(message: String, timeoutMs: Long): List<String>

/** ONVIF cameras on the LAN that answered a WS-Discovery `NetworkVideoTransmitter` probe. */
suspend fun discoverOnvifCameras(timeoutMs: Long = 3_000): List<OnvifProbeMatch> {
    val id = secureRandomBytes(16).toHex()
        .let { "${it.take(8)}-${it.substring(8, 12)}-${it.substring(12, 16)}-${it.substring(16, 20)}-${it.substring(20, 32)}" }
    return runCatchingCancellable { wsDiscoveryExchange(Onvif.probeMessage(id), timeoutMs) }.getOrDefault(emptyList())
        .flatMap { Onvif.parseProbeMatches(it) }
        .distinctBy { it.host ?: it.serviceUrl }
}
