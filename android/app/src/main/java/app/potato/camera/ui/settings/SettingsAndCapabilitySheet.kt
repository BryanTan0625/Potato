package app.potato.camera.ui.settings

import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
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

private enum class ExpandableSetting {
    THEME,
    QUALITY,
    SHUTTER_SOUND,
}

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
    onDateStampEnabledChange: (Boolean) -> Unit,
    onShowGridChange: (Boolean) -> Unit,
    onRememberCameraSettingsChange: (Boolean) -> Unit,
    onSaveLocationChange: (Boolean) -> Unit,
    locationStatusMessage: String? = null,
    profile: CameraProfile?,
    cameraState: CameraController.State,
    coreVersion: String,
    onDismiss: () -> Unit,
) {
    val colors = PotatoTheme.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var expandedSetting by remember { mutableStateOf<ExpandableSetting?>(null) }
    var showHardwareSpecs by remember { mutableStateOf(false) }

    LaunchedEffect(settings.shutterSound) {
        if (!settings.shutterSound && expandedSetting == ExpandableSetting.SHUTTER_SOUND) {
            expandedSetting = null
        }
    }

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
            Spacer(Modifier.height(6.dp))

            // 1. Theme (Dark / Light / System) — collapsible dropdown list
            SettingDropdownRow(
                title = "Theme",
                subtitle = "Darkroom, daylight, or system appearance",
                selectedValueLabel = settings.themeMode.label,
                options = ThemeMode.entries,
                selectedOption = settings.themeMode,
                optionLabel = { it.label },
                optionSubtitle = { mode ->
                    when (mode) {
                        ThemeMode.DARK -> "Low-glare darkroom palette"
                        ThemeMode.LIGHT -> "Clean daylight palette"
                        ThemeMode.SYSTEM -> "Follow system dark mode"
                    }
                },
                expanded = expandedSetting == ExpandableSetting.THEME,
                onToggleExpanded = {
                    expandedSetting = if (expandedSetting == ExpandableSetting.THEME) null else ExpandableSetting.THEME
                },
                onSelect = { mode ->
                    onThemeModeChange(mode)
                    expandedSetting = null
                },
            )
            HorizontalDivider(color = colors.muted.copy(alpha = 0.16f))

            // 2. Image Quality (Max / High / Standard) — collapsible dropdown list
            SettingDropdownRow(
                title = "Image Quality",
                subtitle = "Relative to the active physical lens",
                selectedValueLabel = settings.quality.label,
                options = Quality.entries,
                selectedOption = settings.quality,
                optionLabel = { it.label },
                optionSubtitle = { quality ->
                    when (quality) {
                        Quality.MAX -> "Full sensor MP when available"
                        Quality.HIGH -> "Balanced ~12 MP capture"
                        Quality.STANDARD -> "Fast compact ~5 MP capture"
                    }
                },
                expanded = expandedSetting == ExpandableSetting.QUALITY,
                onToggleExpanded = {
                    expandedSetting = if (expandedSetting == ExpandableSetting.QUALITY) null else ExpandableSetting.QUALITY
                },
                onSelect = { quality ->
                    onQualityChange(quality)
                    expandedSetting = null
                },
            )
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
                var sliderPct by remember { mutableIntStateOf(persistedPct) }
                var isDragging by remember { mutableStateOf(false) }
                LaunchedEffect(persistedPct, isDragging) {
                    if (!isDragging) sliderPct = persistedPct
                }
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
                            isDragging = true
                            val snapped = ((raw / 5f).roundToInt() * 5).coerceIn(10, 100)
                            if (snapped != sliderPct) {
                                sliderPct = snapped
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                        },
                        onValueChangeFinished = {
                            isDragging = false
                            onFlashEffectStrengthChange(sliderPct / 100f)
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

            // 4. Shutter sound on/off + collapsible camera shutter dropdown list
            SettingToggleRow(
                title = "Shutter Sound",
                subtitle = if (settings.shutterSound) {
                    "Mechanical shutter audio & matched haptics"
                } else {
                    "Mechanical shutter audio off"
                },
                checked = settings.shutterSound,
                onCheckedChange = onShutterSoundChange,
            )
            AnimatedVisibility(visible = settings.shutterSound) {
                SettingDropdownRow(
                    title = "Camera Shutter",
                    subtitle = settings.shutterSoundPreset.subtitle,
                    selectedValueLabel = settings.shutterSoundPreset.displayName,
                    options = ShutterSoundPreset.entries,
                    selectedOption = settings.shutterSoundPreset,
                    optionLabel = { it.displayName },
                    optionTag = { it.formatTag },
                    optionSubtitle = { it.subtitle },
                    expanded = expandedSetting == ExpandableSetting.SHUTTER_SOUND,
                    onToggleExpanded = {
                        expandedSetting =
                            if (expandedSetting == ExpandableSetting.SHUTTER_SOUND) null else ExpandableSetting.SHUTTER_SOUND
                    },
                    onSelect = { preset ->
                        onShutterSoundPresetSelect(preset)
                        expandedSetting = null
                    },
                    compactTop = true,
                )
            }
            HorizontalDivider(color = colors.muted.copy(alpha = 0.16f))

            // 5. Vintage CCD Date & Time Stamp on/off
            SettingToggleRow(
                title = "Date & Time Stamp",
                subtitle = "Bake vintage CCD date & time into saved photos",
                checked = settings.dateStampEnabled,
                onCheckedChange = onDateStampEnabledChange,
            )
            HorizontalDivider(color = colors.muted.copy(alpha = 0.16f))

            // 6. Grid lines on/off
            SettingToggleRow(
                title = "Grid Lines",
                subtitle = "3×3 rule-of-thirds composition guide",
                checked = settings.showGrid,
                onCheckedChange = onShowGridChange,
            )
            HorizontalDivider(color = colors.muted.copy(alpha = 0.16f))

            // 6. Remember live-view camera settings across restarts
            SettingToggleRow(
                title = "Remember Camera Settings",
                subtitle = "Keep film, ratio, lens filter, EV, zoom & controls across restarts",
                checked = settings.rememberCameraSettings,
                onCheckedChange = onRememberCameraSettingsChange,
            )
            HorizontalDivider(color = colors.muted.copy(alpha = 0.16f))

            // 7. Save location GPS on/off
            SettingToggleRow(
                title = "Save Location",
                subtitle = "Embed GPS coordinates into photo EXIF",
                checked = settings.saveLocation,
                onCheckedChange = onSaveLocationChange,
            )
            if (!locationStatusMessage.isNullOrBlank()) {
                Text(
                    text = locationStatusMessage,
                    color = colors.danger,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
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
                        InfoRow("Active Camera", if (profile.isFrontFacing) "Front (Selfie)" else "Back (Main)")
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
                        Text(text = "No camera profile available.", color = colors.muted, fontSize = 12.sp)
                    }
                }
            }

            Spacer(Modifier.height(26.dp))
        }
    }
}

