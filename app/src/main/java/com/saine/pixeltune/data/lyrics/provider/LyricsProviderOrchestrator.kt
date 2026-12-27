package com.saine.pixeltune.data.lyrics.provider

import com.saine.pixeltune.data.model.LyricsProviderIds
import com.saine.pixeltune.data.model.SyncLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Outcome of a staged multi-provider lookup.
 *
 * @property best Winning candidate (highest composite score with true word timing preferred).
 * @property allCandidates All usable candidates returned across participating providers.
 * @property hadTransientError True if at least one provider hit a network/429/5xx error (prevents negative caching).
 */
data class OrchestratorOutcome(
    val best: LyricsCandidate?,
    val allCandidates: List<LyricsCandidate>,
    val hadTransientError: Boolean
)

/**
 * Staged parallel multi-provider lyrics racer inspired by Morphe's `LyricsManager.java`:
 *
 * - **Stage 1 (0–2000 ms)**: Top 4 enabled non-blind providers (+ video-ID-keyed providers first
 *   when `youtubeId != null`).
 * - **First-paint hold (800 ms)**: If a line/plain hit arrives early while word-sync providers
 *   are still in flight, holds briefly so a word/syllable hit can win the first render.
 * - **Stage 2 (2000–4500 ms)**: Remaining enabled non-blind providers if no word-synced hit yet.
 * - **Stage 3 (4500–8500 ms)**: Blind metadata providers + derived cleaned-title variants.
 * - **Progressive upgrade callback**: Immediately notifies caller when a usable line-sync arrives,
 *   then upgrades in place if a word/syllable result lands before the race ends.
 */
