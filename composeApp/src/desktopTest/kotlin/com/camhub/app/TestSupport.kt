package com.camhub.app

import com.russhwolf.settings.PreferencesSettings
import com.sun.net.httpserver.HttpServer
import java.awt.Color
import java.awt.Font
import java.awt.GradientPaint
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.util.prefs.Preferences
import javax.imageio.ImageIO

/** Real java.util.prefs settings in a throwaway node. */
class TempPrefs : AutoCloseable {
    private val node = Preferences.userRoot().node("camhub-test-${System.nanoTime()}")
    val settings = PreferencesSettings(node)
    override fun close() { runCatching { node.removeNode(); node.flush() } }
}

fun testJpeg(label: String, color: Color): ByteArray {
    val img = BufferedImage(640, 360, BufferedImage.TYPE_INT_RGB)
    val g = img.createGraphics()
    g.paint = GradientPaint(0f, 0f, color, 640f, 360f, Color(12, 20, 36)); g.fillRect(0, 0, 640, 360)
    g.color = Color.WHITE; g.font = Font(Font.SANS_SERIF, Font.PLAIN, 28); g.drawString(label, 24, 330)
    g.dispose()
    return ByteArrayOutputStream().also { ImageIO.write(img, "jpg", it) }.toByteArray()
}

/** Minimal snapshot camera: every path in [pictures] serves its JPEG. */
class SnapshotServer(pictures: Map<String, ByteArray>) : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        pictures.forEach { (path, bytes) ->
            createContext(path) { ex ->
                ex.responseHeaders.add("Content-Type", "image/jpeg")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
        }
        start()
    }
    val port: Int get() = server.address.port
    override fun close() = server.stop(0)
}
