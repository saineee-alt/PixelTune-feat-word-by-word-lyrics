package com.saine.pixeltune.data.lyrics.parser

import com.saine.pixeltune.data.model.Lyrics
import com.saine.pixeltune.data.model.LyricsAttribution
import com.saine.pixeltune.data.model.SyncLevel
import com.saine.pixeltune.data.model.SyncedLine
import com.saine.pixeltune.data.model.SyncedWord
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory
import kotlin.math.roundToInt

/**
 * Pure-stdlib namespace-aware parser for Apple Music / AMLL / BetterLyrics / lrc.red / Unison
 * TTML documents. Uses [SAXParserFactory] (XXE-hardened) so it runs identically on Android
 * (minSdk 29+) and JVM unit tests with zero external dependencies.
 *
 * Supports:
 * - Word & syllable `<span begin="" end="">` timings, computing `endsWithSpace` and `wordGroup`
 * - `ttm:agent` duet alignment (`v1` left, `v2` right, `v1000`/`v2000` centered chorus)
 * - `ttm:role="x-bg"` background vocals (emitted as separate `isBackground = true` lines)
 * - Inline and sidecar `<translations>` / `<transliterations>` (matched by `itunes:key`)
 * - `<itunes:songPart>` section markers and `<audio itunes:lyricOffset="..."/>`
 * - `<songwriters><songwriter>` and AMLL/composer credit metadata
 * - `h`/`m`/`s`/`ms`, colon `HH:MM:SS.mmm`, and SMPTE `HH:MM:SS:FF` timestamps
 */
object TtmlParser {

    private val TIME_UNIT_REGEX = Regex("^(-?\\d+(?:\\.\\d+)?)(ms|h|m|s)$", RegexOption.IGNORE_CASE)
    private val TIME_COLON_REGEX = Regex("^(?:(\\d+):)?(?:(\\d+):)?(\\d+(?:\\.\\d+)?)$")
    private val TIME_SMPTE_REGEX = Regex("^(\\d+):(\\d+):(\\d+):(\\d+(?:\\.\\d+)?)$")
    private val MULTI_SPACE_REGEX = Regex("\\s+")

    private const val DEFAULT_FRAME_RATE = 30.0
    private const val NS_TTM = "http://www.w3.org/ns/ttml#metadata"
    private const val NS_ITUNES = "http://music.apple.com/lyric-ttml-internal"
    private const val NS_XML = "http://www.w3.org/XML/1998/namespace"

    fun looksLikeTtml(content: String): Boolean {
        val head = content.take(512).lowercase()
        return (head.contains("<tt") && head.contains("ttml")) ||
            head.contains("http://www.w3.org/ns/ttml")
    }

    fun parse(
        ttml: String,
        attribution: LyricsAttribution? = null
    ): Lyrics? {
        if (ttml.isBlank()) return null
        val cleaned = ttml.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (!cleaned.startsWith("<")) return null

        return runCatching {
            val factory = SAXParserFactory.newInstance().apply {
                isNamespaceAware = true
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            }
            val handler = TtmlSaxHandler()
            factory.newSAXParser().parse(InputSource(StringReader(cleaned)), handler)
            handler.buildLyrics(attribution)
        }.getOrNull()
    }

    internal fun parseTimeMs(raw: String?, frameRate: Double = DEFAULT_FRAME_RATE): Int? {
        if (raw.isNullOrBlank()) return null
        val value = raw.trim()
        if (value.equals("indefinite", ignoreCase = true)) return null

        TIME_UNIT_REGEX.matchEntire(value)?.let { m ->
            val num = m.groupValues[1].toDoubleOrNull() ?: return null
            val ms = when (m.groupValues[2].lowercase()) {
                "ms" -> num
                "s" -> num * 1_000.0
                "m" -> num * 60_000.0
                "h" -> num * 3_600_000.0
                else -> return null
            }
            return ms.roundToInt().coerceAtLeast(0)
        }

        TIME_SMPTE_REGEX.matchEntire(value)?.let { m ->
            val h = m.groupValues[1].toDoubleOrNull() ?: return null
            val min = m.groupValues[2].toDoubleOrNull() ?: return null
            val sec = m.groupValues[3].toDoubleOrNull() ?: return null
            val frames = m.groupValues[4].toDoubleOrNull() ?: return null
            val ms = ((h * 3600.0) + (min * 60.0) + sec + (frames / frameRate)) * 1_000.0
            return ms.roundToInt().coerceAtLeast(0)
        }

        TIME_COLON_REGEX.matchEntire(value)?.let { m ->
            val g1 = m.groupValues[1]
            val g2 = m.groupValues[2]
            val g3 = m.groupValues[3]
            val (h, min, sec) = when {
                g1.isNotEmpty() && g2.isNotEmpty() -> Triple(g1.toDouble(), g2.toDouble(), g3.toDouble())
                g1.isNotEmpty() -> Triple(0.0, g1.toDouble(), g3.toDouble())
                else -> Triple(0.0, 0.0, g3.toDouble())
            }
            return (((h * 3600.0) + (min * 60.0) + sec) * 1_000.0).roundToInt().coerceAtLeast(0)
        }

        return null
    }