class LyricsProviderOrchestrator(
    private val providersById: Map<String, LyricsProvider>,
    private val stage1TimeoutMs: Long = STAGE_1_TIMEOUT_MS,
    private val stage2TimeoutMs: Long = STAGE_2_TIMEOUT_MS,
    private val stage3TimeoutMs: Long = STAGE_3_TIMEOUT_MS,
    private val firstPaintHoldMs: Long = FIRST_PAINT_HOLD_MS
) {
    companion object {
        const val STAGE_1_TIMEOUT_MS = 2_000L
        const val STAGE_2_TIMEOUT_MS = 2_500L
        const val STAGE_3_TIMEOUT_MS = 4_000L
        const val FIRST_PAINT_HOLD_MS = 800L
        private const val STAGE_1_COUNT = 4
    }

    fun orderedEnabledProviders(
        orderCsv: String?,
        tier2Enabled: Boolean
    ): List<LyricsProvider> {
        return LyricsProviderIds.parseOrder(orderCsv)
            .filter { (id, enabled) ->
                val provider = providersById[id] ?: return@filter false
                enabled && (provider.tier == ProviderTier.TIER_1_DEFAULT || tier2Enabled)
            }
            .mapNotNull { (id, _) -> providersById[id] }
    }

    suspend fun fetchBest(
        query: LyricsTrackQuery,
        orderCsv: String?,
        tier2Enabled: Boolean,
        preferWordSync: Boolean,
        onProgressiveResult: (suspend (LyricsCandidate) -> Unit)? = null
    ): OrchestratorOutcome = coroutineScope {
        val ordered = orderedEnabledProviders(orderCsv, tier2Enabled)
        if (ordered.isEmpty()) {
            return@coroutineScope OrchestratorOutcome(null, emptyList(), hadTransientError = false)
        }

        val orderIndex = ordered.withIndex().associate { (i, p) -> p.id to i }
        val nonBlind = ordered.filterNot { it.isBlind }.let { list ->
            if (!query.youtubeId.isNullOrBlank()) {
                // Float YouTube-ID-native providers to the front for streaming songs.
                list.sortedByDescending { it.id == LyricsProviderIds.UNISON || it.id == LyricsProviderIds.SIMP_MUSIC }
            } else list
        }
        val blind = ordered.filter { it.isBlind }

        val stage1 = nonBlind.take(STAGE_1_COUNT)
        val stage2 = nonBlind.drop(STAGE_1_COUNT)

        val collected = mutableListOf<LyricsCandidate>()
        var currentBest: LyricsCandidate? = null
        var currentBestScore = Int.MIN_VALUE
        var emittedRank = -1
        var hadTransientError = false

        suspend fun consider(candidate: LyricsCandidate?, fromTransient: Boolean): Boolean {
            if (fromTransient) hadTransientError = true
            if (candidate == null || !TrackMatcher.isUsableLyrics(candidate.lyrics)) return false
            if (candidate.videoIdKeyed && !TrackMatcher.grantsVideoIdTrust(candidate, query)) return false

            collected.add(candidate)
            val idx = orderIndex[candidate.providerId] ?: ordered.size
            val score = TrackMatcher.compositeScore(candidate, query, idx, preferWordSync)
            val isBetter = currentBest == null || score > currentBestScore
            if (isBetter) {
                currentBest = candidate
                currentBestScore = score
            }
            return isBetter
        }

        fun hasTargetSync(c: LyricsCandidate?): Boolean {
            if (c == null) return false
            return if (preferWordSync) {
                c.lyrics.syncLevel.rank >= SyncLevel.WORD.rank
            } else {
                c.lyrics.syncLevel.rank >= SyncLevel.LINE.rank
            }
        }

        // Stage 1: Fast parallel non-blind providers
        runStage(
            providers = stage1,
            query = query,
            variantPenalty = 0,
            timeoutMs = stage1TimeoutMs,
            holdAfterSuboptimalMs = firstPaintHoldMs,
            isOptimal = ::hasTargetSync,
            onResult = { cand, transient ->
                if (consider(cand, transient)) {
                    val best = currentBest
                    if (best != null && hasTargetSync(best) && best.lyrics.syncLevel.rank > emittedRank) {
                        emittedRank = best.lyrics.syncLevel.rank
                        onProgressiveResult?.invoke(best)
                    }
                }
            }
        )

        // Emit best suboptimal hit immediately after Stage 1 finishes while we check Stage 2/3.
        currentBest?.let { best ->
            if (best.lyrics.syncLevel.rank > emittedRank) {
                emittedRank = best.lyrics.syncLevel.rank
                onProgressiveResult?.invoke(best)
            }
        }

        // Stage 2: Remaining non-blind providers
        if (!hasTargetSync(currentBest) && stage2.isNotEmpty()) {
            runStage(
                providers = stage2,
                query = query,
                variantPenalty = 0,
                timeoutMs = stage2TimeoutMs,
                holdAfterSuboptimalMs = firstPaintHoldMs,
                isOptimal = ::hasTargetSync,
                onResult = { cand, transient ->
                    if (consider(cand, transient)) {
                        val best = currentBest
                        if (best != null && hasTargetSync(best) && best.lyrics.syncLevel.rank > emittedRank) {
                            emittedRank = best.lyrics.syncLevel.rank
                            onProgressiveResult?.invoke(best)
                        }
                    }
                }
            )
            currentBest?.let { best ->
                if (best.lyrics.syncLevel.rank > emittedRank) {
                    emittedRank = best.lyrics.syncLevel.rank
                    onProgressiveResult?.invoke(best)
                }
            }
        }

        // Stage 3: Blind TTML mirrors + cleaned metadata variants
        if (!hasTargetSync(currentBest)) {
            if (blind.isNotEmpty()) {
                runStage(
                    providers = blind,
                    query = query,
                    variantPenalty = 0,
                    timeoutMs = stage3TimeoutMs,
                    holdAfterSuboptimalMs = firstPaintHoldMs,
                    isOptimal = ::hasTargetSync,
                    onResult = { cand, transient ->
                        if (consider(cand, transient)) {
                            val best = currentBest
                            if (best != null && best.lyrics.syncLevel.rank > emittedRank) {
                                emittedRank = best.lyrics.syncLevel.rank
                                onProgressiveResult?.invoke(best)
                            }
                        }
                    }
                )
            }

            if (!hasTargetSync(currentBest)) {
                val variants = TrackMatcher.buildDerivedVariants(query)
                for (variant in variants) {
                    if (hasTargetSync(currentBest)) break
                    val retryProviders = (stage1 + blind).take(4)
                    runStage(
                        providers = retryProviders,
                        query = variant.query,
                        variantPenalty = variant.penalty,
                        timeoutMs = stage2TimeoutMs,
                        holdAfterSuboptimalMs = 500L,
                        isOptimal = ::hasTargetSync,
                        onResult = { cand, transient ->
                            if (consider(cand, transient)) {
                                val best = currentBest
                                if (best != null && best.lyrics.syncLevel.rank > emittedRank) {
                                    emittedRank = best.lyrics.syncLevel.rank
                                    onProgressiveResult?.invoke(best)
                                }
                            }
                        }
                    )
                }
            }
        }

        val sortedAll = collected.sortedByDescending { cand ->
            val idx = orderIndex[cand.providerId] ?: ordered.size
            TrackMatcher.compositeScore(cand, query, idx, preferWordSync)
        }
        OrchestratorOutcome(
            best = currentBest,
            allCandidates = sortedAll,
            hadTransientError = hadTransientError
        )
    }

    /**
     * Queries all enabled searchable providers in parallel for manual/picker results.
     */
    suspend fun searchAll(
        query: LyricsTrackQuery,
        orderCsv: String?,
        tier2Enabled: Boolean,
        preferWordSync: Boolean,
        timeoutMs: Long = 5_000L
    ): OrchestratorOutcome = coroutineScope {
        val ordered = orderedEnabledProviders(orderCsv, tier2Enabled).filter { it.supportsManualSearch }
        if (ordered.isEmpty()) {
            return@coroutineScope OrchestratorOutcome(null, emptyList(), hadTransientError = false)
        }
        val orderIndex = ordered.withIndex().associate { (i, p) -> p.id to i }
        val results = mutableListOf<LyricsCandidate>()
        var hadTransient = false

        val jobs = ordered.map { provider ->
            async {
                withTimeoutOrNull(timeoutMs) {
                    try {
                        provider.searchCandidates(query) to false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: TransientLyricsError) {
                        emptyList<LyricsCandidate>() to true
                    } catch (_: Exception) {
                        emptyList<LyricsCandidate>() to false
                    }
                } ?: (emptyList<LyricsCandidate>() to true)
            }
        }

        for (job in jobs) {
            val (cands, transient) = job.await()
            if (transient) hadTransient = true
            cands.filter { TrackMatcher.isUsableLyrics(it.lyrics) }.forEach(results::add)
        }

        val sorted = results
            .distinctBy { "${it.providerId}|${it.lyrics.syncLevel}|${it.matchedTitle}|${it.matchedArtist}|${it.matchedDurationSec}" }
            .sortedByDescending { cand ->
                val idx = orderIndex[cand.providerId] ?: ordered.size
                TrackMatcher.compositeScore(cand, query, idx, preferWordSync)
            }
        OrchestratorOutcome(
            best = sorted.firstOrNull(),
            allCandidates = sorted,
            hadTransientError = hadTransient
        )
    }

    private data class StageResult(val candidate: LyricsCandidate?, val transient: Boolean)

    private suspend fun runStage(
        providers: List<LyricsProvider>,
        query: LyricsTrackQuery,
        variantPenalty: Int,
        timeoutMs: Long,
        holdAfterSuboptimalMs: Long,
        isOptimal: (LyricsCandidate?) -> Boolean,
        onResult: suspend (LyricsCandidate?, Boolean) -> Unit
    ) = coroutineScope {
        if (providers.isEmpty()) return@coroutineScope
        val channel = Channel<StageResult>(capacity = providers.size)
        val jobs = providers.map { provider ->
            launch {
                val res = try {
                    val fetched = provider.fetchBest(query)?.let {
                        if (variantPenalty != 0) it.copy(variantPenalty = variantPenalty) else it
                    }
                    StageResult(fetched, transient = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: TransientLyricsError) {
                    StageResult(null, transient = true)
                } catch (_: Exception) {
                    StageResult(null, transient = false)
                }
                channel.trySend(res)
            }
        }

        var received = 0
        var gotSuboptimalAtMs: Long? = null
        val startMs = System.nanoTime() / 1_000_000L

        while (received < providers.size) {
            val elapsedMs = (System.nanoTime() / 1_000_000L) - startMs
            val overallRemaining = (timeoutMs - elapsedMs).coerceAtLeast(0L)
            val holdRemaining = gotSuboptimalAtMs?.let { first ->
                val holdElapsed = (System.nanoTime() / 1_000_000L) - first
                (holdAfterSuboptimalMs - holdElapsed).coerceAtLeast(0L)
            } ?: Long.MAX_VALUE
            val waitMs = minOf(overallRemaining, holdRemaining)
            if (waitMs <= 0L) break

            val item = withTimeoutOrNull(waitMs) { channel.receive() } ?: break
            received++
            onResult(item.candidate, item.transient)
            if (isOptimal(item.candidate)) {
                break
            }
            if (item.candidate != null && gotSuboptimalAtMs == null) {
                gotSuboptimalAtMs = System.nanoTime() / 1_000_000L
            }
        }

        jobs.forEach { it.cancel() }
        channel.close()
    }
}
