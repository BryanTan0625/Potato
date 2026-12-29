package app.potato.camera

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.potato.camera.camera.CameraController
import app.potato.camera.camera.CameraProfile
import app.potato.camera.camera.CaptureMode
import app.potato.camera.camera.DateStampColor
import app.potato.camera.camera.DateStampStyle
import app.potato.camera.camera.DeviceCapabilityProbe
import app.potato.camera.camera.FlashMode
import app.potato.camera.camera.LensFilterType
import app.potato.camera.camera.PhotoRatio
import app.potato.camera.camera.Quality
import app.potato.camera.data.PhotoEntity
import app.potato.camera.data.PhotoRepository
import app.potato.camera.data.SettingsRepository
import app.potato.camera.data.UserSettings
import app.potato.camera.preview.ExportedLiveClip
import app.potato.camera.preview.FilmPreviewRenderer
import app.potato.camera.preview.LivePhotoRecorder
import app.potato.camera.ui.theme.ThemeMode
import app.potato.camera.util.AnalogShutterAudio
import app.potato.camera.util.LocationHelper
import app.potato.camera.util.OrientationTracker
import app.potato.camera.util.ShutterHaptics
import app.potato.camera.util.ShutterSoundPreset
import app.potato.camera.util.StorageGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.potato_core.FilmInfo
import uniffi.potato_core.PreviewLut
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

sealed interface AppScreen {
    data object Camera : AppScreen
    data object Gallery : AppScreen
    data class Viewer(val photoId: String) : AppScreen
}

class CameraViewModel(app: Application) : AndroidViewModel(app) {

    val repository = PhotoRepository(app)
    private val settingsRepo = SettingsRepository(app)
    val locationHelper = LocationHelper(app)

    val photos: StateFlow<List<PhotoEntity>> = repository.photos
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val settings: StateFlow<UserSettings> = settingsRepo.settings
        .stateIn(viewModelScope, SharingStarted.Eagerly, UserSettings())

    var profile by mutableStateOf<CameraProfile?>(null)
        private set
    var backProfile by mutableStateOf<CameraProfile?>(null)
        private set
    var frontProfile by mutableStateOf<CameraProfile?>(null)
        private set
    var isFrontCamera by mutableStateOf(false)
        private set
    val canSwitchCamera: Boolean get() = backProfile != null && frontProfile != null
    var cameraSwitchToken by mutableIntStateOf(0)
        private set
    var isSwitchingCamera by mutableStateOf(false)
        private set
    var controller by mutableStateOf<CameraController?>(null)
        private set
    var coreVersion by mutableStateOf("loading…")
        private set
    var films by mutableStateOf<List<FilmInfo>>(emptyList())
        private set
    var isInitialized by mutableStateOf(false)
        private set
    private var cameraScreenActive = false
    private var pendingSurfaceTexture: SurfaceTexture? = null

    private val lutCache = ConcurrentHashMap<String, PreviewLut>()

    var screen by mutableStateOf<AppScreen>(AppScreen.Camera)
        private set

    var selectedFilm by mutableStateOf<FilmInfo?>(null)
        private set
    var currentPreviewLut by mutableStateOf<PreviewLut?>(null)
        private set

    var ev by mutableFloatStateOf(0f)
        private set
    var zoom by mutableFloatStateOf(1f)
        private set
    var aspectRatio by mutableStateOf(PhotoRatio.DEFAULT)
        private set
    /** Active optical screw-on lens filter (`OFF`, `BLACK_MIST`, `WHITE_MIST`, `GLARE`, `ATMOS`). */
    var lensFilterType by mutableStateOf(LensFilterType.DEFAULT)
        private set
    /** Active optical lens filter grade (`1..3`, preserved across type switches; effective `0` when [lensFilterType] is OFF). */
    var lensFilterStrength by mutableIntStateOf(LensFilterType.DEFAULT_STRENGTH)
        private set
    /** Self-timer delay in seconds (`0` = Off, `1..10`). */
    var timerSeconds by mutableIntStateOf(0)
        private set
    /** Active self-timer countdown remaining in seconds (`0` when idle). */
    var countdownRemaining by mutableIntStateOf(0)
        private set
    val isCountingDown: Boolean get() = countdownRemaining > 0
    /** Active capture mode (`NORMAL` on fresh launch; switchable to `DOUBLE_EXPOSURE` or `LIVE_PHOTO`). */
    var captureMode by mutableStateOf(CaptureMode.DEFAULT)
        private set
    val doubleExposureEnabled: Boolean get() = captureMode == CaptureMode.DOUBLE_EXPOSURE
    val livePhotoEnabled: Boolean get() = captureMode == CaptureMode.LIVE_PHOTO
    /** True while collecting the 1.5 s post-shutter Live Photo tail (after 1.5 s rolling pre-shutter). */
    var isRecordingLivePhoto by mutableStateOf(false)
        private set
    /** Normalized post-shutter tail progress (`0f..1f`) for the shutter ring arc during Live Photo capture. */
    var livePhotoProgress by mutableFloatStateOf(0f)
        private set
    @Volatile private var previewRenderer: FilmPreviewRenderer? = null
    @Volatile private var activeLiveRecorder: LivePhotoRecorder? = null
    @Volatile private var liveAbortRequested: Boolean = false
    private val liveBufferMutex = Mutex()
    private val liveBufferGen = AtomicInteger(0)
    /** Translucent film-graded preview of Exposure 1 while waiting for Exposure 2. */
    var pendingGhostBitmap by mutableStateOf<Bitmap?>(null)
        private set
    /** Rotation in degrees to align [pendingGhostBitmap] with the portrait-locked live viewfinder. */
    var pendingGhostRotationDeg by mutableFloatStateOf(0f)
        private set
    /** True when Exposure 1 of a double exposure has been captured and is waiting for Exposure 2. */
    var hasPendingFirstExposure by mutableStateOf(false)
        private set
    private var pendingFirstNegFile: File? = null
    private var pendingFirstFlashFired: Boolean = false
    /** Always starts at OFF on every fresh launch to prevent accidental flashes. */
    var flashMode by mutableStateOf(FlashMode.OFF)
        private set

