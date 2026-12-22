package com.camhub.app.storage

import kotlinx.coroutines.flow.StateFlow

/**
 * Reactive key/value persistence on top of multiplatform-settings
 * (SharedPreferences on Android, NSUserDefaults on iOS, java.util.prefs on Desktop).
 */
interface PreferencesStorage {
    val languageCode: StateFlow<String>
    val isDarkTheme: StateFlow<Boolean>

    fun setLanguageCode(code: String)
    fun setDarkTheme(dark: Boolean)

    /** Raw string storage for larger JSON documents (e.g. the camera hub's state). */
    fun readBlob(key: String): String? = null
    fun writeBlob(key: String, value: String) {}
}
