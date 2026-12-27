package com.saine.pixeltune.data.lyrics.provider

import com.saine.pixeltune.data.model.LyricsAttribution
import com.saine.pixeltune.data.model.LyricsFormat
import com.saine.pixeltune.data.model.LyricsProviderIds
import com.saine.pixeltune.utils.LyricsUtils
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

/**
 * SimpMusic community lyrics API (`api-lyrics.simpmusic.org/v1/`).
 * Fast direct lookup by YouTube videoId with `richSyncLyrics` (word-level Enhanced LRC) support.
 */
class SimpMusicProvider(
    private val client: OkHttpClient,
    private val rateLimitTracker: RateLimitTracker,
    private val baseUrl: String = "https://api-lyrics.simpmusic.org/v1/"
) : LyricsProvider {

    companion object {
        private const val HOST_KEY = "api-lyrics.simpmusic.org"
        private const val CLIENT_UA = "SimpMusicLyrics/1.0"
        private const val SEARCH_LIMIT = 10
    }

    override val id: String = LyricsProviderIds.SIMP_MUSIC
    override val displayName: String = "SimpMusic"

    override suspend fun fetchBest(query: LyricsTrackQuery): LyricsCandidate? {
        val youtubeId = query.youtubeId?.takeIf { it.isNotBlank() }
        if (youtubeId != null) {
            fetchEntries(youtubeId)
                ?.let { pickBestEntry(it, query, videoIdKeyed = true, fallbackVideoId = youtubeId) }
                ?.let { return it }
        }
        return searchCandidates(query).firstOrNull()
    }

    override suspend fun searchCandidates(query: LyricsTrackQuery): List<LyricsCandidate> {
        val searchText = listOf(query.artist, query.title).filter { it.isNotBlank() }.joinToString(" ")
        if (searchText.isBlank()) return emptyList()

        val searchBody = LyricsHttpHelper.getString(
            client = client,
            rateLimitTracker = rateLimitTracker,
            url = "${baseUrl.trimEnd('/')}/search?q=${LyricsHttpHelper.encodeQuery(searchText)}&limit=$SEARCH_LIMIT",
            hostKey = HOST_KEY,
            headers = mapOf("User-Agent" to CLIENT_UA, "Accept" to "application/json")
        )
        val arr = extractDataArray(searchBody) ?: return emptyList()
        val results = mutableListOf<LyricsCandidate>()
        for (i in 0 until arr.length()) {
            val entry = arr.optJSONObject(i) ?: continue
            parseEntry(entry, query, videoIdKeyed = false, fallbackVideoId = null)
                ?.takeIf { it.matchScore >= TrackMatcher.MIN_AUTO_SCORE }
                ?.let(results::add)
        }
        return results.sortedByDescending {
            TrackMatcher.compositeScore(it, query, providerOrderIndex = 0, preferWordSync = true)
        }
    }

    private suspend fun fetchEntries(videoId: String): JSONArray? {
        val body = LyricsHttpHelper.getString(
            client = client,
            rateLimitTracker = rateLimitTracker,
            url = "${baseUrl.trimEnd('/')}/${LyricsHttpHelper.encodeQuery(videoId)}",
            hostKey = HOST_KEY,
            headers = mapOf("User-Agent" to CLIENT_UA, "Accept" to "application/json")
        )
        return extractDataArray(body)
    }

    private fun extractDataArray(body: String?): JSONArray? {
        if (body.isNullOrBlank()) return null
        val trimmed = body.trim()
        if (trimmed.startsWith("[")) {
            return runCatching { JSONArray(trimmed) }.getOrNull()
        }
        val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
        return root.optJSONArray("data")
    }

    private fun pickBestEntry(
        entries: JSONArray,
        query: LyricsTrackQuery,
        videoIdKeyed: Boolean,
        fallbackVideoId: String?
    ): LyricsCandidate? {
        val candidates = mutableListOf<LyricsCandidate>()
        for (i in 0 until entries.length()) {
            val obj = entries.optJSONObject(i) ?: continue
            parseEntry(obj, query, videoIdKeyed, fallbackVideoId)?.let(candidates::add)
        }
        return candidates.maxByOrNull {
            TrackMatcher.compositeScore(it, query, providerOrderIndex = 0, preferWordSync = true)
        }
    }

    private fun parseEntry(
        entry: JSONObject,
        query: LyricsTrackQuery,
        videoIdKeyed: Boolean,
        fallbackVideoId: String?
    ): LyricsCandidate? {
        val richSync = entry.optString("richSyncLyrics", "").takeIf { it.isNotBlank() }
        val synced = entry.optString("syncedLyrics", "").takeIf { it.isNotBlank() }
        val plain = entry.optString("plainLyric", entry.optString("plainLyrics", "")).takeIf { it.isNotBlank() }
        val raw = richSync ?: synced ?: plain ?: return null

        val videoId = entry.optString("videoId", fallbackVideoId.orEmpty()).trim()
        val contributor = entry.optString("contributor", "").trim().ifEmpty { null }
        val attribution = LyricsAttribution(
            providerId = id,
            providerName = displayName,
            providerUrl = if (videoId.isNotEmpty()) "https://lyrics.simpmusic.org/#/video/$videoId" else "https://lyrics.simpmusic.org",
            contributorName = contributor
        )

        val parsed = LyricsUtils.parseLyrics(raw, attribution).copy(areFromRemote = true)
        if (!TrackMatcher.isUsableLyrics(parsed)) return null

        val format = when {
            richSync != null -> LyricsFormat.ELRC
            synced != null -> LyricsFormat.LRC
            else -> LyricsFormat.PLAIN
        }
        val title = entry.optString("songTitle", entry.optString("title", "")).trim().ifEmpty { null }
        val artist = entry.optString("artistName", entry.optString("artist", "")).trim().ifEmpty { null }
        val duration = entry.optInt("durationSeconds", entry.optInt("duration", 0)).takeIf { it > 0 }
        val score = if (title != null) {
            TrackMatcher.scoreMetadata(title, artist, duration, query)
        } else if (videoIdKeyed) {
            TrackMatcher.VIDEO_ID_TRUST_SCORE
        } else {
            TrackMatcher.NEUTRAL_BLIND_SCORE
        }

        return LyricsCandidate(
            providerId = id,
            lyrics = parsed,
            rawContent = raw,
            rawFormat = format,
            matchedTitle = title,
            matchedArtist = artist,
            matchedDurationSec = duration,
            videoIdKeyed = videoIdKeyed,
            matchScore = score
        )
    }
}
