package app.potato.camera.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.potato.camera.camera.CaptureMode
import app.potato.camera.camera.DateStampColor
import app.potato.camera.camera.DateStampStyle
import app.potato.camera.camera.FlashMode
import app.potato.camera.camera.LensFilterType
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
    val dateStampEnabled: Boolean = false,
    val dateStampStyle: DateStampStyle = DateStampStyle.DEFAULT,
    val dateStampColor: DateStampColor = DateStampColor.DEFAULT,
    val showGrid: Boolean = false,
    val saveLocation: Boolean = false,
    val flashEffectEnabled: Boolean = true,
    /** Pre-shot 3D Xenon flash strength (`0.10 .. 1.00`, default `0.70` = 70%). */
    val flashEffectStrength: Float = PhotoRepository.DEFAULT_FLASH_STRENGTH,
    /** When true, restores all live-view camera controls across app restarts. */
    val rememberCameraSettings: Boolean = true,
    val selectedFilmId: String = "portrait400",
    val aspectRatio: PhotoRatio = PhotoRatio.DEFAULT,
    val lensFilterType: LensFilterType = LensFilterType.DEFAULT,
    val lensFilterStrength: Int = LensFilterType.DEFAULT_STRENGTH,
    val captureMode: CaptureMode = CaptureMode.DEFAULT,
    val timerSeconds: Int = 0,
    val ev: Float = 0f,
    val zoom: Float = 1f,
    val flashMode: FlashMode = FlashMode.OFF,
)

class SettingsRepository(private val context: Context) {
    private val keyThemeMode = stringPreferencesKey("theme_mode")
    private val keyQuality = stringPreferencesKey("quality")
    private val keyShutterSound = booleanPreferencesKey("shutter_sound")
    private val keyShutterSoundPreset = stringPreferencesKey("shutter_sound_preset")
    private val keyDateStampEnabled = booleanPreferencesKey("date_stamp_enabled")
    private val keyDateStampStyle = stringPreferencesKey("date_stamp_style")
    private val keyDateStampColor = stringPreferencesKey("date_stamp_color")
    private val keyShowGrid = booleanPreferencesKey("show_grid")
    private val keySaveLocation = booleanPreferencesKey("save_location")
    private val keyFlashEffectEnabled = booleanPreferencesKey("flash_effect_enabled")
    private val keyFlashEffectStrength = floatPreferencesKey("flash_effect_strength")
    private val keyRememberCameraSettings = booleanPreferencesKey("remember_camera_settings")
    private val keyFilmId = stringPreferencesKey("selected_film_id")
    private val keyAspectRatio = stringPreferencesKey("photo_aspect_ratio")
    private val keyLensFilterType = stringPreferencesKey("lens_filter_type")
    private val keyLensFilterStrength = intPreferencesKey("lens_filter_strength")
    private val keyCaptureMode = stringPreferencesKey("capture_mode")
    private val keyTimerSeconds = intPreferencesKey("timer_seconds")
    private val keyEv = floatPreferencesKey("camera_ev")
    private val keyZoom = floatPreferencesKey("camera_zoom")
    private val keyFlashMode = stringPreferencesKey("camera_flash_mode")

