package com.saine.pixeltune.data.lyrics.parser

import com.saine.pixeltune.data.model.Lyrics
import com.saine.pixeltune.data.model.LyricsAttribution
import com.saine.pixeltune.data.model.SyncLevel
import com.saine.pixeltune.data.model.SyncedLine
import com.saine.pixeltune.data.model.SyncedWord
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.Inflater

/**
 * Decoder and parser for KuGou KRC word-by-word karaoke lyrics.
 * Format: `[startMs,durationMs]<offsetMs,wordDurMs,0>word`
 * Binary payload (from download API): Base64 -> strip 4-byte `krc1` header -> XOR with 16-byte key -> zlib inflate.
 */
object KrcParser {

    private val KRC_KEY = byteArrayOf(
        64, 71, 97, 119, 94, 50, 116, 71, 81, 54, 49, 45, 206.toByte(), 210.toByte(), 110, 105
    )
    private val KRC_LINE_REGEX = Regex("^\\[(\\d+),(\\d+)](.*)$")
    private val KRC_WORD_REGEX = Regex("<(\\d+),(\\d+),(\\d+)>([^<]*)")
    private val OFFSET_REGEX = Regex("^\\[offset:(-?\\d+)]$", RegexOption.IGNORE_CASE)

    fun looksLikeKrc(content: String): Boolean {
        val sample = content.lines().take(15)
        return sample.any { line ->
            val trimmed = line.trim()
            KRC_LINE_REGEX.matches(trimmed) && KRC_WORD_REGEX.containsMatchIn(trimmed)
        }
    }

    /**
     * Decodes a Base64-encoded encrypted KuGou KRC blob to plain UTF-8 KRC text.
     */
    fun decodeBase64Payload(base64Content: String): String? {
        return runCatching {
            val raw = Base64.getDecoder().decode(base64Content.trim())
            if (raw.size <= 4) return null
            val bodySize = raw.size - 4
            val xored = ByteArray(bodySize)
            for (i in 0 until bodySize) {
                xored[i] = (raw[i + 4].toInt() xor KRC_KEY[i % KRC_KEY.size].toInt()).toByte()
            }
            val inflater = Inflater()
            inflater.setInput(xored)
            val output = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            try {
                while (!inflater.finished()) {
                    val count = inflater.inflate(buf)
                    if (count <= 0) {
                        if (inflater.needsInput() || inflater.needsDictionary()) break
                    } else {
                        output.write(buf, 0, count)
                    }
                }
            } finally {
                inflater.end()
            }
            output.toString(Charsets.UTF_8.name())
        }.getOrNull()
    }

    fun parse(
        krc: String,
        attribution: LyricsAttribution? = null
    ): Lyrics? {
        if (krc.isBlank()) return null

        val lines = mutableListOf<SyncedLine>()
        var offsetMs = 0

        for (rawLine in krc.lines()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || !trimmed.startsWith("[")) continue

            OFFSET_REGEX.matchEntire(trimmed)?.let { m ->
                offsetMs = m.groupValues[1].toIntOrNull() ?: 0
                continue
            }

            val lineMatch = KRC_LINE_REGEX.matchEntire(trimmed) ?: continue
            val lineStart = lineMatch.groupValues[1].toIntOrNull() ?: continue
            val lineDuration = lineMatch.groupValues[2].toIntOrNull() ?: 0
            val lineEnd = lineStart + lineDuration.coerceAtLeast(0)
            val content = lineMatch.groupValues[3]

            val words = mutableListOf<SyncedWord>()
            val textBuf = StringBuilder()
            var wordGroup = 0

            val matches = KRC_WORD_REGEX.findAll(content).toList()
            for ((idx, m) in matches.withIndex()) {
                val wordOffset = m.groupValues[1].toIntOrNull() ?: continue
                val wordDur = m.groupValues[2].toIntOrNull() ?: 0
                val rawWord = m.groupValues[4]
                    .replace("&amp;", "&")
                    .replace("&lt;", "<")
                    .replace("&gt;", ">")
                    .replace("&apos;", "'")
                    .replace("&quot;", "\"")
                val endsWithSpace = rawWord.endsWith(" ") || rawWord.endsWith("\t")
                val cleanWord = rawWord.trim()
                if (cleanWord.isEmpty()) continue
                val wordStart = lineStart + wordOffset
                val wordEnd = if (wordDur > 0) wordStart + wordDur else {
                    val nextOffset = matches.getOrNull(idx + 1)?.groupValues?.get(1)?.toIntOrNull()
                    if (nextOffset != null) lineStart + nextOffset else lineEnd
                }
                words.add(
                    SyncedWord(
                        time = wordStart,
                        word = cleanWord,
                        endTime = maxOf(wordStart + 1, wordEnd),
                        endsWithSpace = endsWithSpace && idx < matches.lastIndex,
                        wordGroup = wordGroup
                    )
                )
                textBuf.append(cleanWord)
                if (endsWithSpace && idx < matches.lastIndex) {
                    textBuf.append(' ')
                    wordGroup++
                }
            }

            val fullLine = textBuf.toString().trim().ifEmpty {
                KRC_WORD_REGEX.replace(content, "").trim()
            }
            if (fullLine.isEmpty()) continue
            lines.add(
                SyncedLine(
                    time = lineStart,
                    endTime = maxOf(lineEnd, words.lastOrNull()?.endTime ?: lineEnd),
                    line = fullLine,
                    words = words.takeIf { it.isNotEmpty() }
                )
            )
        }

        if (lines.isEmpty()) return null
        val sorted = lines.sortedBy { it.time }
        val hasWords = sorted.any { it.hasTrueWordTimings() }
        return Lyrics(
            plain = sorted.map { it.line },
            synced = sorted,
            areFromRemote = attribution != null,
            syncLevel = if (hasWords) SyncLevel.WORD else SyncLevel.LINE,
            attribution = attribution,
            offsetMs = offsetMs
        )
    }
}
