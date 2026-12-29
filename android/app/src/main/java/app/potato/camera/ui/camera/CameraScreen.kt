package app.potato.camera.ui.camera

import android.Manifest
import android.opengl.GLSurfaceView
import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.potato.camera.CameraViewModel
import app.potato.camera.camera.CameraController
import app.potato.camera.camera.CaptureMode
import app.potato.camera.camera.FlashMode
import app.potato.camera.camera.LensFilterType
import app.potato.camera.camera.PhotoRatio
import app.potato.camera.camera.aspect
import app.potato.camera.camera.fitAspectRect
import app.potato.camera.camera.mapViewfinderTapToSource
import app.potato.camera.preview.FilmPreviewRenderer
import app.potato.camera.preview.RecordableEglConfigChooser
import app.potato.camera.ui.components.CaptureModeIcon
import app.potato.camera.ui.components.FILTER_SCRUB_STEP_DP
import app.potato.camera.ui.components.FilmBoxArt
import app.potato.camera.ui.components.FilmGridOverlay
import app.potato.camera.ui.components.FilmPickerStrip
import app.potato.camera.ui.components.LENS_FILTER_SCRUB_STEP_DP
import app.potato.camera.ui.components.LensFilterGlyph
import app.potato.camera.ui.components.LensFilterPickerStrip
import app.potato.camera.ui.components.MODE_SCRUB_STEP_DP
import app.potato.camera.ui.components.ModePickerStrip
import app.potato.camera.ui.components.RATIO_SCRUB_STEP_DP
import app.potato.camera.ui.components.RULER_FULL_RANGE_DP
import app.potato.camera.ui.components.RatioPickerStrip
import app.potato.camera.ui.components.RulerScale
import app.potato.camera.ui.components.RulerWheel
import app.potato.camera.ui.components.clampedRatioIndex
import app.potato.camera.ui.components.wrappedFilmIndex
import app.potato.camera.ui.orientation.LocalUiRotation
import app.potato.camera.ui.orientation.rotateInPlaceWithBounds
import app.potato.camera.ui.settings.SettingsAndCapabilitySheet
import app.potato.camera.ui.theme.PotatoTheme
import kotlinx.coroutines.delay
import uniffi.potato_core.FilmInfo
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class ActiveControl { MODE, FILTER_GRID, FILTER_STRIP, TIMER, EV, ZOOM, RATIO, LENS_FILTER }

private const val PILL_HOLD_ENGAGE_MS = 200L
private const val LIVE_VIEW_WIDTH_FRACTION = 0.92f
private const val VIEWFINDER_CORNER_RADIUS_DP = 12f
private const val BOTTOM_DECK_LIFT_MAX_DP = 36f
private const val SWIPE_CAMERA_SWITCH_DP = 52f

/**
 * Classifies a single-finger drag vector `(dxPx, dyPx)` as a vertical camera-flip swipe:
 * - `+1` for swipe up
 * - `-1` for swipe down
 * - `0` if below [thresholdPx] or too horizontal
 */
internal fun verticalCameraSwitchDirection(
    dxPx: Float,
    dyPx: Float,
    thresholdPx: Float,
): Int {
    if (thresholdPx <= 0f) return 0
    if (abs(dyPx) < thresholdPx || abs(dyPx) < abs(dxPx) * 1.35f) return 0
    return if (dyPx < 0f) 1 else -1
}

/**
 * Computes the ergonomic bottom lift below the shutter bar (`36 dp` on standard/tall phones,
 * smoothly clamping down to `0 dp` on compact or split-screen heights so the viewfinder never squishes).
 */
internal fun bottomDeckLiftDp(screenHeightDp: Float): Float {
    val minH = 580f
    val fullH = 740f
    val t = ((screenHeightDp - minH) / (fullH - minH)).coerceIn(0f, 1f)
    return BOTTOM_DECK_LIFT_MAX_DP * t
}

/**
 * Returns true when a second pointer-down occurs within Android's double-tap window
 * after the previous tap lifted cleanly.
 */
internal fun isDoubleTap(
    lastTapUpMs: Long,
    currentDownMs: Long,
    minTimeMs: Long = 40L,
    timeoutMs: Long = 300L,
): Boolean {
    if (lastTapUpMs <= 0L) return false
    val elapsed = currentDownMs - lastTapUpMs
    return elapsed in minTimeMs..timeoutMs
}

private data class FocusPoint(val normX: Float, val normY: Float, val stamp: Long)

