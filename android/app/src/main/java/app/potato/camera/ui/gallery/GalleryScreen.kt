package app.potato.camera.ui.gallery

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridLayoutInfo
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.potato.camera.data.PhotoEntity
import app.potato.camera.ui.components.LivePhotoIcon
import app.potato.camera.ui.orientation.LocalUiRotation
import app.potato.camera.ui.theme.PotatoTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs

private val GRID_EDGE_PADDING = 3.dp
private val AUTO_SCROLL_EDGE_THRESHOLD = 72.dp
private val AUTO_SCROLL_MAX_SPEED = 780.dp

@Composable
fun GalleryScreen(
    photos: List<PhotoEntity>,
    onBack: () -> Unit,
    onOpenPhoto: (PhotoEntity) -> Unit,
    onDeletePhotos: (List<PhotoEntity>) -> Unit,
) {
    val colors = PotatoTheme.colors
    val uiRotation = LocalUiRotation.current
    val context = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current

    val gridState = rememberLazyGridState()
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var activeDragSession by remember { mutableStateOf<DragSelectionSession?>(null) }
    var dragPointerOffset by remember { mutableStateOf<Offset?>(null) }
    var lastDragTargetIndex by remember { mutableStateOf<Int?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }

    val currentPhotos by rememberUpdatedState(photos)
    val photoIds = remember(photos) { photos.map { it.id } }

    LaunchedEffect(photoIds) {
        val pruned = GallerySelectionLogic.pruneSelection(selectedIds, photoIds)
        if (pruned != selectedIds) {
            selectedIds = pruned
        }
        if (pruned.isEmpty()) {
            confirmDelete = false
        }
    }

    val isSelectionMode = selectedIds.isNotEmpty() || activeDragSession != null
    val allSelected = remember(photoIds, selectedIds) {
        GallerySelectionLogic.isAllSelected(photoIds, selectedIds)
    }

    BackHandler {
        if (selectedIds.isNotEmpty() || activeDragSession != null) {
            selectedIds = emptySet()
            activeDragSession = null
            dragPointerOffset = null
            lastDragTargetIndex = null
            confirmDelete = false
        } else {
            onBack()
        }
    }

    val gridStartPaddingPx = with(density) { GRID_EDGE_PADDING.toPx() }
    val autoScrollThresholdPx = with(density) { AUTO_SCROLL_EDGE_THRESHOLD.toPx() }
    val autoScrollMaxSpeedPx = with(density) { AUTO_SCROLL_MAX_SPEED.toPx() }

    // Frame-synced edge auto-scroll loop while a long-press drag is active near the top/bottom edges
    LaunchedEffect(activeDragSession != null) {
        if (activeDragSession == null) return@LaunchedEffect
        var prevFrameNanos = withFrameNanos { it }
        while (activeDragSession != null) {
            val frameNanos = withFrameNanos { it }
            val dtSeconds = ((frameNanos - prevFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
            prevFrameNanos = frameNanos

            val session = activeDragSession ?: break
            val pointer = dragPointerOffset ?: continue
            val viewportHeight = gridState.layoutInfo.viewportSize.height.toFloat()
            val scrollDelta = GallerySelectionLogic.computeEdgeAutoScrollDeltaPx(
                pointerY = pointer.y,
                viewportHeight = viewportHeight,
                edgeThresholdPx = autoScrollThresholdPx,
                maxSpeedPxPerSecond = autoScrollMaxSpeedPx,
                dtSeconds = dtSeconds,
            )
            if (scrollDelta != 0f) {
                val consumed = gridState.scrollBy(scrollDelta)
                if (consumed != 0f) {
                    val bounds = gridState.layoutInfo.toItemBounds(gridStartPaddingPx)
                    val targetIndex = GallerySelectionLogic.findDragTargetIndex(pointer.x, pointer.y, bounds)
                    if (targetIndex != null && targetIndex != lastDragTargetIndex) {
                        lastDragTargetIndex = targetIndex
                        selectedIds = GallerySelectionLogic.updateDragSelection(
                            photoIds = currentPhotos.map { it.id },
                            session = session,
                            currentIndex = targetIndex,
                        )
                        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                }
            }
        }
    }

    val bottomGridPadding by animateDpAsState(
        targetValue = if (isSelectionMode) 96.dp else GRID_EDGE_PADDING,
        animationSpec = tween(durationMillis = 180),
        label = "galleryGridBottomPadding",
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = "Back to camera",
                    tint = colors.onBackground,
                    modifier = Modifier.graphicsLayer { rotationZ = uiRotation },
                )
            }
            Text(
                text = "FILM ROLL",
                color = colors.onBackground,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.4.sp,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = "${photos.size} ${if (photos.size == 1) "EXP" else "EXPS"}",
                color = colors.muted,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(end = 14.dp),
            )
        }

        if (photos.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "No exposures yet",
                        color = colors.onBackground,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Photos you shoot stay editable here.",
                        color = colors.muted,
                        fontSize = 13.sp,
                    )
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                LazyVerticalGrid(
                    state = gridState,
                    columns = GridCells.Fixed(3),
                    userScrollEnabled = activeDragSession == null,
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val downPos = down.position
                                val slop = viewConfiguration.touchSlop
                                var movedTooFar = false
                                var liftedEarly = false

                                // Observe Main pass without consuming so normal taps and scrolling work untouched
                                withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                    while (true) {
                                        val ev = awaitPointerEvent(PointerEventPass.Main)
                                        val ch = ev.changes.firstOrNull { it.id == down.id }
                                        if (ch == null || ch.changedToUpIgnoreConsumed() || !ch.pressed) {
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

                                val initialBounds = gridState.layoutInfo.toItemBounds(gridStartPaddingPx)
                                val anchorIndex = GallerySelectionLogic.findExactHitIndex(downPos.x, downPos.y, initialBounds)
                                    ?: return@awaitEachGesture
                                val started = GallerySelectionLogic.startDragSession(
                                    photoIds = currentPhotos.map { it.id },
                                    anchorIndex = anchorIndex,
                                    currentSelectedIds = selectedIds,
                                ) ?: return@awaitEachGesture

                                val (session, initialSelection) = started
                                activeDragSession = session
                                dragPointerOffset = downPos
                                lastDragTargetIndex = anchorIndex
                                selectedIds = initialSelection
                                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)

                                // Consume on Initial pass so neither LazyVerticalGrid scrolling nor child clickable
                                // reacts to the drag or the release after a stationary long-press.
                                try {
                                    while (true) {
                                        val ev = awaitPointerEvent(PointerEventPass.Initial)
                                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                        ch.consume()
                                        if (ch.changedToUpIgnoreConsumed() || !ch.pressed) break

                                        val pos = ch.position
                                        dragPointerOffset = pos
                                        val bounds = gridState.layoutInfo.toItemBounds(gridStartPaddingPx)
                                        val targetIndex = GallerySelectionLogic.findDragTargetIndex(pos.x, pos.y, bounds)
                                        if (targetIndex != null && targetIndex != lastDragTargetIndex) {
                                            lastDragTargetIndex = targetIndex
                                            selectedIds = GallerySelectionLogic.updateDragSelection(
                                                photoIds = currentPhotos.map { it.id },
                                                session = session,
                                                currentIndex = targetIndex,
                                            )
                                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                        }
                                    }
                                } finally {
                                    activeDragSession = null
                                    dragPointerOffset = null
                                    lastDragTargetIndex = null
                                }
                            }
                        },
                    contentPadding = PaddingValues(
                        start = GRID_EDGE_PADDING,
                        top = GRID_EDGE_PADDING,
                        end = GRID_EDGE_PADDING,
                        bottom = bottomGridPadding,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    items(photos, key = { it.id }) { photo ->
                        val isSelected = photo.id in selectedIds
                        GalleryTile(
                            photo = photo,
                            isSelectionMode = isSelectionMode,
                            isSelected = isSelected,
                            uiRotationDegrees = uiRotation,
                            onClick = {
                                if (isSelectionMode) {
                                    selectedIds = GallerySelectionLogic.togglePhotoSelection(selectedIds, photo.id)
                                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                } else {
                                    onOpenPhoto(photo)
                                }
                            },
                        )
                    }
                }

                androidx.compose.animation.AnimatedVisibility(
                    visible = isSelectionMode,
                    enter = slideInVertically(animationSpec = tween(200)) { it } + fadeIn(tween(180)),
                    exit = slideOutVertically(animationSpec = tween(160)) { it } + fadeOut(tween(140)),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 12.dp, vertical = 14.dp),
                ) {
                    GallerySelectionBar(
                        selectedCount = selectedIds.size,
                        allSelected = allSelected,
                        uiRotationDegrees = uiRotation,
                        onClear = {
                            selectedIds = emptySet()
                            activeDragSession = null
                            dragPointerOffset = null
                            lastDragTargetIndex = null
                        },
                        onToggleSelectAll = {
                            selectedIds = GallerySelectionLogic.toggleSelectAll(photoIds, selectedIds)
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        },
                        onShare = {
                            val selected = GallerySelectionLogic.selectedPhotosInOrder(photos, selectedIds)
                            sharePhotos(context, selected)
                        },
                        onDelete = {
                            if (selectedIds.isNotEmpty()) {
                                confirmDelete = true
                            }
                        },
                    )
                }
            }
        }
    }

    if (confirmDelete && selectedIds.isNotEmpty()) {
        val selectedPhotos = GallerySelectionLogic.selectedPhotosInOrder(photos, selectedIds)
        val count = selectedPhotos.size
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            containerColor = colors.elevatedSurface,
            titleContentColor = colors.onBackground,
            textContentColor = colors.muted,
            title = {
                Text(if (count == 1) "Delete photo?" else "Delete $count photos?")
            },
            text = {
                Text(
                    if (count == 1) {
                        "This deletes both the editable negative in Potato and the exported photo in DCIM/Potato."
                    } else {
                        "This deletes both the $count editable negatives in Potato and the exported photos in DCIM/Potato."
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    selectedIds = emptySet()
                    activeDragSession = null
                    dragPointerOffset = null
                    lastDragTargetIndex = null
                    onDeletePhotos(selectedPhotos)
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

private fun LazyGridLayoutInfo.toItemBounds(startPaddingPx: Float): List<GridItemBounds> {
    val topOrigin = -viewportStartOffset.toFloat()
    return visibleItemsInfo.map { item ->
        val left = item.offset.x.toFloat() + startPaddingPx
        val top = item.offset.y.toFloat() + topOrigin
        GridItemBounds(
            index = item.index,
            left = left,
            top = top,
            right = left + item.size.width.toFloat(),
            bottom = top + item.size.height.toFloat(),
        )
    }
}

private fun sharePhotos(context: Context, photos: List<PhotoEntity>) {
    if (photos.isEmpty()) return
    val uris = ArrayList<Uri>(photos.size).apply {
        photos.forEach { add(Uri.parse(it.exportUri)) }
    }
    val intent = if (uris.size == 1) {
        val uri = uris.first()
        Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(null, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    } else {
        val clip = ClipData.newRawUri(null, uris.first()).apply {
            for (i in 1 until uris.size) {
                addItem(ClipData.Item(uris[i]))
            }
        }
        Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "image/jpeg"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
    val chooserTitle = if (uris.size == 1) "Share film photo" else "Share ${uris.size} film photos"
    runCatching {
        context.startActivity(Intent.createChooser(intent, chooserTitle))
    }.onFailure {
        Toast.makeText(context, "Unable to open share sheet", Toast.LENGTH_SHORT).show()
    }
}

private val galleryThumbCache: LruCache<String, Bitmap> = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
}

@Composable
private fun GallerySelectionBar(
    selectedCount: Int,
    allSelected: Boolean,
    uiRotationDegrees: Float,
    onClear: () -> Unit,
    onToggleSelectAll: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = PotatoTheme.colors
    val pillShape = RoundedCornerShape(26.dp)
    val hasSelection = selectedCount > 0

    Row(
        modifier = Modifier
            .shadow(elevation = 12.dp, shape = pillShape, clip = false)
            .clip(pillShape)
            .background(colors.elevatedSurface.copy(alpha = 0.96f))
            .border(1.dp, colors.muted.copy(alpha = 0.25f), pillShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
            )
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        // Close + selected count badge
        val closeShape = RoundedCornerShape(18.dp)
        Row(
            modifier = Modifier
                .clip(closeShape)
                .clickable(onClick = onClear)
                .padding(horizontal = 8.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Close,
                contentDescription = "Exit selection",
                tint = colors.onBackground,
                modifier = Modifier
                    .size(18.dp)
                    .graphicsLayer { rotationZ = uiRotationDegrees },
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.accentFill)
                    .padding(horizontal = 6.dp, vertical = 1.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = selectedCount.toString(),
                    color = colors.onAccentFill,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
            }
        }

        Box(
            modifier = Modifier
                .padding(horizontal = 2.dp)
                .width(1.dp)
                .height(22.dp)
                .background(colors.muted.copy(alpha = 0.22f)),
        )

        SelectionBarAction(
            icon = Icons.Outlined.CheckCircle,
            label = "All",
            tint = if (allSelected) colors.accent else colors.onBackground,
            highlighted = allSelected,
            enabled = true,
            uiRotationDegrees = uiRotationDegrees,
            contentDescription = if (allSelected) "Deselect all photos" else "Select all photos",
            onClick = onToggleSelectAll,
        )

        SelectionBarAction(
            icon = Icons.Outlined.Share,
            label = "Share",
            tint = colors.onBackground,
            highlighted = false,
            enabled = hasSelection,
            uiRotationDegrees = uiRotationDegrees,
            contentDescription = "Share selected photos",
            onClick = onShare,
        )

        SelectionBarAction(
            icon = Icons.Outlined.Delete,
            label = "Delete",
            tint = colors.danger,
            highlighted = false,
            enabled = hasSelection,
            uiRotationDegrees = uiRotationDegrees,
            contentDescription = "Delete selected photos",
            onClick = onDelete,
        )
    }
}

@Composable
private fun SelectionBarAction(
    icon: ImageVector,
    label: String,
    tint: Color,
    highlighted: Boolean,
    enabled: Boolean,
    uiRotationDegrees: Float,
    contentDescription: String,
    onClick: () -> Unit,
) {
    val colors = PotatoTheme.colors
    val itemShape = RoundedCornerShape(18.dp)
    val bgColor = if (highlighted) colors.accent.copy(alpha = 0.14f) else Color.Transparent

    Row(
        modifier = Modifier
            .clip(itemShape)
            .background(bgColor)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 7.dp)
            .graphicsLayer { alpha = if (enabled) 1f else 0.4f },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier
                .size(18.dp)
                .graphicsLayer { rotationZ = uiRotationDegrees },
        )
        Text(
            text = label,
            color = tint,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun GalleryTile(
    photo: PhotoEntity,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    uiRotationDegrees: Float,
    onClick: () -> Unit,
) {
    val colors = PotatoTheme.colors
    val cacheKey = "${photo.thumbPath}:${photo.editRevision}"
    var thumb by remember(cacheKey) { mutableStateOf(galleryThumbCache.get(cacheKey)) }
    var loadFailed by remember(cacheKey) { mutableStateOf(false) }
    LaunchedEffect(cacheKey) {
        if (thumb == null) {
            val decoded = withContext(Dispatchers.IO) {
                BitmapFactory.decodeFile(photo.thumbPath)
            }
            if (decoded != null) {
                galleryThumbCache.put(cacheKey, decoded)
                thumb = decoded
                loadFailed = false
            } else {
                loadFailed = true
            }
        }
    }

    val tileScale by animateFloatAsState(
        targetValue = if (isSelected) 0.88f else 1f,
        animationSpec = tween(durationMillis = 160),
        label = "galleryTileScale",
    )
    val tileCorner by animateDpAsState(
        targetValue = if (isSelected) 8.dp else 0.dp,
        animationSpec = tween(durationMillis = 160),
        label = "galleryTileCorner",
    )
    val backdropColor by animateColorAsState(
        targetValue = if (isSelected) colors.accent.copy(alpha = 0.16f) else colors.surface,
        animationSpec = tween(durationMillis = 160),
        label = "galleryTileBackdrop",
    )
    val tileShape = RoundedCornerShape(tileCorner)

    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clipToBounds()
            .background(backdropColor)
            .clickable(onClick = onClick),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = tileScale
                    scaleY = tileScale
                    rotationZ = uiRotationDegrees
                }
                .clip(tileShape)
                .then(
                    if (isSelected) {
                        Modifier.border(2.dp, colors.accent, tileShape)
                    } else {
                        Modifier
                    }
                ),
        ) {
            val loadedThumb = thumb
            if (loadedThumb != null) {
                Image(
                    bitmap = loadedThumb.asImageBitmap(),
                    contentDescription = photo.filmName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else if (loadFailed) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "Unavailable",
                        color = colors.muted,
                        fontSize = 10.sp,
                    )
                }
            }

            if (photo.motionVideoPath != null && !isSelectionMode) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(5.dp)
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.56f)),
                    contentAlignment = Alignment.Center,
                ) {
                    LivePhotoIcon(tint = Color(0xFFF5F2EC), size = 14.dp)
                }
            }

            // Bottom caption badge showing film name, post-shot EV, and WB indicator dot if adjusted
            val badgeShape = RoundedCornerShape(4.dp)
            Row(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(5.dp)
                    .clip(badgeShape)
                    .background(colors.overlayScrim)
                    .border(0.5.dp, colors.overlayBorder, badgeShape)
                    .padding(horizontal = 5.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = photo.filmName,
                    color = colors.onBackground,
                    fontSize = 9.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (abs(photo.editEv) >= 0.05f) {
                    Text(
                        text = "%+.1f".format(Locale.US, photo.editEv),
                        color = colors.accent,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                    )
                }
                if (abs(photo.editWb) >= 1f) {
                    val wbDotColor = if (photo.editWb < 0f) {
                        if (colors.isDark) Color(0xFF60B3FF) else Color(0xFF1E73BE)
                    } else {
                        if (colors.isDark) Color(0xFFF5A542) else Color(0xFFC47D16)
                    }
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(wbDotColor),
                    )
                }
            }

            // Top-right selection badge (diagonally opposite film badge across all UI rotations)
            AnimatedVisibility(
                visible = isSelectionMode,
                enter = fadeIn(tween(140)) + scaleIn(tween(140), initialScale = 0.7f),
                exit = fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.7f),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp),
            ) {
                if (isSelected) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(colors.accentFill)
                            .border(1.5.dp, colors.background, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Check,
                            contentDescription = "Selected",
                            tint = colors.onAccentFill,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.32f))
                            .border(1.5.dp, Color.White.copy(alpha = 0.88f), CircleShape),
                    )
                }
            }
        }
    }
}
