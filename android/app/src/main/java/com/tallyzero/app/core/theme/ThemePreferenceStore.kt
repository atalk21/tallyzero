package com.tallyzero.app.core.theme

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class ThemePreferenceStore(
    private val dataStore: DataStore<Preferences>,
) {
    private val keyThemeMode = stringPreferencesKey("theme_mode")

    val themeModeFlow: Flow<ThemeMode> = dataStore.data.map { prefs ->
        ThemeMode.fromStorageKey(prefs[keyThemeMode])
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        dataStore.edit { prefs ->
            prefs[keyThemeMode] = mode.storageKey
        }
    }
}
