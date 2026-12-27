package com.saine.pixeltune.presentation.components.lyrics

import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontSynthesis
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.saine.pixeltune.data.model.LyricsVisualTier
import com.saine.pixeltune.data.model.SyncedLine
import com.saine.pixeltune.data.model.SyncedWord
import com.saine.pixeltune.data.model.WordSweepStyle
import com.saine.pixeltune.presentation.components.sanitizeLyricLineText
import com.saine.pixeltune.presentation.components.sanitizeSyncedWords
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.Bidi
import kotlin.math.ceil
import kotlin.math.max

/**
 * Draw-phase Apple Music-style lyric line renderer supporting:
 * - Feathered left-to-right (and RTL right-to-left) gradient sweep ([WordSweepStyle.SMOOTH],
 *   [WordSweepStyle.SHARP], [WordSweepStyle.KARAOKE]) with constant font weight (zero reflow)
 * - Word/syllable emphasis spring lift and grouped `wordGroup` scale pulse
 * - `ALPHA_8` blurred glow mask bloom in [LyricsVisualTier.EXPRESSIVE]
 * - Duet alignment (`v1` left, `v2` right, `v1000`/`v2000` centered) & tucked background vocals
 * - Optional section label (`songPart`), translation, and romanization sublines
 * - Clean line-sync fallback when word timings are absent or degenerate
 */
