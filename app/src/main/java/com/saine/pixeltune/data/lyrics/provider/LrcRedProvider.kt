package com.saine.pixeltune.data.lyrics.provider

import com.saine.pixeltune.data.lyrics.parser.TtmlParser
import com.saine.pixeltune.data.model.LyricsAttribution
import com.saine.pixeltune.data.model.LyricsFormat
import com.saine.pixeltune.data.model.LyricsProviderIds
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

/**
 * lrc.red provider serving word- and syllable-synced TTML matched via ISRC.
 * Honors identifying User-Agent, Retry-After cooldowns, and clickable lrc.red attribution.
 */
class LrcRedProvider(
    private val client: OkHttpClient,
    private val rateLimitTracker: RateLimitTracker,
    private val baseUrl: String = "https://lrc.red"
) : LyricsProvider {

    companion object {
        private const val HOST_KEY = "lrc.red"
        private const val MAX_CANDIDATES = 5
    }

    override val id: String = LyricsProviderIds.LRC_RED
    override val displayName: String = "lrc.red"

    override suspend fun fetchBest(query: LyricsTrackQuery): LyricsCandidate? {
        if (!query.isrc.isNullOrBlank()) {
            loadByIsrc(query.isrc, query)?.let { return it }
        }
        val hits = findHits(query)
        val best = hits.firstOrNull() ?: return null
        return loadByIsrc(best.isrc, query, best)
    }

    override suspend fun searchCandidates(query: LyricsTrackQuery): List<LyricsCandidate> {
        val hits = findHits(query).take(MAX_CANDIDATES)
        return hits.mapNotNull { hit ->
            runCatching { loadByIsrc(hit.isrc, query, hit) }.getOrNull()
        }
    }

    private data class SearchHit(
        val isrc: String,
        val title: String,
        val artist: String,
        val durationSec: Int,
        val score: Int
    )

    private suspend fun findHits(query: LyricsTrackQuery): List<SearchHit> {
        if (query.title.isBlank()) return emptyList()
        val matchUrl = buildUrl("/match.json", "track", query)
        val matchHits = requestHits(matchUrl, query)
        if (matchHits.isNotEmpty()) return matchHits

        val cleaned = TrackMatcher.cleanTitle(query.title)
        if (cleaned.isNotBlank() && !cleaned.equals(query.title, ignoreCase = true)) {
            val cleanedHits = requestHits(buildUrl("/match.json", "track", query.copy(title = cleaned)), query)
            if (cleanedHits.isNotEmpty()) return cleanedHits
        }

        val searchHits = requestHits(buildUrl("/search.json", "q", query), query)
        if (searchHits.isNotEmpty()) return searchHits

        return if (cleaned.isNotBlank() && !cleaned.equals(query.title, ignoreCase = true)) {
            requestHits(buildUrl("/search.json", "q", query.copy(title = cleaned)), query)
        } else {
            emptyList()
        }
    }

    private suspend fun requestHits(url: String, query: LyricsTrackQuery): List<SearchHit> {
        val body = LyricsHttpHelper.getString(
            client = client,
            rateLimitTracker = rateLimitTracker,
            url = url,
            hostKey = HOST_KEY,
            minIntervalMs = 250L,
            headers = mapOf("Accept" to "application/json")
        ) ?: return emptyList()

        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val arr: JSONArray = root.optJSONArray("hits") ?: return emptyList()
        val results = mutableListOf<SearchHit>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val isrc = obj.optString("isrc", "").trim()
            if (isrc.isEmpty()) continue
            val title = obj.optString("title", obj.optString("track", "")).trim()
            val artist = obj.optString("artist", "").trim()
            val durationSec = obj.optInt("duration", 0)
            val score = TrackMatcher.scoreMetadata(title, artist, durationSec.takeIf { it > 0 }, query)
            if (score >= TrackMatcher.MIN_AUTO_SCORE) {
                results.add(SearchHit(isrc, title, artist, durationSec, score))
            }
        }
        return results.sortedByDescending { it.score }
    }

    private suspend fun loadByIsrc(
        isrc: String,
        query: LyricsTrackQuery,
        hit: SearchHit? = null
    ): LyricsCandidate? {
        val cleanIsrc = isrc.trim()
        val songUrl = "$baseUrl/s/${LyricsHttpHelper.encodeQuery(cleanIsrc)}"
        val ttmlBody = LyricsHttpHelper.getString(
            client = client,
            rateLimitTracker = rateLimitTracker,
            url = "$songUrl.ttml",
            hostKey = HOST_KEY,
            minIntervalMs = 200L,
            headers = mapOf("Accept" to "application/ttml+xml, application/xml, text/xml, */*")
        ) ?: return null

        val attribution = LyricsAttribution(
            providerId = id,
            providerName = displayName,
            providerUrl = songUrl
        )
        val parsed = TtmlParser.parse(ttmlBody, attribution) ?: return null
        return LyricsCandidate(
            providerId = id,
            lyrics = parsed,
            rawContent = ttmlBody,
            rawFormat = LyricsFormat.TTML,
            matchedTitle = hit?.title,
            matchedArtist = hit?.artist,
            matchedDurationSec = hit?.durationSec?.takeIf { it > 0 },
            matchScore = hit?.score ?: TrackMatcher.scoreMetadata(query.title, query.artist, query.durationSeconds, query)
        )
    }

    private fun buildUrl(path: String, titleKey: String, query: LyricsTrackQuery): String = buildString {
        append(baseUrl.trimEnd('/')).append(path)
        append('?').append(titleKey).append('=').append(LyricsHttpHelper.encodeQuery(query.title))
        if (query.artist.isNotBlank()) {
            append("&artist=").append(LyricsHttpHelper.encodeQuery(query.artist))
        }
    }
}
