package com.saine.pixeltune.data.lyrics.provider

import com.saine.pixeltune.data.model.Lyrics
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Scores lyric candidates and derives cleaned metadata variants inspired by Morphe's
 * `LyricsRequests` and `TrackVersion` helpers.
 */
object TrackMatcher {

    const val MIN_AUTO_SCORE = 2
    const val HIGH_MATCH_SCORE = 8
    const val VIDEO_ID_TRUST_SCORE = 10
    const val NEUTRAL_BLIND_SCORE = 6

    private val LEADING_TRACK_NUMBER = Regex("^\\s*\\d{1,3}[.\\-)\\s]+")
    private val NOISE_BRACKETS = Regex(
        "\\s*[\\(\\[](?:official(?:\\s+(?:music\\s+)?video|\\s+audio|\\s+lyric\\s+video|\\s+visualizer)?|" +
            "lyrics?(?:\\s+video)?|audio|visualizer|hd|4k|hq|explicit|clean|album\\s+version|original\\s+mix|" +
            "remaster(?:ed)?(?:\\s+\\d{4})?|bonus\\s+track|mono|stereo|feat\\.?[^)\\]]*|ft\\.?[^)\\]]*)[\\)\\]]",
        RegexOption.IGNORE_CASE
    )
    private val TRAILING_FEAT = Regex("\\s+(?:feat\\.?|ft\\.?|featuring|with)\\s+.+$", RegexOption.IGNORE_CASE)
    private val ARTIST_SPLIT = Regex("\\s*(?:,|&|;|/|\\bx\\b|\\bfeat\\.?\\b|\\bft\\.?\\b|\\bfeaturing\\b|\\band\\b)\\s*", RegexOption.IGNORE_CASE)
    private val NON_ALNUM = Regex("[^\\p{L}\\p{N}\\s]+")
    private val MULTI_WS = Regex("\\s+")
    private val MODIFIER_KEYWORDS = listOf(
        "slowed", "reverb", "remix", "sped up", "speed up", "nightcore",
        "acoustic", "live", "instrumental", "karaoke", "cover", "lofi", "lo-fi", "mashup"
    )

    data class QueryVariant(
        val query: LyricsTrackQuery,
        val penalty: Int
    )

    /**
     * Produces cleaned metadata fallback variants (original stays penalty=0; cleaned gets penalty=1..2).
     */
    fun buildDerivedVariants(query: LyricsTrackQuery): List<QueryVariant> {
        val variants = mutableListOf<QueryVariant>()
        val cleanTitle = cleanTitle(query.title)
        val cleanArtist = primaryArtist(query.artist)

        if (!cleanTitle.equals(query.title, ignoreCase = true) && cleanTitle.isNotBlank()) {
            variants.add(
                QueryVariant(
                    query = query.copy(title = cleanTitle),
                    penalty = 1
                )
            )
        }
        if (!cleanArtist.equals(query.artist, ignoreCase = true) && cleanArtist.isNotBlank()) {
            variants.add(
                QueryVariant(
                    query = query.copy(title = cleanTitle.ifBlank { query.title }, artist = cleanArtist),
                    penalty = 2
                )
            )
        }
        return variants.distinctBy { "${it.query.title.lowercase()}|${it.query.artist.lowercase()}" }
    }

    fun cleanTitle(raw: String): String {
        var result = raw.trim()
        result = LEADING_TRACK_NUMBER.replace(result, "")
        result = NOISE_BRACKETS.replace(result, "")
        result = TRAILING_FEAT.replace(result, "")
        // Trim trailing " - Remastered 2024" / " - Official Video"
        val dashIdx = result.indexOf(" - ")
        if (dashIdx > 0) {
            val suffix = result.substring(dashIdx + 3).lowercase()
            if (suffix.contains("remaster") || suffix.contains("official") ||
                suffix.contains("lyric") || suffix.contains("audio") ||
                suffix.contains("video") || suffix.contains("version")
            ) {
                result = result.substring(0, dashIdx)
            }
        }
        return result.replace(MULTI_WS, " ").trim()
    }

    fun primaryArtist(raw: String): String {
        return raw.split(ARTIST_SPLIT).firstOrNull()?.trim().orEmpty().ifBlank { raw.trim() }
    }

