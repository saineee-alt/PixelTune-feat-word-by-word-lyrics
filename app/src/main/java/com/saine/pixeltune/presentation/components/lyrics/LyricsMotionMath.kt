package com.saine.pixeltune.presentation.components.lyrics

import com.saine.pixeltune.data.model.LyricsVisualTier
import com.saine.pixeltune.data.model.WordSweepStyle
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin animation math and lookup tables for Apple Music-style word sweeps,
 * syllable emphasis springs, glow envelopes, staggered wave scrolling, and
 * instrumental countdown dots. Zero Android/Compose dependencies so every curve
 * can be unit-tested on the JVM.
 */
object LyricsMotionMath {

    /** 61-sample lookup table spanning 0.0..1.0 normalized progress (step = 1/60). */
    const val EMPHASIS_LUT_SIZE = 61
    const val DEFAULT_EMPHASIS_RESPONSE_SEC = 0.42f
    const val MAX_STAGGER_STEPS = 12
    const val RELAX_UPWARD_DELAY_FACTOR = 0.5f

    /** Apple Music interlude timing from GapLineView: 310 ms enter lag, 780 ms exit lead. */
    const val INTERLUDE_ENTER_LAG_MS = 310L
    const val INTERLUDE_EXIT_LEAD_MS = 780L
    const val MIN_INTERLUDE_GAP_MS = 2200L

    /**
     * Critically/slightly underdamped spring response used for active syllable lift
     * and pop. Produces a fast rise with subtle overshoot and graceful settle.
     */
    fun emphasisSpringProgress(
        elapsedSec: Float,
        responseSec: Float = DEFAULT_EMPHASIS_RESPONSE_SEC,
        dampingRatio: Float = 0.72f
    ): Float {
        if (elapsedSec <= 0f) return 0f
        val safeResponse = responseSec.coerceAtLeast(0.08f)
        val omega = (2.0 * PI / safeResponse).toFloat()
        val zeta = dampingRatio.coerceIn(0.25f, 1.5f)
        val t = elapsedSec

        return if (zeta < 1f) {
            val omegaD = omega * sqrt(1f - zeta * zeta)
            val envelope = exp(-zeta * omega * t)
            val value = 1f - envelope * (cos(omegaD * t) + (zeta / sqrt(1f - zeta * zeta)) * sin(omegaD * t))
            value
        } else if (abs(zeta - 1f) < 1e-4f) {
            val envelope = exp(-omega * t)
            1f - envelope * (1f + omega * t)
        } else {
            val s = sqrt(zeta * zeta - 1f)
            val r1 = -omega * (zeta - s)
            val r2 = -omega * (zeta + s)
            val c1 = r2 / (r2 - r1)
            val c2 = -r1 / (r2 - r1)
            1f - (c1 * exp(r1 * t) + c2 * exp(r2 * t))
        }
    }

    /**
     * Precomputes a 61-entry emphasis lift table (0..1) over [durationSec].
     * Peaks cleanly during the syllable onset and settles gently toward the baseline.
     */
    fun buildEmphasisTable(
        durationSec: Float = 0.65f,
        size: Int = EMPHASIS_LUT_SIZE
    ): FloatArray {
        val table = FloatArray(size.coerceAtLeast(2))
        val maxIdx = table.lastIndex
        for (i in 0..maxIdx) {
            val u = i.toFloat() / maxIdx.toFloat()
            val t = u * durationSec
            // Smooth bell-shaped rise + damped spring settle
            val rise = emphasisSpringProgress(t, responseSec = 0.28f, dampingRatio = 0.68f).coerceIn(0f, 1.18f)
            val decay = (1f - u * u * 0.35f).coerceAtLeast(0.65f)
            table[i] = (rise * decay).coerceIn(0f, 1.2f)
        }
        return table
    }

    /** Cached default emphasis LUT reused across frames with zero allocation. */
    private val defaultEmphasisLut: FloatArray = buildEmphasisTable()

    /**
     * Linearly interpolates a value from [table] at normalized [progress] in `0f..1f`.
     */
    fun sampleEmphasisCached(
        progress: Float,
        table: FloatArray = defaultEmphasisLut
    ): Float {
        if (table.isEmpty()) return 0f
        if (progress <= 0f) return table[0]
        if (progress >= 1f) return table[table.lastIndex]
        val scaled = progress * table.lastIndex
        val low = scaled.toInt().coerceIn(0, table.lastIndex - 1)
        val frac = scaled - low
        return table[low] + (table[low + 1] - table[low]) * frac
    }

