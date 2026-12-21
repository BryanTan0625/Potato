package app.potato.camera.camera

import app.potato.camera.ui.camera.verticalCameraSwitchDirection
import org.junit.Assert.assertEquals
import org.junit.Test

class FrontCameraLogicTest {

    @Test
    fun backCameraJpegOrientationMatchesAdditiveFormula() {
        assertEquals(90, CameraController.jpegOrientation(90, 0, isFrontFacing = false))
        assertEquals(180, CameraController.jpegOrientation(90, 90, isFrontFacing = false))
        assertEquals(270, CameraController.jpegOrientation(90, 180, isFrontFacing = false))
        assertEquals(0, CameraController.jpegOrientation(90, 270, isFrontFacing = false))
    }

    @Test
    fun frontCameraJpegOrientationMatchesSubtractiveFormula() {
        assertEquals(270, CameraController.jpegOrientation(270, 0, isFrontFacing = true))
        assertEquals(180, CameraController.jpegOrientation(270, 90, isFrontFacing = true))
        assertEquals(90, CameraController.jpegOrientation(270, 180, isFrontFacing = true))
        assertEquals(0, CameraController.jpegOrientation(270, 270, isFrontFacing = true))
    }

    @Test
    fun frontCameraMeteringMirrorsHorizontalCoordinate() {
        // Center stays centered for both front and back sensors
        val (bcU, bcV) = CameraController.mapViewToSensorCoords(0.5f, 0.5f, 90, isFrontFacing = false)
        assertEquals(0.5f, bcU, 1e-5f)
        assertEquals(0.5f, bcV, 1e-5f)

        val (fcU, fcV) = CameraController.mapViewToSensorCoords(0.5f, 0.5f, 270, isFrontFacing = true)
        assertEquals(0.5f, fcU, 1e-5f)
        assertEquals(0.5f, fcV, 1e-5f)

        // Front sensor (270 deg) with mirrored preview:
        // Top-right tap (viewX=0.8, viewY=0.1) maps to u = 1 - viewY = 0.9, v = 1 - viewX = 0.2
        val (u, v) = CameraController.mapViewToSensorCoords(0.8f, 0.1f, 270, isFrontFacing = true)
        assertEquals(0.9f, u, 1e-5f)
        assertEquals(0.2f, v, 1e-5f)

        // Back sensor (90 deg) unmirrored:
        // Top-right tap (viewX=0.8, viewY=0.1) maps to u = viewY = 0.1, v = 1 - viewX = 0.2
        val (bu, bv) = CameraController.mapViewToSensorCoords(0.8f, 0.1f, 90, isFrontFacing = false)
        assertEquals(0.1f, bu, 1e-5f)
        assertEquals(0.2f, bv, 1e-5f)
    }

    @Test
    fun verticalCameraSwitchAcceptsUpAndDownSwipesAndRejectsOthers() {
        val threshold = 150f
        // Upward swipes return +1
        assertEquals(1, verticalCameraSwitchDirection(dxPx = 0f, dyPx = -160f, thresholdPx = threshold))
        assertEquals(1, verticalCameraSwitchDirection(dxPx = 60f, dyPx = -180f, thresholdPx = threshold))
        assertEquals(1, verticalCameraSwitchDirection(dxPx = -80f, dyPx = -200f, thresholdPx = threshold))

        // Downward swipes return -1
        assertEquals(-1, verticalCameraSwitchDirection(dxPx = 0f, dyPx = 160f, thresholdPx = threshold))
        assertEquals(-1, verticalCameraSwitchDirection(dxPx = -50f, dyPx = 220f, thresholdPx = threshold))
        assertEquals(-1, verticalCameraSwitchDirection(dxPx = 75f, dyPx = 190f, thresholdPx = threshold))

        // Below threshold (both directions)
        assertEquals(0, verticalCameraSwitchDirection(dxPx = 0f, dyPx = -149f, thresholdPx = threshold))
        assertEquals(0, verticalCameraSwitchDirection(dxPx = 0f, dyPx = 149f, thresholdPx = threshold))
        // Horizontal swipes
        assertEquals(0, verticalCameraSwitchDirection(dxPx = 240f, dyPx = -40f, thresholdPx = threshold))
        assertEquals(0, verticalCameraSwitchDirection(dxPx = -240f, dyPx = 40f, thresholdPx = threshold))
        // Shallow diagonals (too horizontal)
        assertEquals(0, verticalCameraSwitchDirection(dxPx = 140f, dyPx = -160f, thresholdPx = threshold))
        assertEquals(0, verticalCameraSwitchDirection(dxPx = -140f, dyPx = 160f, thresholdPx = threshold))
    }
}
