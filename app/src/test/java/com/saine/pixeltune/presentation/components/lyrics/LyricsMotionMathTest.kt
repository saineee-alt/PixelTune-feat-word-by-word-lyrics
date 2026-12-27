package com.saine.pixeltune.presentation.components.lyrics

import com.saine.pixeltune.data.model.LyricsVisualTier
import com.saine.pixeltune.data.model.WordSweepStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class LyricsMotionMathTest {

    @Test
    fun buildEmphasisTable_creates61SamplesStartingAtZeroAndSettlingPositive() {
        val lut = LyricsMotionMath.buildEmphasisTable()
        assertEquals(61, lut.size)
        assertEquals(0f, lut.first(), 1e-4f)
        assertTrue(requireNotNull(lut.maxOrNull()) > 0.6f)
        assertEquals(lut[0], LyricsMotionMath.sampleEmphasisCached(-1f, lut), 1e-4f)
        assertEquals(lut.last(), LyricsMotionMath.sampleEmphasisCached(2f, lut), 1e-4f)
    }

    @Test
    fun emphasisGlowOpacity_followsFourPhaseEnvelope() {
        assertEquals(0f, LyricsMotionMath.emphasisGlowOpacity(-10L, 600L), 1e-4f)
        assertTrue(LyricsMotionMath.emphasisGlowOpacity(250L, 600L) > 0.9f)
        val tail = LyricsMotionMath.emphasisGlowOpacity(1000L, 600L)
        assertTrue("Expected fading tail in (0, 0.4), got $tail", tail in 0.01f..0.4f)
        assertEquals(0f, LyricsMotionMath.emphasisGlowOpacity(1500L, 600L), 1e-4f)
    }

    @Test
    fun wordSweepFraction_respectsStyleModes() {
        assertEquals(0f, LyricsMotionMath.wordSweepFraction(1000L, 2000L, 900L, WordSweepStyle.SMOOTH), 1e-4f)
        assertEquals(1f, LyricsMotionMath.wordSweepFraction(1000L, 2000L, 2000L, WordSweepStyle.SMOOTH), 1e-4f)
        assertEquals(0.5f, LyricsMotionMath.wordSweepFraction(1000L, 2000L, 1500L, WordSweepStyle.SHARP), 1e-4f)
        assertEquals(1f, LyricsMotionMath.wordSweepFraction(1000L, 2000L, 1001L, WordSweepStyle.KARAOKE), 1e-4f)
    }

    @Test
    fun wordSweepFraction_smoothDivergesVisiblyFromSharpLinear() {
        val smoothQ1 = LyricsMotionMath.wordSweepFraction(1000L, 2000L, 1250L, WordSweepStyle.SMOOTH)
        val sharpQ1 = LyricsMotionMath.wordSweepFraction(1000L, 2000L, 1250L, WordSweepStyle.SHARP)
        val smoothMid = LyricsMotionMath.wordSweepFraction(1000L, 2000L, 1500L, WordSweepStyle.SMOOTH)
        val smoothQ3 = LyricsMotionMath.wordSweepFraction(1000L, 2000L, 1750L, WordSweepStyle.SMOOTH)
        val sharpQ3 = LyricsMotionMath.wordSweepFraction(1000L, 2000L, 1750L, WordSweepStyle.SHARP)

        assertTrue("Expected noticeable Q1 divergence, got diff=${abs(smoothQ1 - sharpQ1)}", abs(smoothQ1 - sharpQ1) > 0.05f)
        assertEquals(0.5f, smoothMid, 1e-4f)
        assertTrue("Expected noticeable Q3 divergence, got diff=${abs(smoothQ3 - sharpQ3)}", abs(smoothQ3 - sharpQ3) > 0.05f)
        assertTrue(smoothQ1 < smoothMid && smoothMid < smoothQ3)
    }

    @Test
    fun wordSweepGradientSpec_avoidsEdgeSnapAndMirrorsForRtl() {
        val wordWidth = 120f
        val ltrStart = LyricsMotionMath.wordSweepGradientSpec(
            widthPx = wordWidth,
            sweep = 0f,
            style = WordSweepStyle.SMOOTH,
            minSmoothFeatherPx = 16f,
            maxSmoothFeatherPx = 96f,
            sharpFeatherPx = 3f,
            isRtl = false
        )
        assertTrue("At sweep=0 LTR must be completely dim: $ltrStart", ltrStart.startX <= 0f && ltrStart.endX <= 0f)

        val ltrEnd = LyricsMotionMath.wordSweepGradientSpec(
            widthPx = wordWidth,
            sweep = 1f,
            style = WordSweepStyle.SMOOTH,
            minSmoothFeatherPx = 16f,
            maxSmoothFeatherPx = 96f,
            sharpFeatherPx = 3f,
            isRtl = false
        )
        assertTrue("At sweep=1 LTR must be completely lit: $ltrEnd", ltrEnd.startX >= wordWidth && ltrEnd.endX >= wordWidth)

        val rtlStart = LyricsMotionMath.wordSweepGradientSpec(
            widthPx = wordWidth,
            sweep = 0f,
            style = WordSweepStyle.SMOOTH,
            minSmoothFeatherPx = 16f,
            maxSmoothFeatherPx = 96f,
            sharpFeatherPx = 3f,
            isRtl = true
        )
        assertTrue("At sweep=0 RTL must be completely dim: $rtlStart", rtlStart.startX >= wordWidth && rtlStart.endX >= wordWidth)

        val rtlEnd = LyricsMotionMath.wordSweepGradientSpec(
            widthPx = wordWidth,
            sweep = 1f,
            style = WordSweepStyle.SMOOTH,
            minSmoothFeatherPx = 16f,
            maxSmoothFeatherPx = 96f,
            sharpFeatherPx = 3f,
            isRtl = true
        )
        assertTrue("At sweep=1 RTL must be completely lit: $rtlEnd", rtlEnd.startX <= 0f && rtlEnd.endX <= 0f)

        val smoothMid = LyricsMotionMath.wordSweepGradientSpec(
            widthPx = wordWidth,
            sweep = 0.5f,
            style = WordSweepStyle.SMOOTH,
            minSmoothFeatherPx = 16f,
            maxSmoothFeatherPx = 96f,
            sharpFeatherPx = 3f,
            isRtl = false
        )
        val sharpMid = LyricsMotionMath.wordSweepGradientSpec(
            widthPx = wordWidth,
            sweep = 0.5f,
            style = WordSweepStyle.SHARP,
            minSmoothFeatherPx = 16f,
            maxSmoothFeatherPx = 96f,
            sharpFeatherPx = 3f,
            isRtl = false
        )
        val smoothFeatherWidth = smoothMid.endX - smoothMid.startX
        val sharpFeatherWidth = sharpMid.endX - sharpMid.startX
        assertTrue("SMOOTH feather ($smoothFeatherWidth) must be substantially wider than SHARP ($sharpFeatherWidth)", smoothFeatherWidth > sharpFeatherWidth * 5f)
    }

    @Test
    fun tierVisualProfile_distinctAcrossExpressiveBalancedLite() {
        val expressive = LyricsMotionMath.tierVisualProfile(LyricsVisualTier.EXPRESSIVE)
        val balanced = LyricsMotionMath.tierVisualProfile(LyricsVisualTier.BALANCED)
        val lite = LyricsMotionMath.tierVisualProfile(LyricsVisualTier.LITE)

        assertTrue(expressive.animateBackdropSwirl)
        assertFalse(balanced.animateBackdropSwirl)
        assertFalse(lite.animateBackdropSwirl)

        assertTrue(expressive.showGlowMasks && expressive.showDepthBlur && expressive.showAuroraShimmer)
        assertFalse(balanced.showGlowMasks || balanced.showDepthBlur || balanced.showAuroraShimmer)
        assertFalse(lite.enableWaveScroll || lite.enableWordSweepGradient)
        assertTrue(balanced.enableWaveScroll && balanced.enableWordSweepGradient)

        assertTrue(expressive.activeScale > balanced.activeScale && balanced.activeScale > lite.activeScale)
        assertTrue(expressive.adjacentAlpha < balanced.adjacentAlpha)
        assertTrue(expressive.waveDisplacementDp > balanced.waveDisplacementDp && balanced.waveDisplacementDp > lite.waveDisplacementDp)
        assertTrue(expressive.smoothLiftDp > balanced.smoothLiftDp && balanced.smoothLiftDp > lite.smoothLiftDp)
        assertTrue(expressive.karaokeScaleBoost > balanced.karaokeScaleBoost && balanced.karaokeScaleBoost > lite.karaokeScaleBoost)
        // SHARP stays completely grounded with zero lift/scale in every tier so the crisp wipe reads cleanly.
        assertEquals(0f, expressive.sharpLiftDp, 1e-4f)
        assertEquals(0f, balanced.sharpLiftDp, 1e-4f)
        assertEquals(0f, expressive.sharpScaleBoost, 1e-4f)
        // OUTER halo stays restrained so active text always remains crisp and un-blurred.
        assertTrue("Expected restrained outer glow alpha <= 120f, got ${expressive.glowMaxAlpha}", expressive.glowMaxAlpha in 40f..120f)
    }

    @Test
    fun wordSweepMotionProfile_separatesSmoothSharpAndKaraoke() {
        val smooth = LyricsMotionMath.wordSweepMotionProfile(WordSweepStyle.SMOOTH)
        val sharp = LyricsMotionMath.wordSweepMotionProfile(WordSweepStyle.SHARP)
        val karaoke = LyricsMotionMath.wordSweepMotionProfile(WordSweepStyle.KARAOKE)

        assertTrue(smooth.usesGradientSweep && smooth.usesGlow && smooth.clipsGlowToSweep)
        assertTrue(sharp.usesGradientSweep && !sharp.usesGlow && !sharp.clipsGlowToSweep)
        assertTrue(!karaoke.usesGradientSweep && karaoke.usesOnsetPop && karaoke.usesGlow && !karaoke.clipsGlowToSweep)
        assertTrue(sharp.unsungDimAlpha < smooth.unsungDimAlpha)
    }

    @Test
    fun wordSweepGlowClip_tracksSweepFrontForLtrAndRtl() {
        val wordX = 100f
        val width = 200f
        val pad = 18f

        assertEquals(wordX - pad, LyricsMotionMath.wordSweepGlowClipLeft(wordX, width, 0.5f, pad, isRtl = false), 1e-4f)
        assertEquals(wordX + 100f, LyricsMotionMath.wordSweepGlowClipRight(wordX, width, 0.5f, pad, isRtl = false), 1e-4f)
        assertEquals(wordX + width, LyricsMotionMath.wordSweepGlowClipRight(wordX, width, 1.0f, pad, isRtl = false), 1e-4f)

        assertEquals(wordX + 100f, LyricsMotionMath.wordSweepGlowClipLeft(wordX, width, 0.5f, pad, isRtl = true), 1e-4f)
        assertEquals(wordX + width + pad, LyricsMotionMath.wordSweepGlowClipRight(wordX, width, 0.5f, pad, isRtl = true), 1e-4f)
        assertEquals(wordX, LyricsMotionMath.wordSweepGlowClipLeft(wordX, width, 1.0f, pad, isRtl = true), 1e-4f)
    }

    @Test
    fun depthBlurRadiusDp_keepsCurrentCrispAndBlursNeighborsMonotonically() {
        val d0 = LyricsMotionMath.depthBlurRadiusDp(0)
        val d1 = LyricsMotionMath.depthBlurRadiusDp(1)
        val d2 = LyricsMotionMath.depthBlurRadiusDp(2)
        val d3 = LyricsMotionMath.depthBlurRadiusDp(3)
        assertEquals(0f, d0, 1e-4f)
        assertEquals(2.0f, d1, 1e-3f)
        assertEquals(3.8f, d2, 1e-3f)
        assertEquals(5.5f, d3, 1e-3f)
        assertTrue(d0 < d1 && d1 < d2 && d2 < d3)
    }

    @Test
    fun syllableLiftProgress_isContinuousAcross950msAndFadesAfterWordEnd() {
        assertEquals(0f, LyricsMotionMath.syllableLiftProgress(-5L, 500L), 1e-4f)
        val before950 = LyricsMotionMath.syllableLiftProgress(949L, 2000L)
        val after950 = LyricsMotionMath.syllableLiftProgress(951L, 2000L)
        assertTrue("Expected continuity around 950 ms, got $before950 vs $after950", abs(after950 - before950) < 0.02f)

        val atEnd = LyricsMotionMath.syllableLiftProgress(1200L, 0L)
        val midFade = LyricsMotionMath.syllableLiftProgress(1360L, -160L)
        val settled = LyricsMotionMath.syllableLiftProgress(1600L, -400L)
        assertTrue(midFade in 0.01f..<atEnd)
        assertEquals(0f, settled, 1e-4f)
    }

    @Test
    fun karaokePopImpulse_peaksDuringOnsetAndSettlesOnLongWord() {
        assertEquals(0f, LyricsMotionMath.karaokePopImpulse(-10L), 1e-4f)
        val onsetPeak = LyricsMotionMath.karaokePopImpulse(90L)
        val settled = LyricsMotionMath.karaokePopImpulse(450L)
        assertTrue("Expected snappy pop peak > 0.8, got $onsetPeak", onsetPeak > 0.8f)
        assertEquals(0f, settled, 1e-4f)
    }

    @Test
    fun scrollStaggerDelayMs_skipsGapRowsAndUsesHalfFactorUpward() {
        val gapRows = setOf(2)
        val downward = LyricsMotionMath.scrollStaggerDelayMs(rowIndex = 4, activeIndex = 1, gapRowIndices = gapRows, stepDelayMs = 30L)
        // Non-gap steps between 1 and 4 are rows 3 and 4 -> 2 * 30 = 60 ms.
        assertEquals(60L, downward)

        val upward = LyricsMotionMath.scrollStaggerDelayMs(rowIndex = 0, activeIndex = 3, gapRowIndices = gapRows, stepDelayMs = 30L)
        // Non-gap steps between 0 and 3 are rows 1 and 3 -> 2 * 30 * 0.5 = 30 ms.
        assertEquals(30L, upward)

        val clamped = LyricsMotionMath.scrollStaggerDelayMs(rowIndex = 30, activeIndex = 0, stepDelayMs = 10L)
        assertEquals(LyricsMotionMath.MAX_STAGGER_STEPS * 10L, clamped)
    }

    @Test
    fun interludeDotState_honorsEnterLagAndAnticipatoryExit() {
        assertFalse(LyricsMotionMath.interludeDotState(0L, 1500L, 500L).visible)
        assertFalse(LyricsMotionMath.interludeDotState(0L, 5000L, 200L).visible)
        val mid = LyricsMotionMath.interludeDotState(0L, 5000L, 2500L)
        assertTrue(mid.visible)
        assertEquals(1f, mid.visibility, 1e-3f)
        assertTrue(mid.progress in 0.4f..0.7f)
        val exit = LyricsMotionMath.interludeDotState(0L, 5000L, 4800L)
        assertTrue(exit.visibility < 0.5f)
    }

    @Test
    fun lyricsEdgeFadeStops_fallsBackWhenNoBottomOverlay() {
        val stops = LyricsMotionMath.lyricsEdgeFadeStops(
            viewportHeightPx = 1000f,
            bottomOverlayPx = 0f,
            fadeLeadPx = 70f
        )
        assertEquals(0.10f, stops.topFadeEnd, 1e-4f)
        assertEquals(0.86f, stops.bottomFadeStart, 1e-4f)
        assertEquals(1.00f, stops.bottomFadeEnd, 1e-4f)
    }

    @Test
    fun lyricsEdgeFadeStops_fadesSmoothlyBehindVisibleControls() {
        val height = 1000f
        val overlay = 200f
        val lead = 60f
        val stops = LyricsMotionMath.lyricsEdgeFadeStops(
            viewportHeightPx = height,
            bottomOverlayPx = overlay,
            fadeLeadPx = lead
        )
        val controlsTop = height - overlay
        assertTrue("Expected fade to start above controls", stops.bottomFadeStart * height < controlsTop)
        assertTrue("Expected fade to finish behind lower controls", stops.bottomFadeEnd * height > controlsTop)
        assertTrue(stops.bottomFadeEnd <= 1f)
        assertTrue(stops.topFadeEnd < stops.bottomFadeStart && stops.bottomFadeStart < stops.bottomFadeEnd)
    }

    @Test
    fun lyricsEdgeFadeStops_maintainsMonotonicityForExtremeViewports() {
        val tiny = LyricsMotionMath.lyricsEdgeFadeStops(
            viewportHeightPx = 20f,
            bottomOverlayPx = 500f,
            fadeLeadPx = 120f
        )
        assertTrue(tiny.topFadeEnd in 0f..1f)
        assertTrue(tiny.bottomFadeStart > tiny.topFadeEnd)
        assertTrue(tiny.bottomFadeEnd > tiny.bottomFadeStart)
        assertTrue(tiny.bottomFadeEnd <= 1f)

        val zeroHeight = LyricsMotionMath.lyricsEdgeFadeStops(
            viewportHeightPx = 0f,
            bottomOverlayPx = 100f,
            fadeLeadPx = 50f
        )
        assertTrue(zeroHeight.topFadeEnd in 0f..1f)
        assertTrue(zeroHeight.bottomFadeEnd in 0f..1f)
    }

    @Test
    fun controlsScrimFeatherFraction_scalesWithControlsHeight() {
        val collapsed = LyricsMotionMath.controlsScrimFeatherFraction(controlsHeightPx = 164f, featherPx = 56f)
        val expanded = LyricsMotionMath.controlsScrimFeatherFraction(controlsHeightPx = 244f, featherPx = 56f)
        assertEquals(56f / 220f, collapsed, 1e-4f)
        assertEquals(56f / 300f, expanded, 1e-4f)
        assertTrue(expanded < collapsed)
        assertEquals(0f, LyricsMotionMath.controlsScrimFeatherFraction(controlsHeightPx = 100f, featherPx = 0f), 1e-4f)
        assertEquals(1f, LyricsMotionMath.controlsScrimFeatherFraction(controlsHeightPx = 0f, featherPx = 56f), 1e-4f)
    }
}
