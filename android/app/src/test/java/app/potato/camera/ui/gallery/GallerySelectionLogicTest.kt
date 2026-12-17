package app.potato.camera.ui.gallery

import app.potato.camera.data.PhotoEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GallerySelectionLogicTest {

    private val ids = (0 until 9).map { "p$it" }

    private fun fakePhoto(id: String) = PhotoEntity(
        id = id,
        createdAt = 0L,
        negativePath = "/neg/$id.jpg",
        negativeIsHdr = false,
        filmId = "gold-200",
        filmName = "Gold 200",
        captureEv = 0f,
        editEv = 0f,
        maxLongEdge = null,
        width = 4000,
        height = 3000,
        exportUri = "content://media/external/images/media/$id",
        thumbPath = "/thumb/$id.jpg",
    )

    @Test
    fun `drag add selects contiguous forward and backward range and shrinks on backtrack`() {
        val started = GallerySelectionLogic.startDragSession(ids, anchorIndex = 2, currentSelectedIds = emptySet())
        assertNotNull(started)
        val (session, initial) = started!!
        assertEquals(DragSelectionAction.ADD, session.action)
        assertEquals(setOf("p2"), initial)

        // Drag forward to index 5 -> p2..p5 selected
        val expanded = GallerySelectionLogic.updateDragSelection(ids, session, currentIndex = 5)
        assertEquals(setOf("p2", "p3", "p4", "p5"), expanded)

        // Backtrack to index 3 -> p4 and p5 are dropped cleanly
        val shrunk = GallerySelectionLogic.updateDragSelection(ids, session, currentIndex = 3)
        assertEquals(setOf("p2", "p3"), shrunk)

        // Drag backward past anchor to index 0 -> p0..p2 selected
        val reversed = GallerySelectionLogic.updateDragSelection(ids, session, currentIndex = 0)
        assertEquals(setOf("p0", "p1", "p2"), reversed)
    }

    @Test
    fun `second drag preserves baseline selection outside drag range`() {
        val baseline = setOf("p0", "p8")
        val (session, initial) = GallerySelectionLogic.startDragSession(ids, anchorIndex = 3, currentSelectedIds = baseline)!!
        assertEquals(DragSelectionAction.ADD, session.action)
        assertEquals(setOf("p0", "p3", "p8"), initial)

        val dragged = GallerySelectionLogic.updateDragSelection(ids, session, currentIndex = 5)
        assertEquals(setOf("p0", "p3", "p4", "p5", "p8"), dragged)

        val backtracked = GallerySelectionLogic.updateDragSelection(ids, session, currentIndex = 3)
        assertEquals(setOf("p0", "p3", "p8"), backtracked)
    }

    @Test
    fun `drag starting on already selected item removes contiguous range and restores on backtrack`() {
        val baseline = setOf("p1", "p2", "p3", "p4", "p7")
        val (session, initial) = GallerySelectionLogic.startDragSession(ids, anchorIndex = 2, currentSelectedIds = baseline)!!
        assertEquals(DragSelectionAction.REMOVE, session.action)
        assertEquals(setOf("p1", "p3", "p4", "p7"), initial)

        // Drag across p2..p5 -> removes p2, p3, p4 (p5 wasn't selected anyway), keeps p1 and p7
        val removed = GallerySelectionLogic.updateDragSelection(ids, session, currentIndex = 5)
        assertEquals(setOf("p1", "p7"), removed)

        // Backtrack to p3 -> p4 is restored from baseline while p2..p3 stay removed
        val restored = GallerySelectionLogic.updateDragSelection(ids, session, currentIndex = 3)
        assertEquals(setOf("p1", "p4", "p7"), restored)
    }

    @Test
    fun `drag deselecting sole selected item yields empty set`() {
        val (session, initial) = GallerySelectionLogic.startDragSession(ids, anchorIndex = 4, currentSelectedIds = setOf("p4"))!!
        assertEquals(DragSelectionAction.REMOVE, session.action)
        assertEquals(emptySet<String>(), initial)
    }

    @Test
    fun `togglePhotoSelection adds and removes cleanly`() {
        val s1 = GallerySelectionLogic.togglePhotoSelection(emptySet(), "p1")
        assertEquals(setOf("p1"), s1)
        val s2 = GallerySelectionLogic.togglePhotoSelection(s1, "p3")
        assertEquals(setOf("p1", "p3"), s2)
        val s3 = GallerySelectionLogic.togglePhotoSelection(s2, "p1")
        assertEquals(setOf("p3"), s3)
        val s4 = GallerySelectionLogic.togglePhotoSelection(s3, "p3")
        assertTrue(s4.isEmpty())
    }

    @Test
    fun `toggleSelectAll selects all when partial and clears when all selected`() {
        assertFalse(GallerySelectionLogic.isAllSelected(ids, setOf("p0", "p1")))
        val all = GallerySelectionLogic.toggleSelectAll(ids, setOf("p0", "p1"))
        assertEquals(ids.toSet(), all)
        assertTrue(GallerySelectionLogic.isAllSelected(ids, all))

        val cleared = GallerySelectionLogic.toggleSelectAll(ids, all)
        assertTrue(cleared.isEmpty())
    }

    @Test
    fun `pruneSelection drops deleted IDs and selectedPhotosInOrder preserves gallery order`() {
        val photos = listOf("p5", "p2", "p9", "p1").map(::fakePhoto)
        val pruned = GallerySelectionLogic.pruneSelection(setOf("p1", "p99", "p5"), photos.map { it.id })
        assertEquals(setOf("p1", "p5"), pruned)

        val ordered = GallerySelectionLogic.selectedPhotosInOrder(photos, setOf("p1", "p5"))
        assertEquals(listOf("p5", "p1"), ordered.map { it.id })
    }

    @Test
    fun `hit test handles exact tiles inter-tile gaps and out-of-bounds edges`() {
        val items = listOf(
            GridItemBounds(index = 0, left = 0f, top = 0f, right = 100f, bottom = 100f),
            GridItemBounds(index = 1, left = 106f, top = 0f, right = 206f, bottom = 100f),
            GridItemBounds(index = 2, left = 212f, top = 0f, right = 312f, bottom = 100f),
            GridItemBounds(index = 3, left = 0f, top = 106f, right = 100f, bottom = 206f),
        )

        // Exact hits
        assertEquals(0, GallerySelectionLogic.findExactHitIndex(50f, 50f, items))
        assertEquals(3, GallerySelectionLogic.findExactHitIndex(10f, 150f, items))

        // Gap between col 0 and col 1 -> exact is null, drag target snaps to closer tile
        assertNull(GallerySelectionLogic.findExactHitIndex(102f, 50f, items))
        assertEquals(0, GallerySelectionLogic.findDragTargetIndex(102f, 50f, items))
        assertEquals(1, GallerySelectionLogic.findDragTargetIndex(105f, 50f, items))

        // Below partial second row (to the right of index 3) -> snaps cleanly to nearest item
        assertNull(GallerySelectionLogic.findExactHitIndex(250f, 250f, items))
        assertEquals(3, GallerySelectionLogic.findDragTargetIndex(50f, 250f, items))
        assertEquals(2, GallerySelectionLogic.findDragTargetIndex(350f, 50f, items))
    }

    @Test
    fun `edge auto-scroll returns negative near top zero in middle and positive near bottom`() {
        val viewport = 1000f
        val threshold = 100f
        val maxSpeed = 1000f
        val dt = 0.016f

        // Center dead zone -> 0
        assertEquals(0f, GallerySelectionLogic.computeEdgeAutoScrollDeltaPx(500f, viewport, threshold, maxSpeed, dt), 1e-4f)
        assertEquals(0f, GallerySelectionLogic.computeEdgeAutoScrollDeltaPx(100f, viewport, threshold, maxSpeed, dt), 1e-4f)
        assertEquals(0f, GallerySelectionLogic.computeEdgeAutoScrollDeltaPx(900f, viewport, threshold, maxSpeed, dt), 1e-4f)

        // Halfway into top edge -> -50% speed
        assertEquals(-8f, GallerySelectionLogic.computeEdgeAutoScrollDeltaPx(50f, viewport, threshold, maxSpeed, dt), 1e-4f)
        // Above top edge -> clamped to -100% speed
        assertEquals(-16f, GallerySelectionLogic.computeEdgeAutoScrollDeltaPx(-40f, viewport, threshold, maxSpeed, dt), 1e-4f)

        // Halfway into bottom edge -> +50% speed
        assertEquals(8f, GallerySelectionLogic.computeEdgeAutoScrollDeltaPx(950f, viewport, threshold, maxSpeed, dt), 1e-4f)
        // Below bottom edge -> clamped to +100% speed
        assertEquals(16f, GallerySelectionLogic.computeEdgeAutoScrollDeltaPx(1080f, viewport, threshold, maxSpeed, dt), 1e-4f)
    }
}
