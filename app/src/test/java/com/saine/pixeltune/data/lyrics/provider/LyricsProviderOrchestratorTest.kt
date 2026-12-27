package com.saine.pixeltune.data.lyrics.provider

import com.saine.pixeltune.data.model.Lyrics
import com.saine.pixeltune.data.model.LyricsFormat
import com.saine.pixeltune.data.model.SyncLevel
import com.saine.pixeltune.data.model.SyncedLine
import com.saine.pixeltune.data.model.SyncedWord
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsProviderOrchestratorTest {

    private val query = LyricsTrackQuery(
        songId = "song_1",
        title = "Track",
        artist = "Artist",
        durationMs = 180_000L
    )

    private fun lineCandidate(providerId: String): LyricsCandidate = LyricsCandidate(
        providerId = providerId,
        lyrics = Lyrics(
            synced = listOf(SyncedLine(1000, "Line one", endTime = 2000)),
            syncLevel = SyncLevel.LINE
        ),
        rawContent = "[00:01.00]Line one",
        rawFormat = LyricsFormat.LRC,
        matchedTitle = "Track",
        matchedArtist = "Artist",
        matchedDurationSec = 180,
        matchScore = 95
    )

    private fun syllableCandidate(providerId: String): LyricsCandidate = LyricsCandidate(
        providerId = providerId,
        lyrics = Lyrics(
            synced = listOf(
                SyncedLine(
                    time = 1000,
                    line = "Line one",
                    endTime = 2000,
                    words = listOf(
                        SyncedWord(1000, "Line ", 1400),
                        SyncedWord(1400, "one", 2000)
                    )
                )
            ),
            syncLevel = SyncLevel.SYLLABLE
        ),
        rawContent = "<tt/>",
        rawFormat = LyricsFormat.TTML,
        matchedTitle = "Track",
        matchedArtist = "Artist",
        matchedDurationSec = 180,
        matchScore = 95
    )

    @Test
    fun fetchBest_holdsBrieflyAndUpgradesFromLineToSyllable() = runBlocking {
        val fastLine = object : LyricsProvider {
            override val id = "lrclib"
            override val displayName = "LRCLIB"
            override suspend fun fetchBest(query: LyricsTrackQuery): LyricsCandidate = lineCandidate(id)
            override suspend fun searchCandidates(query: LyricsTrackQuery): List<LyricsCandidate> = listOf(lineCandidate(id))
        }
        val slowerSyllable = object : LyricsProvider {
            override val id = "lyricsplus"
            override val displayName = "LyricsPlus"
            override suspend fun fetchBest(query: LyricsTrackQuery): LyricsCandidate {
                delay(120)
                return syllableCandidate(id)
            }
            override suspend fun searchCandidates(query: LyricsTrackQuery): List<LyricsCandidate> = listOf(syllableCandidate(id))
        }

        val orchestrator = LyricsProviderOrchestrator(mapOf(fastLine.id to fastLine, slowerSyllable.id to slowerSyllable))
        val result = orchestrator.fetchBest(
            query = query,
            orderCsv = "lrclib,lyricsplus",
            tier2Enabled = false,
            preferWordSync = true
        )

        val best = requireNotNull(result.best)
        assertEquals("lyricsplus", best.providerId)
        assertEquals(SyncLevel.SYLLABLE, best.lyrics.syncLevel)
    }

    @Test
    fun fetchBest_marksTransientErrorWhenProviderThrows() = runBlocking {
        val failingProvider = object : LyricsProvider {
            override val id = "lrclib"
            override val displayName = "LRCLIB"
            override suspend fun fetchBest(query: LyricsTrackQuery): LyricsCandidate? {
                throw TransientLyricsError("HTTP 429")
            }
            override suspend fun searchCandidates(query: LyricsTrackQuery): List<LyricsCandidate> = emptyList()
        }
        val orchestrator = LyricsProviderOrchestrator(mapOf(failingProvider.id to failingProvider))
        val result = orchestrator.fetchBest(
            query = query,
            orderCsv = "lrclib",
            tier2Enabled = false,
            preferWordSync = true
        )
        assertNull(result.best)
        assertTrue(result.hadTransientError)
    }

    @Test
    fun orderedEnabledProviders_excludesTier2UnlessOptedIn() {
        val t1 = object : LyricsProvider {
            override val id = "lrclib"
            override val displayName = "LRCLIB"
            override suspend fun fetchBest(query: LyricsTrackQuery): LyricsCandidate? = null
            override suspend fun searchCandidates(query: LyricsTrackQuery): List<LyricsCandidate> = emptyList()
        }
        val t2 = object : LyricsProvider {
            override val id = "kugou"
            override val displayName = "KuGou"
            override val tier = ProviderTier.TIER_2_OPT_IN
            override suspend fun fetchBest(query: LyricsTrackQuery): LyricsCandidate? = null
            override suspend fun searchCandidates(query: LyricsTrackQuery): List<LyricsCandidate> = emptyList()
        }
        val orchestrator = LyricsProviderOrchestrator(mapOf(t1.id to t1, t2.id to t2))
        assertEquals(listOf("lrclib"), orchestrator.orderedEnabledProviders("lrclib,kugou", tier2Enabled = false).map { it.id })
        assertEquals(listOf("lrclib", "kugou"), orchestrator.orderedEnabledProviders("lrclib,kugou", tier2Enabled = true).map { it.id })
    }
}
