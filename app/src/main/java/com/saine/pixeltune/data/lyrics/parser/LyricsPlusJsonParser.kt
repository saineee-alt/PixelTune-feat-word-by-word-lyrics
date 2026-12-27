package com.saine.pixeltune.data.lyrics.parser

import com.saine.pixeltune.data.model.Lyrics
import com.saine.pixeltune.data.model.LyricsAttribution
import com.saine.pixeltune.data.model.SyncLevel
import com.saine.pixeltune.data.model.SyncedLine
import com.saine.pixeltune.data.model.SyncedWord
import org.json.JSONArray
import org.json.JSONObject

/**
 * Parser for LyricsPlus / YouLyPlus JSON payloads (`/v2/lyrics/get`).
 */
object LyricsPlusJsonParser {

    fun parse(
        jsonText: String,
        attribution: LyricsAttribution? = null
    ): Lyrics? {
        if (jsonText.isBlank()) return null
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        val array = root.optJSONArray("lyrics") ?: return null
        if (array.length() == 0) return null

        val metadata = root.optJSONObject("metadata")
        val upstreamSource = metadata?.optString("source", "")?.takeIf {
            it.isNotBlank() && !it.equals("lyricsplus", ignoreCase = true)
        }
        val songwriters = buildList {
            metadata?.optJSONArray("songwriters")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(::add)
                }
            }
        }

        val parsedLines = mutableListOf<SyncedLine>()
        val personAgents = LinkedHashSet<String>()

        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val lineStart = obj.optInt("time", -1)
            if (lineStart < 0) continue
            val lineDur = obj.optInt("duration", 0).coerceAtLeast(0)
            val lineEnd = if (lineDur > 0) lineStart + lineDur else null
            val fallbackText = obj.optString("text", "").trim()
            val element = obj.optJSONObject("element")
            val singer = element?.optString("singer", "")?.trim()?.ifEmpty { null }
            val songPart = element?.optString("songPart", "")?.trim()?.ifEmpty { null }
            val isBg = element?.optBoolean("isBackground", false) == true
            if (singer != null && !singer.equals("v1000", true) && !singer.equals("v2000", true)) {
                personAgents.add(singer)
            }
            val isDuet = singer != null &&
                personAgents.size > 1 &&
                singer != personAgents.first() &&
                !singer.equals("v1000", true) &&
                !singer.equals("v2000", true)

            val translation = obj.optJSONObject("translation")?.optString("text", "")?.trim()?.ifEmpty { null }
            val lineTranslit = obj.optJSONObject("transliteration")?.optString("text", "")?.trim()?.ifEmpty { null }

            val sylArray: JSONArray? = obj.optJSONArray("syllabus") ?: obj.optJSONArray("syllables")
            val words = mutableListOf<SyncedWord>()
            val textBuf = StringBuilder()
            var wordGroup = 0

            if (sylArray != null && sylArray.length() > 0) {
                for (j in 0 until sylArray.length()) {
                    val syl = sylArray.optJSONObject(j) ?: continue
                    val start = syl.optInt("time", -1)
                    if (start < 0) continue
                    val dur = syl.optInt("duration", 0).coerceAtLeast(0)
                    val end = start + dur
                    val rawWord = syl.optString("text", "")
                    val endsWithSpace = rawWord.endsWith(" ") || rawWord.endsWith("\t")
                    val clean = if (isBg) rawWord.trim('(', ')', '（', '）', ' ', '\t') else rawWord.trim()
                    if (clean.isEmpty()) continue
                    words.add(
                        SyncedWord(
                            time = start,
                            word = clean,
                            endTime = maxOf(start + 1, end),
                            endsWithSpace = endsWithSpace,
                            romanization = syl.optString("transliteration", "").trim().ifEmpty { null },
                            wordGroup = wordGroup
                        )
                    )
                    textBuf.append(clean)
                    if (endsWithSpace && j < sylArray.length() - 1) {
                        textBuf.append(' ')
                        wordGroup++
                    }
                }
            }

            if (words.isNotEmpty()) {
                words[words.lastIndex] = words.last().copy(endsWithSpace = false)
            }
            val finalText = textBuf.toString().trim().ifEmpty { fallbackText }
            if (finalText.isEmpty()) continue

            parsedLines.add(
                SyncedLine(
                    time = lineStart,
                    endTime = lineEnd ?: words.lastOrNull()?.endTime,
                    line = finalText,
                    words = words.takeIf { it.isNotEmpty() },
                    agentId = singer,
                    isBackground = isBg,
                    isDuet = isDuet,
                    translation = translation,
                    romanization = lineTranslit,
                    songPart = songPart
                )
            )
        }

        if (parsedLines.isEmpty()) return null
        val sorted = parsedLines.sortedWith(compareBy({ it.time }, { it.isBackground }))
        val hasTrueWords = sorted.any { it.hasTrueWordTimings() }
        val hasSyllables = hasTrueWords && sorted.any { line ->
            val w = line.words ?: return@any false
            w.size > 1 && w.zipWithNext().any { (a, b) ->
                !a.endsWithSpace && !TtmlParser.isContinuousCjk(a.word) && a.wordGroup == b.wordGroup
            }
        }
        val level = when {
            hasSyllables -> SyncLevel.SYLLABLE
            hasTrueWords -> SyncLevel.WORD
            else -> SyncLevel.LINE
        }
        val finalAttribution = attribution?.copy(
            upstreamSource = upstreamSource ?: attribution.upstreamSource,
            songwriters = songwriters.ifEmpty { attribution.songwriters }
        )
        return Lyrics(
            plain = sorted.filterNot { it.isBackground }.map { it.line },
            synced = sorted,
            areFromRemote = attribution != null,
            syncLevel = level,
            attribution = finalAttribution
        )
    }
}
