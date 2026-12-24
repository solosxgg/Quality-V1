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
import com.topaz.enhancer.MainActivity
import com.topaz.enhancer.VideoUpscaleState
import com.topaz.enhancer.native.NativeRife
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
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

object VideoJobStateHolder {
    private val _state = MutableStateFlow<VideoUpscaleState>(VideoUpscaleState.Idle)
    val state: StateFlow<VideoUpscaleState> = _state.asStateFlow()

    fun update(newState: VideoUpscaleState) {
        _state.value = newState
    }
}

class VideoUpscaleService : Service() {

    companion object {
        const val ACTION_START = "com.topaz.enhancer.action.START_VIDEO_UPSCALE"
        const val ACTION_CANCEL = "com.topaz.enhancer.action.CANCEL_VIDEO_UPSCALE"

        const val EXTRA_INPUT_URI = "extra_input_uri"
        const val EXTRA_MODEL_PATH = "extra_model_path"
        const val EXTRA_SCALE = "extra_scale"
        const val EXTRA_POLISH_STRENGTH = "extra_polish_strength"
        const val EXTRA_ENABLE_RIFE = "extra_enable_rife"
        const val EXTRA_SCENE_CUT_GUARD = "extra_scene_cut_guard"

        private const val CHANNEL_ID = "topaz_video_upscale"
        private const val NOTIFICATION_ID = 1001

        fun start(
            context: Context,
            inputUri: Uri,
            modelAssetPath: String,
            scale: Int,
            polishStrength: Float,
            enableRife: Boolean,
            sceneCutGuard: Boolean
        ) {
            val intent = Intent(context, VideoUpscaleService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_INPUT_URI, inputUri.toString())
                putExtra(EXTRA_MODEL_PATH, modelAssetPath)
                putExtra(EXTRA_SCALE, scale)
                putExtra(EXTRA_POLISH_STRENGTH, polishStrength)
                putExtra(EXTRA_ENABLE_RIFE, enableRife)
                putExtra(EXTRA_SCENE_CUT_GUARD, sceneCutGuard)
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
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cancelFlag = AtomicBoolean(false)
    private var currentJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelFlag.set(true)
                VideoJobStateHolder.update(VideoUpscaleState.Cancelled())
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val uriStr = intent.getStringExtra(EXTRA_INPUT_URI) ?: return START_NOT_STICKY
                val modelPath = intent.getStringExtra(EXTRA_MODEL_PATH) ?: "models/realesr-animevideov3-x4"
                val scale = intent.getIntExtra(EXTRA_SCALE, 4)
                val polishStrength = intent.getFloatExtra(EXTRA_POLISH_STRENGTH, 0.7f)
                val enableRife = intent.getBooleanExtra(EXTRA_ENABLE_RIFE, false)
                val sceneCutGuard = intent.getBooleanExtra(EXTRA_SCENE_CUT_GUARD, true)
                val sceneCutThreshold = if (sceneCutGuard) NativeRife.DEFAULT_SCENE_CUT_THRESHOLD else 2.0f
                val inputUri = Uri.parse(uriStr)

                val notification = buildNotification(
                    title = "Enhancing Video • 0%",
                    contentText = "Preparing video enhancer...",
                    progress = 0,
                    max = 1000,
                    indeterminate = true
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }

                cancelFlag.set(false)
                currentJob?.cancel()
                currentJob = serviceScope.launch {
                    val startTime = System.currentTimeMillis()
                    val outDir = File(cacheDir, "enhanced_videos").apply { mkdirs() }
                    val outFile = File(outDir, "topaz_${System.currentTimeMillis()}.mp4")
                    val pipeline = VideoPipeline(applicationContext)

                    var lastFrames = 0
                    var lastFrameTimeMs = startTime
                    val recentFrameSec = ArrayDeque<Double>(5)
                    var lastUiEmitMs = 0L
                    var lastNotifyMs = 0L

                    val tickerJob = launch {
                        while (isActive) {
                            delay(1000)
                            val current = VideoJobStateHolder.state.value
                            if (current is VideoUpscaleState.Processing) {
                                VideoJobStateHolder.update(
                                    current.copy(elapsedMs = System.currentTimeMillis() - startTime)
                                )
                            }
                        }
                    }

                    val result = pipeline.upscaleVideo(
                        inputUri = inputUri,
                        outputFile = outFile,
                        modelAssetPath = modelPath,
                        scale = scale,
                        polishStrength = polishStrength,
                        enableRife = enableRife,
                        sceneCutThreshold = sceneCutThreshold,
                        cancelFlag = cancelFlag
                    ) { completedFrames, totalFrames, currentTileProgress, isVulkan, sceneCutsSkipped ->
                        val now = System.currentTimeMillis()
                        if (completedFrames > lastFrames) {
                            val frameDurationSec = ((now - lastFrameTimeMs).coerceAtLeast(1L)) / 1000.0
                            lastFrameTimeMs = now
                            if (recentFrameSec.size >= 5) recentFrameSec.removeFirst()
                            recentFrameSec.addLast(frameDurationSec)
                            lastFrames = completedFrames
                        }

                        val elapsed = now - startTime
                        val avgSecPerFrame = if (recentFrameSec.isNotEmpty()) {
                            recentFrameSec.average()
                        } else {
                            0.0
                        }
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

                        if (now - lastUiEmitMs >= 200L || completedFrames == totalFrames) {
                            lastUiEmitMs = now
                            VideoJobStateHolder.update(
                                VideoUpscaleState.Processing(
                                    currentFrame = completedFrames,
                                    totalFrames = totalFrames,
                                    currentTileProgress = currentTileProgress,
                                    overallFraction = overallFraction,
                                    elapsedMs = elapsed,
                                    etaMs = etaMs,
                                    secPerFrame = avgSecPerFrame.toFloat(),
                                    isVulkan = isVulkan,
                                    sceneCutsSkipped = sceneCutsSkipped
                                )
                            )
                        }

                        if (now - lastNotifyMs >= 1000L || completedFrames == totalFrames) {
                            lastNotifyMs = now
                            val pct = (overallFraction * 100).toInt().coerceIn(0, 100)
                            val displayFrame = completedFrames.coerceAtLeast(1).coerceAtMost(totalFrames)
                            val etaText = if (etaMs < 0L) "Calculating..." else "~${formatEta(etaMs)} left"
                            val nm = getSystemService(NotificationManager::class.java)
                            nm.notify(
                                NOTIFICATION_ID,
                                buildNotification(
                                    title = "Enhancing Video • $pct%",
                                    contentText = "Frame $displayFrame / $totalFrames • $etaText",
                                    progress = (overallFraction * 1000).toInt().coerceIn(0, 1000),
                                    max = 1000,
                                    indeterminate = false
                                )
                            )
                        }
                    }

                    tickerJob.cancel()
                    val totalElapsed = System.currentTimeMillis() - startTime
                    when (result.status) {
                        0 -> VideoJobStateHolder.update(
                            VideoUpscaleState.Completed(
                                outputPath = outFile.absolutePath,
                                totalFrames = result.outputFrames,
                                elapsedMs = totalElapsed,
                                sceneCutsSkipped = result.sceneCutsSkipped,
                                rifeEnabled = enableRife,
                                outputWidth = result.outputWidth,
                                outputHeight = result.outputHeight,
                                outputFps = result.outputFps
                            )
                        )
                        1 -> {
                            outFile.delete()
                            VideoJobStateHolder.update(VideoUpscaleState.Cancelled())
                        }
                        else -> {
                            outFile.delete()
                            VideoJobStateHolder.update(
                                VideoUpscaleState.Error("Video enhancement failed. Ensure models are installed and video format is supported.")
                            )
                        }
                    }

                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cancelFlag.set(true)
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
