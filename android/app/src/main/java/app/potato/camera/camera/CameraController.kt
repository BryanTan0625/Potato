package app.potato.camera.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executor

/** A still photo straight from the camera: the "negative" bytes (JPEG or Ultra HDR JPEG_R). */
class CapturedImage(
    val bytes: ByteArray,
    val config: CaptureConfig,
    val iso: Int?,
    val exposureTimeNs: Long?,
    /** True when hardware flash actually fired for this exposure (accurate in both ON and AUTO). */
    val flashFired: Boolean,
)

/**
 * Owns the Camera2 device and session. All camera state lives on a dedicated handler thread;
 * public methods are thread-safe and post work to it.
 */
class CameraController(context: Context, initialProfile: CameraProfile) {

    sealed interface State {
        data object Closed : State
        data object Opening : State
        data class Ready(
            val config: CaptureConfig,
            val previewSize: Size,
            val cameraId: String,
            val isFrontFacing: Boolean,
        ) : State
        data class Error(val message: String) : State
    }

    @Volatile
    var profile: CameraProfile = initialProfile
        private set

    private val _state = MutableStateFlow<State>(State.Closed)
    val state: StateFlow<State> = _state.asStateFlow()

    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("PotatoCamera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    // --- camera-thread-only state ---
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var surfaceTexture: SurfaceTexture? = null
    private var previewSurface: Surface? = null
    private var config: CaptureConfig? = null
    private var deviceGeneration = 0
    private var sessionGeneration = 0
    private var jpegRBroken = false
    private var wantOpen = false
    private var pending: CompletableDeferred<CapturedImage>? = null
    private var pendingToken: Long = 0L
    private var nextCaptureToken: Long = 1L
    private var pendingImageBytes: ByteArray? = null
    private var pendingResult: TotalCaptureResult? = null
    private var pendingCaptureFlashMode: FlashMode = FlashMode.OFF
    private var precaptureTimeoutRunnable: Runnable? = null
    private var resultWaitTimeoutRunnable: Runnable? = null

    // --- values written from UI thread ---
    @Volatile private var quality = Quality.MAX
    @Volatile private var flashMode = FlashMode.OFF
    @Volatile private var ev = 0f
    @Volatile private var zoom = 1f
    @Volatile var deviceOrientation = 0
    private var focusRegion: MeteringRectangle? = null
    private var manualFocusLocked = false

    private val reconfigureCheck = Runnable { maybeReconfigure() }
    private val clearFocusRunnable = Runnable {
        focusRegion = null
        manualFocusLocked = false
        updatePreview(resetAfTrigger = true)
    }

    fun start(st: SurfaceTexture) {
        handler.post {
            wantOpen = true
            if (surfaceTexture !== st) {
                closeSessionInternal()
                previewSurface?.release()
                previewSurface = null
                surfaceTexture = st
            }
            when {
                device == null -> openInternal()
                session == null -> createSessionInternal()
            }
        }
    }

    fun stop() {
        handler.post {
            wantOpen = false
            closeInternal()
        }
    }

    fun release() {
        handler.post {
            wantOpen = false
            closeInternal()
            previewSurface?.release()
            previewSurface = null
            thread.quitSafely()
        }
    }

    fun setEv(value: Float) {
        ev = value
        handler.post { updatePreview() }
    }

    fun setZoom(value: Float) {
        zoom = value.coerceIn(profile.zoomMin, profile.zoomMax)
        handler.post { updatePreview() }
        // Full-sensor mode only works at 1x; switch stream once the wheel settles.
        handler.removeCallbacks(reconfigureCheck)
        handler.postDelayed(reconfigureCheck, 450)
    }

    fun setQuality(value: Quality) {
        quality = value
        handler.post { maybeReconfigure() }
    }

    fun setFlashMode(value: FlashMode) {
        flashMode = if (profile.flashAvailable) value else FlashMode.OFF
        handler.post { updatePreview() }
    }

    /**
     * Switches the active Camera2 device to [newProfile] on the camera thread while preserving
     * the existing preview [SurfaceTexture] and [Surface] for a glitch-free handoff.
     */
    fun switchProfile(
        newProfile: CameraProfile,
        initialZoom: Float,
        initialEv: Float,
        initialFlashMode: FlashMode,
    ) {
        handler.post {
            val targetZoom = initialZoom.coerceIn(newProfile.zoomMin, newProfile.zoomMax)
            val targetEv = initialEv.coerceIn(newProfile.evMin, newProfile.evMax)
            val targetFlash = if (newProfile.flashAvailable) initialFlashMode else FlashMode.OFF

            if (profile.cameraId == newProfile.cameraId) {
                profile = newProfile
                zoom = targetZoom
                ev = targetEv
                flashMode = targetFlash
                updatePreview()
                return@post
            }

            val shouldReopen = wantOpen && surfaceTexture != null
            closeInternal(nextState = if (shouldReopen) State.Opening else State.Closed)
            profile = newProfile
            jpegRBroken = false
            zoom = targetZoom
            ev = targetEv
            flashMode = targetFlash
            if (shouldReopen) {
                openInternal()
            }
        }
    }

    /**
     * Triggers tap-to-focus & spot/region AE metering at normalized portrait viewfinder coordinates `[0..1]`.
     */
    fun focusAndMeterAt(normX: Float, normY: Float) {
        val nx = normX.coerceIn(0.05f, 0.95f)
        val ny = normY.coerceIn(0.05f, 0.95f)
        handler.post {
            val s = session ?: return@post
            val dev = device ?: return@post
            val ps = previewSurface ?: return@post
            if (profile.maxAfRegions <= 0 && profile.maxAeRegions <= 0) return@post

            val region = buildMeteringRect(nx, ny)
            focusRegion = region
            manualFocusLocked = profile.autoAf && profile.maxAfRegions > 0

            try {
                // 1. Cancel any active AF sweep first
                if (manualFocusLocked) {
                    val cancel = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(ps)
                        applyCommon(this, applyZoom = true)
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                    }
                    s.capture(cancel.build(), null, handler)
                }

                // 2. Update repeating preview with new AF/AE regions
                updatePreview()

                // 3. Fire AF start trigger
                if (manualFocusLocked) {
                    val trigger = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(ps)
                        applyCommon(this, applyZoom = true)
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                    }
                    s.capture(trigger.build(), null, handler)
                }

                handler.removeCallbacks(clearFocusRunnable)
                handler.postDelayed(clearFocusRunnable, 4500L)
            } catch (e: Exception) {
                Log.w(TAG, "focusAndMeterAt failed", e)
            }
        }
    }

    /**
     * Takes a still photo with the current settings. Suspends until the bytes are available.
     * [onShutterFiring] is invoked right when the main still capture request is submitted
     * (after AE pre-flash metering completes when flash is enabled).
     */
    suspend fun capture(onShutterFiring: (() -> Unit)? = null): CapturedImage = withTimeout(20_000) {
        val deferred = CompletableDeferred<CapturedImage>()
        deferred.invokeOnCompletion { cause ->
            if (cause != null) {
                handler.post { clearPendingIfSame(deferred) }
            }
        }
        handler.post { captureInternal(deferred, onShutterFiring) }
        deferred.await()
    }

    private fun clearPendingIfSame(deferred: CompletableDeferred<CapturedImage>) {
        if (pending === deferred) {
            cancelPrecaptureTimeout()
            cancelResultWaitTimeout()
            pending = null
            pendingImageBytes = null
            pendingResult = null
        }
    }

    // ------------------------------------------------------------------ internals

    @SuppressLint("MissingPermission") // permission is checked by MainActivity before the camera screen shows
    private fun openInternal() {
        val openGen = ++deviceGeneration
        val activeProfile = profile
        _state.value = State.Opening
        try {
            manager.openCamera(activeProfile.cameraId, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (openGen != deviceGeneration || !wantOpen) {
                        camera.close()
                        return
                    }
                    device = camera
                    createSessionInternal()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (openGen != deviceGeneration) return
                    if (device === camera) device = null
                    closeSessionInternal()
                    _state.value = State.Error("Camera is being used by another app")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (openGen != deviceGeneration) return
                    if (device === camera) device = null
                    closeSessionInternal()
                    _state.value = State.Error("Camera error ($error)")
                }
            })
        } catch (e: CameraAccessException) {
            if (openGen == deviceGeneration) {
                _state.value = State.Error("Cannot open camera: ${e.message}")
            }
        } catch (e: SecurityException) {
            if (openGen == deviceGeneration) {
                _state.value = State.Error("Camera permission missing")
            }
        }
    }

    private fun createSessionInternal() {
        val dev = device ?: return
        val st = surfaceTexture ?: return
        val cfg = CaptureSelector.choose(profile, quality, zoom, jpegRBroken)
        val previewSize = CaptureSelector.previewSize(profile, cfg.size)
        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        val ps = previewSurface ?: Surface(st).also { previewSurface = it }

        reader?.close()
        val r = ImageReader.newInstance(cfg.size.width, cfg.size.height, cfg.format, 2)
        r.setOnImageAvailableListener({ onImageAvailable(it) }, handler)
        reader = r

        val previewOut = OutputConfiguration(ps)
        val stillOut = OutputConfiguration(r.surface)
        if (cfg.maxResMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            previewOut.addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_DEFAULT)
            stillOut.addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
        }

        val generation = ++sessionGeneration
        val sessionProfile = profile
        val sessionConfig = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(previewOut, stillOut),
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (generation != sessionGeneration || device !== dev) {
                        s.close(); return
                    }
                    session = s
                    config = cfg
                    _state.value = State.Ready(
                        config = cfg,
                        previewSize = previewSize,
                        cameraId = sessionProfile.cameraId,
                        isFrontFacing = sessionProfile.isFrontFacing,
                    )
                    updatePreview()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (generation != sessionGeneration) return
                    Log.w(TAG, "Session configure failed for ${cfg.description}")
                    if (cfg.isUltraHdr && !jpegRBroken) {
                        jpegRBroken = true // fall back to plain JPEG and retry
                        createSessionInternal()
                    } else {
                        _state.value = State.Error("Could not configure camera (${cfg.description})")
                    }
                }
            },
        )
        try {
            dev.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            _state.value = State.Error("Camera session failed: ${e.message}")
        }
    }

    private fun updatePreview(resetAfTrigger: Boolean = false) {
        val s = session ?: return
        val dev = device ?: return
        val ps = previewSurface ?: return
        try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(ps)
            applyCommon(b, applyZoom = true)
            if (resetAfTrigger && profile.autoAf) {
                val cancel = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(ps)
                    applyCommon(this, applyZoom = true)
                    set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                }
                s.capture(cancel.build(), null, handler)
            }
            s.setRepeatingRequest(b.build(), null, handler)
        } catch (e: Exception) {
            Log.w(TAG, "updatePreview failed", e)
        }
    }

    private fun applyCommon(b: CaptureRequest.Builder, applyZoom: Boolean) {
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        val aeMode = if (!profile.flashAvailable) {
            CameraMetadata.CONTROL_AE_MODE_ON
        } else {
            when (flashMode) {
                FlashMode.OFF -> CameraMetadata.CONTROL_AE_MODE_ON
                FlashMode.AUTO -> CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
                FlashMode.ON -> CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH
            }
        }
        b.set(CaptureRequest.CONTROL_AE_MODE, aeMode)
        b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
        when {
            manualFocusLocked && profile.autoAf ->
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            profile.continuousAf ->
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
        val region = focusRegion
        if (region != null) {
            if (profile.maxAfRegions > 0) {
                b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
            }
            if (profile.maxAeRegions > 0) {
                b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
            }
        }
        b.set(
            CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
            uniffi.potato_core.evToAeIndex(
                ev, profile.aeCompensationStep, profile.aeCompensationMin, profile.aeCompensationMax
            ),
        )
        if (applyZoom) {
            if (profile.usesZoomRatio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
            } else {
                b.set(CaptureRequest.SCALER_CROP_REGION, cropRegion(zoom))
            }
        }
    }

    private fun buildMeteringRect(viewX: Float, viewY: Float): MeteringRectangle {
        val (su, sv) = mapViewToSensorCoords(
            viewX = viewX,
            viewY = viewY,
            sensorOrientation = profile.sensorOrientation,
            isFrontFacing = profile.isFrontFacing,
        )
        val visible = cropRegion(zoom)
        val cx = (visible.left + su * visible.width()).toInt()
        val cy = (visible.top + sv * visible.height()).toInt()
        val half = (minOf(visible.width(), visible.height()) * 0.07f).toInt().coerceAtLeast(32)
        val a = profile.activeArray
        val left = (cx - half).coerceIn(a.left, (a.right - 16).coerceAtLeast(a.left))
        val top = (cy - half).coerceIn(a.top, (a.bottom - 16).coerceAtLeast(a.top))
        val right = (cx + half).coerceIn(left + 8, a.right)
        val bottom = (cy + half).coerceIn(top + 8, a.bottom)
        return MeteringRectangle(Rect(left, top, right, bottom), MeteringRectangle.METERING_WEIGHT_MAX - 1)
    }

    private fun cropRegion(z: Float): Rect {
        val a = profile.activeArray
        val factor = z.coerceAtLeast(1f)
        val w = (a.width() / factor).toInt()
        val h = (a.height() / factor).toInt()
        return Rect(a.centerX() - w / 2, a.centerY() - h / 2, a.centerX() + w / 2, a.centerY() + h / 2)
    }

    private fun captureInternal(
        deferred: CompletableDeferred<CapturedImage>,
        onShutterFiring: (() -> Unit)?,
    ) {
        val s = session
        val dev = device
        val r = reader
        val cfg = config
        val ps = previewSurface
        if (s == null || dev == null || r == null || cfg == null) {
            deferred.completeExceptionally(IllegalStateException("Camera not ready"))
            return
        }
        cancelPrecaptureTimeout()
        cancelResultWaitTimeout()
        pending?.completeExceptionally(IllegalStateException("Superseded"))
        val token = nextCaptureToken++
        pending = deferred
        pendingToken = token
        pendingImageBytes = null
        pendingResult = null
        pendingCaptureFlashMode = if (profile.flashAvailable) flashMode else FlashMode.OFF

        val useFlashPrecapture = profile.flashAvailable && flashMode != FlashMode.OFF && ps != null
        if (!useFlashPrecapture) {
            submitStillCapture(s, dev, r, cfg, token, onShutterFiring)
            return
        }

        // Run Camera2 AE precapture metering sequence so the HAL fires a pre-flash to lock exposure & WB
        try {
            var fired = false
            fun fireOnce() {
                if (fired || pending !== deferred) return
                fired = true
                cancelPrecaptureTimeout()
                // Restore clean repeating preview callback before firing the still capture
                updatePreview()
                val curSession = session
                val curDev = device
                val curReader = reader
                val curCfg = config
                if (curSession != null && curDev != null && curReader != null && curCfg != null) {
                    submitStillCapture(curSession, curDev, curReader, curCfg, token, onShutterFiring)
                } else {
                    pending = null
                    deferred.completeExceptionally(IllegalStateException("Camera closed during flash metering"))
                }
            }

            var sawPrecapture = false
            var triggerFrameNumber = Long.MAX_VALUE
            val triggerTag = Any()
            val precaptureListener = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    timestamp: Long,
                    frameNumber: Long,
                ) {
                    if (request.tag === triggerTag && frameNumber < triggerFrameNumber) {
                        triggerFrameNumber = frameNumber
                    }
                }

                private fun checkAe(result: CaptureResult) {
                    // Ignore stale pre-trigger repeating frames so pre-flash metering actually runs.
                    if (result.frameNumber < triggerFrameNumber && !sawPrecapture) {
                        return
                    }
                    val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
                    if (aeState == null) {
                        fireOnce()
                        return
                    }
                    if (aeState == CaptureResult.CONTROL_AE_STATE_PRECAPTURE ||
                        aeState == CaptureResult.CONTROL_AE_STATE_SEARCHING
                    ) {
                        sawPrecapture = true
                    } else if (sawPrecapture ||
                        aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                        aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                        aeState == CaptureResult.CONTROL_AE_STATE_LOCKED
                    ) {
                        fireOnce()
                    }
                }

                override fun onCaptureProgressed(
                    session: CameraCaptureSession, request: CaptureRequest, partialResult: CaptureResult,
                ) = checkAe(partialResult)

                override fun onCaptureCompleted(
                    session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult,
                ) = checkAe(result)
            }

            // Observe AE state transitions on repeating preview while triggering AE precapture
            val repeatReq = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(ps!!)
                applyCommon(this, applyZoom = true)
            }
            s.setRepeatingRequest(repeatReq.build(), precaptureListener, handler)

            val triggerReq = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(ps)
                applyCommon(this, applyZoom = true)
                setTag(triggerTag)
                set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            }
            s.capture(triggerReq.build(), precaptureListener, handler)

            // Safety timeout (1.2 s) in case an OEM HAL skips emitting AE convergence states
            val timeout = Runnable { fireOnce() }
            precaptureTimeoutRunnable = timeout
            handler.postDelayed(timeout, 1200L)
        } catch (e: Exception) {
            Log.w(TAG, "AE precapture trigger failed, falling back to direct still capture", e)
            cancelPrecaptureTimeout()
            submitStillCapture(s, dev, r, cfg, token, onShutterFiring)
        }
    }

    private fun submitStillCapture(
        s: CameraCaptureSession,
        dev: CameraDevice,
        r: ImageReader,
        cfg: CaptureConfig,
        token: Long,
        onShutterFiring: (() -> Unit)?,
    ) {
        val deferred = pending ?: return
        var shutterNotified = false
        fun notifyShutterOnce() {
            if (!shutterNotified) {
                shutterNotified = true
                onShutterFiring?.invoke()
            }
        }
        try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(r.surface)
            b.setTag(token)
            // In full-sensor mode zoom must stay at 1x (HAL requirement).
            applyCommon(b, applyZoom = !cfg.maxResMode)
            if (cfg.maxResMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                b.set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
            }
            b.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
            b.set(
                CaptureRequest.JPEG_ORIENTATION,
                jpegOrientation(profile.sensorOrientation, deviceOrientation, profile.isFrontFacing),
            )
            b.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(
                    session: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long,
                ) {
                    if (pending === deferred && request.tag == token) {
                        notifyShutterOnce()
                    }
                }

                override fun onCaptureCompleted(
                    session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult,
                ) {
                    if (pending !== deferred || request.tag != token) return
                    notifyShutterOnce()
                    pendingResult = result
                    tryCompleteCapture(forceWithoutResult = false)
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure,
                ) {
                    if (pending !== deferred || request.tag != token) return
                    cancelResultWaitTimeout()
                    pendingImageBytes = null
                    pendingResult = null
                    pending?.completeExceptionally(IllegalStateException("Capture failed (${failure.reason})"))
                    pending = null
                }
            }, handler)
        } catch (e: Exception) {
            cancelResultWaitTimeout()
            pendingImageBytes = null
            pendingResult = null
            pending = null
            deferred.completeExceptionally(e)
        }
    }

    private fun cancelPrecaptureTimeout() {
        precaptureTimeoutRunnable?.let { handler.removeCallbacks(it) }
        precaptureTimeoutRunnable = null
    }

    private fun cancelResultWaitTimeout() {
        resultWaitTimeoutRunnable?.let { handler.removeCallbacks(it) }
        resultWaitTimeoutRunnable = null
    }

    private fun onImageAvailable(r: ImageReader) {
        val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return
        val bytes = try {
            val buf = image.planes[0].buffer
            ByteArray(buf.remaining()).also { buf.get(it) }
        } finally {
            image.close()
        }
        val active = pending ?: return
        if (pendingToken == 0L) return
        pendingImageBytes = bytes
        if (pendingResult != null) {
            tryCompleteCapture(forceWithoutResult = false)
        } else {
            // Wait briefly for TotalCaptureResult so FLASH_STATE_FIRED is accurate even if
            // ImageReader delivers bytes slightly before onCaptureCompleted fires.
            cancelResultWaitTimeout()
            val expectedToken = pendingToken
            val timeout = Runnable {
                if (pending === active && pendingToken == expectedToken) {
                    tryCompleteCapture(forceWithoutResult = true)
                }
            }
            resultWaitTimeoutRunnable = timeout
            handler.postDelayed(timeout, 600L)
        }
    }

    private fun tryCompleteCapture(forceWithoutResult: Boolean) {
        val d = pending ?: return
        val bytes = pendingImageBytes ?: return
        val cfg = config ?: return
        val res = pendingResult
        if (res == null && !forceWithoutResult) return

        cancelResultWaitTimeout()
        pending = null
        pendingImageBytes = null
        pendingResult = null

        val flashState = res?.get(CaptureResult.FLASH_STATE)
        val flashFired = when (flashState) {
            CaptureResult.FLASH_STATE_FIRED -> true
            CaptureResult.FLASH_STATE_READY,
            CaptureResult.FLASH_STATE_CHARGING,
            CaptureResult.FLASH_STATE_UNAVAILABLE,
            CaptureResult.FLASH_STATE_PARTIAL -> false
            else -> profile.flashAvailable && pendingCaptureFlashMode == FlashMode.ON
        }

        d.complete(
            CapturedImage(
                bytes = bytes,
                config = cfg,
                iso = res?.get(CaptureResult.SENSOR_SENSITIVITY),
                exposureTimeNs = res?.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                flashFired = flashFired,
            )
        )
    }

    private fun maybeReconfigure() {
        if (session == null) return
        val want = CaptureSelector.choose(profile, quality, zoom, jpegRBroken)
        if (want != config) {
            Log.i(TAG, "Reconfiguring: ${config?.description} -> ${want.description}")
            closeSessionInternal()
            createSessionInternal()
        }
    }

    private fun closeSessionInternal() {
        cancelPrecaptureTimeout()
        cancelResultWaitTimeout()
        handler.removeCallbacks(reconfigureCheck)
        handler.removeCallbacks(clearFocusRunnable)
        focusRegion = null
        manualFocusLocked = false
        sessionGeneration++
        pendingImageBytes = null
        pendingResult = null
        pending?.completeExceptionally(IllegalStateException("Camera closed"))
        pending = null
        try { session?.close() } catch (_: Exception) {}
        session = null
        reader?.close()
        reader = null
        config = null
    }

    private fun closeInternal(nextState: State = State.Closed) {
        deviceGeneration++
        closeSessionInternal()
        device?.close()
        device = null
        if (_state.value !is State.Error || nextState is State.Opening) {
            _state.value = nextState
        }
    }

    companion object {
        private const val TAG = "PotatoCamera"

        /**
         * Computes Android Camera2 `JPEG_ORIENTATION` for both back and front cameras.
         * - Back camera: `(sensorOrientation + deviceOrientation) % 360`
         * - Front camera: `(sensorOrientation - deviceOrientation + 360) % 360`
         */
        fun jpegOrientation(
            sensorOrientation: Int,
            deviceOrientation: Int,
            isFrontFacing: Boolean,
        ): Int {
            val dev = ((deviceOrientation % 360) + 360) % 360
            val sensor = ((sensorOrientation % 360) + 360) % 360
            return if (isFrontFacing) {
                (sensor - dev + 360) % 360
            } else {
                (sensor + dev) % 360
            }
        }

        /**
         * Maps normalized portrait viewfinder coordinates `[0..1]` to sensor active-array
         * coordinates `[0..1]`, accounting for horizontal mirroring of front-facing previews.
         */
        fun mapViewToSensorCoords(
            viewX: Float,
            viewY: Float,
            sensorOrientation: Int,
            isFrontFacing: Boolean,
        ): Pair<Float, Float> {
            val effectiveX = if (isFrontFacing) 1f - viewX else viewX
            return when (((sensorOrientation % 360) + 360) % 360) {
                90 -> viewY to (1f - effectiveX)
                270 -> (1f - viewY) to effectiveX
                180 -> (1f - effectiveX) to (1f - viewY)
                else -> effectiveX to viewY
            }
        }
    }
}
