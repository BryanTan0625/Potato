package app.potato.camera.ui.gallery

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.potato.camera.camera.PhotoRatio
import app.potato.camera.data.PhotoEntity
import app.potato.camera.ui.components.ExposureRouletteOverlay
import app.potato.camera.ui.orientation.LocalUiRotation
import app.potato.camera.ui.orientation.LocalUiTargetRotation
import app.potato.camera.ui.orientation.rotateInPlaceWithBounds
import app.potato.camera.ui.theme.PotatoTheme
import app.potato.camera.util.PhotoMetadataFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import uniffi.potato_core.EditSession
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private const val HOLD_ENGAGE_MS = 220L
private const val ZERO_MAGNETIC_HALF_EV = 0.14f
private const val INV_SQRT_2 = 0.70710677f

/** Holds the target EV + frozen preview after release until the newly saved full-res bitmap loads. */
private data class PinnedOverride(
    val photoId: String,
    val baselineRevision: Int,
    val ev: Float,
    val bitmap: Bitmap?,
)

@Composable
fun PhotoViewerScreen(
    photos: List<PhotoEntity>,
    initialPhotoId: String,
    savingPhotoIds: Set<String>,
    loadDisplayBitmap: (PhotoEntity) -> Bitmap?,
    onBack: () -> Unit,
    onAutoSaveExposure: (PhotoEntity, Float) -> Unit,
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

    // --- Inline press-and-hold exposure roulette state ---
    var isAdjustingExposure by remember { mutableStateOf(false) }
    var draftEv by remember(currentPhoto.id) { mutableFloatStateOf(currentPhoto.editEv) }
    var livePreviewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var liveRenderedEv by remember { mutableFloatStateOf(Float.NaN) }
    var liveFrameTick by remember { mutableIntStateOf(0) }
    var pinnedOverride by remember { mutableStateOf<PinnedOverride?>(null) }
    var currentPageDisplayBitmap by remember(currentPhoto.id) { mutableStateOf<Bitmap?>(null) }
    val actionsAlpha by animateFloatAsState(
        targetValue = if (isAdjustingExposure) 0.35f else 1f,
        animationSpec = tween(durationMillis = 150),
        label = "viewerActionsAlpha",
    )

    // Single coroutine owns the entire EditSession lifecycle (open -> render -> destroy) so native
    // destroy() can never race with an in-flight renderPreview() FFI call on Dispatchers.Default.
    LaunchedEffect(currentPhoto.id) {
        val sessionPhotoId = currentPhoto.id
        isAdjustingExposure = false
        livePreviewBitmap = null
        liveRenderedEv = Float.NaN
        val pinned = pinnedOverride
        draftEv = if (pinned != null && pinned.photoId == sessionPhotoId && pinned.baselineRevision == currentPhoto.editRevision) {
            pinned.ev
        } else {
            currentPhoto.editEv
        }

        var session: EditSession? = null
        try {
            session = withContext(Dispatchers.Default) {
                EditSession.open(
                    negativePath = currentPhoto.negativePath,
                    filmId = currentPhoto.filmId,
                    maxPreviewEdge = 1440u,
                    depthMapPath = currentPhoto.depthMapPath,
                    aspectRatio = PhotoRatio.fromRaw(currentPhoto.aspectRatio).longOverShort,
                )
            }
            val w = session.width().toInt()
            val h = session.height().toInt()
            if (w <= 0 || h <= 0) return@LaunchedEffect

            val buffers = arrayOf(
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888),
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888),
            )
            var slot = 0

            // Conflated live preview render loop: renders while actively dragging AND ensures the exact
            // final released EV finishes rendering into pinnedOverride even on rapid flick-release.
            snapshotFlow {
                val pin = pinnedOverride?.takeIf { it.photoId == sessionPhotoId }
                when {
                    isAdjustingExposure -> true to draftEv
                    pin != null && (pin.bitmap == null || abs(liveRenderedEv - pin.ev) > 0.01f) -> true to pin.ev
                    else -> false to 0f
                }
            }.collectLatest { (needRender, ev) ->
                if (!needRender) return@collectLatest
                val target = buffers[slot]
                val flashStrength = currentPhoto.flashStrength
                withContext(Dispatchers.Default) {
                    val frame = session.renderPreview(ev, flashStrength)
                    target.copyPixelsFromBuffer(ByteBuffer.wrap(frame.rgbaBytes))
                }
                slot = 1 - slot
                livePreviewBitmap = target
                liveRenderedEv = ev
                liveFrameTick++

                val curPin = pinnedOverride
                if (!isAdjustingExposure && curPin != null && curPin.photoId == sessionPhotoId && abs(curPin.ev - ev) < 0.01f) {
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
            val toDestroy = session
            if (toDestroy != null) {
                withContext(NonCancellable + Dispatchers.Default) {
                    runCatching { toDestroy.destroy() }
                }
            }
        }
    }

    val evPerPixel = remember(density) { 4.0f / with(density) { 300.dp.toPx() } }
    val latestPhoto by rememberUpdatedState(currentPhoto)
    val latestPinned by rememberUpdatedState(pinnedOverride)
    val latestLiveBmp by rememberUpdatedState(livePreviewBitmap)
    val latestLiveEv by rememberUpdatedState(liveRenderedEv)
    val latestAutoSave by rememberUpdatedState(onAutoSaveExposure)

    val activeOverride = pinnedOverride?.takeIf { it.photoId == currentPhoto.id }
    val displayedEv = when {
        isAdjustingExposure -> draftEv
        activeOverride != null -> activeOverride.ev
        else -> currentPhoto.editEv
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
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            context.startActivity(Intent.createChooser(share, "Share film photo"))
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

        // Swipeable full-screen photo pager + translucent bottom-right quarter-arc exposure roulette
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            HorizontalPager(
                state = pagerState,
                userScrollEnabled = !isAdjustingExposure,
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
                    isCurrentPage && isAdjustingExposure && livePreviewBitmap != null && liveFrameTick >= 0 ->
                        livePreviewBitmap
                    pageOverride?.bitmap != null -> pageOverride.bitmap
                    else -> bmp
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 8.dp)
                        .pointerInput(item.id) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val downPos = down.position
                                val slop = viewConfiguration.touchSlop
                                var movedTooFar = false
                                var liftedEarly = false

                                // Wait 220 ms without consuming so quick horizontal swipes pass straight to HorizontalPager
                                withTimeoutOrNull(HOLD_ENGAGE_MS) {
                                    while (true) {
                                        val ev = awaitPointerEvent(PointerEventPass.Main)
                                        val ch = ev.changes.firstOrNull { it.id == down.id }
                                        if (ch == null || ch.changedToUpIgnoreConsumed()) {
                                            liftedEarly = true
                                            break
                                        }
                                        if ((ch.position - downPos).getDistance() > slop) {
                                            movedTooFar = true
                                            break
                                        }
                                    }
                                }
                                if (liftedEarly || movedTooFar) return@awaitEachGesture

                                // Hold engaged: lock pager, show translucent bottom-right roulette, track continuous drag
                                val targetPhoto = latestPhoto
                                if (targetPhoto.id != item.id) return@awaitEachGesture
                                val activePin = latestPinned?.takeIf { it.photoId == targetPhoto.id }
                                val startEv = activePin?.ev ?: targetPhoto.editEv
                                var continuousEv = startEv
                                var snappedEv = startEv

                                draftEv = startEv
                                isAdjustingExposure = true
                                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)

                                try {
                                    while (true) {
                                        val ev = awaitPointerEvent(PointerEventPass.Main)
                                        val ch = ev.changes.firstOrNull { it.id == down.id }
                                        if (ch == null || !ch.pressed) break

                                        val delta = ch.position - ch.previousPosition
                                        ch.consume()

                                        if (delta.x != 0f || delta.y != 0f) {
                                            // Clockwise tangent of bottom-right quarter-arc: up & right = +EV, down & left = -EV
                                            val tangentPx = (delta.x - delta.y) * INV_SQRT_2
                                            continuousEv = (continuousEv + tangentPx * evPerPixel).coerceIn(-2.0f, 2.0f)

                                            // Magnetic 0.0 EV detent + 1/3-stop increments
                                            val nextSnapped = if (abs(continuousEv) < ZERO_MAGNETIC_HALF_EV) {
                                                0f
                                            } else {
                                                ((continuousEv * 3f).roundToInt() / 3f).coerceIn(-2.0f, 2.0f)
                                            }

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
                                        }
                                    }
                                } finally {
                                    isAdjustingExposure = false
                                }

                                // Auto-save on release when EV actually changed (keep live proxy pinned until save finishes)
                                if (abs(snappedEv - startEv) >= 0.04f) {
                                    val exactMatch = abs(latestLiveEv - snappedEv) < 0.01f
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
                                        bitmap = frozen,
                                    )
                                    latestAutoSave(targetPhoto, snappedEv)
                                }
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxSize()
                            .clipToBounds(),
                        contentAlignment = Alignment.Center,
                    ) {
                        val t = (abs(uiRotation) / 90f).coerceIn(0f, 1f)
                        val targetW = maxWidth + (maxHeight - maxWidth) * t
                        val targetH = maxHeight + (maxWidth - maxHeight) * t
                        shownBitmap?.let {
                            Image(
                                bitmap = it.asImageBitmap(),
                                contentDescription = item.filmName,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .requiredSize(width = targetW, height = targetH)
                                    .graphicsLayer { rotationZ = uiRotation },
                            )
                        }
                    }
                }
            }

            // Unified frosted-glass bottom-right quarter-disc exposure roulette overlaid on top of the photo
            val activeBackdropBitmap = when {
                isAdjustingExposure && livePreviewBitmap != null && liveFrameTick >= 0 -> livePreviewBitmap
                activeOverride?.bitmap != null -> activeOverride.bitmap
                else -> currentPageDisplayBitmap
            }
            ExposureRouletteOverlay(
                visible = isAdjustingExposure,
                ev = draftEv,
                backdropBitmap = activeBackdropBitmap,
                backdropTick = liveFrameTick,
                uiRotationDegrees = uiRotation,
                modifier = Modifier.fillMaxSize(),
            )
        }

        val evDisplay = if (abs(displayedEv) < 0.05f) "EV 0.0" else "EV %+.1f".format(Locale.US, displayedEv)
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
                        )
                        Text(
                            text = evDisplay,
                            color = if (isAdjustingExposure || abs(displayedEv) >= 0.05f) colors.accent else colors.muted,
                            fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Medium,
                        )
                        if (currentPhoto.flashStrength >= 0.01f) {
                            Text(
                                text = "FLASH ${(currentPhoto.flashStrength * 100f).roundToInt()}%",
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
                            color = if (isAdjustingExposure || abs(displayedEv) >= 0.05f) colors.accent else colors.muted,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Medium,
                            textAlign = TextAlign.Center,
                        )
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
