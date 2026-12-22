package app.potato.camera.preview

import android.media.MediaCodec

/**
 * Single compressed H.264 or AAC packet stored inside [LivePhotoRingBuffer].
 */
class EncodedSample(
    val bytes: ByteArray,
    val ptsUs: Long,
    val flags: Int,
) {
    val isKeyFrame: Boolean
        get() = (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
}

/**
 * Rebased, muxer-ready video + audio packets sliced around a shutter moment, along with the
 * exact microsecond offset of the still photo inside the clip for Motion Photo V2 XMP.
 */
data class SlicedLiveClip(
    val videoSamples: List<EncodedSample>,
    val audioSamples: List<EncodedSample>,
    val presentationTimestampUs: Long,
)

/**
 * Thread-safe, GOP-aware circular buffer holding recent compressed H.264 video and AAC audio
 * packets for rolling **1.5 s pre-shutter + 1.5 s post-shutter** Live Photo capture.
 *
 * Keeps memory bounded (~2–4 MB for 3–4 seconds of 8 Mbps H.264 + 96 kbps AAC) while ensuring
 * sliced clips always start on a clean H.264 Keyframe (I-frame) with strictly monotonic timestamps.
 */
class LivePhotoRingBuffer(
    private val idleRetentionUs: Long = DEFAULT_IDLE_RETENTION_US,
    private val pinnedRetentionUs: Long = DEFAULT_PINNED_RETENTION_US,
) {
    private val lock = Any()
    private val videoQueue = ArrayDeque<EncodedSample>(160)
    private val audioQueue = ArrayDeque<EncodedSample>(240)
    private var pinnedCount = 0

    fun appendVideo(bytes: ByteArray, ptsUs: Long, flags: Int) {
        synchronized(lock) {
            videoQueue.addLast(EncodedSample(bytes, ptsUs, flags))
            pruneLocked(ptsUs)
        }
    }

    fun appendAudio(bytes: ByteArray, ptsUs: Long, flags: Int) {
        synchronized(lock) {
            audioQueue.addLast(EncodedSample(bytes, ptsUs, flags))
            pruneAudioLocked(ptsUs)
        }
    }

    /** Prevents pre-shutter history from being pruned while collecting the 1.5 s post-shutter tail. */
    fun pinForCapture() {
        synchronized(lock) {
            pinnedCount++
        }
    }

    /** Releases a capture pin and trims back down to the idle rolling window. */
    fun unpinAfterCapture() {
        synchronized(lock) {
            if (pinnedCount > 0) pinnedCount--
            val latestVideo = videoQueue.lastOrNull()?.ptsUs
            if (latestVideo != null) pruneLocked(latestVideo)
            val latestAudio = audioQueue.lastOrNull()?.ptsUs
            if (latestAudio != null) pruneAudioLocked(latestAudio)
        }
    }

    /** Drops all buffered pre-shutter samples (e.g., when switching film stock mid-framing). */
    fun clear() {
        synchronized(lock) {
            videoQueue.clear()
            audioQueue.clear()
        }
    }

    /**
     * Slices `[shutterPtsUs - preDurationUs .. shutterPtsUs + postDurationUs]` starting cleanly on
     * an H.264 Keyframe and rebasing both video and audio timestamps to `0`.
     *
     * Returns `null` if fewer than [minVideoFrames] video samples are available in the window.
     */
    fun sliceAroundShutter(
        shutterPtsUs: Long,
        preDurationUs: Long = DEFAULT_PRE_DURATION_US,
        postDurationUs: Long = DEFAULT_POST_DURATION_US,
        minVideoFrames: Int = MIN_VIDEO_FRAMES,
    ): SlicedLiveClip? {
        synchronized(lock) {
            if (videoQueue.isEmpty()) return null
            val targetStartUs = shutterPtsUs - preDurationUs
            val targetEndUs = shutterPtsUs + postDurationUs

            // Prefer the latest keyframe at or before targetStartUs so pre-shutter covers the full 1.5 s;
            // if the buffer was just started/cleared, fall back to the earliest available keyframe <= targetEndUs.
            var bestKfIndex = -1
            var earliestKfIndex = -1
            for (i in videoQueue.indices) {
                val s = videoQueue[i]
                if (!s.isKeyFrame) continue
                if (s.ptsUs <= targetEndUs && earliestKfIndex < 0) {
                    earliestKfIndex = i
                }
                if (s.ptsUs <= targetStartUs) {
                    bestKfIndex = i
                } else {
                    break
                }
            }
            val startIdx = if (bestKfIndex >= 0) bestKfIndex else earliestKfIndex
            if (startIdx < 0) return null

            val basePtsUs = videoQueue[startIdx].ptsUs
            val slicedVideo = ArrayList<EncodedSample>(120)
            var lastOrigVideoPtsUs = basePtsUs
            var lastRebasedVideoPtsUs = -1L

            for (i in startIdx until videoQueue.size) {
                val s = videoQueue[i]
                if (s.ptsUs > targetEndUs && slicedVideo.size >= minVideoFrames) break
                val rawRebased = (s.ptsUs - basePtsUs).coerceAtLeast(0L)
                val monotonicPts = if (lastRebasedVideoPtsUs >= 0L && rawRebased <= lastRebasedVideoPtsUs) {
                    lastRebasedVideoPtsUs + 1_000L
                } else {
                    rawRebased
                }
                lastRebasedVideoPtsUs = monotonicPts
                lastOrigVideoPtsUs = s.ptsUs
                slicedVideo.add(EncodedSample(s.bytes, monotonicPts, s.flags))
            }

            if (slicedVideo.size < minVideoFrames) return null

            val slicedAudio = ArrayList<EncodedSample>(160)
            var lastRebasedAudioPtsUs = -1L
            for (a in audioQueue) {
                if (a.ptsUs < basePtsUs) continue
                if (a.ptsUs > lastOrigVideoPtsUs) break
                val rawRebased = (a.ptsUs - basePtsUs).coerceAtLeast(0L)
                val monotonicPts = if (lastRebasedAudioPtsUs >= 0L && rawRebased <= lastRebasedAudioPtsUs) {
                    lastRebasedAudioPtsUs + 1_000L
                } else {
                    rawRebased
                }
                lastRebasedAudioPtsUs = monotonicPts
                slicedAudio.add(EncodedSample(a.bytes, monotonicPts, a.flags))
            }

            val presentationTsUs = (shutterPtsUs - basePtsUs).coerceIn(0L, lastRebasedVideoPtsUs.coerceAtLeast(0L))
            return SlicedLiveClip(
                videoSamples = slicedVideo,
                audioSamples = slicedAudio,
                presentationTimestampUs = presentationTsUs,
            )
        }
    }

    private fun pruneLocked(latestPtsUs: Long) {
        val windowUs = if (pinnedCount > 0) pinnedRetentionUs else idleRetentionUs
        val cutoffUs = latestPtsUs - windowUs
        // Advance only to a later keyframe whose timestamp is still <= cutoffUs so the head remains decodable
        var nextSafeKf = -1
        for (i in 1 until videoQueue.size) {
            val s = videoQueue[i]
            if (s.ptsUs > cutoffUs) break
            if (s.isKeyFrame) {
                nextSafeKf = i
            }
        }
        if (nextSafeKf > 0) {
            repeat(nextSafeKf) { videoQueue.removeFirst() }
        }
        // Hard safety cap in case an encoder stops emitting keyframes
        while (videoQueue.size > MAX_VIDEO_SAMPLES) {
            videoQueue.removeFirst()
        }
    }

    private fun pruneAudioLocked(latestPtsUs: Long) {
        val windowUs = if (pinnedCount > 0) pinnedRetentionUs else idleRetentionUs
        val cutoffUs = latestPtsUs - windowUs
        while (audioQueue.isNotEmpty() && audioQueue.first().ptsUs < cutoffUs) {
            audioQueue.removeFirst()
        }
        while (audioQueue.size > MAX_AUDIO_SAMPLES) {
            audioQueue.removeFirst()
        }
    }

    companion object {
        const val DEFAULT_PRE_DURATION_US = 1_500_000L
        const val DEFAULT_POST_DURATION_US = 1_500_000L
        const val DEFAULT_IDLE_RETENTION_US = 2_400_000L
        const val DEFAULT_PINNED_RETENTION_US = 4_800_000L
        private const val MIN_VIDEO_FRAMES = 4
        private const val MAX_VIDEO_SAMPLES = 240
        private const val MAX_AUDIO_SAMPLES = 400
    }
}
