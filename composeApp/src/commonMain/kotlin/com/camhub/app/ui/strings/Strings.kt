package com.camhub.app.ui.strings

import androidx.compose.runtime.staticCompositionLocalOf

/** Words shared by several screens; text used once sits next to its widget. Arabic also flips the layout to RTL in App(). */
data class Strings(val cameras: String, val settings: String, val offline: String, val close: String)

val EnStrings = Strings(cameras = "Cameras", settings = "Settings", offline = "Offline", close = "Close")
val ArStrings = Strings(cameras = "الكاميرات", settings = "الإعدادات", offline = "غير متصلة", close = "إغلاق")

val LocalStrings = staticCompositionLocalOf { EnStrings }
