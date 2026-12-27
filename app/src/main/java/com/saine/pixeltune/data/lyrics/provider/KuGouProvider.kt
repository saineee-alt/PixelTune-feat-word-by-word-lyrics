package com.saine.pixeltune.data.lyrics.provider

import com.saine.pixeltune.data.lyrics.parser.KrcParser
import com.saine.pixeltune.data.model.LyricsAttribution
import com.saine.pixeltune.data.model.LyricsFormat
import com.saine.pixeltune.data.model.LyricsProviderIds
import okhttp3.OkHttpClient
import org.json.JSONObject
import kotlin.math.abs

/**
 * Opt-in Tier 2 KuGou KRC word-synced lyrics provider.
 * Uses public mobile search -> lyrics candidate search -> encrypted KRC download & inflate.
 */
class KuGouProvider(
    private val client: OkHttpClient,
    private val rateLimitTracker: RateLimitTracker
) : LyricsProvider {

    companion object {
        private const val HOST_KEY = "kugou.com"
        private const val SONG_SEARCH_URL =
            "https://mobiles.kugou.com/api/v3/search/song?version=10000&plat=0&correct=1&pagesize=10"
        private const val LYRICS_SEARCH_URL =
            "https://lyrics.kugou.com/search?ver=1&man=yes&client=mobi"
        private const val LYRICS_DOWNLOAD_URL =
            "https://lyrics.kugou.com/download?ver=1&client=pc&fmt=krc&charset=utf8"
    }

    override val id: String = LyricsProviderIds.KUGOU
    override val displayName: String = "KuGou"
    override val tier: ProviderTier = ProviderTier.TIER_2_OPT_IN

    override suspend fun fetchBest(query: LyricsTrackQuery): LyricsCandidate? {
        if (!query.hasTitleAndArtist) return null
        val song = resolveBestSong(query) ?: return null
        val candidates = fetchLyricEntries(song.hash, query.durationMs) ?: return null
        for (entry in candidates.take(3)) {
            downloadKrc(entry.id, entry.accessKey, song, query)?.let { return it }
        }
        return null
    }

    override suspend fun searchCandidates(query: LyricsTrackQuery): List<LyricsCandidate> {
        if (!query.hasTitleAndArtist) return emptyList()
        val song = resolveBestSong(query) ?: return emptyList()
        val entries = fetchLyricEntries(song.hash, query.durationMs) ?: return emptyList()
        return entries.take(3).mapNotNull { entry ->
            runCatching { downloadKrc(entry.id, entry.accessKey, song, query) }.getOrNull()
        }
    }

    private data class SongHit(val hash: String, val title: String, val artist: String, val durationSec: Int, val score: Int)
    private data class LyricEntry(val id: String, val accessKey: String)

    private suspend fun resolveBestSong(query: LyricsTrackQuery): SongHit? {
        val keyword = "${query.artist} ${query.title}".trim()
        val body = LyricsHttpHelper.getString(
            client = client,
            rateLimitTracker = rateLimitTracker,
            url = "$SONG_SEARCH_URL&keyword=${LyricsHttpHelper.encodeQuery(keyword)}",
            hostKey = HOST_KEY,
            minIntervalMs = 300L,
            headers = mapOf("Accept" to "application/json")
        ) ?: return null
        val info = runCatching { JSONObject(body) }.getOrNull()
            ?.optJSONObject("data")
            ?.optJSONArray("info") ?: return null
        val hits = mutableListOf<SongHit>()
        for (i in 0 until info.length()) {
            val obj = info.optJSONObject(i) ?: continue
            val hash = obj.optString("hash", "").takeIf { it.isNotBlank() } ?: continue
            val title = obj.optString("songname", obj.optString("songname_original", "")).trim()
            val artist = obj.optString("singername", "").trim()
            val dur = obj.optInt("duration", 0)
            val score = TrackMatcher.scoreMetadata(title, artist, dur.takeIf { it > 0 }, query)
            if (score >= TrackMatcher.MIN_AUTO_SCORE) {
                hits.add(SongHit(hash, title, artist, dur, score))
            }
        }
        return hits.maxByOrNull { it.score }
    }

    private suspend fun fetchLyricEntries(hash: String, durationMs: Long): List<LyricEntry>? {
        val durParam = if (durationMs > 0L) "&duration=$durationMs" else ""
        val body = LyricsHttpHelper.getString(
            client = client,
            rateLimitTracker = rateLimitTracker,
            url = "$LYRICS_SEARCH_URL&hash=${LyricsHttpHelper.encodeQuery(hash)}$durParam",
            hostKey = HOST_KEY,
            minIntervalMs = 200L,
            headers = mapOf("Accept" to "application/json")
        ) ?: return null
        val arr = runCatching { JSONObject(body) }.getOrNull()
            ?.optJSONArray("candidates") ?: return null
        val out = mutableListOf<Pair<Long, LyricEntry>>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val cid = obj.optString("id", "").takeIf { it.isNotBlank() } ?: continue
            val key = obj.optString("accesskey", "").takeIf { it.isNotBlank() } ?: continue
            val cDur = obj.optLong("duration", 0L)
            val diff = if (durationMs > 0L && cDur > 0L) abs(cDur - durationMs) else 0L
            out.add(diff to LyricEntry(cid, key))
        }
        return out.sortedBy { it.first }.map { it.second }.takeIf { it.isNotEmpty() }
    }

    private suspend fun downloadKrc(
        lyricId: String,
        accessKey: String,
        song: SongHit,
        query: LyricsTrackQuery
    ): LyricsCandidate? {
        val body = LyricsHttpHelper.getString(
            client = client,
            rateLimitTracker = rateLimitTracker,
            url = "$LYRICS_DOWNLOAD_URL&id=${LyricsHttpHelper.encodeQuery(lyricId)}&accesskey=${LyricsHttpHelper.encodeQuery(accessKey)}",
            hostKey = HOST_KEY,
            minIntervalMs = 200L,
            headers = mapOf("Accept" to "application/json")
        ) ?: return null
        val b64 = runCatching { JSONObject(body) }.getOrNull()
            ?.optString("content", "")
            ?.takeIf { it.isNotBlank() } ?: return null
        val decodedKrc = KrcParser.decodeBase64Payload(b64) ?: return null
        val attribution = LyricsAttribution(
            providerId = id,
            providerName = displayName,
            providerUrl = "https://www.kugou.com"
        )
        val parsed = KrcParser.parse(decodedKrc, attribution) ?: return null
        return LyricsCandidate(
            providerId = id,
            lyrics = parsed,
            rawContent = decodedKrc,
            rawFormat = LyricsFormat.KRC,
            matchedTitle = song.title,
            matchedArtist = song.artist,
            matchedDurationSec = song.durationSec.takeIf { it > 0 },
            matchScore = song.score
        )
    }
}