    /** Shutter is locked until BOTH 1.5 s film-advance delay AND full-resolution Rust render finish. */
    var shutterBusy by mutableStateOf(false)
        private set
    /** IDs of photos currently auto-saving a full-resolution adjustment re-render in the background. */
    var savingPhotoIds by mutableStateOf<Set<String>>(emptySet())
        private set
    private data class PendingPhotoEdit(val ev: Float, val wb: Float)
    private val saveMutexByPhoto = ConcurrentHashMap<String, Mutex>()
    private val pendingEditsByPhoto = ConcurrentHashMap<String, PendingPhotoEdit>()
    private val activeSaveCountByPhoto = ConcurrentHashMap<String, AtomicInteger>()
    private val resolvingLocationIds = ConcurrentHashMap.newKeySet<String>()
    var lastThumbnail by mutableStateOf<Bitmap?>(null)
        private set
    /** Increments whenever a newly developed photo finishes so the gallery thumbnail plays a developing fade. */
    var developedCounter by mutableIntStateOf(0)
        private set
    var message by mutableStateOf<String?>(null)
    /** Increments on every shot, drives the blackout flash in the UI. */
    var shotCounter by mutableIntStateOf(0)
        private set
    /** Target in-place UI rotation in degrees (`0f`, `+90f`, or `-90f`) for portrait-locked screens. */
    var uiRotationDegrees by mutableFloatStateOf(0f)
        private set
    private var snappedSensorOrientation: Int = 0
    private var autoRotateEnabled: Boolean = false

    private val shutterAudio = AnalogShutterAudio()
    private val shutterHaptics = ShutterHaptics(app)
    private var auditionJob: Job? = null
    private var countdownJob: Job? = null
    @Volatile
    private var lastPreparedShutterPreset: ShutterSoundPreset? = null

    init {
        // Run binder probe, native JNA load, film catalog parse, and initial 48^3 LUT bake off the Main thread.
        viewModelScope.launch {
            val (cameras, version, catalog) = withContext(Dispatchers.Default) {
                val c = runCatching { DeviceCapabilityProbe.probeAll(app) }
                    .onFailure { Log.e(TAG, "Probe failed", it) }.getOrNull()
                val v = runCatching { uniffi.potato_core.coreVersion() }
                    .getOrElse { "unavailable (${it.message})" }
                val f = runCatching { uniffi.potato_core.listFilms() }
                    .onFailure { Log.e(TAG, "listFilms failed", it) }
                    .getOrDefault(emptyList())
                Triple(c, v, f)
            }
            backProfile = cameras?.back
            frontProfile = cameras?.front
            val probed = cameras?.defaultProfile
            profile = probed
            isFrontCamera = probed?.isFrontFacing == true
            if (probed != null) {
                zoom = 1f.coerceIn(probed.zoomMin, probed.zoomMax)
            }
            coreVersion = version
            films = catalog
            val ctrl = probed?.let { CameraController(app, it) }
            controller = ctrl
            val curSettings = settingsRepo.settings.first()
            ctrl?.setQuality(curSettings.quality)
            ctrl?.deviceOrientation = snappedSensorOrientation

            if (curSettings.rememberCameraSettings) {
                val restoredFilm = catalog.firstOrNull { it.id == curSettings.selectedFilmId } ?: catalog.firstOrNull()
                if (restoredFilm != null) {
                    applySelectedFilm(restoredFilm)
                }
                aspectRatio = curSettings.aspectRatio
                lensFilterType = curSettings.lensFilterType
                lensFilterStrength = curSettings.lensFilterStrength
                    .coerceIn(LensFilterType.MIN_STRENGTH, LensFilterType.MAX_STRENGTH)
                captureMode = curSettings.captureMode
                timerSeconds = curSettings.timerSeconds.coerceIn(0, MAX_TIMER_SECONDS)
                if (probed != null) {
                    zoom = curSettings.zoom.coerceIn(probed.zoomMin, probed.zoomMax)
                    ev = if (probed.aeCompensationMax > probed.aeCompensationMin) {
                        uniffi.potato_core.snapEv(curSettings.ev.coerceIn(probed.evMin, probed.evMax), probed.evUiStep)
                    } else {
                        0f
                    }
                    flashMode = if (probed.flashAvailable) curSettings.flashMode else FlashMode.OFF
                }
            } else {
                val defaultFilm = catalog.firstOrNull { it.id == "portrait400" } ?: catalog.firstOrNull()
                if (defaultFilm != null) {
                    applySelectedFilm(defaultFilm)
                }
                aspectRatio = PhotoRatio.DEFAULT
                lensFilterType = LensFilterType.DEFAULT
                lensFilterStrength = LensFilterType.DEFAULT_STRENGTH
                captureMode = CaptureMode.DEFAULT
                timerSeconds = 0
                ev = 0f
                if (probed != null) {
                    zoom = 1f.coerceIn(probed.zoomMin, probed.zoomMax)
                }
                flashMode = FlashMode.OFF
            }

            ctrl?.setFlashMode(flashMode)
            ctrl?.setEv(ev)
            ctrl?.setZoom(zoom)
            isInitialized = true
            syncLivePhotoBufferState()

            pendingSurfaceTexture?.let { st ->
                if (cameraScreenActive && screen == AppScreen.Camera) {
                    ctrl?.start(st)
                }
            }
        }

        viewModelScope.launch {
            photos.collectLatest { list ->
                val newest = list.firstOrNull()
                lastThumbnail = if (newest != null) {
                    withContext(Dispatchers.IO) { BitmapFactory.decodeFile(newest.thumbPath) }
                } else {
                    null
                }
            }
        }

        // Observe individual DataStore preference keys so unrelated updates never snap back active scrubs.
        viewModelScope.launch {
            settings.map { it.quality }.distinctUntilChanged().collectLatest { q ->
                controller?.setQuality(q)
            }
        }
        viewModelScope.launch {
            settings.map { it.shutterSound to it.shutterSoundPreset }.distinctUntilChanged()
                .collectLatest { (soundOn, preset) ->
                    if (soundOn && lastPreparedShutterPreset != preset) {
                        lastPreparedShutterPreset = preset
                        withContext(Dispatchers.Default) {
                            shutterAudio.prepare(preset)
                        }
                    }
                }
        }
        viewModelScope.launch {
            settings.map { it.saveLocation }.distinctUntilChanged().collectLatest { saveLoc ->
                if (saveLoc && locationHelper.hasPermission()) {
                    locationHelper.startIfPermitted()
                } else {
                    locationHelper.stop()
                }
            }
        }
    }

