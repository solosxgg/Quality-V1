package com.topaz.enhancer.video

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.topaz.enhancer.BitrateTier
import com.topaz.enhancer.MainActivity
import com.topaz.enhancer.TopazParams
import com.topaz.enhancer.VideoCodecOption
import com.topaz.enhancer.VideoJobStatus
import com.topaz.enhancer.VideoQueueItem
import com.topaz.enhancer.VideoUpscaleState
import com.topaz.enhancer.models.ModelManager
import com.topaz.enhancer.native.NativeRife
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

object VideoJobStateHolder {
    private const val PREFS_NAME = "topaz_video_queue_prefs"
    private const val KEY_COMPLETED_ITEMS = "completed_items_json"

    private val lock = Any()
    private val _state = MutableStateFlow<VideoUpscaleState>(VideoUpscaleState.Idle)
    val state: StateFlow<VideoUpscaleState> = _state.asStateFlow()

    private val _queue = MutableStateFlow<List<VideoQueueItem>>(emptyList())
    val queue: StateFlow<List<VideoQueueItem>> = _queue.asStateFlow()

    @Volatile
    private var appContext: Context? = null
    private var initialized = false

    fun init(context: Context) {
        synchronized(lock) {
            appContext = context.applicationContext
            if (initialized) return
            initialized = true
            restorePersistedCompletedLocked()
        }
    }

    fun update(newState: VideoUpscaleState) {
        _state.value = newState
    }

    fun enqueue(items: List<VideoQueueItem>) {
        if (items.isEmpty()) return
        synchronized(lock) {
            _queue.value = _queue.value + items
        }
    }

    fun hasPendingJobs(): Boolean {
        synchronized(lock) {
            return _queue.value.any { it.status == VideoJobStatus.PENDING }
        }
    }

    fun claimNextPending(): VideoQueueItem? {
        synchronized(lock) {
            val currentList = _queue.value
            val idx = currentList.indexOfFirst { it.status == VideoJobStatus.PENDING }
            if (idx == -1) return null
            val claimed = currentList[idx].copy(
                status = VideoJobStatus.RUNNING,
                errorMessage = null,
                batteryTempC = null
            )
            val mutable = currentList.toMutableList()
            mutable[idx] = claimed
            _queue.value = mutable
            return claimed
        }
    }

    fun updateItem(id: String, transform: (VideoQueueItem) -> VideoQueueItem) {
        synchronized(lock) {
            val currentList = _queue.value
            val idx = currentList.indexOfFirst { it.id == id }
            if (idx == -1) return
            val updated = transform(currentList[idx])
            val mutable = currentList.toMutableList()
            mutable[idx] = updated
            _queue.value = mutable
            if (updated.status == VideoJobStatus.COMPLETED) {
                persistCompletedLocked()
            }
        }
    }

    fun removeItem(id: String) {
        synchronized(lock) {
            val target = _queue.value.firstOrNull { it.id == id } ?: return
            if (target.status == VideoJobStatus.RUNNING || target.status == VideoJobStatus.PAUSED_THERMAL) {
                return
            }
            _queue.value = _queue.value.filterNot { it.id == id }
            persistCompletedLocked()
        }
    }

    fun clearFinished() {
        synchronized(lock) {
            _queue.value = _queue.value.filter {
                it.status == VideoJobStatus.PENDING ||
                    it.status == VideoJobStatus.RUNNING ||
                    it.status == VideoJobStatus.PAUSED_THERMAL
            }
            persistCompletedLocked()
        }
    }

    fun retryItem(id: String) {
        synchronized(lock) {
            val currentList = _queue.value
            val idx = currentList.indexOfFirst { it.id == id }
            if (idx == -1) return
            val existing = currentList[idx]
            if (existing.status != VideoJobStatus.FAILED && existing.status != VideoJobStatus.CANCELLED) {
                return
            }
            val mutable = currentList.toMutableList()
            mutable[idx] = existing.copy(
                status = VideoJobStatus.PENDING,
                currentFrame = 0,
                totalFrames = 0,
                overallFraction = 0f,
                elapsedMs = 0L,
                etaMs = -1L,
                secPerFrame = 0f,
                sceneCutsSkipped = 0,
                batteryTempC = null,
                errorMessage = null
            )
            _queue.value = mutable
        }
    }