@Composable
fun WordSweepLineRenderer(
    line: SyncedLine,
    nextLineStartMs: Int,
    positionProvider: () -> Long,
    isCurrentLine: Boolean,
    isPastLine: Boolean,
    effectiveTier: LyricsVisualTier,
    wordSweepStyle: WordSweepStyle,
    showTranslation: Boolean,
    showRomanization: Boolean,
    showDuetAlignment: Boolean,
    isBrowsing: Boolean,
    textStyle: TextStyle,
    litColor: Color,
    dimColor: Color,
    glowCache: LyricsGlyphMaskCache,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    shouldPrewarmGlow: Boolean = isCurrentLine
) {
    val tierProfile = remember(effectiveTier) { LyricsMotionMath.tierVisualProfile(effectiveTier) }
    val sweepProfile = remember(wordSweepStyle) { LyricsMotionMath.wordSweepMotionProfile(wordSweepStyle) }

    val alignCentered = showDuetAlignment && line.isCentered
    val alignEnd = showDuetAlignment && line.isDuet && !alignCentered
    val horizontalAlignment = when {
        alignCentered -> Alignment.CenterHorizontally
        alignEnd -> Alignment.End
        else -> Alignment.Start
    }
    val textAlign = when {
        alignCentered -> TextAlign.Center
        alignEnd -> TextAlign.End
        else -> TextAlign.Start
    }

    val isBg = line.isBackground
    // Constant font weight prevents horizontal reflow while singing.
    val primaryStyle = remember(textStyle, isBg, textAlign) {
        val baseSize = textStyle.fontSize
        val baseLineHeight = textStyle.lineHeight
        textStyle.copy(
            fontWeight = if (isBg) FontWeight.SemiBold else FontWeight.Bold,
            fontSize = if (isBg) baseSize * 0.78f else baseSize,
            lineHeight = if (isBg) baseLineHeight * 0.8f else baseLineHeight,
            textAlign = textAlign
        )
    }

    val hasWordTimings = remember(line) { line.hasTrueWordTimings() }
    val sanitizedWords = remember(line.words, hasWordTimings) {
        if (hasWordTimings) {
            line.words?.let(::sanitizeSyncedWords).orEmpty()
        } else {
            emptyList()
        }
    }
    val sanitizedLineText = remember(line.line) { sanitizeLyricLineText(line.line) }
    val lineEndMs = remember(line, nextLineStartMs) {
        val effectiveEnd = line.effectiveEndTimeMs()?.toLong()
        val nextStart = nextLineStartMs.toLong()
        val lastWordStart = sanitizedWords.maxOfOrNull { it.time.toLong() } ?: line.time.toLong()
        max(max(effectiveEnd ?: nextStart, nextStart), lastWordStart + 120L)
    }

    val resolvedRomanization = remember(line, sanitizedWords, showRomanization) {
        if (!showRomanization) null
        else line.romanization?.takeIf { it.isNotBlank() }
            ?: sanitizedWords.mapNotNull { it.romanization?.takeIf(String::isNotBlank) }
                .takeIf { it.isNotEmpty() }
                ?.joinToString(" ")
    }
    val resolvedTranslation = remember(line.translation, showTranslation) {
        if (!showTranslation) null else line.translation?.takeIf { it.isNotBlank() }
    }

    val horizontalStartPad = if (isBg && !alignCentered && !alignEnd) 12.dp else 0.dp
    val horizontalEndPad = if (isBg && alignEnd) 12.dp else 0.dp

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .padding(
                start = horizontalStartPad,
                end = horizontalEndPad,
                top = if (isBg) 2.dp else 8.dp,
                bottom = if (isBg) 6.dp else 8.dp
            ),
        horizontalAlignment = horizontalAlignment
    ) {
        // Optional section marker (Verse / Chorus / Bridge)
        val songPart = line.songPart?.takeIf { it.isNotBlank() }
        if (songPart != null) {
            Text(
                text = songPart.uppercase(),
                style = primaryStyle.copy(
                    fontSize = textStyle.fontSize * 0.44f,
                    lineHeight = textStyle.fontSize * 0.56f,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = textStyle.letterSpacing
                ),
                color = litColor.copy(alpha = 0.5f),
                modifier = Modifier.padding(bottom = 4.dp)
            )
        }

        if (hasWordTimings && sanitizedWords.isNotEmpty()) {
            WordSweepCanvas(
                words = sanitizedWords,
                lineStartMs = line.time.toLong(),
                lineEndMs = lineEndMs,
                positionProvider = positionProvider,
                isCurrentLine = isCurrentLine,
                shouldPrewarmGlow = shouldPrewarmGlow,
                isPastLine = isPastLine,
                isBackground = isBg,
                isBrowsing = isBrowsing,
                alignCentered = alignCentered,
                alignEnd = alignEnd,
                tierProfile = tierProfile,
                sweepProfile = sweepProfile,
                wordSweepStyle = wordSweepStyle,
                textStyle = primaryStyle,
                litColor = litColor,
                dimColor = dimColor,
                glowCache = glowCache
            )
        } else {
            val resolvedColor = when {
                isCurrentLine -> litColor
                isBrowsing -> litColor.copy(alpha = 0.72f)
                isPastLine -> dimColor.copy(alpha = dimColor.alpha * 0.85f)
                else -> dimColor
            }
            val lineSyncStyle = if (tierProfile.showLineSyncBloom && isCurrentLine && !isBrowsing) {
                primaryStyle.copy(
                    shadow = Shadow(
                        color = litColor.copy(alpha = 0.45f),
                        blurRadius = 18f
                    )
                )
            } else {
                primaryStyle
            }
            Text(
                text = sanitizedLineText,
                style = lineSyncStyle,
                color = if (isBg && !isCurrentLine) resolvedColor.copy(alpha = resolvedColor.alpha * 0.82f) else resolvedColor,
                textAlign = textAlign,
                modifier = Modifier.fillMaxWidth()
            )
        }

        if (!resolvedRomanization.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = resolvedRomanization,
                style = primaryStyle.copy(
                    fontSize = textStyle.fontSize * 0.58f,
                    lineHeight = textStyle.fontSize * 0.72f,
                    fontWeight = FontWeight.Medium,
                    textAlign = textAlign
                ),
                color = (if (isCurrentLine) litColor else dimColor).copy(
                    alpha = if (isCurrentLine) 0.72f else 0.45f
                ),
                textAlign = textAlign,
                modifier = Modifier.fillMaxWidth()
            )
        }

        if (!resolvedTranslation.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = resolvedTranslation,
                style = primaryStyle.copy(
                    fontSize = textStyle.fontSize * 0.62f,
                    lineHeight = textStyle.fontSize * 0.78f,
                    fontWeight = FontWeight.Normal,
                    textAlign = textAlign
                ),
                color = (if (isCurrentLine) litColor else dimColor).copy(
                    alpha = if (isCurrentLine) 0.78f else 0.48f
                ),
                textAlign = textAlign,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun WordSweepCanvas(
    words: List<SyncedWord>,
    lineStartMs: Long,
    lineEndMs: Long,
    positionProvider: () -> Long,
    isCurrentLine: Boolean,
    shouldPrewarmGlow: Boolean,
    isPastLine: Boolean,
    isBackground: Boolean,
    isBrowsing: Boolean,
    alignCentered: Boolean,
    alignEnd: Boolean,
    tierProfile: LyricsTierVisualProfile,
    sweepProfile: WordSweepMotionProfile,
    wordSweepStyle: WordSweepStyle,
    textStyle: TextStyle,
    litColor: Color,
    dimColor: Color,
    glowCache: LyricsGlyphMaskCache
) {
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val fontFamilyResolver = LocalFontFamilyResolver.current

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val maxWidthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val textSizePx = with(density) { textStyle.fontSize.toPx() }.coerceAtLeast(12f)
        val lineHeightFallbackPx = with(density) { textStyle.lineHeight.toPx() }.coerceAtLeast(textSizePx * 1.25f)
        val glowBlurPx = with(density) { 6.dp.toPx() }
        val minSmoothFeatherPx = with(density) { 10.dp.toPx() }
        val maxSmoothFeatherPx = with(density) { 56.dp.toPx() }
        // Raw 1 px half-width keeps SHARP a surgical 2 px anti-aliased wipe at any density.
        val sharpFeatherPx = 1.0f
        val letterSpacingEm = remember(textStyle.letterSpacing, textStyle.fontSize) {
            if (textStyle.letterSpacing.isSp && textStyle.fontSize.isSp && textStyle.fontSize.value > 0f) {
                textStyle.letterSpacing.value / textStyle.fontSize.value
            } else {
                0f
            }
        }
        val maxLiftPx = with(density) {
            val liftDp = when (wordSweepStyle) {
                WordSweepStyle.SMOOTH -> if (isBackground) tierProfile.smoothBgLiftDp else tierProfile.smoothLiftDp
                WordSweepStyle.KARAOKE -> if (isBackground) tierProfile.karaokeBgLiftDp else tierProfile.karaokeLiftDp
                WordSweepStyle.SHARP -> if (isBackground) tierProfile.sharpBgLiftDp else tierProfile.sharpLiftDp
            }
            liftDp.dp.toPx()
        }
        val maxScaleBoost = when (wordSweepStyle) {
            WordSweepStyle.SMOOTH -> tierProfile.smoothScaleBoost
            WordSweepStyle.KARAOKE -> tierProfile.karaokeScaleBoost
            WordSweepStyle.SHARP -> tierProfile.sharpScaleBoost
        }
        val topBreathPadPx = with(density) { tierProfile.breathTopPadDp.dp.toPx() }
        val bottomBreathPadPx = with(density) { tierProfile.breathBottomPadDp.dp.toPx() }

        val layout = remember(words, lineStartMs, lineEndMs, textStyle, maxWidthPx, alignCentered, alignEnd, lineHeightFallbackPx) {
            buildWrappedWordLayout(
                words = words,
                lineStartMs = lineStartMs,
                lineEndMs = lineEndMs,
                textMeasurer = textMeasurer,
                textStyle = textStyle,
                maxWidthPx = maxWidthPx,
                alignCentered = alignCentered,
                alignEnd = alignEnd,
                lineHeightFallbackPx = lineHeightFallbackPx
            )
        }

        val glowTypeface = remember(
            textStyle.fontFamily,
            textStyle.fontWeight,
            textStyle.fontStyle,
            textStyle.fontSynthesis,
            fontFamilyResolver
        ) {
            runCatching {
                fontFamilyResolver.resolve(
                    fontFamily = textStyle.fontFamily,
                    fontWeight = textStyle.fontWeight ?: FontWeight.Bold,
                    fontStyle = textStyle.fontStyle ?: FontStyle.Normal,
                    fontSynthesis = textStyle.fontSynthesis ?: FontSynthesis.All
                ).value as? Typeface
            }.getOrNull() ?: Typeface.DEFAULT_BOLD
        }

        // Cooperatively prewarm OUTER ALPHA_8 glow masks strictly when both tier and sweep style use glow.
        LaunchedEffect(
            shouldPrewarmGlow,
            layout,
            tierProfile.showGlowMasks,
            sweepProfile.usesGlow,
            textSizePx,
            glowBlurPx,
            glowTypeface,
            letterSpacingEm
        ) {
            if (tierProfile.showGlowMasks && sweepProfile.usesGlow && shouldPrewarmGlow) {
                val tokens = layout.placedWords.map { it.displayText }.distinct()
                withContext(Dispatchers.Default) {
                    glowCache.prewarmWordsYielding(
                        words = tokens,
                        textSizePx = textSizePx,
                        typeface = glowTypeface,
                        blurRadiusPx = glowBlurPx,
                        letterSpacingEm = letterSpacingEm
                    )
                }
            }
        }

        val effectiveLit = if (isBackground) litColor.copy(alpha = 0.94f) else litColor
        val tintArgb = effectiveLit.toArgb()
        val glowColorFilter = remember(tintArgb) { PorterDuffColorFilter(tintArgb, PorterDuff.Mode.SRC_IN) }
        val sheenColor = remember(effectiveLit) { lerp(effectiveLit, Color.White, 0.28f) }
        val glowPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG) }
        val dstRect = remember { RectF() }
        val canvasHeightDp = with(density) { (layout.totalHeightPx + topBreathPadPx + bottomBreathPadPx).toDp() }

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(canvasHeightDp)
        ) {
            val nowMs = positionProvider()
            val showInteractiveSweep = isCurrentLine && !isBrowsing
            val baseDim = when {
                isBrowsing -> litColor.copy(alpha = 0.72f)
                isCurrentLine -> litColor.copy(
                    alpha = if (isBackground) sweepProfile.bgUnsungDimAlpha else sweepProfile.unsungDimAlpha
                )
                isPastLine -> dimColor.copy(alpha = dimColor.alpha * 0.85f)
                else -> dimColor
            }
            val glowMaxAlpha = if (isBackground) tierProfile.glowBgMaxAlpha else tierProfile.glowMaxAlpha

            for (pw in layout.placedWords) {
                val wordDurationMs = max(pw.endMs - pw.startMs, 80L)
                val sweep = if (isCurrentLine) {
                    LyricsMotionMath.wordSweepFraction(
                        startMs = pw.startMs,
                        endMs = pw.endMs,
                        nowMs = nowMs,
                        style = wordSweepStyle
                    )
                } else {
                    0f
                }

                // Compute continuous lift + style-appropriate scale impulse.
                val elapsedMs = nowMs - pw.startMs
                val remainingMs = pw.endMs - nowMs
                val groupElapsedMs = nowMs - pw.groupStartMs
                val groupDurationMs = max(pw.groupEndMs - pw.groupStartMs, 180L)

                val liftProgress = if (showInteractiveSweep && maxLiftPx > 0.01f && elapsedMs >= 0L) {
                    LyricsMotionMath.syllableLiftProgress(
                        elapsedMs = elapsedMs,
                        remainingMs = remainingMs
                    )
                } else {
                    0f
                }
                val liftY = -liftProgress * maxLiftPx

                val scaleBoost = when {
                    !showInteractiveSweep || maxScaleBoost <= 0.001f || groupElapsedMs < 0L -> 1f
                    sweepProfile.usesOnsetPop -> {
                        1f + LyricsMotionMath.karaokePopImpulse(groupElapsedMs) * maxScaleBoost
                    }
                    groupElapsedMs <= groupDurationMs + 320L -> {
                        val norm = (groupElapsedMs.toFloat() / max(groupDurationMs.toFloat(), 320f)).coerceIn(0f, 1f)
                        val tailFade = if (groupElapsedMs > groupDurationMs) {
                            1f - LyricsMotionMath.smoothstep(((groupElapsedMs - groupDurationMs).toFloat() / 320f).coerceIn(0f, 1f))
                        } else {
                            1f
                        }
                        1f + LyricsMotionMath.sampleEmphasisCached(norm) * maxScaleBoost * tailFade
                    }
                    else -> 1f
                }

                val drawTop = topBreathPadPx + pw.y + liftY
                val pivotX = pw.groupCenterX
                val pivotY = topBreathPadPx + pw.groupCenterY + liftY

                // Optional subtle OUTER halo strictly for EXPRESSIVE active/decaying words (disabled on SHARP,
                // clipped to the already-swept portion on SMOOTH so unsung characters never glow prematurely).
                val canDrawGlow = tierProfile.showGlowMasks &&
                    sweepProfile.usesGlow &&
                    showInteractiveSweep &&
                    elapsedMs >= 0L &&
                    (!sweepProfile.clipsGlowToSweep || sweep > 0.01f)
                if (canDrawGlow) {
                    val glowAlpha = LyricsMotionMath.emphasisGlowOpacity(elapsedMs, wordDurationMs)
                    if (glowAlpha > 0.02f) {
                        val mask = glowCache.getOrCreateGlowMask(
                            text = pw.displayText,
                            textSizePx = textSizePx,
                            typeface = glowTypeface,
                            blurRadiusPx = glowBlurPx,
                            allowCreate = false,
                            letterSpacingEm = letterSpacingEm
                        )
                        if (mask != null && !mask.bitmap.isRecycled) {
                            withTransform({
                                if (scaleBoost != 1f) {
                                    scale(scaleX = scaleBoost, scaleY = scaleBoost, pivot = Offset(pivotX, pivotY))
                                }
                            }) {
                                drawIntoCanvas { canvas ->
                                    glowPaint.colorFilter = glowColorFilter
                                    glowPaint.alpha = (glowAlpha * glowMaxAlpha).toInt().coerceIn(0, 255)
                                    val w = mask.bitmap.width / mask.scale
                                    val h = mask.bitmap.height / mask.scale
                                    val left = pw.x - mask.padPx
                                    val top = drawTop + pw.baselineOffsetPx - mask.baselineFromTopPx
                                    dstRect.set(left, top, left + w, top + h)
                                    if (sweepProfile.clipsGlowToSweep && sweep < 0.999f) {
                                        val native = canvas.nativeCanvas
                                        val saved = native.save()
                                        val clipLeft = LyricsMotionMath.wordSweepGlowClipLeft(
                                            wordX = pw.x,
                                            wordWidthPx = pw.widthPx,
                                            sweep = sweep,
                                            padPx = mask.padPx,
                                            isRtl = pw.isRtl
                                        )
                                        val clipRight = LyricsMotionMath.wordSweepGlowClipRight(
                                            wordX = pw.x,
                                            wordWidthPx = pw.widthPx,
                                            sweep = sweep,
                                            padPx = mask.padPx,
                                            isRtl = pw.isRtl
                                        )
                                        native.clipRect(clipLeft, top, clipRight, top + h)
                                        native.drawBitmap(mask.bitmap, null, dstRect, glowPaint)
                                        native.restoreToCount(saved)
                                    } else {
                                        canvas.nativeCanvas.drawBitmap(mask.bitmap, null, dstRect, glowPaint)
                                    }
                                }
                            }
                        }
                    }
                }

                // Draw text token with constant weight — zero horizontal reflow.
                when {
                    !isCurrentLine || isBrowsing || sweep <= 0.001f -> {
                        withTransform({
                            if (scaleBoost != 1f) {
                                scale(scaleX = scaleBoost, scaleY = scaleBoost, pivot = Offset(pivotX, pivotY))
                            }
                        }) {
                            drawText(
                                textLayoutResult = pw.layoutResult,
                                color = baseDim,
                                topLeft = Offset(pw.x, drawTop)
                            )
                        }
                    }
                    !tierProfile.enableWordSweepGradient || !sweepProfile.usesGradientSweep || sweep >= 0.999f -> {
                        withTransform({
                            if (scaleBoost != 1f) {
                                scale(scaleX = scaleBoost, scaleY = scaleBoost, pivot = Offset(pivotX, pivotY))
                            }
                        }) {
                            drawText(
                                textLayoutResult = pw.layoutResult,
                                color = effectiveLit,
                                topLeft = Offset(pw.x, drawTop),
                                alpha = 1f
                            )
                        }
                    }
                    else -> {
                        val spec = LyricsMotionMath.wordSweepGradientSpec(
                            widthPx = pw.widthPx,
                            sweep = sweep,
                            style = wordSweepStyle,
                            minSmoothFeatherPx = minSmoothFeatherPx,
                            maxSmoothFeatherPx = maxSmoothFeatherPx,
                            sharpFeatherPx = sharpFeatherPx,
                            isRtl = pw.isRtl
                        )
                        val showSheen = tierProfile.showSweepSheen && wordSweepStyle == WordSweepStyle.SMOOTH
                        val brush = if (showSheen) {
                            Brush.horizontalGradient(
                                colorStops = arrayOf(
                                    0f to effectiveLit,
                                    0.35f to sheenColor,
                                    1f to baseDim
                                ),
                                startX = spec.startX,
                                endX = spec.endX
                            )
                        } else {
                            Brush.horizontalGradient(
                                colorStops = arrayOf(
                                    0f to effectiveLit,
                                    1f to baseDim
                                ),
                                startX = spec.startX,
                                endX = spec.endX
                            )
                        }
                        // Explicit alpha = 1f is critical: Compose's drawText(brush) defaults to
                        // Float.NaN, which leaves AndroidTextPaint.alpha stuck at baseDim.alpha!
                        // Translate explicitly so brush coordinates [0..widthPx] align with glyph local space.
                        withTransform({
                            if (scaleBoost != 1f) {
                                scale(scaleX = scaleBoost, scaleY = scaleBoost, pivot = Offset(pivotX, pivotY))
                            }
                            translate(left = pw.x, top = drawTop)
                        }) {
                            drawText(
                                textLayoutResult = pw.layoutResult,
                                brush = brush,
                                topLeft = Offset.Zero,
                                alpha = 1f
                            )
                        }
                    }
                }
            }
        }
    }
}

