package app.potato.camera.ml

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import app.potato.camera.camera.computeUprightCropRect
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.TensorBuffer
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Offline on-device monocular inverse-depth estimator using MiDaS v2.1 Small (FP16, 256×256)
 * via Google AI Edge LiteRT [CompiledModel].
 *
 * All LiteRT lifecycle calls (`create`, `run`, `close`) are confined to a single dedicated
 * background thread to satisfy LiteRT's thread-confinement contract.
 *
 * Output format (`PDEP` compact binary, 65,544 bytes):
 * - Bytes `0..3`: ASCII `"PDEP"`
 * - Bytes `4..5`: `u16` width little-endian (`256`)
 * - Bytes `6..7`: `u16` height little-endian (`256`)
 * - Bytes `8..`: `width * height` `u8` normalized inverse-depth values (`0 = far`, `255 = close`)
 */
class DepthEstimator(context: Context) {

    private val appContext = context.applicationContext
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "PotatoDepth").apply { isDaemon = true }
    }

    // --- depth-thread-only state ---
    private var model: CompiledModel? = null
    private var inputBuffers: List<TensorBuffer>? = null
    private var outputBuffers: List<TensorBuffer>? = null
    private var initFailedPermanently = false
    private var initAttempts = 0
    @Volatile private var closed = false
    private val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
    private val inputFloats = FloatArray(INPUT_SIZE * INPUT_SIZE * 3)
    private val resizePaint = Paint(Paint.FILTER_BITMAP_FLAG)

    /**
     * Runs MiDaS depth estimation on [jpegFile] (automatically applying EXIF orientation so the
     * output matches `potato-core`'s upright negative) and writes a compact `PDEP` file to [outFile].
     *
     * Returns `true` on success, `false` if the model is unavailable or inference fails (callers
     * fall back cleanly to `potato-core`'s luminance+radial heuristic).
     */
    fun estimateToFile(jpegFile: File, outFile: File, targetLongOverShort: Float? = null): Boolean {
        if (closed || !jpegFile.exists()) return false
        return runCatching {
            executor.submit(Callable { estimateOnDepthThread(jpegFile, outFile, targetLongOverShort) }).get()
        }.onFailure {
            Log.w(TAG, "Depth estimation failed for ${jpegFile.name}: ${it.message}")
        }.getOrDefault(false)
    }

    fun close() {
        if (closed) return
        closed = true
        runCatching {
            executor.submit {
                runCatching { inputBuffers?.forEach { it.close() } }
                runCatching { outputBuffers?.forEach { it.close() } }
                runCatching { model?.close() }
                inputBuffers = null
                outputBuffers = null
                model = null
            }
        }
        executor.shutdown()
    }

    private fun ensureModelLoaded(): Boolean {
        if (model != null) return true
        if (initFailedPermanently || initAttempts >= MAX_INIT_ATTEMPTS) return false
        initAttempts++

        val started = System.currentTimeMillis()
        val loaded = tryCreateModel(Accelerator.GPU) ?: tryCreateModel(Accelerator.CPU)
        if (loaded == null) {
            Log.w(TAG, "MiDaS LiteRT model unavailable (attempt $initAttempts/$MAX_INIT_ATTEMPTS); Xenon flash will use fallback heuristic")
            return false
        }
        model = loaded
        inputBuffers = loaded.createInputBuffers()
        outputBuffers = loaded.createOutputBuffers()
        Log.i(TAG, "Loaded $MODEL_ASSET in ${System.currentTimeMillis() - started} ms")
        return true
    }

    private fun tryCreateModel(accelerator: Accelerator): CompiledModel? =
        runCatching {
            val m = CompiledModel.create(
                appContext.assets,
                MODEL_ASSET,
                CompiledModel.Options(accelerator),
            )
            Log.i(TAG, "Compiled MiDaS model on $accelerator")
            m
        }.onFailure { err ->
            if (err is java.io.FileNotFoundException) {
                initFailedPermanently = true
            }
            Log.w(TAG, "LiteRT $accelerator init failed: ${err.message}")
        }.getOrNull()

    private fun estimateOnDepthThread(jpegFile: File, outFile: File, targetLongOverShort: Float?): Boolean {
        if (!ensureModelLoaded()) return false
        val activeModel = model ?: return false
        val inBufs = inputBuffers ?: return false
        val outBufs = outputBuffers ?: return false

        val t0 = System.currentTimeMillis()
        val bitmap256 = decodeUpright256(jpegFile, targetLongOverShort) ?: return false
        try {
            bitmap256.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        } finally {
            bitmap256.recycle()
        }

        // Convert ARGB -> interleaved NHWC ImageNet-normalized float32 RGB
        var dst = 0
        for (px in pixels) {
            val r = ((px shr 16) and 0xFF) * INV_255
            val g = ((px shr 8) and 0xFF) * INV_255
            val b = (px and 0xFF) * INV_255
            inputFloats[dst] = (r - MEAN_R) * INV_STD_R
            inputFloats[dst + 1] = (g - MEAN_G) * INV_STD_G
            inputFloats[dst + 2] = (b - MEAN_B) * INV_STD_B
            dst += 3
        }

        inBufs[0].writeFloat(inputFloats)
        activeModel.run(inBufs, outBufs)
        val rawDepth = outBufs[0].readFloat()
        if (rawDepth.size < INPUT_SIZE * INPUT_SIZE) {
            Log.w(TAG, "Unexpected MiDaS output length: ${rawDepth.size}")
            return false
        }

        val depthU8 = normalizeRobustToU8(rawDepth, INPUT_SIZE * INPUT_SIZE) ?: run {
            Log.w(TAG, "MiDaS returned degenerate/non-finite depth output; using fallback heuristic")
            return false
        }
        writePdepAtomically(outFile, INPUT_SIZE, INPUT_SIZE, depthU8)
        Log.i(TAG, "MiDaS depth estimated (${INPUT_SIZE}x$INPUT_SIZE) in ${System.currentTimeMillis() - t0} ms")
        return true
    }

    /**
     * Decodes a memory-safe downsampled bitmap from [jpegFile], applies EXIF orientation so it is
     * upright (matching `potato-core::negative::apply_orientation`), optionally center-crops to
     * [targetLongOverShort], and scales to 256×256.
     */
    private fun decodeUpright256(jpegFile: File, targetLongOverShort: Float?): Bitmap? {
        val orientation = runCatching {
            ExifInterface(jpegFile).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(jpegFile.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        val shortEdge = minOf(bounds.outWidth, bounds.outHeight)
        while (shortEdge / (sample * 2) >= INPUT_SIZE) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(jpegFile.absolutePath, opts) ?: return null

        val upright = applyExifOrientation(decoded, orientation)
        if (upright !== decoded) decoded.recycle()

        val crop = computeUprightCropRect(upright.width, upright.height, targetLongOverShort)
        val isFullFrame = crop[0] == 0 && crop[1] == 0 && crop[2] == upright.width && crop[3] == upright.height
        if (isFullFrame && upright.width == INPUT_SIZE && upright.height == INPUT_SIZE) {
            return upright
        }
        return try {
            val scaled = Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(scaled)
            val srcRect = Rect(crop[0], crop[1], crop[0] + crop[2], crop[1] + crop[3])
            val dstRect = Rect(0, 0, INPUT_SIZE, INPUT_SIZE)
            canvas.drawBitmap(upright, srcRect, dstRect, resizePaint)
            scaled
        } finally {
            upright.recycle()
        }
    }

    private fun applyExifOrientation(src: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                m.setRotate(90f); m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> m.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                m.setRotate(-90f); m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> m.setRotate(270f)
            else -> return src
        }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    private fun writePdepAtomically(outFile: File, width: Int, height: Int, data: ByteArray) {
        outFile.parentFile?.mkdirs()
        val tmp = File(outFile.parentFile, "${outFile.name}.tmp")
        val header = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
            put('P'.code.toByte())
            put('D'.code.toByte())
            put('E'.code.toByte())
            put('P'.code.toByte())
            putShort(width.toShort())
            putShort(height.toShort())
        }.array()
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(header)
                fos.write(data)
            }
            if (!tmp.renameTo(outFile)) {
                tmp.copyTo(outFile, overwrite = true)
                tmp.delete()
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    companion object {
        private const val MAX_INIT_ATTEMPTS = 3

        /** Robust 2nd..98th percentile normalization filtering non-finite FP16 outliers. */
        internal fun normalizeRobustToU8(values: FloatArray, count: Int): ByteArray? {
            if (count <= 0 || values.size < count) return null
            val finite = FloatArray(count)
            var finiteCount = 0
            for (i in 0 until count) {
                val v = values[i]
                if (v.isFinite()) {
                    finite[finiteCount++] = v
                }
            }
            if (finiteCount < 16) return null
            finite.sort(0, finiteCount)
            val lo = finite[(finiteCount * 0.02f).toInt().coerceIn(0, finiteCount - 1)]
            val hi = finite[(finiteCount * 0.98f).toInt().coerceIn(0, finiteCount - 1)]
            val span = hi - lo
            if (!span.isFinite() || span <= 1e-4f) return null
            val invSpan = 255f / span
            val out = ByteArray(count)
            for (i in 0 until count) {
                val raw = values[i]
                val clamped = if (raw.isFinite()) raw else lo
                out[i] = ((clamped - lo) * invSpan + 0.5f).toInt().coerceIn(0, 255).toByte()
            }
            return out
        }
        private const val TAG = "PotatoDepth"
        private const val MODEL_ASSET = "models/midas_small_256_fp16.tflite"
        private const val INPUT_SIZE = 256
        private const val INV_255 = 1f / 255f
        private const val MEAN_R = 0.485f
        private const val MEAN_G = 0.456f
        private const val MEAN_B = 0.406f
        private const val INV_STD_R = 1f / 0.229f
        private const val INV_STD_G = 1f / 0.224f
        private const val INV_STD_B = 1f / 0.225f
    }
}
