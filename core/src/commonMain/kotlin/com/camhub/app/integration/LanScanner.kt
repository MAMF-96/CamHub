package com.camhub.app.integration

import com.camhub.app.model.DEFAULT_ONVIF_PATH
import com.camhub.app.model.IntegrationKind

/** `kind://ip[:port][/path]` camera address helpers (scanning itself lives in `discovery/`). */
object LanScanner {
    fun address(kind: IntegrationKind, ip: String) = "${kind.name.lowercase()}://$ip"
    fun parseAddress(a: String): Pair<IntegrationKind, String>? {
        val kind = IntegrationKind.entries.firstOrNull { a.startsWith(it.name.lowercase() + "://") } ?: return null
        return kind to a.substringAfter("://")
    }

    /** Where a discovered device lives: [path] is only set for non-default ONVIF device-service paths. */
    data class Target(val host: String, val port: Int?, val path: String?)

    /** `ip[:port][/path]`; the path is dropped when it is the default so addresses stay short. */
    fun targetOf(ip: String, port: Int?, path: String?): String =
        (if (port == null || port == 80) ip else "$ip:$port") + (path?.takeIf { it != DEFAULT_ONVIF_PATH } ?: "")

    fun parseTarget(target: String): Target {
        val hostPort = target.substringBefore('/')
        val path = target.substringAfter('/', "").takeIf { it.isNotEmpty() }?.let { "/$it" }
        return Target(hostPort.substringBefore(':'), hostPort.substringAfter(':', "").toIntOrNull(), path)
    }

    fun subnetOf(ip: String): String? = ip.split('.').takeIf { it.size == 4 && it.all { p -> p.toIntOrNull() != null } }?.take(3)?.joinToString(".")
}
