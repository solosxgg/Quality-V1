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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.topaz.enhancer.ui.components.BeforeAfterSlider
import com.topaz.enhancer.ui.theme.TopazEnhancerTheme
import java.io.File
import java.util.Locale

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

    val uiState by viewModel.uiState.collectAsState()
    val selectedPreset by viewModel.selectedPreset.collectAsState()
    val scale by viewModel.scale.collectAsState()
    val polishStrength by viewModel.polishStrength.collectAsState()

    val selectedVideoUri by viewModel.selectedVideoUri.collectAsState()
    val videoMetadata by viewModel.videoMetadata.collectAsState()
    val videoState by viewModel.videoState.collectAsState()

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

    val context = LocalContext.current
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        viewModel.startVideoEnhancement()
    }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.AutoFixHigh,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Topaz AI Enhancer",
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                },
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.Image, contentDescription = "Photo") },
                    label = { Text("Photo") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.Movie, contentDescription = "Video") },
                    label = { Text("Video") }
                )
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
        ) {
            if (selectedTab == 0) {
                PhotoTab(
                    uiState = uiState,
                    selectedPreset = selectedPreset,
                    scale = scale,
                    polishStrength = polishStrength,
                    onSelectPreset = viewModel::selectPreset,
                    onSelectScale = viewModel::setScale,
                    onPolishChange = viewModel::setPolishStrength,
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
                    metadata = videoMetadata,
                    videoState = videoState,
                    selectedPreset = selectedPreset,
                    scale = scale,
                    polishStrength = polishStrength,
                    onSelectPreset = viewModel::selectPreset,
                    onSelectScale = viewModel::setScale,
                    onPolishChange = viewModel::setPolishStrength,
                    onPickVideo = {
                        videoPicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                        )
                    },
                    onStartEnhance = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            val granted = ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.POST_NOTIFICATIONS
                            ) == PackageManager.PERMISSION_GRANTED
                            if (granted) {
                                viewModel.startVideoEnhancement()
                            } else {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        } else {
                            viewModel.startVideoEnhancement()
                        }
                    },
                    onCancel = viewModel::cancelVideoEnhancement,
                    onSave = viewModel::saveVideoToGallery
                )
            }
        }
    }
}

@Composable
private fun EnhancementControlsCard(
    selectedPreset: EnhancementPreset,
    scale: Int,
    polishStrength: Float,
    onSelectPreset: (EnhancementPreset) -> Unit,
    onSelectScale: (Int) -> Unit,
    onPolishChange: (Float) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = "Preset",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                EnhancementPreset.entries.forEach { preset ->
                    FilterChip(
                        selected = preset == selectedPreset,
                        onClick = { onSelectPreset(preset) },
                        label = { Text(preset.displayName, maxLines = 1) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            Text(
                text = selectedPreset.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Scale",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(2, 4).forEach { s ->
                        FilterChip(
                            selected = scale == s,
                            onClick = { onSelectScale(s) },
                            label = { Text("${s}x") }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Topaz Polish (CAS + Micro-Contrast)",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "${(polishStrength * 100).toInt()}%",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Slider(
                value = polishStrength,
                onValueChange = onPolishChange,
                valueRange = 0f..1f
            )
        }
    }
}

@Composable
private fun PhotoTab(
    uiState: EnhancerUiState,
    selectedPreset: EnhancementPreset,
    scale: Int,
    polishStrength: Float,
    onSelectPreset: (EnhancementPreset) -> Unit,
    onSelectScale: (Int) -> Unit,
    onPolishChange: (Float) -> Unit,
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
                verticalArrangement = Arrangement.spacedBy(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                EnhancementControlsCard(
                    selectedPreset = selectedPreset,
                    scale = scale,
                    polishStrength = polishStrength,
                    onSelectPreset = onSelectPreset,
                    onSelectScale = onSelectScale,
                    onPolishChange = onPolishChange
                )

                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    text = "Offline AI Photo Upscaler",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "Tiled NCNN-Vulkan inference + FidelityFX CAS Topaz polish. Zero cloud uploads.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Button(
                    onClick = onPickPhoto,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.PhotoLibrary, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Pick Photo to Enhance")
                }
            }
        }

        is EnhancerUiState.Processing -> {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "Enhancing Photo (${uiState.progress}%)",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = if (uiState.isVulkan) "Backend: Vulkan GPU (FP16)" else "Backend: CPU Fallback",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = String.format(Locale.US, "Elapsed: %.1fs", uiState.elapsedMs / 1000f),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(16.dp))
                LinearProgressIndicator(
                    progress = { uiState.progress / 100f },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(24.dp))
                OutlinedButton(onClick = onCancel) {
                    Icon(Icons.Default.Close, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Cancel")
                }
            }
        }

        is EnhancerUiState.Result -> {
            Column(modifier = Modifier.fillMaxSize()) {
                BeforeAfterSlider(
                    beforeBitmap = uiState.beforeBitmap,
                    afterBitmap = uiState.afterBitmap,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = String.format(
                        Locale.US,
                        "%dx%d → %dx%d • %.1fs (%s)",
                        uiState.beforeBitmap.width,
                        uiState.beforeBitmap.height,
                        uiState.afterBitmap.width,
                        uiState.afterBitmap.height,
                        uiState.elapsedMs / 1000f,
                        if (uiState.isVulkan) "Vulkan GPU" else "CPU"
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                uiState.savedMessage?.let { msg ->
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedButton(
                        onClick = onReset,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("New Photo")
                    }
                    Button(
                        onClick = onSave,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Save, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Save to Gallery")
                    }
                }
            }
        }

        is EnhancerUiState.Error -> {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = uiState.message,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.error
                )
                Spacer(modifier = Modifier.height(16.dp))
                Button(onClick = onReset) {
                    Text("Back")
                }
            }
        }
    }
}

