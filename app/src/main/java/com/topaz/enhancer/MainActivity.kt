package com.topaz.enhancer

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.CompareArrows
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.topaz.enhancer.models.ModelDownloadStatus
import com.topaz.enhancer.models.ModelManager
import com.topaz.enhancer.models.ModelManagerSheet
import com.topaz.enhancer.ui.components.BeforeAfterSlider
import com.topaz.enhancer.ui.components.ImportPresetJsonDialog
import com.topaz.enhancer.ui.components.SaveCustomPresetDialog
import com.topaz.enhancer.ui.components.StudioCard
import com.topaz.enhancer.ui.components.StudioPillBadge
import com.topaz.enhancer.ui.components.StudioProcessingCard
import com.topaz.enhancer.ui.components.TopazPresetControlsCard
import com.topaz.enhancer.ui.components.TopazStudioParametersCard
import com.topaz.enhancer.ui.components.VideoFramePreviewDialog
import com.topaz.enhancer.ui.components.formatEtaRemaining
import com.topaz.enhancer.ui.theme.TopazColors
import com.topaz.enhancer.ui.theme.TopazEnhancerTheme
import com.topaz.enhancer.video.ResolvedEncoderPlan
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            TopazEnhancerTheme {
                TopazEnhancerApp()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TopazEnhancerApp(viewModel: EnhancerViewModel = viewModel()) {
    var selectedTab by remember { mutableIntStateOf(0) }
    var showSavePresetDialog by remember { mutableStateOf(false) }
    var showImportPresetDialog by remember { mutableStateOf(false) }

    val uiState by viewModel.uiState.collectAsState()
    val photoSettings by viewModel.photoSettings.collectAsState()
    val videoSettings by viewModel.videoSettings.collectAsState()
    val customPresets by viewModel.customPresets.collectAsState()
    val photoAutopilotBadge by viewModel.photoAutopilotBadge.collectAsState()
    val videoAutopilotBadge by viewModel.videoAutopilotBadge.collectAsState()
    val isVideoAutopilotRunning by viewModel.isVideoAutopilotRunning.collectAsState()
    val studioNotice by viewModel.studioNotice.collectAsState()
    val videoFramePreviewState by viewModel.videoFramePreviewState.collectAsState()

    val downloadableModels by viewModel.downloadableModels.collectAsState()
    val showModelsSheet by viewModel.showModelsSheet.collectAsState()

    val isHevcSupported by viewModel.isHevcSupported.collectAsState()
    val hevcFallbackNotice by viewModel.hevcFallbackNotice.collectAsState()
    val projectedExportPlan by viewModel.projectedExportPlan.collectAsState()

    val isGfpganInstalled = downloadableModels
        .firstOrNull { it.spec.id == ModelManager.GFPGAN_MODEL_ID }
        ?.status == ModelDownloadStatus.INSTALLED

    val selectedVideoUri by viewModel.selectedVideoUri.collectAsState()
    val selectedVideoName by viewModel.selectedVideoName.collectAsState()
    val videoMetadata by viewModel.videoMetadata.collectAsState()
    val videoState by viewModel.videoState.collectAsState()
    val videoQueue by viewModel.videoQueue.collectAsState()
    val previewQueueItemId by viewModel.previewQueueItemId.collectAsState()
    val previewQueueItem = remember(previewQueueItemId, videoQueue) {
        previewQueueItemId?.let { id -> videoQueue.firstOrNull { it.id == id } }
    }

    val clipboard = LocalClipboardManager.current
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(studioNotice) {
        val msg = studioNotice
        if (msg != null) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearStudioNotice()
        }
    }

    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.processImage(uri)
        }
    }

    val videoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.selectVideo(uri)
        }
    }

    val multiVideoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            viewModel.enqueueVideos(uris, startImmediately = false)
        }
    }

    val context = LocalContext.current
    var pendingStartAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        pendingStartAction?.invoke()
        pendingStartAction = null
    }

    fun launchWithNotificationPermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                action()
            } else {
                pendingStartAction = action
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else {
            action()
        }
    }

    Scaffold(
        containerColor = TopazColors.ObsidianBg,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            Column {
                CenterAlignedTopAppBar(
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.AutoFixHigh,
                                contentDescription = null,
                                tint = TopazColors.CyanAccent,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Topaz AI Studio",
                                fontWeight = FontWeight.Bold,
                                color = TopazColors.TextPrimary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            StudioPillBadge(
                                text = "PRO",
                                accentColor = TopazColors.IndigoSoft
                            )
                        }
                    },
                    actions = {
                        TextButton(onClick = viewModel::openModelsSheet) {
                            Icon(
                                imageVector = Icons.Default.Memory,
                                contentDescription = "Manage AI Models",
                                tint = TopazColors.CyanAccent,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Models", color = TopazColors.TextPrimary)
                        }
                    },
                    colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                        containerColor = TopazColors.ObsidianBg
                    )
                )
                HorizontalDivider(color = TopazColors.CardBorder)
            }
        },
        bottomBar = {
            Column {
                HorizontalDivider(color = TopazColors.CardBorder)
                NavigationBar(
                    containerColor = TopazColors.CardSurface
                ) {
                    val navColors = NavigationBarItemDefaults.colors(
                        selectedIconColor = TopazColors.CyanAccent,
                        selectedTextColor = TopazColors.CyanAccent,
                        indicatorColor = TopazColors.CyanAccent.copy(alpha = 0.14f),
                        unselectedIconColor = TopazColors.TextMuted,
                        unselectedTextColor = TopazColors.TextMuted
                    )
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        colors = navColors,
                        icon = { Icon(Icons.Default.Image, contentDescription = "Photo") },
                        label = { Text("Photo") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        colors = navColors,
                        icon = { Icon(Icons.Default.Movie, contentDescription = "Video") },
                        label = { Text("Video") }
                    )
                }
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(TopazColors.ObsidianBg)
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            if (selectedTab == 0) {
                PhotoTab(
                    uiState = uiState,
                    settings = photoSettings,
                    customPresets = customPresets,
                    autopilotBadge = photoAutopilotBadge,
                    isGfpganInstalled = isGfpganInstalled,
                    onSelectModel = viewModel::setPhotoModel,
                    onSelectMaxResolutionCap = viewModel::setPhotoMaxResolution,
                    onSelectPreset = viewModel::selectPhotoPreset,
                    onSelectCustomPreset = viewModel::selectPhotoCustomPreset,
                    onDeleteCustomPreset = viewModel::deleteCustomPreset,
                    onCopyCustomPresetJson = { preset ->
                        clipboard.setText(AnnotatedString(viewModel.exportCustomPresetAsJson(preset)))
                        viewModel.notifyPresetJsonCopied(preset.name)
                    },
                    onSelectScale = viewModel::setPhotoScale,
                    onParamsChange = viewModel::updatePhotoTopazParams,
                    onResetToPreset = viewModel::resetPhotoParamsToPreset,
                    onCopyJsonToClipboard = {
                        clipboard.setText(AnnotatedString(viewModel.exportCurrentTabAsJson(fromVideoTab = false)))
                        viewModel.notifyPresetJsonCopied()
                    },
                    onOpenSavePresetDialog = { showSavePresetDialog = true },
                    onOpenImportPresetDialog = { showImportPresetDialog = true },
                    onCopySettingsToVideo = viewModel::copyPhotoSettingsToVideo,
                    onEnableFaceRecoveryChange = viewModel::setPhotoEnableFaceRecovery,
                    onFaceStrengthChange = viewModel::setPhotoFaceStrength,
                    onOpenModelsSheet = viewModel::openModelsSheet,
                    onPickPhoto = {
                        photoPicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    },
                    onCancel = viewModel::cancelProcessing,
                    onSave = viewModel::saveToGallery,
                    onReset = viewModel::resetToIdle
                )
            } else {
                VideoTab(
                    selectedVideoUri = selectedVideoUri,
                    selectedVideoName = selectedVideoName,
                    metadata = videoMetadata,
                    projectedPlan = projectedExportPlan,
                    videoState = videoState,
                    videoQueue = videoQueue,
                    settings = videoSettings,
                    customPresets = customPresets,
                    autopilotBadge = videoAutopilotBadge,
                    isAutopilotRunning = isVideoAutopilotRunning,
                    isHevcSupported = isHevcSupported,
                    hevcFallbackNotice = hevcFallbackNotice,
                    isGfpganInstalled = isGfpganInstalled,
                    onSelectModel = viewModel::setVideoModel,
                    onSelectTrimDuration = viewModel::setVideoTrimDuration,
                    onSelectPreset = viewModel::selectVideoPreset,
                    onSelectCustomPreset = viewModel::selectVideoCustomPreset,
                    onDeleteCustomPreset = viewModel::deleteCustomPreset,
                    onCopyCustomPresetJson = { preset ->
                        clipboard.setText(AnnotatedString(viewModel.exportCustomPresetAsJson(preset)))
                        viewModel.notifyPresetJsonCopied(preset.name)
                    },
                    onSelectScale = viewModel::setVideoScale,
                    onParamsChange = viewModel::updateVideoTopazParams,
                    onResetToPreset = viewModel::resetVideoParamsToPreset,
                    onCopyJsonToClipboard = {
                        clipboard.setText(AnnotatedString(viewModel.exportCurrentTabAsJson(fromVideoTab = true)))
                        viewModel.notifyPresetJsonCopied()
                    },
                    onOpenSavePresetDialog = { showSavePresetDialog = true },
                    onOpenImportPresetDialog = { showImportPresetDialog = true },
                    onCopySettingsToPhoto = viewModel::copyVideoSettingsToPhoto,
                    onEnableRifeChange = viewModel::setEnableRife,
                    onSceneCutGuardChange = viewModel::setSceneCutGuard,
                    onRifeSensitivityChange = viewModel::setRifeSceneCutSensitivity,
                    onSelectCodec = viewModel::setVideoCodec,
                    onSelectBitrateTier = viewModel::setBitrateTier,
                    onEnableVideoFaceRecoveryChange = viewModel::setEnableVideoFaceRecovery,
                    onVideoFaceStrengthChange = viewModel::setVideoFaceStrength,
                    onThermalAutoPauseChange = viewModel::setThermalAutoPause,
                    onOpenModelsSheet = viewModel::openModelsSheet,
                    onPickVideo = {
                        videoPicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                        )
                    },
                    onPickMultipleVideos = {
                        multiVideoPicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                        )
                    },
                    onPreviewOneFrame = viewModel::previewVideoFrame,
                    onAddSelectedToQueue = viewModel::addSelectedVideoToQueue,
                    onStartEnhance = {
                        launchWithNotificationPermission {
                            viewModel.startVideoEnhancement()
                        }
                    },
                    onStartQueue = {
                        launchWithNotificationPermission {
                            viewModel.startVideoQueue()
                        }
                    },
                    onCancel = viewModel::cancelVideoEnhancement,
                    onResumeThermal = viewModel::resumeThermalPause,
                    onSave = viewModel::saveVideoToGallery,
                    onRemoveQueueItem = viewModel::removeQueueItem,
                    onClearCompletedQueue = viewModel::clearCompletedQueue,
                    onRetryQueueItem = { itemId ->
                        launchWithNotificationPermission {
                            viewModel.retryQueueItem(itemId)
                        }
                    },
                    onSaveQueueItem = viewModel::saveQueueItemToGallery,
                    onPreviewQueueItem = viewModel::openQueuePreview
                )
            }
        }
    }

    if (showModelsSheet) {
        ModelManagerSheet(
            downloadableModels = downloadableModels,
            onDownload = viewModel::downloadModel,
            onCancelDownload = viewModel::cancelModelDownload,
            onDeleteModel = viewModel::deleteModel,
            onDismiss = viewModel::dismissModelsSheet
        )
    }

    if (showSavePresetDialog) {
        val fromVideo = selectedTab == 1
        val defaultPresetName = if (fromVideo) {
            "${videoSettings.preset.displayName} ${videoSettings.scale}x"
        } else {
            "${photoSettings.preset.displayName} ${photoSettings.scale}x"
        }
        val activeScale = if (fromVideo) videoSettings.scale else photoSettings.scale
        val activeModel = if (fromVideo) videoSettings.modelAssetPath else photoSettings.modelAssetPath
        val activeParams = if (fromVideo) videoSettings.topazParams else photoSettings.topazParams
        val summary = buildString {
            append("${ModelAssets.displayNameFor(activeModel)} • ${activeScale}x\n")
            append("Sharpen ${(activeParams.sharpen * 100).roundToInt()}% • ")
            append("Detail ${(activeParams.recoverDetail * 100).roundToInt()}% • ")
            append("Denoise ${(activeParams.denoise * 100).roundToInt()}% • ")
            append("Anti-Halo ${(activeParams.antiHalo * 100).roundToInt()}% • ")
            append("Grain ${(activeParams.filmGrain * 100).roundToInt()}% • ")
            append("OrigMix ${(activeParams.originalMix * 100).roundToInt()}%")
            if (videoSettings.enableRife) {
                append("\nRIFE 2x FPS (Cut ${(videoSettings.rifeSceneCutSensitivity * 100).roundToInt()}%)")
            }
            append(" • ${videoSettings.codec.shortLabel} (${videoSettings.bitrateTier.displayName})")
        }
        SaveCustomPresetDialog(
            defaultName = defaultPresetName,
            summaryText = summary,
            jsonPreview = viewModel.exportCurrentTabAsJson(fromVideoTab = fromVideo, previewName = defaultPresetName),
            onSave = { presetName ->
                viewModel.saveCustomPreset(presetName, fromVideoTab = fromVideo)
                showSavePresetDialog = false
            },
            onDismiss = { showSavePresetDialog = false }
        )
    }

    if (showImportPresetDialog) {
        val applyToVideo = selectedTab == 1
        ImportPresetJsonDialog(
            onImport = { raw -> viewModel.importPresetFromJson(raw, applyToVideoTab = applyToVideo) },
            onDismiss = { showImportPresetDialog = false }
        )
    }

    VideoFramePreviewDialog(
        previewState = videoFramePreviewState,
        canStartFullRender = videoState !is VideoUpscaleState.Processing && selectedVideoUri != null,
        onStartFullRender = {
            launchWithNotificationPermission {
                viewModel.startVideoEnhancement()
            }
        },
        onDismiss = viewModel::dismissVideoFramePreview
    )

    previewQueueItem?.let { item ->
        VideoPreviewDialog(
            item = item,
            onSave = { viewModel.saveQueueItemToGallery(item.id) },
            onDismiss = viewModel::closeQueuePreview
        )
    }
}