    val settings: Flow<UserSettings> = context.dataStore.data.map { prefs ->
        val q = prefs[keyQuality]?.let { raw ->
            runCatching { Quality.valueOf(raw) }.getOrNull()
        } ?: Quality.MAX
        val rawStrength = prefs[keyFlashEffectStrength] ?: PhotoRepository.DEFAULT_FLASH_STRENGTH
        val rawFlashMode = prefs[keyFlashMode]?.let { raw ->
            runCatching { FlashMode.valueOf(raw) }.getOrNull()
        } ?: FlashMode.OFF
        val rawEv = prefs[keyEv]?.takeIf { it.isFinite() }?.coerceIn(-4f, 4f) ?: 0f
        val rawZoom = prefs[keyZoom]?.takeIf { it.isFinite() && it > 0f } ?: 1f
        UserSettings(
            themeMode = ThemeMode.fromRaw(prefs[keyThemeMode]),
            quality = q,
            shutterSound = prefs[keyShutterSound] ?: true,
            shutterSoundPreset = ShutterSoundPreset.fromRaw(prefs[keyShutterSoundPreset]),
            dateStampEnabled = prefs[keyDateStampEnabled] ?: false,
            dateStampStyle = DateStampStyle.fromRaw(prefs[keyDateStampStyle]),
            dateStampColor = DateStampColor.fromRaw(prefs[keyDateStampColor]),
            showGrid = prefs[keyShowGrid] ?: false,
            saveLocation = prefs[keySaveLocation] ?: false,
            flashEffectEnabled = prefs[keyFlashEffectEnabled] ?: true,
            flashEffectStrength = rawStrength.coerceIn(0.10f, 1.00f),
            rememberCameraSettings = prefs[keyRememberCameraSettings] ?: true,
            selectedFilmId = prefs[keyFilmId] ?: "portrait400",
            aspectRatio = PhotoRatio.fromRaw(prefs[keyAspectRatio]),
            lensFilterType = LensFilterType.fromRaw(prefs[keyLensFilterType]),
            lensFilterStrength = (prefs[keyLensFilterStrength] ?: LensFilterType.DEFAULT_STRENGTH)
                .coerceIn(LensFilterType.MIN_STRENGTH, LensFilterType.MAX_STRENGTH),
            captureMode = CaptureMode.fromRaw(prefs[keyCaptureMode]),
            timerSeconds = (prefs[keyTimerSeconds] ?: 0).coerceIn(0, 10),
            ev = rawEv,
            zoom = rawZoom,
            flashMode = rawFlashMode,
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

    suspend fun setDateStampEnabled(enabled: Boolean) {
        context.dataStore.edit { it[keyDateStampEnabled] = enabled }
    }

    suspend fun setDateStampStyle(style: DateStampStyle) {
        context.dataStore.edit { it[keyDateStampStyle] = style.id }
    }

    suspend fun setDateStampColor(color: DateStampColor) {
        context.dataStore.edit { it[keyDateStampColor] = color.id }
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

    suspend fun setRememberCameraSettings(enabled: Boolean) {
        context.dataStore.edit { it[keyRememberCameraSettings] = enabled }
    }

    suspend fun setSelectedFilmId(filmId: String) {
        context.dataStore.edit { it[keyFilmId] = filmId }
    }

    suspend fun setAspectRatio(ratio: PhotoRatio) {
        context.dataStore.edit { it[keyAspectRatio] = ratio.name }
    }

    suspend fun setLensFilter(type: LensFilterType, strength: Int) {
        val clamped = strength.coerceIn(LensFilterType.MIN_STRENGTH, LensFilterType.MAX_STRENGTH)
        context.dataStore.edit {
            it[keyLensFilterType] = type.id
            it[keyLensFilterStrength] = clamped
        }
    }

    suspend fun setCaptureMode(mode: CaptureMode) {
        context.dataStore.edit { it[keyCaptureMode] = mode.name }
    }

    suspend fun setTimerSeconds(seconds: Int) {
        context.dataStore.edit { it[keyTimerSeconds] = seconds.coerceIn(0, 10) }
    }

    suspend fun setEv(ev: Float) {
        if (!ev.isFinite()) return
        context.dataStore.edit { it[keyEv] = ev.coerceIn(-4f, 4f) }
    }

    suspend fun setZoom(zoom: Float) {
        if (!zoom.isFinite() || zoom <= 0f) return
        context.dataStore.edit { it[keyZoom] = zoom }
    }

    suspend fun setFlashMode(mode: FlashMode) {
        context.dataStore.edit { it[keyFlashMode] = mode.name }
    }

    /** Snapshots all live-view controls at once (e.g. when the user toggles Remember Camera Settings ON). */
    suspend fun saveAllCameraControls(
        filmId: String,
        aspectRatio: PhotoRatio,
        lensFilterType: LensFilterType,
        lensFilterStrength: Int,
        captureMode: CaptureMode,
        timerSeconds: Int,
        ev: Float,
        zoom: Float,
        flashMode: FlashMode,
    ) {
        context.dataStore.edit {
            it[keyFilmId] = filmId
            it[keyAspectRatio] = aspectRatio.name
            it[keyLensFilterType] = lensFilterType.id
            it[keyLensFilterStrength] = lensFilterStrength.coerceIn(LensFilterType.MIN_STRENGTH, LensFilterType.MAX_STRENGTH)
            it[keyCaptureMode] = captureMode.name
            it[keyTimerSeconds] = timerSeconds.coerceIn(0, 10)
            if (ev.isFinite()) it[keyEv] = ev.coerceIn(-4f, 4f)
            if (zoom.isFinite() && zoom > 0f) it[keyZoom] = zoom
            it[keyFlashMode] = flashMode.name
        }
    }
}
