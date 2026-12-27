package com.saine.pixeltune.data.lyrics.provider

import com.saine.pixeltune.data.model.Lyrics
import com.saine.pixeltune.data.model.LyricsFormat
import com.saine.pixeltune.data.model.SyncLevel
import com.saine.pixeltune.data.model.SyncedLine
import com.saine.pixeltune.data.model.SyncedWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackMatcherTest {

    @Test
    fun cleanTitle_stripsOfficialVideoAndBracketJunk() {
        assertEquals(
            "Midnight Rain",
            TrackMatcher.cleanTitle("Midnight Rain (Official Music Video) [HD]")
        )
    }

    @Test
    fun scoreMetadata_rejectsSlowedOrRemixMismatch() {
        val query = LyricsTrackQuery(
            songId = "1",
            title = "Blinding Lights",
            artist = "The Weeknd",
            durationMs = 200_000L
        )
        val mismatchScore = TrackMatcher.scoreMetadata(
            query = query,
            candidateTitle = "Blinding Lights (Slowed + Reverb)",
            candidateArtist = "The Weeknd",
            candidateDurationSec = 200
        )
        val exactScore = TrackMatcher.scoreMetadata(
            query = query,
            candidateTitle = "Blinding Lights",
            candidateArtist = "The Weeknd",
            candidateDurationSec = 200
        )
        assertTrue("Expected mismatch ($mismatchScore) to be rejected (< 0)", mismatchScore < 0)
        assertTrue("Expected exact ($exactScore) to be strongly positive (> 8)", exactScore > 8)
    }

    @Test
    fun hasTrueWordTimings_rejectsDegenerateWholeLineSingleWord() {
        val degenerate = SyncedLine(
            time = 1000,
            endTime = 3000,
            line = "Hello world",
            words = listOf(SyncedWord(time = 1000, endTime = 3000, word = "Hello world"))
        )
        val trueWord = SyncedLine(
            time = 1000,
            endTime = 3000,
            line = "Hello world",
            words = listOf(
                SyncedWord(time = 1000, endTime = 1800, word = "Hello "),
                SyncedWord(time = 1900, endTime = 2900, word = "world")
            )
        )
        assertFalse(degenerate.hasTrueWordTimings())
        assertTrue(trueWord.hasTrueWordTimings())
    }

    @Test
    fun compositeScore_prefersSyllableOverLineSyncAtSameMetadataScore() {
        val lineLyrics = Lyrics(
            synced = listOf(SyncedLine(1000, "Hello world", endTime = 2000)),
            syncLevel = SyncLevel.LINE
        )
        val syllableLyrics = Lyrics(
            synced = listOf(
                SyncedLine(
                    time = 1000,
                    line = "Hello world",
                    endTime = 2000,
                    words = listOf(
                        SyncedWord(1000, "Hel", 1300),
                        SyncedWord(1300, "lo ", 1600),
                        SyncedWord(1600, "world", 2000)
                    )
                )
            ),
            syncLevel = SyncLevel.SYLLABLE
        )
        val query = LyricsTrackQuery(songId = "1", title = "Hello", artist = "Artist", durationMs = 120_000L)
        val lineCand = LyricsCandidate("lrclib", lineLyrics, "", LyricsFormat.LRC, matchScore = 90)
        val syllCand = LyricsCandidate("lyricsplus", syllableLyrics, "", LyricsFormat.TTML, matchScore = 90)
        assertTrue(
            TrackMatcher.compositeScore(syllCand, query, providerOrderIndex = 0, preferWordSync = true) >
                TrackMatcher.compositeScore(lineCand, query, providerOrderIndex = 0, preferWordSync = true)
        )
    }

    @Test
    fun buildDerivedVariants_generatesCleanedVariantForDecoratedTitle() {
        val query = LyricsTrackQuery(
            songId = "yt1",
            title = "Song Name (Official Audio) ft. Guest",
            artist = "Main Artist",
            durationMs = 180_000L
        )
        val variants = TrackMatcher.buildDerivedVariants(query)
        assertTrue(variants.isNotEmpty())
        assertTrue(variants.any { it.query.title.contains("Song Name") && !it.query.title.contains("Official") })
    }
}
