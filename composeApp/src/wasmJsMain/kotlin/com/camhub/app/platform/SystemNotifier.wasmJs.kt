package com.camhub.app.platform

actual fun createSystemNotifier(): SystemNotifier = NoOpSystemNotifier
