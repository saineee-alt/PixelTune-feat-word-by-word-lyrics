package com.saine.pixeltune.presentation.components.lyrics

import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.saine.pixeltune.data.model.InstrumentalInterludeStyle
import com.saine.pixeltune.data.model.LyricsDisplaySettings
import com.saine.pixeltune.data.model.LyricsVisualTier
import com.saine.pixeltune.data.model.SyncedLine
import com.saine.pixeltune.presentation.components.resolveLineEndTimeMs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Display row sealed model combining timed lyric lines and synthesized/explicit
 * instrumental break rows so interlude indicators appear seamlessly without mutating
 * the underlying [SyncedLine] list.
 */
private sealed interface LyricsDisplayRow {
    val key: String
    val startMs: Long
    val endMs: Long

    data class Vocal(
        val lineIndex: Int,
        val line: SyncedLine,
        val nextLineStartMs: Int,
        override val key: String,
        override val startMs: Long,
        override val endMs: Long
    ) : LyricsDisplayRow

    data class Interlude(
        override val key: String,
        override val startMs: Long,
        override val endMs: Long,
        val isCentered: Boolean,
        val alignEnd: Boolean
    ) : LyricsDisplayRow
}

/**
 * Apple Music-style wave-scrolling synced lyrics list with:
 * - Active line anchored around 34% from viewport top
 * - Staggered wave `translationY` cascade (`LyricsMotionMath.scrollStaggerDelayMs`)
 * - API 31+ `RenderEffect` depth-of-field blur (0 / 1.5 / 3.0 / 4.5 dp), instantly cleared while browsing
 * - Seamless transparent top/bottom edge fade mask (`BlendMode.DstIn`) over swirling artwork
 * - Selectable [InstrumentalInterludeStyle] (`DOTS`, `BUBBLES`, `NONE`)
 * - Floating `"Resume Sync"` pill when user scrolls manually
 */
