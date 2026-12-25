package com.topaz.enhancer.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.topaz.enhancer.CustomPreset
import com.topaz.enhancer.EnhancementPreset
import com.topaz.enhancer.ModelAssets
import com.topaz.enhancer.PhotoResolutionCap
import com.topaz.enhancer.TopazParams
import com.topaz.enhancer.VideoFramePreviewState
import com.topaz.enhancer.ui.theme.TopazColors
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun TopazPresetControlsCard(
    selectedPreset: EnhancementPreset,
    activeModelAssetPath: String,
    scale: Int,
    availableScales: List<Int>,
    customPresets: List<CustomPreset>,
    activeCustomPresetId: String?,
    autopilotBadge: String?,
    isAutopilotRunning: Boolean = false,
    copyActionLabel: String,
    maxResolutionCap: PhotoResolutionCap? = null,
    onSelectModel: (String) -> Unit,
    onSelectMaxResolutionCap: ((PhotoResolutionCap) -> Unit)? = null,
    onSelectPreset: (EnhancementPreset) -> Unit,
    onSelectCustomPreset: (CustomPreset) -> Unit,
    onDeleteCustomPreset: (String) -> Unit,
    onCopyCustomPresetJson: (CustomPreset) -> Unit,
    onSelectScale: (Int) -> Unit,
    onOpenSavePresetDialog: () -> Unit,
    onOpenImportPresetDialog: () -> Unit,
    onCopySettingsToOtherTab: () -> Unit
) {
    StudioCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "AI Engine & Presets",
                style = MaterialTheme.typography.titleSmall,
                color = TopazColors.TextPrimary
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onOpenImportPresetDialog) {
                    Text("Import", maxLines = 1)
                }
                TextButton(onClick = onOpenSavePresetDialog) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(2.dp))
                    Text("Save", maxLines = 1)
                }
            }
        }

        // Direct Speed-Tagged AI Model Selector
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = activeModelAssetPath == ModelAssets.MODEL_GENERAL_V3,
                onClick = { onSelectModel(ModelAssets.MODEL_GENERAL_V3) },
                label = {
                    Text(
                        text = "Fast Photo 4K",
                        maxLines = 1
                    )
                }
            )
            FilterChip(
                selected = activeModelAssetPath == ModelAssets.MODEL_ANIME_V3,
                onClick = { onSelectModel(ModelAssets.MODEL_ANIME_V3) },
                label = {
                    Text(
                        text = "Fast Anime/Edit",
                        maxLines = 1
                    )
                }
            )
            FilterChip(
                selected = activeModelAssetPath == ModelAssets.MODEL_X4PLUS,
                onClick = { onSelectModel(ModelAssets.MODEL_X4PLUS) },
                label = {
                    Text(
                        text = "Ultra HQ (Slow — 2–5 min)",
                        maxLines = 1
                    )
                }
            )
        }

        if (ModelAssets.isHeavyModel(activeModelAssetPath)) {
            Spacer(modifier = Modifier.height(6.dp))
            StudioPillBadge(
                text = "Heavy 64MB model — expect 2–5 min on mobile",
                accentColor = TopazColors.AmberWarn
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        if (customPresets.isNotEmpty()) {
            Text(
                text = "Saved Custom Presets",
                style = MaterialTheme.typography.labelSmall,
                color = TopazColors.CyanAccent
            )
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                customPresets.forEach { custom ->
                    val isSelected = activeCustomPresetId == custom.id
                    FilterChip(
                        selected = isSelected,
                        onClick = { onSelectCustomPreset(custom) },
                        label = {
                            Text(
                                text = custom.name,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        trailingIcon = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (isSelected) {
                                    Icon(
                                        imageVector = Icons.Default.Share,
                                        contentDescription = "Copy preset JSON",
                                        modifier = Modifier
                                            .size(16.dp)
                                            .clickable { onCopyCustomPresetJson(custom) }
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                }
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Delete preset",
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clickable { onDeleteCustomPreset(custom.id) }
                                )
                            }
                        }
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            EnhancementPreset.entries.forEach { preset ->
                val selected = activeCustomPresetId == null && preset == selectedPreset
                val autopilotIcon: (@Composable () -> Unit)? = if (preset == EnhancementPreset.AUTOPILOT) {
                    @Composable {
                        Icon(
                            imageVector = Icons.Default.AutoFixHigh,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                } else {
                    null
                }
                FilterChip(
                    selected = selected,
                    onClick = { onSelectPreset(preset) },
                    leadingIcon = autopilotIcon,
                    label = {
                        Text(
                            text = preset.displayName,
                            maxLines = 1
                        )
                    }
                )
            }
        }

        val activeCustom = activeCustomPresetId?.let { id -> customPresets.firstOrNull { it.id == id } }
        val descriptionText = if (activeCustom != null) {
            "Custom \"${activeCustom.name}\" • ${ModelAssets.shortNameFor(activeCustom.modelAssetPath)} (${activeCustom.scale}x)"
        } else {
            selectedPreset.description
        }
        Text(
            text = descriptionText,
            style = MaterialTheme.typography.bodySmall,
            color = TopazColors.TextMuted
        )

        if (autopilotBadge != null || isAutopilotRunning) {
            Spacer(modifier = Modifier.height(8.dp))
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                border = BorderStroke(1.dp, TopazColors.CyanAccent.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (isAutopilotRunning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.AutoFixHigh,
                            contentDescription = null,
                            tint = TopazColors.CyanAccent,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = autopilotBadge ?: "Autopilot analyzing...",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(
                    text = "Scale",
                    style = MaterialTheme.typography.labelLarge,
                    color = TopazColors.TextPrimary
                )
                Text(
                    text = ModelAssets.displayNameFor(activeModelAssetPath),
                    style = MaterialTheme.typography.labelSmall,
                    color = TopazColors.TextMuted
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                availableScales.forEach { s ->
                    FilterChip(
                        selected = scale == s,
                        onClick = { onSelectScale(s) },
                        label = {
                            Text(if (s == 1) "1x (Orig)" else "${s}x")
                        }
                    )
                }
            }
        }

        if (maxResolutionCap != null && onSelectMaxResolutionCap != null) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "Max Output Resolution",
                style = MaterialTheme.typography.labelLarge,
                color = TopazColors.TextPrimary
            )
            Text(
                text = "Smartly pre-scales huge camera photos so 4x AI finishes cleanly without RAM spikes",
                style = MaterialTheme.typography.labelSmall,
                color = TopazColors.TextMuted
            )
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                PhotoResolutionCap.entries.forEach { cap ->
                    FilterChip(
                        selected = maxResolutionCap == cap,
                        onClick = { onSelectMaxResolutionCap(cap) },
                        label = {
                            Text(
                                text = cap.displayName,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
        OutlinedButton(
            onClick = onCopySettingsToOtherTab,
            border = BorderStroke(1.dp, TopazColors.CardBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(
                imageVector = Icons.Default.Share,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(copyActionLabel, maxLines = 1)
        }
    }
}

@Composable
fun TopazStudioParametersCard(
    params: TopazParams,
    faceStrength: Float,
    isVideoTab: Boolean,
    rifeSceneCutSensitivity: Float = 0.25f,
    enableRife: Boolean = false,
    sceneCutGuard: Boolean = true,
    onParamsChange: ((TopazParams) -> TopazParams) -> Unit,
    onFaceStrengthChange: (Float) -> Unit,
    onRifeSensitivityChange: ((Float) -> Unit)? = null,
    onResetToPreset: () -> Unit,
    onCopyJsonToClipboard: () -> Unit
) {
    var expanded by rememberSaveable { mutableStateOf(false) }

    StudioCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = null,
                    tint = TopazColors.CyanAccent,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column {
                    Text(
                        text = "Topaz Studio Parameters",
                        style = MaterialTheme.typography.titleSmall,
                        color = TopazColors.TextPrimary
                    )
                    Text(
                        text = "Sharp ${(params.sharpen * 100).roundToInt()}% • Detail ${(params.recoverDetail * 100).roundToInt()}% • Denoise ${(params.denoise * 100).roundToInt()}% • Grain ${(params.filmGrain * 100).roundToInt()}%",
                        style = MaterialTheme.typography.labelSmall,
                        color = TopazColors.TextMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Icon(
                imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                contentDescription = if (expanded) "Collapse" else "Expand",
                tint = TopazColors.TextMuted
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(modifier = Modifier.padding(top = 10.dp)) {
                HorizontalDivider(color = TopazColors.CardBorder)
                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Granular Enhancement Controls",
                        style = MaterialTheme.typography.labelMedium,
                        color = TopazColors.CyanAccent
                    )
                    Row {
                        TextButton(onClick = onCopyJsonToClipboard) {
                            Text("Copy JSON", maxLines = 1)
                        }
                        TextButton(onClick = onResetToPreset) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Reset", maxLines = 1)
                        }
                    }
                }

                ParameterSlider(
                    label = "Sharpen (FidelityFX CAS)",
                    value = params.sharpen,
                    valueRange = 0f..1f,
                    onValueChange = { v -> onParamsChange { it.copy(sharpen = v) } }
                )
                ParameterSlider(
                    label = "Recover Detail (Micro-Contrast)",
                    value = params.recoverDetail,
                    valueRange = 0f..1f,
                    onValueChange = { v -> onParamsChange { it.copy(recoverDetail = v) } }
                )
                ParameterSlider(
                    label = "Denoise (Edge-Preserving)",
                    value = params.denoise,
                    valueRange = 0f..1f,
                    onValueChange = { v -> onParamsChange { it.copy(denoise = v) } }
                )
                ParameterSlider(
                    label = "Anti-Halo (Overshoot Clamp)",
                    value = params.antiHalo,
                    valueRange = 0f..1f,
                    onValueChange = { v -> onParamsChange { it.copy(antiHalo = v) } }
                )
                ParameterSlider(
                    label = "Film Grain (Organic Texture)",
                    value = params.filmGrain,
                    valueRange = 0f..0.5f,
                    onValueChange = { v -> onParamsChange { it.copy(filmGrain = v) } }
                )
                ParameterSlider(
                    label = "Original Detail Mix",
                    value = params.originalMix,
                    valueRange = 0f..1f,
                    onValueChange = { v -> onParamsChange { it.copy(originalMix = v) } }
                )
                ParameterSlider(
                    label = "Face Recovery Strength",
                    value = faceStrength,
                    valueRange = 0f..1f,
                    onValueChange = onFaceStrengthChange
                )

                if (isVideoTab && onRifeSensitivityChange != null) {
                    ParameterSlider(
                        label = if (enableRife && sceneCutGuard) {
                            "RIFE Scene-Cut Sensitivity"
                        } else {
                            "RIFE Scene-Cut Sensitivity (enable RIFE + Guard)"
                        },
                        value = rifeSceneCutSensitivity,
                        valueRange = 0.10f..0.50f,
                        enabled = enableRife && sceneCutGuard,
                        onValueChange = onRifeSensitivityChange
                    )
                }
            }
        }
    }
}

@Composable
private fun ParameterSlider(
    label: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    enabled: Boolean = true,
    onValueChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = if (enabled) TopazColors.TextPrimary else TopazColors.TextMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "${(value * 100f).roundToInt()}%",
                style = MaterialTheme.typography.labelMedium,
                color = if (enabled) TopazColors.CyanAccent else TopazColors.TextMuted,
                fontWeight = FontWeight.SemiBold
            )
        }
        Slider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = onValueChange,
            valueRange = valueRange,
            enabled = enabled
        )
    }
}

@Composable
fun SaveCustomPresetDialog(
    defaultName: String,
    summaryText: String,
    jsonPreview: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf(defaultName) }
    var copiedFeedback by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = TopazColors.CardSurface,
        title = { Text("Save Custom Preset") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Preset Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = summaryText,
                    style = MaterialTheme.typography.bodySmall,
                    color = TopazColors.TextMuted
                )
                OutlinedButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(jsonPreview))
                        copiedFeedback = true
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = if (copiedFeedback) Icons.Default.Check else Icons.Default.Share,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (copiedFeedback) "Preset JSON Copied" else "Copy Preset JSON")
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(name) },
                enabled = name.trim().isNotEmpty()
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
fun ImportPresetJsonDialog(
    onImport: (String) -> Result<CustomPreset>,
    onDismiss: () -> Unit
) {
    var rawJson by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    val clipboard = LocalClipboardManager.current

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = TopazColors.CardSurface,
        title = { Text("Import Preset JSON") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        val pasted = clipboard.getText()?.text ?: ""
                        if (pasted.isNotBlank()) {
                            rawJson = pasted
                            errorMsg = null
                        } else {
                            errorMsg = "Clipboard is empty."
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Paste from Clipboard")
                }
                OutlinedTextField(
                    value = rawJson,
                    onValueChange = {
                        rawJson = it
                        errorMsg = null
                    },
                    label = { Text("Preset JSON") },
                    minLines = 4,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth()
                )
                errorMsg?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = TopazColors.ErrorRed
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val res = onImport(rawJson)
                    res.onSuccess { onDismiss() }
                    res.onFailure { err -> errorMsg = err.message ?: "Invalid JSON" }
                },
                enabled = rawJson.trim().isNotEmpty()
            ) {
                Text("Import & Apply")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
fun VideoFramePreviewDialog(
    previewState: VideoFramePreviewState,
    canStartFullRender: Boolean,
    onStartFullRender: () -> Unit,
    onDismiss: () -> Unit
) {
    if (previewState is VideoFramePreviewState.Idle) return

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = TopazColors.CardSurface,
            border = BorderStroke(1.dp, TopazColors.CardBorder),
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .padding(vertical = 16.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "1-Frame Live Preview",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Close preview")
                    }
                }

                when (previewState) {
                    is VideoFramePreviewState.Idle -> Unit

                    is VideoFramePreviewState.Loading -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CircularProgressIndicator()
                            Text(
                                text = previewState.stageLabel,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                        OutlinedButton(
                            onClick = onDismiss,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Cancel")
                        }
                    }

                    is VideoFramePreviewState.Error -> {
                        Text(
                            text = previewState.message,
                            style = MaterialTheme.typography.bodyMedium,
                            color = TopazColors.ErrorRed
                        )
                        Button(
                            onClick = onDismiss,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Close")
                        }
                    }

                    is VideoFramePreviewState.Ready -> {
                        val afterLabel = if (previewState.facesRestored > 0) {
                            "AFTER (${previewState.scaleUsed}x + ${previewState.facesRestored}F)"
                        } else {
                            "AFTER (${previewState.scaleUsed}x)"
                        }
                        BeforeAfterSlider(
                            beforeBitmap = previewState.beforeBitmap,
                            afterBitmap = previewState.afterBitmap,
                            afterLabel = afterLabel,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(360.dp)
                        )

                        Text(
                            text = previewState.summaryLabel,
                            style = MaterialTheme.typography.labelLarge,
                            color = TopazColors.CyanAccent
                        )

                        val secPos = previewState.framePositionMs / 1000f
                        val faceNote = if (previewState.facesRestored > 0) {
                            " • ${previewState.facesRestored} face(s) restored"
                        } else {
                            ""
                        }
                        Text(
                            text = String.format(
                                Locale.US,
                                "Frame @ %.1fs • %dx%d → %dx%d • %.2fs (%s)%s",
                                secPos,
                                previewState.beforeBitmap.width,
                                previewState.beforeBitmap.height,
                                previewState.afterBitmap.width,
                                previewState.afterBitmap.height,
                                previewState.elapsedMs / 1000f,
                                if (previewState.isVulkan) "Vulkan GPU" else "CPU Mode",
                                faceNote
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = TopazColors.TextMuted
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = onDismiss,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Adjust Sliders")
                            }
                            if (canStartFullRender) {
                                Button(
                                    onClick = {
                                        onDismiss()
                                        onStartFullRender()
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.PlayArrow,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Render Video", maxLines = 1)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
