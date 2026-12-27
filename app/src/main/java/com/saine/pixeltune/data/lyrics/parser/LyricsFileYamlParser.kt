package com.saine.pixeltune.data.lyrics.parser

import com.saine.pixeltune.data.model.Lyrics
import com.saine.pixeltune.data.model.LyricsAttribution
import com.saine.pixeltune.data.model.SyncLevel
import com.saine.pixeltune.data.model.SyncedLine
import com.saine.pixeltune.data.model.SyncedWord

/**
 * Lightweight zero-dependency parser for LRCLIB's open YAML-based Lyricsfile 1.0 format.
 * Handles `metadata.instrumental`, `lines[].text/start_ms/end_ms/words[]`, and `plain`.
 */
object LyricsFileYamlParser {

    fun looksLikeLyricsFile(content: String): Boolean {
        val head = content.take(400)
        return head.contains("version:") && (head.contains("lines:") || head.contains("metadata:"))
    }

    fun parse(
        yaml: String,
        attribution: LyricsAttribution? = null
    ): Lyrics? {
        if (yaml.isBlank()) return null

        val rawLines = yaml.lines()
        var instrumental = false
        val syncedLines = mutableListOf<SyncedLine>()
        val plainLines = mutableListOf<String>()

        var section = ""
        var inPlainBlock = false
        var plainIndent = 0
        var inWords = false
        var wordsIndent = 0

        var lineText: String? = null
        var lineStartMs: Int? = null
        var lineEndMs: Int? = null
        var lineWords = mutableListOf<SyncedWord>()

        var wordText: String? = null
        var wordStartMs: Int? = null
        var wordEndMs: Int? = null

        fun flushWord() {
            val wt = wordText
            val ws = wordStartMs
            if (wt != null && ws != null) {
                val endsWithSpace = wt.endsWith(" ") || wt.endsWith("\t")
                val cleaned = wt.trim()
                if (cleaned.isNotEmpty()) {
                    lineWords.add(
                        SyncedWord(
                            time = ws,
                            word = cleaned,
                            endTime = wordEndMs,
                            endsWithSpace = endsWithSpace
                        )
                    )
                }
            }
            wordText = null
            wordStartMs = null
            wordEndMs = null
        }

        fun flushLine() {
            flushWord()
            val text = lineText?.trim()
            val start = lineStartMs
            if (!text.isNullOrEmpty() && start != null) {
                val wordsFinal = finalizeWordEnds(lineWords, lineEndMs)
                syncedLines.add(
                    SyncedLine(
                        time = start,
                        endTime = lineEndMs ?: wordsFinal.lastOrNull()?.endTime,
                        line = text,
                        words = wordsFinal.takeIf { it.isNotEmpty() }
                    )
                )
            }
            lineText = null
            lineStartMs = null
            lineEndMs = null
            lineWords = mutableListOf()
            inWords = false
        }

        for (raw in rawLines) {
            val trimmedEnd = raw.trimEnd('\r')
            val stripped = trimmedEnd.trimStart()
            if (stripped.isEmpty() && !inPlainBlock) continue
            if (stripped.startsWith("#") && !inPlainBlock) continue

            val indent = trimmedEnd.length - stripped.length

            if (inPlainBlock) {
                if (indent > plainIndent || stripped.isEmpty()) {
                    if (stripped.isNotEmpty()) plainLines.add(stripped)
                    continue
                } else {
                    inPlainBlock = false
                }
            }

            if (indent == 0 && !stripped.startsWith("-")) {
                when {
                    stripped.startsWith("metadata:") -> {
                        flushLine()
                        section = "metadata"
                        continue
                    }
                    stripped.startsWith("lines:") -> {
                        flushLine()
                        section = "lines"
                        continue
                    }
                    stripped.startsWith("plain:") -> {
                        flushLine()
                        section = "plain"
                        val after = stripped.removePrefix("plain:").trim()
                        if (after == "|" || after == ">") {
                            inPlainBlock = true
                            plainIndent = indent
                        } else if (after.isNotEmpty()) {
                            plainLines.add(unquoteYaml(after))
                        }
                        continue
                    }
                    else -> {
                        flushLine()
                        section = ""
                    }
                }
            }

            when (section) {
                "metadata" -> {
                    if (stripped.startsWith("instrumental:")) {
                        val value = stripped.removePrefix("instrumental:").trim()
                        instrumental = value.equals("true", ignoreCase = true)
                    }
                }
                "lines" -> {
                    if (inWords && indent <= wordsIndent && !stripped.startsWith("-")) {
                        // Staying in words block only for nested keys deeper than wordsIndent.
                        val isNewLineItem = indent <= 2 && stripped.startsWith("-")
                        if (isNewLineItem || indent < wordsIndent) {
                            flushWord()
                            inWords = false
                        }
                    }

                    if (stripped.startsWith("- ") && (!inWords || indent <= 2)) {
                        if (inWords) {
                            flushWord()
                            inWords = false
                        }
                        flushLine()
                        val rest = stripped.removePrefix("- ").trim()
                        applyLineField(rest, { lineText = it }, { lineStartMs = it }, { lineEndMs = it }) {
                            inWords = true
                            wordsIndent = indent
                        }
                    } else if (inWords && stripped.startsWith("- ")) {
                        flushWord()
                        val rest = stripped.removePrefix("- ").trim()
                        applyWordField(rest, { wordText = it }, { wordStartMs = it }, { wordEndMs = it })
                    } else if (inWords) {
                        applyWordField(stripped, { wordText = it }, { wordStartMs = it }, { wordEndMs = it })
                    } else if (stripped.startsWith("words:")) {
                        inWords = true
                        wordsIndent = indent
                    } else {
                        applyLineField(stripped, { lineText = it }, { lineStartMs = it }, { lineEndMs = it }) {
                            inWords = true
                            wordsIndent = indent
                        }
                    }
                }
            }
        }
        flushLine()

        if (instrumental && syncedLines.isEmpty() && plainLines.isEmpty()) {
            return Lyrics(
                plain = emptyList(),
                synced = emptyList(),
                areFromRemote = attribution != null,
                syncLevel = SyncLevel.PLAIN,
                isInstrumental = true,
                attribution = attribution
            )
        }

        if (syncedLines.isEmpty() && plainLines.isEmpty()) return null
        val sorted = syncedLines.sortedBy { it.time }
        val hasTrueWords = sorted.any { it.hasTrueWordTimings() }
        val level = when {
            hasTrueWords -> SyncLevel.WORD
            sorted.isNotEmpty() -> SyncLevel.LINE
            else -> SyncLevel.PLAIN
        }
        return Lyrics(
            plain = plainLines.ifEmpty { sorted.map { it.line } },
            synced = sorted.takeIf { it.isNotEmpty() },
            areFromRemote = attribution != null,
            syncLevel = level,
            isInstrumental = instrumental,
            attribution = attribution
        )
    }