    fun cancelActiveAndPendingOnStop(): Boolean {
        synchronized(lock) {
            var changed = false
            _queue.value = _queue.value.map { item ->
                if (item.status == VideoJobStatus.RUNNING || item.status == VideoJobStatus.PAUSED_THERMAL) {
                    changed = true
                    item.copy(status = VideoJobStatus.CANCELLED, batteryTempC = null)
                } else {
                    item
                }
            }
            return changed
        }
    }

    private fun persistCompletedLocked() {
        val ctx = appContext ?: return
        try {
            val arr = JSONArray()
            _queue.value.filter { it.status == VideoJobStatus.COMPLETED }.forEach { item ->
                val obj = JSONObject().apply {
                    put("id", item.id)
                    put("inputUriString", item.inputUriString)
                    put("fileName", item.fileName)
                    put("modelAssetPath", item.modelAssetPath)
                    put("presetName", item.presetName)
                    put("scale", item.scale)
                    put("polishStrength", item.polishStrength.toDouble())
                    put("sharpen", item.topazParams.sharpen.toDouble())
                    put("recoverDetail", item.topazParams.recoverDetail.toDouble())
                    put("denoise", item.topazParams.denoise.toDouble())
                    put("antiHalo", item.topazParams.antiHalo.toDouble())
                    put("filmGrain", item.topazParams.filmGrain.toDouble())
                    put("originalMix", item.topazParams.originalMix.toDouble())
                    put("enableRife", item.enableRife)
                    put("sceneCutGuard", item.sceneCutGuard)
                    put("rifeSceneCutSensitivity", item.rifeSceneCutSensitivity.toDouble())
                    put("enableFaceRecovery", item.enableFaceRecovery)
                    put("faceStrength", item.faceStrength.toDouble())
                    put("codec", item.codec.name)
                    put("bitrateTier", item.bitrateTier.name)
                    put("thermalAutoPause", item.thermalAutoPause)
                    put("maxDurationUs", item.maxDurationUs ?: -1L)
                    put("trimLabel", item.trimLabel)
                    put("outputInfoLabel", item.outputInfoLabel)
                    put("totalFrames", item.totalFrames)
                    put("elapsedMs", item.elapsedMs)
                    put("isVulkan", item.isVulkan)
                    put("sceneCutsSkipped", item.sceneCutsSkipped)
                    put("statusNote", item.statusNote ?: "")
                    put("outputPath", item.outputPath ?: "")
                    put("savedGalleryUri", item.savedGalleryUri ?: "")
                    put("savedMessage", item.savedMessage ?: "")
                    put("outputWidth", item.outputWidth)
                    put("outputHeight", item.outputHeight)
                    put("outputFps", item.outputFps.toDouble())
                    put("outputCodecLabel", item.outputCodecLabel ?: item.codec.shortLabel)
                }
                arr.put(obj)
            }
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_COMPLETED_ITEMS, arr.toString())
                .apply()
        } catch (_: Exception) {
        }
    }

    private fun restorePersistedCompletedLocked() {
        val ctx = appContext ?: return
        try {
            val raw = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_COMPLETED_ITEMS, null) ?: return
            val arr = JSONArray(raw)
            val restored = mutableListOf<VideoQueueItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val outPath = obj.optString("outputPath").takeIf { it.isNotBlank() }
                val galleryUri = obj.optString("savedGalleryUri").takeIf { it.isNotBlank() }
                val fileExists = outPath != null && File(outPath).exists()
                if (!fileExists && galleryUri == null) continue

                val codec = runCatching {
                    VideoCodecOption.valueOf(obj.optString("codec", VideoCodecOption.H264.name))
                }.getOrDefault(VideoCodecOption.H264)
                val tier = runCatching {
                    BitrateTier.valueOf(obj.optString("bitrateTier", BitrateTier.HIGH.name))
                }.getOrDefault(BitrateTier.HIGH)

                val fallbackStrength = obj.optDouble("polishStrength", 0.65).toFloat()
                val restoredParams = if (obj.has("sharpen")) {
                    TopazParams(
                        sharpen = obj.optDouble("sharpen", 0.65).toFloat(),
                        recoverDetail = obj.optDouble("recoverDetail", 0.55).toFloat(),
                        denoise = obj.optDouble("denoise", 0.25).toFloat(),
                        antiHalo = obj.optDouble("antiHalo", 0.70).toFloat(),
                        filmGrain = obj.optDouble("filmGrain", 0.12).toFloat(),
                        originalMix = obj.optDouble("originalMix", 0.15).toFloat()
                    ).clamped()
                } else {
                    TopazParams.fromLegacyStrength(fallbackStrength)
                }

                restored.add(
                    VideoQueueItem(
                        id = obj.getString("id"),
                        inputUriString = obj.getString("inputUriString"),
                        fileName = obj.optString("fileName", "Enhanced Video"),
                        modelAssetPath = obj.optString("modelAssetPath", "models/realesr-animevideov3-x4"),
                        presetName = obj.optString("presetName", "Proteus"),
                        scale = obj.optInt("scale", 4),
                        topazParams = restoredParams,
                        polishStrength = restoredParams.sharpen,
                        enableRife = obj.optBoolean("enableRife", false),
                        sceneCutGuard = obj.optBoolean("sceneCutGuard", true),
                        rifeSceneCutSensitivity = obj.optDouble(
                            "rifeSceneCutSensitivity",
                            NativeRife.DEFAULT_SCENE_CUT_THRESHOLD.toDouble()
                        ).toFloat().coerceIn(0.10f, 0.50f),
                        enableFaceRecovery = obj.optBoolean("enableFaceRecovery", false),
                        faceStrength = obj.optDouble("faceStrength", 0.70).toFloat(),
                        codec = codec,
                        bitrateTier = tier,
                        thermalAutoPause = obj.optBoolean("thermalAutoPause", true),
                        maxDurationUs = obj.optLong("maxDurationUs", -1L).takeIf { it > 0L },
                        trimLabel = obj.optString("trimLabel", "Full"),
                        outputInfoLabel = obj.optString("outputInfoLabel", ""),
                        status = VideoJobStatus.COMPLETED,
                        currentFrame = obj.optInt("totalFrames", 0),
                        totalFrames = obj.optInt("totalFrames", 0),
                        overallFraction = 1f,
                        elapsedMs = obj.optLong("elapsedMs", 0L),
                        isVulkan = obj.optBoolean("isVulkan", false),
                        sceneCutsSkipped = obj.optInt("sceneCutsSkipped", 0),
                        statusNote = obj.optString("statusNote").takeIf { it.isNotBlank() },
                        outputPath = outPath,
                        savedGalleryUri = galleryUri,
                        savedMessage = obj.optString("savedMessage").takeIf { it.isNotBlank() },
                        outputWidth = obj.optInt("outputWidth", 0),
                        outputHeight = obj.optInt("outputHeight", 0),
                        outputFps = obj.optDouble("outputFps", 0.0).toFloat(),
                        outputCodecLabel = obj.optString("outputCodecLabel").takeIf { it.isNotBlank() }
                    )
                )
            }
            if (restored.isNotEmpty() && _queue.value.isEmpty()) {
                _queue.value = restored
            }
        } catch (_: Exception) {
        }
    }
}

