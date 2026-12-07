package com.reaream.app.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.reaream.app.data.model.AppSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "reaream_settings")

// coerceInputValues: an enum value this build does not know (written by a newer one) falls back to the default.
private val settingsJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; coerceInputValues = true }

/** The stored settings, or null when [raw] cannot be read as settings at all. */
internal fun decodeSettingsOrNull(raw: String): AppSettings? =
    try {
        settingsJson.decodeFromString<AppSettings>(raw)
    } catch (_: Exception) {
        null
    }

internal fun encodeSettings(settings: AppSettings): String = settingsJson.encodeToString(settings)

class SettingsRepository internal constructor(private val dataStore: DataStore<Preferences>) {

    constructor(context: Context) : this(context.dataStore)

    private val settingsKey = stringPreferencesKey("app_settings")
    // The last stored settings that could not be read, kept so a write does not destroy them.
    private val unreadableBackupKey = stringPreferencesKey("app_settings_unreadable")

    val settings: Flow<AppSettings> = dataStore.data.map { prefs ->
        prefs[settingsKey]?.let(::decodeOrLog) ?: AppSettings()
    }

    private fun decodeOrLog(raw: String): AppSettings? =
        decodeSettingsOrNull(raw).also { if (it == null) Log.e(TAG, "Stored settings are unreadable") }

    /** Returns the settings as written. */
    suspend fun update(transform: (AppSettings) -> AppSettings): AppSettings {
        var updated = AppSettings()
        dataStore.edit { prefs ->
            val raw = prefs[settingsKey]
            val current = raw?.let(::decodeOrLog)
            if (raw != null && current == null) prefs[unreadableBackupKey] = raw
            updated = transform(current ?: AppSettings())
            prefs[settingsKey] = encodeSettings(updated)
        }
        return updated
    }

    private companion object {
        const val TAG = "SettingsRepository"
    }
}
