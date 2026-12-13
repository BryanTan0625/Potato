package app.potato.camera.ui.camera

import android.Manifest
import android.opengl.GLSurfaceView
import android.view.HapticFeedbackConstants
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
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
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.potato.camera.CameraViewModel
import app.potato.camera.camera.CameraController
import app.potato.camera.camera.FlashMode
import app.potato.camera.camera.aspect
import app.potato.camera.preview.FilmPreviewRenderer
import app.potato.camera.ui.components.FilmPickerStrip
import app.potato.camera.ui.components.RulerWheel
import app.potato.camera.ui.components.parseHexColor
import app.potato.camera.ui.settings.SettingsAndCapabilitySheet
import app.potato.camera.ui.theme.PotatoAmber
import app.potato.camera.ui.theme.PotatoBlack
import app.potato.camera.ui.theme.PotatoCream
import app.potato.camera.ui.theme.PotatoDanger
import app.potato.camera.ui.theme.PotatoMuted
import app.potato.camera.ui.theme.PotatoSurface
import kotlinx.coroutines.delay
import kotlin.math.abs

private enum class ActiveControl { FILTER, EV, ZOOM }

private data class FocusPoint(val normX: Float, val normY: Float, val stamp: Long)

@Composable
fun CameraScreen(vm: CameraViewModel) {
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val controller = vm.controller
    val profile = vm.profile
    val camState = controller?.state?.collectAsState()?.value ?: CameraController.State.Closed
    val settings by vm.settings.collectAsState()

    var activeControl by remember { mutableStateOf<ActiveControl?>(null) }
    var lastNonNullControl by remember { mutableStateOf<ActiveControl?>(null) }
    LaunchedEffect(activeControl) {
        if (activeControl != null) lastNonNullControl = activeControl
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

    val previewAspect = when (camState) {
        is CameraController.State.Ready -> 1f / camState.previewSize.aspect()
        else -> 3f / 4f
    }

    val currentZoom by rememberUpdatedState(vm.zoom)
    val currentActiveControl by rememberUpdatedState(activeControl)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(PotatoBlack)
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
                    FlashModeIcon(mode = vm.flashMode)
                }
            } else {
                Spacer(Modifier.size(48.dp))
            }

            IconButton(onClick = { showSettings = true }) {
                Icon(
                    imageVector = Icons.Outlined.Settings,
                    contentDescription = "Settings",
                    tint = PotatoCream,
                )
            }
        }

        // 2. Middle: Live View (real-time 33^3 LUT + halation + vignette + grain + grid + tap-to-focus)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(previewAspect.coerceIn(0.5f, 1f))
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black)
                    .pointerInput(profile) {
                        if (profile != null) {
                            detectTransformGestures { _, _, gestureZoom, _ ->
                                if (abs(gestureZoom - 1f) > 0.004f) {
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
                                vm.focusAt(nx, ny)
                            }
                        }
                    },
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
                            setRenderer(renderer)
                            renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                            vm.currentPreviewLut?.let { renderer.setFilmLut(it) }
                            rendererRef = renderer
                            glViewRef = this
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )

                // Optional 3x3 Rule-of-Thirds composition grid
                if (settings.showGrid) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val gridColor = PotatoCream.copy(alpha = 0.28f)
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
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val cx = fp.normX * size.width
                        val cy = fp.normY * size.height
                        val half = 24.dp.toPx() * focusScale.value
                        val corner = 8.dp.toPx()
                        val stroke = 1.6.dp.toPx()
                        val c = PotatoAmber.copy(alpha = focusAlpha.value)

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
                            .background(PotatoBlack.copy(alpha = 0.85f))
                            .padding(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(text = camState.message, color = PotatoDanger, fontSize = 14.sp)
                    }
                }
            }

            vm.message?.let { msg ->
                LaunchedEffect(msg) {
                    delay(3500)
                    vm.message = null
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(12.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(PotatoSurface.copy(alpha = 0.92f))
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Text(text = msg, color = PotatoDanger, fontSize = 12.sp)
                }
            }

            // 3. Active adjustment wheel / canister strip — floats as an overlay at the bottom
            //    of the viewfinder area so the live view never shifts or resizes when opened.
            androidx.compose.animation.AnimatedVisibility(
                visible = activeControl != null,
                enter = fadeIn(tween(140)),
                exit = fadeOut(tween(140)),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth(),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(PotatoBlack.copy(alpha = 0.80f))
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    when (activeControl ?: lastNonNullControl) {
                        ActiveControl.FILTER -> {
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
                                Text("EV control not supported on this device", color = PotatoMuted, fontSize = 12.sp)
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
                        null -> {}
                    }
                }
            }
        }

        // 4. Controls above shutter: EV | Zoom (Filter moved to bottom-right for single-hand thumb reach)
        val activeFilm = vm.selectedFilm
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ControlPill(
                title = "EV",
                value = formatEv(vm.ev),
                selected = activeControl == ActiveControl.EV,
                highlighted = abs(vm.ev) > 0.05f,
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
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    activeControl = if (activeControl == ActiveControl.ZOOM) null else ActiveControl.ZOOM
                },
            )
        }

        Spacer(Modifier.height(6.dp))

        // 5. Bottom bar: Gallery bottom-left, Shutter bottom-middle, Filter canister bottom-right
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 14.dp),
        ) {
            GalleryButton(
                thumbnail = vm.lastThumbnail,
                developingAlpha = developOverlayAlpha.value,
                modifier = Modifier.align(Alignment.CenterStart),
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
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    vm.shoot()
                },
            )

            FilterCanisterButton(
                filmName = activeFilm?.name ?: "Film",
                accentColor = activeFilm?.accentHex?.let { parseHexColor(it) } ?: PotatoAmber,
                selected = activeControl == ActiveControl.FILTER,
                modifier = Modifier.align(Alignment.CenterEnd),
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    activeControl = if (activeControl == ActiveControl.FILTER) null else ActiveControl.FILTER
                },
            )
        }
    }

    if (showSettings) {
        SettingsAndCapabilitySheet(
            settings = settings,
            onQualityChange = { vm.updateQuality(it) },
            onShutterSoundChange = { vm.updateShutterSound(it) },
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
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(18.dp)
    val borderColor = when {
        selected -> PotatoAmber
        highlighted -> PotatoAmber.copy(alpha = 0.45f)
        else -> PotatoMuted.copy(alpha = 0.25f)
    }
    Column(
        modifier = Modifier
            .clip(shape)
            .background(if (selected) PotatoSurface else Color.Transparent)
            .border(1.dp, borderColor, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = title,
            color = PotatoMuted,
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
                color = if (selected || highlighted) PotatoAmber else PotatoCream,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
            )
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
                    color = PotatoMuted.copy(alpha = 0.25f),
                    style = Stroke(width = ringStroke),
                )
                drawArc(
                    color = PotatoAmber,
                    startAngle = angle,
                    sweepAngle = 110f,
                    useCenter = false,
                    style = Stroke(width = ringStroke, cap = StrokeCap.Round),
                )
            } else {
                drawCircle(
                    color = PotatoCream,
                    style = Stroke(width = ringStroke),
                )
            }
            val innerRadius = (size.minDimension / 2f) - 8.dp.toPx()
            drawCircle(
                color = if (busy) PotatoCream.copy(alpha = 0.35f) else PotatoCream,
                radius = innerRadius,
            )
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
    val shape = RoundedCornerShape(10.dp)
    val borderColor = if (developingAlpha > 0.05f) PotatoAmber else PotatoMuted.copy(alpha = 0.35f)
    Box(
        modifier = modifier
            .size(50.dp)
            .clip(shape)
            .background(PotatoSurface)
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
                // Analog darkroom warm developing fade
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(PotatoBlack.copy(alpha = developingAlpha * 0.7f)),
                )
            }
        } else {
            Canvas(modifier = Modifier.size(20.dp)) {
                drawRoundRect(
                    color = PotatoMuted,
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
private fun FilterCanisterButton(
    filmName: String,
    accentColor: Color,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(10.dp)
    val borderColor = if (selected) PotatoAmber else PotatoMuted.copy(alpha = 0.35f)
    Column(
        modifier = modifier
            .width(88.dp)
            .height(50.dp)
            .clip(shape)
            .background(if (selected) Color(0xFF231F1C) else PotatoSurface)
            .border(if (selected) 1.5.dp else 1.dp, borderColor, shape)
            .clickable(onClick = onClick),
    ) {
        // Film canister DX color top band
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(5.dp)
                .background(accentColor),
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 8.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "FILTER",
                color = PotatoMuted,
                fontSize = 9.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.sp,
            )
            Text(
                text = filmName,
                color = if (selected) PotatoAmber else PotatoCream,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Custom geometric Flash icon for the top-left bar:
 * - [FlashMode.OFF]: warm off-white lightning bolt with a clean diagonal slash.
 * - [FlashMode.AUTO]: amber lightning bolt with a crisp "A" badge on the bottom-right.
 * - [FlashMode.ON]: amber lightning bolt.
 */
@Composable
private fun FlashModeIcon(
    mode: FlashMode,
    modifier: Modifier = Modifier,
) {
    val tint = if (mode == FlashMode.OFF) PotatoCream else PotatoAmber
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
                // Dark cutout gap behind the slash so the diagonal slash reads cleanly across the bolt
                drawLine(
                    color = PotatoBlack,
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
