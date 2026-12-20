package app.potato.camera.util

import android.content.Context
import android.os.Environment
import android.os.StatFs

object StorageGuard {
    /** Require at least 120 MB free before starting a high-MP negative + export write. */
    private const val MIN_FREE_BYTES = 120L * 1024L * 1024L

    fun hasEnoughSpace(context: Context): Boolean =
        runCatching {
            val internalOk = StatFs(context.filesDir.absolutePath).availableBytes >= MIN_FREE_BYTES
            val extDir = Environment.getExternalStorageDirectory()
            val externalOk = if (extDir != null && extDir.exists()) {
                StatFs(extDir.absolutePath).availableBytes >= MIN_FREE_BYTES
            } else {
                true
            }
            internalOk && externalOk
        }.getOrDefault(true)
}
