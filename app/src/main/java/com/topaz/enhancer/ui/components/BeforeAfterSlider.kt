package com.topaz.enhancer.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CompareArrows
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

@Composable
fun BeforeAfterSlider(
    beforeBitmap: Bitmap,
    afterBitmap: Bitmap,
    modifier: Modifier = Modifier,
    afterLabel: String = "AFTER (AI)"
) {
    val beforeImage = remember(beforeBitmap) { beforeBitmap.asImageBitmap() }
    val afterImage = remember(afterBitmap) { afterBitmap.asImageBitmap() }

    var splitFraction by remember { mutableFloatStateOf(0.5f) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }

    Box(
        modifier = modifier
            .clipToBounds()
            .background(Color(0xFF090B0F))
            .onSizeChanged { containerSize = it }
            .pointerInput(Unit) {
                detectTransformGestures { _, pan, gestureZoom, _ ->
                    val newZoom = (zoom * gestureZoom).coerceIn(1f, 8f)
                    zoom = newZoom
                    if (newZoom > 1f) {
                        val maxPanX = (containerSize.width * (newZoom - 1f)) / 2f
                        val maxPanY = (containerSize.height * (newZoom - 1f)) / 2f
                        panOffset = Offset(
                            x = (panOffset.x + pan.x).coerceIn(-maxPanX, maxPanX),
                            y = (panOffset.y + pan.y).coerceIn(-maxPanY, maxPanY)
                        )
                    } else {
                        panOffset = Offset.Zero
                    }
                }
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val canvasW = size.width
            val canvasH = size.height
            val imgAspect = afterImage.width.toFloat() / afterImage.height.toFloat()
            val canvasAspect = canvasW / canvasH

            val baseW: Float
            val baseH: Float
            if (imgAspect > canvasAspect) {
                baseW = canvasW
                baseH = canvasW / imgAspect
            } else {
                baseH = canvasH
                baseW = canvasH * imgAspect
            }

            val drawW = (baseW * zoom).roundToInt()
            val drawH = (baseH * zoom).roundToInt()
            val left = ((canvasW - drawW) / 2f + panOffset.x).roundToInt()
            val top = ((canvasH - drawH) / 2f + panOffset.y).roundToInt()

            val splitX = canvasW * splitFraction

            // Draw "After" (upscaled) on the right side
            clipRect(left = splitX, top = 0f, right = canvasW, bottom = canvasH) {
                drawImage(
                    image = afterImage,
                    dstOffset = IntOffset(left, top),
                    dstSize = IntSize(drawW, drawH)
                )
            }

            // Draw "Before" (original) on the left side
            clipRect(left = 0f, top = 0f, right = splitX, bottom = canvasH) {
                drawImage(
                    image = beforeImage,
                    dstOffset = IntOffset(left, top),
                    dstSize = IntSize(drawW, drawH)
                )
            }

            // Divider line
            drawLine(
                color = Color.White,
                start = Offset(splitX, 0f),
                end = Offset(splitX, canvasH),
                strokeWidth = 3f
            )
        }

        // Labels
        Text(
            text = "BEFORE",
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(12.dp)
                .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                .padding(horizontal = 8.dp, vertical = 4.dp)
        )

        Text(
            text = afterLabel,
            color = MaterialTheme.colorScheme.primary,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(12.dp)
                .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                .padding(horizontal = 8.dp, vertical = 4.dp)
        )

        // Draggable handle
        if (containerSize.width > 0) {
            val handleX = (containerSize.width * splitFraction).roundToInt()
            val handleY = (containerSize.height / 2f).roundToInt()
            Box(
                modifier = Modifier
                    .offset { IntOffset(handleX - 20.dp.roundToPx(), handleY - 20.dp.roundToPx()) }
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
                    .pointerInput(containerSize.width) {
                        detectHorizontalDragGestures { change, dragAmount ->
                            change.consume()
                            val delta = dragAmount / containerSize.width.toFloat()
                            splitFraction = (splitFraction + delta).coerceIn(0.02f, 0.98f)
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.CompareArrows,
                    contentDescription = "Drag to compare",
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
    }
}