@Immutable
private data class WrappedWordLayout(
    val placedWords: List<PlacedWord>,
    val totalHeightPx: Float
)

@Immutable
private data class PlacedWord(
    val displayText: String,
    val layoutResult: TextLayoutResult,
    val x: Float,
    val y: Float,
    val widthPx: Float,
    val heightPx: Float,
    val baselineOffsetPx: Float,
    val startMs: Long,
    val endMs: Long,
    val groupCenterX: Float,
    val groupCenterY: Float,
    val groupStartMs: Long,
    val groupEndMs: Long,
    val isRtl: Boolean
)

private data class MeasuredToken(
    val word: SyncedWord,
    val displayText: String,
    val layoutResult: TextLayoutResult,
    val widthPx: Float,
    val heightPx: Float,
    val baselineOffsetPx: Float,
    val hasTrailingSpace: Boolean,
    val startMs: Long,
    val endMs: Long,
    val isRtl: Boolean
)

private fun buildWrappedWordLayout(
    words: List<SyncedWord>,
    lineStartMs: Long,
    lineEndMs: Long,
    textMeasurer: TextMeasurer,
    textStyle: TextStyle,
    maxWidthPx: Float,
    alignCentered: Boolean,
    alignEnd: Boolean,
    lineHeightFallbackPx: Float
): WrappedWordLayout {
    if (words.isEmpty()) return WrappedWordLayout(emptyList(), lineHeightFallbackPx)

    val spaceAdvancePx = textMeasurer.measure(
        text = AnnotatedString(" "),
        style = textStyle.copy(textAlign = TextAlign.Start),
        maxLines = 1,
        softWrap = false,
        constraints = Constraints(maxWidth = Int.MAX_VALUE)
    ).size.width.toFloat().coerceAtLeast(4f)

    val measureStyle = textStyle.copy(textAlign = TextAlign.Start)

    val measuredTokens = words.mapIndexed { index, rawWord ->
        val rawTrailingSpace = rawWord.word.lastOrNull()?.isWhitespace() == true
        val visible = rawWord.word.trimEnd()
        val display = if (visible.isEmpty()) rawWord.word else visible
        val needsSpace = rawWord.endsWithSpace || rawTrailingSpace || (
            index < words.lastIndex &&
                rawWord.wordGroup < 0 &&
                !isCjkOrPunct(display.lastOrNull()) &&
                !isCjkOrPunct(words[index + 1].word.trimStart().firstOrNull())
            )
        val result = textMeasurer.measure(
            text = AnnotatedString(display),
            style = measureStyle,
            maxLines = 1,
            softWrap = false,
            constraints = Constraints(maxWidth = Int.MAX_VALUE)
        )
        val nextStart = words.getOrNull(index + 1)?.time?.toLong() ?: lineEndMs
        val startMs = rawWord.time.toLong().coerceAtLeast(lineStartMs.coerceAtMost(rawWord.time.toLong()))
        val rawEnd = rawWord.endTime?.toLong()
        val endMs = when {
            rawEnd != null && rawEnd - startMs >= 20L -> rawEnd
            nextStart > startMs -> minOf(nextStart, startMs + 800L)
            rawEnd != null && rawEnd > startMs -> rawEnd
            else -> max(startMs + 260L, lineEndMs)
        }
        val rtl = runCatching { Bidi(display, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT).isRightToLeft }.getOrDefault(false)
        MeasuredToken(
            word = rawWord,
            displayText = display,
            layoutResult = result,
            widthPx = result.size.width.toFloat().coerceAtLeast(1f),
            heightPx = result.size.height.toFloat().coerceAtLeast(lineHeightFallbackPx * 0.85f),
            baselineOffsetPx = result.firstBaseline.takeIf { it > 0f } ?: (result.size.height * 0.8f),
            hasTrailingSpace = needsSpace && index < words.lastIndex,
            startMs = startMs,
            endMs = endMs,
            isRtl = rtl
        )
    }

    // Group consecutive multi-syllable fragments sharing the same non-negative wordGroup
    // so line wrapping keeps whole visual words together.
    val units = mutableListOf<List<MeasuredToken>>()
    var cursor = 0
    while (cursor < measuredTokens.size) {
        val token = measuredTokens[cursor]
        val groupId = token.word.wordGroup
        if (groupId >= 0) {
            val group = mutableListOf(token)
            var next = cursor + 1
            while (next < measuredTokens.size && measuredTokens[next].word.wordGroup == groupId) {
                group.add(measuredTokens[next])
                next++
            }
            units.add(group)
            cursor = next
        } else {
            units.add(listOf(token))
            cursor++
        }
    }

    // Greedy row wrapping respecting unit integrity.
    data class RowEntry(val tokens: List<MeasuredToken>, val widthPx: Float, val heightPx: Float)

    val rows = mutableListOf<RowEntry>()
    var currentRowTokens = mutableListOf<MeasuredToken>()
    var currentRowWidth = 0f
    var currentRowHeight = 0f

    for (unit in units) {
        var unitWidth = 0f
        var unitHeight = 0f
        unit.forEachIndexed { idx, tok ->
            unitWidth += tok.widthPx
            if (tok.hasTrailingSpace && idx < unit.lastIndex) {
                unitWidth += spaceAdvancePx
            }
            unitHeight = max(unitHeight, tok.heightPx)
        }
        val trailingAfterUnit = if (unit.last().hasTrailingSpace) spaceAdvancePx else 0f
        val gapBefore = if (currentRowTokens.isNotEmpty() && currentRowTokens.last().hasTrailingSpace) spaceAdvancePx else 0f

        if (currentRowTokens.isNotEmpty() && currentRowWidth + gapBefore + unitWidth > maxWidthPx) {
            rows.add(RowEntry(currentRowTokens, currentRowWidth, currentRowHeight))
            currentRowTokens = mutableListOf()
            currentRowWidth = 0f
            currentRowHeight = 0f
        }
        if (currentRowTokens.isNotEmpty()) {
            currentRowWidth += gapBefore
        }
        currentRowTokens.addAll(unit)
        currentRowWidth += unitWidth
        currentRowHeight = max(currentRowHeight, unitHeight)
        // Only account for trailing space visually if another token fits on the same row.
        if (trailingAfterUnit > 0f) {
            // Kept via last().hasTrailingSpace check for the next unit.
        }
    }
    if (currentRowTokens.isNotEmpty()) {
        rows.add(RowEntry(currentRowTokens, currentRowWidth, currentRowHeight))
    }

    val rowGapPx = (lineHeightFallbackPx * 0.14f).coerceIn(2f, 12f)
    val placedRaw = mutableListOf<Pair<Int, PlacedWord>>()
    var y = 0f

    for (row in rows) {
        val startX = when {
            alignCentered -> ((maxWidthPx - row.widthPx) / 2f).coerceAtLeast(0f)
            alignEnd -> (maxWidthPx - row.widthPx).coerceAtLeast(0f)
            else -> 0f
        }
        var x = startX
        row.tokens.forEachIndexed { idx, tok ->
            val groupId = tok.word.wordGroup
            val pw = PlacedWord(
                displayText = tok.displayText,
                layoutResult = tok.layoutResult,
                x = x,
                y = y,
                widthPx = tok.widthPx,
                heightPx = tok.heightPx,
                baselineOffsetPx = tok.baselineOffsetPx,
                startMs = tok.startMs,
                endMs = tok.endMs,
                groupCenterX = x + tok.widthPx / 2f,
                groupCenterY = y + tok.heightPx / 2f,
                groupStartMs = tok.startMs,
                groupEndMs = tok.endMs,
                isRtl = tok.isRtl
            )
            placedRaw.add(groupId to pw)
            x += tok.widthPx
            if (tok.hasTrailingSpace && idx < row.tokens.lastIndex) {
                x += spaceAdvancePx
            }
        }
        y += row.heightPx + rowGapPx
    }

    // Backfill shared wordGroup bounds so multi-syllable fragments scale/pulse as one visual word.
    val groupedById = placedRaw.filter { it.first >= 0 }.groupBy({ it.first }, { it.second })
    val finalPlaced = placedRaw.map { (groupId, pw) ->
        if (groupId < 0) return@map pw
        val members = groupedById[groupId] ?: return@map pw
        val minX = members.minOf { it.x }
        val maxX = members.maxOf { it.x + it.widthPx }
        val minY = members.minOf { it.y }
        val maxY = members.maxOf { it.y + it.heightPx }
        val gStart = members.minOf { it.startMs }
        val gEnd = members.maxOf { it.endMs }
        pw.copy(
            groupCenterX = (minX + maxX) / 2f,
            groupCenterY = (minY + maxY) / 2f,
            groupStartMs = gStart,
            groupEndMs = gEnd
        )
    }

    val totalHeight = if (rows.isEmpty()) lineHeightFallbackPx else ceil((y - rowGapPx).coerceAtLeast(lineHeightFallbackPx))
    return WrappedWordLayout(
        placedWords = finalPlaced,
        totalHeightPx = totalHeight
    )
}

private fun isCjkOrPunct(ch: Char?): Boolean {
    if (ch == null) return false
    val block = Character.UnicodeBlock.of(ch)
    return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
        block == Character.UnicodeBlock.HIRAGANA ||
        block == Character.UnicodeBlock.KATAKANA ||
        block == Character.UnicodeBlock.HANGUL_SYLLABLES ||
        block == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION ||
        block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS
}
