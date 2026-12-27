package com.saine.pixeltune.data.lyrics.provider

import com.saine.pixeltune.data.lyrics.parser.TtmlParser
import com.saine.pixeltune.data.model.Lyrics
import com.saine.pixeltune.data.model.LyricsAttribution
import com.saine.pixeltune.data.model.LyricsFormat
import com.saine.pixeltune.data.model.LyricsProviderIds
import com.saine.pixeltune.utils.LyricsUtils
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

/**
 * Unison (Better Lyrics crowdsourced DB) provider.
 * Uses `?v={youtubeId}` fast path when available and falls back to metadata lookup / search.
 *
 * **Unison Community License 1.0 compliance**: Always populates clickable `providerUrl`
 * (`https://unison.betterlyrics.org/song/<videoId>`) AND `contributorName` / `contributorUrl`
 * (`https://unison.betterlyrics.org/curator/<keyId>`).
 */
class UnisonProvider(
    private val client: OkHttpClient,
    private val rateLimitTracker: RateLimitTracker,
    private val baseUrl: String = "https://unison.betterlyrics.org/lyrics"
) : LyricsProvider {

    companion object {
        private const val HOST_KEY = "unison.betterlyrics.org"
        private const val SEARCH_LIMIT = 10
    }

    override val id: String = LyricsProviderIds.UNISON
    override val displayName: String = "Unison"

    override suspend fun fetchBest(query: LyricsTrackQuery): LyricsCandidate? {
        val youtubeId = query.youtubeId?.takeIf { it.isNotBlank() }
        if (youtubeId != null) {
            fetchByParams(
                url = buildLookupUrl(videoId = youtubeId, query = query),
                query = query,
                videoIdKeyed = true,
                fallbackVideoId = youtubeId
            )?.let { return it }
        }

        if (!query.hasTitleAndArtist) return null
        return fetchByParams(
            url = buildLookupUrl(videoId = null, query = query),
            query = query,
            videoIdKeyed = false,
            fallbackVideoId = youtubeId
        ) ?: searchCandidates(query).firstOrNull()
    }

    override suspend fun searchCandidates(query: LyricsTrackQuery): List<LyricsCandidate> {
        val youtubeId = query.youtubeId?.takeIf { it.isNotBlank() }
        val results = mutableListOf<LyricsCandidate>()

        if (youtubeId != null) {
            val variantsBody = LyricsHttpHelper.getString(
                client = client,
                rateLimitTracker = rateLimitTracker,
                url = "${baseUrl.trimEnd('/')}/variants/${LyricsHttpHelper.encodeQuery(youtubeId)}",
                hostKey = HOST_KEY,
                headers = mapOf("Accept" to "application/json")
            )
            parseDataArray(variantsBody)?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { item ->
                        parseEntry(item, query, videoIdKeyed = true, fallbackVideoId = youtubeId)?.let(results::add)
                    }
                }
            }
            if (results.isNotEmpty()) return results
        }

        if (!query.hasTitleAndArtist) return emptyList()
        val searchUrl = buildString {
            append(baseUrl.trimEnd('/')).append("/search")
            append("?song=").append(LyricsHttpHelper.encodeQuery(query.title))
            append("&artist=").append(LyricsHttpHelper.encodeQuery(query.artist))
            append("&limit=").append(SEARCH_LIMIT)
        }
        val body = LyricsHttpHelper.getString(
            client = client,
            rateLimitTracker = rateLimitTracker,
            url = searchUrl,
            hostKey = HOST_KEY,
            headers = mapOf("Accept" to "application/json")
        )
        val arr = parseDataArray(body) ?: return emptyList()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            parseEntry(obj, query, videoIdKeyed = false, fallbackVideoId = null)
                ?.takeIf { it.matchScore >= TrackMatcher.MIN_AUTO_SCORE }
                ?.let(results::add)
        }
        return results.sortedByDescending {
            TrackMatcher.compositeScore(it, query, providerOrderIndex = 0, preferWordSync = true)
        }
    }

    private suspend fun fetchByParams(
        url: String,
        query: LyricsTrackQuery,
        videoIdKeyed: Boolean,
        fallbackVideoId: String?
    ): LyricsCandidate? {
        val body = LyricsHttpHelper.getString(
            client = client,
            rateLimitTracker = rateLimitTracker,
            url = url,
            hostKey = HOST_KEY,
            headers = mapOf("Accept" to "application/json")
        ) ?: return null
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (root.has("success") && !root.optBoolean("success", true)) return null
        val data = root.optJSONObject("data") ?: root
        return parseEntry(data, query, videoIdKeyed, fallbackVideoId)
    }

    private fun parseEntry(
        obj: JSONObject,
        query: LyricsTrackQuery,
        videoIdKeyed: Boolean,
        fallbackVideoId: String?
    ): LyricsCandidate? {
        val rawLyrics = obj.optString("lyrics", "")
            .ifBlank { obj.optString("ttml", "") }
            .ifBlank { return null }

        val videoId = obj.optString("videoId", obj.optString("video_id", ""))
            .trim()
            .ifEmpty { fallbackVideoId.orEmpty() }
        val lyricsId = obj.optLong("id", 0L)
        val songUrl = if (videoId.isNotEmpty()) {
            val base = "https://unison.betterlyrics.org/song/$videoId"
            if (lyricsId > 0L) "$base?variantId=$lyricsId" else base
        } else {
            "https://unison.betterlyrics.org"
        }

        val submitterObj = obj.optJSONObject("submitter")
        val contributorName = submitterObj?.optString("displayName", "")?.trim()?.ifEmpty { null }
            ?: obj.optString("submitterName", "").trim().ifEmpty { null }
        val submitterKeyId = submitterObj?.optString("keyId", "")?.trim()?.ifEmpty { null }
        val contributorUrl = submitterKeyId?.let { "https://unison.betterlyrics.org/curator/$it" }

        val attribution = LyricsAttribution(
            providerId = id,
            providerName = displayName,
            providerUrl = songUrl,
            contributorName = contributorName,
            contributorUrl = contributorUrl
        )

        val format: LyricsFormat
        val parsed: Lyrics? = if (TtmlParser.looksLikeTtml(rawLyrics)) {
            format = LyricsFormat.TTML
            TtmlParser.parse(rawLyrics, attribution)
        } else {
            format = if (rawLyrics.contains(Regex("<\\d{2}:\\d{2}\\.\\d{2,3}>"))) LyricsFormat.ELRC else LyricsFormat.LRC
            LyricsUtils.parseLyrics(rawLyrics, attribution).copy(areFromRemote = true)
        }
        if (parsed == null || !TrackMatcher.isUsableLyrics(parsed)) return null

        val matchedTitle = obj.optString("song", obj.optString("title", "")).trim().ifEmpty { null }
        val matchedArtist = obj.optString("artist", "").trim().ifEmpty { null }
        val matchedDuration = obj.optInt("duration", 0).takeIf { it > 0 }
        val computedScore = if (matchedTitle != null) {
            TrackMatcher.scoreMetadata(matchedTitle, matchedArtist, matchedDuration, query)
        } else if (videoIdKeyed) {
            TrackMatcher.VIDEO_ID_TRUST_SCORE
        } else {
            TrackMatcher.NEUTRAL_BLIND_SCORE
        }

        return LyricsCandidate(
            providerId = id,
            lyrics = parsed,
            rawContent = rawLyrics,
            rawFormat = format,
            matchedTitle = matchedTitle,
            matchedArtist = matchedArtist,
            matchedDurationSec = matchedDuration,
            videoIdKeyed = videoIdKeyed,
            matchScore = computedScore
        )
    }

    private fun parseDataArray(body: String?): JSONArray? {
        if (body.isNullOrBlank()) return null
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (root.has("success") && !root.optBoolean("success", true)) return null
        return root.optJSONArray("data")
    }

    private fun buildLookupUrl(videoId: String?, query: LyricsTrackQuery): String = buildString {
        append(baseUrl.trimEnd('/')).append('?')
        val parts = mutableListOf<String>()
        if (!videoId.isNullOrBlank()) parts.add("v=${LyricsHttpHelper.encodeQuery(videoId)}")
        if (query.title.isNotBlank()) parts.add("song=${LyricsHttpHelper.encodeQuery(query.title)}")
        if (query.artist.isNotBlank()) parts.add("artist=${LyricsHttpHelper.encodeQuery(query.artist)}")
        if (query.album.isNotBlank()) parts.add("album=${LyricsHttpHelper.encodeQuery(query.album)}")
        if (query.durationSeconds > 0) parts.add("duration=${query.durationSeconds}")
        if (!query.isrc.isNullOrBlank()) parts.add("isrc=${LyricsHttpHelper.encodeQuery(query.isrc)}")
        append(parts.joinToString("&"))
    }
}
