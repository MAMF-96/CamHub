package com.camhub.app.platform

import platform.UserNotifications.UNAuthorizationOptionAlert
import platform.UserNotifications.UNAuthorizationOptionSound
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNUserNotificationCenter

/** Local notification via UNUserNotificationCenter (shown while the app is in the background). */
private object IosSystemNotifier : SystemNotifier {
    private val center get() = UNUserNotificationCenter.currentNotificationCenter()

    override fun requestPermission() {
        center.requestAuthorizationWithOptions(UNAuthorizationOptionAlert or UNAuthorizationOptionSound) { _, _ -> }
    }

    override fun notify(title: String, body: String, tag: String, image: ByteArray?) {
        val content = UNMutableNotificationContent().apply { setTitle(title); setBody(body) }
        val request = UNNotificationRequest.requestWithIdentifier(tag, content, null)
        center.addNotificationRequest(request) { _ -> }
    }
}

actual fun createSystemNotifier(): SystemNotifier = IosSystemNotifier
