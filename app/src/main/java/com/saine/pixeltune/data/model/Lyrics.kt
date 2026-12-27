package com.saine.pixeltune.data.model

import kotlinx.serialization.Serializable

/**
 * Granularity of lyric synchronization. Higher [rank] wins ties in provider racing.
 */
@Serializable
enum class SyncLevel(val rank: Int, val label: String) {
    PLAIN(0, "Plain"),
    LINE(1, "Line"),
    WORD(2, "Word"),
    SYLLABLE(3, "Syllable")
}

/**
 * Raw container format of a cached or imported lyrics payload.
 */
@Serializable
enum class LyricsFormat {
    PLAIN,
    LRC,
    ELRC,
    TTML,
    LYRICSFILE,
    KRC,
    LYRICSPLUS_JSON
}

/**
 * Source attribution shown at the end of the lyrics list.
 * Required by Unison Community License 1.0 (Unison + submitter link) and lrc.red.
 */
@Serializable
data class LyricsAttribution(
    val providerId: String,
    val providerName: String,
    val providerUrl: String? = null,
    val contributorName: String? = null,
    val contributorUrl: String? = null,
    val upstreamSource: String? = null,
    val songwriters: List<String> = emptyList()
)

/**
 * Data model for song lyrics, supporting plain, line-synced, word-synced, and
 * Apple Music-style syllable-synced tracks with duet/background vocals and attribution.
 *
 * @param plain Unsynced lines.
 * @param synced Timed lines in ascending order of [SyncedLine.time].
 * @param areFromRemote True when fetched from an online provider rather than local/embedded.
 * @param syncLevel Effective synchronization granularity verified via [SyncedLine.hasTrueWordTimings].
 * @param isInstrumental True when the source explicitly marks the track as instrumental.
 * @param attribution Provider, submitter/curator, upstream source, and songwriter metadata.
 * @param offsetMs Intrinsic offset parsed from the lyrics document (e.g. TTML lyricOffset or [offset:]).
 */
@Serializable
data class Lyrics(
    val plain: List<String>? = null,
    val synced: List<SyncedLine>? = null,
    val areFromRemote: Boolean = false,
    val syncLevel: SyncLevel = if (synced?.any { it.hasTrueWordTimings() } == true) {
        SyncLevel.WORD
    } else if (!synced.isNullOrEmpty()) {
        SyncLevel.LINE
    } else {
        SyncLevel.PLAIN
    },
    val isInstrumental: Boolean = false,
    val attribution: LyricsAttribution? = null,
    val offsetMs: Int = 0
)

@Serializable
data class SyncedLine(
    val time: Int,
    val line: String,
    val words: List<SyncedWord>? = null, // Null if line-synced only
    val endTime: Int? = null,
    val agentId: String? = null,         // "v1" lead left, "v2" duet right, "v1000"/"v2000" centered
    val isBackground: Boolean = false,
    val isDuet: Boolean = false,
    val translation: String? = null,
    val romanization: String? = null,
    val songPart: String? = null         // Optional section label e.g. "Verse 1", "Chorus"
) {
    /** Whether this vocal belongs to Apple Music's centered group/other agent. */
    val isCentered: Boolean
        get() = agentId.equals("v1000", ignoreCase = true) ||
            agentId.equals("v2000", ignoreCase = true)

    /** Latest known vocal end time across the line and its final word/syllable. */
    fun effectiveEndTimeMs(): Int? {
        val lastWordEnd = words?.lastOrNull { it.endTime != null }?.endTime
        return when {
            lastWordEnd != null && endTime != null -> maxOf(lastWordEnd, endTime)
            lastWordEnd != null -> lastWordEnd
            else -> endTime
        }
    }

    /**
     * Returns true only when [words] carries genuine per-word timing distinct from the line span.
     * Rejects degenerate single-word entries whose start/end mirror the whole line (as seen in
     * Morphe's `LyricsLine.hasWordTimings()`).
     */
    fun hasTrueWordTimings(): Boolean {
        val wordList = words ?: return false
        if (wordList.isEmpty()) return false
        if (wordList.size == 1) {
            val single = wordList[0]
            val singleEnd = single.endTime ?: return false
            if (singleEnd <= single.time) return false
            val sameText = single.word.filterNot { it.isWhitespace() }
                .equals(line.filterNot { it.isWhitespace() }, ignoreCase = true)
            return if (sameText) {
                single.time != time || singleEnd != endTime
            } else {
                true
            }
        }
        return wordList.any { word ->
            val wordEnd = word.endTime
            val validSpan = if (wordEnd != null) wordEnd > word.time else true
            validSpan && (word.time != time || (wordEnd != null && wordEnd != endTime))
        }
    }
}

@Serializable
data class SyncedWord(
    val time: Int,
    val word: String,
    val endTime: Int? = null,
    val endsWithSpace: Boolean = false,
    val romanization: String? = null,
    val ruby: String? = null,
    val wordGroup: Int = -1 // Groups multi-syllable fragments that belong to the same visual word
)