@Composable
private fun VideoTab(
    selectedVideoUri: Uri?,
    metadata: VideoMetadata?,
    videoState: VideoUpscaleState,
    selectedPreset: EnhancementPreset,
    scale: Int,
    polishStrength: Float,
    onSelectPreset: (EnhancementPreset) -> Unit,
    onSelectScale: (Int) -> Unit,
    onPolishChange: (Float) -> Unit,
    onPickVideo: () -> Unit,
    onStartEnhance: () -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        EnhancementControlsCard(
            selectedPreset = selectedPreset,
            scale = scale,
            polishStrength = polishStrength,
            onSelectPreset = onSelectPreset,
            onSelectScale = onSelectScale,
            onPolishChange = onPolishChange
        )

        Button(
            onClick = onPickVideo,
            modifier = Modifier.fillMaxWidth(),
            enabled = videoState !is VideoUpscaleState.Processing
        ) {
            Icon(Icons.Default.VideoLibrary, contentDescription = null)
            Spacer(modifier = Modifier.width(8.dp))
            Text(if (selectedVideoUri == null) "Pick Video" else "Change Video")
        }

        if (metadata != null) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = "Video Info",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = String.format(
                            Locale.US,
                            "Resolution: %dx%d → %dx%d • %.1fs • %.1f fps (~%d frames)",
                            metadata.width,
                            metadata.height,
                            metadata.width * scale,
                            metadata.height * scale,
                            metadata.durationMs / 1000f,
                            metadata.fps,
                            metadata.estimatedFrames
                        ),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        when (videoState) {
            is VideoUpscaleState.Idle,
            is VideoUpscaleState.Cancelled,
            is VideoUpscaleState.Error -> {
                if (videoState is VideoUpscaleState.Cancelled) {
                    Text(
                        text = videoState.message,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium
                    )
                } else if (videoState is VideoUpscaleState.Error) {
                    Text(
                        text = videoState.message,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }

                if (selectedVideoUri != null) {
                    Button(
                        onClick = onStartEnhance,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.AutoFixHigh, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Enhance Video Offline")
                    }
                }
            }

            is VideoUpscaleState.Processing -> {
                VideoProgressCard(
                    videoState = videoState,
                    onCancel = onCancel
                )
            }

            is VideoUpscaleState.Completed -> {
                Text(
                    text = String.format(
                        Locale.US,
                        "Completed %d frames in %.1fs",
                        videoState.totalFrames,
                        videoState.elapsedMs / 1000f
                    ),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary
                )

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
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(260.dp)
                )

                videoState.savedMessage?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                Button(
                    onClick = onSave,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.Save, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Save Video to Gallery")
                }
            }
        }
    }
}

private fun formatElapsed(ms: Long): String {
    val sec = (ms / 1000L).coerceAtLeast(0L)
    val mins = sec / 60L
    val remSec = sec % 60L
    return String.format(Locale.US, "%02d:%02d", mins, remSec)
}

private fun formatEtaText(etaMs: Long): String {
    if (etaMs < 0L) return "Calculating..."
    val totalSec = (etaMs / 1000L).coerceAtLeast(0L)
    val hours = totalSec / 3600L
    val mins = (totalSec % 3600L) / 60L
    val secs = totalSec % 60L
    return when {
        hours > 0 -> "~${hours}h ${mins}m left"
        mins > 0 -> "~${mins}m ${secs}s left"
        else -> "~${secs}s left"
    }
}

@Composable
private fun VideoProgressCard(
    videoState: VideoUpscaleState.Processing,
    onCancel: () -> Unit
) {
    val pct = (videoState.overallFraction * 100).toInt().coerceIn(0, 100)
    val displayFrame = videoState.currentFrame.coerceAtLeast(1).coerceAtMost(videoState.totalFrames.coerceAtLeast(1))
    val etaText = formatEtaText(videoState.etaMs)
    val speedText = if (videoState.secPerFrame > 0f) {
        String.format(Locale.US, "%.1f s/frame", videoState.secPerFrame)
    } else {
        "— s/frame"
    }
    val backendText = if (videoState.isVulkan) "Vulkan GPU" else "CPU"

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Enhancing Video • $pct%",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Frame $displayFrame / ${videoState.totalFrames} • $etaText",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Elapsed: ${formatElapsed(videoState.elapsedMs)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "Speed: $speedText",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "Backend: $backendText",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
            LinearProgressIndicator(
                progress = { videoState.overallFraction.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(12.dp))
            OutlinedButton(
                onClick = onCancel,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Close, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text("Cancel")
            }
        }
    }
}