@Composable
private fun PhotoTab(
    uiState: EnhancerUiState,
    settings: PhotoStudioSettings,
    customPresets: List<CustomPreset>,
    autopilotBadge: String?,
    isGfpganInstalled: Boolean,
    onSelectModel: (String) -> Unit,
    onSelectMaxResolutionCap: (PhotoResolutionCap) -> Unit,
    onSelectPreset: (EnhancementPreset) -> Unit,
    onSelectCustomPreset: (CustomPreset) -> Unit,
    onDeleteCustomPreset: (String) -> Unit,
    onCopyCustomPresetJson: (CustomPreset) -> Unit,
    onSelectScale: (Int) -> Unit,
    onParamsChange: ((TopazParams) -> TopazParams) -> Unit,
    onResetToPreset: () -> Unit,
    onCopyJsonToClipboard: () -> Unit,
    onOpenSavePresetDialog: () -> Unit,
    onOpenImportPresetDialog: () -> Unit,
    onCopySettingsToVideo: () -> Unit,
    onEnableFaceRecoveryChange: (Boolean) -> Unit,
    onFaceStrengthChange: (Float) -> Unit,
    onOpenModelsSheet: () -> Unit,
    onPickPhoto: () -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
    onReset: () -> Unit
) {
    when (uiState) {
        is EnhancerUiState.Idle -> {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                TopazPresetControlsCard(
                    selectedPreset = settings.preset,
                    activeModelAssetPath = settings.modelAssetPath,
                    scale = settings.scale,
                    availableScales = listOf(2, 4),
                    customPresets = customPresets,
                    activeCustomPresetId = settings.activeCustomPresetId,
                    autopilotBadge = autopilotBadge,
                    copyActionLabel = "Copy Settings to Video",
                    maxResolutionCap = settings.maxOutputResolution,
                    onSelectModel = onSelectModel,
                    onSelectMaxResolutionCap = onSelectMaxResolutionCap,
                    onSelectPreset = onSelectPreset,
                    onSelectCustomPreset = onSelectCustomPreset,
                    onDeleteCustomPreset = onDeleteCustomPreset,
                    onCopyCustomPresetJson = onCopyCustomPresetJson,
                    onSelectScale = onSelectScale,
                    onOpenSavePresetDialog = onOpenSavePresetDialog,
                    onOpenImportPresetDialog = onOpenImportPresetDialog,
                    onCopySettingsToOtherTab = onCopySettingsToVideo
                )

                TopazStudioParametersCard(
                    params = settings.topazParams,
                    faceStrength = settings.faceStrength,
                    isVideoTab = false,
                    onParamsChange = onParamsChange,
                    onFaceStrengthChange = onFaceStrengthChange,
                    onResetToPreset = onResetToPreset,
                    onCopyJsonToClipboard = onCopyJsonToClipboard
                )

                StudioCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Face Recovery (GFPGAN)",
                                style = MaterialTheme.typography.titleSmall,
                                color = TopazColors.TextPrimary
                            )
                            Text(
                                text = if (isGfpganInstalled) {
                                    if (settings.enableFaceRecovery) {
                                        "Active (${(settings.faceStrength * 100).roundToInt()}%) • Tune strength in Studio Parameters"
                                    } else {
                                        "Offline AI face restoration with feathered blending"
                                    }
                                } else {
                                    "Requires GFPGAN v1.4 model (~324 MB)"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isGfpganInstalled) TopazColors.TextMuted else TopazColors.CyanAccent
                            )
                        }
                        Switch(
                            checked = settings.enableFaceRecovery,
                            onCheckedChange = onEnableFaceRecoveryChange
                        )
                    }

                    if (settings.enableFaceRecovery && !isGfpganInstalled) {
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = onOpenModelsSheet,
                            border = BorderStroke(1.dp, TopazColors.CardBorder),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Download GFPGAN Model in Models")
                        }
                    }
                }

                StudioCard(containerColor = TopazColors.CardElevated) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Offline AI Photo Studio",
                                style = MaterialTheme.typography.titleMedium,
                                color = TopazColors.TextPrimary
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Cached Vulkan FP16 + Smart ${settings.maxOutputResolution.shortLabel} Cap + Topaz DSP",
                                style = MaterialTheme.typography.bodySmall,
                                color = TopazColors.TextMuted
                            )
                        }
                        StudioPillBadge(
                            text = "${settings.scale}x ${ModelAssets.shortNameFor(settings.modelAssetPath)}",
                            accentColor = TopazColors.CyanAccent
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = onPickPhoto,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TopazColors.CyanAccent,
                            contentColor = TopazColors.ObsidianBg
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        Icon(Icons.Default.PhotoLibrary, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Pick Photo to Enhance", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        is EnhancerUiState.Processing -> {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                val speedText = if (uiState.secPerTile > 0f) {
                    String.format(Locale.US, "%.2fs/tile", uiState.secPerTile)
                } else {
                    "—/tile"
                }
                StudioProcessingCard(
                    title = "Enhancing Photo",
                    stageLabel = uiState.stageLabel,
                    progressFraction = uiState.progress / 100f,
                    elapsedMs = uiState.elapsedMs,
                    etaMs = uiState.etaMs,
                    speedText = speedText,
                    outputInfoLabel = uiState.outputInfoLabel.ifBlank {
                        if (uiState.isVulkan) "Vulkan FP16" else "CPU Mode"
                    },
                    isVulkan = uiState.isVulkan,
                    previewThumbnail = uiState.previewThumbnail,
                    onCancel = onCancel
                )
            }
        }

        is EnhancerUiState.Result -> {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val afterTag = if (uiState.facesRestored > 0) {
                    "AFTER (${uiState.scaleUsed}x + ${uiState.facesRestored}F)"
                } else {
                    "AFTER (${uiState.scaleUsed}x AI)"
                }
                BeforeAfterSlider(
                    beforeBitmap = uiState.beforeBitmap,
                    afterBitmap = uiState.afterBitmap,
                    afterLabel = afterTag,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                )

                StudioCard {
                    uiState.autopilotBadge?.let { badge ->
                        StudioPillBadge(text = badge, accentColor = TopazColors.CyanAccent)
                        Spacer(modifier = Modifier.height(6.dp))
                    }
                    uiState.resolutionNote?.let { note ->
                        Text(
                            text = note,
                            style = MaterialTheme.typography.labelSmall,
                            color = TopazColors.IndigoSoft
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                    }
                    val faceSuffix = if (uiState.facesRestored > 0) {
                        " • ${uiState.facesRestored} face(s) restored"
                    } else {
                        ""
                    }
                    Text(
                        text = String.format(
                            Locale.US,
                            "%dx%d → %dx%d • %.1fs (%s)%s",
                            uiState.beforeBitmap.width,
                            uiState.beforeBitmap.height,
                            uiState.afterBitmap.width,
                            uiState.afterBitmap.height,
                            uiState.elapsedMs / 1000f,
                            if (uiState.isVulkan) "Vulkan GPU" else "CPU Mode",
                            faceSuffix
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = TopazColors.TextMuted
                    )
                    uiState.savedMessage?.let { msg ->
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodyMedium,
                            color = TopazColors.EmeraldOk,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedButton(
                        onClick = onReset,
                        border = BorderStroke(1.dp, TopazColors.CardBorder),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("New Photo")
                    }
                    Button(
                        onClick = onSave,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TopazColors.CyanAccent,
                            contentColor = TopazColors.ObsidianBg
                        ),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Save, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Save to Gallery", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        is EnhancerUiState.Error -> {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                StudioCard(borderColor = TopazColors.ErrorRed.copy(alpha = 0.5f)) {
                    Text(
                        text = "Enhancement Error",
                        style = MaterialTheme.typography.titleMedium,
                        color = TopazColors.ErrorRed
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = uiState.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = TopazColors.TextPrimary
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    Button(
                        onClick = onReset,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Back to Studio")
                    }
                }
            }
        }
    }
}

@Composable
private fun VideoTab(
    selectedVideoUri: Uri?,
    selectedVideoName: String?,
    metadata: VideoMetadata?,
    projectedPlan: ResolvedEncoderPlan?,
    videoState: VideoUpscaleState,
    videoQueue: List<VideoQueueItem>,
    settings: VideoStudioSettings,
    customPresets: List<CustomPreset>,
    autopilotBadge: String?,
    isAutopilotRunning: Boolean,
    isHevcSupported: Boolean,
    hevcFallbackNotice: String?,
    isGfpganInstalled: Boolean,
    onSelectModel: (String) -> Unit,
    onSelectTrimDuration: (VideoTrimDuration) -> Unit,
    onSelectPreset: (EnhancementPreset) -> Unit,
    onSelectCustomPreset: (CustomPreset) -> Unit,
    onDeleteCustomPreset: (String) -> Unit,
    onCopyCustomPresetJson: (CustomPreset) -> Unit,
    onSelectScale: (Int) -> Unit,
    onParamsChange: ((TopazParams) -> TopazParams) -> Unit,
    onResetToPreset: () -> Unit,
    onCopyJsonToClipboard: () -> Unit,
    onOpenSavePresetDialog: () -> Unit,
    onOpenImportPresetDialog: () -> Unit,
    onCopySettingsToPhoto: () -> Unit,
    onEnableRifeChange: (Boolean) -> Unit,
    onSceneCutGuardChange: (Boolean) -> Unit,
    onRifeSensitivityChange: (Float) -> Unit,
    onSelectCodec: (VideoCodecOption) -> Unit,
    onSelectBitrateTier: (BitrateTier) -> Unit,
    onEnableVideoFaceRecoveryChange: (Boolean) -> Unit,
    onVideoFaceStrengthChange: (Float) -> Unit,
    onThermalAutoPauseChange: (Boolean) -> Unit,
    onOpenModelsSheet: () -> Unit,
    onPickVideo: () -> Unit,
    onPickMultipleVideos: () -> Unit,
    onPreviewOneFrame: () -> Unit,
    onAddSelectedToQueue: () -> Unit,
    onStartEnhance: () -> Unit,
    onStartQueue: () -> Unit,
    onCancel: () -> Unit,
    onResumeThermal: () -> Unit,
    onSave: () -> Unit,
    onRemoveQueueItem: (String) -> Unit,
    onClearCompletedQueue: () -> Unit,
    onRetryQueueItem: (String) -> Unit,
    onSaveQueueItem: (String) -> Unit,
    onPreviewQueueItem: (VideoQueueItem) -> Unit
) {
    val isProcessing = videoState is VideoUpscaleState.Processing
    val pendingCount = videoQueue.count { it.status == VideoJobStatus.PENDING }
    val hasFinishedItems = videoQueue.any {
        it.status == VideoJobStatus.COMPLETED ||
            it.status == VideoJobStatus.FAILED ||
            it.status == VideoJobStatus.CANCELLED
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TopazPresetControlsCard(
            selectedPreset = settings.preset,
            activeModelAssetPath = settings.modelAssetPath,
            scale = settings.scale,
            availableScales = listOf(1, 2, 4),
            customPresets = customPresets,
            activeCustomPresetId = settings.activeCustomPresetId,
            autopilotBadge = autopilotBadge,
            isAutopilotRunning = isAutopilotRunning,
            copyActionLabel = "Copy Settings to Photo",
            onSelectModel = onSelectModel,
            onSelectPreset = onSelectPreset,
            onSelectCustomPreset = onSelectCustomPreset,
            onDeleteCustomPreset = onDeleteCustomPreset,
            onCopyCustomPresetJson = onCopyCustomPresetJson,
            onSelectScale = onSelectScale,
            onOpenSavePresetDialog = onOpenSavePresetDialog,
            onOpenImportPresetDialog = onOpenImportPresetDialog,
            onCopySettingsToOtherTab = onCopySettingsToPhoto
        )

        // Video Quick-Test Trim Card
        StudioCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Test Duration",
                        style = MaterialTheme.typography.titleSmall,
                        color = TopazColors.TextPrimary
                    )
                    Text(
                        text = "Verify GPU speed & quality in seconds before rendering the full clip",
                        style = MaterialTheme.typography.bodySmall,
                        color = TopazColors.TextMuted
                    )
                }
                if (settings.trimDuration != VideoTrimDuration.FULL) {
                    Spacer(modifier = Modifier.width(8.dp))
                    StudioPillBadge(
                        text = settings.trimDuration.shortLabel,
                        accentColor = TopazColors.CyanAccent
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                VideoTrimDuration.entries.forEach { trim ->
                    FilterChip(
                        selected = settings.trimDuration == trim,
                        onClick = { onSelectTrimDuration(trim) },
                        label = {
                            Text(
                                text = trim.displayName,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        TopazStudioParametersCard(
            params = settings.topazParams,
            faceStrength = settings.faceStrength,
            isVideoTab = true,
            rifeSceneCutSensitivity = settings.rifeSceneCutSensitivity,
            enableRife = settings.enableRife,
            sceneCutGuard = settings.sceneCutGuard,
            onParamsChange = onParamsChange,
            onFaceStrengthChange = onVideoFaceStrengthChange,
            onRifeSensitivityChange = onRifeSensitivityChange,
            onResetToPreset = onResetToPreset,
            onCopyJsonToClipboard = onCopyJsonToClipboard
        )

        // Smooth Motion (RIFE) Card
        StudioCard {
            Text(
                text = "Smooth Motion (RIFE)",
                style = MaterialTheme.typography.titleSmall,
                color = TopazColors.TextPrimary
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = !settings.enableRife,
                    onClick = { onEnableRifeChange(false) },
                    label = { Text("Off (Original FPS)", maxLines = 1) },
                    modifier = Modifier.weight(1f)
                )
                FilterChip(
                    selected = settings.enableRife,
                    onClick = { onEnableRifeChange(true) },
                    label = { Text("2x FPS / Smooth 60fps", maxLines = 1) },
                    modifier = Modifier.weight(1f)
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Scene-Cut Guard (${(settings.rifeSceneCutSensitivity * 100f).roundToInt()}%)",
                        style = MaterialTheme.typography.labelLarge,
                        color = TopazColors.TextPrimary
                    )
                    Text(
                        text = "Skips RIFE on hard cuts to avoid morphing artifacts",
                        style = MaterialTheme.typography.bodySmall,
                        color = TopazColors.TextMuted
                    )
                }
                Switch(
                    checked = settings.sceneCutGuard,
                    onCheckedChange = { onSceneCutGuardChange(it) },
                    enabled = settings.enableRife
                )
            }

            Spacer(modifier = Modifier.height(6.dp))
            val modeSummary = when {
                settings.scale == 1 && settings.enableRife -> "Mode: Smooth 60fps Only (1x • skips AI upscale for fast RIFE + Studio DSP)"
                settings.scale > 1 && settings.enableRife -> "Mode: Upscale (${settings.scale}x) + Smooth 60fps (RIFE at 1x first, then AI)"
                settings.scale == 1 && !settings.enableRife -> "Mode: 1x Topaz Studio DSP Only (enable Smooth Motion for 60fps)"
                else -> "Mode: Upscale Only (${settings.scale}x • ${ModelAssets.shortNameFor(settings.modelAssetPath)})"
            }
            Text(
                text = modeSummary,
                style = MaterialTheme.typography.bodySmall,
                color = TopazColors.CyanAccent
            )
        }

        // Pro Export Settings Card (Codec & Bitrate Tiers)
        StudioCard {
            Text(
                text = "Pro Export Settings",
                style = MaterialTheme.typography.titleSmall,
                color = TopazColors.TextPrimary
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Video Codec",
                style = MaterialTheme.typography.labelMedium,
                color = TopazColors.TextMuted
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                VideoCodecOption.entries.forEach { codec ->
                    FilterChip(
                        selected = settings.codec == codec,
                        onClick = { onSelectCodec(codec) },
                        label = { Text(codec.displayName, maxLines = 1) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            if (hevcFallbackNotice != null) {
                Text(
                    text = hevcFallbackNotice,
                    style = MaterialTheme.typography.bodySmall,
                    color = TopazColors.ErrorRed
                )
            } else if (!isHevcSupported) {
                Text(
                    text = "Device check: hardware HEVC encoder unavailable — H.264 will be used",
                    style = MaterialTheme.typography.bodySmall,
                    color = TopazColors.TextMuted
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Bitrate Tier",
                style = MaterialTheme.typography.labelMedium,
                color = TopazColors.TextMuted
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                BitrateTier.entries.forEach { tier ->
                    FilterChip(
                        selected = settings.bitrateTier == tier,
                        onClick = { onSelectBitrateTier(tier) },
                        label = { Text(tier.displayName, maxLines = 1) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            Text(
                text = settings.bitrateTier.description,
                style = MaterialTheme.typography.bodySmall,
                color = TopazColors.TextMuted
            )
        }

        // Video Face Recovery (GFPGAN) Card
        StudioCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Video Face Recovery (GFPGAN)",
                        style = MaterialTheme.typography.titleSmall,
                        color = TopazColors.TextPrimary
                    )
                    Text(
                        text = if (isGfpganInstalled) {
                            if (settings.enableFaceRecovery) {
                                "Active (${(settings.faceStrength * 100).roundToInt()}%) • Tune strength in Studio Parameters"
                            } else {
                                "Slower per frame — best for short portrait clips."
                            }
                        } else {
                            "Requires GFPGAN v1.4 model (~324 MB) • Slower per frame"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isGfpganInstalled) TopazColors.TextMuted else TopazColors.CyanAccent
                    )
                }
                Switch(
                    checked = settings.enableFaceRecovery,
                    onCheckedChange = onEnableVideoFaceRecoveryChange
                )
            }

            if (settings.enableFaceRecovery && !isGfpganInstalled) {
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = onOpenModelsSheet,
                    border = BorderStroke(1.dp, TopazColors.CardBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Download GFPGAN Model in Models")
                }
            }
        }

        // Thermal Cool-Down Guard Toggle Card
        StudioCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Thermal Auto-Pause",
                        style = MaterialTheme.typography.titleSmall,
                        color = TopazColors.TextPrimary
                    )
                    Text(
                        text = "Pauses between frames at ≥44.0°C or severe thermal load and auto-resumes when cool",
                        style = MaterialTheme.typography.bodySmall,
                        color = TopazColors.TextMuted
                    )
                }
                Switch(
                    checked = settings.thermalAutoPause,
                    onCheckedChange = onThermalAutoPauseChange
                )
            }
        }

        // Video Pickers (Single + Multi Batch Queue)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onPickVideo,
                colors = ButtonDefaults.buttonColors(
                    containerColor = TopazColors.CyanAccent,
                    contentColor = TopazColors.ObsidianBg
                ),
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.VideoLibrary, contentDescription = null)
                Spacer(modifier = Modifier.width(6.dp))
                Text(if (selectedVideoUri == null) "Pick Video" else "Change Video", maxLines = 1, fontWeight = FontWeight.Bold)
            }
            OutlinedButton(
                onClick = onPickMultipleVideos,
                border = BorderStroke(1.dp, TopazColors.CardBorder),
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.Add, contentDescription = null)
                Spacer(modifier = Modifier.width(6.dp))
                Text("Add Batch", maxLines = 1)
            }
        }

        // Projected Output Summary Card
        if (metadata != null) {
            val outW = projectedPlan?.outDisplayWidth ?: (metadata.width * settings.scale)
            val outH = projectedPlan?.outDisplayHeight ?: (metadata.height * settings.scale)
            val inResLabel = formatResolutionLabel(metadata.width, metadata.height)
            val outResLabel = formatResolutionLabel(outW, outH)
            val inFpsInt = metadata.fps.roundToInt().coerceAtLeast(1)
            val outFps = projectedPlan?.outFps ?: if (settings.enableRife) metadata.fps * 2f else metadata.fps
            val outFpsInt = outFps.roundToInt().coerceAtLeast(1)

            val trimMs = settings.trimDuration.maxDurationUs?.let { it / 1000L }
            val trimActive = trimMs != null && trimMs > 0L && (metadata.durationMs <= 0L || trimMs < metadata.durationMs)
            val effectiveDurationMs = if (trimActive) trimMs!! else metadata.durationMs
            val effectiveInputFrames = if (trimActive) {
                max(1, ((effectiveDurationMs / 1000.0) * metadata.fps).roundToInt())
            } else {
                metadata.estimatedFrames
            }
            val projectedOutFrames = if (settings.enableRife) max(1, effectiveInputFrames * 2 - 1) else effectiveInputFrames
            val codecLabel = projectedPlan?.effectiveCodec?.shortLabel ?: settings.codec.shortLabel
            val bitrateMbps = (projectedPlan?.bitrateBps ?: 0) / 1_000_000f
            val estSizeMb = (projectedPlan?.estimatedSizeBytes ?: 0L) / (1024f * 1024f)

            StudioCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = selectedVideoName?.let { "Projected Output • $it" } ?: "Projected Output",
                        style = MaterialTheme.typography.titleSmall,
                        color = TopazColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (trimActive) {
                        Spacer(modifier = Modifier.width(8.dp))
                        StudioPillBadge(
                            text = settings.trimDuration.shortLabel,
                            accentColor = TopazColors.CyanAccent
                        )
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "$inResLabel • ${inFpsInt}fps → $outResLabel • ${outFpsInt}fps • $codecLabel",
                    style = MaterialTheme.typography.titleSmall,
                    color = TopazColors.CyanAccent,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(4.dp))
                val durationLabel = if (trimActive) {
                    String.format(Locale.US, "%.1fs (trimmed from %.1fs)", effectiveDurationMs / 1000f, metadata.durationMs / 1000f)
                } else {
                    String.format(Locale.US, "%.1fs", effectiveDurationMs / 1000f)
                }
                val summaryLine = if (projectedPlan != null) {
                    String.format(
                        Locale.US,
                        "%dx%d → %dx%d • %s • %d frames • %.1f Mbps • ~%.1f MB",
                        metadata.width,
                        metadata.height,
                        outW,
                        outH,
                        durationLabel,
                        projectedOutFrames,
                        bitrateMbps,
                        estSizeMb
                    )
                } else {
                    String.format(
                        Locale.US,
                        "%dx%d → %dx%d • %s • ~%d output frames",
                        metadata.width,
                        metadata.height,
                        outW,
                        outH,
                        durationLabel,
                        projectedOutFrames
                    )
                }
                Text(
                    text = summaryLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = TopazColors.TextMuted
                )
                projectedPlan?.downscaleNotice?.let { notice ->
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = notice,
                        style = MaterialTheme.typography.bodySmall,
                        color = TopazColors.ErrorRed
                    )
                }
                projectedPlan?.fpsNotice?.let { notice ->
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = notice,
                        style = MaterialTheme.typography.bodySmall,
                        color = TopazColors.AmberWarn
                    )
                }
                if (settings.enableRife && metadata.fps >= 55f && projectedPlan?.wasFpsCapped != true) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Source is already ~${inFpsInt}fps — 2x FPS will output ~${outFpsInt}fps slow-mo/high-FPS",
                        style = MaterialTheme.typography.bodySmall,
                        color = TopazColors.AmberWarn
                    )
                }
            }
        }

        // Action Buttons for 1-Frame Preview, Single Video & Queue
        if (selectedVideoUri != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onPreviewOneFrame,
                    enabled = !isProcessing,
                    border = BorderStroke(1.dp, TopazColors.CardBorder),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.CompareArrows, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Preview 1 Frame", maxLines = 1)
                }
                OutlinedButton(
                    onClick = onAddSelectedToQueue,
                    border = BorderStroke(1.dp, TopazColors.CardBorder),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Add to Queue", maxLines = 1)
                }
            }
            if (!isProcessing && pendingCount == 0) {
                Button(
                    onClick = onStartEnhance,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = TopazColors.IndigoAccent,
                        contentColor = TopazColors.TextPrimary
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                ) {
                    Icon(Icons.Default.AutoFixHigh, contentDescription = null)
                    Spacer(modifier = Modifier.width(6.dp))
                    val renderLabel = if (settings.trimDuration == VideoTrimDuration.FULL) {
                        "Enhance Video Offline"
                    } else {
                        "Render ${settings.trimDuration.shortLabel} Offline"
                    }
                    Text(renderLabel, maxLines = 1, fontWeight = FontWeight.Bold)
                }
            }
        }

        if (!isProcessing && pendingCount > 0) {
            Button(
                onClick = onStartQueue,
                colors = ButtonDefaults.buttonColors(
                    containerColor = TopazColors.IndigoAccent,
                    contentColor = TopazColors.TextPrimary
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                Icon(Icons.Default.PlayArrow, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text("Start Queue ($pendingCount pending)", fontWeight = FontWeight.Bold)
            }
        }

        // Active Processing / Result / Error Banner
        when (videoState) {
            is VideoUpscaleState.Idle -> Unit
            is VideoUpscaleState.Cancelled -> {
                StudioCard {
                    Text(
                        text = videoState.message,
                        color = TopazColors.TextMuted,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
            is VideoUpscaleState.Error -> {
                StudioCard(borderColor = TopazColors.ErrorRed.copy(alpha = 0.5f)) {
                    Text(
                        text = videoState.message,
                        color = TopazColors.ErrorRed,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
            is VideoUpscaleState.Processing -> {
                VideoProgressCard(
                    videoState = videoState,
                    onResumeThermal = onResumeThermal,
                    onCancel = onCancel
                )
            }
            is VideoUpscaleState.Completed -> {
                StudioCard(borderColor = TopazColors.EmeraldOk.copy(alpha = 0.45f)) {
                    val resInfo = if (videoState.outputWidth > 0 && videoState.outputHeight > 0) {
                        val resTag = formatResolutionLabel(videoState.outputWidth, videoState.outputHeight)
                        " • $resTag (${videoState.outputWidth}x${videoState.outputHeight}) • ${videoState.outputFps.roundToInt()}fps • ${videoState.outputCodecLabel}"
                    } else {
                        ""
                    }
                    val sceneCutInfo = if (videoState.rifeEnabled) {
                        " • ${videoState.sceneCutsSkipped} scene cuts skipped"
                    } else {
                        ""
                    }
                    Text(
                        text = String.format(
                            Locale.US,
                            "Completed %d frames in %.1fs%s%s",
                            videoState.totalFrames,
                            videoState.elapsedMs / 1000f,
                            resInfo,
                            sceneCutInfo
                        ),
                        style = MaterialTheme.typography.titleSmall,
                        color = TopazColors.EmeraldOk
                    )

                    videoState.statusNote?.let { note ->
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = note,
                            style = MaterialTheme.typography.bodySmall,
                            color = TopazColors.AmberWarn
                        )
                    }

                    if (File(videoState.outputPath).exists()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        AndroidView(
                            factory = { ctx ->
                                VideoView(ctx).apply {
                                    val controller = MediaController(ctx)
                                    controller.setAnchorView(this)
                                    setMediaController(controller)
                                    setVideoURI(Uri.fromFile(File(videoState.outputPath)))
                                    setOnPreparedListener { mp ->
                                        mp.isLooping = true
                                        start()
                                    }
                                }
                            },
                            update = { view ->
                                val targetUri = Uri.fromFile(File(videoState.outputPath))
                                if (view.tag != targetUri.toString()) {
                                    view.tag = targetUri.toString()
                                    view.setVideoURI(targetUri)
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(240.dp)
                                .clip(RoundedCornerShape(12.dp))
                        )
                    }

                    videoState.savedMessage?.let { msg ->
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodyMedium,
                            color = TopazColors.EmeraldOk,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Button(
                        onClick = onSave,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TopazColors.CyanAccent,
                            contentColor = TopazColors.ObsidianBg
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Save, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Save Video to Gallery", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Sequential Batch Queue Cards
        if (videoQueue.isNotEmpty()) {
            HorizontalDivider(
                modifier = Modifier.padding(top = 4.dp),
                color = TopazColors.CardBorder
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Video Queue (${videoQueue.size})",
                    style = MaterialTheme.typography.titleMedium,
                    color = TopazColors.TextPrimary
                )
                if (hasFinishedItems) {
                    TextButton(onClick = onClearCompletedQueue) {
                        Text("Clear Completed")
                    }
                }
            }

            videoQueue.forEach { item ->
                VideoQueueItemCard(
                    item = item,
                    onRemove = { onRemoveQueueItem(item.id) },
                    onRetry = { onRetryQueueItem(item.id) },
                    onSave = { onSaveQueueItem(item.id) },
                    onPreview = { onPreviewQueueItem(item) }
                )
            }
        }
    }
}

@Composable
private fun VideoQueueItemCard(
    item: VideoQueueItem,
    onRemove: () -> Unit,
    onRetry: () -> Unit,
    onSave: () -> Unit,
    onPreview: () -> Unit
) {
    StudioCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.fileName,
                    style = MaterialTheme.typography.titleSmall,
                    color = TopazColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val rifeTag = if (item.enableRife) " • 2x FPS" else ""
                val faceTag = if (item.enableFaceRecovery) " • GFPGAN" else ""
                val trimTag = if (item.maxDurationUs != null) " • ${item.trimLabel}" else ""
                val codecTag = item.outputCodecLabel ?: item.codec.shortLabel
                Text(
                    text = "${item.scale}x • ${item.presetName} • $codecTag (${item.bitrateTier.displayName})$rifeTag$faceTag$trimTag",
                    style = MaterialTheme.typography.bodySmall,
                    color = TopazColors.TextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            AssistChip(
                onClick = {},
                enabled = false,
                label = { Text(item.status.label, maxLines = 1) }
            )
        }

        if (item.status == VideoJobStatus.RUNNING || item.status == VideoJobStatus.PAUSED_THERMAL) {
            Spacer(modifier = Modifier.height(6.dp))
            val pct = (item.overallFraction * 100f).toInt().coerceIn(0, 100)
            val statusText = if (item.status == VideoJobStatus.PAUSED_THERMAL) {
                val tempStr = item.batteryTempC?.let { String.format(Locale.US, " (%.1f°C)", it) } ?: ""
                "Cooling down device...$tempStr • $pct%"
            } else {
                "Frame ${item.currentFrame}/${item.totalFrames.coerceAtLeast(1)} • $pct% • ${formatEtaRemaining(item.etaMs)}"
            }
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodySmall,
                color = if (item.status == VideoJobStatus.PAUSED_THERMAL) TopazColors.AmberWarn else TopazColors.CyanAccent
            )
            Spacer(modifier = Modifier.height(4.dp))
            LinearProgressIndicator(
                progress = { item.overallFraction.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth()
            )
        }

        item.statusNote?.let { note ->
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = note,
                style = MaterialTheme.typography.bodySmall,
                color = TopazColors.AmberWarn
            )
        }

        item.errorMessage?.let { err ->
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = err,
                style = MaterialTheme.typography.bodySmall,
                color = TopazColors.ErrorRed
            )
        }

        item.savedMessage?.let { savedMsg ->
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = savedMsg,
                style = MaterialTheme.typography.bodySmall,
                color = TopazColors.EmeraldOk
            )
        }

        if (item.status == VideoJobStatus.COMPLETED && item.outputWidth > 0 && item.outputHeight > 0) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = String.format(
                    Locale.US,
                    "Output: %dx%d • %.0ffps • %d frames • %.1fs",
                    item.outputWidth,
                    item.outputHeight,
                    item.outputFps,
                    item.totalFrames,
                    item.elapsedMs / 1000f
                ),
                style = MaterialTheme.typography.bodySmall,
                color = TopazColors.TextMuted
            )
        }

        // Action row per status
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            when (item.status) {
                VideoJobStatus.PENDING -> {
                    IconButton(onClick = onRemove) {
                        Icon(Icons.Default.Delete, contentDescription = "Remove from queue")
                    }
                }
                VideoJobStatus.COMPLETED -> {
                    val outPath = item.outputPath
                    val hasOutFile = !outPath.isNullOrBlank() && File(outPath).exists()
                    val hasPlayable = !item.savedGalleryUri.isNullOrBlank() || hasOutFile
                    if (hasPlayable) {
                        TextButton(onClick = onPreview) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Preview")
                        }
                    }
                    if (hasOutFile) {
                        TextButton(onClick = onSave) {
                            Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(if (item.savedGalleryUri != null) "Saved" else "Save")
                        }
                    }
                    IconButton(onClick = onRemove) {
                        Icon(Icons.Default.Delete, contentDescription = "Remove item")
                    }
                }
                VideoJobStatus.FAILED, VideoJobStatus.CANCELLED -> {
                    TextButton(onClick = onRetry) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Retry")
                    }
                    IconButton(onClick = onRemove) {
                        Icon(Icons.Default.Delete, contentDescription = "Remove item")
                    }
                }
                VideoJobStatus.RUNNING, VideoJobStatus.PAUSED_THERMAL -> Unit
            }
        }
    }
}

@Composable
private fun VideoPreviewDialog(
    item: VideoQueueItem,
    onSave: () -> Unit,
    onDismiss: () -> Unit
) {
    val videoUri = remember(item) {
        val outFile = item.outputPath?.let { File(it) }?.takeIf { it.exists() }
        when {
            outFile != null -> Uri.fromFile(outFile)
            !item.savedGalleryUri.isNullOrBlank() -> Uri.parse(item.savedGalleryUri)
            else -> null
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = TopazColors.CardSurface,
        title = {
            Text(
                text = item.fileName,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (videoUri != null) {
                    AndroidView(
                        factory = { ctx ->
                            VideoView(ctx).apply {
                                val controller = MediaController(ctx)
                                controller.setAnchorView(this)
                                setMediaController(controller)
                                setVideoURI(videoUri)
                                setOnPreparedListener { mp ->
                                    mp.isLooping = true
                                    start()
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(260.dp)
                    )
                } else {
                    Text("Output file is no longer available in cache.")
                }
                item.savedMessage?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = TopazColors.EmeraldOk
                    )
                }
            }
        },
        confirmButton = {
            if (item.outputPath != null && File(item.outputPath).exists()) {
                Button(onClick = onSave) {
                    Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Save to Gallery")
                }
            } else {
                TextButton(onClick = onDismiss) {
                    Text("Close")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        }
    )
}

private fun formatResolutionLabel(width: Int, height: Int): String {
    val shortEdge = minOf(width, height)
    val longEdge = maxOf(width, height)
    return when {
        shortEdge >= 2160 || longEdge >= 3840 -> "4K"
        shortEdge >= 1440 || longEdge >= 2560 -> "1440p"
        shortEdge >= 1080 || longEdge >= 1920 -> "1080p"
        shortEdge >= 720 || longEdge >= 1280 -> "720p"
        shortEdge > 0 -> "${shortEdge}p"
        else -> "${width}x${height}"
    }
}

@Composable
private fun VideoProgressCard(
    videoState: VideoUpscaleState.Processing,
    onResumeThermal: () -> Unit,
    onCancel: () -> Unit
) {
    val pct = (videoState.overallFraction * 100).toInt().coerceIn(0, 100)
    val displayFrame = videoState.currentFrame.coerceAtLeast(1).coerceAtMost(videoState.totalFrames.coerceAtLeast(1))
    val speedText = if (videoState.secPerFrame > 0f) {
        String.format(Locale.US, "%.2fs/frame", videoState.secPerFrame)
    } else {
        "—/frame"
    }
    val stage = if (videoState.isThermalPaused) {
        val tempStr = videoState.batteryTempC?.let { String.format(Locale.US, " (%.1f°C)", it) } ?: ""
        "Cooling down device$tempStr"
    } else {
        videoState.stageLabel.ifBlank { "Frame $displayFrame / ${videoState.totalFrames}" }
    }
    val thermalMsg = if (videoState.isThermalPaused) {
        "Paused at frame $displayFrame / ${videoState.totalFrames} ($pct%). Processing will auto-resume once device cools."
    } else {
        null
    }
    val extraNote = buildString {
        if (videoState.sceneCutsSkipped > 0) {
            append("Scene cuts skipped: ${videoState.sceneCutsSkipped}")
        }
        videoState.statusNote?.let { note ->
            if (isNotEmpty()) append(" • ")
            append(note)
        }
    }.takeIf { it.isNotBlank() }

    StudioProcessingCard(
        title = videoState.fileName.ifBlank { "Enhancing Video" },
        stageLabel = stage,
        progressFraction = videoState.overallFraction,
        elapsedMs = videoState.elapsedMs,
        etaMs = videoState.etaMs,
        speedText = speedText,
        outputInfoLabel = videoState.outputInfoLabel.ifBlank {
            if (videoState.isVulkan) "Vulkan FP16" else "CPU Mode"
        },
        isVulkan = videoState.isVulkan,
        previewThumbnail = videoState.previewThumbnail,
        subtitleNote = extraNote,
        isThermalPaused = videoState.isThermalPaused,
        thermalPauseMessage = thermalMsg,
        onResumeThermal = onResumeThermal,
        onCancel = onCancel
    )
}
