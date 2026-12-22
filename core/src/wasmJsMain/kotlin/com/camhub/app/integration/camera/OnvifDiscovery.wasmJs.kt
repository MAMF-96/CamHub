package com.camhub.app.integration.camera

/** Browsers cannot send UDP multicast. */
actual suspend fun wsDiscoveryExchange(message: String, timeoutMs: Long): List<String> = emptyList()
