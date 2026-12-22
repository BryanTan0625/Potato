package app.potato.camera.preview

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.util.Log
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig as KhronosEGLConfig
import javax.microedition.khronos.egl.EGLDisplay as KhronosEGLDisplay
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Custom [GLSurfaceView.EGLConfigChooser] that prefers an OpenGL ES 3 RGBA8888 config with
 * `EGL_RECORDABLE_ANDROID` (`0x3142`) enabled so [LivePhotoRecorder] can bind a
 * `MediaCodec.createInputSurface()` window surface on any Android GPU, falling back cleanly
 * to standard ES3 RGBA8888 if the extension attribute is unsupported.
 */
class RecordableEglConfigChooser : GLSurfaceView.EGLConfigChooser {
    override fun chooseConfig(egl: EGL10, display: KhronosEGLDisplay): KhronosEGLConfig {
        val recordableSpec = intArrayOf(
            EGL10.EGL_RED_SIZE, 8,
            EGL10.EGL_GREEN_SIZE, 8,
            EGL10.EGL_BLUE_SIZE, 8,
            EGL10.EGL_ALPHA_SIZE, 8,
            EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL10.EGL_NONE,
        )
        chooseFirst(egl, display, recordableSpec)?.let { return it }

        val fallbackSpec = intArrayOf(
            EGL10.EGL_RED_SIZE, 8,
            EGL10.EGL_GREEN_SIZE, 8,
            EGL10.EGL_BLUE_SIZE, 8,
            EGL10.EGL_ALPHA_SIZE, 8,
            EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
            EGL10.EGL_NONE,
        )
        chooseFirst(egl, display, fallbackSpec)?.let { return it }

        throw IllegalStateException("No compatible OpenGL ES 3 EGLConfig found")
    }

    private fun chooseFirst(egl: EGL10, display: KhronosEGLDisplay, spec: IntArray): KhronosEGLConfig? {
        val count = IntArray(1)
        if (!egl.eglChooseConfig(display, spec, null, 0, count) || count[0] <= 0) return null
        val configs = arrayOfNulls<KhronosEGLConfig>(count[0])
        if (!egl.eglChooseConfig(display, spec, configs, configs.size, count)) return null
        return configs.firstOrNull { it != null }
    }

    companion object {
        private const val EGL_OPENGL_ES3_BIT = 0x0040
        private const val EGL_RECORDABLE_ANDROID = 0x3142
    }
}

/**
 * Result of exporting a sliced Live Photo clip (`~1.5 s pre-shutter + 1.5 s post-shutter`) to an
 * MP4 file, paired with the exact microsecond timestamp of the still shutter inside that clip.
 */
data class ExportedLiveClip(
    val file: File,
    val presentationTimestampUs: Long,
)

/**
 * Continuous rolling hardware-accelerated Live Photo recorder (`video/avc` + optional
 * `audio/mp4a-latm`) driven directly from [FilmPreviewRenderer]'s OpenGL ES 3.0 render thread.
 *
 * While active in Live Photo mode, encoded H.264/AAC packets continuously feed [LivePhotoRingBuffer]
 * in RAM (~2–4 MB). On shutter press, the caller pins the buffer with [markShutterAndPin], waits
 * [POST_SHUTTER_DURATION_MS] (1.5 s), and invokes [exportClip] to slice and mux a clean ~3.0 s MP4
 * (`1.5 s before + 1.5 s after`) starting on an H.264 Keyframe without stopping the rolling encoder.
 */