    fun openGallery() {
        cancelCountdown()
        stopLivePhotoBufferAsync(abortActiveShot = true)
        cameraScreenActive = false
        pendingSurfaceTexture = null
        screen = AppScreen.Gallery
    }
    fun openCamera() { screen = AppScreen.Camera }
    fun openViewer(photoId: String) {
        cancelCountdown()
        stopLivePhotoBufferAsync(abortActiveShot = true)
        cameraScreenActive = false
        pendingSurfaceTexture = null
        screen = AppScreen.Viewer(photoId)
    }

    fun onResumeCamera() {
        cameraScreenActive = true
        pendingSurfaceTexture?.let { st ->
            if (screen == AppScreen.Camera) {
                controller?.start(st)
            }
        }
        if (settings.value.saveLocation) locationHelper.startIfPermitted()
        syncLivePhotoBufferState()
    }

    fun onSurfaceTexture(st: SurfaceTexture) {
        if (screen != AppScreen.Camera) return
        pendingSurfaceTexture = st
        if (!cameraScreenActive) return
        controller?.start(st)
        if (settings.value.saveLocation) locationHelper.startIfPermitted()
    }

    fun attachPreviewRenderer(renderer: FilmPreviewRenderer?) {
        val prev = previewRenderer
        if (prev != null && prev !== renderer) {
            prev.attachLiveRecorder(null)
        }
        previewRenderer = renderer
        syncLivePhotoBufferState()
    }

    fun onStop() {
        cameraScreenActive = false
        pendingSurfaceTexture = null
        isSwitchingCamera = false
        cancelCountdown()
        stopLivePhotoBufferAsync(abortActiveShot = true)
        auditionJob?.cancel()
        shutterAudio.stop()
        shutterHaptics.cancel()
        controller?.stop()
        locationHelper.stop()
    }

    /**
     * Toggles between the back and front camera.
     * Returns the transition token if a switch began, or `null` when unavailable/busy.
     */
    fun switchCamera(): Int? {
        if (!canSwitchCamera || shutterBusy || isSwitchingCamera || isRecordingLivePhoto) return null
        val targetFront = !isFrontCamera
        val target = if (targetFront) frontProfile else backProfile
        if (target == null) return null

        cancelCountdown()
        val token = ++cameraSwitchToken
        isSwitchingCamera = true
        stopLivePhotoBufferAsync()
        isFrontCamera = targetFront
        profile = target

        val nextZoom = 1f.coerceIn(target.zoomMin, target.zoomMax)
        zoom = nextZoom
        val nextEv = if (target.aeCompensationMax > target.aeCompensationMin) {
            uniffi.potato_core.snapEv(ev.coerceIn(target.evMin, target.evMax), target.evUiStep)
        } else {
            0f
        }
        ev = nextEv

        controller?.switchProfile(
            newProfile = target,
            initialZoom = nextZoom,
            initialEv = nextEv,
            initialFlashMode = flashMode,
        )
        return token
    }

    fun onCameraSwitchAnimationFinished(token: Int) {
        if (token == cameraSwitchToken) {
            isSwitchingCamera = false
            syncLivePhotoBufferState()
        }
    }

    fun selectFilm(film: FilmInfo) {
        if (isRecordingLivePhoto) return
        applySelectedFilm(film)
        if (settings.value.rememberCameraSettings) {
            viewModelScope.launch { settingsRepo.setSelectedFilmId(film.id) }
        }
    }

    /** Updates the live viewfinder and UI selection immediately without writing DataStore mid-scrub. */
    fun previewFilm(film: FilmInfo) {
        if (isRecordingLivePhoto) return
        if (selectedFilm?.id != film.id) {
            applySelectedFilm(film)
        }
    }

    /** Persists the currently previewed film stock once a hold-and-drag scrub finishes. */
    fun commitSelectedFilm() {
        val id = selectedFilm?.id ?: return
        if (settings.value.rememberCameraSettings && settings.value.selectedFilmId != id) {
            viewModelScope.launch { settingsRepo.setSelectedFilmId(id) }
        }
    }

    private fun applySelectedFilm(film: FilmInfo) {
        selectedFilm = film
        viewModelScope.launch(Dispatchers.Default) {
            val lut = loadLut(film.id)
            withContext(Dispatchers.Main) {
                if (selectedFilm?.id == film.id) {
                    currentPreviewLut = lut
                }
            }
        }
    }

    private fun loadLut(filmId: String): PreviewLut? =
        lutCache.getOrPut(filmId) {
            runCatching { uniffi.potato_core.filmPreviewLut(filmId) }
                .onFailure { Log.e(TAG, "filmPreviewLut($filmId) failed", it) }
                .getOrNull() ?: return null
        }

    fun updateEv(value: Float) {
        ev = uniffi.potato_core.snapEv(value, profile?.evUiStep ?: (1f / 3f))
        controller?.setEv(ev)
        if (settings.value.rememberCameraSettings) {
            val snapped = ev
            viewModelScope.launch { settingsRepo.setEv(snapped) }
        }
    }

    fun updateZoom(value: Float) {
        zoom = value
        controller?.setZoom(value)
        if (settings.value.rememberCameraSettings) {
            viewModelScope.launch { settingsRepo.setZoom(value) }
        }
    }

