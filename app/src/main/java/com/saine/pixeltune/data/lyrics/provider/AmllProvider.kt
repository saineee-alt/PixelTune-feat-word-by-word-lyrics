package com.saine.pixeltune.data.lyrics.provider

import com.saine.pixeltune.data.lyrics.parser.TtmlParser
import com.saine.pixeltune.data.model.LyricsAttribution
import com.saine.pixeltune.data.model.LyricsFormat
import com.saine.pixeltune.data.model.LyricsProviderIds
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

/**
 * AMLL TTML DB (`api.amll.dev`) provider serving community-authored syllable-synced TTML.
 * Particularly strong for J-Pop, K-Pop, CJK, anime, and popular international releases.
 */
class AmllProvider(
    private val client: OkHttpClient,
    private val rateLimitTracker: RateLimitTracker,
    private val baseUrl: String = "https://api.amll.dev/v1/lyrics"
) : LyricsProvider {

    companion object {
        private const val HOST_KEY = "api.amll.dev"
        private const val MIN_INTERVAL_MS = 500L
    }

    override val id: String = LyricsProviderIds.AMLL
    override val displayName: String = "AMLL"
    override val isBlind: Boolean = true

    override suspend fun fetchBest(query: LyricsTrackQuery): LyricsCandidate? {
        if (!query.hasTitleAndArtist) return null
        val artist = TrackMatcher.primaryArtist(query.artist).ifBlank { query.artist }
        val candidates = searchHits(query.title, artist, query)
            .ifEmpty {
                val cleanTitle = TrackMatcher.cleanTitle(query.title)
                if (cleanTitle != query.title && cleanTitle.isNotBlank()) {
                    searchHits(cleanTitle, artist, query)
                } else emptyList()
            }
        val best = candidates.firstOrNull() ?: return null
        return fetchById(best, query)
    }

    override suspend fun searchCandidates(query: LyricsTrackQuery): List<LyricsCandidate> {
        if (!query.hasTitleAndArtist) return emptyList()
        val artist = TrackMatcher.primaryArtist(query.artist).ifBlank { query.artist }
        return searchHits(query.title, artist, query)
            .take(3)
            .mapNotNull { hit -> runCatching { fetchById(hit, query) }.getOrNull() }
    }

    private data class AmllHit(
        val id: Long,
        val title: String,
        val artist: String,
        val filePath: String?,
        val score: Int
    )

    private suspend fun searchHits(
        title: String,
        artist: String,
        query: LyricsTrackQuery
    ): List<AmllHit> {
        val url = "${baseUrl.trimEnd('/')}/search" +
            "?musicName=${LyricsHttpHelper.encodeQuery(title)}" +
            "&artistName=${LyricsHttpHelper.encodeQuery(artist)}"
        val body = LyricsHttpHelper.getString(
            client = client,
            rateLimitTracker = rateLimitTracker,
            url = url,
            hostKey = HOST_KEY,
            minIntervalMs = MIN_INTERVAL_MS,
            headers = mapOf("Accept" to "application/json")
        ) ?: return emptyList()

        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val arr: JSONArray = root.optJSONArray("data")
            ?: root.optJSONArray("results")
            ?: return emptyList()

        val hits = mutableListOf<AmllHit>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val lyricId = obj.optLong("id", -1L)
            if (lyricId < 0L) continue
            val hitTitle = obj.optString("musicName", obj.optString("title", "")).trim()
            val hitArtist = obj.optString("artistName", obj.optString("artist", "")).trim()
            val filePath = obj.optString("path", "")
                .ifBlank { obj.optString("file", "") }
                .ifBlank { obj.optString("filename", "") }
                .ifBlank { obj.optString("filePath", "") }
                .ifBlank { null }
            val score = if (hitTitle.isNotEmpty()) {
                TrackMatcher.scoreMetadata(hitTitle, hitArtist, null, query, strictDuration = false)
            } else {
                TrackMatcher.NEUTRAL_BLIND_SCORE
            }
            if (score >= TrackMatcher.MIN_AUTO_SCORE) {
                hits.add(AmllHit(lyricId, hitTitle, hitArtist, filePath, score))
            }
        }
        return hits.sortedByDescending { it.score }
    }

    private suspend fun fetchById(hit: AmllHit, query: LyricsTrackQuery): LyricsCandidate? {
        val body = LyricsHttpHelper.getString(
            client = client,
            rateLimitTracker = rateLimitTracker,
            url = "${baseUrl.trimEnd('/')}/get?id=${hit.id}&format=ttml",
            hostKey = HOST_KEY,
            minIntervalMs = MIN_INTERVAL_MS,
            headers = mapOf("Accept" to "application/json")
        ) ?: return null

        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val data = root.optJSONObject("data") ?: root
        val ttml = data.optString("content", "")
            .ifBlank { data.optString("ttml", "") }
            .ifBlank { data.optString("lyrics", "") }
            .ifBlank { return null }

        val file = data.optString("path", "")
            .ifBlank { data.optString("file", "") }
            .ifBlank { data.optString("filename", "") }
            .ifBlank { hit.filePath.orEmpty() }
        val sourceUrl = if (file.isNotEmpty()) {
            "https://amlldb.bikonoo.com/view-lyric.html?file=${LyricsHttpHelper.encodeQuery(file)}"
        } else {
            "https://amlldb.bikonoo.com"
        }

        val attribution = LyricsAttribution(
            providerId = id,
            providerName = displayName,
            providerUrl = sourceUrl
        )
        val parsed = TtmlParser.parse(ttml, attribution) ?: return null
        return LyricsCandidate(
            providerId = id,
            lyrics = parsed,
            rawContent = ttml,
            rawFormat = LyricsFormat.TTML,
            matchedTitle = hit.title.ifBlank { null },
            matchedArtist = hit.artist.ifBlank { null },
            isBlind = false,
            matchScore = hit.score
        )
    }
}
