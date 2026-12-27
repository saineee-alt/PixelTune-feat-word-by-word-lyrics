package com.saine.pixeltune.data.lyrics.provider

import com.saine.pixeltune.data.lyrics.parser.TtmlParser
import com.saine.pixeltune.data.model.LyricsAttribution
import com.saine.pixeltune.data.model.LyricsFormat
import com.saine.pixeltune.data.model.LyricsProviderIds
import okhttp3.OkHttpClient
import org.json.JSONObject

/**
 * Better Lyrics (`api.betterlyrics.org`) TTML mirror provider.
 */
class BetterLyricsProvider(
    private val client: OkHttpClient,
    private val rateLimitTracker: RateLimitTracker,
    private val baseUrl: String = "https://api.betterlyrics.org/getLyrics"
) : LyricsProvider {

    companion object {
        private const val HOST_KEY = "api.betterlyrics.org"
    }

    override val id: String = LyricsProviderIds.BETTER_LYRICS
    override val displayName: String = "Better Lyrics"
    override val isBlind: Boolean = true

    override suspend fun fetchBest(query: LyricsTrackQuery): LyricsCandidate? {
        if (!query.hasTitleAndArtist) return null
        val url = buildString {
            append(baseUrl.trimEnd('/'))
            append("?s=").append(LyricsHttpHelper.encodeQuery(query.title))
            append("&a=").append(LyricsHttpHelper.encodeQuery(query.artist))
            if (query.durationSeconds > 0) append("&d=").append(query.durationSeconds)
            if (query.album.isNotBlank()) append("&al=").append(LyricsHttpHelper.encodeQuery(query.album))
        }
        val body = LyricsHttpHelper.getString(
            client = client,
            rateLimitTracker = rateLimitTracker,
            url = url,
            hostKey = HOST_KEY,
            headers = mapOf("Accept" to "application/json")
        ) ?: return null

        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val ttml = root.optString("ttml", "").takeIf { it.isNotBlank() } ?: return null
        val attribution = LyricsAttribution(
            providerId = id,
            providerName = displayName,
            providerUrl = "https://better-lyrics.boidu.dev"
        )
        val parsed = TtmlParser.parse(ttml, attribution) ?: return null
        return LyricsCandidate(
            providerId = id,
            lyrics = parsed,
            rawContent = ttml,
            rawFormat = LyricsFormat.TTML,
            isBlind = true,
            matchScore = TrackMatcher.NEUTRAL_BLIND_SCORE
        )
    }

    override suspend fun searchCandidates(query: LyricsTrackQuery): List<LyricsCandidate> {
        return listOfNotNull(fetchBest(query))
    }
}