    fun normalize(raw: String): String {
        val nfd = Normalizer.normalize(raw.lowercase(), Normalizer.Form.NFD)
        val withoutMarks = buildString(nfd.length) {
            for (ch in nfd) {
                if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) append(ch)
            }
        }
        return NON_ALNUM.replace(withoutMarks, " ").replace(MULTI_WS, " ").trim()
    }

    /**
     * Scores a candidate metadata tuple against [query]. Returns negative when clearly mismatched
     * (e.g., remix/cover mismatch or >15 s duration mismatch).
     */
    fun scoreMetadata(
        candidateTitle: String?,
        candidateArtist: String?,
        candidateDurationSec: Int?,
        query: LyricsTrackQuery,
        strictDuration: Boolean = true
    ): Int {
        if (candidateTitle.isNullOrBlank()) return -1

        val qTitle = normalize(cleanTitle(query.title))
        val cTitle = normalize(cleanTitle(candidateTitle))
        if (qTitle.isEmpty() || cTitle.isEmpty()) return -1

        // Reject cover/remix/slowed mismatches unless the query itself asks for that modifier.
        val qLower = query.title.lowercase()
        val cLower = candidateTitle.lowercase()
        for (mod in MODIFIER_KEYWORDS) {
            if (cLower.contains(mod) != qLower.contains(mod)) {
                return -10
            }
        }

        val titleSim = max(similarity(qTitle, cTitle), tokenOverlap(qTitle, cTitle))
        var score = when {
            qTitle == cTitle -> 6
            titleSim >= 0.85 -> 5
            titleSim >= 0.65 -> 3
            cTitle.contains(qTitle) || qTitle.contains(cTitle) -> 2
            else -> return -5
        }

        if (!candidateArtist.isNullOrBlank() && query.artist.isNotBlank()) {
            val qArtist = normalize(query.artist)
            val qPrimary = normalize(primaryArtist(query.artist))
            val cArtist = normalize(candidateArtist)
            val artistSim = max(
                similarity(qArtist, cArtist),
                max(tokenOverlap(qArtist, cArtist), tokenOverlap(qPrimary, cArtist))
            )
            score += when {
                qArtist == cArtist || cArtist.contains(qPrimary) || qArtist.contains(cArtist) -> 3
                artistSim >= 0.7 -> 2
                artistSim >= 0.4 -> 1
                else -> -4
            }
        }

        if (candidateDurationSec != null && candidateDurationSec > 0 && query.durationSeconds > 0) {
            val diff = abs(candidateDurationSec - query.durationSeconds)
            score += when {
                diff <= 2 -> 3
                diff <= 5 -> 2
                diff <= 10 -> 0
                diff <= 15 -> -2
                strictDuration -> return -8
                else -> -5
            }
        }

        return score
    }

    /**
     * Checks whether a video-ID-keyed result may be trusted without contradicting metadata.
     */
    fun grantsVideoIdTrust(candidate: LyricsCandidate, query: LyricsTrackQuery): Boolean {
        if (!candidate.videoIdKeyed || query.youtubeId.isNullOrBlank()) return false
        if (candidate.matchedTitle.isNullOrBlank()) return true
        return scoreMetadata(
            candidateTitle = candidate.matchedTitle,
            candidateArtist = candidate.matchedArtist,
            candidateDurationSec = candidate.matchedDurationSec,
            query = query,
            strictDuration = false
        ) >= 0
    }

    /**
     * Composite ranking score: match accuracy dominates, sync precision breaks ties strongly,
     * query-variant penalty keeps exact metadata ahead of cleaned fallbacks, and user provider
     * order breaks remaining ties.
     */
    fun compositeScore(
        candidate: LyricsCandidate,
        query: LyricsTrackQuery,
        providerOrderIndex: Int,
        preferWordSync: Boolean
    ): Int {
        val baseMatch = when {
            candidate.matchScore > 0 -> candidate.matchScore
            grantsVideoIdTrust(candidate, query) -> VIDEO_ID_TRUST_SCORE
            candidate.isBlind -> NEUTRAL_BLIND_SCORE
            !candidate.matchedTitle.isNullOrBlank() -> scoreMetadata(
                candidate.matchedTitle,
                candidate.matchedArtist,
                candidate.matchedDurationSec,
                query
            )
            else -> NEUTRAL_BLIND_SCORE
        }
        val syncBonus = if (preferWordSync) candidate.lyrics.syncLevel.rank * 6 else candidate.lyrics.syncLevel.rank.coerceAtMost(1) * 4
        val tieBreak = (30 - providerOrderIndex).coerceAtLeast(0) / 10
        return baseMatch * 10 + syncBonus - candidate.variantPenalty * 4 + tieBreak
    }

    fun isUsableLyrics(lyrics: Lyrics?): Boolean {
        if (lyrics == null) return false
        return lyrics.isInstrumental || !lyrics.synced.isNullOrEmpty() || !lyrics.plain.isNullOrEmpty()
    }

    internal fun tokenOverlap(a: String, b: String): Double {
        val ta = a.split(' ').filter { it.isNotEmpty() }.toSet()
        val tb = b.split(' ').filter { it.isNotEmpty() }.toSet()
        if (ta.isEmpty() || tb.isEmpty()) return 0.0
        val intersection = ta.count { it in tb }
        return intersection.toDouble() / min(ta.size, tb.size).toDouble()
    }

    internal fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1.0
        val dist = levenshtein(a, b)
        return (1.0 - dist.toDouble() / maxLen.toDouble()).coerceIn(0.0, 1.0)
    }

    private fun levenshtein(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        if (m == 0) return n
        if (n == 0) return m
        var prev = IntArray(n + 1) { it }
        var curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            val ca = a[i - 1]
            for (j in 1..n) {
                val cost = if (ca == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[n]
    }
}
