package app.potato.camera.ui.gallery

import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.view.HapticFeedbackConstants
import android.view.Surface
import android.view.TextureView
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.potato.camera.camera.PhotoRatio
import app.potato.camera.data.PhotoEntity
import app.potato.camera.ui.components.AxisLockCueOverlay
import app.potato.camera.ui.components.ExposureRouletteOverlay
import app.potato.camera.ui.components.LivePhotoIcon
import app.potato.camera.ui.orientation.LocalUiRotation
import app.potato.camera.ui.orientation.LocalUiTargetRotation
import app.potato.camera.ui.orientation.rotateInPlaceWithBounds
import app.potato.camera.ui.theme.PotatoTheme
import app.potato.camera.util.PhotoMetadataFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.potato_core.EditSession
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private const val HOLD_ENGAGE_MS = 220L
private val AXIS_LOCK_THRESHOLD = 14.dp
private val EDIT_DRAG_SPAN = 260.dp

/** Holds the target EV/WB + frozen preview after release until the newly saved full-res bitmap loads. */
private data class PinnedOverride(
    val photoId: String,
    val baselineRevision: Int,
    val ev: Float,
    val wb: Float,
    val bitmap: Bitmap?,
)

private data class PreviewRenderRequest(
    val needRender: Boolean,
    val ev: Float,
    val wb: Float,
)

@Stable
private class PageZoomState {
    var scale by mutableFloatStateOf(PhotoZoomMath.MIN_SCALE)
    var offsetX by mutableFloatStateOf(0f)
    var offsetY by mutableFloatStateOf(0f)

    fun set(transform: ZoomTransform) {
        scale = transform.scale
        offsetX = transform.offsetX
        offsetY = transform.offsetY
    }

    fun reset() {
        scale = PhotoZoomMath.MIN_SCALE
        offsetX = 0f
        offsetY = 0f
    }

    fun currentTransform(): ZoomTransform = ZoomTransform(scale, offsetX, offsetY)
}