    fun updateTimerSeconds(seconds: Int) {
        val clamped = seconds.coerceIn(0, MAX_TIMER_SECONDS)
        timerSeconds = clamped
        if (settings.value.rememberCameraSettings) {
            viewModelScope.launch { settingsRepo.setTimerSeconds(clamped) }
        }
    }

    /** Switches capture mode; leaving Double Exposure cleanly discards any staged Exposure 1. */
    fun selectCaptureMode(mode: CaptureMode) {
        if (isRecordingLivePhoto) return
        cancelCountdown()
        if (captureMode == CaptureMode.DOUBLE_EXPOSURE && mode != CaptureMode.DOUBLE_EXPOSURE) {
            discardPendingDoubleExposure()
        }
        captureMode = mode
        if (settings.value.rememberCameraSettings) {
            viewModelScope.launch { settingsRepo.setCaptureMode(mode) }
        }
        syncLivePhotoBufferState()
    }

    fun selectLensFilterType(type: LensFilterType) {
        if (isRecordingLivePhoto) return
        lensFilterType = type
        if (settings.value.rememberCameraSettings) {
            val grade = lensFilterStrength
            viewModelScope.launch { settingsRepo.setLensFilter(type, grade) }
        }
    }

    /** Updates the live viewfinder immediately without writing DataStore mid-scrub. */
    fun previewLensFilterType(type: LensFilterType) {
        if (isRecordingLivePhoto) return
        if (lensFilterType != type) {
            lensFilterType = type
        }
    }

    /** Persists the currently previewed lens filter once a hold-and-drag scrub finishes. */
    fun commitLensFilter() {
        if (isRecordingLivePhoto) return
        if (settings.value.rememberCameraSettings) {
            val curType = lensFilterType
            val curGrade = lensFilterStrength
            viewModelScope.launch { settingsRepo.setLensFilter(curType, curGrade) }
        }
    }

    fun selectLensFilterStrength(grade: Int) {
        if (isRecordingLivePhoto) return
        val clamped = grade.coerceIn(LensFilterType.MIN_STRENGTH, LensFilterType.MAX_STRENGTH)
        lensFilterStrength = clamped
        if (settings.value.rememberCameraSettings) {
            val curType = lensFilterType
            viewModelScope.launch { settingsRepo.setLensFilter(curType, clamped) }
        }
    }

    fun cycleLensFilterStrength() {
        if (!lensFilterType.isActive) return
        selectLensFilterStrength(LensFilterType.nextStrength(lensFilterStrength))
    }

    fun resetLensFilter() {
        selectLensFilterType(LensFilterType.OFF)
    }

    /** Called after the runtime `RECORD_AUDIO` permission dialog completes so the rolling buffer picks up audio. */
    fun onAudioPermissionResult(@Suppress("UNUSED_PARAMETER") granted: Boolean) {
        syncLivePhotoBufferState()
    }

    /**
     * Reconciles the continuous rolling Live Photo ring-buffer encoder with current screen, mode,
     * aspect ratio, camera-switch state, and microphone permission.
     */
    private fun syncLivePhotoBufferState() {
        val renderer = previewRenderer
        val shouldRun = cameraScreenActive &&
            screen == AppScreen.Camera &&
            captureMode == CaptureMode.LIVE_PHOTO &&
            renderer != null &&
            !isSwitchingCamera

        if (!shouldRun) {
            stopLivePhotoBufferAsync()
            return
        }

        val (targetW, targetH) = LivePhotoRecorder.computeVideoDimensions(aspectRatio.portraitAspect)
        val wantAudio = hasAudioPermission()
        val existing = activeLiveRecorder
        if (existing != null && existing.isRunning &&
            existing.videoWidth == targetW &&
            existing.videoHeight == targetH &&
            existing.recordAudio == wantAudio
        ) {
            renderer?.attachLiveRecorder(existing)
            return
        }

        val gen = liveBufferGen.incrementAndGet()
        viewModelScope.launch {
            liveBufferMutex.withLock {
                if (liveBufferGen.get() != gen) return@withLock
                val curRenderer = previewRenderer
                val stillWant = cameraScreenActive &&
                    screen == AppScreen.Camera &&
                    captureMode == CaptureMode.LIVE_PHOTO &&
                    curRenderer != null &&
                    !isSwitchingCamera
                if (!stillWant) {
                    stopActiveRecorderLocked()
                    return@withLock
                }

                val curExisting = activeLiveRecorder
                if (curExisting != null && curExisting.isRunning &&
                    curExisting.videoWidth == targetW &&
                    curExisting.videoHeight == targetH &&
                    curExisting.recordAudio == wantAudio
                ) {
                    curRenderer?.attachLiveRecorder(curExisting)
                    return@withLock
                }

                stopActiveRecorderLocked()

                val next = LivePhotoRecorder(
                    videoWidth = targetW,
                    videoHeight = targetH,
                    recordAudio = wantAudio,
                )
                val started = withContext(Dispatchers.Default) { next.start() }
                if (!started) return@withLock

                val stillValid = liveBufferGen.get() == gen &&
                    cameraScreenActive &&
                    screen == AppScreen.Camera &&
                    captureMode == CaptureMode.LIVE_PHOTO &&
                    previewRenderer === curRenderer &&
                    !isSwitchingCamera
                if (!stillValid) {
                    withContext(Dispatchers.Default) { next.stop() }
                    return@withLock
                }

                activeLiveRecorder = next
                curRenderer?.attachLiveRecorder(next)
            }
        }
    }

    private suspend fun stopActiveRecorderLocked() {
        previewRenderer?.attachLiveRecorder(null)
        val old = activeLiveRecorder
        activeLiveRecorder = null
        if (old != null) {
            withContext(Dispatchers.Default) { old.stop() }
        }
    }