class VideoUpscaleService : Service() {

    companion object {
        const val ACTION_START_QUEUE = "com.topaz.enhancer.action.START_VIDEO_QUEUE"
        const val ACTION_CANCEL = "com.topaz.enhancer.action.CANCEL_VIDEO_UPSCALE"
        const val ACTION_RESUME_THERMAL = "com.topaz.enhancer.action.RESUME_THERMAL_PAUSE"

        private const val CHANNEL_ID = "topaz_video_upscale"
        private const val NOTIFICATION_ID = 1001

        fun startQueue(context: Context) {
            VideoJobStateHolder.init(context)
            val intent = Intent(context, VideoUpscaleService::class.java).apply {
                action = ACTION_START_QUEUE
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun cancel(context: Context) {
            val intent = Intent(context, VideoUpscaleService::class.java).apply {
                action = ACTION_CANCEL
            }
            context.startService(intent)
        }

        fun resumeThermalPause(context: Context) {
            val intent = Intent(context, VideoUpscaleService::class.java).apply {
                action = ACTION_RESUME_THERMAL
            }
            context.startService(intent)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cancelFlag = AtomicBoolean(false)
    private val thermalOverrideForJob = AtomicBoolean(false)
    private var thermalWakeSignal: CompletableDeferred<Unit>? = null
    private var queueWorkerJob: Job? = null
    private lateinit var thermalMonitor: ThermalMonitor
    private lateinit var modelManager: ModelManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        VideoJobStateHolder.init(applicationContext)
        thermalMonitor = ThermalMonitor(applicationContext)
        modelManager = ModelManager(applicationContext)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelFlag.set(true)
                thermalWakeSignal?.complete(Unit)
                queueWorkerJob?.cancel()
                queueWorkerJob = null
                VideoJobStateHolder.cancelActiveAndPendingOnStop()
                VideoJobStateHolder.update(VideoUpscaleState.Cancelled())
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_RESUME_THERMAL -> {
                thermalOverrideForJob.set(true)
                thermalWakeSignal?.complete(Unit)
                if (queueWorkerJob?.isActive != true) {
                    stopSelf()
                }
                return START_NOT_STICKY
            }

            ACTION_START_QUEUE -> {
                if (queueWorkerJob?.isActive == true) {
                    return START_STICKY
                }

                val initialNotification = buildNotification(
                    title = "Enhancing Video Queue",
                    contentText = "Preparing next queued video...",
                    progress = 0,
                    max = 1000,
                    indeterminate = true
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(
                        NOTIFICATION_ID,
                        initialNotification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                    )
                } else {
                    startForeground(NOTIFICATION_ID, initialNotification)
                }

                cancelFlag.set(false)
                queueWorkerJob = serviceScope.launch {
                    thermalMonitor.startMonitoring()
                    try {
                        while (isActive && !cancelFlag.get()) {
                            val nextItem = VideoJobStateHolder.claimNextPending() ?: break
                            processQueueItem(nextItem)
                        }
                    } finally {
                        thermalMonitor.stopMonitoring()
                        queueWorkerJob = null
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun processQueueItem(item: VideoQueueItem) {
        thermalOverrideForJob.set(false)
        val startTime = System.currentTimeMillis()
        val outDir = File(cacheDir, "enhanced_videos").apply { mkdirs() }
        val outFile = File(outDir, "topaz_${item.id}_${System.currentTimeMillis()}.mp4")
        val pipeline = VideoPipeline(applicationContext)

        var lastFrames = 0
        var lastFrameTimeMs = startTime
        val recentFrameSec = ArrayDeque<Double>(5)
        var lastUiEmitMs = 0L
        var lastNotifyMs = 0L
        var activeStatusNote: String? = null
        var activeOutputInfo: String = item.outputInfoLabel
        var activeStageLabel: String = "Preparing Vulkan GPU..."
        var activeThumbnail: android.graphics.Bitmap? = null
        val isThermalPausedFlag = AtomicBoolean(false)

        val gfpganPaths = if (item.enableFaceRecovery) modelManager.getGfpganModelPaths() else null
        val sceneCutThreshold = if (item.sceneCutGuard) {
            item.rifeSceneCutSensitivity.coerceIn(0.10f, 0.50f)
        } else {
            2.0f
        }

        VideoJobStateHolder.update(
            VideoUpscaleState.Processing(
                jobId = item.id,
                fileName = item.fileName,
                currentFrame = 0,
                totalFrames = 1,
                overallFraction = 0f,
                elapsedMs = 0L,
                etaMs = -1L,
                isVulkan = false,
                stageLabel = activeStageLabel,
                outputInfoLabel = activeOutputInfo
            )
        )

        val tickerJob = serviceScope.launch {
            while (isActive) {
                delay(1000)
                if (isThermalPausedFlag.get()) continue
                val current = VideoJobStateHolder.state.value
                if (current is VideoUpscaleState.Processing && current.jobId == item.id) {
                    val elapsed = System.currentTimeMillis() - startTime
                    VideoJobStateHolder.update(current.copy(elapsedMs = elapsed))
                    VideoJobStateHolder.updateItem(item.id) { it.copy(elapsedMs = elapsed) }
                }
            }
        }

        val result = try {
            pipeline.upscaleVideo(
                inputUri = Uri.parse(item.inputUriString),
                outputFile = outFile,
                modelAssetPath = item.modelAssetPath,
                scale = item.scale,
                topazParams = item.topazParams,
                enableRife = item.enableRife,
                sceneCutThreshold = sceneCutThreshold,
                codecOption = item.codec,
                bitrateTier = item.bitrateTier,
                enableFaceRecovery = item.enableFaceRecovery && gfpganPaths != null,
                faceStrength = item.faceStrength,
                gfpganPaths = gfpganPaths,
                maxDurationUs = item.maxDurationUs,
                cancelFlag = cancelFlag,
                beforeFrameThermalCheck = thermalCheck@{ completedFrames, totalFrames ->
                    if (!item.thermalAutoPause || thermalOverrideForJob.get() || cancelFlag.get()) {
                        return@thermalCheck
                    }
                    var snap = thermalMonitor.readSnapshot()
                    if (!snap.isOverheating) {
                        return@thermalCheck
                    }

                    isThermalPausedFlag.set(true)
                    var lastThermalNotifyMs = 0L
                    try {
                        while (!cancelFlag.get() && !thermalOverrideForJob.get() && !snap.isCooledDown) {
                            val now = System.currentTimeMillis()
                            val tempLabel = snap.batteryTempC?.let {
                                String.format(Locale.US, "%.1f°C", it)
                            } ?: "Severe thermal load"
                            val curFrac = if (totalFrames > 0) {
                                (completedFrames.toFloat() / totalFrames.toFloat()).coerceIn(0f, 1f)
                            } else {
                                0f
                            }

                            VideoJobStateHolder.update(
                                VideoUpscaleState.Processing(
                                    jobId = item.id,
                                    fileName = item.fileName,
                                    currentFrame = completedFrames,
                                    totalFrames = totalFrames,
                                    overallFraction = curFrac,
                                    elapsedMs = now - startTime,
                                    etaMs = -1L,
                                    isVulkan = false,
                                    isThermalPaused = true,
                                    batteryTempC = snap.batteryTempC,
                                    statusNote = activeStatusNote,
                                    stageLabel = "Cooling down device...",
                                    outputInfoLabel = activeOutputInfo,
                                    previewThumbnail = activeThumbnail
                                )
                            )
                            VideoJobStateHolder.updateItem(item.id) {
                                it.copy(
                                    status = VideoJobStatus.PAUSED_THERMAL,
                                    batteryTempC = snap.batteryTempC
                                )
                            }

                            if (now - lastThermalNotifyMs >= 1000L) {
                                lastThermalNotifyMs = now
                                val nm = getSystemService(NotificationManager::class.java)
                                nm.notify(
                                    NOTIFICATION_ID,
                                    buildNotification(
                                        title = "Cooling down device... ($tempLabel)",
                                        contentText = "${item.fileName} • Paused at frame $completedFrames / $totalFrames",
                                        progress = (curFrac * 1000).toInt().coerceIn(0, 1000),
                                        max = 1000,
                                        indeterminate = false
                                    )
                                )
                            }

                            val signal = CompletableDeferred<Unit>()
                            thermalWakeSignal = signal
                            withTimeoutOrNull(1000L) {
                                signal.await()
                            }
                            thermalWakeSignal = null
                            snap = thermalMonitor.readSnapshot()
                        }
                    } finally {
                        isThermalPausedFlag.set(false)
                        lastFrameTimeMs = System.currentTimeMillis()
                        VideoJobStateHolder.updateItem(item.id) {
                            if (it.status == VideoJobStatus.PAUSED_THERMAL) {
                                it.copy(status = VideoJobStatus.RUNNING, batteryTempC = snap.batteryTempC)
                            } else {
                                it
                            }
                        }
                    }
                },
                onStatusNote = { note ->
                    activeStatusNote = note
                    VideoJobStateHolder.updateItem(item.id) { it.copy(statusNote = note) }
                },
                onOutputInfo = { info ->
                    activeOutputInfo = info
                    val cur = VideoJobStateHolder.state.value
                    if (cur is VideoUpscaleState.Processing && cur.jobId == item.id) {
                        VideoJobStateHolder.update(cur.copy(outputInfoLabel = info))
                    }
                    VideoJobStateHolder.updateItem(item.id) { it.copy(outputInfoLabel = info) }
                },
                onPreviewThumbnail = { bmp ->
                    activeThumbnail = bmp
                    val cur = VideoJobStateHolder.state.value
                    if (cur is VideoUpscaleState.Processing && cur.jobId == item.id) {
                        VideoJobStateHolder.update(cur.copy(previewThumbnail = bmp))
                    }
                }
            ) { completedFrames, totalFrames, currentTileProgress, isVulkan, sceneCutsSkipped, stageLabel ->
                activeStageLabel = stageLabel
                val now = System.currentTimeMillis()
                if (completedFrames > lastFrames) {
                    val frameDurationSec = ((now - lastFrameTimeMs).coerceAtLeast(1L)) / 1000.0
                    lastFrameTimeMs = now
                    if (recentFrameSec.size >= 5) recentFrameSec.removeFirst()
                    recentFrameSec.addLast(frameDurationSec)
                    lastFrames = completedFrames
                }

                val elapsed = now - startTime
                val avgSecPerFrame = if (recentFrameSec.isNotEmpty()) recentFrameSec.average() else 0.0
                val remainingFrames = (totalFrames - completedFrames).coerceAtLeast(0)
                val etaMs = if (completedFrames >= 1 && avgSecPerFrame > 0.0) {
                    (avgSecPerFrame * remainingFrames * 1000.0).toLong()
                } else {
                    -1L
                }
                val overallFraction = if (totalFrames > 0) {
                    ((completedFrames + currentTileProgress / 100f) / totalFrames.toFloat()).coerceIn(0f, 1f)
                } else {
                    0f
                }

                if (now - lastUiEmitMs >= 180L || completedFrames == totalFrames) {
                    lastUiEmitMs = now
                    VideoJobStateHolder.update(
                        VideoUpscaleState.Processing(
                            jobId = item.id,
                            fileName = item.fileName,
                            currentFrame = completedFrames,
                            totalFrames = totalFrames,
                            currentTileProgress = currentTileProgress,
                            overallFraction = overallFraction,
                            elapsedMs = elapsed,
                            etaMs = etaMs,
                            secPerFrame = avgSecPerFrame.toFloat(),
                            isVulkan = isVulkan,
                            sceneCutsSkipped = sceneCutsSkipped,
                            isThermalPaused = false,
                            batteryTempC = null,
                            statusNote = activeStatusNote,
                            stageLabel = activeStageLabel,
                            outputInfoLabel = activeOutputInfo,
                            previewThumbnail = activeThumbnail
                        )
                    )
                    VideoJobStateHolder.updateItem(item.id) {
                        it.copy(
                            status = VideoJobStatus.RUNNING,
                            currentFrame = completedFrames,
                            totalFrames = totalFrames,
                            overallFraction = overallFraction,
                            elapsedMs = elapsed,
                            etaMs = etaMs,
                            secPerFrame = avgSecPerFrame.toFloat(),
                            isVulkan = isVulkan,
                            sceneCutsSkipped = sceneCutsSkipped
                        )
                    }
                }

                if (now - lastNotifyMs >= 1000L || completedFrames == totalFrames) {
                    lastNotifyMs = now
                    val pct = (overallFraction * 100).toInt().coerceIn(0, 100)
                    val displayFrame = completedFrames.coerceAtLeast(1).coerceAtMost(totalFrames.coerceAtLeast(1))
                    val etaText = if (etaMs < 0L) "Calculating..." else "~${formatEta(etaMs)} left"
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.notify(
                        NOTIFICATION_ID,
                        buildNotification(
                            title = "${item.fileName} • $pct%",
                            contentText = "Frame $displayFrame / $totalFrames • $etaText",
                            progress = (overallFraction * 1000).toInt().coerceIn(0, 1000),
                            max = 1000,
                            indeterminate = false
                        )
                    )
                }
            }
        } finally {
            tickerJob.cancel()
        }

        val totalElapsed = System.currentTimeMillis() - startTime
        when (result.status) {
            0 -> {
                val finalNote = result.statusNote ?: activeStatusNote
                VideoJobStateHolder.updateItem(item.id) {
                    it.copy(
                        status = VideoJobStatus.COMPLETED,
                        currentFrame = result.outputFrames,
                        totalFrames = result.outputFrames,
                        overallFraction = 1f,
                        elapsedMs = totalElapsed,
                        etaMs = 0L,
                        sceneCutsSkipped = result.sceneCutsSkipped,
                        batteryTempC = null,
                        statusNote = finalNote,
                        outputPath = outFile.absolutePath,
                        outputWidth = result.outputWidth,
                        outputHeight = result.outputHeight,
                        outputFps = result.outputFps,
                        outputCodecLabel = result.outputCodecLabel
                    )
                }
                VideoJobStateHolder.update(
                    VideoUpscaleState.Completed(
                        jobId = item.id,
                        outputPath = outFile.absolutePath,
                        totalFrames = result.outputFrames,
                        elapsedMs = totalElapsed,
                        sceneCutsSkipped = result.sceneCutsSkipped,
                        rifeEnabled = item.enableRife,
                        outputWidth = result.outputWidth,
                        outputHeight = result.outputHeight,
                        outputFps = result.outputFps,
                        outputCodecLabel = result.outputCodecLabel,
                        statusNote = finalNote
                    )
                )
            }
            1 -> {
                outFile.delete()
                VideoJobStateHolder.updateItem(item.id) {
                    it.copy(status = VideoJobStatus.CANCELLED, batteryTempC = null)
                }
                VideoJobStateHolder.update(VideoUpscaleState.Cancelled())
            }
            else -> {
                outFile.delete()
                val errMsg = result.errorMessage
                    ?: "Video enhancement failed. Ensure models are installed and video format is supported."
                VideoJobStateHolder.updateItem(item.id) {
                    it.copy(
                        status = VideoJobStatus.FAILED,
                        batteryTempC = null,
                        errorMessage = errMsg
                    )
                }
                if (!VideoJobStateHolder.hasPendingJobs()) {
                    VideoJobStateHolder.update(VideoUpscaleState.Error(errMsg))
                }
            }
        }
    }

    override fun onDestroy() {
        cancelFlag.set(true)
        thermalWakeSignal?.complete(Unit)
        if (::thermalMonitor.isInitialized) {
            thermalMonitor.stopMonitoring()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Video Enhancement",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows progress while enhancing videos offline"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun formatEta(etaMs: Long): String {
        val totalSec = (etaMs / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return when {
            hours > 0 -> "${hours}h ${mins}m"
            mins > 0 -> "${mins}m ${secs}s"
            else -> "${secs}s"
        }
    }

    private fun buildNotification(
        title: String,
        contentText: String,
        progress: Int,
        max: Int,
        indeterminate: Boolean
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val cancelIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, VideoUpscaleService::class.java).apply { action = ACTION_CANCEL },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .setProgress(max, progress, indeterminate)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelIntent)
            .build()
    }
}
