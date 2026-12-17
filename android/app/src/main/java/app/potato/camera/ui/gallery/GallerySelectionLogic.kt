package app.potato.camera.ui.gallery

import app.potato.camera.data.PhotoEntity

enum class DragSelectionAction {
    ADD,
    REMOVE,
}

/**
 * Captures the immutable anchor and baseline state of an active long-press + drag gesture
 * so moving forward expands the contiguous range and backtracking cleanly restores tiles
 * outside the range back to [baselineSelection].
 */
data class DragSelectionSession(
    val anchorIndex: Int,
    val action: DragSelectionAction,
    val baselineSelection: Set<String>,
)

/** Axis-aligned tile bounds in the grid's pointer coordinate space. */
data class GridItemBounds(
    val index: Int,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
)

object GallerySelectionLogic {

    /**
     * Begins a drag-selection session anchored at [anchorIndex].
     * If the anchor item is not currently selected, the drag adds a contiguous range;
     * if it is already selected, the drag removes a contiguous range.
     */
    fun startDragSession(
        photoIds: List<String>,
        anchorIndex: Int,
        currentSelectedIds: Set<String>,
    ): Pair<DragSelectionSession, Set<String>>? {
        val anchorId = photoIds.getOrNull(anchorIndex) ?: return null
        val action = if (anchorId in currentSelectedIds) {
            DragSelectionAction.REMOVE
        } else {
            DragSelectionAction.ADD
        }
        val session = DragSelectionSession(
            anchorIndex = anchorIndex,
            action = action,
            baselineSelection = currentSelectedIds,
        )
        val updated = updateDragSelection(photoIds, session, anchorIndex)
        return session to updated
    }

    /**
     * Recomputes the selected IDs for an active [session] whose finger is currently over [currentIndex].
     */
    fun updateDragSelection(
        photoIds: List<String>,
        session: DragSelectionSession,
        currentIndex: Int,
    ): Set<String> {
        if (photoIds.isEmpty()) return emptySet()
        val clampedAnchor = session.anchorIndex.coerceIn(0, photoIds.lastIndex)
        val clampedCurrent = currentIndex.coerceIn(0, photoIds.lastIndex)
        val start = minOf(clampedAnchor, clampedCurrent)
        val end = maxOf(clampedAnchor, clampedCurrent)
        val rangeIds = photoIds.subList(start, end + 1)
        return when (session.action) {
            DragSelectionAction.ADD -> session.baselineSelection + rangeIds
            DragSelectionAction.REMOVE -> session.baselineSelection - rangeIds.toSet()
        }
    }

    fun togglePhotoSelection(currentSelectedIds: Set<String>, photoId: String): Set<String> =
        if (photoId in currentSelectedIds) {
            currentSelectedIds - photoId
        } else {
            currentSelectedIds + photoId
        }

    fun isAllSelected(photoIds: List<String>, currentSelectedIds: Set<String>): Boolean =
        photoIds.isNotEmpty() && photoIds.all { it in currentSelectedIds }

    /**
     * Selects all photos if any are unselected, or clears selection when all are already selected.
     */
    fun toggleSelectAll(photoIds: List<String>, currentSelectedIds: Set<String>): Set<String> =
        if (isAllSelected(photoIds, currentSelectedIds)) {
            emptySet()
        } else {
            photoIds.toCollection(LinkedHashSet(photoIds.size))
        }

    /** Removes any selected IDs that are no longer present in [photoIds]. */
    fun pruneSelection(currentSelectedIds: Set<String>, photoIds: List<String>): Set<String> {
        if (currentSelectedIds.isEmpty()) return emptySet()
        val valid = photoIds.toHashSet()
        return currentSelectedIds.filterTo(LinkedHashSet()) { it in valid }
    }

    /** Returns the selected [PhotoEntity] items in their current gallery display order. */
    fun selectedPhotosInOrder(photos: List<PhotoEntity>, selectedIds: Set<String>): List<PhotoEntity> =
        if (selectedIds.isEmpty()) emptyList() else photos.filter { it.id in selectedIds }

    /** Returns the item index strictly containing ([x], [y]), or null if outside all tiles. */
    fun findExactHitIndex(x: Float, y: Float, items: List<GridItemBounds>): Int? =
        items.firstOrNull { x in it.left..it.right && y in it.top..it.bottom }?.index

    /**
     * Returns the item index under ([x], [y]), or the nearest visible item by clamped Euclidean
     * distance when dragging across inter-tile gaps or outside viewport edges.
     */
    fun findDragTargetIndex(x: Float, y: Float, items: List<GridItemBounds>): Int? {
        if (items.isEmpty()) return null
        findExactHitIndex(x, y, items)?.let { return it }

        var bestIndex = items.first().index
        var bestDistSq = Float.POSITIVE_INFINITY
        for (item in items) {
            val cx = x.coerceIn(item.left, item.right)
            val cy = y.coerceIn(item.top, item.bottom)
            val dx = x - cx
            val dy = y - cy
            val distSq = dx * dx + dy * dy
            if (distSq < bestDistSq) {
                bestDistSq = distSq
                bestIndex = item.index
            }
        }
        return bestIndex
    }

    /**
     * Computes the vertical scroll delta in pixels for one frame while dragging near the top or
     * bottom edge of the grid viewport. Negative scrolls up; positive scrolls down.
     */
    fun computeEdgeAutoScrollDeltaPx(
        pointerY: Float,
        viewportHeight: Float,
        edgeThresholdPx: Float,
        maxSpeedPxPerSecond: Float,
        dtSeconds: Float,
    ): Float {
        if (viewportHeight <= 0f || edgeThresholdPx <= 0f || maxSpeedPxPerSecond <= 0f || dtSeconds <= 0f) {
            return 0f
        }
        val effectiveThreshold = minOf(edgeThresholdPx, viewportHeight / 2f)
        return when {
            pointerY < effectiveThreshold -> {
                val fraction = ((effectiveThreshold - pointerY) / effectiveThreshold).coerceIn(0f, 1f)
                -(fraction * maxSpeedPxPerSecond * dtSeconds)
            }
            pointerY > viewportHeight - effectiveThreshold -> {
                val fraction = ((pointerY - (viewportHeight - effectiveThreshold)) / effectiveThreshold).coerceIn(0f, 1f)
                fraction * maxSpeedPxPerSecond * dtSeconds
            }
            else -> 0f
        }
    }
}
