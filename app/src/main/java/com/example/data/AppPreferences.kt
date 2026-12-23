package com.example.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class DefaultQualityPref(val key: String) {
    ASK("ask"),
    Q_1080("1080"),
    Q_720("720"),
    Q_480("480"),
    AUDIO_M4A("audio");

    companion object {
        fun fromKey(key: String?): DefaultQualityPref =
            entries.firstOrNull { it.key == key } ?: ASK
    }
}

data class UserSettings(
    val darkMode: Boolean = true,
    val wifiOnly: Boolean = false,
    val defaultQuality: DefaultQualityPref = DefaultQualityPref.ASK,
    val autoUpdatedOnce: Boolean = false,
    val languageInitialized: Boolean = false
)

class AppPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<UserSettings> = _settings.asStateFlow()

    private fun load(): UserSettings = UserSettings(
        darkMode = prefs.getBoolean(KEY_DARK_MODE, true),
        wifiOnly = prefs.getBoolean(KEY_WIFI_ONLY, false),
        defaultQuality = DefaultQualityPref.fromKey(prefs.getString(KEY_DEFAULT_QUALITY, DefaultQualityPref.ASK.key)),
        autoUpdatedOnce = prefs.getBoolean(KEY_AUTO_UPDATED_ONCE, false),
        languageInitialized = prefs.getBoolean(KEY_LANGUAGE_INITIALIZED, false)
    )

    fun setDarkMode(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DARK_MODE, enabled).apply()
        _settings.update { it.copy(darkMode = enabled) }
    }

    fun setWifiOnly(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_WIFI_ONLY, enabled).apply()
        _settings.update { it.copy(wifiOnly = enabled) }
    }

    fun setDefaultQuality(quality: DefaultQualityPref) {
        prefs.edit().putString(KEY_DEFAULT_QUALITY, quality.key).apply()
        _settings.update { it.copy(defaultQuality = quality) }
    }

    fun markAutoUpdatedOnce() {
        prefs.edit().putBoolean(KEY_AUTO_UPDATED_ONCE, true).apply()
        _settings.update { it.copy(autoUpdatedOnce = true) }
    }

    fun isLanguageInitialized(): Boolean = prefs.getBoolean(KEY_LANGUAGE_INITIALIZED, false)

    fun markLanguageInitialized() {
        prefs.edit().putBoolean(KEY_LANGUAGE_INITIALIZED, true).apply()
        _settings.update { it.copy(languageInitialized = true) }
    }

    companion object {
        private const val PREFS_NAME = "video_downloader_pro_prefs"
        private const val KEY_DARK_MODE = "dark_mode"
        private const val KEY_WIFI_ONLY = "wifi_only"
        private const val KEY_DEFAULT_QUALITY = "default_quality"
        private const val KEY_AUTO_UPDATED_ONCE = "auto_updated_once"
        private const val KEY_LANGUAGE_INITIALIZED = "language_initialized"
    }
}