    /**
     * Continuous syllable vertical lift `0f..1.2f` without a jump at 950 ms or abrupt drop
     * when the syllable ends. Smoothly rises on attack, sustains softly on held notes, and
     * settles back to baseline over 320 ms after [remainingMs] crosses 0.
     */
    fun syllableLiftProgress(
        elapsedMs: Long,
        remainingMs: Long,
        releaseDurationMs: Long = 320L
    ): Float {
        if (elapsedMs < 0L) return 0f
        val safeRelease = releaseDurationMs.coerceAtLeast(80L).toFloat()
        if (remainingMs <= -safeRelease.toLong()) return 0f
        val u = (elapsedMs.toFloat() / 650f).coerceIn(0f, 1f)
        val base = sampleEmphasisCached(u)
        return if (remainingMs >= 0L) {
            base
        } else {
            val tail = ((-remainingMs).toFloat() / safeRelease).coerceIn(0f, 1f)
            base * (1f - smoothstep(tail))
        }
    }

    /**
     * Snappy onset-triggered spring bounce used by [WordSweepStyle.KARAOKE] so every word
     * pops crisply within its first ~260 ms even when held for several seconds.
     */
    fun karaokePopImpulse(
        elapsedMs: Long,
        popWindowMs: Long = 260L,
        releaseDurationMs: Long = 140L
    ): Float {
        if (elapsedMs < 0L) return 0f
        val window = popWindowMs.coerceAtLeast(120L).toFloat()
        val release = releaseDurationMs.coerceAtLeast(60L).toFloat()
        if (elapsedMs >= window + release) return 0f
        val tSec = elapsedMs.toFloat() / 1000f
        val rise = emphasisSpringProgress(tSec, responseSec = 0.16f, dampingRatio = 0.56f).coerceIn(0f, 1.25f)
        return if (elapsedMs <= window) {
            rise
        } else {
            val tail = ((elapsedMs - window) / release).coerceIn(0f, 1f)
            rise * (1f - smoothstep(tail))
        }
    }

    /**
     * Four-phase glow envelope inspired by Morphe's `WordSweepAnimator`:
     * quick attack -> bright sustain -> gentle roll-off -> soft afterglow fade.
     */
    fun emphasisGlowOpacity(elapsedMs: Long, wordDurationMs: Long): Float {
        val duration = wordDurationMs.coerceAtLeast(180L).toFloat()
        val t = elapsedMs.toFloat()
        val attackEnd = (duration * 0.18f).coerceIn(45f, 140f)
        val sustainEnd = (duration * 0.72f).coerceAtLeast(attackEnd + 40f)
        val releaseEnd = duration + 320f
        val afterglowEnd = releaseEnd + 220f

        return when {
            t < 0f -> 0f
            t < attackEnd -> {
                val u = (t / attackEnd).coerceIn(0f, 1f)
                smoothstep(u)
            }
            t < sustainEnd -> 1f
            t < releaseEnd -> {
                val u = ((t - sustainEnd) / (releaseEnd - sustainEnd)).coerceIn(0f, 1f)
                1f - 0.65f * smoothstep(u)
            }
            t < afterglowEnd -> {
                val u = ((t - releaseEnd) / (afterglowEnd - releaseEnd)).coerceIn(0f, 1f)
                0.35f * (1f - smoothstep(u))
            }
            else -> 0f
        }.coerceIn(0f, 1f)
    }

    /**
     * Computes left-to-right fill fraction `0f..1f` for a word or syllable at [nowMs].
     */
    fun wordSweepFraction(
        startMs: Long,
        endMs: Long,
        nowMs: Long,
        style: WordSweepStyle
    ): Float {
        if (nowMs < startMs) return 0f
        val safeEnd = maxOf(endMs, startMs + 40L)
        if (nowMs >= safeEnd) return 1f
        val raw = ((nowMs - startMs).toFloat() / (safeEnd - startMs).toFloat()).coerceIn(0f, 1f)
        return when (style) {
            WordSweepStyle.KARAOKE -> 1f
            WordSweepStyle.SHARP -> raw
            // Pronounced fluid S-curve contrasts clearly with SHARP's mechanical linear fill.
            WordSweepStyle.SMOOTH -> raw * 0.25f + smoothstep(raw) * 0.75f
        }
    }