    internal fun isContinuousCjk(text: String): Boolean {
        if (text.isEmpty()) return false
        for (ch in text) {
            val code = ch.code
            if (code in 0x3040..0x30FF || // Hiragana & Katakana
                code in 0x4E00..0x9FFF || // CJK Unified Ideographs
                code in 0x3400..0x4DBF || // CJK Extension A
                code in 0xF900..0xFAFF    // CJK Compatibility Ideographs
            ) {
                return true
            }
        }
        return false
    }

    private data class SpanNode(
        val beginMs: Int?,
        val endMs: Int?,
        val role: String?,
        val text: StringBuilder = StringBuilder(),
        var hadTrailingSpace: Boolean = false
    )

    private class LineBuilder(
        val startMs: Int,
        val endMs: Int?,
        val agentId: String?,
        val key: String?,
        val songPart: String?
    ) {
        val rawText = StringBuilder()
        val mainWords = mutableListOf<SyncedWord>()
        val bgWords = mutableListOf<SyncedWord>()
        var bgStartMs: Int? = null
        var bgEndMs: Int? = null
        val bgText = StringBuilder()
        val inlineTranslation = StringBuilder()
        val inlineRoman = StringBuilder()
        var currentWordGroup = 0
        var lastTokenEndedWithSpace = true
    }

    private class TtmlSaxHandler : DefaultHandler() {
        private var frameRate = DEFAULT_FRAME_RATE
        private var lyricOffsetMs = 0
        private var inHead = false
        private var inBody = false
        private var inSongwriters = false
        private var inSongwriter = false
        private var inTranslations = false
        private var inTransliterations = false
        private var inSidecarText = false
        private var currentSidecarKey: String? = null
        private val sidecarBuffer = StringBuilder()
        private val textBuffer = StringBuilder()

        private val songwriters = mutableListOf<String>()
        private val sidecarTranslations = HashMap<String, String>()
        private val sidecarRomans = HashMap<String, String>()
        private val personAgents = LinkedHashSet<String>()
        private val lines = mutableListOf<SyncedLine>()

        private var currentSongPart: String? = null
        private var currentLine: LineBuilder? = null
        private val spanStack = ArrayDeque<SpanNode>()
        private var pendingWhitespaceInMain = false
        private var pendingWhitespaceInBg = false
        private var insideBgDepth = 0
        private var insideTransDepth = 0
        private var insideRomanDepth = 0