@Composable
fun WaveLyricsList(
    songKey: String,
    lines: List<SyncedLine>,
    listState: LazyListState,
    framePositionState: State<Long>,
    positionFlow: Flow<Long>,
    settings: LyricsDisplaySettings,
    effectiveTier: LyricsVisualTier,
    textStyle: TextStyle,
    litColor: Color,
    dimColor: Color,
    accentColor: Color,
    onAccentColor: Color,
    onLineClick: (SyncedLine) -> Unit,
    onInteraction: () -> Unit,
    modifier: Modifier = Modifier,
    bottomOverlayPadding: Dp = 0.dp,
    footer: LazyListScope.() -> Unit = {}
) {
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val coroutineScope = rememberCoroutineScope()
    val glowCache = remember { LyricsGlyphMaskCache() }

    DisposableEffect(songKey) {
        onDispose { glowCache.recycleAll() }
    }

    val rows = remember(lines, settings.interludeStyle) {
        buildDisplayRows(lines, settings.interludeStyle)
    }
    val gapIndices = remember(rows) {
        rows.mapIndexedNotNull { index, row -> if (row is LyricsDisplayRow.Interlude) index else null }.toSet()
    }

    // Read frame clock ONLY inside derivedStateOf returning an Int so the list scope
    // recomposes strictly when the active lyric row changes (not per frame).
    val activeRowIndex by remember(rows) {
        derivedStateOf {
            if (rows.isEmpty()) return@derivedStateOf -1
            val pos = framePositionState.value
            val exact = rows.indexOfLast { pos >= it.startMs && pos < it.endMs }
            if (exact >= 0) exact else {
                // Keep the last vocal highlighted during short pauses between lines.
                rows.indexOfLast { pos >= it.startMs }
            }
        }
    }

    var isUserBrowsing by remember { mutableStateOf(false) }
    var lastUserScrollAtMs by remember { mutableStateOf(0L) }
    var waveDirection by remember { mutableIntStateOf(1) }
    val waveProgress = remember { Animatable(1f) }
    var previousActiveIndex by remember { mutableIntStateOf(-1) }

    val nestedScrollConnection = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(
                available: androidx.compose.ui.geometry.Offset,
                source: NestedScrollSource
            ): androidx.compose.ui.geometry.Offset {
                if (source == NestedScrollSource.UserInput && abs(available.y) > 0.5f) {
                    isUserBrowsing = true
                    lastUserScrollAtMs = System.currentTimeMillis()
                    onInteraction()
                }
                return androidx.compose.ui.geometry.Offset.Zero
            }
        }
    }

    // Auto-resume sync after 5 s of scroll inactivity.
    LaunchedEffect(isUserBrowsing, lastUserScrollAtMs) {
        if (!isUserBrowsing) return@LaunchedEffect
        val waitMs = AUTO_RESUME_SCROLL_MS - (System.currentTimeMillis() - lastUserScrollAtMs)
        if (waitMs > 0L) delay(waitMs)
        if (!listState.isScrollInProgress) {
            isUserBrowsing = false
        }
    }

    val tierProfile = remember(effectiveTier) { LyricsMotionMath.tierVisualProfile(effectiveTier) }

    // Cache quantized API 31+ RenderEffect blur instances (EXPRESSIVE only when enabled).
    val blurEffects = remember(density, settings.blurEffectEnabled, tierProfile.showDepthBlur, tierProfile.maxDepthBlurDp) {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            settings.blurEffectEnabled &&
            tierProfile.showDepthBlur
        ) {
            (0..3).map { dist ->
                val radiusDp = LyricsMotionMath.depthBlurRadiusDp(dist, maxBlurDp = tierProfile.maxDepthBlurDp)
                if (radiusDp <= 0.1f) null
                else {
                    val radiusPx = with(density) { radiusDp.dp.toPx() }.coerceAtLeast(0.5f)
                    RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.DECAL).asComposeRenderEffect()
                }
            }
        } else {
            emptyList()
        }
    }

    val nextVocalRowIndex = remember(rows, activeRowIndex) {
        if (activeRowIndex < 0) -1
        else ((activeRowIndex + 1)..rows.lastIndex).firstOrNull { rows[it] is LyricsDisplayRow.Vocal } ?: -1
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val viewportHeightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
        val bottomOverlayPx = with(density) { bottomOverlayPadding.toPx() }.coerceIn(0f, viewportHeightPx * 0.65f)
        val visibleHeightPx = (viewportHeightPx - bottomOverlayPx).coerceAtLeast(1f)
        val anchorFromTopPx = visibleHeightPx * 0.34f
        val topPadding = with(density) { (visibleHeightPx * 0.24f).toDp() }
        val bottomPadding = with(density) { (visibleHeightPx * 0.58f + bottomOverlayPx).toDp() }

        // Auto-scroll active line smoothly to ~34% from viewport top and trigger wave cascade.
        LaunchedEffect(activeRowIndex, rows.size, isUserBrowsing, visibleHeightPx, tierProfile) {
            if (isUserBrowsing || activeRowIndex !in rows.indices) return@LaunchedEffect
            if (listState.isScrollInProgress) return@LaunchedEffect

            if (previousActiveIndex != -1 && previousActiveIndex != activeRowIndex) {
                waveDirection = if (activeRowIndex > previousActiveIndex) 1 else -1
                if (tierProfile.enableWaveScroll) {
                    launch {
                        waveProgress.snapTo(0f)
                        waveProgress.animateTo(
                            targetValue = 1f,
                            animationSpec = spring(
                                dampingRatio = tierProfile.waveSpringDamping,
                                stiffness = tierProfile.waveSpringStiffness
                            )
                        )
                    }
                }
            }
            previousActiveIndex = activeRowIndex

            val itemInfo = listState.layoutInfo.visibleItemsInfo.find { it.index == activeRowIndex }
            val desiredOffset = if (itemInfo != null) {
                -(anchorFromTopPx - itemInfo.size / 2f).roundToInt()
            } else {
                -(anchorFromTopPx * 0.85f).roundToInt()
            }

            if (!tierProfile.enableWaveScroll) {
                listState.scrollToItem(activeRowIndex, desiredOffset)
            } else {
                listState.animateScrollToItem(activeRowIndex, desiredOffset)
            }
        }

        val fadeLeadPx = with(density) { 28.dp.toPx() }
        val fadeStops = remember(viewportHeightPx.roundToInt(), bottomOverlayPx.roundToInt(), fadeLeadPx.roundToInt()) {
            LyricsMotionMath.lyricsEdgeFadeStops(
                viewportHeightPx = viewportHeightPx,
                bottomOverlayPx = bottomOverlayPx,
                fadeLeadPx = fadeLeadPx
            )
        }
        val edgeFadeBrush = remember(fadeStops) {
            Brush.verticalGradient(
                0f to Color.Transparent,
                fadeStops.topFadeEnd to Color.Black,
                fadeStops.bottomFadeStart to Color.Black,
                fadeStops.bottomFadeEnd to Color.Transparent
            )
        }

        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(
                top = topPadding,
                bottom = bottomPadding,
                start = 24.dp,
                end = 24.dp
            ),
            modifier = Modifier
                .fillMaxSize()
                .nestedScroll(nestedScrollConnection)
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                .drawWithContent {
                    drawContent()
                    drawRect(brush = edgeFadeBrush, blendMode = BlendMode.DstIn)
                }
        ) {
            itemsIndexed(
                items = rows,
                key = { _, row -> row.key }
            ) { index, row ->
                val distance = if (activeRowIndex >= 0) abs(index - activeRowIndex) else 3
                val isCurrent = index == activeRowIndex
                val isPast = activeRowIndex >= 0 && index < activeRowIndex

                val targetScale = when {
                    isUserBrowsing -> 1f
                    distance == 0 -> tierProfile.activeScale
                    distance == 1 -> tierProfile.adjacentScale
                    distance == 2 -> tierProfile.nearScale
                    else -> tierProfile.farScale
                }
                val targetAlpha = when {
                    isUserBrowsing -> if (isCurrent) 0.96f else BROWSING_LINE_ALPHA
                    distance == 0 -> tierProfile.activeAlpha
                    distance == 1 -> tierProfile.adjacentAlpha
                    distance == 2 -> tierProfile.nearAlpha
                    else -> tierProfile.farAlpha
                }

                val scale by animateFloatAsState(
                    targetValue = targetScale,
                    animationSpec = if (!tierProfile.enableWaveScroll) {
                        tween(120)
                    } else {
                        spring(
                            dampingRatio = tierProfile.waveSpringDamping,
                            stiffness = tierProfile.waveSpringStiffness
                        )
                    },
                    label = "waveRowScale"
                )
                val rowAlpha by animateFloatAsState(
                    targetValue = targetAlpha,
                    animationSpec = tween(durationMillis = if (isUserBrowsing) 140 else 260, easing = FastOutSlowInEasing),
                    label = "waveRowAlpha"
                )

                val staggerDelayMs = remember(index, activeRowIndex, gapIndices, tierProfile.staggerStepDelayMs) {
                    LyricsMotionMath.scrollStaggerDelayMs(
                        rowIndex = index,
                        activeIndex = activeRowIndex,
                        gapRowIndices = gapIndices,
                        stepDelayMs = tierProfile.staggerStepDelayMs
                    )
                }
                val blurEffect = if (!isUserBrowsing && blurEffects.isNotEmpty()) {
                    blurEffects[distance.coerceIn(0, blurEffects.lastIndex)]
                } else {
                    null
                }

                val waveDisplacementPx = with(density) { tierProfile.waveDisplacementDp.dp.toPx() }
                val pivotX = when (row) {
                    is LyricsDisplayRow.Vocal -> when {
                        settings.showDuetAlignment && row.line.isCentered -> 0.5f
                        settings.showDuetAlignment && row.line.isDuet -> 1f
                        else -> 0f
                    }
                    is LyricsDisplayRow.Interlude -> if (row.isCentered) 0.5f else if (row.alignEnd) 1f else 0f
                }

                val rowModifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        alpha = rowAlpha
                        transformOrigin = TransformOrigin(pivotX, 0.5f)
                        clip = false
                        if (tierProfile.enableWaveScroll && !isUserBrowsing) {
                            val delayFrac = (staggerDelayMs.toFloat() / 520f).coerceIn(0f, 0.65f)
                            val localP = ((waveProgress.value - delayFrac) / (1f - delayFrac).coerceAtLeast(0.15f))
                                .coerceIn(0f, 1f)
                            val eased = LyricsMotionMath.smoothstep(localP)
                            translationY = (1f - eased) * waveDisplacementPx * waveDirection
                        } else {
                            translationY = 0f
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            renderEffect = blurEffect
                        }
                    }

                when (row) {
                    is LyricsDisplayRow.Vocal -> {
                        WordSweepLineRenderer(
                            line = row.line,
                            nextLineStartMs = row.nextLineStartMs,
                            positionProvider = { framePositionState.value },
                            isCurrentLine = isCurrent,
                            isPastLine = isPast,
                            effectiveTier = effectiveTier,
                            wordSweepStyle = settings.wordSweepStyle,
                            showTranslation = settings.showTranslation,
                            showRomanization = settings.showRomanization,
                            showDuetAlignment = settings.showDuetAlignment,
                            isBrowsing = isUserBrowsing,
                            textStyle = textStyle,
                            litColor = litColor,
                            dimColor = dimColor,
                            glowCache = glowCache,
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                isUserBrowsing = false
                                onLineClick(row.line)
                            },
                            modifier = rowModifier.testTag("synced_line_${row.line.time}"),
                            shouldPrewarmGlow = isCurrent || index == nextVocalRowIndex
                        )
                    }
                    is LyricsDisplayRow.Interlude -> {
                        InstrumentalInterludeRow(
                            style = settings.interludeStyle,
                            gapStartMs = row.startMs,
                            gapEndMs = row.endMs,
                            positionProvider = { framePositionState.value },
                            positionFlow = positionFlow,
                            color = litColor.copy(alpha = 0.85f),
                            isCentered = row.isCentered,
                            alignEnd = row.alignEnd,
                            modifier = rowModifier
                        )
                    }
                }
            }
            footer()
        }

        val resumePillBottomPadding by animateDpAsState(
            targetValue = bottomOverlayPadding + 18.dp,
            animationSpec = tween(durationMillis = 200),
            label = "resumePillBottomPadding"
        )

        // Floating "Resume Sync" pill when user scrolls away from active line.
        AnimatedVisibility(
            visible = isUserBrowsing && activeRowIndex in rows.indices,
            enter = fadeIn(tween(180)) + slideInVertically { it / 2 },
            exit = fadeOut(tween(150)) + slideOutVertically { it / 2 },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = resumePillBottomPadding)
        ) {
            Surface(
                shape = CircleShape,
                color = accentColor,
                contentColor = onAccentColor,
                shadowElevation = 6.dp,
                modifier = Modifier.clickable {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    isUserBrowsing = false
                    if (activeRowIndex in rows.indices) {
                        coroutineScope.launch {
                            listState.animateScrollToItem(
                                index = activeRowIndex,
                                scrollOffset = -(anchorFromTopPx * 0.85f).roundToInt()
                            )
                        }
                    }
                }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "Resume Sync",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
                    )
                }
            }
        }
    }
}