    /**
     * Computes local-space `[0, widthPx]` gradient endpoints for a word sweep brush.
     *
     * Projects the feathered transition band across `[-feather, widthPx + feather]` so at
     * `sweep = 0f` the entire word is 100% dim and at `sweep = 1f` the entire word is 100%
     * lit with zero edge-clamping snap at word onset or completion.
     */
    fun wordSweepGradientSpec(
        widthPx: Float,
        sweep: Float,
        style: WordSweepStyle,
        minSmoothFeatherPx: Float,
        maxSmoothFeatherPx: Float,
        sharpFeatherPx: Float,
        isRtl: Boolean
    ): WordSweepGradientSpec {
        val safeW = widthPx.coerceAtLeast(1f)
        val s = sweep.coerceIn(0f, 1f)
        val safeMax = maxSmoothFeatherPx.coerceAtLeast(1f)
        val safeMin = minOf(safeW * 0.45f, minSmoothFeatherPx.coerceAtLeast(0.5f)).coerceAtMost(safeMax)
        val feather = when (style) {
            WordSweepStyle.SMOOTH -> (safeW * 0.35f).coerceIn(safeMin, safeMax)
            WordSweepStyle.SHARP -> sharpFeatherPx.coerceAtMost(safeW * 0.04f).coerceAtLeast(0.5f)
            WordSweepStyle.KARAOKE -> 0.5f
        }
        val center = s * (safeW + feather * 2f) - feather
        val g0 = center - feather
        val g1 = center + feather
        return if (isRtl) {
            WordSweepGradientSpec(startX = safeW - g0, endX = safeW - g1)
        } else {
            WordSweepGradientSpec(startX = g0, endX = g1)
        }
    }

    /**
     * Left clip coordinate (px) for the active word's trailing outer glow halo so unsung
     * characters never illuminate ahead of the sweep front.
     */
    fun wordSweepGlowClipLeft(
        wordX: Float,
        wordWidthPx: Float,
        sweep: Float,
        padPx: Float,
        isRtl: Boolean
    ): Float {
        val s = sweep.coerceIn(0f, 1f)
        val w = wordWidthPx.coerceAtLeast(1f)
        return if (isRtl) wordX + w * (1f - s) else wordX - padPx
    }

    /**
     * Right clip coordinate (px) for the active word's trailing outer glow halo so unsung
     * characters never illuminate ahead of the sweep front.
     */
    fun wordSweepGlowClipRight(
        wordX: Float,
        wordWidthPx: Float,
        sweep: Float,
        padPx: Float,
        isRtl: Boolean
    ): Float {
        val s = sweep.coerceIn(0f, 1f)
        val w = wordWidthPx.coerceAtLeast(1f)
        return if (isRtl) wordX + w + padPx else wordX + w * s
    }

