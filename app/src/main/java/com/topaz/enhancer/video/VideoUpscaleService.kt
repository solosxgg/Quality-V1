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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

object VideoUpscaleStateHolder {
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

        private const val CHANNEL_ID = "topaz_video_upscale"
        private const val NOTIFICATION_ID = 1001

        fun start(
            context: Context,
            inputUri: Uri,
            modelAssetPath: String,
            scale: Int,
            polishStrength: Float
        ) {
            val intent = Intent(context, VideoUpscaleService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_INPUT_URI, inputUri.toString())
                putExtra(EXTRA_MODEL_PATH, modelAssetPath)
                putExtra(EXTRA_SCALE, scale)
                putExtra(EXTRA_POLISH_STRENGTH, polishStrength)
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
                VideoUpscaleStateHolder.update(VideoUpscaleState.Cancelled())
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val uriStr = intent.getStringExtra(EXTRA_INPUT_URI) ?: return START_NOT_STICKY
                val modelPath = intent.getStringExtra(EXTRA_MODEL_PATH) ?: "models/realesr-animevideov3-x4"
                val scale = intent.getIntExtra(EXTRA_SCALE, 4)
                val polishStrength = intent.getFloatExtra(EXTRA_POLISH_STRENGTH, 0.7f)
                val inputUri = Uri.parse(uriStr)

                val notification = buildNotification("Preparing video enhancer...", 0, 100, indeterminate = true)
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
                    val result = pipeline.upscaleVideo(
                        inputUri = inputUri,
                        outputFile = outFile,
                        modelAssetPath = modelPath,
                        scale = scale,
                        polishStrength = polishStrength,
                        cancelFlag = cancelFlag
                    ) { currentFrame, totalFrames, isVulkan ->
                        lastFrames = currentFrame
                        val elapsed = System.currentTimeMillis() - startTime
                        val avgPerFrame = if (currentFrame > 0) elapsed.toDouble() / currentFrame else 0.0
                        val remaining = (totalFrames - currentFrame).coerceAtLeast(0)
                        val etaMs = (avgPerFrame * remaining).toLong()

                        VideoUpscaleStateHolder.update(
                            VideoUpscaleState.Processing(
                                currentFrame = currentFrame,
                                totalFrames = totalFrames,
                                elapsedMs = elapsed,
                                etaMs = etaMs,
                                isVulkan = isVulkan
                            )
                        )

                        val nm = getSystemService(NotificationManager::class.java)
                        nm.notify(
                            NOTIFICATION_ID,
                            buildNotification(
                                "Frame $currentFrame / $totalFrames",
                                currentFrame,
                                totalFrames,
                                indeterminate = false
                            )
                        )
                    }

                    val totalElapsed = System.currentTimeMillis() - startTime
                    when (result) {
                        0 -> VideoUpscaleStateHolder.update(
                            VideoUpscaleState.Completed(
                                outputPath = outFile.absolutePath,
                                totalFrames = lastFrames,
                                elapsedMs = totalElapsed
                            )
                        )
                        1 -> {
                            outFile.delete()
                            VideoUpscaleStateHolder.update(VideoUpscaleState.Cancelled())
                        }
                        else -> {
                            outFile.delete()
                            VideoUpscaleStateHolder.update(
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

    private fun buildNotification(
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
            .setContentTitle("Topaz AI Video Enhancer")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .setProgress(max, progress, indeterminate)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelIntent)
            .build()
    }
}
