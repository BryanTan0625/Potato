package app.potato.camera.ui.gallery

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.potato.camera.data.PhotoEntity
import app.potato.camera.ui.theme.PotatoTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

@Composable
fun PhotoViewerScreen(
    photos: List<PhotoEntity>,
    initialPhotoId: String,
    loadDisplayBitmap: (PhotoEntity) -> Bitmap?,
    onBack: () -> Unit,
    onEdit: (PhotoEntity) -> Unit,
    onDelete: (PhotoEntity) -> Unit,
) {
    BackHandler(onBack = onBack)
    val colors = PotatoTheme.colors
    val context = LocalContext.current

    if (photos.isEmpty()) {
        LaunchedEffect(Unit) { onBack() }
        return
    }

    val startIndex = remember(initialPhotoId) {
        photos.indexOfFirst { it.id == initialPhotoId }.coerceAtLeast(0)
    }
    val pagerState = rememberPagerState(
        initialPage = startIndex.coerceAtMost(photos.lastIndex),
        pageCount = { photos.size },
    )

    val currentPhoto = photos.getOrNull(pagerState.currentPage.coerceIn(0, photos.lastIndex)) ?: return
    var confirmDelete by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // Top bar: Back + index counter
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = "Back",
                    tint = colors.onBackground,
                )
            }
            Spacer(Modifier.weight(1f))
            Text(
                text = "${pagerState.currentPage + 1} / ${photos.size}",
                color = colors.muted,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(end = 16.dp),
            )
        }

        // Swipeable full-screen photo pager
        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            key = { idx -> photos[idx].id },
        ) { page ->
            val item = photos[page]
            var bmp by remember(item.id, item.editRevision) { mutableStateOf<Bitmap?>(null) }
            LaunchedEffect(item.id, item.editRevision) {
                bmp = withContext(Dispatchers.IO) { loadDisplayBitmap(item) }
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                bmp?.let {
                    Image(
                        bitmap = it.asImageBitmap(),
                        contentDescription = item.filmName,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        // Film & EV metadata caption under the photo
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = currentPhoto.filmName,
                    color = colors.onBackground,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                val evDisplay = if (abs(currentPhoto.editEv) < 0.05f) "EV 0.0" else "EV %+.1f".format(currentPhoto.editEv)
                Text(
                    text = evDisplay,
                    color = if (abs(currentPhoto.editEv) >= 0.05f) colors.accent else colors.muted,
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                )
                if (currentPhoto.flashStrength >= 0.01f) {
                    Text(
                        text = "FLASH ${(currentPhoto.flashStrength * 100f).toInt()}%",
                        color = colors.accent,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
            Spacer(Modifier.height(3.dp))
            val mp = (currentPhoto.width.toLong() * currentPhoto.height) / 1_000_000f
            val hdrBadge = if (currentPhoto.negativeIsHdr) " · 10-bit HDR Negative" else ""
            Text(
                text = "${currentPhoto.width}×${currentPhoto.height} (${"%.1f".format(mp)} MP)$hdrBadge",
                color = colors.muted,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )
        }

        // Bottom 3 actions: Edit (exposure wheel) | Share | Delete
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ViewerActionButton(
                icon = Icons.Outlined.Edit,
                label = "Edit",
                accent = true,
                onClick = { onEdit(currentPhoto) },
            )
            ViewerActionButton(
                icon = Icons.Outlined.Share,
                label = "Share",
                onClick = {
                    val uri = Uri.parse(currentPhoto.exportUri)
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "image/jpeg"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    runCatching {
                        context.startActivity(Intent.createChooser(share, "Share film photo"))
                    }
                },
            )
            ViewerActionButton(
                icon = Icons.Outlined.Delete,
                label = "Delete",
                danger = true,
                onClick = { confirmDelete = true },
            )
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            containerColor = colors.elevatedSurface,
            titleContentColor = colors.onBackground,
            textContentColor = colors.muted,
            title = { Text("Delete photo?") },
            text = { Text("This deletes both the editable negative in Potato and the exported photo in DCIM/Potato.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    onDelete(currentPhoto)
                }) {
                    Text("Delete", color = colors.danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text("Cancel", color = colors.onBackground)
                }
            },
        )
    }
}

@Composable
private fun ViewerActionButton(
    icon: ImageVector,
    label: String,
    accent: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = PotatoTheme.colors
    val shape = RoundedCornerShape(16.dp)
    val tint = when {
        accent -> colors.accent
        danger -> colors.danger
        else -> colors.onBackground
    }
    Row(
        modifier = Modifier
            .clip(shape)
            .background(colors.surface)
            .border(1.dp, if (accent) colors.accent.copy(alpha = 0.55f) else colors.muted.copy(alpha = 0.25f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(imageVector = icon, contentDescription = label, tint = tint)
        Text(text = label, color = tint, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}