    /** Visual & physics parameters defining clear separation across [LyricsVisualTier] modes. */
    fun tierVisualProfile(tier: LyricsVisualTier): LyricsTierVisualProfile = when (tier) {
        LyricsVisualTier.EXPRESSIVE -> LyricsTierVisualProfile(
            animateBackdropSwirl = true,
            showAuroraShimmer = true,
            showGlowMasks = true,
            showDepthBlur = true,
            showSweepSheen = true,
            showLineSyncBloom = true,
            enableWaveScroll = true,
            enableWordSweepGradient = true,
            maxDepthBlurDp = 5.5f,
            activeScale = 1.06f,
            adjacentScale = 0.94f,
            nearScale = 0.89f,
            farScale = 0.85f,
            activeAlpha = 1.00f,
            adjacentAlpha = 0.56f,
            nearAlpha = 0.30f,
            farAlpha = 0.18f,
            waveDisplacementDp = 18f,
            waveSpringDamping = 0.70f,
            waveSpringStiffness = 220f,
            staggerStepDelayMs = 42L,
            smoothLiftDp = 4.0f,
            smoothBgLiftDp = 2.2f,
            karaokeLiftDp = 4.5f,
            karaokeBgLiftDp = 2.5f,
            sharpLiftDp = 0.0f,
            sharpBgLiftDp = 0.0f,
            smoothScaleBoost = 0.04f,
            karaokeScaleBoost = 0.13f,
            sharpScaleBoost = 0.0f,
            glowMaxAlpha = 105f,
            glowBgMaxAlpha = 68f,
            breathTopPadDp = 8f,
            breathBottomPadDp = 6f
        )
        LyricsVisualTier.BALANCED -> LyricsTierVisualProfile(
            animateBackdropSwirl = false,
            showAuroraShimmer = false,
            showGlowMasks = false,
            showDepthBlur = false,
            showSweepSheen = false,
            showLineSyncBloom = false,
            enableWaveScroll = true,
            enableWordSweepGradient = true,
            maxDepthBlurDp = 0f,
            activeScale = 1.02f,
            adjacentScale = 0.98f,
            nearScale = 0.96f,
            farScale = 0.95f,
            activeAlpha = 1.00f,
            adjacentAlpha = 0.70f,
            nearAlpha = 0.52f,
            farAlpha = 0.40f,
            waveDisplacementDp = 6f,
            waveSpringDamping = 0.90f,
            waveSpringStiffness = 340f,
            staggerStepDelayMs = 22L,
            smoothLiftDp = 1.8f,
            smoothBgLiftDp = 1.0f,
            karaokeLiftDp = 2.2f,
            karaokeBgLiftDp = 1.4f,
            sharpLiftDp = 0.0f,
            sharpBgLiftDp = 0.0f,
            smoothScaleBoost = 0.015f,
            karaokeScaleBoost = 0.07f,
            sharpScaleBoost = 0.0f,
            glowMaxAlpha = 0f,
            glowBgMaxAlpha = 0f,
            breathTopPadDp = 5f,
            breathBottomPadDp = 4f
        )
        LyricsVisualTier.LITE -> LyricsTierVisualProfile(
            animateBackdropSwirl = false,
            showAuroraShimmer = false,
            showGlowMasks = false,
            showDepthBlur = false,
            showSweepSheen = false,
            showLineSyncBloom = false,
            enableWaveScroll = false,
            enableWordSweepGradient = false,
            maxDepthBlurDp = 0f,
            activeScale = 1.0f,
            adjacentScale = 1.0f,
            nearScale = 1.0f,
            farScale = 1.0f,
            activeAlpha = 1.00f,
            adjacentAlpha = 0.52f,
            nearAlpha = 0.52f,
            farAlpha = 0.52f,
            waveDisplacementDp = 0f,
            waveSpringDamping = 1.0f,
            waveSpringStiffness = 400f,
            staggerStepDelayMs = 0L,
            smoothLiftDp = 0.0f,
            smoothBgLiftDp = 0.0f,
            karaokeLiftDp = 0.0f,
            karaokeBgLiftDp = 0.0f,
            sharpLiftDp = 0.0f,
            sharpBgLiftDp = 0.0f,
            smoothScaleBoost = 0.0f,
            karaokeScaleBoost = 0.0f,
            sharpScaleBoost = 0.0f,
            glowMaxAlpha = 0f,
            glowBgMaxAlpha = 0f,
            breathTopPadDp = 0f,
            breathBottomPadDp = 0f
        )
    }

    /** Per-style contrast & motion signature for [WordSweepStyle]. */
    fun wordSweepMotionProfile(style: WordSweepStyle): WordSweepMotionProfile = when (style) {
        WordSweepStyle.SMOOTH -> WordSweepMotionProfile(
            unsungDimAlpha = 0.36f,
            bgUnsungDimAlpha = 0.30f,
            usesGradientSweep = true,
            usesOnsetPop = false,
            usesGlow = true,
            clipsGlowToSweep = true
        )
        WordSweepStyle.SHARP -> WordSweepMotionProfile(
            unsungDimAlpha = 0.22f,
            bgUnsungDimAlpha = 0.20f,
            usesGradientSweep = true,
            usesOnsetPop = false,
            usesGlow = false,
            clipsGlowToSweep = false
        )
        WordSweepStyle.KARAOKE -> WordSweepMotionProfile(
            unsungDimAlpha = 0.34f,
            bgUnsungDimAlpha = 0.30f,
            usesGradientSweep = false,
            usesOnsetPop = true,
            usesGlow = true,
            clipsGlowToSweep = false
        )
    }

    /**
     * Normalized spring value (`zeta = 0.78`) mirroring Morphe's `LyricsSpring` for wave
     * scroll settling and line focus transitions.
     */
    fun lyricsSpringValue(
        elapsedSec: Float,
        stiffness: Float = 240f,
        dampingRatio: Float = 0.78f
    ): Float {
        if (elapsedSec <= 0f) return 0f
        val omega = sqrt(stiffness.coerceAtLeast(10f))
        val zeta = dampingRatio.coerceIn(0.3f, 1.3f)
        return if (zeta < 1f) {
            val omegaD = omega * sqrt(1f - zeta * zeta)
            val env = exp(-zeta * omega * elapsedSec)
            1f - env * (cos(omegaD * elapsedSec) + (zeta / sqrt(1f - zeta * zeta)) * sin(omegaD * elapsedSec))
        } else {
            val env = exp(-omega * elapsedSec)
            1f - env * (1f + omega * elapsedSec)
        }
    }

