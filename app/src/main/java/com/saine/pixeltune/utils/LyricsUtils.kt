package com.saine.pixeltune.utils

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.ClickableText
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.material3.Text
import androidx.compose.ui.unit.dp
import com.saine.pixeltune.data.lyrics.parser.KrcParser
import com.saine.pixeltune.data.lyrics.parser.LyricsFileYamlParser
import com.saine.pixeltune.data.lyrics.parser.TtmlParser
import com.saine.pixeltune.data.model.Lyrics
import com.saine.pixeltune.data.model.LyricsAttribution
import com.saine.pixeltune.data.model.SyncLevel
import com.saine.pixeltune.data.model.SyncedLine
import com.saine.pixeltune.data.model.SyncedWord
import kotlinx.coroutines.flow.Flow
import java.util.regex.Pattern
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin

object LyricsUtils {

    private val LRC_LINE_REGEX = Pattern.compile("^\\[(\\d{2}):(\\d{2})\\.(\\d{2,3})](.*)$")
    private val LRC_WORD_REGEX = Pattern.compile("<(\\d{2}):(\\d{2})\\.(\\d{2,3})>([^<]*)")
    private val LRC_WORD_TAG_REGEX = Regex("<\\d{2}:\\d{2}\\.\\d{2,3}>")
    private val LRC_WORD_SPLIT_REGEX = Regex("(?=<\\d{2}:\\d{2}\\.\\d{2,3}>)")
    private val LRC_TIMESTAMP_TAG_REGEX = Regex("\\[\\d{1,2}:\\d{2}(?:\\.\\d{1,3})?]")
    private val LRC_OFFSET_TAG_REGEX = Regex("^\\[offset:(-?\\d+)]$", RegexOption.IGNORE_CASE)
    private val LRC_BG_TAG_REGEX = Regex("^\\[bg:(.*)]$", RegexOption.IGNORE_CASE)
    private val LRC_AGENT_PREFIX_REGEX = Regex("^(v\\d+):\\s*", RegexOption.IGNORE_CASE)