    private fun stopLivePhotoBufferAsync(abortActiveShot: Boolean = false) {
        if (abortActiveShot) {
            liveAbortRequested = true
            isRecordingLivePhoto = false
            livePhotoProgress = 0f
        }
        liveBufferGen.incrementAndGet()
        previewRenderer?.attachLiveRecorder(null)
        val immediateOld = activeLiveRecorder
        activeLiveRecorder = null
        if (immediateOld != null) {
            viewModelScope.launch {
                liveBufferMutex.withLock {
                    withContext(Dispatchers.Default) { immediateOld.stop() }
                }
            }
        }
    }

    /**
     * Returns the already-running rolling [LivePhotoRecorder] with zero latency when warmed up,
     * or awaits/starts it cleanly under [liveBufferMutex] if the user pressed shutter immediately
     * after entering Live Photo mode.
     */
    private suspend fun ensureLiveRecorderReady(
        shotAspectRatio: PhotoRatio,
        renderer: FilmPreviewRenderer,
    ): LivePhotoRecorder? {
        val (targetW, targetH) = LivePhotoRecorder.computeVideoDimensions(shotAspectRatio.portraitAspect)
        val existing = activeLiveRecorder
        if (existing != null && existing.isRunning &&
            existing.videoWidth == targetW &&
            existing.videoHeight == targetH
        ) {
            renderer.attachLiveRecorder(existing)
            return existing
        }
        return liveBufferMutex.withLock {
            val cur = activeLiveRecorder
            if (cur != null && cur.isRunning &&
                cur.videoWidth == targetW &&
                cur.videoHeight == targetH
            ) {
                renderer.attachLiveRecorder(cur)
                return@withLock cur
            }
            if (!cameraScreenActive || screen != AppScreen.Camera || captureMode != CaptureMode.LIVE_PHOTO) {
                return@withLock null
            }
            stopActiveRecorderLocked()
            val next = LivePhotoRecorder(
                videoWidth = targetW,
                videoHeight = targetH,
                recordAudio = hasAudioPermission(),
            )
            val started = withContext(Dispatchers.Default) { next.start() }
            if (!started) return@withLock null
            activeLiveRecorder = next
            renderer.attachLiveRecorder(next)
            next
        }
    }

    fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(getApplication(), Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /** Discards the staged Exposure 1 (temp file + ghost preview) so the user can retake Shot 1. */
    fun discardPendingDoubleExposure() {
        cancelCountdown()
        val oldFile = pendingFirstNegFile
        pendingFirstNegFile = null
        pendingFirstFlashFired = false
        hasPendingFirstExposure = false
        pendingGhostBitmap = null
        pendingGhostRotationDeg = 0f
        if (oldFile != null) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { oldFile.delete() }
            }
        }
    }

    fun cancelCountdown() {
        countdownJob?.cancel()
        countdownJob = null
        countdownRemaining = 0
    }

    /**
     * Unified shutter button entrypoint:
     * - Cancels an active countdown if one is running.
     * - Fires immediately when [timerSeconds] is 0.
     * - Runs a 1-second tick countdown and then calls [shoot] when [timerSeconds] > 0.
     */
    fun onShutterPressed() {
        if (isRecordingLivePhoto) return
        if (isCountingDown) {
            cancelCountdown()
            return
        }
        val delaySec = timerSeconds
        if (delaySec <= 0) {
            shoot()
            return
        }
        if (controller == null || selectedFilm == null || shutterBusy || isSwitchingCamera) return
        if (!StorageGuard.hasEnoughSpace(getApplication())) {
            message = "Low storage space — free at least 120 MB to shoot"
            return
        }
        countdownJob = viewModelScope.launch {
            try {
                for (sec in delaySec downTo 1) {
                    countdownRemaining = sec
                    delay(1000L)
                }
                countdownRemaining = 0
                countdownJob = null
                shoot()
            } finally {
                if (countdownRemaining != 0) {
                    countdownRemaining = 0
                }
            }
        }
    }

    fun selectAspectRatio(ratio: PhotoRatio) {
        if (isRecordingLivePhoto) return
        aspectRatio = ratio
        if (settings.value.rememberCameraSettings) {
            viewModelScope.launch { settingsRepo.setAspectRatio(ratio) }
        }
        syncLivePhotoBufferState()
    }

    /** Updates the live viewfinder and UI selection immediately without writing DataStore mid-scrub. */
    fun previewAspectRatio(ratio: PhotoRatio) {
        if (isRecordingLivePhoto) return
        if (aspectRatio != ratio) {
            aspectRatio = ratio
        }
    }

    /** Persists the currently previewed aspect ratio once a hold-and-drag scrub finishes. */
    fun commitAspectRatio() {
        if (isRecordingLivePhoto) return
        val current = aspectRatio
        if (settings.value.rememberCameraSettings && settings.value.aspectRatio != current) {
            viewModelScope.launch { settingsRepo.setAspectRatio(current) }
        }
        syncLivePhotoBufferState()
    }

    fun cycleFlashMode() {
        if (profile?.flashAvailable != true) return
        val next = flashMode.next()
        flashMode = next
        controller?.setFlashMode(next)
        if (settings.value.rememberCameraSettings) {
            viewModelScope.launch { settingsRepo.setFlashMode(next) }
        }
    }

    fun updateRememberCameraSettings(enabled: Boolean) {
        val curFilmId = selectedFilm?.id ?: settings.value.selectedFilmId
        val curRatio = aspectRatio
        val curLensType = lensFilterType
        val curLensGrade = lensFilterStrength
        val curMode = captureMode
        val curTimer = timerSeconds
        val curEv = ev
        val curZoom = zoom
        val curFlash = flashMode
        viewModelScope.launch {
            settingsRepo.setRememberCameraSettings(enabled)
            if (enabled) {
                settingsRepo.saveAllCameraControls(
                    filmId = curFilmId,
                    aspectRatio = curRatio,
                    lensFilterType = curLensType,
                    lensFilterStrength = curLensGrade,
                    captureMode = curMode,
                    timerSeconds = curTimer,
                    ev = curEv,
                    zoom = curZoom,
                    flashMode = curFlash,
                )
            }
        }
    }

    fun focusAt(normX: Float, normY: Float) {
        controller?.focusAndMeterAt(normX, normY)
    }

    fun updateThemeMode(mode: ThemeMode) {
        viewModelScope.launch { settingsRepo.setThemeMode(mode) }
    }

    fun updateQuality(value: Quality) {
        controller?.setQuality(value)
        viewModelScope.launch { settingsRepo.setQuality(value) }
    }

    fun updateShutterSound(enabled: Boolean) {
        if (!enabled) {
            auditionJob?.cancel()
            shutterAudio.stop()
            shutterHaptics.cancel()
        }
        viewModelScope.launch { settingsRepo.setShutterSound(enabled) }
    }

    fun updateShutterSoundPreset(preset: ShutterSoundPreset) {
        if (settings.value.shutterSoundPreset != preset) {
            viewModelScope.launch { settingsRepo.setShutterSoundPreset(preset) }
        }
        auditionShutterPreset(preset)
    }

    fun auditionShutterPreset(preset: ShutterSoundPreset) {
        auditionJob?.cancel()
        shutterHaptics.cancel()
        auditionJob = viewModelScope.launch(Dispatchers.Default) {
            shutterAudio.prepare(preset)
            if (isActive) {
                lastPreparedShutterPreset = preset
                shutterAudio.play(preset)
            }
        }
        shutterHaptics.play(preset)
    }

    fun updateShowGrid(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setShowGrid(enabled) }
    }

    fun updateDateStampEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setDateStampEnabled(enabled) }
    }

    fun updateDateStampStyle(style: DateStampStyle) {
        viewModelScope.launch { settingsRepo.setDateStampStyle(style) }
    }

    fun updateDateStampColor(color: DateStampColor) {
        viewModelScope.launch { settingsRepo.setDateStampColor(color) }
    }

    fun updateSaveLocation(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setSaveLocation(enabled) }
        if (enabled) locationHelper.startIfPermitted() else locationHelper.stop()
    }

    fun updateFlashEffectEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setFlashEffectEnabled(enabled) }
    }

    fun updateFlashEffectStrength(strength: Float) {
        viewModelScope.launch { settingsRepo.setFlashEffectStrength(strength) }
    }

    fun onRawOrientationChanged(rawDegrees: Int) {
        val snapped = OrientationTracker.snapWithHysteresis(rawDegrees, snappedSensorOrientation)
        if (snapped != snappedSensorOrientation) {
            snappedSensorOrientation = snapped
            controller?.deviceOrientation = snapped
            recomputeUiRotation()
        }
    }

    fun setAutoRotateEnabled(enabled: Boolean) {
        if (autoRotateEnabled != enabled) {
            autoRotateEnabled = enabled
            recomputeUiRotation()
        }
    }

    private fun recomputeUiRotation() {
        uiRotationDegrees = OrientationTracker.nextUiRotation(
            currentUiRotation = uiRotationDegrees,
            snappedSensorDeg = snappedSensorOrientation,
            autoRotateEnabled = autoRotateEnabled,
        )
    }

    fun shoot() {
        val c = controller ?: return
        val film = selectedFilm ?: return
        if (shutterBusy || isSwitchingCamera) return

        if (!StorageGuard.hasEnoughSpace(getApplication())) {
            message = "Low storage space — free at least 120 MB to shoot"
            return
        }

        shutterBusy = true
        val curSettings = settings.value
        val playSound = curSettings.shutterSound
        val shotShutterPreset = curSettings.shutterSoundPreset
        val shotQuality = curSettings.quality
        val shotAspectRatio = aspectRatio
        val shotLensFilterType = lensFilterType
        val shotLensFilterStrength = shotLensFilterType.effectiveStrength(lensFilterStrength)
        val shotFlashStrength = if (curSettings.flashEffectEnabled) curSettings.flashEffectStrength else 0f
        val shotDateStampEnabled = curSettings.dateStampEnabled
        val shotDateStampStyle = DateStampStyle.DEFAULT
        val shotDateStampColor = DateStampColor.DEFAULT
        val shotEv = ev
        val shotLocation = if (curSettings.saveLocation) locationHelper.currentLocation() else null
        val isDoubleMode = doubleExposureEnabled
        val isLiveMode = livePhotoEnabled
        val stagedFile = pendingFirstNegFile
        val stagedFlashFired = pendingFirstFlashFired
        val shotDeviceOrientation = snappedSensorOrientation
        val renderer = previewRenderer

        viewModelScope.launch {
            val started = System.currentTimeMillis()
            var isStagingFirst = false
            var liveTempMp4: File? = null
            try {
                if (isLiveMode && renderer != null) {
                    // Live Photo: rolling 1.5 s pre-shutter + 1.5 s post-shutter (~3.0 s total).
                    // Speaker shutter sound is suppressed in Live mode so ambient audio stays clean
                    // around the 1.5 s midpoint; crisp haptic & viewfinder blackout still fire.
                    val rollingRec = ensureLiveRecorderReady(shotAspectRatio, renderer)
                    val shutterPtsSignal = CompletableDeferred<Long?>()
                    val stillDeferred = async {
                        c.capture(
                            onShutterFiring = {
                                shutterHaptics.play(shotShutterPreset)
                                val ptsUs = rollingRec?.markShutterAndPin()
                                shutterPtsSignal.complete(ptsUs)
                                viewModelScope.launch(Dispatchers.Main.immediate) {
                                    shotCounter++
                                }
                            }
                        )
                    }
                    stillDeferred.invokeOnCompletion { shutterPtsSignal.complete(null) }

                    var exportedLive: ExportedLiveClip? = null
                    val shutterPtsUs = shutterPtsSignal.await()
                    if (rollingRec != null && shutterPtsUs != null) {
                        liveAbortRequested = false
                        isRecordingLivePhoto = true
                        livePhotoProgress = 0f
                        try {
                            val tailStartMs = System.currentTimeMillis()
                            while (cameraScreenActive && !liveAbortRequested) {
                                val elapsed = System.currentTimeMillis() - tailStartMs
                                livePhotoProgress = (elapsed.toFloat() / LivePhotoRecorder.POST_SHUTTER_DURATION_MS.toFloat())
                                    .coerceIn(0f, 1f)
                                if (elapsed >= LivePhotoRecorder.POST_SHUTTER_DURATION_MS) break
                                delay(25L)
                            }
                            if (cameraScreenActive && !liveAbortRequested) {
                                // Brief cushion so the final post-shutter frames clear the H.264/AAC pipeline
                                delay(LivePhotoRecorder.ENCODER_DRAIN_CUSHION_MS)
                                val tempMp4 = repository.createTempMotionVideoFile()
                                liveTempMp4 = tempMp4
                                val orientHint = LivePhotoRecorder.videoOrientationHint(shotDeviceOrientation)
                                exportedLive = withContext(Dispatchers.Default) {
                                    rollingRec.exportClip(
                                        outputFile = tempMp4,
                                        shutterPtsUs = shutterPtsUs,
                                        orientationHint = orientHint,
                                    )
                                }
                            }
                        } finally {
                            rollingRec.unpinAfterCapture()
                            isRecordingLivePhoto = false
                            livePhotoProgress = 0f
                        }
                    }

                    val image = stillDeferred.await()
                    val entity = withContext(Dispatchers.Default) {
                        repository.captureAndDevelop(
                            negativeBytes = image.bytes,
                            film = film,
                            captureEv = shotEv,
                            quality = shotQuality,
                            aspectRatio = shotAspectRatio,
                            flashFired = image.flashFired,
                            flashEffectStrength = shotFlashStrength,
                            lensFilterType = shotLensFilterType,
                            lensFilterStrength = shotLensFilterStrength,
                            dateStampEnabled = shotDateStampEnabled,
                            dateStampStyle = shotDateStampStyle,
                            dateStampColor = shotDateStampColor,
                            location = shotLocation,
                            firstFlashFired = image.flashFired,
                            secondFlashFired = false,
                            motionVideoTempFile = exportedLive?.file,
                            motionPresentationUs = exportedLive?.presentationTimestampUs ?: 0L,
                        )
                    }
                    repository.persistNewPhoto(entity)
                    if (entity.latitude != null && entity.longitude != null) {
                        ensurePhotoLocationResolved(entity)
                    }
                    developedCounter++
                    Log.i(
                        TAG,
                        "Developed Live Photo ${entity.width}x${entity.height} (Motion=${entity.motionVideoPath != null}, " +
                            "StillAtUs=${entity.motionPresentationUs}, HDR=${entity.negativeIsHdr}) " +
                            "with ${film.name} -> ${entity.exportUri}"
                    )
                } else {
                    val image = c.capture(
                        onShutterFiring = {
                            if (playSound) shutterAudio.play(shotShutterPreset)
                            shutterHaptics.play(shotShutterPreset)
                            viewModelScope.launch(Dispatchers.Main.immediate) {
                                shotCounter++
                            }
                        }
                    )

                    if (isDoubleMode && stagedFile == null) {
                        // Exposure 1 of 2: stage raw negative on disk and render live viewfinder ghost
                        isStagingFirst = true
                        val tempFile = repository.createPendingDoubleExposureFile()
                        val ghostBmp = withContext(Dispatchers.Default) {
                            tempFile.writeBytes(image.bytes)
                            repository.renderGhostBitmap(
                                negativeFile = tempFile,
                                filmId = film.id,
                                aspectRatio = shotAspectRatio,
                                lensFilterType = shotLensFilterType,
                                lensFilterStrength = shotLensFilterStrength,
                            )
                        }
                        pendingFirstNegFile = tempFile
                        pendingFirstFlashFired = image.flashFired
                        pendingGhostRotationDeg = ghostOverlayRotationDegrees(shotDeviceOrientation)
                        pendingGhostBitmap = ghostBmp
                        hasPendingFirstExposure = true
                        Log.i(TAG, "Staged Double Exposure 1/2 (${image.bytes.size} bytes, rot=${pendingGhostRotationDeg}°)")
                    } else {
                        // Normal single exposure OR Exposure 2 of 2 (physical linear-light double exposure)
                        val firstBytes = if (isDoubleMode && stagedFile != null && stagedFile.exists()) {
                            withContext(Dispatchers.IO) { stagedFile.readBytes() }
                        } else {
                            null
                        }
                        val entity = withContext(Dispatchers.Default) {
                            if (firstBytes != null) {
                                repository.captureAndDevelop(
                                    negativeBytes = firstBytes,
                                    secondNegativeBytes = image.bytes,
                                    film = film,
                                    captureEv = shotEv,
                                    quality = shotQuality,
                                    aspectRatio = shotAspectRatio,
                                    flashFired = stagedFlashFired || image.flashFired,
                                    flashEffectStrength = shotFlashStrength,
                                    lensFilterType = shotLensFilterType,
                                    lensFilterStrength = shotLensFilterStrength,
                                    dateStampEnabled = shotDateStampEnabled,
                                    dateStampStyle = shotDateStampStyle,
                                    dateStampColor = shotDateStampColor,
                                    location = shotLocation,
                                    firstFlashFired = stagedFlashFired,
                                    secondFlashFired = image.flashFired,
                                )
                            } else {
                                repository.captureAndDevelop(
                                    negativeBytes = image.bytes,
                                    film = film,
                                    captureEv = shotEv,
                                    quality = shotQuality,
                                    aspectRatio = shotAspectRatio,
                                    flashFired = image.flashFired,
                                    flashEffectStrength = shotFlashStrength,
                                    lensFilterType = shotLensFilterType,
                                    lensFilterStrength = shotLensFilterStrength,
                                    dateStampEnabled = shotDateStampEnabled,
                                    dateStampStyle = shotDateStampStyle,
                                    dateStampColor = shotDateStampColor,
                                    location = shotLocation,
                                    firstFlashFired = image.flashFired,
                                    secondFlashFired = false,
                                )
                            }
                        }
                        if (stagedFile != null) {
                            pendingFirstNegFile = null
                            pendingFirstFlashFired = false
                            hasPendingFirstExposure = false
                            pendingGhostBitmap = null
                            pendingGhostRotationDeg = 0f
                            withContext(Dispatchers.IO) { runCatching { stagedFile.delete() } }
                        }
                        repository.persistNewPhoto(entity)
                        if (entity.latitude != null && entity.longitude != null) {
                            ensurePhotoLocationResolved(entity)
                        }
                        developedCounter++
                        Log.i(
                            TAG,
                            "Developed ${entity.width}x${entity.height} (HDR=${entity.negativeIsHdr}, " +
                                "DoubleExp=${entity.secondNegativePath != null}, " +
                                "FlashFired=${entity.flashFired}, Flash=${(entity.flashStrength * 100).toInt()}%, " +
                                "GPS=${shotLocation != null}) with ${film.name} -> ${entity.exportUri}"
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val abortedByPause = !cameraScreenActive &&
                    (e.message == "Camera closed" || e.message == "Camera closed during flash metering")
                if (abortedByPause) {
                    Log.i(TAG, "Capture aborted by lifecycle pause")
                } else {
                    Log.e(TAG, "Capture/develop failed", e)
                    message = "Capture failed: ${e.message}"
                }
            } finally {
                liveTempMp4?.let { tmp ->
                    withContext(Dispatchers.IO) { runCatching { tmp.delete() } }
                }
                val minInterval = if (isStagingFirst) MIN_DOUBLE_EXP_STAGE_MS else MIN_SHOT_INTERVAL_MS
                val elapsed = System.currentTimeMillis() - started
                if (elapsed < minInterval) delay(minInterval - elapsed)
                shutterBusy = false
            }
        }
    }

    /**
     * Non-blocking background auto-save triggered on finger release after EV/WB roulette scrubbing.
     * Serializes saves per photo ID and coalesces rapid successive adjustments so the latest EV/WB
     * pair always wins without concurrent file writes.
     */
    fun autoSaveEdits(photo: PhotoEntity, newEv: Float, newWb: Float) {
        val id = photo.id
        val iso = films.firstOrNull { it.id == photo.filmId }?.iso?.toInt() ?: 400
        pendingEditsByPhoto[id] = PendingPhotoEdit(ev = newEv, wb = newWb)
        val mutex = saveMutexByPhoto.computeIfAbsent(id) { Mutex() }
        val activeCount = activeSaveCountByPhoto.computeIfAbsent(id) { AtomicInteger(0) }
        activeCount.incrementAndGet()
        savingPhotoIds = savingPhotoIds + id

        viewModelScope.launch {
            try {
                mutex.withLock {
                    while (true) {
                        val target = pendingEditsByPhoto.remove(id) ?: break
                        withContext(Dispatchers.Default) {
                            repository.reEditAdjustments(id, target.ev, target.wb, iso)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Auto-save edits failed for $id", e)
                message = "Save failed: ${e.message}"
            } finally {
                if (activeCount.decrementAndGet() <= 0) {
                    savingPhotoIds = savingPhotoIds - id
                }
            }
        }
    }

    fun ensurePhotoLocationResolved(photo: PhotoEntity) {
        if (!resolvingLocationIds.add(photo.id)) return
        viewModelScope.launch {
            try {
                repository.ensureLocationResolved(photo)
            } catch (e: Exception) {
                Log.w(TAG, "Location resolution skipped for ${photo.id}: ${e.message}")
            } finally {
                resolvingLocationIds.remove(photo.id)
            }
        }
    }

    fun deletePhoto(photo: PhotoEntity) {
        pendingEditsByPhoto.remove(photo.id)
        resolvingLocationIds.remove(photo.id)
        if ((activeSaveCountByPhoto[photo.id]?.get() ?: 0) <= 0) {
            saveMutexByPhoto.remove(photo.id)
            activeSaveCountByPhoto.remove(photo.id)
        }
        viewModelScope.launch(Dispatchers.IO) {
            repository.delete(photo)
        }
    }

    fun deletePhotos(photos: List<PhotoEntity>) {
        if (photos.isEmpty()) return
        photos.forEach {
            pendingEditsByPhoto.remove(it.id)
            resolvingLocationIds.remove(it.id)
            if ((activeSaveCountByPhoto[it.id]?.get() ?: 0) <= 0) {
                saveMutexByPhoto.remove(it.id)
                activeSaveCountByPhoto.remove(it.id)
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            repository.deleteAll(photos)
        }
    }

    override fun onCleared() {
        cancelCountdown()
        liveAbortRequested = true
        liveBufferGen.incrementAndGet()
        previewRenderer?.attachLiveRecorder(null)
        previewRenderer = null
        val oldRec = activeLiveRecorder
        activeLiveRecorder = null
        if (oldRec != null) {
            Thread({ runCatching { oldRec.stop() } }, "PotatoLiveCleanup").start()
        }
        runCatching { pendingFirstNegFile?.delete() }
        pendingFirstNegFile = null
        auditionJob?.cancel()
        locationHelper.stop()
        controller?.release()
        shutterAudio.release()
        shutterHaptics.cancel()
        repository.close()
    }

    companion object {
        private const val TAG = "PotatoVM"
        const val MIN_SHOT_INTERVAL_MS = 1500L
        const val MIN_DOUBLE_EXP_STAGE_MS = 450L
        const val MAX_TIMER_SECONDS = 10

        /**
         * Maps the snapped sensor orientation (`0`, `90`, `180`, `270`) captured during Shot 1
         * to the Compose rotation needed to align the EXIF-upright ghost bitmap back over the
         * portrait-locked live viewfinder.
         */
        fun ghostOverlayRotationDegrees(captureDeviceOrientation: Int): Float =
            when (((captureDeviceOrientation % 360) + 360) % 360) {
                90 -> 90f
                180 -> 180f
                270 -> -90f
                else -> 0f
            }
    }
}
