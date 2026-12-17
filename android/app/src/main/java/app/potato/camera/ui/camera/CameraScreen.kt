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
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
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
import app.potato.camera.camera.FlashMode
import app.potato.camera.camera.PhotoRatio
import app.potato.camera.camera.aspect
import app.potato.camera.camera.fitAspectRect
import app.potato.camera.camera.mapViewfinderTapToSource
import app.potato.camera.preview.FilmPreviewRenderer
import app.potato.camera.ui.components.FILTER_SCRUB_STEP_DP
import app.potato.camera.ui.components.FilmBoxArt
import app.potato.camera.ui.components.FilmGridOverlay
import app.potato.camera.ui.components.FilmPickerStrip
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

private enum class ActiveControl { FILTER_GRID, FILTER_STRIP, EV, ZOOM, RATIO }

private const val PILL_HOLD_ENGAGE_MS = 200L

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
    var showSettings by remember { mutableStateOf(false) }
    var showBlackout by remember { mutableStateOf(false) }
    var focusPoint by remember { mutableStateOf<FocusPoint?>(null) }

    val locationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) {
            vm.updateSaveLocation(true)
        } else {
            vm.updateSaveLocation(false)
            vm.message = "Location permission denied — GPS tagging off"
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

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    glViewRef?.onResume()
                    surfaceTextureRef?.let { vm.onSurfaceTexture(it) }
                }
                Lifecycle.Event.ON_PAUSE -> {
                    vm.onStop()
                    glViewRef?.onPause()
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            vm.onStop()
            glViewRef?.onPause()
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
    val cornerRadiusPx = with(density) { 6.dp.toPx() }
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

    val currentZoom by rememberUpdatedState(vm.zoom)
    val currentActiveControl by rememberUpdatedState(activeControl)
    val currentRatio by rememberUpdatedState(vm.aspectRatio)
    val currentSourceAspect by rememberUpdatedState(sourceAspect)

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

            IconButton(onClick = { showSettings = true }) {
                Icon(
                    imageVector = Icons.Outlined.Settings,
                    contentDescription = "Settings",
                    tint = colors.onBackground,
                    modifier = Modifier.graphicsLayer { rotationZ = uiRotation },
                )
            }
        }

        // 2. Middle: Live View (real-time 33^3 LUT + halation + vignette + grain + grid + tap-to-focus)
        //    GLSurfaceView stays constant-sized while OpenGL renders the smoothly animated aspect frame
        //    so ratio transitions have zero SurfaceView resize flicker.
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            AndroidView(
                factory = { ctx ->
                    GLSurfaceView(ctx).apply {
                        setEGLContextClientVersion(3)
                        val renderer = FilmPreviewRenderer(
                            onSurfaceTexture = { st ->
                                surfaceTextureRef = st
                                vm.onSurfaceTexture(st)
                            },
                            requestRender = { runCatching { requestRender() } },
                        )
                        renderer.setTargetAspect(vm.aspectRatio.portraitAspect)
                        renderer.setSourceAspect(sourceAspect)
                        renderer.setBackdropStyle(bgArgb, cornerRadiusPx)
                        setRenderer(renderer)
                        renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                        vm.currentPreviewLut?.let { renderer.setFilmLut(it) }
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

            Box(
                modifier = Modifier
                    .size(width = frameWidthDp, height = frameHeightDp)
                    .clip(RoundedCornerShape(6.dp))
                    .pointerInput(profile) {
                        if (profile != null) {
                            detectTransformGestures { _, _, gestureZoom, _ ->
                                if (currentActiveControl != ActiveControl.FILTER_GRID && abs(gestureZoom - 1f) > 0.004f) {
                                    val next = (currentZoom * gestureZoom).coerceIn(profile.zoomMin, profile.zoomMax)
                                    vm.updateZoom(next)
                                }
                            }
                        }
                    }
                    .pointerInput(Unit) {
                        detectTapGestures { offset ->
                            if (currentActiveControl != null) {
                                activeControl = null
                            } else if (size.width > 0 && size.height > 0) {
                                val nx = (offset.x / size.width).coerceIn(0f, 1f)
                                val ny = (offset.y / size.height).coerceIn(0f, 1f)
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
                    },
            ) {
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
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(12.dp)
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
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                        .clip(drawerShape)
                        .background(colors.overlayScrim)
                        .border(1.dp, colors.overlayBorder, drawerShape)
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    val drawerControl = activeControl?.takeIf { it != ActiveControl.FILTER_GRID }
                        ?: lastBottomDrawerControl
                    when (drawerControl) {
                        ActiveControl.FILTER_STRIP -> {
                            FilmPickerStrip(
                                films = vm.films,
                                selectedFilmId = vm.selectedFilm?.id.orEmpty(),
                                onSelect = { vm.selectFilm(it) },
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
                            }
                        }
                        ActiveControl.RATIO -> {
                            RatioPickerStrip(
                                ratios = PhotoRatio.entries,
                                selectedRatio = vm.aspectRatio,
                                onSelect = { vm.selectAspectRatio(it) },
                            )
                        }
                        ActiveControl.FILTER_GRID, null -> {}
                    }
                }
            }
        }

        // 4. Controls above shutter: EV | Zoom | Ratio (Filter moved to bottom-right for single-hand thumb reach)
        val activeFilm = vm.selectedFilm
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
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ControlPill(
                title = "EV",
                value = formatEv(vm.ev),
                selected = activeControl == ActiveControl.EV,
                highlighted = abs(vm.ev) > 0.05f,
                uiRotationDegrees = uiRotation,
                scrubScale = evScale,
                scrubValue = vm.ev,
                onScrubStart = { activeControl = ActiveControl.EV },
                onScrubValueChange = { vm.updateEv(it) },
                onScrubEnd = { activeControl = null },
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    activeControl = if (activeControl == ActiveControl.EV) null else ActiveControl.EV
                },
            )
            ControlPill(
                title = "ZOOM",
                value = "%.1f×".format(vm.zoom),
                selected = activeControl == ActiveControl.ZOOM,
                highlighted = abs(vm.zoom - 1f) > 0.05f,
                uiRotationDegrees = uiRotation,
                scrubScale = zoomScale,
                scrubValue = vm.zoom,
                onScrubStart = { activeControl = ActiveControl.ZOOM },
                onScrubValueChange = { vm.updateZoom(it) },
                onScrubEnd = { activeControl = null },
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    activeControl = if (activeControl == ActiveControl.ZOOM) null else ActiveControl.ZOOM
                },
            )
            ControlPill(
                title = "RATIO",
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
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    activeControl = if (activeControl == ActiveControl.RATIO) null else ActiveControl.RATIO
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
                enabled = camState is CameraController.State.Ready && !vm.shutterBusy,
                modifier = Modifier.align(Alignment.Center),
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    vm.shoot()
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
            onShowGridChange = { vm.updateShowGrid(it) },
            onSaveLocationChange = { wantEnabled ->
                if (!wantEnabled) {
                    vm.updateSaveLocation(false)
                } else if (vm.locationHelper.hasPermission()) {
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
            profile = profile,
            cameraState = camState,
            coreVersion = vm.coreVersion,
            onDismiss = { showSettings = false },
        )
    }
}

@Composable
private fun ControlPill(
    title: String,
    value: String,
    selected: Boolean,
    highlighted: Boolean = false,
    accentDot: Color? = null,
    uiRotationDegrees: Float = 0f,
    scrubScale: RulerScale? = null,
    scrubValue: Float = 0f,
    scrubFullRangeDp: Float = RULER_FULL_RANGE_DP,
    invertScrubDirection: Boolean = false,
    onScrubStart: (() -> Unit)? = null,
    onScrubValueChange: ((Float) -> Unit)? = null,
    onScrubEnd: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = PotatoTheme.colors
    val view = LocalView.current
    val shape = RoundedCornerShape(18.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val borderColor = when {
        selected -> colors.accent
        highlighted -> colors.accent.copy(alpha = 0.45f)
        else -> colors.muted.copy(alpha = 0.25f)
    }

    val latestScale by rememberUpdatedState(scrubScale)
    val latestValue by rememberUpdatedState(scrubValue)
    val latestFullRangeDp by rememberUpdatedState(scrubFullRangeDp)
    val latestInvertScrub by rememberUpdatedState(invertScrubDirection)
    val latestOnClick by rememberUpdatedState(onClick)
    val latestOnScrubStart by rememberUpdatedState(onScrubStart)
    val latestOnScrubValueChange by rememberUpdatedState(onScrubValueChange)
    val latestOnScrubEnd by rememberUpdatedState(onScrubEnd)
    val latestRotation by rememberUpdatedState(uiRotationDegrees)

    // Pointer input wraps outside rotateInPlaceWithBounds so hit-testing matches the rotated bounds
    // while pointer deltas stay in screen-horizontal coordinates (parallel to RulerWheel even at ±90°).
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
                awaitEachGesture {
                    val fullRangePx = latestFullRangeDp.dp.toPx().coerceAtLeast(1f)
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

                        if (canceled) return@awaitEachGesture
                        if (liftedEarly) {
                            releasedCleanly = true
                            if (tapValid) latestOnClick()
                            return@awaitEachGesture
                        }
                        if (timedOut && latestScale != null) {
                            scrubEngaged = true
                        }
                        if (!scrubEngaged) {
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
                .clip(shape)
                .background(if (selected) colors.surface else Color.Transparent)
                .border(1.dp, borderColor, shape)
                .indication(interactionSource, LocalIndication.current)
                .padding(horizontal = 14.dp, vertical = 7.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = title,
                color = colors.muted,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.sp,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                if (accentDot != null) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(RoundedCornerShape(50))
                            .background(accentDot),
                    )
                }
                Text(
                    text = value,
                    color = if (selected || highlighted) colors.accent else colors.onBackground,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun ShutterButton(
    busy: Boolean,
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

    Box(
        modifier = modifier
            .size(76.dp)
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
            if (busy) {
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
            } else {
                drawCircle(
                    color = colors.onBackground,
                    style = Stroke(width = ringStroke),
                )
            }
            val innerRadius = (size.minDimension / 2f) - 8.dp.toPx()
            val innerFill = when {
                !busy -> colors.shutterDisc
                colors.isDark -> colors.shutterDisc.copy(alpha = 0.35f)
                else -> colors.surface
            }
            drawCircle(
                color = innerFill,
                radius = innerRadius,
            )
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
                modifier = Modifier.fillMaxSize(),
            )
        }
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