    /**
     * Auto-detects and parses TTML (Apple Music), Lyricsfile YAML (LRCLIB), KRC (KuGou),
     * Enhanced LRC (word-by-word `<mm:ss.xx>`), standard LRC, or plain text.
     */
    fun parseLyrics(
        lyricsText: String?,
        attribution: LyricsAttribution? = null
    ): Lyrics {
        if (lyricsText.isNullOrEmpty()) {
            return Lyrics(plain = emptyList(), synced = emptyList(), attribution = attribution)
        }

        val probe = lyricsText.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (TtmlParser.looksLikeTtml(probe)) {
            TtmlParser.parse(probe, attribution)?.let { return it }
        }
        if (LyricsFileYamlParser.looksLikeLyricsFile(probe)) {
            LyricsFileYamlParser.parse(probe, attribution)?.let { return it }
        }
        if (KrcParser.looksLikeKrc(probe)) {
            KrcParser.parse(probe, attribution)?.let { return it }
        }

        val syncedLines = mutableListOf<SyncedLine>()
        val plainLines = mutableListOf<String>()
        var isSynced = false
        var fileOffsetMs = 0
        val agentsSeen = LinkedHashSet<String>()

        lyricsText.lines().forEach { rawLine ->
            val trimmedRaw = rawLine.trimStart('\uFEFF', ' ', '\t').trimEnd('\r', '\n')
            if (trimmedRaw.isEmpty()) return@forEach

            LRC_OFFSET_TAG_REGEX.matchEntire(trimmedRaw)?.let { m ->
                fileOffsetMs = m.groupValues[1].toIntOrNull() ?: 0
                return@forEach
            }

            // Support `[bg:...]` accompaniment lines from Enhanced LRC conventions.
            LRC_BG_TAG_REGEX.matchEntire(trimmedRaw)?.let { m ->
                val bgBody = m.groupValues[1].trim()
                if (bgBody.isNotEmpty() && syncedLines.isNotEmpty()) {
                    val parent = syncedLines.last()
                    val parsedBgWords = parseEnhancedWords(bgBody, parent.time)
                    val bgText = LRC_WORD_TAG_REGEX.replace(bgBody, "").trim()
                    if (bgText.isNotEmpty()) {
                        isSynced = true
                        syncedLines.add(
                            SyncedLine(
                                time = parsedBgWords.firstOrNull()?.time ?: parent.time,
                                endTime = parsedBgWords.lastOrNull()?.endTime ?: parent.endTime,
                                line = bgText,
                                words = parsedBgWords.takeIf { it.isNotEmpty() },
                                agentId = parent.agentId,
                                isBackground = true,
                                isDuet = parent.isDuet
                            )
                        )
                        return@forEach
                    }
                }
            }

            val line = sanitizeLrcLine(rawLine)
            if (line.isEmpty()) return@forEach

            val lineMatcher = LRC_LINE_REGEX.matcher(line)
            if (lineMatcher.matches()) {
                isSynced = true
                val minutes = lineMatcher.group(1)?.toLong() ?: 0
                val seconds = lineMatcher.group(2)?.toLong() ?: 0
                val fraction = lineMatcher.group(3)?.toLong() ?: 0
                val textWithTags = stripFormatCharacters(lineMatcher.group(4)?.trim() ?: "")
                val strippedLine = stripLrcTimestamps(textWithTags)

                val agentMatch = LRC_AGENT_PREFIX_REGEX.find(strippedLine)
                val agentId = agentMatch?.groupValues?.get(1)?.lowercase()
                if (agentId != null && agentId != "v1000" && agentId != "v2000") {
                    agentsSeen.add(agentId)
                }
                val text = if (agentMatch != null) strippedLine.removeRange(agentMatch.range) else strippedLine

                val millis = if (lineMatcher.group(3)?.length == 2) fraction * 10 else fraction
                val lineTimestamp = (minutes * 60 * 1000 + seconds * 1000 + millis).toInt()

                val inlineBgMatch = LRC_BG_TAG_REGEX.matchEntire(text.trim())
                if (inlineBgMatch != null) {
                    val bgBody = inlineBgMatch.groupValues[1].trim()
                    val parsedBgWords = parseEnhancedWords(bgBody, lineTimestamp)
                    val bgText = LRC_WORD_TAG_REGEX.replace(bgBody, "").trim()
                    if (bgText.isNotEmpty()) {
                        syncedLines.add(
                            SyncedLine(
                                time = parsedBgWords.firstOrNull()?.time ?: lineTimestamp,
                                endTime = parsedBgWords.lastOrNull()?.endTime,
                                line = bgText,
                                words = parsedBgWords.takeIf { it.isNotEmpty() },
                                agentId = agentId ?: syncedLines.lastOrNull()?.agentId,
                                isBackground = true
                            )
                        )
                    }
                    return@forEach
                }

                // Enhanced word-by-word parsing
                if (text.contains(LRC_WORD_TAG_REGEX)) {
                    val words = parseEnhancedWords(text, lineTimestamp)
                    val displayText = LRC_WORD_TAG_REGEX.replace(text, "")

                    if (words.isNotEmpty()) {
                        syncedLines.add(
                            SyncedLine(
                                time = lineTimestamp,
                                line = displayText,
                                words = words,
                                agentId = agentId
                            )
                        )
                    } else {
                        syncedLines.add(SyncedLine(lineTimestamp, displayText, agentId = agentId))
                    }
                } else {
                    syncedLines.add(SyncedLine(lineTimestamp, text, agentId = agentId))
                }
            } else {
                val stripped = stripLrcTimestamps(stripFormatCharacters(line))
                if (isSynced && syncedLines.isNotEmpty()) {
                    val last = syncedLines.removeAt(syncedLines.lastIndex)
                    val mergedLineText = if (last.line.isEmpty()) {
                        stripped
                    } else {
                        last.line + "\n" + stripped
                    }
                    val merged = last.copy(line = mergedLineText)
                    syncedLines.add(merged)
                } else {
                    plainLines.add(stripped)
                }
            }
        }

        return if (isSynced && syncedLines.isNotEmpty()) {
            val sortedSyncedLines = syncedLines
                .sortedWith(compareBy({ it.time }, { it.isBackground }))
                .let { populateDerivedEndTimesAndDuets(it, agentsSeen) }
            val plainVersion = sortedSyncedLines.filterNot { it.isBackground }.map { it.line }
            val hasTrueWords = sortedSyncedLines.any { it.hasTrueWordTimings() }
            Lyrics(
                synced = sortedSyncedLines,
                plain = plainVersion,
                syncLevel = if (hasTrueWords) SyncLevel.WORD else SyncLevel.LINE,
                attribution = attribution,
                offsetMs = fileOffsetMs
            )
        } else {
            Lyrics(
                plain = plainLines,
                syncLevel = SyncLevel.PLAIN,
                attribution = attribution,
                offsetMs = fileOffsetMs
            )
        }
    }

