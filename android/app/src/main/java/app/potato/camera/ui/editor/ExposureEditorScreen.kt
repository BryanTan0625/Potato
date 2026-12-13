package app.potato.camera.ui.editor

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.potato.camera.data.PhotoEntity
import app.potato.camera.ui.components.RulerWheel
import app.potato.camera.ui.theme.PotatoAmber
import app.potato.camera.ui.theme.PotatoBlack
import app.potato.camera.ui.theme.PotatoCream
import app.potato.camera.ui.theme.PotatoDanger
import app.potato.camera.ui.theme.PotatoMuted
import app.potato.camera.ui.theme.PotatoSurface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import uniffi.potato_core.EditSession
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Post-shot non-destructive exposure editor.
 * Keeps the film stock fixed (like real film) and lets the user turn a tactile ±2.0 EV wheel
 * in 1/3-stop detents with real-time Rust proxy rendering from the stored negative.
 */
@Composable
fun ExposureEditorScreen(
    photo: PhotoEntity,
    isSaving: Boolean,
    onCancel: () -> Unit,
    onSave: (Float) -> Unit,
) {
    BackHandler(enabled = !isSaving, onBack = onCancel)

    var draftEv by remember(photo.id) { mutableFloatStateOf(photo.editEv) }
    var session by remember(photo.id) { mutableStateOf<EditSession?>(null) }
    var previewBitmap by remember(photo.id) { mutableStateOf<Bitmap?>(null) }
    // Bumped each time pixels are updated so Compose redraws even when reusing a Bitmap dimensions-wise
    var frameTick by remember { mutableIntStateOf(0) }
    var loadError by remember { mutableStateOf<String?>(null) }

    DisposableEffect(photo.id) {
        onDispose {
            session?.destroy()
            session = null
        }
    }

    // Open cached linear HDR proxy once on entry (~1440px long edge -> ~20 ms per EV drag tick).
    // Destroys native session immediately if composition is cancelled mid-open so native RAM never leaks.
    LaunchedEffect(photo.id) {
        var openedSession: EditSession? = null
        try {
            openedSession = withContext(Dispatchers.Default) {
                EditSession.open(
                    negativePath = photo.negativePath,
                    filmId = photo.filmId,
                    maxPreviewEdge = 1440u,
                )
            }
            session = openedSession
        } catch (ce: CancellationException) {
            openedSession?.destroy()
            throw ce
        } catch (e: Exception) {
            openedSession?.destroy()
            loadError = "Could not open negative: ${e.message}"
        }
    }

    // Conflated live preview loop: reuses a double-buffered Bitmap pair to avoid GC allocation churn while dragging
    LaunchedEffect(session) {
        val activeSession = session ?: return@LaunchedEffect
        val w = activeSession.width().toInt()
        val h = activeSession.height().toInt()
        if (w <= 0 || h <= 0) return@LaunchedEffect
        val buffers = arrayOf(
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888),
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888),
        )
        var slot = 0

        snapshotFlow { draftEv }.collectLatest { ev ->
            val targetBmp = buffers[slot]
            withContext(Dispatchers.Default) {
                val frame = activeSession.renderPreview(ev)
                targetBmp.copyPixelsFromBuffer(ByteBuffer.wrap(frame.rgbaBytes))
            }
            slot = 1 - slot
            previewBitmap = targetBmp
            frameTick++
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(PotatoBlack)
            .statusBarsPadding()
            .navigationBarsPadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Top bar: Cancel | Film Stock (Fixed) | Done
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onCancel, enabled = !isSaving) {
                Text("Cancel", color = PotatoMuted, fontSize = 14.sp)
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = photo.filmName.uppercase(),
                    color = PotatoCream,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.2.sp,
                )
                Text(
                    text = if (photo.negativeIsHdr) "10-BIT HDR NEGATIVE" else "DIGITAL NEGATIVE",
                    color = if (photo.negativeIsHdr) PotatoAmber else PotatoMuted,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }

            if (isSaving) {
                Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                    CircularProgressIndicator(
                        color = PotatoAmber,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(20.dp),
                    )
                }
            } else {
                val shape = RoundedCornerShape(14.dp)
                Box(
                    modifier = Modifier
                        .clip(shape)
                        .background(PotatoAmber)
                        .clickable(enabled = session != null && !isSaving) { onSave(draftEv) }
                        .padding(horizontal = 16.dp, vertical = 7.dp),
                ) {
                    Text(
                        text = "Done",
                        color = PotatoBlack,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }

        // Live proxy preview
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            val bmp = previewBitmap
            if (bmp != null && frameTick >= 0) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = "Exposure preview",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            } else if (loadError != null) {
                Text(text = loadError!!, color = PotatoDanger, fontSize = 13.sp)
            } else {
                CircularProgressIndicator(color = PotatoAmber, strokeWidth = 2.dp)
            }

            if (isSaving) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(PotatoBlack.copy(alpha = 0.65f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(PotatoSurface)
                            .border(1.dp, PotatoAmber.copy(alpha = 0.4f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 24.dp, vertical = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        CircularProgressIndicator(
                            color = PotatoAmber,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(26.dp),
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = "Re-developing full resolution…",
                            color = PotatoCream,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        }

        // Exposure Wheel (±2.0 EV, 1/3-stop clicks, haptics, double-tap to reset to 0.0)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "EXPOSURE",
                    color = PotatoMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.3.sp,
                )
                if (abs(draftEv) >= 0.05f && !isSaving) {
                    Text(
                        text = "RESET",
                        color = PotatoAmber,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { draftEv = 0f }
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }

            Spacer(Modifier.height(6.dp))

            RulerWheel(
                value = draftEv,
                min = -2.0f,
                max = 2.0f,
                step = 1f / 3f,
                defaultValue = 0f,
                onValueChange = { if (!isSaving) draftEv = it },
                formatValue = { v ->
                    if (abs(v) < 0.04f) "0.0 EV" else "%+.1f EV".format(v)
                },
            )
        }
    }
}
