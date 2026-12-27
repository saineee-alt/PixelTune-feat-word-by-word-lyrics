package com.saine.pixeltune.data.lyrics.provider

import com.saine.pixeltune.data.lyrics.parser.LyricsPlusJsonParser
import com.saine.pixeltune.data.lyrics.parser.TtmlParser
import com.saine.pixeltune.data.model.LyricsAttribution
import com.saine.pixeltune.data.model.LyricsFormat
import com.saine.pixeltune.data.model.LyricsProviderIds
import okhttp3.OkHttpClient

/**
 * LyricsPlus (YouLyPlus / KPoe) multi-mirror provider.
 * Fetches Apple Music-grade TTML from `/v1/ttml/get` with `/v2/lyrics/get` JSON fallback,
 * using `%20` query encoding across the three public community mirrors.
 */
class LyricsPlusProvider(
    private val client: OkHttpClient,
    private val rateLimitTracker: RateLimitTracker,
    private val hosts: List<String> = DEFAULT_HOSTS
) : LyricsProvider {

    companion object {
        val DEFAULT_HOSTS = listOf(
            "https://lyricsplus.prjktla.my.id",
            "https://lyricsplus.binimum.org",
            "https://lyricsplus.prjktla.workers.dev"
        )
        private const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/127.0.0.0 Safari/537.36"
    }

    override val id: String = LyricsProviderIds.LYRICS_PLUS
    override val displayName: String = "LyricsPlus"
    override val isBlind: Boolean = true

    override suspend fun fetchBest(query: LyricsTrackQuery): LyricsCandidate? {
        if (!query.hasTitleAndArtist) return null
        val params = buildParams(query)
        val headers = mapOf("User-Agent" to BROWSER_UA)
        var lastTransient: TransientLyricsError? = null

        for (host in hosts) {
            val base = host.trimEnd('/')
            val hostKey = "lyricsplus:$base"
            // 1. Prefer TTML endpoint
            try {
                val ttmlBody = LyricsHttpHelper.getString(
                    client = client,
                    rateLimitTracker = rateLimitTracker,
                    url = "$base/v1/ttml/get?$params",
                    hostKey = hostKey,
                    headers = headers + ("Accept" to "application/ttml+xml, application/xml, text/xml, */*")
                )
                if (!ttmlBody.isNullOrBlank()) {
                    val attr = LyricsAttribution(
                        providerId = id,
                        providerName = displayName,
                        providerUrl = "https://github.com/ibratabian17/YouLyPlus"
                    )
                    TtmlParser.parse(ttmlBody, attr)?.let { parsed ->
                        return LyricsCandidate(
                            providerId = id,
                            lyrics = parsed,
                            rawContent = ttmlBody,
                            rawFormat = LyricsFormat.TTML,
                            isBlind = true,
                            matchScore = TrackMatcher.NEUTRAL_BLIND_SCORE
                        )
                    }
                }
            } catch (e: TransientLyricsError) {
                lastTransient = e
                continue
            }

            // 2. Fallback to v2 JSON endpoint on the same mirror
            try {
                val jsonBody = LyricsHttpHelper.getString(
                    client = client,
                    rateLimitTracker = rateLimitTracker,
                    url = "$base/v2/lyrics/get?$params",
                    hostKey = hostKey,
                    headers = headers + ("Accept" to "application/json")
                )
                if (!jsonBody.isNullOrBlank()) {
                    val attr = LyricsAttribution(
                        providerId = id,
                        providerName = displayName,
                        providerUrl = "https://github.com/ibratabian17/YouLyPlus"
                    )
                    LyricsPlusJsonParser.parse(jsonBody, attr)?.let { parsed ->
                        return LyricsCandidate(
                            providerId = id,
                            lyrics = parsed,
                            rawContent = jsonBody,
                            rawFormat = LyricsFormat.LYRICSPLUS_JSON,
                            isBlind = true,
                            matchScore = TrackMatcher.NEUTRAL_BLIND_SCORE
                        )
                    }
                }
            } catch (e: TransientLyricsError) {
                lastTransient = e
            }
        }

        if (lastTransient != null) throw lastTransient
        return null
    }

    override suspend fun searchCandidates(query: LyricsTrackQuery): List<LyricsCandidate> {
        return listOfNotNull(fetchBest(query))
    }

    private fun buildParams(query: LyricsTrackQuery): String = buildString {
        append("title=").append(LyricsHttpHelper.encodeQueryPercent20(query.title))
        append("&artist=").append(LyricsHttpHelper.encodeQueryPercent20(query.artist))
        if (query.album.isNotBlank()) {
            append("&album=").append(LyricsHttpHelper.encodeQueryPercent20(query.album))
        }
        if (query.durationSeconds > 0) {
            append("&duration=").append(query.durationSeconds)
        }
    }
}
