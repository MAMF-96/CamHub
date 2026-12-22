package com.camhub.app.platform

import java.awt.GraphicsEnvironment
import java.awt.Color
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.image.BufferedImage
import java.util.Timer
import kotlin.concurrent.schedule

/**
 * Tray balloon via java.awt.SystemTray. The tray icon is added only for the notification and removed again
 * shortly after, so it never keeps the JVM alive after the window is closed. No-op when headless / unsupported.
 */
private object DesktopSystemNotifier : SystemNotifier {
    private val timer by lazy { Timer("camhub-tray", true) }

    override fun notify(title: String, body: String) {
        runCatching {
            if (GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) return
            val tray = SystemTray.getSystemTray()
            val icon = TrayIcon(trayImage(), "CamHub").apply { isImageAutoSize = true }
            tray.add(icon)
            icon.displayMessage(title, body, TrayIcon.MessageType.INFO)
            timer.schedule(15_000) { runCatching { tray.remove(icon) } }
        }
    }

    override fun requestPermission() = Unit

    private fun trayImage(): BufferedImage = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB).also { img ->
        img.createGraphics().apply { color = Color(0x00, 0xB8, 0xD4); fillOval(1, 1, 14, 14); dispose() }
    }
}

actual fun createSystemNotifier(): SystemNotifier = DesktopSystemNotifier