    private fun applyLineField(
        kv: String,
        onText: (String) -> Unit,
        onStart: (Int) -> Unit,
        onEnd: (Int) -> Unit,
        onWordsStart: () -> Unit
    ) {
        when {
            kv.startsWith("text:") -> onText(unquoteYaml(kv.removePrefix("text:").trim()))
            kv.startsWith("start_ms:") -> kv.removePrefix("start_ms:").trim().toIntOrNull()?.let(onStart)
            kv.startsWith("end_ms:") -> kv.removePrefix("end_ms:").trim().toIntOrNull()?.let(onEnd)
            kv.startsWith("words:") -> onWordsStart()
        }
    }

    private fun applyWordField(
        kv: String,
        onText: (String) -> Unit,
        onStart: (Int) -> Unit,
        onEnd: (Int) -> Unit
    ) {
        when {
            kv.startsWith("text:") -> onText(unquoteYaml(kv.removePrefix("text:").trim()))
            kv.startsWith("start_ms:") -> kv.removePrefix("start_ms:").trim().toIntOrNull()?.let(onStart)
            kv.startsWith("end_ms:") -> kv.removePrefix("end_ms:").trim().toIntOrNull()?.let(onEnd)
        }
    }

    private fun finalizeWordEnds(words: List<SyncedWord>, lineEndMs: Int?): List<SyncedWord> {
        if (words.isEmpty()) return emptyList()
        val out = words.toMutableList()
        for (i in out.indices) {
            val w = out[i]
            val resolvedEnd = w.endTime ?: if (i < out.lastIndex) {
                maxOf(w.time + 1, out[i + 1].time)
            } else {
                lineEndMs?.let { maxOf(w.time + 1, it) }
            }
            out[i] = w.copy(
                endTime = resolvedEnd,
                endsWithSpace = if (i == out.lastIndex) false else w.endsWithSpace
            )
        }
        return out
    }

    private fun unquoteYaml(raw: String): String {
        val trimmed = raw.trim()
        return when {
            trimmed.length >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"") ->
                trimmed.substring(1, trimmed.length - 1)
                    .replace("\\\"", "\"")
                    .replace("\\\\", "\\")
                    .replace("\\n", "\n")
                    .replace("\\t", "\t")
            trimmed.length >= 2 && trimmed.startsWith("'") && trimmed.endsWith("'") ->
                trimmed.substring(1, trimmed.length - 1).replace("''", "'")
            else -> trimmed
        }
    }
}