@Composable
fun PhotoViewerScreen(
    photos: List<PhotoEntity>,
    initialPhotoId: String,
    savingPhotoIds: Set<String>,
    loadDisplayBitmap: (PhotoEntity) -> Bitmap?,
    onBack: () -> Unit,
    onAutoSaveEdits: (PhotoEntity, Float, Float) -> Unit,
    onDelete: (PhotoEntity) -> Unit,
    onEnsureLocationResolved: (PhotoEntity) -> Unit = {},
) {
    BackHandler(onBack = onBack)
    val colors = PotatoTheme.colors
    val uiRotation = LocalUiRotation.current
    val targetRotation = LocalUiTargetRotation.current
    val isLandscape = abs(targetRotation) > 45f
    val landscapeRailAngle = remember { Animatable(if (targetRotation < 0f) -90f else 90f) }
    var wasLandscape by remember { mutableStateOf(isLandscape) }
    LaunchedEffect(targetRotation) {
        if (abs(targetRotation) > 45f) {
            if (!wasLandscape) {
                landscapeRailAngle.snapTo(targetRotation)
            } else {
                landscapeRailAngle.animateTo(
                    targetValue = targetRotation,
                    animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing),
                )
            }
            wasLandscape = true
        } else {
            wasLandscape = false
        }
    }
    val context = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current

    if (photos.isEmpty()) {
        LaunchedEffect(Unit) { onBack() }
        return
    }

    val startIndex = remember(initialPhotoId) {
        photos.indexOfFirst { it.id == initialPhotoId }.coerceAtLeast(0)
    }
    val pagerState = rememberPagerState(
        initialPage = startIndex.coerceAtMost(photos.lastIndex),
        pageCount = { photos.size },
    )

    val currentPhoto = photos.getOrNull(pagerState.currentPage.coerceIn(0, photos.lastIndex)) ?: return
    var confirmDelete by remember { mutableStateOf(false) }

    // --- Inline single-hold axis-lock EV/WB roulette, zoom & Live Photo playback state ---
    var isChoosingEditAxis by remember { mutableStateOf(false) }
    var activeEditTool by remember { mutableStateOf<ViewerEditTool?>(null) }
    var lastActiveEditTool by remember { mutableStateOf(ViewerEditTool.EXPOSURE) }
    var axisCueAnchorOffset by remember { mutableStateOf(Offset.Zero) }
    val isEditGestureActive = isChoosingEditAxis || activeEditTool != null
    var currentZoomScale by remember { mutableFloatStateOf(PhotoZoomMath.MIN_SCALE) }
    var isPinchingZoom by remember { mutableStateOf(false) }
    var resetZoomRequestTick by remember { mutableIntStateOf(0) }
    var isPlayingLivePhoto by remember { mutableStateOf(false) }
    val currentMotionVideoPath = remember(currentPhoto.id, currentPhoto.motionVideoPath) {
        currentPhoto.motionVideoPath?.takeIf { java.io.File(it).exists() }
    }
    LaunchedEffect(isEditGestureActive, isPinchingZoom) {
        if (isEditGestureActive || isPinchingZoom) {
            isPlayingLivePhoto = false
        }
    }
    var draftEv by remember(currentPhoto.id) { mutableFloatStateOf(currentPhoto.editEv) }
    var draftWb by remember(currentPhoto.id) { mutableFloatStateOf(currentPhoto.editWb) }
    var livePreviewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var liveRenderedEv by remember { mutableFloatStateOf(Float.NaN) }
    var liveRenderedWb by remember { mutableFloatStateOf(Float.NaN) }
    var liveFrameTick by remember { mutableIntStateOf(0) }
    var pinnedOverride by remember { mutableStateOf<PinnedOverride?>(null) }
    var currentPageDisplayBitmap by remember(currentPhoto.id) { mutableStateOf<Bitmap?>(null) }
    val actionsAlpha by animateFloatAsState(
        targetValue = if (isEditGestureActive) 0.35f else 1f,
        animationSpec = tween(durationMillis = 150),
        label = "viewerActionsAlpha",
    )

    // Single coroutine owns the entire EditSession lifecycle (open -> render -> destroy) so native
    // destroy() can never race with an in-flight renderPreview() FFI call on Dispatchers.Default.
    LaunchedEffect(currentPhoto.id) {
        val sessionPhotoId = currentPhoto.id
        isChoosingEditAxis = false
        activeEditTool = null
        currentZoomScale = PhotoZoomMath.MIN_SCALE
        isPinchingZoom = false
        isPlayingLivePhoto = false
        livePreviewBitmap = null
        liveRenderedEv = Float.NaN
        liveRenderedWb = Float.NaN
        val pinned = pinnedOverride
        if (pinned != null && pinned.photoId == sessionPhotoId && pinned.baselineRevision == currentPhoto.editRevision) {
            draftEv = pinned.ev
            draftWb = pinned.wb
        } else {
            draftEv = currentPhoto.editEv
            draftWb = currentPhoto.editWb
        }

        var session: EditSession? = null
        try {
            session = withContext(Dispatchers.Default) {
                EditSession.open(
                    negativePath = currentPhoto.negativePath,
                    secondNegativePath = currentPhoto.secondNegativePath?.takeIf { java.io.File(it).exists() },
                    filmId = currentPhoto.filmId,
                    maxPreviewEdge = 1440u,
                    depthMapPath = currentPhoto.depthMapPath,
                    aspectRatio = PhotoRatio.fromRaw(currentPhoto.aspectRatio).longOverShort,
                    lensFilterType = currentPhoto.lensFilterType,
                    lensFilterStrength = currentPhoto.lensFilterStrength.coerceIn(0, 3).toUByte(),
                    dateStampText = currentPhoto.dateStampText,
                    dateStampStyle = currentPhoto.dateStampStyle,
                    dateStampColor = currentPhoto.dateStampColor,
                )
            }
            val w = session.width().toInt()
            val h = session.height().toInt()
            if (w <= 0 || h <= 0) return@LaunchedEffect

            // Defer allocating the two 1440px ARGB_8888 preview buffers until scrubbing starts.
            var buffers: Array<Bitmap>? = null
            var slot = 0

            // Conflated live preview render loop: renders while actively dragging AND ensures the exact
            // final released (EV, WB) finishes rendering into pinnedOverride even on rapid flick-release.
            snapshotFlow {
                val pin = pinnedOverride?.takeIf { it.photoId == sessionPhotoId }
                when {
                    activeEditTool != null -> PreviewRenderRequest(true, draftEv, draftWb)
                    pin != null && (
                        pin.bitmap == null ||
                            abs(liveRenderedEv - pin.ev) > 0.01f ||
                            abs(liveRenderedWb - pin.wb) > 0.5f
                        ) -> PreviewRenderRequest(true, pin.ev, pin.wb)
                    else -> PreviewRenderRequest(false, 0f, 0f)
                }
            }.collectLatest { req ->
                if (!req.needRender) return@collectLatest
                val allocated = buffers ?: arrayOf(
                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888),
                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888),
                ).also { buffers = it }
                val target = allocated[slot]
                val flashStrength = currentPhoto.flashStrength
                withContext(Dispatchers.Default) {
                    val frame = session.renderPreview(req.ev, req.wb, flashStrength)
                    target.copyPixelsFromBuffer(ByteBuffer.wrap(frame.rgbaBytes))
                }
                slot = 1 - slot
                livePreviewBitmap = target
                liveRenderedEv = req.ev
                liveRenderedWb = req.wb
                liveFrameTick++

                val curPin = pinnedOverride
                if (activeEditTool == null &&
                    curPin != null &&
                    curPin.photoId == sessionPhotoId &&
                    abs(curPin.ev - req.ev) < 0.01f &&
                    abs(curPin.wb - req.wb) < 0.5f
                ) {
                    val frozen = runCatching { target.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                    if (frozen != null) {
                        pinnedOverride = curPin.copy(bitmap = frozen)
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            // Negative missing or unreadable; viewer still displays the exported bitmap.
        } finally {
            livePreviewBitmap = null
            liveRenderedEv = Float.NaN
            liveRenderedWb = Float.NaN
            val toDestroy = session
            if (toDestroy != null) {
                withContext(NonCancellable + Dispatchers.Default) {
                    runCatching { toDestroy.destroy() }
                }
            }
        }
    }

    val evPerPixel = remember(density) { 4.0f / with(density) { EDIT_DRAG_SPAN.toPx() } }
    val wbPerPixel = remember(density) { 200.0f / with(density) { EDIT_DRAG_SPAN.toPx() } }
    val axisLockThresholdPx = remember(density) { with(density) { AXIS_LOCK_THRESHOLD.toPx() } }
    val horizontalPadPx = remember(density) { with(density) { 8.dp.toPx() } }
    val latestPhoto by rememberUpdatedState(currentPhoto)
    val latestPinned by rememberUpdatedState(pinnedOverride)
    val latestLiveBmp by rememberUpdatedState(livePreviewBitmap)
    val latestLiveEv by rememberUpdatedState(liveRenderedEv)
    val latestLiveWb by rememberUpdatedState(liveRenderedWb)
    val latestAutoSave by rememberUpdatedState(onAutoSaveEdits)

    val activeOverride = pinnedOverride?.takeIf { it.photoId == currentPhoto.id }
    val displayedEv = when {
        activeEditTool != null -> draftEv
        activeOverride != null -> activeOverride.ev
        else -> currentPhoto.editEv
    }
    val displayedWb = when {
        activeEditTool != null -> draftWb
        activeOverride != null -> activeOverride.wb
        else -> currentPhoto.editWb
    }
    val isCurrentSaving = currentPhoto.id in savingPhotoIds

    LaunchedEffect(
        currentPhoto.id,
        currentPhoto.latitude,
        currentPhoto.longitude,
        currentPhoto.locationName,
    ) {
        if (currentPhoto.latitude == null || currentPhoto.longitude == null || currentPhoto.locationName.isNullOrBlank()) {
            onEnsureLocationResolved(currentPhoto)
        }
    }

    val sharePhoto: () -> Unit = {
        val uri = Uri.parse(currentPhoto.exportUri)
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(null, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            context.startActivity(Intent.createChooser(share, "Share film photo"))
        }.onFailure {
            Toast.makeText(context, "Unable to open share sheet", Toast.LENGTH_SHORT).show()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // Top bar: Back + subtle saving indicator + icon-only Share & Delete actions
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = "Back",
                    tint = colors.onBackground,
                    modifier = Modifier.graphicsLayer { rotationZ = uiRotation },
                )
            }
            Spacer(Modifier.weight(1f))
            if (isCurrentSaving) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .padding(end = 4.dp)
                        .rotateInPlaceWithBounds(uiRotation),
                ) {
                    CircularProgressIndicator(
                        color = colors.accent,
                        strokeWidth = 1.6.dp,
                        modifier = Modifier.size(11.dp),
                    )
                    Text(
                        text = "SAVING",
                        color = colors.muted,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 0.8.sp,
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.graphicsLayer { alpha = actionsAlpha },
            ) {
                IconButton(onClick = sharePhoto) {
                    Icon(
                        imageVector = Icons.Outlined.Share,
                        contentDescription = "Share",
                        tint = colors.onBackground,
                        modifier = Modifier.graphicsLayer { rotationZ = uiRotation },
                    )
                }
                IconButton(onClick = { confirmDelete = true }) {
                    Icon(
                        imageVector = Icons.Outlined.Delete,
                        contentDescription = "Delete",
                        tint = colors.danger,
                        modifier = Modifier.graphicsLayer { rotationZ = uiRotation },
                    )
                }
            }
        }

        // Swipeable full-screen photo pager + pinch/double-tap zoom + translucent exposure roulette
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            HorizontalPager(
                state = pagerState,
                userScrollEnabled = !isEditGestureActive && !isPinchingZoom && currentZoomScale <= PhotoZoomMath.ZOOMED_EPSILON,
                modifier = Modifier.fillMaxSize(),
                key = { idx -> photos[idx].id },
            ) { page ->
                val item = photos[page]
                val itemSaving = item.id in savingPhotoIds
                // Keyed only on item.id so the previous bitmap stays visible while a newly saved editRevision decodes (zero flicker)
                var bmp by remember(item.id) { mutableStateOf<Bitmap?>(null) }
                var loadedRevision by remember(item.id) { mutableIntStateOf(-1) }
                LaunchedEffect(item.id, item.editRevision) {
                    bmp = withContext(Dispatchers.IO) { loadDisplayBitmap(item) }
                    loadedRevision = item.editRevision
                }
                LaunchedEffect(item.id, loadedRevision, itemSaving) {
                    val pin = pinnedOverride
                    if (pin != null && pin.photoId == item.id && !itemSaving && loadedRevision == item.editRevision) {
                        pinnedOverride = null
                    }
                }

                val isCurrentPage = item.id == currentPhoto.id
                LaunchedEffect(isCurrentPage, bmp) {
                    if (isCurrentPage) currentPageDisplayBitmap = bmp
                }
                val pageOverride = pinnedOverride?.takeIf { it.photoId == item.id }
                val shownBitmap = when {
                    isCurrentPage && activeEditTool != null && livePreviewBitmap != null && liveFrameTick >= 0 ->
                        livePreviewBitmap
                    pageOverride?.bitmap != null -> pageOverride.bitmap
                    else -> bmp
                }

                val zoomState = remember(item.id) { PageZoomState() }
                val zoomScope = rememberCoroutineScope()
                var zoomAnimJob by remember(item.id) { mutableStateOf<Job?>(null) }

                fun animateZoomTo(target: ZoomTransform) {
                    zoomAnimJob?.cancel()
                    val startScale = zoomState.scale
                    val startX = zoomState.offsetX
                    val startY = zoomState.offsetY
                    zoomAnimJob = zoomScope.launch {
                        animate(
                            initialValue = 0f,
                            targetValue = 1f,
                            animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
                        ) { fraction, _ ->
                            zoomState.scale = startScale + (target.scale - startScale) * fraction
                            zoomState.offsetX = startX + (target.offsetX - startX) * fraction
                            zoomState.offsetY = startY + (target.offsetY - startY) * fraction
                        }
                    }
                }

                LaunchedEffect(isCurrentPage) {
                    if (isCurrentPage) {
                        snapshotFlow { zoomState.scale }.collect { currentZoomScale = it }
                    } else {
                        zoomAnimJob?.cancel()
                        zoomState.reset()
                    }
                }

                LaunchedEffect(resetZoomRequestTick) {
                    if (resetZoomRequestTick > 0 && isCurrentPage && zoomState.scale > PhotoZoomMath.ZOOMED_EPSILON) {
                        animateZoomTo(ZoomTransform(PhotoZoomMath.MIN_SCALE, 0f, 0f))
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxSize()
                            .clipToBounds(),
                        contentAlignment = Alignment.Center,
                    ) {
                        val viewportWidthPx = with(density) { maxWidth.toPx() }
                        val viewportHeightPx = with(density) { maxHeight.toPx() }
                        val latestViewportW by rememberUpdatedState(viewportWidthPx)
                        val latestViewportH by rememberUpdatedState(viewportHeightPx)
                        val latestBitmapW by rememberUpdatedState(
                            shownBitmap?.width?.toFloat() ?: item.width.toFloat().coerceAtLeast(1f)
                        )
                        val latestBitmapH by rememberUpdatedState(
                            shownBitmap?.height?.toFloat() ?: item.height.toFloat().coerceAtLeast(1f)
                        )
                        val latestUiRotation by rememberUpdatedState(uiRotation)

                        // Re-clamp pan offset whenever orientation or viewport dimensions change while zoomed
                        LaunchedEffect(isCurrentPage, targetRotation, viewportWidthPx, viewportHeightPx) {
                            if (isCurrentPage && zoomState.scale > PhotoZoomMath.ZOOMED_EPSILON) {
                                val bounds = PhotoZoomMath.computeBounds(
                                    viewportWidth = viewportWidthPx,
                                    viewportHeight = viewportHeightPx,
                                    bitmapWidth = latestBitmapW,
                                    bitmapHeight = latestBitmapH,
                                    uiRotationDegrees = targetRotation,
                                    scale = zoomState.scale,
                                )
                                val (clampedX, clampedY) = PhotoZoomMath.clampOffset(
                                    zoomState.offsetX,
                                    zoomState.offsetY,
                                    bounds,
                                )
                                zoomState.offsetX = clampedX
                                zoomState.offsetY = clampedY
                            }
                        }

                        val doubleTapSlopPx = remember(density) { with(density) { 48.dp.toPx() } }
                        val boxMaxWidth = maxWidth
                        val boxMaxHeight = maxHeight

                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(item.id) {
                                    var lastTapUpTimeMs = 0L
                                    var lastTapPosition = Offset.Zero

                                    fun settleZoomAfterGesture() {
                                        val s = zoomState.scale
                                        when {
                                            s < PhotoZoomMath.SNAP_TO_FIT_THRESHOLD -> {
                                                animateZoomTo(ZoomTransform(PhotoZoomMath.MIN_SCALE, 0f, 0f))
                                            }
                                            s > PhotoZoomMath.MAX_SCALE -> {
                                                val bounds = PhotoZoomMath.computeBounds(
                                                    viewportWidth = latestViewportW,
                                                    viewportHeight = latestViewportH,
                                                    bitmapWidth = latestBitmapW,
                                                    bitmapHeight = latestBitmapH,
                                                    uiRotationDegrees = latestUiRotation,
                                                    scale = PhotoZoomMath.MAX_SCALE,
                                                )
                                                val (cx, cy) = PhotoZoomMath.clampOffset(
                                                    zoomState.offsetX,
                                                    zoomState.offsetY,
                                                    bounds,
                                                )
                                                animateZoomTo(ZoomTransform(PhotoZoomMath.MAX_SCALE, cx, cy))
                                            }
                                        }
                                    }

                                    suspend fun AwaitPointerEventScope.runPinchAndPanLoop() {
                                        zoomAnimJob?.cancel()
                                        isPinchingZoom = true
                                        lastTapUpTimeMs = 0L
                                        try {
                                            while (true) {
                                                val ev = awaitPointerEvent(PointerEventPass.Main)
                                                val pressed = ev.changes.filter { it.pressed }
                                                if (pressed.isEmpty()) break

                                                val step = computePointerTransformStep(ev)
                                                if (step.zoomFactor != 1f || step.pan != Offset.Zero) {
                                                    val next = PhotoZoomMath.applyPinchAndPan(
                                                        current = zoomState.currentTransform(),
                                                        zoomFactor = step.zoomFactor,
                                                        panX = step.pan.x,
                                                        panY = step.pan.y,
                                                        centroidX = step.centroid.x,
                                                        centroidY = step.centroid.y,
                                                        viewportWidth = latestViewportW,
                                                        viewportHeight = latestViewportH,
                                                        bitmapWidth = latestBitmapW,
                                                        bitmapHeight = latestBitmapH,
                                                        uiRotationDegrees = latestUiRotation,
                                                    )
                                                    zoomState.set(next)
                                                }
                                                ev.changes.forEach { it.consume() }
                                            }
                                        } finally {
                                            isPinchingZoom = false
                                        }
                                        settleZoomAfterGesture()
                                    }

                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = false)
                                        val downPos = down.position
                                        val downTimeMs = down.uptimeMillis
                                        val slop = viewConfiguration.touchSlop
                                        val doubleTapTimeoutMs = viewConfiguration.doubleTapTimeoutMillis
                                        val isDoubleTapCandidate = lastTapUpTimeMs > 0L &&
                                            (downTimeMs - lastTapUpTimeMs) <= doubleTapTimeoutMs &&
                                            (downPos - lastTapPosition).getDistance() <= doubleTapSlopPx

                                        if (zoomState.scale > PhotoZoomMath.ZOOMED_EPSILON) {
                                            // Already zoomed in: 1-finger pan, 2-finger pinch, or double-tap to reset to 1x
                                            zoomAnimJob?.cancel()
                                            var movedPastSlop = false
                                            var wasMultiTouch = false
                                            var upTimeMs = downTimeMs

                                            try {
                                                while (true) {
                                                    val ev = awaitPointerEvent(PointerEventPass.Main)
                                                    val pressed = ev.changes.filter { it.pressed }
                                                    if (pressed.isEmpty()) {
                                                        upTimeMs = ev.changes.firstOrNull { it.id == down.id }?.uptimeMillis
                                                            ?: downTimeMs
                                                        break
                                                    }

                                                    if (pressed.size >= 2) {
                                                        wasMultiTouch = true
                                                        isPinchingZoom = true
                                                    }

                                                    val step = computePointerTransformStep(ev)
                                                    if (!movedPastSlop && !wasMultiTouch) {
                                                        val primary = pressed.firstOrNull { it.id == down.id } ?: pressed.first()
                                                        if ((primary.position - downPos).getDistance() > slop) {
                                                            movedPastSlop = true
                                                        }
                                                    }

                                                    if (wasMultiTouch || movedPastSlop) {
                                                        if (step.zoomFactor != 1f || step.pan != Offset.Zero) {
                                                            val next = PhotoZoomMath.applyPinchAndPan(
                                                                current = zoomState.currentTransform(),
                                                                zoomFactor = step.zoomFactor,
                                                                panX = step.pan.x,
                                                                panY = step.pan.y,
                                                                centroidX = step.centroid.x,
                                                                centroidY = step.centroid.y,
                                                                viewportWidth = latestViewportW,
                                                                viewportHeight = latestViewportH,
                                                                bitmapWidth = latestBitmapW,
                                                                bitmapHeight = latestBitmapH,
                                                                uiRotationDegrees = latestUiRotation,
                                                            )
                                                            zoomState.set(next)
                                                        }
                                                        ev.changes.forEach { it.consume() }
                                                    }
                                                }
                                            } finally {
                                                isPinchingZoom = false
                                            }

                                            if (!movedPastSlop && !wasMultiTouch) {
                                                if (isDoubleTapCandidate) {
                                                    lastTapUpTimeMs = 0L
                                                    val target = PhotoZoomMath.computeDoubleTapTarget(
                                                        currentScale = zoomState.scale,
                                                        tapX = downPos.x,
                                                        tapY = downPos.y,
                                                        viewportWidth = latestViewportW,
                                                        viewportHeight = latestViewportH,
                                                        bitmapWidth = latestBitmapW,
                                                        bitmapHeight = latestBitmapH,
                                                        uiRotationDegrees = latestUiRotation,
                                                    )
                                                    animateZoomTo(target)
                                                } else {
                                                    lastTapUpTimeMs = upTimeMs
                                                    lastTapPosition = downPos
                                                }
                                            } else {
                                                lastTapUpTimeMs = 0L
                                                settleZoomAfterGesture()
                                            }
                                            return@awaitEachGesture
                                        }

                                        // At 1x: arbitrate between quick swipe (pager), double-tap zoom, pinch zoom, and 220ms axis-lock hold
                                        var movedTooFar = false
                                        var liftedEarly = false
                                        var enteredPinch = false
                                        var upTimeMs = downTimeMs
                                        var holdAnchorPos = downPos

                                        withTimeoutOrNull(HOLD_ENGAGE_MS) {
                                            while (true) {
                                                val ev = awaitPointerEvent(PointerEventPass.Main)
                                                val pressed = ev.changes.filter { it.pressed }
                                                if (pressed.size >= 2) {
                                                    enteredPinch = true
                                                    ev.changes.forEach { it.consume() }
                                                    break
                                                }
                                                val ch = ev.changes.firstOrNull { it.id == down.id }
                                                if (ch == null || ch.changedToUpIgnoreConsumed()) {
                                                    liftedEarly = true
                                                    upTimeMs = ch?.uptimeMillis ?: downTimeMs
                                                    break
                                                }
                                                holdAnchorPos = ch.position
                                                if ((ch.position - downPos).getDistance() > slop) {
                                                    movedTooFar = true
                                                    break
                                                }
                                            }
                                        }

                                        if (enteredPinch) {
                                            runPinchAndPanLoop()
                                            return@awaitEachGesture
                                        }

                                        if (liftedEarly) {
                                            if (isDoubleTapCandidate) {
                                                lastTapUpTimeMs = 0L
                                                val target = PhotoZoomMath.computeDoubleTapTarget(
                                                    currentScale = zoomState.scale,
                                                    tapX = downPos.x,
                                                    tapY = downPos.y,
                                                    viewportWidth = latestViewportW,
                                                    viewportHeight = latestViewportH,
                                                    bitmapWidth = latestBitmapW,
                                                    bitmapHeight = latestBitmapH,
                                                    uiRotationDegrees = latestUiRotation,
                                                )
                                                animateZoomTo(target)
                                            } else {
                                                lastTapUpTimeMs = upTimeMs
                                                lastTapPosition = downPos
                                            }
                                            return@awaitEachGesture
                                        }

                                        if (movedTooFar) {
                                            lastTapUpTimeMs = 0L
                                            // Still catch a staggered 2nd finger for pinch if HorizontalPager hasn't claimed the drag
                                            while (!pagerState.isScrollInProgress) {
                                                val ev = awaitPointerEvent(PointerEventPass.Main)
                                                val pressed = ev.changes.filter { it.pressed }
                                                if (pressed.isEmpty() || ev.changes.any { it.isConsumed }) break
                                                if (pressed.size >= 2) {
                                                    ev.changes.forEach { it.consume() }
                                                    runPinchAndPanLoop()
                                                    return@awaitEachGesture
                                                }
                                            }
                                            return@awaitEachGesture
                                        }

                                        // Hold engaged (220ms): lock pager, show ↕ EV / ↔ WB axis cue, wait for 14dp axis lock
                                        lastTapUpTimeMs = 0L
                                        val targetPhoto = latestPhoto
                                        if (targetPhoto.id != item.id) return@awaitEachGesture
                                        val activePin = latestPinned?.takeIf { it.photoId == targetPhoto.id }
                                        val startEv = activePin?.ev ?: targetPhoto.editEv
                                        val startWb = activePin?.wb ?: targetPhoto.editWb
                                        var continuousEv = startEv
                                        var snappedEv = startEv
                                        var continuousWb = startWb
                                        var snappedWb = startWb
                                        var lockedTool: ViewerEditTool? = null
                                        var accumUiRight = 0f
                                        var accumUiUp = 0f

                                        draftEv = startEv
                                        draftWb = startWb
                                        axisCueAnchorOffset = Offset(holdAnchorPos.x + horizontalPadPx, holdAnchorPos.y)
                                        isChoosingEditAxis = true
                                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)

                                        try {
                                            while (true) {
                                                val ev = awaitPointerEvent(PointerEventPass.Main)
                                                val ch = ev.changes.firstOrNull { it.id == down.id }
                                                if (ch == null || ch.changedToUpIgnoreConsumed() || !ch.pressed) {
                                                    ev.changes.forEach { it.consume() }
                                                    break
                                                }

                                                val delta = ch.position - ch.previousPosition
                                                ev.changes.forEach { it.consume() }

                                                if (delta.x != 0f || delta.y != 0f) {
                                                    val (dUiRight, dUiUp) = PhotoEditMath.projectDragToUiAxes(
                                                        dx = delta.x,
                                                        dy = delta.y,
                                                        uiRotationDegrees = latestUiRotation,
                                                    )

                                                    if (lockedTool == null) {
                                                        accumUiRight += dUiRight
                                                        accumUiUp += dUiUp
                                                        val resolved = PhotoEditMath.resolveAxisLock(
                                                            totalUiRight = accumUiRight,
                                                            totalUiUp = accumUiUp,
                                                            thresholdPx = axisLockThresholdPx,
                                                        )
                                                        if (resolved != null) {
                                                            lockedTool = resolved
                                                            isChoosingEditAxis = false
                                                            lastActiveEditTool = resolved
                                                            activeEditTool = resolved
                                                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                                        }
                                                    } else if (lockedTool == ViewerEditTool.EXPOSURE) {
                                                        continuousEv = (continuousEv + dUiUp * evPerPixel)
                                                            .coerceIn(PhotoEditMath.MIN_EV, PhotoEditMath.MAX_EV)
                                                        val nextSnapped = PhotoEditMath.snapEvWithDetent(continuousEv)
                                                        if (abs(nextSnapped - snappedEv) > 0.01f) {
                                                            val haptic = if (abs(nextSnapped) < 0.01f) {
                                                                HapticFeedbackConstants.KEYBOARD_TAP
                                                            } else {
                                                                HapticFeedbackConstants.CLOCK_TICK
                                                            }
                                                            view.performHapticFeedback(haptic)
                                                            snappedEv = nextSnapped
                                                            draftEv = snappedEv
                                                        }
                                                    } else {
                                                        continuousWb = (continuousWb + dUiRight * wbPerPixel)
                                                            .coerceIn(PhotoEditMath.MIN_WB, PhotoEditMath.MAX_WB)
                                                        val nextSnapped = PhotoEditMath.snapWbWithDetent(continuousWb)
                                                        if (abs(nextSnapped - snappedWb) > 0.5f) {
                                                            val haptic = if (abs(nextSnapped) < 0.5f) {
                                                                HapticFeedbackConstants.KEYBOARD_TAP
                                                            } else {
                                                                HapticFeedbackConstants.CLOCK_TICK
                                                            }
                                                            view.performHapticFeedback(haptic)
                                                            snappedWb = nextSnapped
                                                            draftWb = snappedWb
                                                        }
                                                    }
                                                }
                                            }
                                        } finally {
                                            isChoosingEditAxis = false
                                            activeEditTool = null
                                        }

                                        // Auto-save on release when EV or WB changed (keep live proxy pinned until save finishes)
                                        val evChanged = abs(snappedEv - startEv) >= 0.04f
                                        val wbChanged = abs(snappedWb - startWb) >= 1f
                                        if (evChanged || wbChanged) {
                                            val exactMatch = abs(latestLiveEv - snappedEv) < 0.01f &&
                                                abs(latestLiveWb - snappedWb) < 0.5f
                                            val frozen = if (exactMatch) {
                                                latestLiveBmp?.let { src ->
                                                    runCatching { src.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                                                }
                                            } else {
                                                null
                                            }
                                            pinnedOverride = PinnedOverride(
                                                photoId = targetPhoto.id,
                                                baselineRevision = targetPhoto.editRevision,
                                                ev = snappedEv,
                                                wb = snappedWb,
                                                bitmap = frozen,
                                            )
                                            latestAutoSave(targetPhoto, snappedEv, snappedWb)
                                        }
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            val t = (abs(uiRotation) / 90f).coerceIn(0f, 1f)
                            val targetW = boxMaxWidth + (boxMaxHeight - boxMaxWidth) * t
                            val targetH = boxMaxHeight + (boxMaxWidth - boxMaxHeight) * t
                            if (shownBitmap != null) {
                                Box(
                                    modifier = Modifier
                                        .requiredSize(width = targetW, height = targetH)
                                        .graphicsLayer {
                                            scaleX = zoomState.scale
                                            scaleY = zoomState.scale
                                            rotationZ = uiRotation
                                            translationX = zoomState.offsetX
                                            translationY = zoomState.offsetY
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Image(
                                        bitmap = shownBitmap.asImageBitmap(),
                                        contentDescription = item.filmName,
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                    val videoPath = currentMotionVideoPath
                                    if (isCurrentPage && isPlayingLivePhoto && videoPath != null &&
                                        shownBitmap.width > 0 && shownBitmap.height > 0
                                    ) {
                                        LivePhotoVideoPlayer(
                                            videoPath = videoPath,
                                            onFinished = { isPlayingLivePhoto = false },
                                            modifier = Modifier.aspectRatio(
                                                shownBitmap.width.toFloat() / shownBitmap.height.toFloat()
                                            ),
                                        )
                                    }
                                }
                            } else {
                                Text(
                                    text = "Photo unavailable",
                                    color = colors.muted,
                                    fontSize = 13.sp,
                                    modifier = Modifier.rotateInPlaceWithBounds(uiRotation),
                                )
                            }
                        }
                    }
                }
            }

            // Dedicated LIVE playback pill (top-left of viewport; zero conflict with hold-for-edit or double-tap zoom)
            androidx.compose.animation.AnimatedVisibility(
                visible = currentMotionVideoPath != null && !isEditGestureActive,
                enter = fadeIn(animationSpec = tween(150)),
                exit = fadeOut(animationSpec = tween(150)),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(start = 16.dp, top = 10.dp),
            ) {
                val pillShape = RoundedCornerShape(14.dp)
                val borderTint = if (isPlayingLivePhoto) colors.accent else Color.White.copy(alpha = 0.28f)
                val contentTint = if (isPlayingLivePhoto) colors.accent else Color(0xFFF5F2EC)
                Row(
                    modifier = Modifier
                        .rotateInPlaceWithBounds(uiRotation)
                        .clip(pillShape)
                        .background(Color.Black.copy(alpha = 0.60f))
                        .border(1.dp, borderTint, pillShape)
                        .semantics {
                            contentDescription = if (isPlayingLivePhoto) "Stop Live Photo" else "Play Live Photo"
                            role = Role.Button
                        }
                        .clickable {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            isPlayingLivePhoto = !isPlayingLivePhoto
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    LivePhotoIcon(tint = contentTint, size = 15.dp)
                    Text(
                        text = "LIVE",
                        color = contentTint,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 0.8.sp,
                    )
                }
            }

            // Subtle tappable zoom badge while zoomed in; tap to smoothly reset back to 1x
            androidx.compose.animation.AnimatedVisibility(
                visible = currentZoomScale > PhotoZoomMath.SNAP_TO_FIT_THRESHOLD && !isEditGestureActive,
                enter = fadeIn(animationSpec = tween(150)),
                exit = fadeOut(animationSpec = tween(150)),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp),
            ) {
                val badgeShape = RoundedCornerShape(12.dp)
                Text(
                    text = "%.1f×".format(Locale.US, currentZoomScale.coerceIn(1f, PhotoZoomMath.MAX_SCALE)),
                    color = colors.onBackground,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .rotateInPlaceWithBounds(uiRotation)
                        .clip(badgeShape)
                        .background(colors.overlayScrim)
                        .border(0.75.dp, colors.overlayBorder, badgeShape)
                        .semantics {
                            contentDescription = "Reset zoom"
                            role = Role.Button
                        }
                        .clickable { resetZoomRequestTick++ }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }

            // Unified frosted-glass axis-lock cue + bottom-right quarter-disc EV/WB roulette over the photo
            val activeBackdropBitmap = when {
                activeEditTool != null && livePreviewBitmap != null && liveFrameTick >= 0 -> livePreviewBitmap
                activeOverride?.bitmap != null -> activeOverride.bitmap
                else -> currentPageDisplayBitmap
            }
            AxisLockCueOverlay(
                visible = isChoosingEditAxis,
                anchorOffset = axisCueAnchorOffset,
                uiRotationDegrees = uiRotation,
                backdropBitmap = activeBackdropBitmap,
                modifier = Modifier.fillMaxSize(),
            )
            ExposureRouletteOverlay(
                visible = activeEditTool != null,
                ev = draftEv,
                tool = activeEditTool ?: lastActiveEditTool,
                wb = draftWb,
                backdropBitmap = activeBackdropBitmap,
                backdropTick = liveFrameTick,
                uiRotationDegrees = uiRotation,
                modifier = Modifier.fillMaxSize(),
            )
        }

        val evDisplay = PhotoEditMath.formatEvLabel(displayedEv)
        val wbDisplay = PhotoEditMath.formatWbLabel(displayedWb)
        val showWbReadout = activeEditTool == ViewerEditTool.WHITE_BALANCE || abs(displayedWb) >= 1f
        val wbTint = when {
            displayedWb <= -1f -> if (colors.isDark) Color(0xFF60B3FF) else Color(0xFF1E73BE)
            displayedWb >= 1f -> if (colors.isDark) Color(0xFFF5A542) else Color(0xFFC47D16)
            else -> colors.muted
        }
        val mp = (currentPhoto.width.toLong() * currentPhoto.height) / 1_000_000f
        val shootDateTime = remember(currentPhoto.createdAt) {
            PhotoMetadataFormatter.formatShootDateTime(currentPhoto.createdAt)
        }
        val shootDate = remember(currentPhoto.createdAt) {
            PhotoMetadataFormatter.formatShootDate(currentPhoto.createdAt)
        }
        val shootTime = remember(currentPhoto.createdAt) {
            PhotoMetadataFormatter.formatShootTime(currentPhoto.createdAt)
        }
        val photoLat = currentPhoto.latitude
        val photoLon = currentPhoto.longitude
        val hasLocation = photoLat != null && photoLon != null
        val locationLabel = remember(photoLat, photoLon, currentPhoto.locationName) {
            if (photoLat != null && photoLon != null) {
                currentPhoto.locationName?.takeIf { it.isNotBlank() }
                    ?: PhotoMetadataFormatter.formatCoordinates(photoLat, photoLon)
            } else {
                null
            }
        }

        Crossfade(
            targetState = isLandscape,
            animationSpec = tween(durationMillis = 180),
            label = "viewerBottomChrome",
        ) { landscapeMode ->
            if (!landscapeMode) {
                // Film, EV, Flash, Resolution, Shoot Date/Time, and optional Location caption under the photo
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = currentPhoto.filmName,
                            color = colors.onBackground,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Text(
                            text = evDisplay,
                            color = if (activeEditTool == ViewerEditTool.EXPOSURE || abs(displayedEv) >= 0.05f) {
                                colors.accent
                            } else {
                                colors.muted
                            },
                            fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Medium,
                        )
                        if (showWbReadout) {
                            Text(
                                text = wbDisplay,
                                color = wbTint,
                                fontSize = 13.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        if (currentPhoto.flashStrength >= 0.01f) {
                            Text(
                                text = "FLASH ${(currentPhoto.flashStrength * 100f).roundToInt()}%",
                                color = colors.accent,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        if (currentPhoto.secondNegativePath != null) {
                            Text(
                                text = "2× EXP",
                                color = colors.accent,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        if (currentMotionVideoPath != null) {
                            Text(
                                text = "LIVE",
                                color = colors.accent,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                    Spacer(Modifier.height(3.dp))
                    val hdrBadge = if (currentPhoto.negativeIsHdr) " · 10-bit HDR Negative" else ""
                    Text(
                        text = "${currentPhoto.width}×${currentPhoto.height} (${"%.1f".format(mp)} MP)$hdrBadge",
                        color = colors.muted,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                    Spacer(Modifier.height(4.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DateRange,
                            contentDescription = "Shoot date and time",
                            tint = colors.muted,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = shootDateTime,
                            color = colors.muted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    if (hasLocation && locationLabel != null) {
                        Spacer(Modifier.height(5.dp))
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    openLocationInMaps(
                                        context = context,
                                        latitude = photoLat!!,
                                        longitude = photoLon!!,
                                        label = currentPhoto.locationName,
                                    )
                                }
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.LocationOn,
                                contentDescription = "Photo location",
                                tint = colors.accent,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = locationLabel,
                                color = colors.onBackground.copy(alpha = 0.85f),
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            } else {
                // Landscape side rail occupying the original bottom area:
                // rotated upright showing centered metadata (Share & Delete remain in the top-right bar).
                val railWidth = 112.dp
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(railWidth)
                        .clipToBounds(),
                    contentAlignment = Alignment.Center,
                ) {
                    val railHeight = maxWidth
                    Column(
                        modifier = Modifier
                            .requiredSize(width = railWidth, height = railHeight)
                            .graphicsLayer { rotationZ = landscapeRailAngle.value }
                            .padding(horizontal = 10.dp, vertical = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(
                            text = currentPhoto.filmName,
                            color = colors.onBackground,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = evDisplay,
                            color = if (activeEditTool == ViewerEditTool.EXPOSURE || abs(displayedEv) >= 0.05f) {
                                colors.accent
                            } else {
                                colors.muted
                            },
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Medium,
                            textAlign = TextAlign.Center,
                        )
                        if (showWbReadout) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = wbDisplay,
                                color = wbTint,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                                textAlign = TextAlign.Center,
                            )
                        }
                        if (currentPhoto.flashStrength >= 0.01f) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = "FLASH ${(currentPhoto.flashStrength * 100f).roundToInt()}%",
                                color = colors.accent,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                                textAlign = TextAlign.Center,
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "${currentPhoto.width}×${currentPhoto.height}",
                            color = colors.muted,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = "${"%.1f".format(mp)} MP",
                            color = colors.muted,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            textAlign = TextAlign.Center,
                        )
                        if (currentPhoto.negativeIsHdr) {
                            Text(
                                text = "10-bit HDR",
                                color = colors.muted,
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                textAlign = TextAlign.Center,
                            )
                        }
                        if (currentPhoto.secondNegativePath != null) {
                            Text(
                                text = "2× EXP",
                                color = colors.accent,
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                                textAlign = TextAlign.Center,
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.DateRange,
                                contentDescription = "Shoot date and time",
                                tint = colors.muted,
                                modifier = Modifier.size(11.dp),
                            )
                            Text(
                                text = shootDate,
                                color = colors.muted,
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        Text(
                            text = shootTime,
                            color = colors.muted,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            textAlign = TextAlign.Center,
                        )
                        if (hasLocation && locationLabel != null) {
                            Spacer(Modifier.height(8.dp))
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        openLocationInMaps(
                                            context = context,
                                            latitude = photoLat!!,
                                            longitude = photoLon!!,
                                            label = currentPhoto.locationName,
                                        )
                                    }
                                    .padding(horizontal = 4.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.LocationOn,
                                    contentDescription = "Photo location",
                                    tint = colors.accent,
                                    modifier = Modifier
                                        .padding(top = 1.dp)
                                        .size(12.dp),
                                )
                                Text(
                                    text = locationLabel,
                                    color = colors.onBackground.copy(alpha = 0.85f),
                                    fontSize = 10.sp,
                                    lineHeight = 13.sp,
                                    textAlign = TextAlign.Start,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            containerColor = colors.elevatedSurface,
            titleContentColor = colors.onBackground,
            textContentColor = colors.muted,
            title = { Text("Delete photo?") },
            text = { Text("This deletes both the editable negative in Potato and the exported photo in DCIM/Potato.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    onDelete(currentPhoto)
                }) {
                    Text("Delete", color = colors.danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text("Cancel", color = colors.onBackground)
                }
            },
        )
    }
}

private data class PointerTransformStep(
    val zoomFactor: Float,
    val pan: Offset,
    val centroid: Offset,
)

/**
 * Computes incremental zoom, pan, and centroid strictly across pointers that remained pressed
 * between the previous and current event, avoiding jumps when a finger lands or lifts.
 */
private fun computePointerTransformStep(event: PointerEvent): PointerTransformStep {
    val continuing = event.changes.filter { it.pressed && it.previousPressed }
    if (continuing.isEmpty()) {
        return PointerTransformStep(zoomFactor = 1f, pan = Offset.Zero, centroid = Offset.Zero)
    }
    if (continuing.size == 1) {
        val ch = continuing[0]
        return PointerTransformStep(
            zoomFactor = 1f,
            pan = ch.position - ch.previousPosition,
            centroid = ch.position,
        )
    }
    var prevSum = Offset.Zero
    var currSum = Offset.Zero
    for (ch in continuing) {
        prevSum += ch.previousPosition
        currSum += ch.position
    }
    val invCount = 1f / continuing.size
    val prevCentroid = prevSum * invCount
    val currCentroid = currSum * invCount

    var prevDist = 0f
    var currDist = 0f
    for (ch in continuing) {
        prevDist += (ch.previousPosition - prevCentroid).getDistance()
        currDist += (ch.position - currCentroid).getDistance()
    }
    val zoomFactor = if (prevDist > 1f) currDist / prevDist else 1f
    return PointerTransformStep(
        zoomFactor = zoomFactor,
        pan = currCentroid - prevCentroid,
        centroid = currCentroid,
    )
}

private fun openLocationInMaps(
    context: android.content.Context,
    latitude: Double,
    longitude: Double,
    label: String?,
) {
    val coords = String.format(Locale.US, "%.6f,%.6f", latitude, longitude)
    val query = if (!label.isNullOrBlank()) {
        "$coords(${Uri.encode(label)})"
    } else {
        coords
    }
    val geoUri = Uri.parse("geo:$coords?q=$query")
    val opened = runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, geoUri))
        true
    }.getOrDefault(false)
    if (!opened) {
        val webUri = Uri.parse("https://maps.google.com/?q=$coords")
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, webUri)) }
    }
}

/**
 * Lightweight hardware-decoded Live Photo video player rendered onto a [TextureView] so it
 * participates seamlessly in Compose `graphicsLayer` rotation and zoom transforms.
 */
@Composable
private fun LivePhotoVideoPlayer(
    videoPath: String,
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestOnFinished by rememberUpdatedState(onFinished)
    val playerHolder = remember { arrayOfNulls<MediaPlayer>(1) }
    val surfaceHolder = remember { arrayOfNulls<Surface>(1) }

    DisposableEffect(videoPath) {
        onDispose {
            runCatching {
                playerHolder[0]?.let { mp ->
                    if (mp.isPlaying) mp.stop()
                    mp.release()
                }
            }
            playerHolder[0] = null
            runCatching { surfaceHolder[0]?.release() }
            surfaceHolder[0] = null
        }
    }

    AndroidView(
        factory = { ctx ->
            TextureView(ctx).apply {
                isOpaque = false
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                        runCatching {
                            val surface = Surface(st)
                            surfaceHolder[0] = surface
                            val mp = MediaPlayer().apply {
                                setDataSource(videoPath)
                                setSurface(surface)
                                setOnPreparedListener { start() }
                                setOnCompletionListener { latestOnFinished() }
                                setOnErrorListener { _, _, _ ->
                                    latestOnFinished()
                                    true
                                }
                                prepareAsync()
                            }
                            playerHolder[0] = mp
                        }.onFailure {
                            latestOnFinished()
                        }
                    }

                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        runCatching {
                            playerHolder[0]?.let { mp ->
                                if (mp.isPlaying) mp.stop()
                                mp.release()
                            }
                        }
                        playerHolder[0] = null
                        runCatching { surfaceHolder[0]?.release() }
                        surfaceHolder[0] = null
                        return true
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                }
            }
        },
        modifier = modifier,
    )
}
