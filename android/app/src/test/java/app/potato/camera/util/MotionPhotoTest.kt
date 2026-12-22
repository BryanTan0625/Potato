package app.potato.camera.util

import android.media.MediaCodec
import app.potato.camera.camera.CaptureMode
import app.potato.camera.camera.PhotoRatio
import app.potato.camera.preview.LivePhotoRecorder
import app.potato.camera.preview.LivePhotoRingBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class MotionPhotoTest {

    private fun buildMinimalJpegWithExif(): ByteArray {
        val out = ByteArrayOutputStream()
        // SOI
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        // Fake EXIF APP1 segment ("Exif\0\0" + 4 bytes)
        val exifPayload = "Exif\u0000\u0000TEST".toByteArray(Charsets.US_ASCII)
        val exifLen = exifPayload.size + 2
        out.write(byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (exifLen shr 8).toByte(), (exifLen and 0xFF).toByte()))
        out.write(exifPayload)
        // Fake DQT segment
        out.write(byteArrayOf(0xFF.toByte(), 0xDB.toByte(), 0x00, 0x04, 0x11, 0x22))
        // Fake SOS + scan data + escaped FF 00 + EOI
        out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x04, 0x01, 0x02))
        out.write(byteArrayOf(0xAA.toByte(), 0xFF.toByte(), 0x00, 0xBB.toByte()))
        out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }

    @Test
    fun `buildMotionPhotoXmp includes required Motion Photo V2 namespaces and exact video length`() {
        val xmp = MotionPhotoMuxer.buildMotionPhotoXmp(videoLengthBytes = 123_456L, presentationTimestampUs = 0L)
        assertTrue(xmp.contains("xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\""))
        assertTrue(xmp.contains("xmlns:Container=\"http://ns.google.com/photos/1.0/container/\""))
        assertTrue(xmp.contains("xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\""))
        assertTrue(xmp.contains("GCamera:MotionPhoto=\"1\""))
        assertTrue(xmp.contains("GCamera:MotionPhotoVersion=\"1\""))
        assertTrue(xmp.contains("GCamera:MotionPhotoPresentationTimestampUs=\"0\""))
        assertTrue(xmp.contains("Item:Mime=\"video/mp4\""))
        assertTrue(xmp.contains("Item:Semantic=\"MotionPhoto\""))
        assertTrue(xmp.contains("Item:Length=\"123456\""))
    }

    @Test
    fun `packMotionPhoto embeds XMP APP1 and appends exact MP4 payload cleanly and idempotently`() {
        val dir = Files.createTempDirectory("potato_motion_test").toFile()
        try {
            val stillFile = File(dir, "still.jpg").apply { writeBytes(buildMinimalJpegWithExif()) }
            val mp4Bytes = ByteArray(2048) { idx -> ((idx * 37) and 0xFF).toByte() }
            val mp4File = File(dir, "clip.mp4").apply { writeBytes(mp4Bytes) }
            val packedFile = File(dir, "motion.jpg")

            MotionPhotoMuxer.packMotionPhoto(stillFile, mp4File, packedFile)

            val packed = packedFile.readBytes()
            // Valid JPEG SOI
            assertEquals(0xFF.toByte(), packed[0])
            assertEquals(0xD8.toByte(), packed[1])

            // Primary JPEG ends right where the appended MP4 begins
            val jpegEnd = MotionPhotoMuxer.findPrimaryJpegEnd(packed)
            assertEquals(mp4Bytes.size, packed.size - jpegEnd)
            val extractedMp4 = packed.copyOfRange(jpegEnd, packed.size)
            assertArrayEquals(mp4Bytes, extractedMp4)

            // XMP metadata & original EXIF are both present inside the primary JPEG portion
            val primaryText = String(packed, 0, jpegEnd, Charsets.ISO_8859_1)
            assertTrue(primaryText.contains("Exif\u0000\u0000TEST"))
            assertTrue(primaryText.contains("GCamera:MotionPhoto=\"1\""))
            assertTrue(primaryText.contains("Item:Length=\"${mp4Bytes.size}\""))

            // Re-muxing an already packed Motion Photo strips stale XMP & trailing MP4 cleanly (idempotent)
            val repackedFile = File(dir, "motion_repacked.jpg")
            MotionPhotoMuxer.packMotionPhoto(packedFile, mp4File, repackedFile)
            assertArrayEquals(packed, repackedFile.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `LivePhotoRecorder computes 16-aligned dimensions across all five film ratios`() {
        for (ratio in PhotoRatio.entries) {
            val (w, h) = LivePhotoRecorder.computeVideoDimensions(ratio.portraitAspect)
            assertEquals("width for ${ratio.label} must be 16-aligned", 0, w % 16)
            assertEquals("height for ${ratio.label} must be 16-aligned", 0, h % 16)
            assertTrue(w >= 256 && h >= 256)
            val actualAspect = w.toFloat() / h.toFloat()
            assertTrue(
                "aspect drift too large for ${ratio.label}: got ${w}x${h} ($actualAspect vs ${ratio.portraitAspect})",
                kotlin.math.abs(actualAspect - ratio.portraitAspect) < 0.02f,
            )
        }
        // Exact 4:3 check
        assertEquals(816 to 1088, LivePhotoRecorder.computeVideoDimensions(PhotoRatio.RATIO_4_3.portraitAspect))
    }

    @Test
    fun `LivePhotoRecorder maps device orientation to upright MP4 orientation hints`() {
        assertEquals(0, LivePhotoRecorder.videoOrientationHint(0))
        assertEquals(90, LivePhotoRecorder.videoOrientationHint(270))
        assertEquals(270, LivePhotoRecorder.videoOrientationHint(90))
        assertEquals(180, LivePhotoRecorder.videoOrientationHint(180))
        assertEquals(90, LivePhotoRecorder.videoOrientationHint(-90))
    }

    @Test
    fun `CaptureMode exposes Normal default and clamps scrub indices cleanly`() {
        assertEquals(CaptureMode.NORMAL, CaptureMode.DEFAULT)
        assertTrue(CaptureMode.NORMAL.isDefault)
        assertFalse(CaptureMode.DOUBLE_EXPOSURE.isDefault)
        assertFalse(CaptureMode.LIVE_PHOTO.isDefault)

        assertEquals(0, CaptureMode.clampedIndex(-5f))
        assertEquals(0, CaptureMode.clampedIndex(0.2f))
        assertEquals(1, CaptureMode.clampedIndex(0.8f))
        assertEquals(2, CaptureMode.clampedIndex(2.0f))
        assertEquals(2, CaptureMode.clampedIndex(10f))
    }

    @Test
    fun `LivePhotoRingBuffer slices 1_5s pre and 1_5s post on a clean keyframe with exact midpoint timestamp`() {
        val ring = LivePhotoRingBuffer()
        val frameStepUs = 33_333L // ~30 fps
        val audioStepUs = 23_220L // ~44.1 kHz / 1024 samples
        val shutterPtsUs = 3_000_000L

        // Feed 0 .. 3.0 s before shutter (keyframe every 500 ms = every 15 frames)
        var frameIdx = 0
        while (frameIdx * frameStepUs <= shutterPtsUs) {
            val pts = frameIdx * frameStepUs
            val flags = if (frameIdx % 15 == 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            ring.appendVideo(byteArrayOf(frameIdx.toByte()), pts, flags)
            frameIdx++
        }
        var audioPts = 0L
        while (audioPts <= shutterPtsUs) {
            ring.appendAudio(byteArrayOf(1, 2), audioPts, 0)
            audioPts += audioStepUs
        }

        // Pin at shutter and feed 1.5 s+ post-shutter tail
        ring.pinForCapture()
        while (frameIdx * frameStepUs <= 5_000_000L) {
            val pts = frameIdx * frameStepUs
            val flags = if (frameIdx % 15 == 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            ring.appendVideo(byteArrayOf(frameIdx.toByte()), pts, flags)
            frameIdx++
        }
        while (audioPts <= 5_000_000L) {
            ring.appendAudio(byteArrayOf(3, 4), audioPts, 0)
            audioPts += audioStepUs
        }

        val clip = ring.sliceAroundShutter(shutterPtsUs = shutterPtsUs)
        assertNotNull(clip)
        clip!!

        assertTrue("Clip must start on an H.264 Keyframe", clip.videoSamples.first().isKeyFrame)
        assertEquals(0L, clip.videoSamples.first().ptsUs)
        // Strict monotonic timestamps for both video and audio
        for (i in 1 until clip.videoSamples.size) {
            assertTrue(clip.videoSamples[i].ptsUs > clip.videoSamples[i - 1].ptsUs)
        }
        assertTrue(clip.audioSamples.isNotEmpty())
        for (i in 1 until clip.audioSamples.size) {
            assertTrue(clip.audioSamples[i].ptsUs > clip.audioSamples[i - 1].ptsUs)
        }

        // Pre-shutter should cover >= 1.5 s (keyframe aligned within 500 ms -> 1.5 s .. 2.0 s)
        assertTrue(
            "presentationTimestampUs=${clip.presentationTimestampUs} should be in [1.5s, 2.0s]",
            clip.presentationTimestampUs in 1_500_000L..2_000_000L,
        )
        val totalDurationUs = clip.videoSamples.last().ptsUs
        assertTrue(
            "totalDurationUs=$totalDurationUs should be ~3.0s..3.5s",
            totalDurationUs in 2_950_000L..3_550_000L,
        )
        ring.unpinAfterCapture()
    }

    @Test
    fun `LivePhotoRingBuffer handles short pre-shutter window cleanly right after film switch clear`() {
        val ring = LivePhotoRingBuffer()
        val frameStepUs = 33_333L

        // Feed old film frames, then clear on film switch at t = 2.0 s
        for (i in 0..60) {
            val flags = if (i % 15 == 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            ring.appendVideo(byteArrayOf(0x0A), i * frameStepUs, flags)
        }
        ring.clear()

        // New film starts cleanly with a keyframe at t = 2_000_000 us; user shoots 0.4 s later at 2_400_000 us
        val clearStartUs = 2_000_000L
        val shutterPtsUs = 2_400_000L
        ring.pinForCapture()
        for (i in 0..60) {
            val pts = clearStartUs + i * frameStepUs
            val flags = if (i % 15 == 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            ring.appendVideo(byteArrayOf(0x0B), pts, flags)
        }

        val clip = ring.sliceAroundShutter(shutterPtsUs = shutterPtsUs)
        assertNotNull(clip)
        clip!!
        assertTrue(clip.videoSamples.first().isKeyFrame)
        assertEquals(0x0B.toByte(), clip.videoSamples.first().bytes[0])
        assertEquals(0L, clip.videoSamples.first().ptsUs)
        assertEquals(400_000L, clip.presentationTimestampUs)
        assertTrue(clip.videoSamples.last().ptsUs >= 1_850_000L)
        ring.unpinAfterCapture()
    }

    @Test
    fun `LivePhotoRingBuffer prunes idle history and still captures cleanly after multi-second framing`() {
        val ring = LivePhotoRingBuffer()
        val frameStepUs = 33_333L

        // Idle in Live Photo mode for 10 seconds
        var idx = 0
        while (idx * frameStepUs <= 10_000_000L) {
            val flags = if (idx % 15 == 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            ring.appendVideo(byteArrayOf(1), idx * frameStepUs, flags)
            idx++
        }

        val shutterPtsUs = 10_000_000L
        ring.pinForCapture()
        while (idx * frameStepUs <= 11_600_000L) {
            val flags = if (idx % 15 == 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            ring.appendVideo(byteArrayOf(2), idx * frameStepUs, flags)
            idx++
        }

        val clip = ring.sliceAroundShutter(shutterPtsUs = shutterPtsUs)
        assertNotNull(clip)
        clip!!
        assertTrue(clip.videoSamples.first().isKeyFrame)
        assertTrue(clip.presentationTimestampUs in 1_500_000L..2_000_000L)
        assertTrue(clip.videoSamples.last().ptsUs >= 2_950_000L)
        ring.unpinAfterCapture()
    }
}