    /**
     * Computes staggered wave delay (in milliseconds) for a row during scroll transitions,
     * excluding blank/interlude gap rows from the stagger step count.
     *
     * Lines relaxing upward above the active line animate with half the delay factor
     * so they settle crisp and out of the way.
     */
    fun scrollStaggerDelayMs(
        rowIndex: Int,
        activeIndex: Int,
        gapRowIndices: Set<Int> = emptySet(),
        stepDelayMs: Long = 34L
    ): Long {
        if (rowIndex == activeIndex) return 0L
        val start = minOf(rowIndex, activeIndex)
        val end = maxOf(rowIndex, activeIndex)
        var nonGapSteps = 0
        for (idx in (start + 1)..end) {
            if (idx !in gapRowIndices) nonGapSteps++
        }
        val clampedSteps = nonGapSteps.coerceIn(0, MAX_STAGGER_STEPS)
        val rawDelay = clampedSteps * stepDelayMs
        return if (rowIndex < activeIndex) {
            (rawDelay * RELAX_UPWARD_DELAY_FACTOR).toLong()
        } else {
            rawDelay
        }
    }

    /**
     * Returns whether an instrumental gap should show a countdown indicator, plus
     * `(visibilityAlpha 0..1, progress 0..1)` timed with a 310 ms entrance lag and
     * 780 ms anticipatory exit before the next vocal line begins.
     */
    fun interludeDotState(
        gapStartMs: Long,
        gapEndMs: Long,
        nowMs: Long
    ): InterludeDotState {
        val gapDuration = gapEndMs - gapStartMs
        if (gapDuration < MIN_INTERLUDE_GAP_MS) {
            return InterludeDotState(visible = false, visibility = 0f, progress = 0f)
        }
        val showStart = gapStartMs + INTERLUDE_ENTER_LAG_MS
        val exitStart = (gapEndMs - INTERLUDE_EXIT_LEAD_MS).coerceAtLeast(showStart + 300L)
        if (nowMs < showStart || nowMs > gapEndMs) {
            return InterludeDotState(visible = false, visibility = 0f, progress = 0f)
        }

        val fadeInDuration = 280f
        val fadeOutDuration = (gapEndMs - exitStart).coerceAtLeast(180L).toFloat()
        val visibility = when {
            nowMs < showStart + fadeInDuration.toLong() ->
                smoothstep(((nowMs - showStart) / fadeInDuration).coerceIn(0f, 1f))
            nowMs >= exitStart ->
                1f - smoothstep(((nowMs - exitStart) / fadeOutDuration).coerceIn(0f, 1f))
            else -> 1f
        }.coerceIn(0f, 1f)

        val progress = ((nowMs - showStart).toFloat() / (exitStart - showStart).coerceAtLeast(1L).toFloat())
            .coerceIn(0f, 1f)

        return InterludeDotState(
            visible = visibility > 0.01f,
            visibility = visibility,
            progress = progress
        )
    }

    /**
     * Individual dot illumination `(fill 0..1, scale)` for a 3-dot Apple Music countdown.
     */
    fun interludeSingleDot(progress: Float, dotIndex: Int, dotCount: Int = 3): Pair<Float, Float> {
        val clamped = progress.coerceIn(0f, 1f)
        val seg = 1f / dotCount.toFloat()
        val start = dotIndex * seg
        val fill = ((clamped - start) / seg).coerceIn(0f, 1f)
        // Subtle breathing swell as each dot fills up.
        val pulse = sin(fill * PI).toFloat() * 0.16f
        val scale = 0.88f + fill * 0.14f + pulse
        return smoothstep(fill) to scale
    }

    /** Depth-of-field blur radius (dp) ladder used by [LyricsVisualTier.EXPRESSIVE] (`0 / 2.0 / 3.8 / 5.5 dp` at default max). */
    fun depthBlurRadiusDp(distanceFromCurrent: Int, maxBlurDp: Float = 5.5f): Float = when (distanceFromCurrent) {
        0 -> 0f
        1 -> (maxBlurDp * (2.0f / 5.5f)).coerceAtLeast(0f)
        2 -> (maxBlurDp * (3.8f / 5.5f)).coerceAtLeast(0f)
        else -> maxBlurDp.coerceAtLeast(0f)
    }

