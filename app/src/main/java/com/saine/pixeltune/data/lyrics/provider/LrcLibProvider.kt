package com.saine.pixeltune.data.lyrics.provider

import com.saine.pixeltune.data.lyrics.parser.LyricsFileYamlParser
import com.saine.pixeltune.data.model.LyricsAttribution
import com.saine.pixeltune.data.model.LyricsFormat
import com.saine.pixeltune.data.model.LyricsProviderIds
import com.saine.pixeltune.data.network.lyrics.LrcLibApiService
import com.saine.pixeltune.data.network.lyrics.LrcLibResponse
import com.saine.pixeltune.utils.LyricsUtils
import kotlinx.coroutines.delay
import retrofit2.HttpException
import java.io.IOException
import kotlin.math.roundToInt

/**
 * Upgraded LRCLIB provider that prefers word-synced `lyricsfile` YAML payloads when
 * `hasWordSync == true`, falls back to `syncedLyrics`/`plainLyrics`, and honors Retry-After
 * cooldowns with randomized jitter.
 */
class LrcLibProvider(
    private val apiService: LrcLibApiService,
    private val rateLimitTracker: RateLimitTracker
) : LyricsProvider {

    companion object {
        private const val HOST_KEY = "lrclib.net"
        private const val MIN_INTERVAL_MS = 250L
    }

    override val id: String = LyricsProviderIds.LRCLIB
    override val displayName: String = "LRCLIB"

    override suspend fun fetchBest(query: LyricsTrackQuery): LyricsCandidate? {
        if (!query.hasTitleAndArtist) return null
        val exact = safeCall {
            apiService.getLyrics(
                trackName = query.title,
                artistName = query.artist,
                albumName = query.album,
                duration = query.durationSeconds
            )
        }?.let { toCandidate(it, query) }

        if (exact != null && exact.lyrics.syncLevel.rank >= 2) {
            return exact
        }

        val searched = searchCandidates(query).firstOrNull()
        if (exact == null) return searched
        if (searched == null) return exact
        return if (searched.lyrics.syncLevel.rank > exact.lyrics.syncLevel.rank) searched else exact
    }

    override suspend fun searchCandidates(query: LyricsTrackQuery): List<LyricsCandidate> {
        val cleanTitle = TrackMatcher.cleanTitle(query.title).ifBlank { query.title }
        val cleanArtist = TrackMatcher.primaryArtist(query.artist).ifBlank { query.artist }
        val responses = mutableListOf<LrcLibResponse>()

        val primary = safeCall {
            apiService.searchLyrics(trackName = cleanTitle, artistName = cleanArtist)
        }
        if (!primary.isNullOrEmpty()) responses.addAll(primary)

        if (responses.isEmpty()) {
            val combined = listOf(cleanArtist, cleanTitle).filter { it.isNotBlank() }.joinToString(" ")
            val fallback = safeCall { apiService.searchLyrics(query = combined) }
            if (!fallback.isNullOrEmpty()) responses.addAll(fallback)
        }

        return responses
            .distinctBy { it.id }
            .mapNotNull { toCandidate(it, query) }
            .filter { it.matchScore >= TrackMatcher.MIN_AUTO_SCORE || query.durationMs <= 0L }
            .sortedByDescending {
                TrackMatcher.compositeScore(it, query, providerOrderIndex = 0, preferWordSync = true)
            }
    }

    private fun toCandidate(response: LrcLibResponse, query: LyricsTrackQuery): LyricsCandidate? {
        val attribution = LyricsAttribution(
            providerId = id,
            providerName = displayName,
            providerUrl = "https://lrclib.net"
        )
        val rawFormat: LyricsFormat
        val rawContent: String
        val parsed = when {
            response.hasWordSync && !response.lyricsfile.isNullOrBlank() -> {
                rawFormat = LyricsFormat.LYRICSFILE
                rawContent = response.lyricsfile
                LyricsFileYamlParser.parse(response.lyricsfile, attribution)
                    ?: fallbackParse(response, attribution)?.also { /* handled below */ }
            }
            response.instrumental -> {
                rawFormat = LyricsFormat.PLAIN
                rawContent = ""
                com.saine.pixeltune.data.model.Lyrics(
                    plain = emptyList(),
                    synced = emptyList(),
                    areFromRemote = true,
                    isInstrumental = true,
                    attribution = attribution
                )
            }
            !response.syncedLyrics.isNullOrBlank() -> {
                rawFormat = LyricsFormat.LRC
                rawContent = response.syncedLyrics
                LyricsUtils.parseLyrics(response.syncedLyrics, attribution).copy(areFromRemote = true)
            }
            !response.plainLyrics.isNullOrBlank() -> {
                rawFormat = LyricsFormat.PLAIN
                rawContent = response.plainLyrics
                LyricsUtils.parseLyrics(response.plainLyrics, attribution).copy(areFromRemote = true)
            }
            else -> return null
        } ?: return null

        if (!TrackMatcher.isUsableLyrics(parsed)) return null

        val score = TrackMatcher.scoreMetadata(
            candidateTitle = response.trackName ?: response.name,
            candidateArtist = response.artistName,
            candidateDurationSec = response.duration.roundToInt().takeIf { it > 0 },
            query = query,
            strictDuration = query.durationMs > 0L
        )
        return LyricsCandidate(
            providerId = id,
            lyrics = parsed,
            rawContent = rawContent,
            rawFormat = rawFormat,
            matchedTitle = response.trackName ?: response.name,
            matchedArtist = response.artistName,
            matchedDurationSec = response.duration.roundToInt().takeIf { it > 0 },
            matchScore = score
        )
    }

    private fun fallbackParse(
        response: LrcLibResponse,
        attribution: LyricsAttribution
    ) = (response.syncedLyrics ?: response.plainLyrics)?.takeIf { it.isNotBlank() }
        ?.let { LyricsUtils.parseLyrics(it, attribution).copy(areFromRemote = true) }

    private suspend fun <T> safeCall(block: suspend () -> T?): T? {
        if (rateLimitTracker.isRateLimited(HOST_KEY)) {
            throw TransientLyricsError("LRCLIB rate-limited (${rateLimitTracker.remainingCooldownMs(HOST_KEY)}ms left)")
        }
        val waitMs = rateLimitTracker.reserveDelayMs(HOST_KEY, MIN_INTERVAL_MS)
        if (waitMs > 0L) delay(waitMs)
        return try {
            block()
        } catch (e: HttpException) {
            when (e.code()) {
                404 -> null
                429, 503 -> {
                    val header = e.response()?.headers()?.get("Retry-After")
                    val backoff = rateLimitTracker.recordRateLimit(HOST_KEY, header)
                    throw TransientLyricsError("LRCLIB HTTP ${e.code()}, retry in ${backoff}ms", e)
                }
                in 500..599 -> throw TransientLyricsError("LRCLIB HTTP ${e.code()}", e)
                else -> null
            }
        } catch (e: IOException) {
            throw TransientLyricsError("LRCLIB network error: ${e.message}", e)
        }
    }
}
