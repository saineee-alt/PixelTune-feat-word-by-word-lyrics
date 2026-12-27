package com.saine.pixeltune.data.lyrics.provider

import com.saine.pixeltune.data.model.Lyrics
import com.saine.pixeltune.data.model.LyricsFormat
import com.saine.pixeltune.data.model.Song
import kotlinx.coroutines.delay
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder

enum class ProviderTier {
    TIER_1_DEFAULT,
    TIER_2_OPT_IN
}

data class LyricsTrackQuery(
    val songId: String,
    val title: String,
    val artist: String,
    val album: String = "",
    val durationMs: Long = 0L,
    val youtubeId: String? = null,
    val isrc: String? = null
) {
    val durationSeconds: Int
        get() = (durationMs / 1000L).toInt().coerceAtLeast(0)

    val hasTitleAndArtist: Boolean
        get() = title.isNotBlank() && artist.isNotBlank()

    companion object {
        fun fromSong(song: Song): LyricsTrackQuery {
            val resolvedYoutubeId = song.youtubeId?.takeIf { it.isNotBlank() }
                ?: if (song.contentUriString.startsWith("youtube://")) {
                    song.contentUriString.removePrefix("youtube://").substringBefore('?').substringBefore('/').takeIf { it.isNotBlank() }
                } else null
            return LyricsTrackQuery(
                songId = song.id,
                title = song.title.trim(),
                artist = song.displayArtist.trim().takeUnless { it.equals("<unknown>", ignoreCase = true) }.orEmpty(),
                album = song.album.trim().takeUnless { it.equals("<unknown>", ignoreCase = true) }.orEmpty(),
                durationMs = song.duration,
                youtubeId = resolvedYoutubeId
            )
        }
    }
}

data class LyricsCandidate(
    val providerId: String,
    val lyrics: Lyrics,
    val rawContent: String,
    val rawFormat: LyricsFormat,
    val matchedTitle: String? = null,
    val matchedArtist: String? = null,
    val matchedDurationSec: Int? = null,
    val videoIdKeyed: Boolean = false,
    val isBlind: Boolean = false,
    val matchScore: Int = 0,
    val variantPenalty: Int = 0
)

/**
 * Thrown when a provider temporarily cannot respond due to rate limiting, timeout, or 5xx.
 * Orchestrator MUST NOT persist transient failures into the negative ("not found") cache.
 */
class TransientLyricsError(message: String, cause: Throwable? = null) : IOException(message, cause)

interface LyricsProvider {
    val id: String
    val displayName: String
    val tier: ProviderTier get() = ProviderTier.TIER_1_DEFAULT
    val isBlind: Boolean get() = false
    val supportsManualSearch: Boolean get() = true

    suspend fun fetchBest(query: LyricsTrackQuery): LyricsCandidate?
    suspend fun searchCandidates(query: LyricsTrackQuery): List<LyricsCandidate>
}

/**
 * Lightweight shared HTTP helper used by all OkHttp-backed lyrics providers.
 * Honors per-host rate limiting, spacing, Retry-After cooldowns, and clean error differentiation.
 */
internal object LyricsHttpHelper {

    fun encodeQuery(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name())

    /** Encodes spaces as `%20` (required by LyricsPlus / KPoe). */
    fun encodeQueryPercent20(value: String): String =
        encodeQuery(value).replace("+", "%20")

    suspend fun getString(
        client: OkHttpClient,
        rateLimitTracker: RateLimitTracker,
        url: String,
        hostKey: String,
        minIntervalMs: Long = 0L,
        headers: Map<String, String> = emptyMap()
    ): String? {
        if (rateLimitTracker.isRateLimited(hostKey)) {
            throw TransientLyricsError("Rate-limited for $hostKey (${rateLimitTracker.remainingCooldownMs(hostKey)}ms left)")
        }
        val spacingMs = rateLimitTracker.reserveDelayMs(hostKey, minIntervalMs)
        if (spacingMs > 0L) delay(spacingMs)

        val requestBuilder = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> requestBuilder.header(k, v) }

        val response = try {
            client.newCall(requestBuilder.build()).execute()
        } catch (e: IOException) {
            throw TransientLyricsError("Network error contacting $hostKey: ${e.message}", e)
        }

        return response.use { resp ->
            when {
                resp.code == 429 || resp.code == 503 -> {
                    val waitMs = rateLimitTracker.recordRateLimit(
                        hostKey = hostKey,
                        retryAfterHeader = resp.header("Retry-After"),
                        defaultWaitMs = if (resp.code == 503) 5_000L else 60_000L
                    )
                    throw TransientLyricsError("HTTP ${resp.code} from $hostKey, backing off ${waitMs}ms")
                }
                resp.code == 404 || resp.code == 204 -> null
                resp.code in 500..599 -> throw TransientLyricsError("HTTP ${resp.code} server error from $hostKey")
                !resp.isSuccessful -> null
                else -> resp.body.string().takeIf { it.isNotBlank() }
            }
        }
    }
}