    private fun parseEnhancedWords(text: String, lineTimestamp: Int): List<SyncedWord> {
        val words = mutableListOf<SyncedWord>()
        val parts = text.split(LRC_WORD_SPLIT_REGEX)

        for (part in parts) {
            if (part.isEmpty()) continue
            val wordMatcher = LRC_WORD_REGEX.matcher(part)
            if (wordMatcher.find()) {
                val wordMinutes = wordMatcher.group(1)?.toLong() ?: 0
                val wordSeconds = wordMatcher.group(2)?.toLong() ?: 0
                val wordFraction = wordMatcher.group(3)?.toLong() ?: 0
                val wordText = stripFormatCharacters(wordMatcher.group(4) ?: "")
                val timedWordText = wordText
                    .substringBefore('\n')
                    .substringBefore('\r')
                    .substringBefore("\\n")
                    .substringBefore("\\r")
                val wordMillis = if (wordMatcher.group(3)?.length == 2) wordFraction * 10 else wordFraction
                val wordTimestamp = (wordMinutes * 60 * 1000 + wordSeconds * 1000 + wordMillis).toInt()
                if (timedWordText.isNotEmpty()) {
                    words.add(
                        SyncedWord(
                            time = wordTimestamp,
                            word = timedWordText,
                            endsWithSpace = timedWordText.endsWith(" ") || timedWordText.endsWith("\t")
                        )
                    )
                }
            } else {
                // Preserve only leading untagged text as a timed word.
                // Trailing untagged chunks (e.g. inline translations) should remain visible in line text
                // but must not steal word highlight timing.
                if (words.isEmpty()) {
                    val leading = stripFormatCharacters(part)
                    if (leading.isNotEmpty()) {
                        words.add(
                            SyncedWord(
                                time = lineTimestamp,
                                word = leading,
                                endsWithSpace = leading.endsWith(" ") || leading.endsWith("\t")
                            )
                        )
                    }
                }
            }
        }
        return words
    }

    private fun populateDerivedEndTimesAndDuets(
        lines: List<SyncedLine>,
        agentsSeen: Set<String>
    ): List<SyncedLine> {
        val primaryAgent = agentsSeen.firstOrNull()
        val hasDuet = agentsSeen.size > 1
        return lines.mapIndexed { index, line ->
            val nextStart = lines.getOrNull(index + 1)?.time
            val lineEnd = line.endTime ?: nextStart
            val updatedWords = line.words?.let { wordList ->
                wordList.mapIndexed { wIdx, word ->
                    val resolvedEnd = word.endTime ?: when {
                        wIdx < wordList.lastIndex -> maxOf(word.time + 1, wordList[wIdx + 1].time)
                        lineEnd != null -> maxOf(word.time + 1, lineEnd)
                        else -> null
                    }
                    word.copy(endTime = resolvedEnd)
                }
            }
            val isDuet = hasDuet &&
                line.agentId != null &&
                line.agentId != primaryAgent &&
                !line.isCentered
            line.copy(
                endTime = lineEnd,
                words = updatedWords,
                isDuet = line.isDuet || isDuet
            )
        }
    }