@Composable
fun CameraScreen(vm: CameraViewModel) {
    val colors = PotatoTheme.colors
    val uiRotation = LocalUiRotation.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val controller = vm.controller
    val profile = vm.profile
    val camState = controller?.state?.collectAsState()?.value ?: CameraController.State.Closed
    val settings by vm.settings.collectAsState()

    var activeControl by remember { mutableStateOf<ActiveControl?>(null) }
    var lastBottomDrawerControl by remember { mutableStateOf<ActiveControl?>(null) }
    LaunchedEffect(activeControl) {
        if (activeControl != null && activeControl != ActiveControl.FILTER_GRID) {
            lastBottomDrawerControl = activeControl
        }
    }
    BackHandler(enabled = activeControl == ActiveControl.FILTER_GRID) {
        activeControl = null
    }
    BackHandler(enabled = vm.isCountingDown) {
        vm.cancelCountdown()
    }
    var showSettings by remember { mutableStateOf(false) }
    var locationStatusMessage by remember { mutableStateOf<String?>(null) }
    var hasRequestedAudioPermission by remember { mutableStateOf(false) }
    var showBlackout by remember { mutableStateOf(false) }
    var focusPoint by remember { mutableStateOf<FocusPoint?>(null) }
    var showCameraFacingBadge by remember { mutableStateOf(false) }

    val audioPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        vm.onAudioPermissionResult(granted)
        if (!granted) {
            vm.message = "Microphone denied — Live Photos will record silently"
        }
    }

    fun applyCaptureMode(mode: CaptureMode, closeDrawer: Boolean) {
        vm.selectCaptureMode(mode)
        if (closeDrawer) {
            activeControl = null
        }
        if (mode == CaptureMode.LIVE_PHOTO && !vm.hasAudioPermission() && !hasRequestedAudioPermission) {
            hasRequestedAudioPermission = true
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // Brief subtle badge ("FRONT" / "BACK") after a camera flip
    LaunchedEffect(vm.cameraSwitchToken) {
        if (vm.cameraSwitchToken > 0) {
            showCameraFacingBadge = true
            delay(700)
            showCameraFacingBadge = false
        }
    }

    // Countdown pop animation + second tick haptics
    val countdownScale = remember { Animatable(1f) }
    LaunchedEffect(vm.countdownRemaining) {
        val rem = vm.countdownRemaining
        if (rem > 0) {
            activeControl = null
            view.performHapticFeedback(
                if (rem == 1) HapticFeedbackConstants.KEYBOARD_TAP
                else HapticFeedbackConstants.CLOCK_TICK
            )
            countdownScale.snapTo(1.24f)
            countdownScale.animateTo(1f, tween(260))
        }
    }

    val locationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) {
            locationStatusMessage = null
            vm.updateSaveLocation(true)
        } else {
            vm.updateSaveLocation(false)
            locationStatusMessage = "Location permission denied — GPS tagging is off."
        }
    }

    // Brief 85 ms viewfinder blackout when the shutter fires
    LaunchedEffect(vm.shotCounter) {
        if (vm.shotCounter > 0) {
            showBlackout = true
            delay(85)
            showBlackout = false
        }
    }

    // Fade out focus reticle after 1.3 s
    val focusAlpha = remember { Animatable(0f) }
    val focusScale = remember { Animatable(1.25f) }
    LaunchedEffect(focusPoint) {
        if (focusPoint != null) {
            focusScale.snapTo(1.28f)
            focusAlpha.snapTo(1f)
            focusScale.animateTo(1f, tween(170))
            delay(1100)
            focusAlpha.animateTo(0f, tween(280))
        }
    }

    // Warm "chemical developing" fade when a newly rendered photo lands in the bottom-left thumbnail
    val developOverlayAlpha = remember { Animatable(0f) }
    LaunchedEffect(vm.developedCounter) {
        if (vm.developedCounter > 0) {
            developOverlayAlpha.snapTo(0.85f)
            developOverlayAlpha.animateTo(0f, tween(1100))
        }
    }

    var glViewRef by remember { mutableStateOf<GLSurfaceView?>(null) }
    var rendererRef by remember { mutableStateOf<FilmPreviewRenderer?>(null) }
    var surfaceTextureRef by remember { mutableStateOf<android.graphics.SurfaceTexture?>(null) }

    val previewLut = vm.currentPreviewLut
    LaunchedEffect(previewLut, rendererRef) {
        if (previewLut != null) {
            rendererRef?.setFilmLut(previewLut)
        }
    }

    val isLandscapeStreak = abs(uiRotation) > 45f
    LaunchedEffect(vm.lensFilterType, vm.lensFilterStrength, isLandscapeStreak, rendererRef) {
        rendererRef?.setLensFilter(
            typeId = vm.lensFilterType.id,
            grade = vm.lensFilterType.effectiveStrength(vm.lensFilterStrength),
            isLandscapeDevice = isLandscapeStreak,
        )
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    vm.onResumeCamera()
                    glViewRef?.onResume()
                }
                Lifecycle.Event.ON_PAUSE -> {
                    surfaceTextureRef = null
                    rendererRef?.cancelCameraSwitch(vm.cameraSwitchToken)
                    vm.onStop()
                    glViewRef?.onPause()
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            val rendererToRelease = rendererRef
            val glView = glViewRef
            surfaceTextureRef = null
            vm.attachPreviewRenderer(null)
            vm.onStop()
            if (glView != null && rendererToRelease != null) {
                runCatching { glView.queueEvent { rendererToRelease.release() } }
            }
            glView?.onPause()
        }
    }

    val sourceAspect = when (camState) {
        is CameraController.State.Ready -> 1f / camState.previewSize.aspect()
        else -> 3f / 4f
    }
    val animatedAspect by animateFloatAsState(
        targetValue = vm.aspectRatio.portraitAspect,
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "viewfinderAspect",
    )
    val density = LocalDensity.current
    val bottomDeckLift = bottomDeckLiftDp(LocalConfiguration.current.screenHeightDp.toFloat()).dp
    val cornerRadiusPx = with(density) { VIEWFINDER_CORNER_RADIUS_DP.dp.toPx() }
    val bgArgb = colors.background.toArgb()

    LaunchedEffect(rendererRef, animatedAspect) {
        rendererRef?.setTargetAspect(animatedAspect)
    }
    LaunchedEffect(rendererRef, sourceAspect) {
        rendererRef?.setSourceAspect(sourceAspect)
    }
    LaunchedEffect(rendererRef, bgArgb, cornerRadiusPx) {
        rendererRef?.setBackdropStyle(bgArgb, cornerRadiusPx)
    }
    LaunchedEffect(camState, vm.cameraSwitchToken, vm.profile?.cameraId, rendererRef) {
        val token = vm.cameraSwitchToken
        if (token > 0 && vm.isSwitchingCamera) {
            when (camState) {
                is CameraController.State.Ready -> {
                    if (camState.cameraId == vm.profile?.cameraId) {
                        rendererRef?.onNewCameraSessionReady(token)
                    }
                }
                is CameraController.State.Error -> {
                    rendererRef?.cancelCameraSwitch(token)
                }
                else -> {}
            }
        }
    }

    val currentZoom by rememberUpdatedState(vm.zoom)
    val currentActiveControl by rememberUpdatedState(activeControl)
    val currentRatio by rememberUpdatedState(vm.aspectRatio)
    val currentSourceAspect by rememberUpdatedState(sourceAspect)
    val currentIsSwitching by rememberUpdatedState(vm.isSwitchingCamera)
    val currentTriggerCameraSwitch by rememberUpdatedState { direction: Int ->
        if (vm.canSwitchCamera && !vm.shutterBusy && !vm.isSwitchingCamera && !vm.isCountingDown) {
            activeControl = null
            focusPoint = null
            val token = vm.switchCamera()
            if (token != null) {
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                rendererRef?.beginCameraSwitch(token, flipDirection = direction.toFloat())
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .statusBarsPadding()
            .navigationBarsPadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // 1. Top bar: Flash on top-left, Settings on top-right
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (profile?.flashAvailable == true) {
                IconButton(
                    onClick = {
                        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        vm.cycleFlashMode()
                    },
                ) {
                    FlashModeIcon(
                        mode = vm.flashMode,
                        modifier = Modifier.graphicsLayer { rotationZ = uiRotation },
                    )
                }
            } else {
                Spacer(Modifier.size(48.dp))
            }

            IconButton(onClick = {
                vm.cancelCountdown()
                showSettings = true
            }) {
                Icon(
                    imageVector = Icons.Outlined.Settings,
                    contentDescription = "Settings",
                    tint = colors.onBackground,
                    modifier = Modifier.graphicsLayer { rotationZ = uiRotation },
                )
            }
        }

        // 2. Middle: Live View (real-time 48^3 LUT + halation + vignette + grain + grid + tap-to-focus)
        //    GLSurfaceView stays constant-sized while OpenGL renders the smoothly animated aspect frame
        //    so ratio transitions have zero SurfaceView resize flicker.
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(LIVE_VIEW_WIDTH_FRACTION),
            contentAlignment = Alignment.Center,
        ) {
            AndroidView(
                factory = { ctx ->
                    GLSurfaceView(ctx).apply {
                        setEGLContextClientVersion(3)
                        setEGLConfigChooser(RecordableEglConfigChooser())
                        val renderer = FilmPreviewRenderer(
                            onSurfaceTexture = { st ->
                                surfaceTextureRef = st
                                vm.onSurfaceTexture(st)
                            },
                            requestRender = { runCatching { requestRender() } },
                            onCameraSwitchFinished = { token -> vm.onCameraSwitchAnimationFinished(token) },
                        )
                        renderer.setTargetAspect(vm.aspectRatio.portraitAspect)
                        renderer.setSourceAspect(sourceAspect)
                        renderer.setBackdropStyle(bgArgb, cornerRadiusPx)
                        renderer.setLensFilter(
                            typeId = vm.lensFilterType.id,
                            grade = vm.lensFilterType.effectiveStrength(vm.lensFilterStrength),
                            isLandscapeDevice = abs(uiRotation) > 45f,
                        )
                        setRenderer(renderer)
                        renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                        vm.currentPreviewLut?.let { renderer.setFilmLut(it) }
                        vm.attachPreviewRenderer(renderer)
                        rendererRef = renderer
                        glViewRef = this
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )

            val (frameW, frameH) = fitAspectRect(
                maxW = constraints.maxWidth.toFloat(),
                maxH = constraints.maxHeight.toFloat(),
                aspect = animatedAspect,
            )
            val frameWidthDp = with(density) { frameW.toDp() }
            val frameHeightDp = with(density) { frameH.toDp() }

            val swipeSwitchThresholdPx = with(density) { SWIPE_CAMERA_SWITCH_DP.dp.toPx() }

            Box(
                modifier = Modifier
                    .size(width = frameWidthDp, height = frameHeightDp)
                    .clip(RoundedCornerShape(VIEWFINDER_CORNER_RADIUS_DP.dp))
                    .pointerInput(profile, vm.canSwitchCamera) {
                        val touchSlopSq = viewConfiguration.touchSlop * viewConfiguration.touchSlop
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val startPos = down.position
                            var maxPointers = 1
                            var movedPastSlop = false
                            var didZoom = false
                            var didSwipeSwitch = false

                            while (true) {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.size > maxPointers) maxPointers = pressed.size
                                if (pressed.isEmpty()) break

                                if (pressed.size >= 2) {
                                    if (currentActiveControl != ActiveControl.FILTER_GRID && profile != null) {
                                        val gestureZoom = event.calculateZoom()
                                        if (abs(gestureZoom - 1f) > 0.004f) {
                                            didZoom = true
                                            val next = (currentZoom * gestureZoom).coerceIn(profile.zoomMin, profile.zoomMax)
                                            vm.updateZoom(next)
                                        }
                                    }
                                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                                } else if (maxPointers == 1 && !didSwipeSwitch) {
                                    val change = pressed.first()
                                    val dx = change.position.x - startPos.x
                                    val dy = change.position.y - startPos.y
                                    if (!movedPastSlop && (dx * dx + dy * dy) > touchSlopSq) {
                                        movedPastSlop = true
                                    }
                                    val swipeDir = if (currentActiveControl != ActiveControl.FILTER_GRID) {
                                        verticalCameraSwitchDirection(dx, dy, swipeSwitchThresholdPx)
                                    } else {
                                        0
                                    }
                                    if (swipeDir != 0) {
                                        didSwipeSwitch = true
                                        change.consume()
                                        currentTriggerCameraSwitch(swipeDir)
                                    }
                                }
                            }

                            if (maxPointers == 1 && !movedPastSlop && !didZoom && !didSwipeSwitch) {
                                if (currentActiveControl != null) {
                                    activeControl = null
                                } else if (!currentIsSwitching && size.width > 0 && size.height > 0) {
                                    val nx = (startPos.x / size.width).coerceIn(0f, 1f)
                                    val ny = (startPos.y / size.height).coerceIn(0f, 1f)
                                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    focusPoint = FocusPoint(nx, ny, System.currentTimeMillis())
                                    val (srcX, srcY) = mapViewfinderTapToSource(
                                        normX = nx,
                                        normY = ny,
                                        viewAspect = currentRatio.portraitAspect,
                                        sourceAspect = currentSourceAspect,
                                    )
                                    vm.focusAt(srcX, srcY)
                                }
                            }
                        }
                    },
            ) {
                // Translucent Exposure 1 ghost overlay for aligning Exposure 2 live in the viewfinder
                val ghostBmp = vm.pendingGhostBitmap
                if (vm.hasPendingFirstExposure && ghostBmp != null) {
                    val ghostRot = vm.pendingGhostRotationDeg
                    val swapped = abs(ghostRot) in 45f..135f
                    val imgW = if (swapped) frameHeightDp else frameWidthDp
                    val imgH = if (swapped) frameWidthDp else frameHeightDp
                    Image(
                        bitmap = ghostBmp.asImageBitmap(),
                        contentDescription = "First exposure alignment ghost",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .requiredSize(width = imgW, height = imgH)
                            .graphicsLayer {
                                rotationZ = ghostRot
                                alpha = 0.42f
                            },
                    )
                }

                // Optional 3x3 Rule-of-Thirds composition grid (always translucent white/cream over live preview)
                if (settings.showGrid) {
                    val gridColor = colors.viewfinderGrid
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val stroke = 1.dp.toPx()
                        val w3 = size.width / 3f
                        val h3 = size.height / 3f
                        drawLine(gridColor, Offset(w3, 0f), Offset(w3, size.height), stroke)
                        drawLine(gridColor, Offset(w3 * 2f, 0f), Offset(w3 * 2f, size.height), stroke)
                        drawLine(gridColor, Offset(0f, h3), Offset(size.width, h3), stroke)
                        drawLine(gridColor, Offset(0f, h3 * 2f), Offset(size.width, h3 * 2f), stroke)
                    }
                }

                // Rangefinder Tap-to-Focus & Meter corner bracket reticle
                val fp = focusPoint
                if (fp != null && focusAlpha.value > 0.02f) {
                    val reticleColor = colors.viewfinderReticle
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val cx = fp.normX * size.width
                        val cy = fp.normY * size.height
                        val half = 24.dp.toPx() * focusScale.value
                        val corner = 8.dp.toPx()
                        val stroke = 1.6.dp.toPx()
                        val c = reticleColor.copy(alpha = focusAlpha.value)

                        val l = cx - half
                        val r = cx + half
                        val t = cy - half
                        val b = cy + half
                        // 4 analog corner brackets
                        drawLine(c, Offset(l, t), Offset(l + corner, t), stroke)
                        drawLine(c, Offset(l, t), Offset(l, t + corner), stroke)
                        drawLine(c, Offset(r, t), Offset(r - corner, t), stroke)
                        drawLine(c, Offset(r, t), Offset(r, t + corner), stroke)
                        drawLine(c, Offset(l, b), Offset(l + corner, b), stroke)
                        drawLine(c, Offset(l, b), Offset(l, b - corner), stroke)
                        drawLine(c, Offset(r, b), Offset(r - corner, b), stroke)
                        drawLine(c, Offset(r, b), Offset(r, b - corner), stroke)
                        drawCircle(c, radius = 2.dp.toPx(), center = Offset(cx, cy))
                    }
                }

                // Mechanical shutter blackout flash
                val blackoutAlpha by animateFloatAsState(
                    targetValue = if (showBlackout) 1f else 0f,
                    animationSpec = tween(durationMillis = if (showBlackout) 30 else 110),
                    label = "blackout",
                )
                if (blackoutAlpha > 0.01f) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = blackoutAlpha))
                    )
                }

                if (camState is CameraController.State.Error) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(colors.background.copy(alpha = 0.88f))
                            .padding(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(text = camState.message, color = colors.danger, fontSize = 14.sp)
                    }
                } else if (vm.isInitialized && (profile == null || vm.films.isEmpty())) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(colors.background.copy(alpha = 0.88f))
                            .padding(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (profile == null) {
                                "No compatible camera found on this device."
                            } else {
                                "Film catalog unavailable. Please restart the app."
                            },
                            color = colors.danger,
                            fontSize = 14.sp,
                        )
                    }
                }

                // Brief frosted FRONT / BACK badge when switching cameras
                androidx.compose.animation.AnimatedVisibility(
                    visible = showCameraFacingBadge &&
                        !vm.hasPendingFirstExposure &&
                        activeControl != ActiveControl.FILTER_GRID,
                    enter = fadeIn(tween(140)),
                    exit = fadeOut(tween(240)),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 12.dp),
                ) {
                    val badgeShape = RoundedCornerShape(14.dp)
                    Box(
                        modifier = Modifier
                            .rotateInPlaceWithBounds(uiRotation)
                            .clip(badgeShape)
                            .background(Color.Black.copy(alpha = 0.52f))
                            .border(1.dp, Color.White.copy(alpha = 0.22f), badgeShape)
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                    ) {
                        Text(
                            text = if (vm.isFrontCamera) "FRONT" else "BACK",
                            color = Color(0xFFF7F4EE),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            letterSpacing = 1.2.sp,
                        )
                    }
                }

                // Centered self-timer countdown badge inside the live viewfinder
                if (vm.countdownRemaining > 0) {
                    val badgeShape = RoundedCornerShape(48.dp)
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .graphicsLayer {
                                rotationZ = uiRotation
                                scaleX = countdownScale.value
                                scaleY = countdownScale.value
                            }
                            .size(96.dp)
                            .clip(badgeShape)
                            .background(Color.Black.copy(alpha = 0.50f))
                            .border(1.5.dp, colors.accent.copy(alpha = 0.82f), badgeShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = vm.countdownRemaining.toString(),
                            color = Color(0xFFF7F4EE),
                            fontSize = 48.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }

                // Frosted LIVE indicator pill at top of viewfinder while capturing the 1.5 s post-shutter tail
                if (vm.isRecordingLivePhoto && activeControl != ActiveControl.FILTER_GRID) {
                    val livePillShape = RoundedCornerShape(14.dp)
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 10.dp)
                            .rotateInPlaceWithBounds(uiRotation)
                            .clip(livePillShape)
                            .background(Color.Black.copy(alpha = 0.62f))
                            .border(1.dp, colors.accent.copy(alpha = 0.80f), livePillShape)
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(colors.accent),
                        )
                        Text(
                            text = "LIVE",
                            color = colors.accent,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            letterSpacing = 1.sp,
                        )
                    }
                }

                // Frosted 1/2 Double Exposure pill + quick discard/retake button at top of viewfinder
                if (vm.hasPendingFirstExposure && activeControl != ActiveControl.FILTER_GRID) {
                    val pillShape = RoundedCornerShape(16.dp)
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 10.dp)
                            .rotateInPlaceWithBounds(uiRotation)
                            .clip(pillShape)
                            .background(Color.Black.copy(alpha = 0.62f))
                            .border(1.dp, colors.accent.copy(alpha = 0.72f), pillShape)
                            .padding(start = 11.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "1 / 2 · DOUBLE EXP",
                            color = colors.accent,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            letterSpacing = 0.6.sp,
                        )
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(Color.White.copy(alpha = 0.14f))
                                .semantics {
                                    contentDescription = "Discard first double exposure"
                                    role = Role.Button
                                }
                                .clickable {
                                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                    vm.discardPendingDoubleExposure()
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Canvas(modifier = Modifier.size(9.dp)) {
                                val stroke = 1.6.dp.toPx()
                                val c = Color(0xFFF3EFE8)
                                drawLine(c, Offset(0f, 0f), Offset(size.width, size.height), stroke, StrokeCap.Round)
                                drawLine(c, Offset(size.width, 0f), Offset(0f, size.height), stroke, StrokeCap.Round)
                            }
                        }
                    }
                }

                // Half-transparent 3×3 filter grid over the live view (opened by tapping the Filter box)
                androidx.compose.animation.AnimatedVisibility(
                    visible = activeControl == ActiveControl.FILTER_GRID,
                    enter = fadeIn(tween(150)),
                    exit = fadeOut(tween(140)),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    FilmGridOverlay(
                        films = vm.films,
                        selectedFilmId = vm.selectedFilm?.id.orEmpty(),
                        onSelect = { film ->
                            vm.selectFilm(film)
                            activeControl = null
                        },
                        onDismiss = { activeControl = null },
                    )
                }
            }

            vm.message?.let { msg ->
                LaunchedEffect(msg) {
                    delay(3500)
                    vm.message = null
                }
                val toastShape = RoundedCornerShape(8.dp)
                val toastTopPadding = if (vm.hasPendingFirstExposure && activeControl != ActiveControl.FILTER_GRID) {
                    54.dp
                } else {
                    12.dp
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = toastTopPadding, start = 12.dp, end = 12.dp)
                        .clip(toastShape)
                        .background(colors.elevatedSurface.copy(alpha = 0.94f))
                        .border(1.dp, colors.muted.copy(alpha = 0.22f), toastShape)
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Text(text = msg, color = colors.danger, fontSize = 12.sp)
                }
            }

            // 3. Active adjustment wheel / strip — floats as an overlay at the bottom
            //    of the viewfinder area so the live view never shifts or resizes when opened.
            androidx.compose.animation.AnimatedVisibility(
                visible = activeControl != null && activeControl != ActiveControl.FILTER_GRID,
                enter = fadeIn(tween(140)),
                exit = fadeOut(tween(140)),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth(),
            ) {
                val drawerShape = RoundedCornerShape(14.dp)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp)
                        .clip(drawerShape)
                        .background(colors.overlayScrim)
                        .border(1.dp, colors.overlayBorder, drawerShape)
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    val drawerControl = activeControl?.takeIf { it != ActiveControl.FILTER_GRID }
                        ?: lastBottomDrawerControl
                    when (drawerControl) {
                        ActiveControl.MODE -> {
                            ModePickerStrip(
                                modes = CaptureMode.entries,
                                selectedMode = vm.captureMode,
                                onSelect = { mode -> applyCaptureMode(mode, closeDrawer = true) },
                                onScrubSelect = { mode -> applyCaptureMode(mode, closeDrawer = false) },
                            )
                        }
                        ActiveControl.FILTER_STRIP -> {
                            FilmPickerStrip(
                                films = vm.films,
                                selectedFilmId = vm.selectedFilm?.id.orEmpty(),
                                onSelect = { vm.selectFilm(it) },
                            )
                        }
                        ActiveControl.TIMER -> {
                            RulerWheel(
                                value = vm.timerSeconds.toFloat(),
                                min = 0f,
                                max = CameraViewModel.MAX_TIMER_SECONDS.toFloat(),
                                step = 1f,
                                defaultValue = 0f,
                                majorEvery = 5,
                                onValueChange = { vm.updateTimerSeconds(it.roundToInt()) },
                                formatValue = { v -> formatTimer(v.roundToInt()) },
                                modifier = Modifier.padding(horizontal = 16.dp),
                            )
                        }
                        ActiveControl.EV -> {
                            if (profile != null && profile.aeCompensationMax > profile.aeCompensationMin) {
                                RulerWheel(
                                    value = vm.ev,
                                    min = profile.evMin,
                                    max = profile.evMax,
                                    step = profile.evUiStep,
                                    defaultValue = 0f,
                                    onValueChange = { vm.updateEv(it) },
                                    formatValue = { v -> formatEv(v) },
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                )
                            } else {
                                Text("EV control not supported on this device", color = colors.muted, fontSize = 12.sp)
                            }
                        }
                        ActiveControl.ZOOM -> {
                            if (profile != null && profile.zoomMax > profile.zoomMin) {
                                RulerWheel(
                                    value = vm.zoom,
                                    min = profile.zoomMin,
                                    max = profile.zoomMax,
                                    logarithmic = true,
                                    defaultValue = 1f,
                                    onValueChange = { vm.updateZoom(it) },
                                    formatValue = { v -> "%.1f×".format(v) },
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                )
                            } else {
                                Text("Zoom control not supported on this device", color = colors.muted, fontSize = 12.sp)
                            }
                        }
                        ActiveControl.RATIO -> {
                            RatioPickerStrip(
                                ratios = PhotoRatio.entries,
                                selectedRatio = vm.aspectRatio,
                                onSelect = { vm.selectAspectRatio(it) },
                            )
                        }
                        ActiveControl.LENS_FILTER -> {
                            LensFilterPickerStrip(
                                types = LensFilterType.entries,
                                selectedType = vm.lensFilterType,
                                selectedStrength = vm.lensFilterStrength,
                                onSelectType = { vm.selectLensFilterType(it) },
                                onSelectStrength = { vm.selectLensFilterStrength(it) },
                                onCycleStrength = { vm.cycleLensFilterStrength() },
                            )
                        }
                        ActiveControl.FILTER_GRID, null -> {}
                    }
                }
            }
        }

        // 4. Controls above shutter: Mode | Timer | EV | Zoom | Ratio (Filter at bottom-right)
        val activeFilm = vm.selectedFilm
        val modeScale = remember {
            RulerScale(
                min = 0f,
                max = CaptureMode.entries.lastIndex.toFloat(),
                step = 1f,
                defaultValue = CaptureMode.DEFAULT.ordinal.toFloat(),
            )
        }
        val timerScale = remember {
            RulerScale(
                min = 0f,
                max = CameraViewModel.MAX_TIMER_SECONDS.toFloat(),
                step = 1f,
                defaultValue = 0f,
            )
        }
        val evScale = remember(profile) {
            if (profile != null && profile.aeCompensationMax > profile.aeCompensationMin) {
                RulerScale(
                    min = profile.evMin,
                    max = profile.evMax,
                    step = profile.evUiStep,
                    defaultValue = 0f,
                )
            } else {
                RulerScale(min = 0f, max = 0f)
            }
        }
        val zoomScale = remember(profile) {
            if (profile != null && profile.zoomMax > profile.zoomMin) {
                RulerScale(
                    min = profile.zoomMin,
                    max = profile.zoomMax,
                    logarithmic = true,
                    defaultValue = 1f,
                )
            } else {
                RulerScale(min = 1f, max = 1f)
            }
        }
        val ratioScale = remember {
            RulerScale(
                min = 0f,
                max = PhotoRatio.entries.lastIndex.toFloat(),
                step = 1f,
                defaultValue = PhotoRatio.DEFAULT.ordinal.toFloat(),
            )
        }
        val lensFilterScale = remember {
            RulerScale(
                min = 0f,
                max = LensFilterType.entries.lastIndex.toFloat(),
                step = 1f,
                defaultValue = LensFilterType.DEFAULT.ordinal.toFloat(),
            )
        }
        val modeValue = if (vm.hasPendingFirstExposure) "1/2" else vm.captureMode.shortLabel
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ControlPill(
                contentDescription = "Capture mode ${vm.captureMode.label}",
                icon = { tint ->
                    CaptureModeIcon(
                        mode = vm.captureMode,
                        tint = tint,
                        active = !vm.captureMode.isDefault,
                    )
                },
                value = modeValue,
                selected = activeControl == ActiveControl.MODE,
                highlighted = !vm.captureMode.isDefault,
                uiRotationDegrees = uiRotation,
                scrubScale = modeScale,
                scrubValue = vm.captureMode.ordinal.toFloat(),
                scrubFullRangeDp = MODE_SCRUB_STEP_DP * CaptureMode.entries.lastIndex,
                invertScrubDirection = true,
                onScrubStart = { activeControl = ActiveControl.MODE },
                onScrubValueChange = { rawIdx ->
                    val idx = CaptureMode.clampedIndex(rawIdx, CaptureMode.entries.size)
                    applyCaptureMode(CaptureMode.entries[idx], closeDrawer = false)
                },
                onScrubEnd = { activeControl = null },
                onDoubleClick = {
                    val changed = !vm.captureMode.isDefault
                    view.performHapticFeedback(
                        if (changed) HapticFeedbackConstants.LONG_PRESS
                        else HapticFeedbackConstants.KEYBOARD_TAP
                    )
                    applyCaptureMode(CaptureMode.DEFAULT, closeDrawer = true)
                },
                modifier = Modifier.weight(1f),
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    activeControl = if (activeControl == ActiveControl.MODE) null else ActiveControl.MODE
                },
            )
            ControlPill(
                contentDescription = "Self-timer ${formatTimer(vm.timerSeconds)}",
                icon = { tint -> TimerIcon(tint = tint) },
                value = formatTimer(vm.timerSeconds),
                selected = activeControl == ActiveControl.TIMER,
                highlighted = vm.timerSeconds > 0,
                uiRotationDegrees = uiRotation,
                scrubScale = timerScale,
                scrubValue = vm.timerSeconds.toFloat(),
                onScrubStart = {
                    vm.cancelCountdown()
                    activeControl = ActiveControl.TIMER
                },
                onScrubValueChange = { vm.updateTimerSeconds(it.roundToInt()) },
                onScrubEnd = { activeControl = null },
                onDoubleClick = {
                    vm.cancelCountdown()
                    val changed = vm.timerSeconds > 0
                    view.performHapticFeedback(
                        if (changed) HapticFeedbackConstants.LONG_PRESS
                        else HapticFeedbackConstants.KEYBOARD_TAP
                    )
                    vm.updateTimerSeconds(0)
                    activeControl = null
                },
                modifier = Modifier.weight(1f),
                onClick = {
                    vm.cancelCountdown()
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    activeControl = if (activeControl == ActiveControl.TIMER) null else ActiveControl.TIMER
                },
            )
            ControlPill(
                contentDescription = "Exposure compensation ${formatEv(vm.ev)}",
                icon = { tint -> ExposureIcon(tint = tint) },
                value = formatEv(vm.ev),
                selected = activeControl == ActiveControl.EV,
                highlighted = abs(vm.ev) > 0.05f,
                uiRotationDegrees = uiRotation,
                scrubScale = evScale,
                scrubValue = vm.ev,
                onScrubStart = { activeControl = ActiveControl.EV },
                onScrubValueChange = { vm.updateEv(it) },
                onScrubEnd = { activeControl = null },
                onDoubleClick = {
                    if (evScale.isValid) {
                        val changed = abs(vm.ev) > 0.05f
                        view.performHapticFeedback(
                            if (changed) HapticFeedbackConstants.LONG_PRESS
                            else HapticFeedbackConstants.KEYBOARD_TAP
                        )
                        vm.updateEv(0f)
                    } else {
                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    }
                    activeControl = null
                },
                modifier = Modifier.weight(1f),
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    activeControl = if (activeControl == ActiveControl.EV) null else ActiveControl.EV
                },
            )
            ControlPill(
                contentDescription = "Zoom ${"%.1f".format(vm.zoom)}x",
                icon = { tint -> ZoomIcon(tint = tint) },
                value = "%.1f×".format(vm.zoom),
                selected = activeControl == ActiveControl.ZOOM,
                highlighted = abs(vm.zoom - 1f) > 0.05f,
                uiRotationDegrees = uiRotation,
                scrubScale = zoomScale,
                scrubValue = vm.zoom,
                onScrubStart = { activeControl = ActiveControl.ZOOM },
                onScrubValueChange = { vm.updateZoom(it) },
                onScrubEnd = { activeControl = null },
                onDoubleClick = {
                    if (zoomScale.isValid) {
                        val targetZoom = 1f.coerceIn(zoomScale.safeMin, zoomScale.safeMax)
                        val changed = abs(vm.zoom - targetZoom) > 0.05f
                        view.performHapticFeedback(
                            if (changed) HapticFeedbackConstants.LONG_PRESS
                            else HapticFeedbackConstants.KEYBOARD_TAP
                        )
                        vm.updateZoom(targetZoom)
                    } else {
                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    }
                    activeControl = null
                },
                modifier = Modifier.weight(1f),
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    activeControl = if (activeControl == ActiveControl.ZOOM) null else ActiveControl.ZOOM
                },
            )
            ControlPill(
                contentDescription = "Aspect ratio ${vm.aspectRatio.label}",
                icon = { tint ->
                    AspectRatioIcon(
                        ratio = vm.aspectRatio,
                        tint = tint,
                        filled = activeControl == ActiveControl.RATIO || !vm.aspectRatio.isDefault,
                    )
                },
                value = vm.aspectRatio.label,
                selected = activeControl == ActiveControl.RATIO,
                highlighted = !vm.aspectRatio.isDefault,
                uiRotationDegrees = uiRotation,
                scrubScale = ratioScale,
                scrubValue = vm.aspectRatio.ordinal.toFloat(),
                scrubFullRangeDp = RATIO_SCRUB_STEP_DP * PhotoRatio.entries.lastIndex,
                invertScrubDirection = true,
                onScrubStart = { activeControl = ActiveControl.RATIO },
                onScrubValueChange = { rawIdx ->
                    val idx = clampedRatioIndex(rawIdx, PhotoRatio.entries.size)
                    vm.previewAspectRatio(PhotoRatio.entries[idx])
                },
                onScrubEnd = {
                    vm.commitAspectRatio()
                    activeControl = null
                },
                onDoubleClick = {
                    val changed = !vm.aspectRatio.isDefault
                    view.performHapticFeedback(
                        if (changed) HapticFeedbackConstants.LONG_PRESS
                        else HapticFeedbackConstants.KEYBOARD_TAP
                    )
                    vm.selectAspectRatio(PhotoRatio.DEFAULT)
                    activeControl = null
                },
                modifier = Modifier.weight(1f),
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    activeControl = if (activeControl == ActiveControl.RATIO) null else ActiveControl.RATIO
                },
            )
            ControlPill(
                contentDescription = "Lens filter ${vm.lensFilterType.fullTag(vm.lensFilterStrength) ?: "Off"}",
                icon = { tint ->
                    LensFilterGlyph(
                        type = vm.lensFilterType,
                        tint = tint,
                        active = activeControl == ActiveControl.LENS_FILTER || vm.lensFilterType.isActive,
                    )
                },
                value = vm.lensFilterType.pillReadout(vm.lensFilterStrength),
                selected = activeControl == ActiveControl.LENS_FILTER,
                highlighted = vm.lensFilterType.isActive,
                uiRotationDegrees = uiRotation,
                scrubScale = lensFilterScale,
                scrubValue = vm.lensFilterType.ordinal.toFloat(),
                scrubFullRangeDp = LENS_FILTER_SCRUB_STEP_DP * LensFilterType.entries.lastIndex,
                invertScrubDirection = true,
                onScrubStart = { activeControl = ActiveControl.LENS_FILTER },
                onScrubValueChange = { rawIdx ->
                    val idx = LensFilterType.clampedIndex(rawIdx, LensFilterType.entries.size)
                    vm.previewLensFilterType(LensFilterType.entries[idx])
                },
                onScrubEnd = {
                    vm.commitLensFilter()
                    activeControl = null
                },
                onDoubleClick = {
                    val changed = vm.lensFilterType.isActive
                    view.performHapticFeedback(
                        if (changed) HapticFeedbackConstants.LONG_PRESS
                        else HapticFeedbackConstants.KEYBOARD_TAP
                    )
                    vm.resetLensFilter()
                    activeControl = null
                },
                modifier = Modifier.weight(1f),
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    activeControl = if (activeControl == ActiveControl.LENS_FILTER) null else ActiveControl.LENS_FILTER
                },
            )
        }

        Spacer(Modifier.height(6.dp))

        // 5. Bottom bar: Gallery (50×50) bottom-left, Shutter bottom-middle, Loaded Film Box (75×50, 6:4) bottom-right
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 22.dp, vertical = 14.dp),
        ) {
            GalleryButton(
                thumbnail = vm.lastThumbnail,
                developingAlpha = developOverlayAlpha.value,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .graphicsLayer { rotationZ = uiRotation },
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    vm.openGallery()
                },
            )

            ShutterButton(
                busy = vm.shutterBusy,
                countingDown = vm.isCountingDown,
                doubleExpHalf = vm.hasPendingFirstExposure,
                recordingLive = vm.isRecordingLivePhoto,
                liveProgress = vm.livePhotoProgress,
                enabled = camState is CameraController.State.Ready &&
                    vm.selectedFilm != null &&
                    (!vm.shutterBusy || vm.isCountingDown),
                modifier = Modifier.align(Alignment.Center),
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    vm.onShutterPressed()
                },
            )

            FilterBoxButton(
                filmId = activeFilm?.id ?: "portrait400",
                films = vm.films,
                selected = activeControl == ActiveControl.FILTER_GRID || activeControl == ActiveControl.FILTER_STRIP,
                uiRotationDegrees = uiRotation,
                modifier = Modifier.align(Alignment.CenterEnd),
                onScrubStart = { activeControl = ActiveControl.FILTER_STRIP },
                onScrubPreview = { vm.previewFilm(it) },
                onScrubEnd = {
                    vm.commitSelectedFilm()
                    activeControl = null
                },
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    activeControl = if (activeControl == ActiveControl.FILTER_GRID) null else ActiveControl.FILTER_GRID
                },
            )
        }

        if (bottomDeckLift > 0.dp) {
            Spacer(Modifier.height(bottomDeckLift))
        }
    }

    if (showSettings) {
        SettingsAndCapabilitySheet(
            settings = settings,
            onThemeModeChange = { vm.updateThemeMode(it) },
            onQualityChange = { vm.updateQuality(it) },
            onFlashEffectChange = { vm.updateFlashEffectEnabled(it) },
            onFlashEffectStrengthChange = { vm.updateFlashEffectStrength(it) },
            onShutterSoundChange = { vm.updateShutterSound(it) },
            onShutterSoundPresetSelect = { vm.updateShutterSoundPreset(it) },
            onDateStampEnabledChange = { vm.updateDateStampEnabled(it) },
            onShowGridChange = { vm.updateShowGrid(it) },
            onRememberCameraSettingsChange = { vm.updateRememberCameraSettings(it) },
            onSaveLocationChange = { wantEnabled ->
                if (!wantEnabled) {
                    locationStatusMessage = null
                    vm.updateSaveLocation(false)
                } else if (vm.locationHelper.hasPermission()) {
                    locationStatusMessage = null
                    vm.updateSaveLocation(true)
                } else {
                    locationLauncher.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION,
                        )
                    )
                }
            },
            locationStatusMessage = locationStatusMessage,
            profile = profile,
            cameraState = camState,
            coreVersion = vm.coreVersion,
            onDismiss = {
                locationStatusMessage = null
                showSettings = false
            },
        )
    }
}

