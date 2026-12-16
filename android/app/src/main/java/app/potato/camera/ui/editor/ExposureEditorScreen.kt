package app.potato.camera.ui.editor

import android.graphics.Bitmap
import android.view.HapticFeedbackConstants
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.potato.camera.data.PhotoEntity
import app.potato.camera.data.PhotoRepository
import app.potato.camera.ui.components.RulerWheel
import app.potato.camera.ui.theme.PotatoTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import uniffi.potato_core.EditSession
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class EditorTab { EXPOSURE, FLASH }

/**
 * Post-shot non-destructive darkroom editor.
 * Keeps the film stock fixed (like real film) and lets the user adjust Exposure (±2.0 EV)
 * and 3D Xenon Film Flash (0–100%) with real-time Rust proxy rendering from the stored negative.
 */
@Composable
fun ExposureEditorScreen(
    photo: PhotoEntity,
    isSaving: Boolean,
    onPrepareDepth: suspend (PhotoEntity) -> String?,
    onCancel: () -> Unit,
    onSave: (Float, Float, String?) -> Unit,
) {
    BackHandler(enabled = !isSaving, onBack = onCancel)
    val colors = PotatoTheme.colors
    val view = LocalView.current

    var activeTab by remember(photo.id) { mutableStateOf(EditorTab.EXPOSURE) }
    var draftEv by remember(photo.id) { mutableFloatStateOf(photo.editEv) }
    var draftFlash by remember(photo.id) { mutableFloatStateOf(photo.flashStrength) }
    var resolvedDepthPath by remember(photo.id) { mutableStateOf(photo.depthMapPath) }
    var depthRevision by remember(photo.id) { mutableIntStateOf(0) }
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

    // Open cached linear HDR proxy once on entry (~1440px long edge -> ~20 ms per drag tick).
    // Destroys native session immediately if composition is cancelled mid-open so native RAM never leaks.
    LaunchedEffect(photo.id) {
        var openedSession: EditSession? = null
        try {
            openedSession = withContext(Dispatchers.Default) {
                EditSession.open(
                    negativePath = photo.negativePath,
                    filmId = photo.filmId,
                    maxPreviewEdge = 1440u,
                    depthMapPath = photo.depthMapPath,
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

    // If this photo has no cached depth map yet (e.g. non-flash shot), compute MiDaS depth in background
    // (~30 ms) and attach it to the live EditSession so switching to the FLASH tab is instant & 3D-aware.
    LaunchedEffect(session, photo.id) {
        val activeSession = session ?: return@LaunchedEffect
        if (resolvedDepthPath != null) return@LaunchedEffect
        val computedPath = onPrepareDepth(photo) ?: return@LaunchedEffect
        val attached = withContext(Dispatchers.Default) {
            runCatching { activeSession.setDepthMap(computedPath); true }.getOrDefault(false)
        }
        if (attached) {
            resolvedDepthPath = computedPath
            depthRevision++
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

        snapshotFlow { Triple(draftEv, draftFlash, depthRevision) }.collectLatest { (ev, fl, _) ->
            val targetBmp = buffers[slot]
            withContext(Dispatchers.Default) {
                val frame = activeSession.renderPreview(ev, fl)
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
            .background(colors.background)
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
                Text("Cancel", color = colors.muted, fontSize = 14.sp)
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = photo.filmName.uppercase(),
                    color = colors.onBackground,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.2.sp,
                )
                Text(
                    text = if (photo.negativeIsHdr) "10-BIT HDR NEGATIVE" else "DIGITAL NEGATIVE",
                    color = if (photo.negativeIsHdr) colors.accent else colors.muted,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }

            if (isSaving) {
                Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                    CircularProgressIndicator(
                        color = colors.accent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(20.dp),
                    )
                }
            } else {
                val shape = RoundedCornerShape(14.dp)
                Box(
                    modifier = Modifier
                        .clip(shape)
                        .background(colors.accentFill)
                        .clickable(enabled = session != null && !isSaving) {
                            onSave(draftEv, draftFlash, resolvedDepthPath)
                        }
                        .padding(horizontal = 16.dp, vertical = 7.dp),
                ) {
                    Text(
                        text = "Done",
                        color = colors.onAccentFill,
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
                Text(text = loadError!!, color = colors.danger, fontSize = 13.sp)
            } else {
                CircularProgressIndicator(color = colors.accent, strokeWidth = 2.dp)
            }

            if (isSaving) {
                val modalShape = RoundedCornerShape(12.dp)
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(colors.background.copy(alpha = 0.72f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        modifier = Modifier
                            .clip(modalShape)
                            .background(colors.elevatedSurface)
                            .border(1.dp, colors.accent.copy(alpha = 0.4f), modalShape)
                            .padding(horizontal = 24.dp, vertical = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        CircularProgressIndicator(
                            color = colors.accent,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(26.dp),
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = "Re-developing full resolution…",
                            color = colors.onBackground,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        }

        // Tabbed EXPOSURE | FLASH pills over one tactile RulerWheel
        val defaultFlash = if (photo.flashFired) PhotoRepository.DEFAULT_FLASH_STRENGTH else 0f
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
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    EditorTabPill(
                        label = "EXPOSURE",
                        selected = activeTab == EditorTab.EXPOSURE,
                        active = abs(draftEv) >= 0.05f,
                        onClick = {
                            if (!isSaving && activeTab != EditorTab.EXPOSURE) {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                activeTab = EditorTab.EXPOSURE
                            }
                        },
                    )
                    EditorTabPill(
                        label = "FLASH",
                        selected = activeTab == EditorTab.FLASH,
                        active = draftFlash >= 0.01f,
                        onClick = {
                            if (!isSaving && activeTab != EditorTab.FLASH) {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                activeTab = EditorTab.FLASH
                            }
                        },
                    )
                }

                val showReset = when (activeTab) {
                    EditorTab.EXPOSURE -> abs(draftEv) >= 0.05f && !isSaving
                    EditorTab.FLASH -> abs(draftFlash - defaultFlash) >= 0.02f && !isSaving
                }
                if (showReset) {
                    Text(
                        text = "RESET",
                        color = colors.accent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable {
                                when (activeTab) {
                                    EditorTab.EXPOSURE -> draftEv = 0f
                                    EditorTab.FLASH -> draftFlash = defaultFlash
                                }
                            }
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            when (activeTab) {
                EditorTab.EXPOSURE -> {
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

                EditorTab.FLASH -> {
                    RulerWheel(
                        value = (draftFlash * 100f).coerceIn(0f, 100f),
                        min = 0f,
                        max = 100f,
                        step = 5f,
                        majorEvery = 5,
                        defaultValue = defaultFlash * 100f,
                        onValueChange = { pct ->
                            if (!isSaving) draftFlash = (pct / 100f).coerceIn(0f, 1f)
                        },
                        formatValue = { pct ->
                            val rounded = pct.roundToInt()
                            if (rounded <= 0) "FLASH OFF" else "FLASH $rounded%"
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun EditorTabPill(
    label: String,
    selected: Boolean,
    active: Boolean,
    onClick: () -> Unit,
) {
    val colors = PotatoTheme.colors
    val shape = RoundedCornerShape(14.dp)
    val borderColor = when {
        selected -> colors.accent
        active -> colors.accent.copy(alpha = 0.45f)
        else -> colors.muted.copy(alpha = 0.25f)
    }
    Row(
        modifier = Modifier
            .clip(shape)
            .background(if (selected) colors.surface else Color.Transparent)
            .border(1.dp, borderColor, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (active) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.accent),
            )
        }
        Text(
            text = label,
            color = if (selected || active) colors.onBackground else colors.muted,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.1.sp,
        )
    }
}
