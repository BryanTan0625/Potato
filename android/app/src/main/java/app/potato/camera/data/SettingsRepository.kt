package app.potato.camera.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.potato.camera.camera.PhotoRatio
import app.potato.camera.camera.Quality
import app.potato.camera.ui.theme.ThemeMode
import app.potato.camera.util.ShutterSoundPreset
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "potato_settings")

data class UserSettings(
    val themeMode: ThemeMode = ThemeMode.DARK,
    val quality: Quality = Quality.MAX,
    val shutterSound: Boolean = true,
    val shutterSoundPreset: ShutterSoundPreset = ShutterSoundPreset.DEFAULT,
    val showGrid: Boolean = false,
    val saveLocation: Boolean = false,
    val flashEffectEnabled: Boolean = true,
    /** Pre-shot 3D Xenon flash strength (`0.10 .. 1.00`, default `0.70` = 70%). */
    val flashEffectStrength: Float = PhotoRepository.DEFAULT_FLASH_STRENGTH,
    val selectedFilmId: String = "portrait400",
    val aspectRatio: PhotoRatio = PhotoRatio.DEFAULT,
)

class SettingsRepository(private val context: Context) {
    private val keyThemeMode = stringPreferencesKey("theme_mode")
    private val keyQuality = stringPreferencesKey("quality")
    private val keyShutterSound = booleanPreferencesKey("shutter_sound")
    private val keyShutterSoundPreset = stringPreferencesKey("shutter_sound_preset")
    private val keyShowGrid = booleanPreferencesKey("show_grid")
    private val keySaveLocation = booleanPreferencesKey("save_location")
    private val keyFlashEffectEnabled = booleanPreferencesKey("flash_effect_enabled")
    private val keyFlashEffectStrength = floatPreferencesKey("flash_effect_strength")
    private val keyFilmId = stringPreferencesKey("selected_film_id")
    private val keyAspectRatio = stringPreferencesKey("photo_aspect_ratio")

    val settings: Flow<UserSettings> = context.dataStore.data.map { prefs ->
        val q = prefs[keyQuality]?.let { raw ->
            runCatching { Quality.valueOf(raw) }.getOrNull()
        } ?: Quality.MAX
        val rawStrength = prefs[keyFlashEffectStrength] ?: PhotoRepository.DEFAULT_FLASH_STRENGTH
        UserSettings(
            themeMode = ThemeMode.fromRaw(prefs[keyThemeMode]),
            quality = q,
            shutterSound = prefs[keyShutterSound] ?: true,
            shutterSoundPreset = ShutterSoundPreset.fromRaw(prefs[keyShutterSoundPreset]),
            showGrid = prefs[keyShowGrid] ?: false,
            saveLocation = prefs[keySaveLocation] ?: false,
            flashEffectEnabled = prefs[keyFlashEffectEnabled] ?: true,
            flashEffectStrength = rawStrength.coerceIn(0.10f, 1.00f),
            selectedFilmId = prefs[keyFilmId] ?: "portrait400",
            aspectRatio = PhotoRatio.fromRaw(prefs[keyAspectRatio]),
        )
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.dataStore.edit { it[keyThemeMode] = mode.name }
    }

    suspend fun setQuality(quality: Quality) {
        context.dataStore.edit { it[keyQuality] = quality.name }
    }

    suspend fun setShutterSound(enabled: Boolean) {
        context.dataStore.edit { it[keyShutterSound] = enabled }
    }

    suspend fun setShutterSoundPreset(preset: ShutterSoundPreset) {
        context.dataStore.edit { it[keyShutterSoundPreset] = preset.name }
    }

    suspend fun setShowGrid(enabled: Boolean) {
        context.dataStore.edit { it[keyShowGrid] = enabled }
    }

    suspend fun setSaveLocation(enabled: Boolean) {
        context.dataStore.edit { it[keySaveLocation] = enabled }
    }

    suspend fun setFlashEffectEnabled(enabled: Boolean) {
        context.dataStore.edit { it[keyFlashEffectEnabled] = enabled }
    }

    suspend fun setFlashEffectStrength(strength: Float) {
        val clamped = strength.coerceIn(0.10f, 1.00f)
        context.dataStore.edit { it[keyFlashEffectStrength] = clamped }
    }

    suspend fun setSelectedFilmId(filmId: String) {
        context.dataStore.edit { it[keyFilmId] = filmId }
    }

    suspend fun setAspectRatio(ratio: PhotoRatio) {
        context.dataStore.edit { it[keyAspectRatio] = ratio.name }
    }
}