    /**
     * Normalized vertical fade stops `(topFadeEnd, bottomFadeStart, bottomFadeEnd)` in `0f..1f`
     * for the synced lyrics `BlendMode.DstIn` mask when bottom playback controls overlay the list.
     *
     * When [bottomOverlayPx] is 0 (immersive mode), falls back to the classic `0.10 / 0.86 / 1.00`
     * framing. When controls are visible, starts fading [fadeLeadPx] above the controls and
     * finishes dissolving behind the lower controls so blurred lyrics continue beneath the
     * play/pause button without colliding with the bottom toolbar.
     */
    fun lyricsEdgeFadeStops(
        viewportHeightPx: Float,
        bottomOverlayPx: Float,
        fadeLeadPx: Float,
        topFadeFraction: Float = 0.10f
    ): LyricsEdgeFadeStops {
        val height = viewportHeightPx.coerceAtLeast(1f)
        val safeTop = topFadeFraction.coerceIn(0.01f, 0.35f)
        val clampedOverlay = bottomOverlayPx.coerceIn(0f, height * 0.65f)
        if (clampedOverlay <= 1f) {
            return LyricsEdgeFadeStops(
                topFadeEnd = safeTop,
                bottomFadeStart = 0.86f,
                bottomFadeEnd = 1f
            )
        }
        val visibleBottomPx = (height - clampedOverlay).coerceAtLeast(height * (safeTop + 0.05f))
        val fadeStartPx = (visibleBottomPx - fadeLeadPx.coerceAtLeast(0f))
            .coerceIn(height * (safeTop + 0.02f), height - 2f)
        val fadeEndPx = (height - clampedOverlay * 0.18f)
            .coerceIn(fadeStartPx + 1f, height)
        return LyricsEdgeFadeStops(
            topFadeEnd = safeTop,
            bottomFadeStart = fadeStartPx / height,
            bottomFadeEnd = fadeEndPx / height
        )
    }

    /**
     * Computes the normalized end-of-feather fraction `(0f..1f)` for a bottom scrim whose
     * top [featherPx] smoothly transitions from transparent to tinted above [controlsHeightPx].
     */
    fun controlsScrimFeatherFraction(
        controlsHeightPx: Float,
        featherPx: Float
    ): Float {
        val total = (controlsHeightPx.coerceAtLeast(0f) + featherPx.coerceAtLeast(0f)).coerceAtLeast(1f)
        return (featherPx.coerceAtLeast(0f) / total).coerceIn(0f, 1f)
    }

    fun smoothstep(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return c * c * (3f - 2f * c)
    }
}

data class WordSweepGradientSpec(
    val startX: Float,
    val endX: Float
)

data class LyricsTierVisualProfile(
    val animateBackdropSwirl: Boolean,
    val showAuroraShimmer: Boolean,
    val showGlowMasks: Boolean,
    val showDepthBlur: Boolean,
    val showSweepSheen: Boolean,
    val showLineSyncBloom: Boolean,
    val enableWaveScroll: Boolean,
    val enableWordSweepGradient: Boolean,
    val maxDepthBlurDp: Float,
    val activeScale: Float,
    val adjacentScale: Float,
    val nearScale: Float,
    val farScale: Float,
    val activeAlpha: Float,
    val adjacentAlpha: Float,
    val nearAlpha: Float,
    val farAlpha: Float,
    val waveDisplacementDp: Float,
    val waveSpringDamping: Float,
    val waveSpringStiffness: Float,
    val staggerStepDelayMs: Long,
    val smoothLiftDp: Float,
    val smoothBgLiftDp: Float,
    val karaokeLiftDp: Float,
    val karaokeBgLiftDp: Float,
    val sharpLiftDp: Float,
    val sharpBgLiftDp: Float,
    val smoothScaleBoost: Float,
    val karaokeScaleBoost: Float,
    val sharpScaleBoost: Float,
    val glowMaxAlpha: Float,
    val glowBgMaxAlpha: Float,
    val breathTopPadDp: Float,
    val breathBottomPadDp: Float
)

data class WordSweepMotionProfile(
    val unsungDimAlpha: Float,
    val bgUnsungDimAlpha: Float,
    val usesGradientSweep: Boolean,
    val usesOnsetPop: Boolean,
    val usesGlow: Boolean,
    val clipsGlowToSweep: Boolean
)

data class LyricsEdgeFadeStops(
    val topFadeEnd: Float,
    val bottomFadeStart: Float,
    val bottomFadeEnd: Float
)

data class InterludeDotState(
    val visible: Boolean,
    val visibility: Float,
    val progress: Float
)