        override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes) {
            val local = (localName?.takeIf { it.isNotEmpty() } ?: qName.orEmpty().substringAfter(':')).lowercase()

            when (local) {
                "tt" -> {
                    attr(attributes, null, "frameRate", "ttp:frameRate")
                        ?.toDoubleOrNull()
                        ?.takeIf { it > 0.0 }
                        ?.let { frameRate = it }
                }
                "head" -> inHead = true
                "body" -> {
                    inHead = false
                    inBody = true
                }
                "songwriters" -> if (inHead) inSongwriters = true
                "songwriter" -> if (inSongwriters) {
                    inSongwriter = true
                    textBuffer.setLength(0)
                }
                "agent" -> if (inHead) {
                    val id = attr(attributes, NS_XML, "id", "xml:id")
                        ?: attr(attributes, NS_TTM, "id", "ttm:id")
                    val type = attr(attributes, NS_TTM, "type", "ttm:type")
                        ?: attr(attributes, null, "type", "type")
                        ?: "person"
                    if (!id.isNullOrBlank() && type.equals("person", ignoreCase = true)) {
                        personAgents.add(id.trim())
                    }
                }
                "audio" -> if (inHead) {
                    val offsetSec = attr(attributes, NS_ITUNES, "lyricOffset", "itunes:lyricOffset")
                        ?.toDoubleOrNull()
                    if (offsetSec != null) {
                        lyricOffsetMs = (offsetSec * 1_000.0).roundToInt()
                    }
                }
                "translations" -> if (inHead) inTranslations = true
                "transliterations" -> if (inHead) inTransliterations = true
                "text" -> if (inTranslations || inTransliterations) {
                    currentSidecarKey = attr(attributes, null, "for", "for")
                    inSidecarText = true
                    sidecarBuffer.setLength(0)
                }
                "div" -> if (inBody) {
                    attr(attributes, NS_ITUNES, "songPart", "itunes:songPart")
                        ?.takeIf { it.isNotBlank() }
                        ?.let { currentSongPart = it.trim() }
                }
                "p" -> if (inBody) {
                    val begin = parseTimeMs(attr(attributes, null, "begin", "begin"), frameRate) ?: 0
                    val end = parseTimeMs(attr(attributes, null, "end", "end"), frameRate)
                    val agent = attr(attributes, NS_TTM, "agent", "ttm:agent")?.trim()?.ifEmpty { null }
                    val key = attr(attributes, NS_ITUNES, "key", "itunes:key")?.trim()?.ifEmpty { null }
                    val songPart = attr(attributes, NS_ITUNES, "songPart", "itunes:songPart")
                        ?.trim()?.ifEmpty { null } ?: currentSongPart
                    currentLine = LineBuilder(begin, end, agent, key, songPart)
                    spanStack.clear()
                    pendingWhitespaceInMain = false
                    pendingWhitespaceInBg = false
                    insideBgDepth = 0
                    insideTransDepth = 0
                    insideRomanDepth = 0
                }
                "span" -> if (currentLine != null) {
                    val role = attr(attributes, NS_TTM, "role", "ttm:role")?.trim()?.lowercase()
                    val begin = parseTimeMs(attr(attributes, null, "begin", "begin"), frameRate)
                    val end = parseTimeMs(attr(attributes, null, "end", "end"), frameRate)
                    when (role) {
                        "x-bg" -> {
                            insideBgDepth++
                            val lb = currentLine!!
                            if (begin != null && (lb.bgStartMs == null || begin < lb.bgStartMs!!)) lb.bgStartMs = begin
                            if (end != null && (lb.bgEndMs == null || end > lb.bgEndMs!!)) lb.bgEndMs = end
                        }
                        "x-translation" -> insideTransDepth++
                        "x-roman" -> insideRomanDepth++
                    }
                    spanStack.addLast(SpanNode(begin, end, role))
                }
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (inSongwriter) {
                textBuffer.append(ch, start, length)
                return
            }
            if (inSidecarText) {
                sidecarBuffer.append(ch, start, length)
                return
            }
            val lb = currentLine ?: return
            val raw = String(ch, start, length)

            if (insideTransDepth > 0) {
                lb.inlineTranslation.append(raw)
                return
            }
            if (insideRomanDepth > 0) {
                lb.inlineRoman.append(raw)
                return
            }

            if (spanStack.isNotEmpty()) {
                val top = spanStack.last()
                if (top.beginMs != null) {
                    top.text.append(raw)
                } else {
                    val onlyWs = raw.isNotEmpty() && raw.all { it.isWhitespace() }
                    if (onlyWs) {
                        markTrailingSpace(lb)
                    } else if (insideBgDepth > 0) {
                        lb.bgText.append(raw)
                    } else {
                        lb.rawText.append(raw)
                    }
                }
            } else {
                val onlyWs = raw.isNotEmpty() && raw.all { it.isWhitespace() }
                if (onlyWs) {
                    markTrailingSpace(lb)
                } else {
                    lb.rawText.append(raw)
                }
            }
        }

        override fun endElement(uri: String?, localName: String?, qName: String?) {
            val local = (localName?.takeIf { it.isNotEmpty() } ?: qName.orEmpty().substringAfter(':')).lowercase()

            when (local) {
                "songwriter" -> if (inSongwriter) {
                    inSongwriter = false
                    val name = textBuffer.toString().trim()
                    if (name.isNotEmpty()) songwriters.add(name)
                }
                "songwriters" -> inSongwriters = false
                "text" -> if (inSidecarText) {
                    inSidecarText = false
                    val key = currentSidecarKey?.trim()
                    val text = sidecarBuffer.toString().replace(MULTI_SPACE_REGEX, " ").trim()
                    if (!key.isNullOrEmpty() && text.isNotEmpty()) {
                        if (inTranslations) sidecarTranslations.putIfAbsent(key, text)
                        if (inTransliterations) sidecarRomans.putIfAbsent(key, text)
                    }
                    currentSidecarKey = null
                }
                "translations" -> inTranslations = false
                "transliterations" -> inTransliterations = false
                "head" -> inHead = false
                "body" -> inBody = false
                "div" -> if (inBody) currentSongPart = null
                "span" -> {
                    val lb = currentLine ?: return
                    if (spanStack.isEmpty()) return
                    val node = spanStack.removeLast()
                    val isBg = insideBgDepth > 0
                    val isTrans = insideTransDepth > 0
                    val isRoman = insideRomanDepth > 0

                    if (!isTrans && !isRoman && node.beginMs != null) {
                        val rawSpan = node.text.toString()
                        val hasLeadingWs = rawSpan.firstOrNull()?.isWhitespace() == true
                        val hasTrailingWs = rawSpan.lastOrNull()?.isWhitespace() == true || node.hadTrailingSpace
                        val clean = rawSpan.replace(MULTI_SPACE_REGEX, " ").trim()
                        if (clean.isNotEmpty()) {
                            if (isBg) {
                                val stripped = clean.trim('(', ')', '（', '）')
                                if (stripped.isNotEmpty()) {
                                    lb.bgWords.add(
                                        SyncedWord(
                                            time = node.beginMs,
                                            word = stripped,
                                            endTime = node.endMs ?: node.beginMs,
                                            endsWithSpace = hasTrailingWs
                                        )
                                    )
                                    if (lb.bgText.isNotEmpty() && (hasLeadingWs || pendingWhitespaceInBg)) {
                                        lb.bgText.append(' ')
                                    }
                                    lb.bgText.append(stripped)
                                    if (hasTrailingWs) lb.bgText.append(' ')
                                    pendingWhitespaceInBg = false
                                }
                            } else {
                                if (hasLeadingWs || pendingWhitespaceInMain || lb.lastTokenEndedWithSpace) {
                                    lb.currentWordGroup++
                                }
                                lb.mainWords.add(
                                    SyncedWord(
                                        time = node.beginMs,
                                        word = clean,
                                        endTime = node.endMs ?: node.beginMs,
                                        endsWithSpace = hasTrailingWs,
                                        wordGroup = lb.currentWordGroup
                                    )
                                )
                                if (lb.rawText.isNotEmpty() && (hasLeadingWs || pendingWhitespaceInMain) &&
                                    !lb.rawText.last().isWhitespace()
                                ) {
                                    lb.rawText.append(' ')
                                }
                                lb.rawText.append(clean)
                                if (hasTrailingWs) lb.rawText.append(' ')
                                lb.lastTokenEndedWithSpace = hasTrailingWs
                                pendingWhitespaceInMain = false
                            }
                        }
                    }

                    when (node.role) {
                        "x-bg" -> if (insideBgDepth > 0) insideBgDepth--
                        "x-translation" -> if (insideTransDepth > 0) insideTransDepth--
                        "x-roman" -> if (insideRomanDepth > 0) insideRomanDepth--
                    }
                }
                "p" -> {
                    val lb = currentLine ?: return
                    currentLine = null
                    emitLine(lb)
                }
            }
        }

        private fun markTrailingSpace(lb: LineBuilder) {
            if (insideBgDepth > 0) {
                if (lb.bgWords.isNotEmpty()) {
                    val last = lb.bgWords.lastIndex
                    lb.bgWords[last] = lb.bgWords[last].copy(endsWithSpace = true)
                }
                pendingWhitespaceInBg = true
            } else {
                if (lb.mainWords.isNotEmpty()) {
                    val last = lb.mainWords.lastIndex
                    lb.mainWords[last] = lb.mainWords[last].copy(endsWithSpace = true)
                }
                pendingWhitespaceInMain = true
                lb.lastTokenEndedWithSpace = true
            }
        }

        private fun emitLine(lb: LineBuilder) {
            val mainWords = normalizeWords(lb.mainWords)
            val mainText = normalizeText(lb.rawText.toString(), mainWords)
            val trans = lb.inlineTranslation.toString().replace(MULTI_SPACE_REGEX, " ").trim()
                .ifEmpty { lb.key?.let(sidecarTranslations::get) }
            val roman = lb.inlineRoman.toString().replace(MULTI_SPACE_REGEX, " ").trim()
                .ifEmpty { lb.key?.let(sidecarRomans::get) }

            val isDuet = lb.agentId != null &&
                personAgents.size > 1 &&
                lb.agentId != personAgents.first() &&
                !lb.agentId.equals("v1000", ignoreCase = true) &&
                !lb.agentId.equals("v2000", ignoreCase = true)

            if (mainText.isNotEmpty() || mainWords.isNotEmpty()) {
                val effectiveEnd = lb.endMs ?: mainWords.lastOrNull()?.endTime
                lines.add(
                    SyncedLine(
                        time = lb.startMs,
                        endTime = effectiveEnd,
                        line = mainText,
                        words = mainWords.takeIf { it.isNotEmpty() },
                        agentId = lb.agentId,
                        isBackground = false,
                        isDuet = isDuet,
                        translation = trans,
                        romanization = roman,
                        songPart = lb.songPart
                    )
                )
            }

            if (lb.bgWords.isNotEmpty() || lb.bgText.isNotEmpty()) {
                val bgWords = normalizeWords(lb.bgWords)
                val bgText = normalizeText(lb.bgText.toString(), bgWords)
                    .trim('(', ')', '（', '）')
                if (bgText.isNotEmpty()) {
                    lines.add(
                        SyncedLine(
                            time = lb.bgStartMs ?: bgWords.firstOrNull()?.time ?: lb.startMs,
                            endTime = lb.bgEndMs ?: bgWords.lastOrNull()?.endTime ?: lb.endMs,
                            line = bgText,
                            words = bgWords.takeIf { it.isNotEmpty() },
                            agentId = lb.agentId,
                            isBackground = true,
                            isDuet = isDuet
                        )
                    )
                }
            }
        }

        private fun normalizeWords(words: List<SyncedWord>): List<SyncedWord> {
            if (words.isEmpty()) return emptyList()
            val cleaned = words.toMutableList()
            // Clear trailing space on final word.
            cleaned[cleaned.lastIndex] = cleaned.last().copy(endsWithSpace = false)
            // Compute missing endTimes from next word.
            for (i in 0 until cleaned.lastIndex) {
                val current = cleaned[i]
                val next = cleaned[i + 1]
                if (current.endTime == null || current.endTime < current.time) {
                    cleaned[i] = current.copy(endTime = maxOf(current.time + 1, next.time))
                }
            }
            return cleaned
        }

        private fun normalizeText(raw: String, words: List<SyncedWord>): String {
            val collapsed = raw.replace(MULTI_SPACE_REGEX, " ").trim()
            if (collapsed.isNotEmpty()) return collapsed
            return buildString {
                words.forEachIndexed { idx, w ->
                    append(w.word)
                    if (w.endsWithSpace && idx < words.lastIndex) append(' ')
                }
            }.trim()
        }

        fun buildLyrics(attribution: LyricsAttribution?): Lyrics? {
            if (lines.isEmpty()) return null
            val sorted = lines.sortedWith(compareBy({ it.time }, { it.isBackground }))
            val hasTrueWords = sorted.any { it.hasTrueWordTimings() }
            val hasSyllables = hasTrueWords && sorted.any { line ->
                val w = line.words ?: return@any false
                w.size > 1 && w.zipWithNext().any { (a, b) ->
                    !a.endsWithSpace && !isContinuousCjk(a.word) && a.wordGroup == b.wordGroup && a.wordGroup >= 0
                }
            }
            val level = when {
                hasSyllables -> SyncLevel.SYLLABLE
                hasTrueWords -> SyncLevel.WORD
                else -> SyncLevel.LINE
            }
            val enrichedAttribution = if (attribution != null && songwriters.isNotEmpty() && attribution.songwriters.isEmpty()) {
                attribution.copy(songwriters = songwriters.distinct())
            } else {
                attribution
            }
            return Lyrics(
                plain = sorted.filterNot { it.isBackground }.map { it.line },
                synced = sorted,
                areFromRemote = attribution != null,
                syncLevel = level,
                attribution = enrichedAttribution,
                offsetMs = lyricOffsetMs
            )
        }

        private fun attr(attrs: Attributes, ns: String?, local: String, qName: String): String? {
            if (ns != null) {
                attrs.getValue(ns, local)?.let { return it }
            }
            attrs.getValue(qName)?.let { return it }
            for (i in 0 until attrs.length) {
                if (attrs.getLocalName(i).equals(local, ignoreCase = true) ||
                    attrs.getQName(i).equals(qName, ignoreCase = true)
                ) {
                    return attrs.getValue(i)
                }
            }
            return null
        }
    }
}
