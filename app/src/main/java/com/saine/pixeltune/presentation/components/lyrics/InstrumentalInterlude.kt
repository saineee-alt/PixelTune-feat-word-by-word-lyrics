package com.saine.pixeltune.presentation.components.lyrics

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.saine.pixeltune.data.model.InstrumentalInterludeStyle
import com.saine.pixeltune.utils.BubblesLine
import kotlinx.coroutines.flow.Flow

/**
 * Renders an instrumental gap row according to the user's selected [InstrumentalInterludeStyle]:
 * - [InstrumentalInterludeStyle.DOTS]: Apple Music-style 3 countdown dots (default)
 * - [InstrumentalInterludeStyle.BUBBLES]: Existing PixelTune morphing musical note bubbles
 * - [InstrumentalInterludeStyle.NONE]: Minimal spacer
 */
@Composable
fun InstrumentalInterludeRow(
    style: InstrumentalInterludeStyle,
    gapStartMs: Long,
    gapEndMs: Long,
    positionProvider: () -> Long,
    positionFlow: Flow<Long>,
    color: Color,
    isCentered: Boolean = false,
    alignEnd: Boolean = false,
    modifier: Modifier = Modifier
) {
    when (style) {
        InstrumentalInterludeStyle.NONE -> {
            Spacer(modifier = modifier.height(10.dp))
        }
        InstrumentalInterludeStyle.BUBBLES -> {
            val arrangement = when {
                isCentered -> Arrangement.Center
                alignEnd -> Arrangement.End
                else -> Arrangement.Start
            }
            Row(
                modifier = modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                horizontalArrangement = arrangement,
                verticalAlignment = Alignment.CenterVertically
            ) {
                BubblesLine(
                    positionFlow = positionFlow,
                    time = gapStartMs.toInt(),
                    color = color,
                    nextTime = gapEndMs.toInt(),
                    modifier = Modifier
                )
            }
        }
        InstrumentalInterludeStyle.DOTS -> {
            InstrumentalDotsLine(
                gapStartMs = gapStartMs,
                gapEndMs = gapEndMs,
                positionProvider = positionProvider,
                color = color,
                isCentered = isCentered,
                alignEnd = alignEnd,
                modifier = modifier
            )
        }
    }
}

/**
 * Apple Music-inspired 3-dot instrumental countdown rendered completely in the Draw phase.
 *
 * Enters 310 ms after the previous vocal ends, fills dots sequentially with a gentle pulse,
 * and fades out 780 ms before the next vocal line begins. Zero recompositions per frame.
 */
@Composable
fun InstrumentalDotsLine(
    gapStartMs: Long,
    gapEndMs: Long,
    positionProvider: () -> Long,
    color: Color,
    isCentered: Boolean = false,
    alignEnd: Boolean = false,
    modifier: Modifier = Modifier
) {
    val arrangement = when {
        isCentered -> Arrangement.Center
        alignEnd -> Arrangement.End
        else -> Arrangement.Start
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp)
            .graphicsLayer {
                val state = LyricsMotionMath.interludeDotState(
                    gapStartMs = gapStartMs,
                    gapEndMs = gapEndMs,
                    nowMs = positionProvider()
                )
                alpha = state.visibility
                val scale = 0.85f + 0.15f * state.visibility
                scaleX = scale
                scaleY = scale
            },
        horizontalArrangement = arrangement,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Canvas(
            modifier = Modifier.size(width = 76.dp, height = 28.dp)
        ) {
            val dotState = LyricsMotionMath.interludeDotState(
                gapStartMs = gapStartMs,
                gapEndMs = gapEndMs,
                nowMs = positionProvider()
            )
            if (!dotState.visible) return@Canvas

            val dotCount = 3
            val baseRadius = 5.5.dp.toPx()
            val spacing = 22.dp.toPx()
            val startX = (size.width - spacing * (dotCount - 1)) / 2f
            val centerY = size.height / 2f

            for (i in 0 until dotCount) {
                val (fill, scale) = LyricsMotionMath.interludeSingleDot(
                    progress = dotState.progress,
                    dotIndex = i,
                    dotCount = dotCount
                )
                val dotAlpha = (0.28f + 0.72f * fill) * dotState.visibility
                val radius = baseRadius * scale
                drawCircle(
                    color = color.copy(alpha = dotAlpha.coerceIn(0f, 1f)),
                    radius = radius,
                    center = Offset(x = startX + i * spacing, y = centerY)
                )
            }
        }
    }
}