@Composable
private fun ControlPill(
    contentDescription: String,
    icon: @Composable (tint: Color) -> Unit,
    value: String,
    selected: Boolean,
    highlighted: Boolean = false,
    uiRotationDegrees: Float = 0f,
    scrubScale: RulerScale? = null,
    scrubValue: Float = 0f,
    scrubFullRangeDp: Float = RULER_FULL_RANGE_DP,
    invertScrubDirection: Boolean = false,
    onScrubStart: (() -> Unit)? = null,
    onScrubValueChange: ((Float) -> Unit)? = null,
    onScrubEnd: (() -> Unit)? = null,
    onDoubleClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = PotatoTheme.colors
    val view = LocalView.current
    val shape = RoundedCornerShape(14.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val iconTint = if (selected || highlighted) colors.accent else colors.onBackground
    val valueTint = if (selected || highlighted) colors.accent else colors.muted

    val latestScale by rememberUpdatedState(scrubScale)
    val latestValue by rememberUpdatedState(scrubValue)
    val latestFullRangeDp by rememberUpdatedState(scrubFullRangeDp)
    val latestInvertScrub by rememberUpdatedState(invertScrubDirection)
    val latestOnClick by rememberUpdatedState(onClick)
    val latestOnDoubleClick by rememberUpdatedState(onDoubleClick)
    val latestOnScrubStart by rememberUpdatedState(onScrubStart)
    val latestOnScrubValueChange by rememberUpdatedState(onScrubValueChange)
    val latestOnScrubEnd by rememberUpdatedState(onScrubEnd)
    val latestRotation by rememberUpdatedState(uiRotationDegrees)

    // Outer Box fills the equal-width Row slot and centers the rotated pill; pointer input sits
    // outside rotateInPlaceWithBounds so hit-testing matches the rotated bounds while horizontal
    // drag deltas stay in screen-horizontal coordinates (parallel to RulerWheel even at ±90°).
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .semantics(mergeDescendants = true) {
                    this.contentDescription = contentDescription
                    role = Role.Button
                    onClick {
                        latestOnClick()
                        true
                    }
                }
                .pointerInput(Unit) {
                    var lastTapUpMs = 0L
                    awaitEachGesture {
                        val fullRangePx = latestFullRangeDp.dp.toPx().coerceAtLeast(1f)
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val downPos = down.position
                        val downUptimeMs = down.uptimeMillis
                        val slop = viewConfiguration.touchSlop
                        val pressOffset = if (abs(latestRotation) < 0.5f) {
                            downPos
                        } else {
                            Offset(size.width * 0.5f, size.height * 0.5f)
                        }
                        val press = PressInteraction.Press(pressOffset)
                        interactionSource.tryEmit(press)

                        var releasedCleanly = false
                        var scrubEngaged = false
                        try {
                            var liftedEarly = false
                            var tapValid = true
                            var tapUpMs = 0L
                            var canceled = false

                            val timedOut = withTimeoutOrNull(PILL_HOLD_ENGAGE_MS) {
                                while (true) {
                                    val ev = awaitPointerEvent(PointerEventPass.Main)
                                    val ch = ev.changes.firstOrNull { it.id == down.id }
                                    if (ch == null || ch.isConsumed) {
                                        canceled = true
                                        break
                                    }
                                    val offset = ch.position - downPos
                                    if (ch.changedToUpIgnoreConsumed()) {
                                        ch.consume()
                                        tapValid = offset.getDistance() <= slop
                                        tapUpMs = ch.uptimeMillis
                                        liftedEarly = true
                                        break
                                    }
                                    // Engage immediately if the user starts sliding horizontally past touch slop
                                    if (latestScale != null &&
                                        abs(offset.x) > slop &&
                                        abs(offset.x) >= abs(offset.y)
                                    ) {
                                        ch.consume()
                                        scrubEngaged = true
                                        break
                                    }
                                }
                                Unit
                            } == null

                            if (canceled) {
                                lastTapUpMs = 0L
                                return@awaitEachGesture
                            }
                            if (liftedEarly) {
                                releasedCleanly = true
                                if (tapValid) {
                                    val doubleClick = latestOnDoubleClick
                                    if (doubleClick != null && isDoubleTap(
                                            lastTapUpMs = lastTapUpMs,
                                            currentDownMs = downUptimeMs,
                                            minTimeMs = viewConfiguration.doubleTapMinTimeMillis,
                                            timeoutMs = viewConfiguration.doubleTapTimeoutMillis,
                                        )
                                    ) {
                                        lastTapUpMs = 0L
                                        doubleClick()
                                    } else {
                                        lastTapUpMs = tapUpMs
                                        latestOnClick()
                                    }
                                } else {
                                    lastTapUpMs = 0L
                                }
                                return@awaitEachGesture
                            }
                            if (timedOut && latestScale != null) {
                                scrubEngaged = true
                            }
                            if (!scrubEngaged) {
                                lastTapUpMs = 0L
                                while (true) {
                                    val ev = awaitPointerEvent(PointerEventPass.Main)
                                    val ch = ev.changes.firstOrNull { it.id == down.id }
                                    if (ch == null || !ch.pressed) {
                                        releasedCleanly = ch != null
                                        if (ch != null && (ch.position - downPos).getDistance() <= slop) {
                                            ch.consume()
                                            latestOnClick()
                                        }
                                        break
                                    }
                                }
                                return@awaitEachGesture
                            }

                            lastTapUpMs = 0L
                            val scale = latestScale ?: return@awaitEachGesture
                            var continuousNorm = scale.toNorm(latestValue)
                            var lastVal = latestValue
                            var lastHapticBucket = scale.hapticBucket(latestValue)

                            latestOnScrubStart?.invoke()
                            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)

                            while (true) {
                                val ev = awaitPointerEvent(PointerEventPass.Main)
                                val ch = ev.changes.firstOrNull { it.id == down.id }
                                if (ch == null || !ch.pressed) {
                                    releasedCleanly = ch != null
                                    ch?.consume()
                                    break
                                }
                                val dx = ch.position.x - ch.previousPosition.x
                                ch.consume()

                                if (scale.isValid && dx != 0f) {
                                    // RulerWheel dials (EV/Zoom): drag left increases value; direct chip strips (Ratio): drag right increases index
                                    val dir = if (latestInvertScrub) 1f else -1f
                                    continuousNorm = (continuousNorm + dir * dx / fullRangePx).coerceIn(0f, 1f)
                                    val next = scale.snap(scale.fromNorm(continuousNorm))
                                    val bucket = scale.hapticBucket(next)
                                    if (scale.crossedDefault(lastVal, next)) {
                                        lastHapticBucket = bucket
                                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                    } else if (bucket != lastHapticBucket) {
                                        lastHapticBucket = bucket
                                        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    }
                                    if (abs(next - lastVal) > 1e-4f) {
                                        lastVal = next
                                        latestOnScrubValueChange?.invoke(next)
                                    }
                                }
                            }
                        } finally {
                            interactionSource.tryEmit(
                                if (releasedCleanly) PressInteraction.Release(press)
                                else PressInteraction.Cancel(press)
                            )
                            if (scrubEngaged) {
                                latestOnScrubEnd?.invoke()
                            }
                        }
                    }
                }
                .rotateInPlaceWithBounds(uiRotationDegrees),
        ) {
            Column(
                modifier = Modifier
                    .widthIn(min = 50.dp)
                    .clip(shape)
                    .background(if (selected) colors.surface else Color.Transparent)
                    .then(
                        if (selected) {
                            Modifier.border(1.dp, colors.accent.copy(alpha = 0.75f), shape)
                        } else {
                            Modifier
                        }
                    )
                    .indication(interactionSource, LocalIndication.current)
                    .padding(horizontal = 4.dp, vertical = 5.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    modifier = Modifier.size(20.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    icon(iconTint)
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    text = value,
                    color = valueTint,
                    fontSize = 10.sp,
                    lineHeight = 12.sp,
                    fontWeight = if (selected || highlighted) FontWeight.SemiBold else FontWeight.Medium,
                    fontFamily = FontFamily.Monospace,
                    softWrap = false,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun ShutterButton(
    busy: Boolean,
    countingDown: Boolean,
    doubleExpHalf: Boolean = false,
    recordingLive: Boolean = false,
    liveProgress: Float = 0f,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PotatoTheme.colors
    val infinite = rememberInfiniteTransition(label = "winding")
    val angle by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart),
        label = "windingAngle",
    )

    val shutterLabel = when {
        recordingLive -> "Recording Live Photo"
        countingDown -> "Cancel self-timer countdown"
        busy -> "Developing exposure"
        doubleExpHalf -> "Take second exposure"
        else -> "Take photo"
    }
    Box(
        modifier = modifier
            .size(76.dp)
            .semantics {
                contentDescription = shutterLabel
                role = Role.Button
            }
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val ringStroke = 3.dp.toPx()
            when {
                recordingLive -> {
                    drawCircle(
                        color = colors.muted.copy(alpha = 0.30f),
                        style = Stroke(width = ringStroke),
                    )
                    drawArc(
                        color = colors.accent,
                        startAngle = -90f,
                        sweepAngle = (liveProgress.coerceIn(0f, 1f) * 360f).coerceAtLeast(12f),
                        useCenter = false,
                        style = Stroke(width = ringStroke, cap = StrokeCap.Round),
                    )
                    val innerRadius = (size.minDimension / 2f) - 10.dp.toPx()
                    drawCircle(color = colors.accent.copy(alpha = 0.90f), radius = innerRadius)
                }
                countingDown -> {
                    drawCircle(
                        color = colors.accent,
                        style = Stroke(width = ringStroke),
                    )
                    val stopSize = 24.dp.toPx()
                    val topLeft = Offset((size.width - stopSize) * 0.5f, (size.height - stopSize) * 0.5f)
                    drawRoundRect(
                        color = colors.danger,
                        topLeft = topLeft,
                        size = Size(stopSize, stopSize),
                        cornerRadius = CornerRadius(6.dp.toPx()),
                    )
                }
                busy -> {
                    drawCircle(
                        color = colors.muted.copy(alpha = 0.25f),
                        style = Stroke(width = ringStroke),
                    )
                    drawArc(
                        color = colors.accent,
                        startAngle = angle,
                        sweepAngle = 110f,
                        useCenter = false,
                        style = Stroke(width = ringStroke, cap = StrokeCap.Round),
                    )
                    val innerRadius = (size.minDimension / 2f) - 8.dp.toPx()
                    val innerFill = if (colors.isDark) colors.shutterDisc.copy(alpha = 0.35f) else colors.surface
                    drawCircle(color = innerFill, radius = innerRadius)
                    if (!colors.isDark) {
                        drawCircle(
                            color = colors.muted.copy(alpha = 0.20f),
                            radius = innerRadius,
                            style = Stroke(width = 1.dp.toPx()),
                        )
                    }
                }
                else -> {
                    if (doubleExpHalf) {
                        drawCircle(
                            color = colors.muted.copy(alpha = 0.35f),
                            style = Stroke(width = ringStroke),
                        )
                        drawArc(
                            color = colors.accent,
                            startAngle = -90f,
                            sweepAngle = 180f,
                            useCenter = false,
                            style = Stroke(width = ringStroke, cap = StrokeCap.Round),
                        )
                    } else {
                        drawCircle(
                            color = colors.onBackground,
                            style = Stroke(width = ringStroke),
                        )
                    }
                    val innerRadius = (size.minDimension / 2f) - 8.dp.toPx()
                    drawCircle(color = colors.shutterDisc, radius = innerRadius)
                    if (!colors.isDark) {
                        drawCircle(
                            color = colors.muted.copy(alpha = 0.20f),
                            radius = innerRadius,
                            style = Stroke(width = 1.dp.toPx()),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GalleryButton(
    thumbnail: android.graphics.Bitmap?,
    developingAlpha: Float,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PotatoTheme.colors
    val shape = RoundedCornerShape(10.dp)
    val borderColor = if (developingAlpha > 0.05f) colors.accent else colors.muted.copy(alpha = 0.35f)
    Box(
        modifier = modifier
            .size(50.dp)
            .clip(shape)
            .background(colors.surface)
            .border(1.dp, borderColor, shape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (thumbnail != null) {
            Image(
                bitmap = thumbnail.asImageBitmap(),
                contentDescription = "Open film gallery",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            if (developingAlpha > 0.02f) {
                // Analog developing fade
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(colors.background.copy(alpha = developingAlpha * 0.7f)),
                )
            }
        } else {
            Canvas(modifier = Modifier.size(20.dp)) {
                drawRoundRect(
                    color = colors.muted,
                    topLeft = Offset.Zero,
                    size = Size(size.width, size.height),
                    cornerRadius = CornerRadius(3.dp.toPx()),
                    style = Stroke(width = 1.4.dp.toPx()),
                )
            }
        }
    }
}

private fun formatEv(v: Float): String {
    if (abs(v) < 0.04f) return "0.0"
    return "%+.1f".format(v)
}

internal fun formatTimer(seconds: Int): String = if (seconds <= 0) "OFF" else "${seconds}s"

@Composable
private fun FilterBoxButton(
    filmId: String,
    films: List<FilmInfo>,
    selected: Boolean,
    uiRotationDegrees: Float = 0f,
    onScrubStart: () -> Unit,
    onScrubPreview: (FilmInfo) -> Unit,
    onScrubEnd: () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PotatoTheme.colors
    val view = LocalView.current
    val outerShape = RoundedCornerShape(9.dp)
    val interactionSource = remember { MutableInteractionSource() }

    val latestFilmId by rememberUpdatedState(filmId)
    val latestFilms by rememberUpdatedState(films)
    val latestRotation by rememberUpdatedState(uiRotationDegrees)
    val latestOnClick by rememberUpdatedState(onClick)
    val latestOnScrubStart by rememberUpdatedState(onScrubStart)
    val latestOnScrubPreview by rememberUpdatedState(onScrubPreview)
    val latestOnScrubEnd by rememberUpdatedState(onScrubEnd)

    // Pointer input wraps outside rotateInPlaceWithBounds so hit-testing matches the rotated 75×50 box
    // while pointer deltas stay in screen-horizontal coordinates (parallel to FilmPickerStrip even at ±90°).
    Box(
        modifier = modifier
            .semantics(mergeDescendants = true) {
                role = Role.Button
                onClick {
                    latestOnClick()
                    true
                }
            }
            .pointerInput(Unit) {
                val stepPx = FILTER_SCRUB_STEP_DP.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val downPos = down.position
                    val slop = viewConfiguration.touchSlop
                    val pressOffset = if (abs(latestRotation) < 0.5f) {
                        downPos
                    } else {
                        Offset(size.width * 0.5f, size.height * 0.5f)
                    }
                    val press = PressInteraction.Press(pressOffset)
                    interactionSource.tryEmit(press)

                    var releasedCleanly = false
                    var scrubEngaged = false
                    try {
                        var liftedEarly = false
                        var tapValid = true
                        var canceled = false

                        val timedOut = withTimeoutOrNull(PILL_HOLD_ENGAGE_MS) {
                            while (true) {
                                val ev = awaitPointerEvent(PointerEventPass.Main)
                                val ch = ev.changes.firstOrNull { it.id == down.id }
                                if (ch == null || ch.isConsumed) {
                                    canceled = true
                                    break
                                }
                                val offset = ch.position - downPos
                                if (ch.changedToUpIgnoreConsumed()) {
                                    ch.consume()
                                    tapValid = offset.getDistance() <= slop
                                    liftedEarly = true
                                    break
                                }
                                // Engage immediately if the user starts sliding horizontally past touch slop
                                if (abs(offset.x) > slop && abs(offset.x) >= abs(offset.y)) {
                                    ch.consume()
                                    scrubEngaged = true
                                    break
                                }
                            }
                            Unit
                        } == null

                        if (canceled) return@awaitEachGesture
                        if (liftedEarly) {
                            releasedCleanly = true
                            if (tapValid) latestOnClick()
                            return@awaitEachGesture
                        }
                        if (timedOut) {
                            scrubEngaged = true
                        }
                        if (!scrubEngaged) return@awaitEachGesture

                        val filmList = latestFilms
                        val startIndex = filmList.indexOfFirst { it.id == latestFilmId }.coerceAtLeast(0)
                        var continuousIndex = startIndex.toFloat()
                        var lastIndex = startIndex

                        latestOnScrubStart()
                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)

                        while (true) {
                            val ev = awaitPointerEvent(PointerEventPass.Main)
                            val ch = ev.changes.firstOrNull { it.id == down.id }
                            if (ch == null || !ch.pressed) {
                                releasedCleanly = ch != null
                                ch?.consume()
                                break
                            }
                            val dx = ch.position.x - ch.previousPosition.x
                            ch.consume()

                            if (filmList.size > 1 && dx != 0f) {
                                // Match horizontal strip: drag left advances to next film, drag right goes back
                                continuousIndex -= dx / stepPx
                                val nextIndex = wrappedFilmIndex(continuousIndex, filmList.size)
                                if (nextIndex != lastIndex) {
                                    lastIndex = nextIndex
                                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    latestOnScrubPreview(filmList[nextIndex])
                                }
                            }
                        }
                    } finally {
                        interactionSource.tryEmit(
                            if (releasedCleanly) PressInteraction.Release(press)
                            else PressInteraction.Cancel(press)
                        )
                        if (scrubEngaged) {
                            latestOnScrubEnd()
                        }
                    }
                }
            }
            .rotateInPlaceWithBounds(uiRotationDegrees),
    ) {
        Box(
            modifier = Modifier
                .width(75.dp)
                .height(50.dp)
                .clip(outerShape)
                .border(
                    width = if (selected) 2.dp else 1.dp,
                    color = if (selected) colors.accent else colors.muted.copy(alpha = 0.35f),
                    shape = outerShape,
                )
                .indication(interactionSource, LocalIndication.current)
                .padding(if (selected) 2.dp else 1.dp),
            contentAlignment = Alignment.Center,
        ) {
            FilmBoxArt(
                filmId = filmId,
                compact = true,
                cornerRadius = 7.dp,
                contentDescription = films.firstOrNull { it.id == filmId }?.name ?: filmId,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/**
 * Classic analog camera self-timer / stopwatch icon (20 dp).
 */
@Composable
private fun TimerIcon(
    tint: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(20.dp)) {
        val w = size.width
        val h = size.height
        val cx = w * 0.50f
        val cy = h * 0.57f
        val r = w * 0.34f

        // Top stopwatch crown cap & stem
        drawLine(
            color = tint,
            start = Offset(w * 0.38f, h * 0.11f),
            end = Offset(w * 0.62f, h * 0.11f),
            strokeWidth = 1.55.dp.toPx(),
            cap = StrokeCap.Round,
        )
        drawLine(
            color = tint,
            start = Offset(cx, h * 0.11f),
            end = Offset(cx, cy - r),
            strokeWidth = 1.45.dp.toPx(),
            cap = StrokeCap.Round,
        )

        // Subtle side pusher nub at upper-right (~45°)
        val pusherIn = r * 0.74f
        val pusherOut = r * 0.94f
        drawLine(
            color = tint,
            start = Offset(cx + pusherIn, cy - pusherIn),
            end = Offset(cx + pusherOut, cy - pusherOut),
            strokeWidth = 1.45.dp.toPx(),
            cap = StrokeCap.Round,
        )

        // Dial ring
        drawCircle(
            color = tint,
            radius = r,
            center = Offset(cx, cy),
            style = Stroke(width = 1.6.dp.toPx()),
        )

        // Angled countdown hand (~1:30) + center pivot dot
        val handLen = r * 0.58f * 0.7071f
        drawLine(
            color = tint,
            start = Offset(cx, cy),
            end = Offset(cx + handLen, cy - handLen),
            strokeWidth = 1.55.dp.toPx(),
            cap = StrokeCap.Round,
        )
        drawCircle(
            color = tint,
            radius = 1.15.dp.toPx(),
            center = Offset(cx, cy),
        )
    }
}

/**
 * Classic camera `+/-` diagonal-split exposure compensation icon (20 dp).
 */
@Composable
private fun ExposureIcon(
    tint: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(20.dp)) {
        val w = size.width
        val h = size.height
        val inset = 1.8.dp.toPx()
        val boxW = w - inset * 2f
        val boxH = h - inset * 2f
        val stroke = 1.55.dp.toPx()

        drawRoundRect(
            color = tint,
            topLeft = Offset(inset, inset),
            size = Size(boxW, boxH),
            cornerRadius = CornerRadius(3.5.dp.toPx()),
            style = Stroke(width = stroke),
        )

        // Diagonal divider from bottom-left to top-right
        val diagPad = inset + 1.4.dp.toPx()
        drawLine(
            color = tint,
            start = Offset(diagPad, h - diagPad),
            end = Offset(w - diagPad, diagPad),
            strokeWidth = 1.35.dp.toPx(),
            cap = StrokeCap.Round,
        )

        // Upper-left "+"
        val plusCx = w * 0.34f
        val plusCy = h * 0.34f
        val arm = 2.0.dp.toPx()
        val signStroke = 1.4.dp.toPx()
        drawLine(tint, Offset(plusCx - arm, plusCy), Offset(plusCx + arm, plusCy), signStroke, StrokeCap.Round)
        drawLine(tint, Offset(plusCx, plusCy - arm), Offset(plusCx, plusCy + arm), signStroke, StrokeCap.Round)

        // Lower-right "−"
        val minusCx = w * 0.66f
        val minusCy = h * 0.67f
        drawLine(tint, Offset(minusCx - arm, minusCy), Offset(minusCx + arm, minusCy), signStroke, StrokeCap.Round)
    }
}

/**
 * Minimal geometric magnifying lens icon for Zoom (20 dp).
 */
@Composable
private fun ZoomIcon(
    tint: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(20.dp)) {
        val w = size.width
        val h = size.height
        val cx = w * 0.43f
        val cy = h * 0.43f
        val r = w * 0.29f
        val diag = r * 0.7071f

        drawCircle(
            color = tint,
            radius = r,
            center = Offset(cx, cy),
            style = Stroke(width = 1.6.dp.toPx()),
        )
        drawLine(
            color = tint,
            start = Offset(cx + diag, cy + diag),
            end = Offset(w * 0.85f, h * 0.85f),
            strokeWidth = 1.85.dp.toPx(),
            cap = StrokeCap.Round,
        )
    }
}

/**
 * Dynamic aspect-ratio frame icon whose proportions morph smoothly with [ratio] (20 dp).
 */
@Composable
private fun AspectRatioIcon(
    ratio: PhotoRatio,
    tint: Color,
    filled: Boolean,
    modifier: Modifier = Modifier,
) {
    val animatedAspect by animateFloatAsState(
        targetValue = ratio.longOverShort,
        animationSpec = tween(durationMillis = 180),
        label = "ratioIconAspect",
    )
    Canvas(modifier = modifier.size(20.dp)) {
        val maxW = size.width * 0.88f
        val maxH = size.height * 0.72f
        val frameW: Float
        val frameH: Float
        if (maxW / maxH > animatedAspect) {
            frameH = maxH
            frameW = frameH * animatedAspect
        } else {
            frameW = maxW
            frameH = frameW / animatedAspect
        }
        val left = (size.width - frameW) * 0.5f
        val top = (size.height - frameH) * 0.5f
        val corner = CornerRadius(2.5.dp.toPx())

        if (filled) {
            drawRoundRect(
                color = tint.copy(alpha = 0.14f),
                topLeft = Offset(left, top),
                size = Size(frameW, frameH),
                cornerRadius = corner,
            )
        }
        drawRoundRect(
            color = tint,
            topLeft = Offset(left, top),
            size = Size(frameW, frameH),
            cornerRadius = corner,
            style = Stroke(width = 1.6.dp.toPx()),
        )

        // Subtle inner opposite corner brackets so the frame reads unmistakably as aspect ratio
        val pad = 2.6.dp.toPx()
        val tick = 2.2.dp.toPx()
        val bracketColor = tint.copy(alpha = 0.65f)
        val bracketStroke = 1.15.dp.toPx()
        val il = left + pad
        val it = top + pad
        val ir = left + frameW - pad
        val ib = top + frameH - pad
        drawLine(bracketColor, Offset(il, it), Offset(il + tick, it), bracketStroke, StrokeCap.Round)
        drawLine(bracketColor, Offset(il, it), Offset(il, it + tick), bracketStroke, StrokeCap.Round)
        drawLine(bracketColor, Offset(ir, ib), Offset(ir - tick, ib), bracketStroke, StrokeCap.Round)
        drawLine(bracketColor, Offset(ir, ib), Offset(ir, ib - tick), bracketStroke, StrokeCap.Round)
    }
}

/**
 * Custom geometric Flash icon for the top-left bar:
 * - [FlashMode.OFF]: primary-ink lightning bolt with a clean diagonal slash.
 * - [FlashMode.AUTO]: amber lightning bolt with a crisp "A" badge on the bottom-right.
 * - [FlashMode.ON]: amber lightning bolt.
 */
@Composable
private fun FlashModeIcon(
    mode: FlashMode,
    modifier: Modifier = Modifier,
) {
    val colors = PotatoTheme.colors
    val tint = if (mode == FlashMode.OFF) colors.onBackground else colors.accent
    val cutoutColor = colors.background
    Canvas(modifier = modifier.size(24.dp)) {
        val w = size.width
        val h = size.height
        // Shift bolt slightly left in AUTO mode to make room for the "A" badge
        val xShift = if (mode == FlashMode.AUTO) -w * 0.10f else 0f

        val bolt = Path().apply {
            moveTo(w * 0.58f + xShift, h * 0.08f)
            lineTo(w * 0.24f + xShift, h * 0.54f)
            lineTo(w * 0.48f + xShift, h * 0.54f)
            lineTo(w * 0.40f + xShift, h * 0.92f)
            lineTo(w * 0.76f + xShift, h * 0.44f)
            lineTo(w * 0.52f + xShift, h * 0.44f)
            close()
        }
        drawPath(path = bolt, color = tint)

        when (mode) {
            FlashMode.OFF -> {
                // Background cutout gap behind the slash so the diagonal slash reads cleanly across the bolt
                drawLine(
                    color = cutoutColor,
                    start = Offset(w * 0.16f, h * 0.18f),
                    end = Offset(w * 0.84f, h * 0.84f),
                    strokeWidth = 4.2.dp.toPx(),
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = tint,
                    start = Offset(w * 0.16f, h * 0.18f),
                    end = Offset(w * 0.84f, h * 0.84f),
                    strokeWidth = 1.9.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }

            FlashMode.AUTO -> {
                // Geometric "A" at bottom-right (x: 0.66..0.94, y: 0.56..0.92)
                val stroke = Stroke(width = 1.65.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val aPath = Path().apply {
                    moveTo(w * 0.67f, h * 0.91f)
                    lineTo(w * 0.80f, h * 0.56f)
                    lineTo(w * 0.93f, h * 0.91f)
                }
                drawPath(path = aPath, color = tint, style = stroke)
                drawLine(
                    color = tint,
                    start = Offset(w * 0.715f, h * 0.79f),
                    end = Offset(w * 0.885f, h * 0.79f),
                    strokeWidth = 1.55.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }

            FlashMode.ON -> Unit
        }
    }
}