    internal fun stripLrcTimestamps(value: String): String {
        if (value.isEmpty()) return value
        val withoutTags = LRC_TIMESTAMP_TAG_REGEX.replace(value, "")
        return withoutTags.trimStart()
    }

    /**
     * Converts synced lyrics to standard LRC format string (`[mm:ss.xx]text`).
     */
    fun syncedToLrcString(syncedLines: List<SyncedLine>): String {
        return syncedLines.sortedBy { it.time }.joinToString("\n") { line ->
            "${formatLrcTag(line.time)}${line.line}"
        }
    }

    /**
     * Converts word-synced lyrics to Enhanced LRC format preserving `<mm:ss.xx>` cues.
     */
    fun toEnhancedLrcString(syncedLines: List<SyncedLine>): String {
        return syncedLines.sortedBy { it.time }.joinToString("\n") { line ->
            val prefix = if (line.isBackground) "[bg:" else formatLrcTag(line.time)
            val suffix = if (line.isBackground) "]" else ""
            val body = if (!line.words.isNullOrEmpty()) {
                line.words.joinToString("") { word ->
                    val space = if (word.endsWithSpace && !word.word.endsWith(" ")) " " else ""
                    "<${formatLrcTagBody(word.time)}>${word.word}$space"
                }
            } else {
                line.line
            }
            "$prefix$body$suffix"
        }
    }

    private fun formatLrcTag(totalMs: Int): String = "[${formatLrcTagBody(totalMs)}]"

    private fun formatLrcTagBody(totalMs: Int): String {
        val safe = totalMs.coerceAtLeast(0)
        val minutes = safe / 60000
        val seconds = (safe % 60000) / 1000
        val hundredths = (safe % 1000) / 10
        return "%02d:%02d.%02d".format(minutes, seconds, hundredths)
    }

    /**
     * Converts plain lyrics (list of lines) to a plain text string.
     */
    fun plainToString(plainLines: List<String>): String {
        return plainLines.joinToString("\n")
    }

    /**
     * Converts Lyrics object to Enhanced LRC, standard LRC, or plain text format.
     */
    fun toLrcString(lyrics: Lyrics, preferSynced: Boolean = true): String {
        return if (preferSynced && !lyrics.synced.isNullOrEmpty()) {
            if (lyrics.synced.any { it.hasTrueWordTimings() }) {
                toEnhancedLrcString(lyrics.synced)
            } else {
                syncedToLrcString(lyrics.synced)
            }
        } else if (!lyrics.plain.isNullOrEmpty()) {
            plainToString(lyrics.plain)
        } else if (!lyrics.synced.isNullOrEmpty()) {
            syncedToLrcString(lyrics.synced)
        } else {
            ""
        }
    }
}

private fun sanitizeLrcLine(rawLine: String): String {
    if (rawLine.isEmpty()) return rawLine

    val withoutTerminators = rawLine
        .trimEnd('\r', '\n')
        .filterNot { char ->
            char.category == CharCategory.FORMAT ||
                (char.isISOControl() && char != '\t')
        }
        .trimEnd('\uFEFF')

    val trimmedPrefix = withoutTerminators.trimStart { it.isWhitespace() }
    val firstBracket = trimmedPrefix.indexOf('[')
    return if (firstBracket > 0) {
        trimmedPrefix.substring(firstBracket)
    } else {
        trimmedPrefix
    }
}

private fun stripFormatCharacters(value: String): String {
    val cleaned = value.filterNot { char ->
        char.category == CharCategory.FORMAT ||
            (char.isISOControl() && char != '\t')
    }

    return when (cleaned) {
        "\"", "'" -> ""
        else -> cleaned
    }
}

/**
 * Dynamic clickable attribution footer supporting provider URLs, contributor/curator URLs
 * (required by Unison Community License 1.0 and lrc.red), upstream source labels, and songwriters.
 */