class LivePhotoRecorder(
    val videoWidth: Int,
    val videoHeight: Int,
    val recordAudio: Boolean,
) {
    private val running = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val encodedVideoFrames = AtomicInteger(0)
    private val syncFramePending = AtomicBoolean(false)

    private val ringBuffer = LivePhotoRingBuffer()
    private val formatLock = Any()
    private var videoOutputFormat: MediaFormat? = null
    private var audioOutputFormat: MediaFormat? = null

    private var videoEncoder: MediaCodec? = null
    private var videoInputSurface: Surface? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var expectAudio = recordAudio

    // GL-thread-only EGL state (synchronized with stop() so surface/codec release never races drawing)
    private val glLock = Any()
    private var encoderEglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    @Volatile private var startTimeNs: Long = 0L
    private var lastSyncFrameRequestNs: Long = 0L

    private var videoDrainThread: Thread? = null
    private var audioThread: Thread? = null
    private val drainDoneLatch = CountDownLatch(1)
    private val audioDoneLatch = CountDownLatch(1)

    val isRunning: Boolean
        get() = running.get() && !stopped.get()

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        return try {
            val videoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, videoWidth, videoHeight).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BITRATE_BPS)
                setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val vCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            vCodec.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurf = vCodec.createInputSurface()
            vCodec.start()
            videoEncoder = vCodec
            videoInputSurface = inputSurf

            if (expectAudio) {
                if (!initAudioLocked()) {
                    expectAudio = false
                }
            }

            val now = System.nanoTime()
            startTimeNs = now
            lastSyncFrameRequestNs = now
            running.set(true)

            videoDrainThread = Thread({ drainVideoLoop(vCodec) }, "PotatoLiveVideo").apply { start() }
            if (expectAudio) {
                audioThread = Thread({ captureAndEncodeAudioLoop() }, "PotatoLiveAudio").apply { start() }
            } else {
                audioDoneLatch.countDown()
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "LivePhotoRecorder.start() failed", e)
            stop()
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun initAudioLocked(): Boolean {
        return try {
            val minBuf = AudioRecord.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) return false
            val rec = AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER,
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, AUDIO_CHUNK_BYTES * 4),
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                return false
            }

            val aFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                AUDIO_SAMPLE_RATE,
                1,
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE_BPS)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AUDIO_CHUNK_BYTES * 2)
            }
            val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            aCodec.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aCodec.start()
            rec.startRecording()

            audioRecord = rec
            audioEncoder = aCodec
            true
        } catch (e: Exception) {
            Log.w(TAG, "Audio init failed; falling back to silent Live Photo: ${e.message}")
            releaseAudioQuietly()
            false
        }
    }

    /** Returns the current monotonic stream timestamp in microseconds. */
    fun currentPtsUs(): Long = ((System.nanoTime() - startTimeNs) / 1_000L).coerceAtLeast(0L)

    /**
     * Drops buffered pre-shutter history (e.g., after switching film stock) and requests an
     * immediate H.264 sync frame on the next rendered frame so the buffer restarts cleanly.
     */
    fun clearRingBuffer() {
        ringBuffer.clear()
        syncFramePending.set(true)
    }

    /**
     * Marks the exact shutter moment in stream microseconds and pins pre-shutter samples so they
     * are not pruned while collecting the 1.5 s post-shutter tail. Must be paired with
     * [unpinAfterCapture] once [exportClip] completes.
     */
    fun markShutterAndPin(): Long {
        ringBuffer.pinForCapture()
        return currentPtsUs()
    }

    /** Releases a capture pin and trims the rolling ring buffer back to its idle retention window. */
    fun unpinAfterCapture() {
        ringBuffer.unpinAfterCapture()
    }

    /**
     * Slices `[shutterPtsUs - 1.5s .. shutterPtsUs + 1.5s]` from the rolling ring buffer and muxes
     * a standalone MP4 at [outputFile] with the shot's [orientationHint]. The rolling encoder keeps
     * running undisturbed for subsequent shots.
     */
    fun exportClip(
        outputFile: File,
        shutterPtsUs: Long,
        orientationHint: Int,
    ): ExportedLiveClip? {
        val vFormat: MediaFormat
        val aFormat: MediaFormat?
        synchronized(formatLock) {
            vFormat = videoOutputFormat ?: return null
            aFormat = audioOutputFormat
        }
        val clip = ringBuffer.sliceAroundShutter(
            shutterPtsUs = shutterPtsUs,
            preDurationUs = PRE_SHUTTER_DURATION_US,
            postDurationUs = POST_SHUTTER_DURATION_US,
        ) ?: return null

        var muxer: MediaMuxer? = null
        var muxerStarted = false
        return try {
            outputFile.parentFile?.mkdirs()
            val m = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            m.setOrientationHint(orientationHint)
            val vTrack = m.addTrack(vFormat)
            val aTrack = if (aFormat != null && clip.audioSamples.isNotEmpty()) {
                m.addTrack(aFormat)
            } else {
                -1
            }
            m.start()
            muxerStarted = true

            val info = MediaCodec.BufferInfo()
            for (sample in clip.videoSamples) {
                val buf = ByteBuffer.wrap(sample.bytes)
                info.set(0, sample.bytes.size, sample.ptsUs, sample.flags)
                m.writeSampleData(vTrack, buf, info)
            }
            if (aTrack >= 0) {
                for (sample in clip.audioSamples) {
                    val buf = ByteBuffer.wrap(sample.bytes)
                    info.set(0, sample.bytes.size, sample.ptsUs, sample.flags)
                    m.writeSampleData(aTrack, buf, info)
                }
            }
            m.stop()
            muxerStarted = false
            m.release()
            muxer = null

            if (outputFile.exists() && outputFile.length() > 1024L) {
                ExportedLiveClip(outputFile, clip.presentationTimestampUs)
            } else {
                runCatching { outputFile.delete() }
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "exportClip failed: ${e.message}")
            runCatching { if (muxerStarted) muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { outputFile.delete() }
            null
        }
    }

    /**
     * Called on [FilmPreviewRenderer]'s GL thread right after rendering a live preview frame.
     * Binds the hardware encoder's `EGLSurface`, invokes [drawPass] at `(videoWidth, videoHeight)`,
     * periodically requests an H.264 sync frame (every ~500 ms or immediately after a buffer clear),
     * stamps the monotonic presentation time, swaps buffers, and restores the display surface.
     */
    fun renderFrameOnGlThread(drawPass: (w: Int, h: Int) -> Unit) {
        if (!running.get()) return
        synchronized(glLock) {
            if (!running.get()) return
            val prevDisplay = EGL14.eglGetCurrentDisplay()
            val prevDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
            val prevRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
            val prevContext = EGL14.eglGetCurrentContext()
            if (prevDisplay == EGL14.EGL_NO_DISPLAY || prevContext == EGL14.EGL_NO_CONTEXT) return

            val encSurf = ensureEncoderSurfaceLocked(prevDisplay, prevContext) ?: return
            val nowNs = System.nanoTime()
            val ptsNs = (nowNs - startTimeNs).coerceAtLeast(0L)

            val needSync = syncFramePending.getAndSet(false) ||
                (nowNs - lastSyncFrameRequestNs >= SYNC_FRAME_INTERVAL_NS)
            if (needSync) {
                lastSyncFrameRequestNs = nowNs
                runCatching {
                    val params = Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                    }
                    videoEncoder?.setParameters(params)
                }
            }

            if (!EGL14.eglMakeCurrent(prevDisplay, encSurf, encSurf, prevContext)) {
                Log.w(TAG, "eglMakeCurrent(encoder) failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
                return
            }
            try {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                GLES30.glViewport(0, 0, videoWidth, videoHeight)
                drawPass(videoWidth, videoHeight)
                EGLExt.eglPresentationTimeANDROID(prevDisplay, encSurf, ptsNs)
                if (EGL14.eglSwapBuffers(prevDisplay, encSurf)) {
                    encodedVideoFrames.incrementAndGet()
                }
            } finally {
                EGL14.eglMakeCurrent(prevDisplay, prevDraw, prevRead, prevContext)
            }
        }
    }

    /** Destroys the encoder's `EGLSurface` on the GL thread when detaching from [FilmPreviewRenderer]. */
    fun releaseGlSurfaceOnGlThread() {
        synchronized(glLock) {
            if (encoderEglDisplay != EGL14.EGL_NO_DISPLAY && encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(encoderEglDisplay, encoderEglSurface)
            }
            encoderEglSurface = EGL14.EGL_NO_SURFACE
            encoderEglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    private fun ensureEncoderSurfaceLocked(display: EGLDisplay, context: EGLContext): EGLSurface? {
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE) return encoderEglSurface
        val surf = videoInputSurface ?: return null
        val config = queryCurrentEglConfig(display, context) ?: return null
        val attribs = intArrayOf(EGL14.EGL_NONE)
        val created = EGL14.eglCreateWindowSurface(display, config, surf, attribs, 0)
        if (created == null || created == EGL14.EGL_NO_SURFACE) {
            Log.e(TAG, "eglCreateWindowSurface(MediaCodec) failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
            return null
        }
        encoderEglDisplay = display
        encoderEglSurface = created
        return created
    }

    private fun queryCurrentEglConfig(display: EGLDisplay, context: EGLContext): EGLConfig? {
        val cfgId = IntArray(1)
        if (EGL14.eglQueryContext(display, context, EGL14.EGL_CONFIG_ID, cfgId, 0)) {
            val attribs = intArrayOf(EGL14.EGL_CONFIG_ID, cfgId[0], EGL14.EGL_NONE)
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            if (EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) && num[0] > 0) {
                configs[0]?.let { return it }
            }
        }
        val fallbackAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, 0x0040,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        return if (EGL14.eglChooseConfig(display, fallbackAttribs, 0, configs, 0, 1, num, 0) && num[0] > 0) {
            configs[0]
        } else {
            null
        }
    }

    /** Stops the continuous rolling encoder, joins worker threads, releases codecs, and clears RAM. */
    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        running.set(false)
        // Wait for any in-flight GL drawPass to finish before touching MediaCodec / input Surface.
        synchronized(glLock) { /* fence */ }
        runCatching { videoEncoder?.signalEndOfInputStream() }
        drainDoneLatch.await(1_500, TimeUnit.MILLISECONDS)
        audioDoneLatch.await(1_500, TimeUnit.MILLISECONDS)
        releaseCodecsQuietly()
        ringBuffer.clear()
        synchronized(formatLock) {
            videoOutputFormat = null
            audioOutputFormat = null
        }
    }

    private fun drainVideoLoop(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                val idx = codec.dequeueOutputBuffer(info, 15_000L)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!running.get() && stopped.get()) {
                            if (encodedVideoFrames.get() == 0) break
                        }
                    }
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(formatLock) {
                            videoOutputFormat = codec.outputFormat
                        }
                    }
                    idx >= 0 -> {
                        val buf = codec.getOutputBuffer(idx)
                        if (buf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            val copy = ByteArray(info.size)
                            buf.get(copy)
                            ringBuffer.appendVideo(copy, info.presentationTimeUs, info.flags)
                        }
                        codec.releaseOutputBuffer(idx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Video drain loop ended with error: ${e.message}")
        } finally {
            drainDoneLatch.countDown()
        }
    }

    private fun captureAndEncodeAudioLoop() {
        val rec = audioRecord
        val codec = audioEncoder
        if (rec == null || codec == null) {
            audioDoneLatch.countDown()
            return
        }
        val pcmBuf = ByteArray(AUDIO_CHUNK_BYTES)
        val info = MediaCodec.BufferInfo()
        var nextNominalPtsUs = -1L
        var lastFedPtsUs = -1L
        var eosQueued = false
        try {
            while (true) {
                if (!eosQueued) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (!running.get()) {
                            val eosPts = (lastFedPtsUs + 1_000L).coerceAtLeast(currentPtsUs())
                            codec.queueInputBuffer(inIdx, 0, 0, eosPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosQueued = true
                        } else if (inBuf != null) {
                            val read = rec.read(pcmBuf, 0, minOf(pcmBuf.size, inBuf.capacity()))
                            if (read > 0) {
                                val samples = read / 2
                                val chunkDurUs = (samples.toLong() * 1_000_000L) / AUDIO_SAMPLE_RATE
                                val wallEndPtsUs = currentPtsUs()
                                val wallStartPtsUs = (wallEndPtsUs - chunkDurUs).coerceAtLeast(0L)
                                // Smooth sample-accurate spacing while anchoring to wall clock so multi-minute framing never drifts
                                val chosenPtsUs = if (
                                    nextNominalPtsUs < 0L ||
                                    abs(nextNominalPtsUs - wallStartPtsUs) > AUDIO_DRIFT_REANCHOR_US
                                ) {
                                    wallStartPtsUs
                                } else {
                                    nextNominalPtsUs
                                }
                                val monotonicPtsUs = if (lastFedPtsUs >= 0L && chosenPtsUs <= lastFedPtsUs) {
                                    lastFedPtsUs + 1_000L
                                } else {
                                    chosenPtsUs
                                }
                                inBuf.clear()
                                inBuf.put(pcmBuf, 0, read)
                                codec.queueInputBuffer(inIdx, 0, read, monotonicPtsUs, 0)
                                lastFedPtsUs = monotonicPtsUs
                                nextNominalPtsUs = monotonicPtsUs + chunkDurUs
                            } else {
                                codec.queueInputBuffer(inIdx, 0, 0, currentPtsUs(), 0)
                            }
                        }
                    }
                }

                while (true) {
                    val outIdx = codec.dequeueOutputBuffer(info, if (eosQueued) 10_000L else 0L)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            synchronized(formatLock) {
                                audioOutputFormat = codec.outputFormat
                            }
                        }
                        outIdx >= 0 -> {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val copy = ByteArray(info.size)
                                outBuf.get(copy)
                                ringBuffer.appendAudio(copy, info.presentationTimeUs, info.flags)
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                return
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Audio capture loop ended: ${e.message}")
        } finally {
            audioDoneLatch.countDown()
        }
    }

    private fun releaseAudioQuietly() {
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { audioEncoder?.stop() }
        runCatching { audioEncoder?.release() }
        audioEncoder = null
    }

    private fun releaseCodecsQuietly() {
        releaseAudioQuietly()
        runCatching { videoEncoder?.stop() }
        runCatching { videoEncoder?.release() }
        videoEncoder = null
        runCatching { videoInputSurface?.release() }
        videoInputSurface = null
    }

    companion object {
        private const val TAG = "PotatoLiveRec"
        const val PRE_SHUTTER_DURATION_MS = 1_500L
        const val POST_SHUTTER_DURATION_MS = 1_500L
        const val ENCODER_DRAIN_CUSHION_MS = 80L
        private const val PRE_SHUTTER_DURATION_US = PRE_SHUTTER_DURATION_MS * 1_000L
        private const val POST_SHUTTER_DURATION_US = POST_SHUTTER_DURATION_MS * 1_000L
        private const val SYNC_FRAME_INTERVAL_NS = 500_000_000L
        private const val AUDIO_DRIFT_REANCHOR_US = 40_000L
        private const val VIDEO_FPS = 30
        private const val VIDEO_BITRATE_BPS = 8_000_000
        private const val AUDIO_SAMPLE_RATE = 44_100
        private const val AUDIO_BITRATE_BPS = 96_000
        private const val AUDIO_CHUNK_BYTES = 2048

        /**
         * Computes 16-aligned H.264 encoder dimensions matching [portraitAspect] (`width / height`),
         * with the longer edge near [maxLongEdge] (default 1088px -> exact 816×1088 for 4:3).
         */
        fun computeVideoDimensions(portraitAspect: Float, maxLongEdge: Int = 1088): Pair<Int, Int> {
            val clamped = portraitAspect.coerceIn(0.4f, 1.5f)
            val rawW: Float
            val rawH: Float
            if (clamped <= 1f) {
                rawH = maxLongEdge.toFloat()
                rawW = rawH * clamped
            } else {
                rawW = maxLongEdge.toFloat()
                rawH = rawW / clamped
            }
            val w = ((rawW / 16f).roundToInt() * 16).coerceAtLeast(256)
            val h = ((rawH / 16f).roundToInt() * 16).coerceAtLeast(256)
            return w to h
        }

        /**
         * Maps Potato's snapped sensor orientation (`0`, `90`, `180`, `270`) to the clockwise
         * MP4 `MediaMuxer.setOrientationHint` angle so landscape portrait-buffer clips play upright.
         */
        fun videoOrientationHint(deviceOrientation: Int): Int {
            val norm = ((deviceOrientation % 360) + 360) % 360
            return (360 - norm) % 360
        }
    }
}
