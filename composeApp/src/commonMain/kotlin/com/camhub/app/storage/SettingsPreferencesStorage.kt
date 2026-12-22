package com.camhub.app.storage

import com.russhwolf.settings.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [PreferencesStorage] on top of multiplatform-settings
 * (SharedPreferences on Android, NSUserDefaults on iOS, java.util.prefs on Desktop, localStorage on the web).
 */
class SettingsPreferencesStorage(
    private val settings: Settings = Settings(),
) : PreferencesStorage {
    private val lang = MutableStateFlow(settings.getString(KEY_LANG, "en"))
    private val dark = MutableStateFlow(settings.getBoolean(KEY_DARK, true))

    override val languageCode = lang.asStateFlow()
    override val isDarkTheme = dark.asStateFlow()

    override fun setLanguageCode(code: String) {
        settings.putString(KEY_LANG, code); lang.value = code
    }

    override fun setDarkTheme(dark: Boolean) {
        settings.putBoolean(KEY_DARK, dark); this.dark.value = dark
    }

    override fun readBlob(key: String): String? = settings.getStringOrNull(key)
    override fun writeBlob(key: String, value: String) = settings.putString(key, value)

    private companion object {
        const val KEY_LANG = "language_code"
        const val KEY_DARK = "dark_theme"
    }
}
