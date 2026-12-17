package app.potato.camera.ui.settings

import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.potato.camera.camera.CameraController
import app.potato.camera.camera.CameraProfile
import app.potato.camera.camera.Quality
import app.potato.camera.camera.label
import app.potato.camera.data.UserSettings
import app.potato.camera.ui.theme.PotatoTheme
import app.potato.camera.ui.theme.ThemeMode
import app.potato.camera.util.ShutterSoundPreset
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsAndCapabilitySheet(
    settings: UserSettings,
    onThemeModeChange: (ThemeMode) -> Unit,
    onQualityChange: (Quality) -> Unit,
    onFlashEffectChange: (Boolean) -> Unit,
    onFlashEffectStrengthChange: (Float) -> Unit,
    onShutterSoundChange: (Boolean) -> Unit,
    onShutterSoundPresetSelect: (ShutterSoundPreset) -> Unit,
    onShowGridChange: (Boolean) -> Unit,
    onSaveLocationChange: (Boolean) -> Unit,
    profile: CameraProfile?,
    cameraState: CameraController.State,
    coreVersion: String,
    onDismiss: () -> Unit,
) {
    val colors = PotatoTheme.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var showHardwareSpecs by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.elevatedSurface,
        contentColor = colors.onBackground,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
        ) {
            Text(
                text = "SETTINGS",
                color = colors.muted,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.5.sp,
            )
            Spacer(Modifier.height(14.dp))

            // 1. Theme (Dark / Light / System)
            Text(
                text = "Theme",
                color = colors.onBackground,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                text = "Switch between darkroom, clean daylight, or system appearance",
                color = colors.muted,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(10.dp))

            SegmentedOptionRow(
                options = ThemeMode.entries,
                selectedOption = settings.themeMode,
                label = { it.label },
                onSelect = onThemeModeChange,
            )

            Spacer(Modifier.height(18.dp))
            HorizontalDivider(color = colors.muted.copy(alpha = 0.16f))
            Spacer(Modifier.height(14.dp))

            // 2. Quality (Max / High / Standard)
            Text(
                text = "Image Quality",
                color = colors.onBackground,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                text = "Relative to the active physical lens (Max shoots full sensor MP)",
                color = colors.muted,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(10.dp))

            SegmentedOptionRow(
                options = Quality.entries,
                selectedOption = settings.quality,
                label = { it.label },
                onSelect = onQualityChange,
            )

            Spacer(Modifier.height(18.dp))
            HorizontalDivider(color = colors.muted.copy(alpha = 0.16f))

            // 3. 3D Xenon Film Flash Effect on/off + pre-shot strength slider (10%–100%, 5% steps)
            SettingToggleRow(
                title = "Film Flash Effect",
                subtitle = "3D Xenon strobe falloff & contrast when flash fires",
                checked = settings.flashEffectEnabled,
                onCheckedChange = onFlashEffectChange,
            )
            AnimatedVisibility(visible = settings.flashEffectEnabled) {
                val view = LocalView.current
                val persistedPct = ((settings.flashEffectStrength * 20f).roundToInt() * 5).coerceIn(10, 100)
                var sliderPct by remember(persistedPct) { mutableIntStateOf(persistedPct) }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Flash Strength",
                            color = colors.muted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "$sliderPct%",
                            color = colors.accent,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    Slider(
                        value = sliderPct.toFloat(),
                        onValueChange = { raw ->
                            val snapped = ((raw / 5f).roundToInt() * 5).coerceIn(10, 100)
                            if (snapped != sliderPct) {
                                sliderPct = snapped
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                onFlashEffectStrengthChange(snapped / 100f)
                            }
                        },
                        valueRange = 10f..100f,
                        steps = 17,
                        colors = SliderDefaults.colors(
                            thumbColor = colors.accent,
                            activeTrackColor = colors.accent,
                            inactiveTrackColor = colors.sheetControlSurface,
                            activeTickColor = Color.Transparent,
                            inactiveTickColor = colors.muted.copy(alpha = 0.25f),
                        ),
                    )
                }
            }
            HorizontalDivider(color = colors.muted.copy(alpha = 0.16f))

            // 4. Shutter sound on/off + inline camera shutter picker & live audition
            SettingToggleRow(
                title = "Shutter Sound",
                subtitle = if (settings.shutterSound) {
                    "${settings.shutterSoundPreset.displayName} · ${settings.shutterSoundPreset.subtitle}"
                } else {
                    "Mechanical shutter audio off"
                },
                checked = settings.shutterSound,
                onCheckedChange = onShutterSoundChange,
            )
            AnimatedVisibility(visible = settings.shutterSound) {
                ShutterPresetPicker(
                    selectedPreset = settings.shutterSoundPreset,
                    onSelect = onShutterSoundPresetSelect,
                )
            }
            HorizontalDivider(color = colors.muted.copy(alpha = 0.16f))

            // 5. Grid lines on/off
            SettingToggleRow(
                title = "Grid Lines",
                subtitle = "3×3 rule-of-thirds composition guide",
                checked = settings.showGrid,
                onCheckedChange = onShowGridChange,
            )
            HorizontalDivider(color = colors.muted.copy(alpha = 0.16f))

            // 6. Save location GPS on/off
            SettingToggleRow(
                title = "Save Location",
                subtitle = "Embed GPS coordinates into photo EXIF",
                checked = settings.saveLocation,
                onCheckedChange = onSaveLocationChange,
            )
            HorizontalDivider(color = colors.muted.copy(alpha = 0.16f))

            Spacer(Modifier.height(12.dp))

            // Collapsible Device Camera Capabilities inspector
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { showHardwareSpecs = !showHardwareSpecs }
                    .padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "DEVICE CAMERA SPECS",
                    color = colors.muted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.4.sp,
                )
                Text(
                    text = if (showHardwareSpecs) "HIDE" else "SHOW",
                    color = colors.accent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                )
            }

            AnimatedVisibility(visible = showHardwareSpecs) {
                Column(modifier = Modifier.padding(top = 6.dp)) {
                    InfoRow("Rust Film Engine", "v$coreVersion")
                    if (cameraState is CameraController.State.Ready) {
                        InfoRow("Active Stream", cameraState.config.description)
                        InfoRow("Preview Stream", "${cameraState.previewSize.width}×${cameraState.previewSize.height}")
                    }

                    if (profile != null) {
                        InfoRow("Camera ID", "${profile.cameraId} (${profile.hardwareLevel})")
                        InfoRow("Multi-Camera HAL", if (profile.isLogicalMultiCamera) "Yes (auto lens switch)" else "Single")
                        InfoRow("Max Reported MP", "%.1f MP".format(profile.maxMegapixels))
                        InfoRow(
                            "Full-Sensor Mode",
                            profile.maxResJpegSize?.label() ?: "Not exposed to 3rd-party apps",
                        )
                        InfoRow(
                            "Ultra HDR (10-bit)",
                            if (profile.ultraHdrSupported) "Supported (${profile.jpegRSizes.first().label()})"
                            else "Not supported (using 8-bit JPEG)",
                        )
                        InfoRow("Zoom Range", "%.2fx – %.1fx".format(profile.zoomMin, profile.zoomMax))
                        InfoRow("Hardware EV", "%+.1f .. %+.1f EV (step %.2f)".format(profile.evMin, profile.evMax, profile.aeCompensationStep))

                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "Physical Lenses (${profile.physicalLenses.size})",
                            color = colors.onBackground,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(4.dp))
                        profile.physicalLenses.forEach { lens ->
                            val res = (lens.maxResSize ?: lens.maxSize)?.label() ?: "stream hidden"
                            InfoRow("Lens #${lens.id} (${"%.1f".format(lens.focalLengthMm)} mm)", res)
                        }
                    } else {
                        Text(text = "No back camera profile available.", color = colors.muted, fontSize = 12.sp)
                    }
                }
            }

            Spacer(Modifier.height(26.dp))
        }
    }
}