private fun buildDisplayRows(
    lines: List<SyncedLine>,
    interludeStyle: InstrumentalInterludeStyle
): List<LyricsDisplayRow> {
    if (lines.isEmpty()) return emptyList()
    val result = mutableListOf<LyricsDisplayRow>()

    // Synthesize an intro interlude row when vocals start well after 0:00.
    val firstStart = lines.first().time.toLong()
    if (interludeStyle != InstrumentalInterludeStyle.NONE && firstStart >= 2600L) {
        result.add(
            LyricsDisplayRow.Interlude(
                key = "intro_0_$firstStart",
                startMs = 0L,
                endMs = firstStart,
                isCentered = lines.first().isCentered,
                alignEnd = lines.first().isDuet
            )
        )
    }

    lines.forEachIndexed { index, line ->
        val nextStart = lines.getOrNull(index + 1)?.time ?: Int.MAX_VALUE
        val endMs = resolveLineEndTimeMs(line, nextStart)

        if (line.line.isBlank()) {
            if (interludeStyle != InstrumentalInterludeStyle.NONE) {
                result.add(
                    LyricsDisplayRow.Interlude(
                        key = "gap_${line.time}_$index",
                        startMs = line.time.toLong(),
                        endMs = nextStart.toLong(),
                        isCentered = line.isCentered,
                        alignEnd = line.isDuet
                    )
                )
            }
        } else {
            val vocalEndMs = line.effectiveEndTimeMs()?.toLong()?.coerceAtLeast(line.time.toLong() + 200L) ?: endMs
            result.add(
                LyricsDisplayRow.Vocal(
                    lineIndex = index,
                    line = line,
                    nextLineStartMs = nextStart,
                    key = "${line.time}_$index",
                    startMs = line.time.toLong(),
                    endMs = minOf(maxOf(vocalEndMs, endMs), nextStart.toLong().takeIf { it > line.time } ?: endMs)
                )
            )

            // Automatically synthesize an instrumental break indicator between distant vocal lines.
            if (interludeStyle != InstrumentalInterludeStyle.NONE && index < lines.lastIndex) {
                val nextLine = lines[index + 1]
                val explicitGapNext = nextLine.line.isBlank()
                val gapMs = nextLine.time.toLong() - vocalEndMs
                if (!explicitGapNext && gapMs >= LyricsMotionMath.MIN_INTERLUDE_GAP_MS) {
                    result.add(
                        LyricsDisplayRow.Interlude(
                            key = "auto_gap_${vocalEndMs}_${nextLine.time}",
                            startMs = vocalEndMs,
                            endMs = nextLine.time.toLong(),
                            isCentered = nextLine.isCentered,
                            alignEnd = nextLine.isDuet
                        )
                    )
                }
            }
        }
    }

    return result
}

private const val BROWSING_LINE_ALPHA = 0.60f
private const val AUTO_RESUME_SCROLL_MS = 5000L