@Composable
fun LyricsAttributionFooter(
    attribution: LyricsAttribution,
    modifier: Modifier = Modifier,
    textAlign: TextAlign = TextAlign.Center,
    textColor: Color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
    accentColor: Color? = null
) {
    val linkColor = accentColor ?: MaterialTheme.colorScheme.primary
    val linkStyles = TextLinkStyles(
        style = SpanStyle(
            color = linkColor,
            fontWeight = FontWeight.Medium,
            textDecoration = TextDecoration.Underline
        )
    )
    val baseStyle = MaterialTheme.typography.bodySmall.copy(
        color = textColor,
        textAlign = textAlign
    )

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        val providerAnnotated = buildAnnotatedString {
            withStyle(SpanStyle(color = textColor)) {
                append("Lyrics from ")
            }
            if (!attribution.providerUrl.isNullOrBlank()) {
                withLink(LinkAnnotation.Url(url = attribution.providerUrl, styles = linkStyles)) {
                    append(attribution.providerName)
                }
            } else {
                withStyle(SpanStyle(color = linkColor, fontWeight = FontWeight.Medium)) {
                    append(attribution.providerName)
                }
            }
            if (!attribution.upstreamSource.isNullOrBlank() &&
                !attribution.upstreamSource.equals(attribution.providerName, ignoreCase = true)
            ) {
                withStyle(SpanStyle(color = textColor)) {
                    append(" (via ${attribution.upstreamSource})")
                }
            }
            if (!attribution.contributorName.isNullOrBlank()) {
                withStyle(SpanStyle(color = textColor)) {
                    append(" • Synced by ")
                }
                if (!attribution.contributorUrl.isNullOrBlank()) {
                    withLink(LinkAnnotation.Url(url = attribution.contributorUrl, styles = linkStyles)) {
                        append(attribution.contributorName)
                    }
                } else {
                    withStyle(SpanStyle(color = textColor, fontWeight = FontWeight.Medium)) {
                        append(attribution.contributorName)
                    }
                }
            }
        }
        Text(
            text = providerAnnotated,
            style = baseStyle,
            modifier = Modifier.fillMaxWidth()
        )

        if (attribution.songwriters.isNotEmpty()) {
            Text(
                text = "Written by: ${attribution.songwriters.joinToString(", ")}",
                style = baseStyle.copy(color = textColor.copy(alpha = 0.8f)),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
fun ProviderText(
    providerText: String,
    uri: String,
    modifier: Modifier = Modifier,
    textAlign: TextAlign? = null,
    accentColor: Color? = null,
    providerName: String = "LRCLIB"
) {
    val uriHandler = LocalUriHandler.current
    val linkColor = accentColor ?: MaterialTheme.colorScheme.primary
    val textColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
    val annotatedString = buildAnnotatedString {
        withStyle(style = SpanStyle(color = textColor)) {
            append(providerText)
        }
        pushStringAnnotation(tag = "URL", annotation = uri)
        withStyle(style = SpanStyle(color = linkColor)) {
            append(" $providerName")
        }
        pop()
    }

    val baseStyle = MaterialTheme.typography.bodySmall
    val finalStyle = textAlign?.let { baseStyle.copy(textAlign = it) } ?: baseStyle

    ClickableText(
        text = annotatedString,
        onClick = { offset ->
            annotatedString.getStringAnnotations(tag = "URL", start = offset, end = offset)
                .firstOrNull()?.let { annotation ->
                    uriHandler.openUri(annotation.item)
                }
        },
        style = finalStyle,
        modifier = modifier
    )
}

/**
 * Un composable que muestra una línea de burbujas animadas que se transforman
 * en notas musicales cuando suben y vuelven a ser círculos cuando bajan.
 *
 * @param positionFlow Un flujo que emite la posición de reproducción actual.
 * @param time El tiempo de inicio para que estas burbujas sean visibles.
 * @param color El color base para las burbujas y las notas.
 * @param nextTime El tiempo final para que estas burbujas sean visibles.
 * @param modifier El modificador a aplicar a este layout.
 */
@Composable
fun BubblesLine(
    positionFlow: Flow<Long>,
    time: Int,
    color: Color,
    nextTime: Int,
    modifier: Modifier = Modifier,
) {
    // PERF(lyrics): the position flow used to be collected as state directly
    // in this scope — every 250 ms playback tick recomposed each visible
    // blank lyric line. The current-line check is now derived, so this
    // composable only recomposes when the row actually enters/leaves the
    // instrumental range.
    val positionState = positionFlow.collectAsStateWithLifecycle(initialValue = 0L)
    val isCurrent by remember(time, nextTime) {
        derivedStateOf { positionState.value in time until nextTime }
    }

    var show by remember { mutableStateOf(false) }
    LaunchedEffect(isCurrent) {
        show = isCurrent
    }

    if (show) {
        // PERF(lyrics): the infinite transition used to be created BEFORE the
        // `show` gate — hidden rows kept a frame-clock coroutine ticking for
        // as long as they were composed. It now only exists while visible.
        val transition = rememberInfiniteTransition(label = "bubbles_transition")

        // Animación ralentizada para apreciar mejor el efecto.
        val animatedValue by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 3500, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ), label = "bubble_animation_progress"
        )

        val density = LocalDensity.current
        // Círculos más pequeños para acentuar la animación de escala.
        val bubbleRadius = remember(density) { with(density) { 4.dp.toPx() } }

        val (morphableCircle, morphableNote) = remember(bubbleRadius) {
            val circleNodes = createCirclePathNodes(radius = bubbleRadius)
            val noteNodes = createVectorNotePathNodes(targetSize = bubbleRadius * 2.5f)

            makePathsCompatible(circleNodes, noteNodes)
            circleNodes to noteNodes
        }

        // PERF(lyrics): the morph used to allocate a fresh List<PathNode> plus
        // a Path (≈20 native ops) per bubble per frame — thousands of
        // allocations per second during instrumental breaks. Three reusable
        // Paths are now lerped in place; `animatedValue` is read inside the
        // draw lambda, so the animation only invalidates the draw pass.
        val bubblePaths = remember { List(3) { Path() } }

        Canvas(modifier = modifier.size(64.dp, 48.dp)) {
            val bubbleCount = 3
            val bubbleColor = color.copy(alpha = 0.7f)

            for (i in 0 until bubbleCount) {
                val progress = (animatedValue + i * (1f / bubbleCount)) % 1f
                val yOffset = sin(progress * 2 * PI).toFloat() * 8.dp.toPx()

                val morphProgress = when {
                    progress in 0f..0.25f -> progress / 0.25f
                    progress in 0.25f..0.5f -> 1.0f - (progress - 0.25f) / 0.25f
                    else -> 0f
                }.coerceIn(0f, 1f)

                // La animación de escalado ahora es más pronunciada.
                val scale = lerpFloat(1.0f, 1.4f, morphProgress)

                // Se calcula un desplazamiento horizontal dinámico que se activa con el morphing.
                val xOffsetCorrection = lerpFloat(0f, bubbleRadius * 1.8f, morphProgress)

                val morphedPath = bubblePaths[i]
                morphedPath.rewind()
                appendLerpedPath(morphedPath, morphableCircle, morphableNote, morphProgress)

                // Se posiciona el contenedor de la animación en su columna.
                translate(left = (size.width / (bubbleCount + 1)) * (i + 1)) {
                    // Se aplica el desplazamiento vertical (onda) y la corrección horizontal.
                    val drawOffset = Offset(x = xOffsetCorrection, y = size.height / 2 + yOffset)

                    translate(left = drawOffset.x, top = drawOffset.y) {
                        // Se aplica la transformación de escala antes de dibujar.
                        scale(scale = scale, pivot = Offset.Zero) {
                            drawPath(
                                path = morphedPath,
                                color = bubbleColor
                            )
                        }
                    }
                }
            }
        }
    }
}

// --- Lógica de Path Morphing ---

/**
 * PERF(lyrics): lerps two compatible PathNode lists directly into a reused
 * [target] Path (the node lists are produced by [makePathsCompatible], so
 * types are guaranteed to match at every index). Replaces the old
 * lerpPath().toPath() chain that allocated a node list + Path per call.
 */
private fun appendLerpedPath(
    target: Path,
    start: List<PathNode>,
    stop: List<PathNode>,
    fraction: Float
) {
    for (index in start.indices) {
        when (val startNode = start[index]) {
            is PathNode.MoveTo -> {
                val stopNode = stop[index] as PathNode.MoveTo
                target.moveTo(
                    lerpFloat(startNode.x, stopNode.x, fraction),
                    lerpFloat(startNode.y, stopNode.y, fraction)
                )
            }
            is PathNode.CurveTo -> {
                val stopNode = stop[index] as PathNode.CurveTo
                target.cubicTo(
                    lerpFloat(startNode.x1, stopNode.x1, fraction),
                    lerpFloat(startNode.y1, stopNode.y1, fraction),
                    lerpFloat(startNode.x2, stopNode.x2, fraction),
                    lerpFloat(startNode.y2, stopNode.y2, fraction),
                    lerpFloat(startNode.x3, stopNode.x3, fraction),
                    lerpFloat(startNode.y3, stopNode.y3, fraction)
                )
            }
            is PathNode.Close -> target.close()
            else -> {}
        }
    }
}

private fun lerpFloat(start: Float, stop: Float, fraction: Float): Float {
    return start + (stop - start) * fraction
}

private fun makePathsCompatible(nodes1: MutableList<PathNode>, nodes2: MutableList<PathNode>): Pair<MutableList<PathNode>, MutableList<PathNode>> {
    while (nodes1.size < nodes2.size) {
        nodes1.add(nodes1.size - 1, nodes1[nodes1.size - 2])
    }
    while (nodes2.size < nodes1.size) {
        nodes2.add(nodes2.size - 1, nodes2[nodes2.size - 2])
    }
    return nodes1 to nodes2
}

private fun createVectorNotePathNodes(targetSize: Float): MutableList<PathNode> {
    val pathData = "M239.5,1.9c-4.6,1.1 -8.7,3.6 -12.2,7.3 -6.7,6.9 -6.3,-2.5 -6.3,151.9 0,76.9 -0.3,140 -0.7,140.2 -0.5,0.3 -4.2,-0.9 -8.3,-2.5 -48.1,-19.3 -102.8,-8.3 -138.6,27.7 -35.8,36.1 -41.4,85.7 -13.6,120.7 18.6,23.4 52.8,37.4 86.2,35.3 34.8,-2.1 65.8,-16 89.5,-39.9 14.5,-14.6 24.9,-31.9 30.7,-50.6l2.3,-7.5 0.2,-133c0.2,-73.2 0.5,-133.6 0.8,-134.2 0.8,-2.4 62,28.5 84.3,42.4 22.4,14.1 34.1,30.4 37.2,51.9 2.4,16.5 -2.2,34.5 -13,50.9 -6,9.1 -7,12.1 -4.8,14.3 2.2,2.2 5.3,1.2 13.8,-4.5 26.4,-17.9 45.6,-48 50,-78.2 1.9,-12.9 0.8,-34.3 -2.4,-46.1 -8.7,-31.7 -30.4,-58 -64.1,-77.8 -64.3,-37.9 -116,-67.3 -119.6,-68.1 -5,-1.2 -7.1,-1.2 -11.4,-0.2z"
    val parser = PathParser().parsePathString(pathData)

    val groupScale = 0.253f
    val bounds = Path().apply { parser.toPath(this) }.getBounds()
    val maxDimension = max(bounds.width, bounds.height)
    val scale = if (maxDimension > 0f) targetSize / (maxDimension * groupScale) else 1f

    val matrix = Matrix()
    matrix.translate(x = -bounds.left, y = -bounds.top)
    matrix.scale(x = groupScale * scale, y = groupScale * scale)
    val finalWidth = bounds.width * groupScale * scale
    val finalHeight = bounds.height * groupScale * scale

    // Se centra el path en su origen (0,0) sin correcciones estáticas.
    matrix.translate(x = -finalWidth / 2f, y = -finalHeight / 2f)

    return parser.toNodes().toAbsolute().transform(matrix).toCurvesOnly()
}

private fun createCirclePathNodes(radius: Float): MutableList<PathNode> {
    val kappa = 0.552284749831f
    val rk = radius * kappa
    return mutableListOf(
        PathNode.MoveTo(0f, -radius),
        PathNode.CurveTo(rk, -radius, radius, -rk, radius, 0f),
        PathNode.CurveTo(radius, rk, rk, radius, 0f, radius),
        PathNode.CurveTo(-rk, radius, -radius, rk, -radius, 0f),
        PathNode.CurveTo(-radius, -rk, -rk, -radius, 0f, -radius),
        PathNode.Close
    )
}

// --- Funciones de Extensión para PathNode ---

private fun List<PathNode>.toAbsolute(): MutableList<PathNode> {
    val absoluteNodes = mutableListOf<PathNode>()
    var currentX = 0f
    var currentY = 0f
    this.forEach { node ->
        when (node) {
            is PathNode.MoveTo -> { currentX = node.x; currentY = node.y; absoluteNodes.add(node) }
            is PathNode.RelativeMoveTo -> { currentX += node.dx; currentY += node.dy; absoluteNodes.add(PathNode.MoveTo(currentX, currentY)) }
            is PathNode.LineTo -> { currentX = node.x; currentY = node.y; absoluteNodes.add(node) }
            is PathNode.RelativeLineTo -> { currentX += node.dx; currentY += node.dy; absoluteNodes.add(PathNode.LineTo(currentX, currentY)) }
            is PathNode.CurveTo -> { currentX = node.x3; currentY = node.y3; absoluteNodes.add(node) }
            is PathNode.RelativeCurveTo -> {
                absoluteNodes.add(PathNode.CurveTo(currentX + node.dx1, currentY + node.dy1, currentX + node.dx2, currentY + node.dy2, currentX + node.dx3, currentY + node.dy3))
                currentX += node.dx3; currentY += node.dy3
            }
            is PathNode.Close -> absoluteNodes.add(node)
            else -> {}
        }
    }
    return absoluteNodes
}

private fun MutableList<PathNode>.toCurvesOnly(): MutableList<PathNode> {
    val curveNodes = mutableListOf<PathNode>()
    var lastX = 0f
    var lastY = 0f

    this.forEach { node ->
        when(node) {
            is PathNode.MoveTo -> { curveNodes.add(node); lastX = node.x; lastY = node.y }
            is PathNode.LineTo -> { curveNodes.add(PathNode.CurveTo(lastX, lastY, node.x, node.y, node.x, node.y)); lastX = node.x; lastY = node.y }
            is PathNode.CurveTo -> { curveNodes.add(node); lastX = node.x3; lastY = node.y3 }
            is PathNode.Close -> curveNodes.add(node)
            else -> {}
        }
    }
    return curveNodes
}

private fun List<PathNode>.transform(matrix: Matrix): MutableList<PathNode> {
    return this.map { node ->
        when (node) {
            is PathNode.MoveTo -> PathNode.MoveTo(matrix.map(Offset(node.x, node.y)).x, matrix.map(Offset(node.x, node.y)).y)
            is PathNode.LineTo -> PathNode.LineTo(matrix.map(Offset(node.x, node.y)).x, matrix.map(Offset(node.x, node.y)).y)
            is PathNode.CurveTo -> {
                val p1 = matrix.map(Offset(node.x1, node.y1))
                val p2 = matrix.map(Offset(node.x2, node.y2))
                val p3 = matrix.map(Offset(node.x3, node.y3))
                PathNode.CurveTo(p1.x, p1.y, p2.x, p2.y, p3.x, p3.y)
            }
            else -> node
        }
    }.toMutableList()
}