@Composable
private fun ShutterPresetPicker(
    selectedPreset: ShutterSoundPreset,
    onSelect: (ShutterSoundPreset) -> Unit,
) {
    val colors = PotatoTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Camera Shutter",
                color = colors.muted,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = "TAP TO PREVIEW",
                color = colors.accent,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 0.8.sp,
            )
        }

        // Full-width card for Potato's original default sound
        ShutterPresetCard(
            preset = ShutterSoundPreset.DEFAULT,
            selected = selectedPreset == ShutterSoundPreset.DEFAULT,
            compact = false,
            onClick = { onSelect(ShutterSoundPreset.DEFAULT) },
            modifier = Modifier.fillMaxWidth(),
        )

        // Symmetrical 2×3 grid for the 6 iconic film camera brands
        ShutterSoundPreset.CAMERA_BRANDS.chunked(2).forEach { pair ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                pair.forEach { preset ->
                    ShutterPresetCard(
                        preset = preset,
                        selected = selectedPreset == preset,
                        compact = true,
                        onClick = { onSelect(preset) },
                        modifier = Modifier.weight(1f),
                    )
                }
                if (pair.size == 1) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun ShutterPresetCard(
    preset: ShutterSoundPreset,
    selected: Boolean,
    compact: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PotatoTheme.colors
    val shape = RoundedCornerShape(10.dp)
    val backgroundColor = if (selected) {
        colors.accentFill.copy(alpha = if (colors.isDark) 0.16f else 0.14f)
    } else {
        colors.sheetControlSurface
    }
    val borderColor = if (selected) {
        colors.accent
    } else {
        colors.muted.copy(alpha = 0.28f)
    }

    Column(
        modifier = modifier
            .clip(shape)
            .background(backgroundColor)
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = borderColor,
                shape = shape,
            )
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(horizontal = 11.dp, vertical = 9.dp),
    ) {
        if (compact) {
            // Stack format tag above camera name so longer names ("Hasselblad 500C/M") never clip on 360dp screens
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = preset.formatTag,
                    color = if (selected) colors.accent else colors.muted,
                    fontSize = 10.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
                if (selected) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(colors.accent),
                    )
                }
            }
            Spacer(Modifier.height(3.dp))
            Text(
                text = preset.displayName,
                color = colors.onBackground,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = preset.displayName,
                    color = colors.onBackground,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 6.dp),
                )
                Text(
                    text = preset.formatTag,
                    color = if (selected) colors.accent else colors.muted,
                    fontSize = 10.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
            }
        }
        Spacer(Modifier.height(2.dp))
        Text(
            text = preset.subtitle,
            color = colors.muted,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun <T> SegmentedOptionRow(
    options: List<T>,
    selectedOption: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
) {
    val colors = PotatoTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { option ->
            val selected = option == selectedOption
            val shape = RoundedCornerShape(8.dp)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(shape)
                    .background(if (selected) colors.accentFill else colors.sheetControlSurface)
                    .border(
                        width = 1.dp,
                        color = if (selected) colors.accentFill else colors.muted.copy(alpha = 0.35f),
                        shape = shape,
                    )
                    .clickable { onSelect(option) }
                    .padding(vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = label(option),
                    color = if (selected) colors.onAccentFill else colors.onBackground,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = PotatoTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(text = title, color = colors.onBackground, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(2.dp))
            Text(text = subtitle, color = colors.muted, fontSize = 12.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = if (colors.isDark) colors.onAccentFill else Color.White,
                checkedTrackColor = if (colors.isDark) colors.accentFill else colors.accent,
                uncheckedThumbColor = colors.muted,
                uncheckedTrackColor = colors.sheetControlSurface,
                uncheckedBorderColor = colors.muted.copy(alpha = 0.45f),
            ),
        )
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    val colors = PotatoTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, color = colors.muted, fontSize = 12.sp)
        Text(
            text = value,
            color = colors.onBackground,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}
