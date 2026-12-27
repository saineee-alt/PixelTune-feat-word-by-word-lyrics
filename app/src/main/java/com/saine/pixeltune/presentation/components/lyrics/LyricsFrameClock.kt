package com.saine.pixeltune.presentation.components.lyrics

import android.os.SystemClock
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.Flow
import kotlin.math.abs

/**
 * 60–120 fps interpolated playback clock scoped exclusively to the open lyrics sheet.
 *
 * Keeps [PlaybackStateHolder.PROGRESS_TICK_MS] at 250 ms while giving the Draw-phase
 * word-sweep renderer smooth millisecond accuracy. The returned [State] must only be
 * read inside `Canvas` / `graphicsLayer` lambdas (or narrow `derivedStateOf` blocks)
 * so advancing frames triggers zero recompositions.
 *
 * Includes a stall/repeat guard clamping forward extrapolation to [MAX_EXTRAPOLATION_MS]
 * (750 ms) after the last observed anchor update, and snaps immediately on seeks.
 */
@Composable
fun rememberLyricsFrameClock(
    positionFlow: Flow<Long>,
    isPlaying: Boolean,
    syncOffsetMs: Int,
    intrinsicOffsetMs: Int = 0,
    playbackSpeed: Float = 1f,
    active: Boolean = true
): State<Long> {
    val anchorPositionState = positionFlow.collectAsStateWithLifecycle(initialValue = 0L)
    val totalOffsetMs = syncOffsetMs.toLong() + intrinsicOffsetMs.toLong()
    val rawAnchor = anchorPositionState.value

    val framePosition = remember {
        mutableLongStateOf((rawAnchor + totalOffsetMs).coerceAtLeast(0L))
    }

    // Track when the last anchor sample arrived so stalled playback never runs away.
    val anchorHolder = remember {
        LyricsClockAnchor(
            positionMs = (rawAnchor + totalOffsetMs).coerceAtLeast(0L),
            anchorRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        )
    }

    LaunchedEffect(rawAnchor, totalOffsetMs, isPlaying) {
        val nowNanos = SystemClock.elapsedRealtimeNanos()
        val adjusted = (rawAnchor + totalOffsetMs).coerceAtLeast(0L)
        val extrapolated = anchorHolder.extrapolatedAt(nowNanos, isPlaying, playbackSpeed)
        val jump = abs(adjusted - extrapolated)
        val isSeek = jump > SEEK_SNAP_THRESHOLD_MS || !isPlaying
        anchorHolder.positionMs = adjusted
        anchorHolder.anchorRealtimeNanos = nowNanos
        if (isSeek) {
            framePosition.longValue = adjusted
        }
    }

    LaunchedEffect(isPlaying, active, playbackSpeed) {
        if (!active || !isPlaying) {
            framePosition.longValue = anchorHolder.positionMs
            return@LaunchedEffect
        }
        val safeSpeed = playbackSpeed.coerceIn(0.25f, 3f)
        while (true) {
            withFrameNanos {
                val nowNanos = SystemClock.elapsedRealtimeNanos()
                val next = anchorHolder.extrapolatedAt(nowNanos, isPlaying = true, speed = safeSpeed)
                // Prevent tiny backwards jitter when a slightly late IPC anchor arrives.
                if (next >= framePosition.longValue || (framePosition.longValue - next) > BACKWARD_SNAP_MS) {
                    framePosition.longValue = next
                }
            }
        }
    }

    return framePosition
}

/**
 * Reads system `ANIMATOR_DURATION_SCALE` so the lyrics screen can automatically drop
 * to [com.saine.pixeltune.data.model.LyricsVisualTier.LITE] when the user has disabled
 * animations globally.
 */
@Composable
fun rememberSystemAnimationsEnabled(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        runCatching {
            val scale = Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            )
            scale > 0.01f
        }.getOrDefault(true)
    }
}

private class LyricsClockAnchor(
    @Volatile var positionMs: Long,
    @Volatile var anchorRealtimeNanos: Long
) {
    fun extrapolatedAt(nowNanos: Long, isPlaying: Boolean, speed: Float): Long {
        if (!isPlaying) return positionMs
        val deltaMs = ((nowNanos - anchorRealtimeNanos) / 1_000_000L)
            .coerceIn(0L, MAX_EXTRAPOLATION_MS)
        val scaledDelta = (deltaMs * speed).toLong()
        return (positionMs + scaledDelta).coerceAtLeast(0L)
    }
}

private const val MAX_EXTRAPOLATION_MS = 750L
private const val SEEK_SNAP_THRESHOLD_MS = 450L
private const val BACKWARD_SNAP_MS = 220L
