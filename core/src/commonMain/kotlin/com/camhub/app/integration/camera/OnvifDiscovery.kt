package com.camhub.app.integration.camera

import com.camhub.app.platform.secureRandomBytes
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Datagram
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import io.ktor.utils.io.core.buildPacket
import io.ktor.utils.io.core.readText
import io.ktor.utils.io.core.writeText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Sends [message] as one UDP datagram to the WS-Discovery multicast group (239.255.255.250:3702)
 * and returns every reply received within [timeoutMs].
 */
suspend fun wsDiscoveryExchange(message: String, timeoutMs: Long): List<String> {
    val selector = SelectorManager(Dispatchers.IO)
    val replies = mutableListOf<String>()
    try {
        aSocket(selector).udp().bind(InetSocketAddress("0.0.0.0", 0)).use { socket ->
            val target = InetSocketAddress(Onvif.WS_DISCOVERY_ADDRESS, Onvif.WS_DISCOVERY_PORT)
            // UDP is lossy: send the probe twice, as ONVIF Device Manager does.
            repeat(2) { socket.send(Datagram(buildPacket { writeText(message) }, target)) }
            withTimeoutOrNull(timeoutMs) {
                while (true) replies += socket.receive().packet.readText()
            }
        }
    } finally {
        selector.close()
    }
    return replies.distinct()
}

/** ONVIF cameras on the LAN that answered a WS-Discovery `NetworkVideoTransmitter` probe. */
suspend fun discoverOnvifCameras(timeoutMs: Long = 3_000): List<OnvifProbeMatch> {
    val id = secureRandomBytes(16).toHex()
        .let { "${it.take(8)}-${it.substring(8, 12)}-${it.substring(12, 16)}-${it.substring(16, 20)}-${it.substring(20, 32)}" }
    return runCatchingCancellable { wsDiscoveryExchange(Onvif.probeMessage(id), timeoutMs) }.getOrDefault(emptyList())
        .flatMap { Onvif.parseProbeMatches(it) }
        .distinctBy { it.host ?: it.serviceUrl }
}
