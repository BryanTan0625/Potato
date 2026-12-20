package app.potato.camera.ui.components

import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.potato.camera.ui.orientation.LocalUiRotation
import app.potato.camera.ui.theme.PotatoTheme
import uniffi.potato_core.FilmInfo

private const val GRID_COLUMNS = 3
private const val GRID_VISIBLE_ROWS = 3

/**
 * Computes the first visible grid item index so [selectedIndex] is immediately visible
 * within a [columns]×[visibleRows] viewport when the overlay opens.
 */
internal fun initialGridScrollIndex(
    selectedIndex: Int,
    columns: Int = GRID_COLUMNS,
    visibleRows: Int = GRID_VISIBLE_ROWS,
): Int {
    if (selectedIndex < 0 || columns <= 0 || visibleRows <= 0) return 0
    val selectedRow = selectedIndex / columns
    val topRow = (selectedRow - (visibleRows - 1)).coerceAtLeast(0)
    return topRow * columns
}

/**
 * Half-transparent 3×3 filter grid overlaid directly over the live camera viewfinder.
 * Shows 3×3 films at a time with vertical scrolling for remaining stocks and a subtle bottom
 * fade/chevron cue when more rows sit below the fold.
 */
@Composable
fun FilmGridOverlay(
    films: List<FilmInfo>,
    selectedFilmId: String,
    onSelect: (FilmInfo) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    uiRotationDegrees: Float = LocalUiRotation.current,
) {
    val colors = PotatoTheme.colors
    val view = LocalView.current

    val initialFirstIndex = remember(films, selectedFilmId) {
        initialGridScrollIndex(films.indexOfFirst { it.id == selectedFilmId })
    }
    val gridState = rememberLazyGridState(initialFirstVisibleItemIndex = initialFirstIndex)
    val canScrollForward by remember { derivedStateOf { gridState.canScrollForward } }
    val canScrollBackward by remember { derivedStateOf { gridState.canScrollBackward } }
    val bottomCueAlpha by animateFloatAsState(
        targetValue = if (canScrollForward) 1f else 0f,
        animationSpec = tween(160),
        label = "gridBottomCue",
    )
    val topCueAlpha by animateFloatAsState(
        targetValue = if (canScrollBackward) 1f else 0f,
        animationSpec = tween(160),
        label = "gridTopCue",
    )

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.56f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
    ) {
        val horizontalPad = 12.dp
        val verticalPad = 12.dp
        val horizontalGap = 10.dp
        val verticalGap = 8.dp

        val cellWidth = ((maxWidth - horizontalPad * 2 - horizontalGap * (GRID_COLUMNS - 1)) / GRID_COLUMNS)
            .coerceAtLeast(72.dp)
        val rowHeight = ((maxHeight - verticalPad * 2 - verticalGap * (GRID_VISIBLE_ROWS - 1)) / GRID_VISIBLE_ROWS)
            .coerceAtLeast(88.dp)
        // Bounded so 6:4 box + label fit inside rowHeight (even in 1:1 ratio) and ±90° rotation never clips
        val maxWidthForRowHeight = ((rowHeight - 30.dp).coerceAtLeast(36.dp)) * 1.5f
        val tileContentWidth = minOf(cellWidth * 0.94f, rowHeight * 0.94f, maxWidthForRowHeight)

        LazyVerticalGrid(
            columns = GridCells.Fixed(GRID_COLUMNS),
            state = gridState,
            contentPadding = PaddingValues(horizontal = horizontalPad, vertical = verticalPad),
            horizontalArrangement = Arrangement.spacedBy(horizontalGap),
            verticalArrangement = Arrangement.spacedBy(verticalGap),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(films, key = { it.id }) { film ->
                val selected = film.id == selectedFilmId
                val tileScale by animateFloatAsState(
                    targetValue = if (selected) 1.04f else 0.97f,
                    animationSpec = tween(durationMillis = 140),
                    label = "gridTileScale",
                )
                val ringShape = RoundedCornerShape(9.dp)

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(rowHeight)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            if (selected) {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                onDismiss()
                            } else {
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                onSelect(film)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        modifier = Modifier
                            .width(tileContentWidth)
                            .graphicsLayer {
                                rotationZ = uiRotationDegrees
                                scaleX = tileScale
                                scaleY = tileScale
                            },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(1.5f)
                                .then(
                                    if (selected) {
                                        Modifier
                                            .border(2.dp, colors.accent, ringShape)
                                            .padding(2.5.dp)
                                    } else {
                                        Modifier
                                            .border(1.dp, Color.White.copy(alpha = 0.20f), ringShape)
                                            .padding(2.5.dp)
                                    }
                                ),
                        ) {
                            FilmBoxArt(
                                filmId = film.id,
                                compact = false,
                                cornerRadius = 6.5.dp,
                                contentDescription = null,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }

                        Spacer(Modifier.height(5.dp))

                        Text(
                            text = film.name,
                            color = if (selected) colors.accent else Color(0xFFF3EFE8),
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            lineHeight = 13.sp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }

        // Subtle top fade when scrolled down past row 1
        if (topCueAlpha > 0.01f) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .height(22.dp)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.45f * topCueAlpha),
                                Color.Transparent,
                            )
                        )
                    ),
            )
        }

        // Subtle bottom fade + minimal downward chevron cue when row 4+ sits below the fold
        if (bottomCueAlpha > 0.01f) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(30.dp)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Transparent,
                                Color.Black.copy(alpha = 0.55f * bottomCueAlpha),
                            )
                        )
                    ),
                contentAlignment = Alignment.BottomCenter,
            ) {
                Canvas(
                    modifier = Modifier
                        .padding(bottom = 5.dp)
                        .size(width = 18.dp, height = 8.dp),
                ) {
                    val stroke = 1.8.dp.toPx()
                    val color = Color.White.copy(alpha = 0.65f * bottomCueAlpha)
                    val midX = size.width * 0.5f
                    drawLine(color, Offset(2f, 2f), Offset(midX, size.height - 2f), stroke, StrokeCap.Round)
                    drawLine(color, Offset(size.width - 2f, 2f), Offset(midX, size.height - 2f), stroke, StrokeCap.Round)
                }
            }
        }
    }
}
