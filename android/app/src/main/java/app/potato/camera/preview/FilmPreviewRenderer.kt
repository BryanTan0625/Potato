package app.potato.camera.preview

import android.graphics.Color
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import app.potato.camera.camera.PhotoRatio
import app.potato.camera.camera.computeCenterCropScale
import app.potato.camera.camera.fitAspectRect
import uniffi.potato_core.PreviewLut
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * OpenGL ES 3.0 live film viewfinder renderer.
 *
 * Matches the Rust `potato-core` physical pipeline 1:1:
 * Phone sRGB -> de-process to scene light -> exposure vignette & halation ->
 * log2 encode -> Stage-1 RGBA16F 3D LUT (negative/slide dye densities) ->
 * per-layer density-dependent grain -> Stage-2 RGBA16F 3D LUT (dyes -> scan/print -> sRGB).
 *
 * Also drives a GPU-native 3D vertical flip + frosted blur transition when switching
 * between back and front cameras, avoiding SurfaceView composition artifacts.
 */
class FilmPreviewRenderer(
    private val onSurfaceTexture: (SurfaceTexture) -> Unit,
    private val requestRender: () -> Unit,
    private val onCameraSwitchFinished: ((Int) -> Unit)? = null,
) : GLSurfaceView.Renderer {

    private enum class SwitchPhase {
        IDLE,
        PENDING_CAPTURE,
        FLIP_OUT,
        HOLDING,
        FLIP_IN,
    }

    private val main = Handler(Looper.getMainLooper())
    private var program = 0
    private var snapshotProgram = 0
    private var optExtractProgram = 0
    private var optBlurProgram = 0
    private var oesTex = 0
    private var lut1Tex = 0
    private var lut2Tex = 0
    private var dummyOpticalTex = 0
    private var snapshotFbo = 0
    private var snapshotTex = 0
    private var snapshotW = 0
    private var snapshotH = 0
    private var optFboA = 0
    private var optTexA = 0
    private var optFboB = 0
    private var optTexB = 0
    private var optW = 0
    private var optH = 0
    private var hasValidOpticalTex = false
    private var hasValidSnapshot = false
    private var hasDrawnInitialCameraFrame = false
    private var surfaceTexture: SurfaceTexture? = null
    private val texMatrix = FloatArray(16)

    private var surfaceW = 1080
    private var surfaceH = 1440

    @Volatile private var targetAspect = PhotoRatio.DEFAULT.portraitAspect
    @Volatile private var sourceAspect = 0.75f
    @Volatile private var bgR = 0.055f
    @Volatile private var bgG = 0.051f
    @Volatile private var bgB = 0.047f
    @Volatile private var cornerRadiusPx = 0f
    @Volatile private var opticalFilterType = 0
    @Volatile private var opticalFilterGrade = 0
    @Volatile private var opticalLandscapeStreak = false

    // Camera switch transition state (guarded by switchLock)
    private val switchLock = Any()
    private var switchPhase = SwitchPhase.IDLE
    private var activeSwitchToken = 0
    private var switchFlipDirection = 1f
    private var sessionReadyToken = -1
    private var newCameraFramesSinceReady = 0
    private var phaseStartMs = 0L
    private var holdStartMs = 0L
    private var hasPendingSurfaceFrame = false

    // Main film program uniform locations
    private var aPos = 0
    private var uTexMatrix = 0
    private var uCropScale = 0
    private var uFlipAngle = 0
    private var uFlipScale = 0
    private var uTransitionBlur = 0
    private var uCamera = 0
    private var uLut1 = 0
    private var uLut2 = 0
    private var uHasLut = 0
    private var uLutSize = 0
    private var uLogMin = 0
    private var uLogMax = 0
    private var uMonochrome = 0
    private var uHalationAmount = 0
    private var uHalationThreshold = 0
    private var uHalationRadius = 0
    private var uHalationTint = 0
    private var uVignette = 0
    private var uGrainSize = 0
    private var uGrainLayer = 0
    private var uGrainAmp = 0
    private var uGrainShared = 0
    private var uResolution = 0
    private var uTime = 0
    private var uCornerRadius = 0
    private var uBgColor = 0
    private var uOpticalTex = 0
    private var uOpticalType = 0
    private var uOpticalStrength = 0

    // Optical filter extract program uniform locations
    private var optExtAPos = 0
    private var optExtUTexMatrix = 0
    private var optExtUCropScale = 0
    private var optExtUCamera = 0
    private var optExtUResolution = 0
    private var optExtUVignette = 0
    private var optExtUType = 0

    // Optical filter separable blur program uniform locations
    private var optBlurAPos = 0
    private var optBlurUSrc = 0
    private var optBlurUStep = 0
    private var optBlurUAnamorphic = 0

    // Snapshot present program uniform locations
    private var snapAPos = 0
    private var snapUFlipAngle = 0
    private var snapUFlipScale = 0
    private var snapUBlur = 0
    private var snapUSnapshot = 0
    private var snapUResolution = 0
    private var snapUCornerRadius = 0
    private var snapUBgColor = 0

    // Pending / active film LUT state
    @Volatile private var pendingLut: PreviewLut? = null
    private var activeLut: PreviewLut? = null
    private var hasUploadedLut = false
    private var lutUploadBuffer: ByteBuffer? = null

    // Active Live Photo GPU dual-surface rolling recorder (non-null while in Live Photo mode on Camera screen)
    private val recorderLock = Any()
    private var liveRecorder: LivePhotoRecorder? = null
    private val pendingReleaseRecorders = ArrayList<LivePhotoRecorder>()

    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }

    fun setFilmLut(lut: PreviewLut) {
        pendingLut = lut
        if (surfaceTexture != null) {
            requestRender()
        }
    }

    /**
     * Configures the real-time optical screw-on lens filter (`"none"`, `"black_mist"`, `"white_mist"`,
     * `"glare"`, `"atmos"`) and discrete grade (`0` = Off, `1..3` = Light / Medium / Strong).
     */
    fun setLensFilter(typeId: String, grade: Int, isLandscapeDevice: Boolean = false) {
        val code = when (typeId) {
            "black_mist" -> 1
            "white_mist" -> 2
            "glare" -> 3
            "atmos" -> 4
            else -> 0
        }
        val clampedGrade = if (code == 0) 0 else grade.coerceIn(0, 3)
        val changed = code != opticalFilterType ||
            clampedGrade != opticalFilterGrade ||
            isLandscapeDevice != opticalLandscapeStreak
        opticalFilterType = code
        opticalFilterGrade = clampedGrade
        opticalLandscapeStreak = isLandscapeDevice
        if (changed && surfaceTexture != null) {
            requestRender()
        }
    }

    /**
     * Attaches (or detaches when `null`) a [LivePhotoRecorder] to receive every film-graded
     * preview frame directly on the OpenGL render thread.
     */
    fun attachLiveRecorder(recorder: LivePhotoRecorder?) {
        synchronized(recorderLock) {
            val prev = liveRecorder
            if (prev != null && prev !== recorder) {
                pendingReleaseRecorders.add(prev)
            }
            liveRecorder = recorder
        }
        if (surfaceTexture != null) {
            requestRender()
        }
    }

    fun setTargetAspect(aspect: Float) {
        val clamped = aspect.coerceIn(0.4f, 1.5f)
        if (abs(clamped - targetAspect) > 1e-4f) {
            targetAspect = clamped
            if (surfaceTexture != null) requestRender()
        }
    }

    fun setSourceAspect(aspect: Float) {
        val clamped = aspect.coerceIn(0.4f, 1.5f)
        if (abs(clamped - sourceAspect) > 1e-4f) {
            sourceAspect = clamped
            if (surfaceTexture != null) requestRender()
        }
    }

    fun setBackdropStyle(backgroundColorArgb: Int, cornerRadiusPx: Float) {
        val r = Color.red(backgroundColorArgb) / 255f
        val g = Color.green(backgroundColorArgb) / 255f
        val b = Color.blue(backgroundColorArgb) / 255f
        val radius = cornerRadiusPx.coerceAtLeast(0f)
        val changed = abs(r - bgR) > 1e-3f ||
            abs(g - bgG) > 1e-3f ||
            abs(b - bgB) > 1e-3f ||
            abs(radius - this.cornerRadiusPx) > 0.25f
        bgR = r
        bgG = g
        bgB = b
        this.cornerRadiusPx = radius
        if (changed && surfaceTexture != null) {
            requestRender()
        }
    }

    /**
     * Begins a GPU-native vertical flip + frosted blur transition for camera switching.
     * Captures the currently latched film-graded frame into an offscreen FBO and flips it
     * in [flipDirection] (`+1f` for swipe-up, `-1f` for swipe-down) while Camera2 switches
     * sensors, then flips in the live new camera once ready.
     */
    fun beginCameraSwitch(token: Int, flipDirection: Float = 1f) {
        synchronized(switchLock) {
            activeSwitchToken = token
            switchFlipDirection = if (flipDirection < 0f) -1f else 1f
            sessionReadyToken = -1
            newCameraFramesSinceReady = 0
            switchPhase = SwitchPhase.PENDING_CAPTURE
        }
        if (surfaceTexture != null) {
            requestRender()
        } else {
            notifySwitchFinished(token)
        }
    }

    /** Called once Camera2 reports `State.Ready` for the newly opened camera matching [token]. */
    fun onNewCameraSessionReady(token: Int) {
        var shouldRender = false
        synchronized(switchLock) {
            if (activeSwitchToken == token && switchPhase != SwitchPhase.IDLE) {
                sessionReadyToken = token
                newCameraFramesSinceReady = 0
                shouldRender = true
            }
        }
        if (shouldRender && surfaceTexture != null) {
            requestRender()
        }
    }

    /** Cancels an active transition (e.g., on camera error or lifecycle pause). */
    fun cancelCameraSwitch(token: Int) {
        var notify = false
        synchronized(switchLock) {
            if (activeSwitchToken == token && switchPhase != SwitchPhase.IDLE) {
                switchPhase = SwitchPhase.IDLE
                notify = true
            }
        }
        if (notify) {
            notifySwitchFinished(token)
            if (surfaceTexture != null) requestRender()
        }
    }

    private fun notifySwitchFinished(token: Int) {
        onCameraSwitchFinished?.let { cb ->
            main.post { cb(token) }
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        deleteGlResources()
        synchronized(recorderLock) {
            liveRecorder?.releaseGlSurfaceOnGlThread()
            pendingReleaseRecorders.forEach { it.releaseGlSurfaceOnGlThread() }
            pendingReleaseRecorders.clear()
        }
        synchronized(switchLock) {
            switchPhase = SwitchPhase.IDLE
            hasPendingSurfaceFrame = false
        }
        hasDrawnInitialCameraFrame = false

        program = runCatching { buildProgram(VERTEX, FRAGMENT) }
            .onFailure { Log.e("PotatoGL", "Film shader build failed; falling back to passthrough", it) }
            .getOrElse {
                runCatching { buildProgram(VERTEX, FRAGMENT_PASSTHROUGH) }
                    .onFailure { Log.e("PotatoGL", "Passthrough shader build failed", it) }
                    .getOrDefault(0)
            }
        snapshotProgram = runCatching { buildProgram(SNAPSHOT_VERTEX, SNAPSHOT_FRAGMENT) }
            .onFailure { Log.w("PotatoGL", "Snapshot transition shader build failed", it) }
            .getOrDefault(0)
        optExtractProgram = runCatching { buildProgram(OPT_EXTRACT_VERTEX, OPT_EXTRACT_FRAGMENT) }
            .onFailure { Log.w("PotatoGL", "Optical extract shader build failed", it) }
            .getOrDefault(0)
        optBlurProgram = runCatching { buildProgram(OPT_BLUR_VERTEX, OPT_BLUR_FRAGMENT) }
            .onFailure { Log.w("PotatoGL", "Optical blur shader build failed", it) }
            .getOrDefault(0)

        aPos = if (program != 0) GLES30.glGetAttribLocation(program, "aPos") else -1
        uTexMatrix = if (program != 0) GLES30.glGetUniformLocation(program, "uTexMatrix") else -1
        uCropScale = if (program != 0) GLES30.glGetUniformLocation(program, "uCropScale") else -1
        uFlipAngle = if (program != 0) GLES30.glGetUniformLocation(program, "uFlipAngle") else -1
        uFlipScale = if (program != 0) GLES30.glGetUniformLocation(program, "uFlipScale") else -1
        uTransitionBlur = if (program != 0) GLES30.glGetUniformLocation(program, "uTransitionBlur") else -1
        uCamera = if (program != 0) GLES30.glGetUniformLocation(program, "uCamera") else -1
        uLut1 = if (program != 0) GLES30.glGetUniformLocation(program, "uLut1") else -1
        uLut2 = if (program != 0) GLES30.glGetUniformLocation(program, "uLut2") else -1
        uHasLut = if (program != 0) GLES30.glGetUniformLocation(program, "uHasLut") else -1
        uLutSize = if (program != 0) GLES30.glGetUniformLocation(program, "uLutSize") else -1
        uLogMin = if (program != 0) GLES30.glGetUniformLocation(program, "uLogMin") else -1
        uLogMax = if (program != 0) GLES30.glGetUniformLocation(program, "uLogMax") else -1
        uMonochrome = if (program != 0) GLES30.glGetUniformLocation(program, "uMonochrome") else -1
        uHalationAmount = if (program != 0) GLES30.glGetUniformLocation(program, "uHalationAmount") else -1
        uHalationThreshold = if (program != 0) GLES30.glGetUniformLocation(program, "uHalationThreshold") else -1
        uHalationRadius = if (program != 0) GLES30.glGetUniformLocation(program, "uHalationRadius") else -1
        uHalationTint = if (program != 0) GLES30.glGetUniformLocation(program, "uHalationTint") else -1
        uVignette = if (program != 0) GLES30.glGetUniformLocation(program, "uVignette") else -1
        uGrainSize = if (program != 0) GLES30.glGetUniformLocation(program, "uGrainSize") else -1
        uGrainLayer = if (program != 0) GLES30.glGetUniformLocation(program, "uGrainLayer") else -1
        uGrainAmp = if (program != 0) GLES30.glGetUniformLocation(program, "uGrainAmp") else -1
        uGrainShared = if (program != 0) GLES30.glGetUniformLocation(program, "uGrainShared") else -1
        uResolution = if (program != 0) GLES30.glGetUniformLocation(program, "uResolution") else -1
        uTime = if (program != 0) GLES30.glGetUniformLocation(program, "uTime") else -1
        uCornerRadius = if (program != 0) GLES30.glGetUniformLocation(program, "uCornerRadius") else -1
        uBgColor = if (program != 0) GLES30.glGetUniformLocation(program, "uBgColor") else -1
        uOpticalTex = if (program != 0) GLES30.glGetUniformLocation(program, "uOpticalTex") else -1
        uOpticalType = if (program != 0) GLES30.glGetUniformLocation(program, "uOpticalType") else -1
        uOpticalStrength = if (program != 0) GLES30.glGetUniformLocation(program, "uOpticalStrength") else -1

        optExtAPos = if (optExtractProgram != 0) GLES30.glGetAttribLocation(optExtractProgram, "aPos") else -1
        optExtUTexMatrix = if (optExtractProgram != 0) GLES30.glGetUniformLocation(optExtractProgram, "uTexMatrix") else -1
        optExtUCropScale = if (optExtractProgram != 0) GLES30.glGetUniformLocation(optExtractProgram, "uCropScale") else -1
        optExtUCamera = if (optExtractProgram != 0) GLES30.glGetUniformLocation(optExtractProgram, "uCamera") else -1
        optExtUResolution = if (optExtractProgram != 0) GLES30.glGetUniformLocation(optExtractProgram, "uResolution") else -1
        optExtUVignette = if (optExtractProgram != 0) GLES30.glGetUniformLocation(optExtractProgram, "uVignette") else -1
        optExtUType = if (optExtractProgram != 0) GLES30.glGetUniformLocation(optExtractProgram, "uOpticalType") else -1

        optBlurAPos = if (optBlurProgram != 0) GLES30.glGetAttribLocation(optBlurProgram, "aPos") else -1
        optBlurUSrc = if (optBlurProgram != 0) GLES30.glGetUniformLocation(optBlurProgram, "uSrc") else -1
        optBlurUStep = if (optBlurProgram != 0) GLES30.glGetUniformLocation(optBlurProgram, "uStep") else -1
        optBlurUAnamorphic = if (optBlurProgram != 0) GLES30.glGetUniformLocation(optBlurProgram, "uAnamorphic") else -1

        snapAPos = if (snapshotProgram != 0) GLES30.glGetAttribLocation(snapshotProgram, "aPos") else -1
        snapUFlipAngle = if (snapshotProgram != 0) GLES30.glGetUniformLocation(snapshotProgram, "uFlipAngle") else -1
        snapUFlipScale = if (snapshotProgram != 0) GLES30.glGetUniformLocation(snapshotProgram, "uFlipScale") else -1
        snapUBlur = if (snapshotProgram != 0) GLES30.glGetUniformLocation(snapshotProgram, "uBlur") else -1
        snapUSnapshot = if (snapshotProgram != 0) GLES30.glGetUniformLocation(snapshotProgram, "uSnapshot") else -1
        snapUResolution = if (snapshotProgram != 0) GLES30.glGetUniformLocation(snapshotProgram, "uResolution") else -1
        snapUCornerRadius = if (snapshotProgram != 0) GLES30.glGetUniformLocation(snapshotProgram, "uCornerRadius") else -1
        snapUBgColor = if (snapshotProgram != 0) GLES30.glGetUniformLocation(snapshotProgram, "uBgColor") else -1

        val tex = IntArray(4)
        GLES30.glGenTextures(4, tex, 0)
        oesTex = tex[0]
        lut1Tex = tex[1]
        lut2Tex = tex[2]
        dummyOpticalTex = tex[3]

        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        for (lutId in intArrayOf(lut1Tex, lut2Tex)) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutId)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        }

        // Complete 1x1 black 2D fallback bound on GL_TEXTURE3 when no optical lens filter is active,
        // preventing sampler2D/samplerExternalOES unit-0 collisions (GL_INVALID_OPERATION on ES 3.0).
        val zeroPixel = ByteBuffer.allocateDirect(4).apply {
            put(byteArrayOf(0, 0, 0, 0))
            position(0)
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, dummyOpticalTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            GLES30.GL_RGBA8,
            1,
            1,
            0,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
            zeroPixel,
        )

        // Pin distinct texture units for all sampler types on the main film shader immediately.
        if (program != 0) {
            GLES30.glUseProgram(program)
            if (uCamera >= 0) GLES30.glUniform1i(uCamera, TEX_UNIT_CAMERA)
            if (uLut1 >= 0) GLES30.glUniform1i(uLut1, TEX_UNIT_LUT1)
            if (uLut2 >= 0) GLES30.glUniform1i(uLut2, TEX_UNIT_LUT2)
            if (uOpticalTex >= 0) GLES30.glUniform1i(uOpticalTex, TEX_UNIT_OPTICAL)
            GLES30.glUseProgram(0)
        }

        hasUploadedLut = false
        if (pendingLut == null && activeLut != null) {
            pendingLut = activeLut
        }

        surfaceTexture?.release()
        val st = SurfaceTexture(oesTex)
        st.setOnFrameAvailableListener {
            synchronized(switchLock) {
                hasPendingSurfaceFrame = true
                if (switchPhase != SwitchPhase.IDLE && sessionReadyToken == activeSwitchToken) {
                    newCameraFramesSinceReady++
                }
            }
            requestRender()
        }
        surfaceTexture = st
        main.post { onSurfaceTexture(st) }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        surfaceW = width.coerceAtLeast(1)
        surfaceH = height.coerceAtLeast(1)
        GLES30.glViewport(0, 0, surfaceW, surfaceH)
    }

    override fun onDrawFrame(gl: GL10?) {
        if (program == 0) return
        val st = surfaceTexture ?: return
        val nowMs = SystemClock.uptimeMillis()

        pendingLut?.let { next ->
            pendingLut = null
            val switchedFilm = hasUploadedLut && activeLut != null && activeLut !== next
            uploadLut3D(lut1Tex, next.size.toInt(), next.lut1Rgba16f)
            uploadLut3D(lut2Tex, next.size.toInt(), next.lut2Rgba16f)
            activeLut = next
            hasUploadedLut = true
            if (switchedFilm) {
                synchronized(recorderLock) { liveRecorder }?.clearRingBuffer()
            }
        }

        val (fitW, fitH) = fitAspectRect(surfaceW.toFloat(), surfaceH.toFloat(), targetAspect)
        val vpW = fitW.roundToInt().coerceIn(1, surfaceW)
        val vpH = fitH.roundToInt().coerceIn(1, surfaceH)
        val vpX = (surfaceW - vpW) / 2
        val vpY = (surfaceH - vpH) / 2
        val viewAspect = vpW.toFloat() / vpH.toFloat()
        val (cropX, cropY) = computeCenterCropScale(viewAspect, sourceAspect)

        // Step 1: If a camera switch was just requested, snapshot the currently latched old camera frame
        // BEFORE draining any incoming SurfaceTexture frames.
        var shouldCaptureSnapshot = false
        synchronized(switchLock) {
            if (switchPhase == SwitchPhase.PENDING_CAPTURE) {
                shouldCaptureSnapshot = true
                switchPhase = SwitchPhase.FLIP_OUT
                phaseStartMs = nowMs
            }
        }
        if (shouldCaptureSnapshot) {
            hasValidSnapshot = hasDrawnInitialCameraFrame && captureSnapshotToFbo(vpW, vpH, cropX, cropY)
        }

        // Step 2: Drain any queued SurfaceTexture frame so Camera2's BufferQueue never stalls.
        val drainFrame: Boolean
        synchronized(switchLock) {
            drainFrame = hasPendingSurfaceFrame || !hasDrawnInitialCameraFrame
            hasPendingSurfaceFrame = false
        }
        if (drainFrame) {
            try {
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                st.updateTexImage()
                st.getTransformMatrix(texMatrix)
                hasDrawnInitialCameraFrame = true
            } catch (_: RuntimeException) {
                if (!hasDrawnInitialCameraFrame) return
            }
        }

        // Step 2b: Precompute quarter-resolution optical lens filter scatter FBO when active (0 ms when Off).
        val activeOptType = opticalFilterType
        val activeOptGrade = opticalFilterGrade
        val activeOptStrength = when (activeOptGrade) {
            1 -> 0.38f
            2 -> 0.68f
            3 -> 1.00f
            else -> 0f
        }
        hasValidOpticalTex = if (activeOptType != 0 && activeOptStrength > 0f && hasUploadedLut && hasDrawnInitialCameraFrame) {
            renderOpticalFilterToFbo(
                vpW = vpW,
                vpH = vpH,
                cropX = cropX,
                cropY = cropY,
                filterType = activeOptType,
                strength = activeOptStrength,
                landscapeStreak = opticalLandscapeStreak,
            )
        } else {
            false
        }

        // Step 3: Clear full surface to theme background so aspect-ratio margins & 3D flip edges blend seamlessly.
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, surfaceW, surfaceH)
        GLES30.glClearColor(bgR, bgG, bgB, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        // Step 4: Advance transition state machine and render either snapshot or live camera.
        var finishedToken: Int? = null
        var keepAnimating = false
        val phase: SwitchPhase
        val elapsedPhaseMs: Long
        val holdElapsedMs: Long
        val newFrameReady: Boolean
        val curToken: Int
        val flipDir: Float
        synchronized(switchLock) {
            curToken = activeSwitchToken
            flipDir = switchFlipDirection
            if (switchPhase == SwitchPhase.FLIP_OUT && nowMs - phaseStartMs >= FLIP_OUT_DURATION_MS) {
                switchPhase = SwitchPhase.HOLDING
                holdStartMs = nowMs
            }
            val ready = sessionReadyToken == activeSwitchToken && newCameraFramesSinceReady >= 1
            if (switchPhase == SwitchPhase.HOLDING) {
                if (ready) {
                    switchPhase = SwitchPhase.FLIP_IN
                    phaseStartMs = nowMs
                } else if (nowMs - holdStartMs >= MAX_HOLD_TIMEOUT_MS) {
                    switchPhase = SwitchPhase.IDLE
                    finishedToken = activeSwitchToken
                }
            }
            if (switchPhase == SwitchPhase.FLIP_IN && nowMs - phaseStartMs >= FLIP_IN_DURATION_MS) {
                switchPhase = SwitchPhase.IDLE
                finishedToken = activeSwitchToken
            }
            phase = switchPhase
            elapsedPhaseMs = nowMs - phaseStartMs
            holdElapsedMs = nowMs - holdStartMs
            newFrameReady = ready
        }

        GLES30.glViewport(vpX, vpY, vpW, vpH)

        when (phase) {
            SwitchPhase.IDLE -> {
                drawLiveFilmQuad(
                    vpW = vpW,
                    vpH = vpH,
                    cropX = cropX,
                    cropY = cropY,
                    flipAngleRad = 0f,
                    flipScale = 1f,
                    transitionBlur = 0f,
                    cornerRadius = cornerRadiusPx,
                )
            }
            SwitchPhase.PENDING_CAPTURE, SwitchPhase.FLIP_OUT -> {
                val t = (elapsedPhaseMs.toFloat() / FLIP_OUT_DURATION_MS.toFloat()).coerceIn(0f, 1f)
                // Accelerate smoothly into the 90-degree midpoint while frosting out
                val easedAngle = t * t
                val angleRad = easedAngle * MAX_FLIP_ANGLE_RAD * flipDir
                val scale = 1f - FLIP_SCALE_PULLBACK * sin(abs(angleRad))
                val blur = 1f - (1f - t) * (1f - t)
                if (hasValidSnapshot && snapshotProgram != 0) {
                    drawSnapshotQuad(
                        vpW = vpW,
                        vpH = vpH,
                        flipAngleRad = angleRad,
                        flipScale = scale,
                        blur = blur,
                        cornerRadius = cornerRadiusPx,
                    )
                }
                keepAnimating = true
            }
            SwitchPhase.HOLDING -> {
                // Viewport sits cleanly edge-on in theme background while Camera2 finishes opening the new sensor.
                // Keep requesting frames so the moment newFrameReady flips true we launch FLIP_IN immediately.
                @Suppress("UNUSED_VARIABLE")
                val _unusedHold = holdElapsedMs + (if (newFrameReady) 1 else 0) + curToken
                keepAnimating = true
            }
            SwitchPhase.FLIP_IN -> {
                val t = (elapsedPhaseMs.toFloat() / FLIP_IN_DURATION_MS.toFloat()).coerceIn(0f, 1f)
                // Cubic ease-out so the live new camera glides smoothly from +/-88 deg into crisp focus
                val inv = 1f - t
                val eased = 1f - inv * inv * inv
                val angleRad = -(1f - eased) * MAX_FLIP_ANGLE_RAD * flipDir
                val scale = 1f - FLIP_SCALE_PULLBACK * sin(abs(angleRad))
                val blur = (1f - eased) * (1f - eased)
                drawLiveFilmQuad(
                    vpW = vpW,
                    vpH = vpH,
                    cropX = cropX,
                    cropY = cropY,
                    flipAngleRad = angleRad,
                    flipScale = scale,
                    transitionBlur = blur,
                    cornerRadius = cornerRadiusPx,
                )
                keepAnimating = true
            }
        }

        finishedToken?.let { notifySwitchFinished(it) }

        // Release detached Live Photo EGLSurfaces and encode current frame when recording
        val toRelease: List<LivePhotoRecorder>
        val activeRec: LivePhotoRecorder?
        synchronized(recorderLock) {
            toRelease = if (pendingReleaseRecorders.isNotEmpty()) {
                pendingReleaseRecorders.toList().also { pendingReleaseRecorders.clear() }
            } else {
                emptyList()
            }
            activeRec = liveRecorder
        }
        toRelease.forEach { it.releaseGlSurfaceOnGlThread() }
        if (activeRec != null && phase == SwitchPhase.IDLE && hasDrawnInitialCameraFrame) {
            activeRec.renderFrameOnGlThread { encW, encH ->
                val encAspect = encW.toFloat() / encH.toFloat()
                val (encCropX, encCropY) = computeCenterCropScale(encAspect, sourceAspect)
                drawLiveFilmQuad(
                    vpW = encW,
                    vpH = encH,
                    cropX = encCropX,
                    cropY = encCropY,
                    flipAngleRad = 0f,
                    flipScale = 1f,
                    transitionBlur = 0f,
                    cornerRadius = 0f,
                )
            }
        }

        if (keepAnimating) {
            requestRender()
        }
    }

    private fun renderOpticalFilterToFbo(
        vpW: Int,
        vpH: Int,
        cropX: Float,
        cropY: Float,
        filterType: Int,
        strength: Float,
        landscapeStreak: Boolean,
    ): Boolean {
        if (optExtractProgram == 0 || optBlurProgram == 0) return false
        val targetW = (vpW / 4).coerceIn(112, 288)
        val targetH = (vpH / 4).coerceIn(112, 384)
        if (!ensureOpticalFbos(targetW, targetH)) return false

        // Pass 1: Extract scene-linear highlight/glare energy from camera OES texture into optFboA
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, optFboA)
        GLES30.glViewport(0, 0, optW, optH)
        GLES30.glUseProgram(optExtractProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        if (optExtUCamera >= 0) GLES30.glUniform1i(optExtUCamera, 0)
        if (optExtUTexMatrix >= 0) GLES30.glUniformMatrix4fv(optExtUTexMatrix, 1, false, texMatrix, 0)
        if (optExtUCropScale >= 0) GLES30.glUniform2f(optExtUCropScale, cropX, cropY)
        if (optExtUResolution >= 0) GLES30.glUniform2f(optExtUResolution, optW.toFloat(), optH.toFloat())
        if (optExtUVignette >= 0) GLES30.glUniform1f(optExtUVignette, activeLut?.vignetteAmount ?: 0f)
        if (optExtUType >= 0) GLES30.glUniform1i(optExtUType, filterType)
        drawFullscreenQuad(optExtAPos)

        val invW = 1f / optW.toFloat()
        val invH = 1f / optH.toFloat()
        val longEdge = maxOf(optW, optH).toFloat()

        // Helper for separable 1D blur pass
        fun runBlurPass(srcTex: Int, dstFbo: Int, stepX: Float, stepY: Float, anamorphic: Boolean) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dstFbo)
            GLES30.glViewport(0, 0, optW, optH)
            GLES30.glUseProgram(optBlurProgram)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
            if (optBlurUSrc >= 0) GLES30.glUniform1i(optBlurUSrc, 0)
            if (optBlurUStep >= 0) GLES30.glUniform2f(optBlurUStep, stepX, stepY)
            if (optBlurUAnamorphic >= 0) GLES30.glUniform1i(optBlurUAnamorphic, if (anamorphic) 1 else 0)
            drawFullscreenQuad(optBlurAPos)
        }

        if (filterType == 3) {
            // Anamorphic Glare: wide exponential-tail streak along horizon + tight perpendicular focus
            val streakSpan = (longEdge * 0.028f * (0.75f + 0.25f * strength)).coerceIn(3.5f, 12.0f)
            val tightSpan = (longEdge * 0.0022f).coerceIn(0.45f, 1.1f)
            if (!landscapeStreak) {
                runBlurPass(optTexA, optFboB, streakSpan * invW, 0f, anamorphic = true)
                runBlurPass(optTexB, optFboA, 0f, tightSpan * invH, anamorphic = false)
                runBlurPass(optTexA, optFboB, streakSpan * 1.85f * invW, 0f, anamorphic = true)
                runBlurPass(optTexB, optFboA, 0f, tightSpan * 0.7f * invH, anamorphic = false)
            } else {
                runBlurPass(optTexA, optFboB, 0f, streakSpan * invH, anamorphic = true)
                runBlurPass(optTexB, optFboA, tightSpan * invW, 0f, anamorphic = false)
                runBlurPass(optTexA, optFboB, 0f, streakSpan * 1.85f * invH, anamorphic = true)
                runBlurPass(optTexB, optFboA, tightSpan * 0.7f * invW, 0f, anamorphic = false)
            }
        } else {
            // Black Mist (1), White Mist (2), Atmos 2D preview (4): dual-scale smooth isotropic blur
            val s1 = when (filterType) {
                2 -> (longEdge * 0.0075f).coerceIn(1.2f, 3.0f)
                4 -> (longEdge * 0.0068f).coerceIn(1.1f, 2.8f)
                else -> (longEdge * 0.0058f).coerceIn(1.0f, 2.4f)
            }
            val s2 = when (filterType) {
                2 -> (longEdge * 0.0190f).coerceIn(2.6f, 7.2f)
                4 -> (longEdge * 0.0165f).coerceIn(2.3f, 6.4f)
                else -> (longEdge * 0.0145f).coerceIn(2.0f, 5.5f)
            }
            runBlurPass(optTexA, optFboB, s1 * invW, 0f, anamorphic = false)
            runBlurPass(optTexB, optFboA, 0f, s1 * invH, anamorphic = false)
            runBlurPass(optTexA, optFboB, s2 * invW, 0f, anamorphic = false)
            runBlurPass(optTexB, optFboA, 0f, s2 * invH, anamorphic = false)
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        return true
    }

    private fun drawFullscreenQuad(posAttr: Int) {
        if (posAttr >= 0) {
            GLES30.glEnableVertexAttribArray(posAttr)
            GLES30.glVertexAttribPointer(posAttr, 2, GLES30.GL_FLOAT, false, 0, quad)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glDisableVertexAttribArray(posAttr)
        }
    }

    private fun ensureOpticalFbos(width: Int, height: Int): Boolean {
        if (optFboA != 0 && optTexA != 0 && optFboB != 0 && optTexB != 0 && optW == width && optH == height) {
            return true
        }
        deleteOpticalFbos()

        fun createTarget(): Pair<Int, Int>? {
            val texIds = IntArray(1)
            GLES30.glGenTextures(1, texIds, 0)
            val tex = texIds[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D,
                0,
                GLES30.GL_RGBA8,
                width,
                height,
                0,
                GLES30.GL_RGBA,
                GLES30.GL_UNSIGNED_BYTE,
                null,
            )

            val fboIds = IntArray(1)
            GLES30.glGenFramebuffers(1, fboIds, 0)
            val fbo = fboIds[0]
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER,
                GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D,
                tex,
                0,
            )
            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
                GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
                return null
            }
            return fbo to tex
        }

        val a = createTarget() ?: return false
        val b = createTarget() ?: run {
            GLES30.glDeleteFramebuffers(1, intArrayOf(a.first), 0)
            GLES30.glDeleteTextures(1, intArrayOf(a.second), 0)
            return false
        }
        optFboA = a.first
        optTexA = a.second
        optFboB = b.first
        optTexB = b.second
        optW = width
        optH = height
        return true
    }

    private fun deleteOpticalFbos() {
        if (optFboA != 0 || optFboB != 0) {
            runCatching { GLES30.glDeleteFramebuffers(2, intArrayOf(optFboA, optFboB), 0) }
            optFboA = 0
            optFboB = 0
        }
        if (optTexA != 0 || optTexB != 0) {
            runCatching { GLES30.glDeleteTextures(2, intArrayOf(optTexA, optTexB), 0) }
            optTexA = 0
            optTexB = 0
        }
        optW = 0
        optH = 0
        hasValidOpticalTex = false
    }

    private fun captureSnapshotToFbo(vpW: Int, vpH: Int, cropX: Float, cropY: Float): Boolean {
        val targetW = (vpW / 2).coerceIn(256, 720)
        val targetH = (vpH / 2).coerceIn(256, 960)
        if (!ensureSnapshotFbo(targetW, targetH)) return false

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, snapshotFbo)
        GLES30.glViewport(0, 0, snapshotW, snapshotH)
        GLES30.glClearColor(bgR, bgG, bgB, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        drawLiveFilmQuad(
            vpW = snapshotW,
            vpH = snapshotH,
            cropX = cropX,
            cropY = cropY,
            flipAngleRad = 0f,
            flipScale = 1f,
            transitionBlur = 0f,
            cornerRadius = 0f,
        )
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        return true
    }

    private fun ensureSnapshotFbo(width: Int, height: Int): Boolean {
        if (snapshotFbo != 0 && snapshotTex != 0 && snapshotW == width && snapshotH == height) {
            return true
        }
        if (snapshotFbo != 0) {
            GLES30.glDeleteFramebuffers(1, intArrayOf(snapshotFbo), 0)
            snapshotFbo = 0
        }
        if (snapshotTex != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(snapshotTex), 0)
            snapshotTex = 0
        }

        val texIds = IntArray(1)
        GLES30.glGenTextures(1, texIds, 0)
        snapshotTex = texIds[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, snapshotTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            GLES30.GL_RGBA8,
            width,
            height,
            0,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
            null,
        )

        val fboIds = IntArray(1)
        GLES30.glGenFramebuffers(1, fboIds, 0)
        snapshotFbo = fboIds[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, snapshotFbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER,
            GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D,
            snapshotTex,
            0,
        )
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            Log.w("PotatoGL", "Snapshot FBO incomplete: $status")
            GLES30.glDeleteFramebuffers(1, intArrayOf(snapshotFbo), 0)
            GLES30.glDeleteTextures(1, intArrayOf(snapshotTex), 0)
            snapshotFbo = 0
            snapshotTex = 0
            snapshotW = 0
            snapshotH = 0
            return false
        }
        snapshotW = width
        snapshotH = height
        return true
    }

    private fun drawLiveFilmQuad(
        vpW: Int,
        vpH: Int,
        cropX: Float,
        cropY: Float,
        flipAngleRad: Float,
        flipScale: Float,
        transitionBlur: Float,
        cornerRadius: Float,
    ) {
        GLES30.glUseProgram(program)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        if (uCamera >= 0) GLES30.glUniform1i(uCamera, TEX_UNIT_CAMERA)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lut1Tex)
        if (uLut1 >= 0) GLES30.glUniform1i(uLut1, TEX_UNIT_LUT1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lut2Tex)
        if (uLut2 >= 0) GLES30.glUniform1i(uLut2, TEX_UNIT_LUT2)

        val optTypeNow = if (hasValidOpticalTex && optTexA != 0) opticalFilterType else 0
        val optStrengthNow = when (if (optTypeNow != 0) opticalFilterGrade else 0) {
            1 -> 0.38f
            2 -> 0.68f
            3 -> 1.00f
            else -> 0f
        }
        // Always assign uOpticalTex to its dedicated unit (3) with a valid 2D texture so it can never
        // share unit 0 with samplerExternalOES uCamera (which causes GL_INVALID_OPERATION on ES 3.0).
        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(
            GLES30.GL_TEXTURE_2D,
            if (optTypeNow != 0 && optStrengthNow > 0f && optTexA != 0) optTexA else dummyOpticalTex,
        )
        if (uOpticalTex >= 0) GLES30.glUniform1i(uOpticalTex, TEX_UNIT_OPTICAL)
        if (uOpticalType >= 0) GLES30.glUniform1i(uOpticalType, optTypeNow)
        if (uOpticalStrength >= 0) GLES30.glUniform1f(uOpticalStrength, optStrengthNow)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)

        if (uTexMatrix >= 0) GLES30.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
        if (uCropScale >= 0) GLES30.glUniform2f(uCropScale, cropX, cropY)
        if (uFlipAngle >= 0) GLES30.glUniform1f(uFlipAngle, flipAngleRad)
        if (uFlipScale >= 0) GLES30.glUniform1f(uFlipScale, flipScale)
        if (uTransitionBlur >= 0) GLES30.glUniform1f(uTransitionBlur, transitionBlur)
        if (uResolution >= 0) GLES30.glUniform2f(uResolution, vpW.toFloat(), vpH.toFloat())
        if (uCornerRadius >= 0) GLES30.glUniform1f(uCornerRadius, cornerRadius)
        if (uBgColor >= 0) GLES30.glUniform3f(uBgColor, bgR, bgG, bgB)
        // Quantize time to ~24 fps steps for authentic analog grain cadence
        val frameTick = ((SystemClock.uptimeMillis() / 42L) % 1024L).toFloat()
        if (uTime >= 0) GLES30.glUniform1f(uTime, frameTick)

        val lut = activeLut
        if (hasUploadedLut && lut != null) {
            if (uHasLut >= 0) GLES30.glUniform1i(uHasLut, 1)
            if (uLutSize >= 0) GLES30.glUniform1f(uLutSize, lut.size.toFloat())
            if (uLogMin >= 0) GLES30.glUniform1f(uLogMin, lut.logMin)
            if (uLogMax >= 0) GLES30.glUniform1f(uLogMax, lut.logMax)
            if (uMonochrome >= 0) GLES30.glUniform1i(uMonochrome, if (lut.monochrome) 1 else 0)
            if (uHalationAmount >= 0) GLES30.glUniform1f(uHalationAmount, lut.halationAmount)
            if (uHalationThreshold >= 0) GLES30.glUniform1f(uHalationThreshold, lut.halationThreshold)
            if (uHalationRadius >= 0) GLES30.glUniform1f(uHalationRadius, lut.halationRadius)
            if (uHalationTint >= 0) GLES30.glUniform3f(uHalationTint, lut.halationTintR, lut.halationTintG, lut.halationTintB)
            if (uVignette >= 0) GLES30.glUniform1f(uVignette, lut.vignetteAmount)
            if (uGrainSize >= 0) GLES30.glUniform1f(uGrainSize, lut.grainSize)
            if (uGrainLayer >= 0) GLES30.glUniform3f(uGrainLayer, lut.grainLayerR, lut.grainLayerG, lut.grainLayerB)
            if (uGrainAmp >= 0) GLES30.glUniform3f(uGrainAmp, lut.grainAmpR, lut.grainAmpG, lut.grainAmpB)
            if (uGrainShared >= 0) GLES30.glUniform1f(uGrainShared, lut.grainShared)
        } else if (uHasLut >= 0) {
            GLES30.glUniform1i(uHasLut, 0)
        }

        if (aPos >= 0) {
            GLES30.glEnableVertexAttribArray(aPos)
            GLES30.glVertexAttribPointer(aPos, 2, GLES30.GL_FLOAT, false, 0, quad)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glDisableVertexAttribArray(aPos)
        }
    }

    private fun drawSnapshotQuad(
        vpW: Int,
        vpH: Int,
        flipAngleRad: Float,
        flipScale: Float,
        blur: Float,
        cornerRadius: Float,
    ) {
        GLES30.glUseProgram(snapshotProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, snapshotTex)
        if (snapUSnapshot >= 0) GLES30.glUniform1i(snapUSnapshot, 0)
        if (snapUFlipAngle >= 0) GLES30.glUniform1f(snapUFlipAngle, flipAngleRad)
        if (snapUFlipScale >= 0) GLES30.glUniform1f(snapUFlipScale, flipScale)
        if (snapUBlur >= 0) GLES30.glUniform1f(snapUBlur, blur)
        if (snapUResolution >= 0) GLES30.glUniform2f(snapUResolution, vpW.toFloat(), vpH.toFloat())
        if (snapUCornerRadius >= 0) GLES30.glUniform1f(snapUCornerRadius, cornerRadius)
        if (snapUBgColor >= 0) GLES30.glUniform3f(snapUBgColor, bgR, bgG, bgB)

        if (snapAPos >= 0) {
            GLES30.glEnableVertexAttribArray(snapAPos)
            GLES30.glVertexAttribPointer(snapAPos, 2, GLES30.GL_FLOAT, false, 0, quad)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glDisableVertexAttribArray(snapAPos)
        }
    }

    private fun deleteGlResources() {
        if (program != 0) {
            runCatching { GLES30.glDeleteProgram(program) }
            program = 0
        }
        if (snapshotProgram != 0) {
            runCatching { GLES30.glDeleteProgram(snapshotProgram) }
            snapshotProgram = 0
        }
        if (optExtractProgram != 0) {
            runCatching { GLES30.glDeleteProgram(optExtractProgram) }
            optExtractProgram = 0
        }
        if (optBlurProgram != 0) {
            runCatching { GLES30.glDeleteProgram(optBlurProgram) }
            optBlurProgram = 0
        }
        deleteOpticalFbos()
        if (snapshotFbo != 0) {
            runCatching { GLES30.glDeleteFramebuffers(1, intArrayOf(snapshotFbo), 0) }
            snapshotFbo = 0
        }
        if (snapshotTex != 0) {
            runCatching { GLES30.glDeleteTextures(1, intArrayOf(snapshotTex), 0) }
            snapshotTex = 0
        }
        snapshotW = 0
        snapshotH = 0
        hasValidSnapshot = false
        if (oesTex != 0 || lut1Tex != 0 || lut2Tex != 0 || dummyOpticalTex != 0) {
            runCatching { GLES30.glDeleteTextures(4, intArrayOf(oesTex, lut1Tex, lut2Tex, dummyOpticalTex), 0) }
            oesTex = 0
            lut1Tex = 0
            lut2Tex = 0
            dummyOpticalTex = 0
        }
    }

    private fun uploadLut3D(texId: Int, dim: Int, rgba16fBytes: ByteArray) {
        val needed = rgba16fBytes.size
        val buf = lutUploadBuffer?.takeIf { it.capacity() == needed }
            ?: ByteBuffer.allocateDirect(needed).order(ByteOrder.nativeOrder()).also { lutUploadBuffer = it }
        buf.clear()
        buf.put(rgba16fBytes)
        buf.position(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D,
            0,
            GLES30.GL_RGBA16F,
            dim,
            dim,
            dim,
            0,
            GLES30.GL_RGBA,
            GLES30.GL_HALF_FLOAT,
            buf,
        )
    }

    /** Releases EGL textures, shader programs, FBO, SurfaceTexture, and LUT staging buffer on GL thread. */
    fun release() {
        synchronized(switchLock) {
            switchPhase = SwitchPhase.IDLE
            hasPendingSurfaceFrame = false
        }
        hasDrawnInitialCameraFrame = false
        runCatching { surfaceTexture?.release() }
        surfaceTexture = null
        deleteGlResources()
        lutUploadBuffer = null
        hasUploadedLut = false
    }

    private fun buildProgram(vs: String, fs: String): Int {
        fun compile(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                val log = GLES30.glGetShaderInfoLog(s)
                GLES30.glDeleteShader(s)
                throw IllegalStateException("Shader compile failed: $log")
            }
            return s
        }
        val vsId = compile(GLES30.GL_VERTEX_SHADER, vs)
        val fsId = compile(GLES30.GL_FRAGMENT_SHADER, fs)
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, vsId)
        GLES30.glAttachShader(p, fsId)
        GLES30.glLinkProgram(p)
        GLES30.glDetachShader(p, vsId)
        GLES30.glDetachShader(p, fsId)
        GLES30.glDeleteShader(vsId)
        GLES30.glDeleteShader(fsId)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(p)
            GLES30.glDeleteProgram(p)
            Log.e("PotatoGL", "Link failed: $log")
            throw IllegalStateException("GL program link failed: $log")
        }
        return p
    }

    companion object {
        internal const val TEX_UNIT_CAMERA = 0
        internal const val TEX_UNIT_LUT1 = 1
        internal const val TEX_UNIT_LUT2 = 2
        internal const val TEX_UNIT_OPTICAL = 3

        internal val MAIN_PROGRAM_SAMPLER_UNITS: Map<String, Int> = mapOf(
            "uCamera" to TEX_UNIT_CAMERA,
            "uLut1" to TEX_UNIT_LUT1,
            "uLut2" to TEX_UNIT_LUT2,
            "uOpticalTex" to TEX_UNIT_OPTICAL,
        )

        private const val FLIP_OUT_DURATION_MS = 105L
        private const val FLIP_IN_DURATION_MS = 145L
        private const val MAX_HOLD_TIMEOUT_MS = 1800L
        private const val MAX_FLIP_ANGLE_RAD = (88.0 * PI / 180.0).toFloat()
        private const val FLIP_SCALE_PULLBACK = 0.24f

        private const val VERTEX = """#version 300 es
in vec2 aPos;
uniform mat4 uTexMatrix;
uniform vec2 uCropScale;
uniform float uFlipAngle;
uniform float uFlipScale;
out vec2 vCamUv;
out vec2 vScreenUv;
void main() {
    vec2 uv = aPos * 0.5 + 0.5;
    vScreenUv = uv;
    vec2 croppedUv = (uv - 0.5) * uCropScale + 0.5;
    vCamUv = (uTexMatrix * vec4(croppedUv, 0.0, 1.0)).xy;
    vec2 p = aPos * uFlipScale;
    float c = cos(uFlipAngle);
    float s = sin(uFlipAngle);
    const float persp = 3.5;
    float y = p.y * c;
    float w = persp + p.y * s;
    gl_Position = vec4(p.x * persp, y * persp, 0.0, w);
}"""

        internal const val FRAGMENT = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
precision highp sampler3D;

uniform samplerExternalOES uCamera;
uniform sampler3D uLut1;
uniform sampler3D uLut2;
uniform mat4 uTexMatrix;
uniform vec2 uCropScale;
uniform float uTransitionBlur;
uniform int uHasLut;
uniform float uLutSize;
uniform float uLogMin;
uniform float uLogMax;
uniform int uMonochrome;
uniform float uHalationAmount;
uniform float uHalationThreshold;
uniform float uHalationRadius;
uniform vec3 uHalationTint;
uniform float uVignette;
uniform float uGrainSize;
uniform vec3 uGrainLayer;
uniform vec3 uGrainAmp;
uniform float uGrainShared;
uniform vec2 uResolution;
uniform float uTime;
uniform float uCornerRadius;
uniform vec3 uBgColor;
uniform sampler2D uOpticalTex;
uniform int uOpticalType;
uniform float uOpticalStrength;

in vec2 vCamUv;
in vec2 vScreenUv;
out vec4 fragColor;

vec3 srgbToLinear(vec3 c) {
    c = clamp(c, 0.0, 1.0);
    vec3 lo = c / 12.92;
    vec3 hi = pow((c + 0.055) / 1.055, vec3(2.4));
    return mix(lo, hi, step(vec3(0.04045), c));
}

// Exact tetrahedral 3D LUT interpolation matching Rust `Lut3DFloat::sample_tetra`.
vec3 sampleTetra(sampler3D lut, vec3 c, float dim) {
    vec3 scaled = clamp(c, 0.0, 1.0) * (dim - 1.0);
    ivec3 p0 = min(ivec3(floor(scaled)), ivec3(int(dim) - 2));
    vec3 f = scaled - vec3(p0);
    vec3 c000 = texelFetch(lut, p0, 0).rgb;
    vec3 c111 = texelFetch(lut, p0 + ivec3(1, 1, 1), 0).rgb;
    float w1, w2, w3;
    vec3 ca, cb;
    if (f.r >= f.g) {
        if (f.g >= f.b) {
            w1 = f.r - f.g; ca = texelFetch(lut, p0 + ivec3(1, 0, 0), 0).rgb;
            w2 = f.g - f.b; cb = texelFetch(lut, p0 + ivec3(1, 1, 0), 0).rgb;
            w3 = f.b;
        } else if (f.r >= f.b) {
            w1 = f.r - f.b; ca = texelFetch(lut, p0 + ivec3(1, 0, 0), 0).rgb;
            w2 = f.b - f.g; cb = texelFetch(lut, p0 + ivec3(1, 0, 1), 0).rgb;
            w3 = f.g;
        } else {
            w1 = f.b - f.r; ca = texelFetch(lut, p0 + ivec3(0, 0, 1), 0).rgb;
            w2 = f.r - f.g; cb = texelFetch(lut, p0 + ivec3(1, 0, 1), 0).rgb;
            w3 = f.g;
        }
    } else if (f.r >= f.b) {
        w1 = f.g - f.r; ca = texelFetch(lut, p0 + ivec3(0, 1, 0), 0).rgb;
        w2 = f.r - f.b; cb = texelFetch(lut, p0 + ivec3(1, 1, 0), 0).rgb;
        w3 = f.b;
    } else if (f.g >= f.b) {
        w1 = f.g - f.b; ca = texelFetch(lut, p0 + ivec3(0, 1, 0), 0).rgb;
        w2 = f.b - f.r; cb = texelFetch(lut, p0 + ivec3(0, 1, 1), 0).rgb;
        w3 = f.r;
    } else {
        w1 = f.b - f.g; ca = texelFetch(lut, p0 + ivec3(0, 0, 1), 0).rgb;
        w2 = f.g - f.r; cb = texelFetch(lut, p0 + ivec3(0, 1, 1), 0).rgb;
        w3 = f.r;
    }
    float w0 = 1.0 - (w1 + w2 + w3);
    return w0 * c000 + w1 * ca + w2 * cb + w3 * c111;
}

// Mirrors Rust `color::inverse_display_tone` + `desaturate_isp`
float invDisplayTone(float y) {
    const float k = 0.55;
    const float w = 4.0;
    const float c = 1.0 - (1.0 - k) / (w - k);
    y = max(y, 0.0);
    if (y <= k) return y;
    float u = min((y - k) / (1.0 - k), 1.0);
    return k + (1.0 - k) * u / (1.0 - c * u);
}

vec3 deprocess(vec3 srgb) {
    vec3 lin = srgbToLinear(srgb);
    vec3 expLin = vec3(invDisplayTone(lin.r), invDisplayTone(lin.g), invDisplayTone(lin.b));
    float y = dot(expLin, vec3(0.2126, 0.7152, 0.0722));
    return max(vec3(y) + (expLin - vec3(y)) * 0.88, 0.0);
}

float highlightEnergy(vec2 uv, float thresh) {
    vec3 s = deprocess(texture(uCamera, clamp(uv, 0.001, 0.999)).rgb);
    float luma = dot(s, vec3(0.2126, 0.7152, 0.0722));
    float peak = 0.5 * luma + 0.5 * max(s.r, max(s.g, s.b));
    float ex = max(peak - thresh, 0.0);
    return ex / (1.0 + ex * 0.25);
}

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

float valueNoise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float a = hash12(i);
    float b = hash12(i + vec2(1.0, 0.0));
    float c = hash12(i + vec2(0.0, 1.0));
    float d = hash12(i + vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

vec3 applyRoundedCorners(vec3 rgb) {
    if (uCornerRadius > 0.5) {
        vec2 halfSize = uResolution * 0.5;
        vec2 p = abs((vScreenUv - 0.5) * uResolution) - (halfSize - vec2(uCornerRadius));
        if (p.x > 0.0 && p.y > 0.0) {
            float dist = length(p) - uCornerRadius;
            float mask = 1.0 - smoothstep(-0.75, 0.75, dist);
            return mix(uBgColor, rgb, mask);
        }
    }
    return rgb;
}

vec3 sampleCameraRgb() {
    if (uTransitionBlur <= 0.001) {
        return texture(uCamera, vCamUv).rgb;
    }
    float radius = uTransitionBlur * 0.020;
    vec2 dx = (uTexMatrix * vec4(radius * uCropScale.x, 0.0, 0.0, 0.0)).xy;
    vec2 dy = (uTexMatrix * vec4(0.0, radius * uCropScale.y, 0.0, 0.0)).xy;
    vec3 sum = texture(uCamera, clamp(vCamUv, 0.001, 0.999)).rgb * 0.24;
    sum += texture(uCamera, clamp(vCamUv + dx, 0.001, 0.999)).rgb * 0.11;
    sum += texture(uCamera, clamp(vCamUv - dx, 0.001, 0.999)).rgb * 0.11;
    sum += texture(uCamera, clamp(vCamUv + dy, 0.001, 0.999)).rgb * 0.11;
    sum += texture(uCamera, clamp(vCamUv - dy, 0.001, 0.999)).rgb * 0.11;
    vec2 d1 = (dx + dy) * 0.72;
    vec2 d2 = (dx - dy) * 0.72;
    sum += texture(uCamera, clamp(vCamUv + d1, 0.001, 0.999)).rgb * 0.08;
    sum += texture(uCamera, clamp(vCamUv - d1, 0.001, 0.999)).rgb * 0.08;
    sum += texture(uCamera, clamp(vCamUv + d2, 0.001, 0.999)).rgb * 0.08;
    sum += texture(uCamera, clamp(vCamUv - d2, 0.001, 0.999)).rgb * 0.08;
    return sum;
}

void main() {
    vec3 camSrgb = sampleCameraRgb();
    if (uHasLut == 0) {
        vec3 outRgb = mix(camSrgb, camSrgb * 0.78, uTransitionBlur * 0.45);
        fragColor = vec4(applyRoundedCorners(outRgb), 1.0);
        return;
    }

    // 1. De-process phone ISP curve & saturation to approximate scene light
    vec3 scene = deprocess(camSrgb);

    // 2. Lens vignette in exposure domain (matching Rust aspect-normalized distance)
    float longEdge = max(uResolution.x, uResolution.y);
    float vFalloff = 1.0;
    if (uVignette > 0.0001) {
        vec2 aspect = uResolution / longEdge;
        vec2 d = (vScreenUv - 0.5) * 2.0 * aspect;
        vFalloff = clamp(1.0 - uVignette * dot(d, d) * 0.85, 0.25, 1.0);
        scene *= vFalloff;
    }

    // 2b. Optical screw-on lens filter in scene-linear light (1:1 match with Rust `lens_filter.rs`)
    if (uOpticalType != 0 && uOpticalStrength > 0.001) {
        vec4 optSample = texture(uOpticalTex, vScreenUv);
        vec3 bloom = optSample.rgb * 4.0;
        float localMeanLuma = optSample.a * 4.0;
        float g = uOpticalStrength;
        if (uOpticalType == 1) {
            // Black Mist (Tiffen Black Pro-Mist): luminous highlight halo with zero global shadow veil
            float luma = dot(scene, vec3(0.2126, 0.7152, 0.0722));
            float shadowGuard = 0.46 + 0.54 * smoothstep(0.015, 0.14, luma);
            scene = max(scene * (1.0 - 0.06 * g) + bloom * (0.66 * g * shadowGuard) * vec3(1.03, 1.00, 0.96), 0.0);
        } else if (uOpticalType == 2) {
            // White Mist / Dream Glow: broad scatter + subtle warm-neutral shadow veil
            float veilMag = clamp(localMeanLuma * 0.022 * g, 0.0020 * g, 0.016 * g);
            vec3 veil = vec3(1.04, 1.01, 0.96) * veilMag;
            scene = max(scene * (1.0 - 0.10 * g) + bloom * (0.56 * g) * vec3(1.04, 1.01, 0.96) + veil, 0.0);
        } else if (uOpticalType == 3) {
            // Anamorphic Glare: horizontal specular light streak + subtle cinema blue-prism sheen
            scene = max(scene * (1.0 - 0.02 * g) + bloom * (0.88 * g) * vec3(0.96, 1.00, 1.14), 0.0);
        } else if (uOpticalType == 4) {
            // Atmos 3D live preview approximation (2D upper-horizon mist veil + soft highlight bloom)
            float farT = clamp(vScreenUv.y, 0.0, 1.0) * 0.65;
            float fog = clamp(1.0 - exp(-0.44 * g * farT * sqrt(max(farT, 0.0001))), 0.0, 0.38);
            vec3 airlight = vec3(0.26, 0.27, 0.29) * clamp(0.70 + localMeanLuma * 0.55, 0.55, 1.35);
            float bloomAmt = 0.36 * g * (0.42 + 0.58 * farT);
            scene = max(scene * (1.0 - fog) + airlight * fog + bloom * bloomAmt * vec3(1.02, 1.00, 0.98), 0.0);
        }
    }

    // 3. 9-tap physical halation using screen-space aspect-corrected offsets transformed into camera UV space
    if (uHalationAmount > 0.0001) {
        vec2 pxScale = vec2(longEdge / max(uResolution.x, 1.0), longEdge / max(uResolution.y, 1.0));
        vec2 dx1 = (uTexMatrix * vec4(uHalationRadius * 0.75 * uCropScale.x * pxScale.x, 0.0, 0.0, 0.0)).xy;
        vec2 dy1 = (uTexMatrix * vec4(0.0, uHalationRadius * 0.75 * uCropScale.y * pxScale.y, 0.0, 0.0)).xy;
        vec2 dx2 = dx1 * 2.2;
        vec2 dy2 = dy1 * 2.2;
        float glow = highlightEnergy(vCamUv, uHalationThreshold) * 0.20;
        glow += highlightEnergy(vCamUv + dx1, uHalationThreshold) * 0.12;
        glow += highlightEnergy(vCamUv - dx1, uHalationThreshold) * 0.12;
        glow += highlightEnergy(vCamUv + dy1, uHalationThreshold) * 0.12;
        glow += highlightEnergy(vCamUv - dy1, uHalationThreshold) * 0.12;
        glow += highlightEnergy(vCamUv + dx2 + dy2, uHalationThreshold) * 0.08;
        glow += highlightEnergy(vCamUv - dx2 + dy2, uHalationThreshold) * 0.08;
        glow += highlightEnergy(vCamUv + dx2 - dy2, uHalationThreshold) * 0.08;
        glow += highlightEnergy(vCamUv - dx2 - dy2, uHalationThreshold) * 0.08;
        scene += uHalationTint * (glow * vFalloff * uHalationAmount);
    }

    // 4. Log2 exposure encode -> Stage-1 LUT (normalised dye-layer densities)
    vec3 logCoord = clamp((log2(max(scene, vec3(1e-9)) / 0.18) - uLogMin) / (uLogMax - uLogMin), 0.0, 1.0);
    vec3 dn = sampleTetra(uLut1, logCoord, uLutSize);

    // 5. Per-layer density-dependent film grain (Selwyn σ ∝ √D) before print/scan
    if (uGrainAmp.r + uGrainAmp.g + uGrainAmp.b > 0.0001) {
        float grainScale = (2400.0 / longEdge) / max(uGrainSize, 0.25);
        vec2 gp = vScreenUv * uResolution * grainScale + vec2(uTime * 17.13, uTime * 31.7);
        float sharedN = valueNoise(gp * 0.6 + vec2(37.1, 11.7)) * 2.0 - 1.0;
        float wFine = sqrt(1.0 - clamp(uGrainShared, 0.0, 1.0));
        float wShared = sqrt(clamp(uGrainShared, 0.0, 1.0));
        if (uMonochrome != 0) {
            float fine = valueNoise(gp) * 2.0 - 1.0;
            float n = fine * wFine + sharedN * wShared;
            dn += vec3(n * uGrainAmp.r * sqrt(max(dn.r, 0.0) + 0.02));
        } else {
            vec3 invL = 1.0 / max(uGrainLayer, vec3(0.2));
            float fineR = valueNoise(gp * invL.r) * 2.0 - 1.0;
            float fineG = valueNoise(gp * invL.g + vec2(71.3, 26.38)) * 2.0 - 1.0;
            float fineB = valueNoise(gp * invL.b + vec2(142.6, 52.76)) * 2.0 - 1.0;
            vec3 n = vec3(fineR, fineG, fineB) * wFine + vec3(sharedN) * wShared;
            dn += n * uGrainAmp * sqrt(max(dn, vec3(0.0)) + 0.02);
        }
    }

    // 6. Stage-2 LUT (dye spectra -> scan / print / light-box -> display sRGB)
    vec3 srgb = clamp(sampleTetra(uLut2, dn, uLutSize), 0.0, 1.0);
    if (uTransitionBlur > 0.001) {
        srgb = mix(srgb, srgb * 0.80, uTransitionBlur * 0.45);
    }
    fragColor = vec4(applyRoundedCorners(srgb), 1.0);
}"""

        private const val SNAPSHOT_VERTEX = """#version 300 es
in vec2 aPos;
uniform float uFlipAngle;
uniform float uFlipScale;
out vec2 vScreenUv;
void main() {
    vScreenUv = aPos * 0.5 + 0.5;
    vec2 p = aPos * uFlipScale;
    float c = cos(uFlipAngle);
    float s = sin(uFlipAngle);
    const float persp = 3.5;
    float y = p.y * c;
    float w = persp + p.y * s;
    gl_Position = vec4(p.x * persp, y * persp, 0.0, w);
}"""

        private const val SNAPSHOT_FRAGMENT = """#version 300 es
precision highp float;
uniform sampler2D uSnapshot;
uniform float uBlur;
uniform vec2 uResolution;
uniform float uCornerRadius;
uniform vec3 uBgColor;
in vec2 vScreenUv;
out vec4 fragColor;

vec3 applyRoundedCorners(vec3 rgb) {
    if (uCornerRadius > 0.5) {
        vec2 halfSize = uResolution * 0.5;
        vec2 p = abs((vScreenUv - 0.5) * uResolution) - (halfSize - vec2(uCornerRadius));
        if (p.x > 0.0 && p.y > 0.0) {
            float dist = length(p) - uCornerRadius;
            float mask = 1.0 - smoothstep(-0.75, 0.75, dist);
            return mix(uBgColor, rgb, mask);
        }
    }
    return rgb;
}

void main() {
    float r = uBlur * 0.022;
    vec2 aspect = vec2(max(uResolution.y, 1.0) / max(uResolution.x, 1.0), 1.0);
    vec2 dx = vec2(r * aspect.x, 0.0);
    vec2 dy = vec2(0.0, r * aspect.y);
    vec3 col;
    if (uBlur <= 0.001) {
        col = texture(uSnapshot, vScreenUv).rgb;
    } else {
        col = texture(uSnapshot, clamp(vScreenUv, 0.002, 0.998)).rgb * 0.24;
        col += texture(uSnapshot, clamp(vScreenUv + dx, 0.002, 0.998)).rgb * 0.11;
        col += texture(uSnapshot, clamp(vScreenUv - dx, 0.002, 0.998)).rgb * 0.11;
        col += texture(uSnapshot, clamp(vScreenUv + dy, 0.002, 0.998)).rgb * 0.11;
        col += texture(uSnapshot, clamp(vScreenUv - dy, 0.002, 0.998)).rgb * 0.11;
        vec2 d1 = (dx + dy) * 0.72;
        vec2 d2 = (dx - dy) * 0.72;
        col += texture(uSnapshot, clamp(vScreenUv + d1, 0.002, 0.998)).rgb * 0.08;
        col += texture(uSnapshot, clamp(vScreenUv - d1, 0.002, 0.998)).rgb * 0.08;
        col += texture(uSnapshot, clamp(vScreenUv + d2, 0.002, 0.998)).rgb * 0.08;
        col += texture(uSnapshot, clamp(vScreenUv - d2, 0.002, 0.998)).rgb * 0.08;
        col = mix(col, col * 0.72, uBlur * 0.55);
    }
    fragColor = vec4(applyRoundedCorners(col), 1.0);
}"""

        private const val OPT_EXTRACT_VERTEX = """#version 300 es
in vec2 aPos;
uniform mat4 uTexMatrix;
uniform vec2 uCropScale;
out vec2 vCamUv;
out vec2 vScreenUv;
void main() {
    vec2 uv = aPos * 0.5 + 0.5;
    vScreenUv = uv;
    vec2 croppedUv = (uv - 0.5) * uCropScale + 0.5;
    vCamUv = (uTexMatrix * vec4(croppedUv, 0.0, 1.0)).xy;
    gl_Position = vec4(aPos, 0.0, 1.0);
}"""

        private const val OPT_EXTRACT_FRAGMENT = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES uCamera;
uniform vec2 uResolution;
uniform float uVignette;
uniform int uOpticalType;
in vec2 vCamUv;
in vec2 vScreenUv;
out vec4 fragColor;

vec3 srgbToLinear(vec3 c) {
    c = clamp(c, 0.0, 1.0);
    vec3 lo = c / 12.92;
    vec3 hi = pow((c + 0.055) / 1.055, vec3(2.4));
    return mix(lo, hi, step(vec3(0.04045), c));
}

float invDisplayTone(float y) {
    const float k = 0.55;
    const float w = 4.0;
    const float c = 1.0 - (1.0 - k) / (w - k);
    y = max(y, 0.0);
    if (y <= k) return y;
    float u = min((y - k) / (1.0 - k), 1.0);
    return k + (1.0 - k) * u / (1.0 - c * u);
}

vec3 deprocess(vec3 srgb) {
    vec3 lin = srgbToLinear(srgb);
    vec3 expLin = vec3(invDisplayTone(lin.r), invDisplayTone(lin.g), invDisplayTone(lin.b));
    float y = dot(expLin, vec3(0.2126, 0.7152, 0.0722));
    return max(vec3(y) + (expLin - vec3(y)) * 0.88, 0.0);
}

void main() {
    vec3 scene = deprocess(texture(uCamera, clamp(vCamUv, 0.001, 0.999)).rgb);
    if (uVignette > 0.0001) {
        float longEdge = max(uResolution.x, uResolution.y);
        vec2 aspect = uResolution / max(longEdge, 1.0);
        vec2 d = (vScreenUv - 0.5) * 2.0 * aspect;
        float vFalloff = clamp(1.0 - uVignette * dot(d, d) * 0.85, 0.25, 1.0);
        scene *= vFalloff;
    }
    float luma = dot(scene, vec3(0.2126, 0.7152, 0.0722));
    float peak = 0.5 * luma + 0.5 * max(scene.r, max(scene.g, scene.b));

    float thresh = 0.36;
    float softLim = 0.20;
    if (uOpticalType == 2) {
        thresh = 0.20;
        softLim = 0.20;
    } else if (uOpticalType == 3) {
        thresh = 0.90;
        softLim = 0.16;
    } else if (uOpticalType == 4) {
        thresh = 0.36;
        softLim = 0.22;
    }

    float ex = max(peak - thresh, 0.0);
    float limited = ex / (1.0 + ex * softLim);
    vec3 energy = scene * (limited / max(peak, 1e-5));
    // Pack into RGBA8 (RGB = highlight energy / 4.0, A = luma / 4.0) for universal ES 3.0 FBO compatibility
    fragColor = vec4(clamp(energy * 0.25, 0.0, 1.0), clamp(luma * 0.25, 0.0, 1.0));
}"""

        private const val OPT_BLUR_VERTEX = """#version 300 es
in vec2 aPos;
out vec2 vUv;
void main() {
    vUv = aPos * 0.5 + 0.5;
    gl_Position = vec4(aPos, 0.0, 1.0);
}"""

        private const val OPT_BLUR_FRAGMENT = """#version 300 es
precision highp float;
uniform sampler2D uSrc;
uniform vec2 uStep;
uniform int uAnamorphic;
in vec2 vUv;
out vec4 fragColor;

void main() {
    vec4 acc;
    if (uAnamorphic != 0) {
        // 13-tap exponential-tail streak weights (sum = 1.0)
        acc  = texture(uSrc, vUv) * 0.204;
        acc += (texture(uSrc, clamp(vUv + uStep * 1.0, 0.002, 0.998)) + texture(uSrc, clamp(vUv - uStep * 1.0, 0.002, 0.998))) * 0.140;
        acc += (texture(uSrc, clamp(vUv + uStep * 2.0, 0.002, 0.998)) + texture(uSrc, clamp(vUv - uStep * 2.0, 0.002, 0.998))) * 0.098;
        acc += (texture(uSrc, clamp(vUv + uStep * 3.0, 0.002, 0.998)) + texture(uSrc, clamp(vUv - uStep * 3.0, 0.002, 0.998))) * 0.068;
        acc += (texture(uSrc, clamp(vUv + uStep * 4.0, 0.002, 0.998)) + texture(uSrc, clamp(vUv - uStep * 4.0, 0.002, 0.998))) * 0.046;
        acc += (texture(uSrc, clamp(vUv + uStep * 5.0, 0.002, 0.998)) + texture(uSrc, clamp(vUv - uStep * 5.0, 0.002, 0.998))) * 0.030;
        acc += (texture(uSrc, clamp(vUv + uStep * 6.0, 0.002, 0.998)) + texture(uSrc, clamp(vUv - uStep * 6.0, 0.002, 0.998))) * 0.016;
    } else {
        // 13-tap smooth Gaussian weights (sum = 1.0)
        acc  = texture(uSrc, vUv) * 0.168;
        acc += (texture(uSrc, clamp(vUv + uStep * 1.0, 0.002, 0.998)) + texture(uSrc, clamp(vUv - uStep * 1.0, 0.002, 0.998))) * 0.152;
        acc += (texture(uSrc, clamp(vUv + uStep * 2.0, 0.002, 0.998)) + texture(uSrc, clamp(vUv - uStep * 2.0, 0.002, 0.998))) * 0.116;
        acc += (texture(uSrc, clamp(vUv + uStep * 3.0, 0.002, 0.998)) + texture(uSrc, clamp(vUv - uStep * 3.0, 0.002, 0.998))) * 0.076;
        acc += (texture(uSrc, clamp(vUv + uStep * 4.0, 0.002, 0.998)) + texture(uSrc, clamp(vUv - uStep * 4.0, 0.002, 0.998))) * 0.042;
        acc += (texture(uSrc, clamp(vUv + uStep * 5.0, 0.002, 0.998)) + texture(uSrc, clamp(vUv - uStep * 5.0, 0.002, 0.998))) * 0.020;
        acc += (texture(uSrc, clamp(vUv + uStep * 6.0, 0.002, 0.998)) + texture(uSrc, clamp(vUv - uStep * 6.0, 0.002, 0.998))) * 0.010;
    }
    fragColor = acc;
}"""

        private const val FRAGMENT_PASSTHROUGH = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uCamera;
in vec2 vCamUv;
out vec4 fragColor;
void main() {
    fragColor = vec4(texture(uCamera, vCamUv).rgb, 1.0);
}"""
    }
}