@Composable
private fun <T> SettingDropdownRow(
    title: String,
    subtitle: String,
    selectedValueLabel: String,
    options: List<T>,
    selectedOption: T,
    optionLabel: (T) -> String,
    optionTag: ((T) -> String)? = null,
    optionSubtitle: ((T) -> String)? = null,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onSelect: (T) -> Unit,
    compactTop: Boolean = false,
) {
    val colors = PotatoTheme.colors
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "dropdownChevron",
    )
    val pillShape = RoundedCornerShape(8.dp)
    val listShape = RoundedCornerShape(10.dp)

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggleExpanded)
                .padding(
                    top = if (compactTop) 2.dp else 12.dp,
                    bottom = 12.dp,
                ),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp),
            ) {
                Text(
                    text = title,
                    color = colors.onBackground,
                    fontSize = if (compactTop) 13.sp else 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    color = colors.muted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(
                modifier = Modifier
                    .widthIn(max = 180.dp)
                    .clip(pillShape)
                    .background(colors.sheetControlSurface)
                    .border(
                        width = 1.dp,
                        color = if (expanded) colors.accent else colors.muted.copy(alpha = 0.30f),
                        shape = pillShape,
                    )
                    .padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = selectedValueLabel,
                    color = if (expanded) colors.accent else colors.onBackground,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(4.dp))
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = if (expanded) "Collapse $title options" else "Expand $title options",
                    tint = if (expanded) colors.accent else colors.muted,
                    modifier = Modifier
                        .size(16.dp)
                        .rotate(chevronRotation),
                )
            }
        }

        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp)
                    .clip(listShape)
                    .background(colors.sheetControlSurface)
                    .border(
                        width = 1.dp,
                        color = colors.muted.copy(alpha = 0.24f),
                        shape = listShape,
                    ),
            ) {
                options.forEachIndexed { index, option ->
                    val selected = option == selectedOption
                    val rowBg = if (selected) {
                        colors.accentFill.copy(alpha = if (colors.isDark) 0.16f else 0.13f)
                    } else {
                        Color.Transparent
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(rowBg)
                            .selectable(
                                selected = selected,
                                role = Role.RadioButton,
                                onClick = { onSelect(option) },
                            )
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 10.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = optionLabel(option),
                                    color = if (selected) colors.accent else colors.onBackground,
                                    fontSize = 14.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                optionTag?.invoke(option)?.let { tag ->
                                    Text(
                                        text = tag,
                                        color = if (selected) colors.accent else colors.muted,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Medium,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 1,
                                    )
                                }
                            }
                            optionSubtitle?.invoke(option)?.let { desc ->
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = desc,
                                    color = colors.muted,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        if (selected) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = "Selected",
                                tint = colors.accent,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                    if (index < options.lastIndex) {
                        HorizontalDivider(color = colors.muted.copy(alpha = 0.14f))
                    }
                }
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
