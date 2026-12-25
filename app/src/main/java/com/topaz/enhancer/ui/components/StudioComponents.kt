package com.topaz.enhancer.ui.components

import android.graphics.Bitmap
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.topaz.enhancer.ui.theme.TopazColors
import java.util.Locale

@Composable
fun StudioCard(
    modifier: Modifier = Modifier,
    containerColor: Color = TopazColors.CardSurface,
    borderColor: Color = TopazColors.CardBorder,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            content = content
        )
    }
}

@Composable
fun StudioPillBadge(
    text: String,
    accentColor: Color = TopazColors.CyanAccent,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(999.dp),
        color = accentColor.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.35f))
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = accentColor,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

/**
 * Isolated high-frequency live processing card for both Photo & Video renders.
 * Recomposition is scoped tightly to this card while the rest of the screen stays idle.
 */
@Composable
fun StudioProcessingCard(
    title: String,
    stageLabel: String,
    progressFraction: Float,
    elapsedMs: Long,
    etaMs: Long,
    speedText: String,
    outputInfoLabel: String,
    isVulkan: Boolean,
    previewThumbnail: Bitmap?,
    subtitleNote: String? = null,
    isThermalPaused: Boolean = false,
    thermalPauseMessage: String? = null,
    onResumeThermal: (() -> Unit)? = null,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val clampedProgress = progressFraction.coerceIn(0f, 1f)
    val animatedProgress by animateFloatAsState(
        targetValue = clampedProgress,
        animationSpec = tween(durationMillis = 160),
        label = "studio_progress"
    )
    val pct = (clampedProgress * 100f).toInt().coerceIn(0, 100)

    val infiniteTransition = rememberInfiniteTransition(label = "studio_scan")
    val beamFraction by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "scan_beam"
    )
    val pulseAlpha by infiniteTransition.animateFloat(
        initialValue = 0.35f,
        targetValue = 0.90f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1100, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_border"
    )

    val accentColor = if (isThermalPaused) TopazColors.AmberWarn else TopazColors.CyanAccent
    val previewShape = RoundedCornerShape(14.dp)
    val thumbImage = remember(previewThumbnail) {
        previewThumbnail?.takeIf { !it.isRecycled }?.asImageBitmap()
    }

    StudioCard(
        modifier = modifier,
        containerColor = TopazColors.CardSurface,
        borderColor = accentColor.copy(alpha = pulseAlpha * 0.65f)
    ) {
        // Header Row: Title + Output Info Pill
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(accentColor)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = TopazColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (outputInfoLabel.isNotBlank()) {
                Spacer(modifier = Modifier.width(8.dp))
                StudioPillBadge(
                    text = outputInfoLabel,
                    accentColor = if (isVulkan) TopazColors.CyanAccent else TopazColors.IndigoSoft
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Dimmed Thumbnail Preview with Animated Scanning Beam + Pulse Border
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(180.dp)
                .clip(previewShape)
                .background(TopazColors.ObsidianBg)
                .border(
                    width = 1.5.dp,
                    brush = Brush.linearGradient(
                        colors = listOf(
                            accentColor.copy(alpha = pulseAlpha),
                            TopazColors.IndigoAccent.copy(alpha = pulseAlpha * 0.7f)
                        )
                    ),
                    shape = previewShape
                )
        ) {
            if (thumbImage != null) {
                Image(
                    bitmap = thumbImage,
                    contentDescription = "Processing preview",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .alpha(0.45f)
                )
            }

            // Subtle dark vignette + animated cyan scanning beam
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            Color(0x66090B10),
                            Color(0x22090B10),
                            Color(0x99090B10)
                        )
                    )
                )

                if (!isThermalPaused) {
                    val beamY = size.height * beamFraction
                    val glowHalfH = 26.dp.toPx()
                    drawRect(
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                Color.Transparent,
                                accentColor.copy(alpha = 0.28f),
                                Color.Transparent
                            ),
                            startY = beamY - glowHalfH,
                            endY = beamY + glowHalfH
                        ),
                        topLeft = Offset(0f, (beamY - glowHalfH).coerceAtLeast(0f)),
                        size = androidx.compose.ui.geometry.Size(
                            width = size.width,
                            height = (glowHalfH * 2f).coerceAtMost(size.height)
                        )
                    )
                    drawLine(
                        color = accentColor.copy(alpha = 0.92f),
                        start = Offset(0f, beamY),
                        end = Offset(size.width, beamY),
                        strokeWidth = 2.dp.toPx()
                    )
                }
            }

            // Center Stage Indicator + Bold Live % Overlay
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "$pct%",
                    fontSize = 34.sp,
                    fontWeight = FontWeight.Bold,
                    color = TopazColors.TextPrimary
                )
                Spacer(modifier = Modifier.height(6.dp))
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = TopazColors.ObsidianBg.copy(alpha = 0.85f),
                    border = BorderStroke(1.dp, accentColor.copy(alpha = 0.45f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (isThermalPaused) Icons.Default.Warning else Icons.Default.AutoFixHigh,
                            contentDescription = null,
                            tint = accentColor,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stageLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = TopazColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        if (isThermalPaused && !thermalPauseMessage.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = thermalPauseMessage,
                style = MaterialTheme.typography.bodySmall,
                color = TopazColors.AmberWarn
            )
        }

        if (!subtitleNote.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = subtitleNote,
                style = MaterialTheme.typography.bodySmall,
                color = TopazColors.IndigoSoft,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Sleek Thick Rounded Progress Bar
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(TopazColors.ObsidianBg)
                .border(1.dp, TopazColors.CardBorder, RoundedCornerShape(999.dp))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(animatedProgress.coerceIn(0.02f, 1f))
                    .height(10.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(
                        Brush.horizontalGradient(
                            colors = if (isThermalPaused) {
                                listOf(TopazColors.AmberWarn, TopazColors.ErrorRed)
                            } else {
                                listOf(TopazColors.CyanAccent, TopazColors.IndigoAccent)
                            }
                        )
                    )
            )
        }

        Spacer(modifier = Modifier.height(14.dp))

        // 3-Column Live Metrics Row (Elapsed / ETA / Speed)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(TopazColors.ObsidianBg)
                .border(1.dp, TopazColors.CardBorder, RoundedCornerShape(12.dp))
                .padding(vertical = 10.dp, horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            MetricColumn(
                label = "ELAPSED",
                value = formatElapsedMs(elapsedMs),
                valueColor = TopazColors.TextPrimary,
                modifier = Modifier.weight(1f)
            )
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(28.dp)
                    .background(TopazColors.CardBorder)
            )
            MetricColumn(
                label = "ETA LEFT",
                value = formatEtaRemaining(etaMs),
                valueColor = TopazColors.CyanAccent,
                modifier = Modifier.weight(1f)
            )
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(28.dp)
                    .background(TopazColors.CardBorder)
            )
            MetricColumn(
                label = "SPEED",
                value = speedText,
                valueColor = TopazColors.TextPrimary,
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(modifier = Modifier.height(14.dp))

        if (isThermalPaused && onResumeThermal != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onResumeThermal,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = TopazColors.AmberWarn,
                        contentColor = Color(0xFF1E1403)
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Resume Anyway", maxLines = 1)
                }
                OutlinedButton(
                    onClick = onCancel,
                    border = BorderStroke(1.dp, TopazColors.CardBorder),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Cancel", maxLines = 1)
                }
            }
        } else {
            OutlinedButton(
                onClick = onCancel,
                border = BorderStroke(1.dp, TopazColors.CardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Cancel Enhancement")
            }
        }
    }
}

@Composable
private fun MetricColumn(
    label: String,
    value: String,
    valueColor: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = TopazColors.TextMuted,
            letterSpacing = 0.6.sp
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

fun formatElapsedMs(ms: Long): String {
    val sec = (ms / 1000L).coerceAtLeast(0L)
    val hours = sec / 3600L
    val mins = (sec % 3600L) / 60L
    val remSec = sec % 60L
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, mins, remSec)
    } else {
        String.format(Locale.US, "%02d:%02d", mins, remSec)
    }
}

fun formatEtaRemaining(etaMs: Long): String {
    if (etaMs < 0L) return "Estimating..."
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
