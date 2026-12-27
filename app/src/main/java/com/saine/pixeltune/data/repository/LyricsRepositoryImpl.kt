package com.saine.pixeltune.data.repository

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.util.LruCache
import androidx.core.net.toUri
import com.google.gson.Gson
import com.kyant.taglib.TagLib
import com.saine.pixeltune.R
import com.saine.pixeltune.data.database.MusicDao
import com.saine.pixeltune.data.model.Lyrics
import com.saine.pixeltune.data.model.SyncedLine
import com.saine.pixeltune.data.model.LyricsSourcePreference
import com.saine.pixeltune.data.model.Song
import com.saine.pixeltune.data.network.lyrics.LrcLibApiService
import com.saine.pixeltune.data.network.lyrics.LrcLibResponse
import com.saine.pixeltune.utils.LogUtils
import com.saine.pixeltune.utils.LyricsUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import retrofit2.HttpException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.coroutines.cancellation.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request

import com.saine.pixeltune.data.lyrics.cache.CachedLyricsEntry
import com.saine.pixeltune.data.lyrics.cache.LyricsDiskCacheV2
import com.saine.pixeltune.data.lyrics.parser.KrcParser
import com.saine.pixeltune.data.lyrics.parser.LyricsFileYamlParser
import com.saine.pixeltune.data.lyrics.parser.LyricsPlusJsonParser
import com.saine.pixeltune.data.lyrics.parser.TtmlParser
import com.saine.pixeltune.data.lyrics.provider.LyricsCandidate
import com.saine.pixeltune.data.lyrics.provider.LyricsProviderOrchestrator
import com.saine.pixeltune.data.lyrics.provider.LyricsTrackQuery
import com.saine.pixeltune.data.model.LyricsFormat
import com.saine.pixeltune.data.model.LyricsProviderIds
import com.saine.pixeltune.data.model.SyncLevel
import com.saine.pixeltune.data.preferences.UserPreferencesRepository
import kotlinx.coroutines.flow.first
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private fun Lyrics.isValid(): Boolean = isInstrumental || !synced.isNullOrEmpty() || !plain.isNullOrEmpty()

/**
 * LyricsData for JSON disk cache (matches Rhythm's format)
 */
private data class LyricsData(
    val plainLyrics: String?,
    val syncedLyrics: String?,
    val wordByWordLyrics: String? = null
) {
    fun hasLyrics(): Boolean =
        !plainLyrics.isNullOrBlank() ||
            !syncedLyrics.isNullOrBlank() ||
            !wordByWordLyrics.isNullOrBlank()
}

private data class RemoteSearchStrategy(
    val name: String,
    val request: suspend () -> Array<LrcLibResponse>?
)

private data class RemoteSearchBatch(
    val strategyName: String,
    val responses: List<LrcLibResponse>
)

@Singleton
class LyricsRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val lrcLibApiService: LrcLibApiService,
    private val lyricsDao: com.saine.pixeltune.data.database.LyricsDao,
    private val okHttpClient: OkHttpClient,
    private val orchestrator: LyricsProviderOrchestrator,
    private val diskCacheV2: LyricsDiskCacheV2,
    private val userPreferencesRepository: UserPreferencesRepository
) : LyricsRepository {


    companion object {
        private const val TAG = "LyricsRepository"
        
        // Cache sizes (matching Rhythm)
        private const val MAX_LYRICS_CACHE_SIZE = 150
        
        // API rate limiting constants (matching Rhythm)
        private const val LRCLIB_MIN_DELAY = 100L
        private const val MAX_CALLS_PER_MINUTE = 30
        private const val NETWORK_RETRY_ATTEMPTS = 3
        private const val NETWORK_RETRY_INITIAL_DELAY_MS = 500L
    }

    // Repository scope for background tasks
    private val repositoryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // LRU Cache with Rhythm-style LinkedHashMap (access-order for true LRU)
    private val lyricsCache = object : LinkedHashMap<String, Lyrics>(50, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Lyrics>?): Boolean {
            return size > MAX_LYRICS_CACHE_SIZE
        }
    }

    // Rate limiting state (bounded to prevent unbounded growth)
    private val lastApiCalls = object : LinkedHashMap<String, Long>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > 200
    }
    private val apiCallCounts = object : LinkedHashMap<String, Int>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?): Boolean = size > 200
    }

    // Gson for JSON cache
    private val gson = Gson()

    /**
     * Executes multiple remote search strategies in parallel and returns the first non-empty result set.
     * This keeps search responsive while preserving the existing "first useful strategy wins" behavior.
     */
    private suspend fun runSearchStrategiesFast(
        strategies: List<RemoteSearchStrategy>
    ): List<LrcLibResponse> = coroutineScope {
        if (strategies.isEmpty()) return@coroutineScope emptyList()

        val channel = Channel<RemoteSearchBatch>(capacity = strategies.size)
        val jobs = strategies.map { strategy ->
            launch {
                val responses = runCatching {
                    withNetworkRetry(operationName = "lrclib_strategy:${strategy.name}") {
                        strategy.request()
                    }
                }.getOrElse { error ->
                    Log.d(
                        TAG,
                        "Strategy ${strategy.name} failed after retries: ${error.message}"
                    )
                    null
                }
                    ?.toList()
                    .orEmpty()
                channel.trySend(
                    RemoteSearchBatch(
                        strategyName = strategy.name,
                        responses = responses
                    )
                )
            }
        }

        repeat(strategies.size) {
            val batch = channel.receive()
            if (batch.responses.isNotEmpty()) {
                Log.d(TAG, "Fast search hit from strategy: ${batch.strategyName} (${batch.responses.size} results)")
                jobs.forEach { it.cancel() }
                channel.close()
                return@coroutineScope batch.responses.distinctBy { it.id }
            }
        }

        channel.close()
        emptyList()
    }

    private suspend fun <T> withNetworkRetry(
        operationName: String,
        maxAttempts: Int = NETWORK_RETRY_ATTEMPTS,
        initialDelayMs: Long = NETWORK_RETRY_INITIAL_DELAY_MS,
        shouldRetry: (Throwable) -> Boolean = { it.isRetryableNetworkError() },
        block: suspend () -> T
    ): T {
        var delayMs = initialDelayMs
        repeat(maxAttempts) { attempt ->
            try {
                return block()
            } catch (throwable: Throwable) {
                if (throwable is CancellationException) throw throwable
                val lastAttempt = attempt == maxAttempts - 1
                val retryable = shouldRetry(throwable)
                if (!retryable || lastAttempt) {
                    throw throwable
                }
                Log.d(
                    TAG,
                    "Retrying $operationName after failure (${attempt + 1}/$maxAttempts): ${throwable.message}"
                )
                delay(delayMs)
                delayMs *= 2
            }
        }
        error("Unreachable retry state for $operationName")
    }

    private fun Throwable.isRetryableNetworkError(): Boolean {
        return when (this) {
            is IOException -> true
            is HttpException -> code() == 429 || code() >= 500
            else -> false
        }
    }

    private fun Int.isRetryableHttpStatusCode(): Boolean {
        return this == 429 || this in 500..599
    }

    /**
     * Calculate delay needed before next API call (matching Rhythm)
     */
    private fun calculateApiDelay(apiName: String, currentTime: Long): Long {
        val lastCall = lastApiCalls[apiName] ?: 0L
        val minDelay = when (apiName.lowercase()) {
            "lrclib" -> LRCLIB_MIN_DELAY
            else -> 250L
        }

        val timeSinceLastCall = currentTime - lastCall
        if (timeSinceLastCall < minDelay) {
            return minDelay - timeSinceLastCall
        }

        // Check if we're making too many calls per minute
        val callsInLastMinute = apiCallCounts[apiName] ?: 0
        if (callsInLastMinute >= MAX_CALLS_PER_MINUTE) {
            // Exponential backoff
            return minDelay * 2
        }

        return 0L
    }

    /**
     * Update last API call timestamp (matching Rhythm)
     */
    private fun updateLastApiCall(apiName: String, timestamp: Long) {
        lastApiCalls[apiName] = timestamp

        // Update call count for rate limiting
        val currentCount = apiCallCounts[apiName] ?: 0
        apiCallCounts[apiName] = currentCount + 1

        // Reset counter every minute
        if (currentCount == 0) {
            repositoryScope.launch {
                delay(60000)
                apiCallCounts[apiName] = 0
            }
        }
    }

    /**
     * Main lyrics fetching method with source preference support (matching Rhythm)
     */
    override suspend fun getLyrics(
        song: Song,
        sourcePreference: LyricsSourcePreference,
        forceRefresh: Boolean
    ): Lyrics? = getLyricsWithProgress(
        song = song,
        sourcePreference = sourcePreference,
        forceRefresh = forceRefresh,
        onProgressiveResult = null
    )

    override suspend fun getLyricsWithProgress(
        song: Song,
        sourcePreference: LyricsSourcePreference,
        forceRefresh: Boolean,
        onProgressiveResult: (suspend (Lyrics) -> Unit)?
    ): Lyrics? = withContext(Dispatchers.IO) {
        val cacheKey = generateCacheKey(song.id)

        Log.d(TAG, "===== FETCH LYRICS START: ${song.displayArtist} - ${song.title} (forceRefresh=$forceRefresh, source=$sourcePreference) =====")

        if (!forceRefresh) {
            synchronized(lyricsCache) {
                lyricsCache[cacheKey]?.let { cached ->
                    Log.d(TAG, "===== RETURNING IN-MEMORY CACHED LYRICS (${cached.syncLevel}) =====")
                    return@withContext cached
                }
            }
        }

        val fetchFromLocal: suspend () -> Lyrics? = {
            findLocalLrcFile(song)
        }

        val fetchFromEmbedded: suspend () -> Lyrics? = {
            loadLyricsFromStorage(song)
        }

        val fetchFromAPI: suspend () -> Lyrics? = {
            fetchLyricsFromAPI(song, forceRefresh, onProgressiveResult)
        }

        val sourceFetchers = when (sourcePreference) {
            LyricsSourcePreference.API_FIRST -> listOf(
                "API" to fetchFromAPI,
                "Embedded" to fetchFromEmbedded,
                "Local" to fetchFromLocal
            )
            LyricsSourcePreference.EMBEDDED_FIRST -> listOf(
                "Embedded" to fetchFromEmbedded,
                "API" to fetchFromAPI,
                "Local" to fetchFromLocal
            )
            LyricsSourcePreference.LOCAL_FIRST -> listOf(
                "Local" to fetchFromLocal,
                "Embedded" to fetchFromEmbedded,
                "API" to fetchFromAPI
            )
        }

        for ((sourceName, fetcher) in sourceFetchers) {
            try {
                val lyrics = fetcher()
                if (lyrics != null && lyrics.isValid()) {
                    Log.d(TAG, "Found lyrics from $sourceName (${lyrics.syncLevel}) for: ${song.displayArtist} - ${song.title}")
                    synchronized(lyricsCache) {
                        lyricsCache[cacheKey] = lyrics
                    }
                    return@withContext lyrics
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                Log.w(TAG, "Error fetching from $sourceName: ${e.message}")
            }
        }

        Log.d(TAG, "No lyrics found from any source for: ${song.displayArtist} - ${song.title}")
        return@withContext null
    }

    /**
     * Fetches lyrics from string-keyed disk cache v2, legacy JSON cache, or staged multi-provider
     * orchestrator (LyricsPlus, lrc.red, Unison, Better Lyrics, AMLL, SimpMusic, LRCLIB, opt-in KuGou).
     */
    private suspend fun fetchLyricsFromAPI(
        song: Song,
        forceRefresh: Boolean = false,
        onProgressiveResult: (suspend (Lyrics) -> Unit)? = null
    ): Lyrics? = withContext(Dispatchers.IO) {
        val songKey = songCacheKey(song)

        if (!forceRefresh) {
            // 1. Check string-keyed v2 rich cache (supports cloud songs + TTML/ELRC/attribution)
            diskCacheV2.get(songKey)?.let { cached ->
                if (cached.isNotFound) {
                    Log.d(TAG, "Negative cache hit for $songKey")
                    return@withContext null
                }
                val parsed = parseCachedEntry(cached)
                if (parsed != null && parsed.isValid()) {
                    Log.d(TAG, "Loaded v2 cached lyrics (${parsed.syncLevel}, ${cached.providerId})")
                    return@withContext parsed
                }
            }

            // 2. Fallback read from legacy v1 JSON cache so existing offline users keep lyrics
            loadLocalLyricsJson(song)?.let { legacy ->
                Log.d(TAG, "Loaded legacy JSON cached lyrics")
                return@withContext legacy
            }
        }

        val orderCsv = userPreferencesRepository.lyricsProviderOrderFlow.first()
        val tier2Enabled = userPreferencesRepository.lyricsTier2EnabledFlow.first()
        val displaySettings = userPreferencesRepository.lyricsDisplaySettingsFlow.first()
        val query = LyricsTrackQuery.fromSong(song)

        val outcome = orchestrator.fetchBest(
            query = query,
            orderCsv = orderCsv,
            tier2Enabled = tier2Enabled,
            preferWordSync = displaySettings.preferWordSync,
            onProgressiveResult = onProgressiveResult?.let { callback ->
                { candidate ->
                    synchronized(lyricsCache) {
                        lyricsCache[generateCacheKey(song.id)] = candidate.lyrics
                    }
                    callback(candidate.lyrics)
                }
            }
        )

        val best = outcome.best
        if (best != null && best.lyrics.isValid()) {
            persistCandidateToCaches(song, songKey, best)
            return@withContext best.lyrics
        }

        // Never negative-cache transient network/rate-limit errors.
        if (!outcome.hadTransientError) {
            diskCacheV2.put(
                CachedLyricsEntry(
                    songKey = songKey,
                    providerId = "none",
                    rawFormat = LyricsFormat.PLAIN,
                    rawContent = "",
                    syncLevel = SyncLevel.PLAIN,
                    isNotFound = true,
                    fetchedAtEpochMs = System.currentTimeMillis()
                )
            )
        }
        return@withContext null
    }

    private fun songCacheKey(song: Song): String = when {
        !song.youtubeId.isNullOrBlank() -> "yt:${song.youtubeId}"
        song.contentUriString.startsWith("youtube://") ||
            song.contentUriString.startsWith("soundcloud://") -> song.contentUriString
        else -> "local:${song.id}"
    }

    private fun parseCachedEntry(entry: CachedLyricsEntry): Lyrics? {
        if (entry.isInstrumental) {
            return Lyrics(
                plain = emptyList(),
                synced = emptyList(),
                areFromRemote = true,
                isInstrumental = true,
                attribution = entry.attribution
            )
        }
        return when (entry.rawFormat) {
            LyricsFormat.TTML -> TtmlParser.parse(entry.rawContent, entry.attribution)
            LyricsFormat.LYRICSFILE -> LyricsFileYamlParser.parse(entry.rawContent, entry.attribution)
            LyricsFormat.LYRICSPLUS_JSON -> LyricsPlusJsonParser.parse(entry.rawContent, entry.attribution)
            LyricsFormat.KRC -> KrcParser.parse(entry.rawContent, entry.attribution)
            LyricsFormat.ELRC, LyricsFormat.LRC, LyricsFormat.PLAIN ->
                LyricsUtils.parseLyrics(entry.rawContent, entry.attribution).copy(areFromRemote = true)
        }
    }

    private suspend fun persistCandidateToCaches(
        song: Song,
        songKey: String,
        candidate: LyricsCandidate
    ) {
        diskCacheV2.put(
            CachedLyricsEntry(
                songKey = songKey,
                providerId = candidate.providerId,
                rawFormat = candidate.rawFormat,
                rawContent = candidate.rawContent,
                syncLevel = candidate.lyrics.syncLevel,
                isInstrumental = candidate.lyrics.isInstrumental,
                isNotFound = false,
                attribution = candidate.lyrics.attribution,
                fetchedAtEpochMs = System.currentTimeMillis()
            )
        )
        // Mirror numeric local songs into Room LyricsEntity for legacy backup compatibility
        // (store raw text only for LRC/ELRC/TTML/KRC; skip empty instrumental).
        val numericId = song.id.toLongOrNull()
        if (numericId != null && candidate.rawContent.isNotBlank()) {
            runCatching {
                lyricsDao.insert(
                    com.saine.pixeltune.data.database.LyricsEntity(
                        songId = numericId,
                        content = candidate.rawContent,
                        isSynced = candidate.lyrics.syncLevel.rank >= SyncLevel.LINE.rank,
                        source = "remote:${candidate.providerId}"
                    )
                )
            }
        }
    }
    private fun hasLyrics(response: LrcLibResponse): Boolean =
        !response.plainLyrics.isNullOrBlank() || !response.syncedLyrics.isNullOrBlank() || response.hasWordSync

    private fun hasSyncedLyrics(response: LrcLibResponse): Boolean =
        !response.syncedLyrics.isNullOrBlank() || response.hasWordSync

    /**
     * Finds a local sidecar lyrics file next to the audio file, checking word-synced formats first
     * (`.ttml`, `.elrc`, `.lrc`, `.krc`).
     */
    private suspend fun findLocalLrcFile(song: Song): Lyrics? = withContext(Dispatchers.IO) {
        if (song.path.isBlank() ||
            song.contentUriString.startsWith("youtube://") ||
            song.contentUriString.startsWith("soundcloud://")
        ) {
            return@withContext null
        }
        try {
            val songFile = File(song.path)
            val directory = songFile.parentFile ?: return@withContext null
            val songNameWithoutExt = songFile.nameWithoutExtension
            val extensions = listOf("ttml", "elrc", "lrc", "krc")

            if (directory.exists()) {
                for (ext in extensions) {
                    val file = File(directory, "$songNameWithoutExt.$ext")
                    if (file.exists() && file.canRead()) {
                        val parsed = parseLocalLyricsFile(file.readText(), ext)
                        if (parsed != null) {
                            Log.d(TAG, "===== FOUND LOCAL LYRICS FILE: ${file.name} (${parsed.syncLevel}) =====")
                            return@withContext parsed
                        }
                    }
                }

                val cleanArtist = song.displayArtist.replace(Regex("[^a-zA-Z0-9]"), "_")
                val cleanTitle = song.title.replace(Regex("[^a-zA-Z0-9]"), "_")
                for (ext in extensions) {
                    val altFile = File(directory, "${cleanArtist}_${cleanTitle}.$ext")
                    if (altFile.exists() && altFile.canRead()) {
                        val parsed = parseLocalLyricsFile(altFile.readText(), ext)
                        if (parsed != null) {
                            Log.d(TAG, "===== FOUND LOCAL LYRICS FILE (alt): ${altFile.name} (${parsed.syncLevel}) =====")
                            return@withContext parsed
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error searching for local lyrics file", e)
        }
        return@withContext null
    }

    private fun parseLocalLyricsFile(content: String, extension: String): Lyrics? {
        if (content.isBlank()) return null
        val parsed = when (extension.lowercase()) {
            "ttml" -> TtmlParser.parse(content) ?: LyricsUtils.parseLyrics(content)
            "krc" -> KrcParser.parse(content) ?: LyricsUtils.parseLyrics(content)
            else -> LyricsUtils.parseLyrics(content)
        }
        return if (parsed.isValid()) parsed.copy(areFromRemote = false) else null
    }

    /**
     * Parse .lrc file content into Lyrics format (matching Rhythm)
     */
    private fun parseLrcFile(lrcContent: String): Lyrics? {
        if (lrcContent.isBlank()) return null
        
        // Use existing LyricsUtils parser
        val parsed = LyricsUtils.parseLyrics(lrcContent)
        return if (parsed.isValid()) parsed else null
    }

    /**
     * Save lyrics to JSON disk cache (matching Rhythm)
     */
    private fun saveLocalLyricsJson(song: Song, lyrics: Lyrics) {
        try {
            val fileName = "${song.id}.json"
            val lyricsDir = File(context.filesDir, "lyrics")
            lyricsDir.mkdirs()

            val wordByWordLyrics = lyrics.synced
                ?.takeIf { lines -> lines.any { !it.words.isNullOrEmpty() } }
                ?.let(::toWordByWordLrc)

            val lyricsData = LyricsData(
                plainLyrics = lyrics.plain?.joinToString("\n"),
                syncedLyrics = lyrics.synced?.joinToString("\n") { "[${formatTimestamp(it.time)}]${it.line}" },
                wordByWordLyrics = wordByWordLyrics
            )

            val file = File(lyricsDir, fileName)
            val json = gson.toJson(lyricsData)
            file.writeText(json)
            Log.d(TAG, "Saved lyrics to JSON cache: ${file.absolutePath}")
        } catch (e: Exception) {
            Log.e(TAG, "Error saving lyrics to JSON cache: ${e.message}", e)
        }
    }

    /**
     * Load lyrics from JSON disk cache (matching Rhythm)
     */
    private suspend fun loadLocalLyricsJson(song: Song): Lyrics? {
        try {
            val fileName = "${song.id}.json"
            val file = File(context.filesDir, "lyrics/$fileName")
            
            if (file.exists()) {
                val json = file.readText()
                val data = gson.fromJson(json, LyricsData::class.java)
                if (data.hasLyrics()) {
                    val rawLyrics = data.wordByWordLyrics ?: data.syncedLyrics ?: data.plainLyrics
                    val parsed = LyricsUtils.parseLyrics(rawLyrics)
                    if (parsed.isValid()) {
                        val hasWordTimestamps = parsed.synced?.any { !it.words.isNullOrEmpty() } == true
                        if (!hasWordTimestamps && data.wordByWordLyrics.isNullOrBlank()) {
                            // Legacy cache may have flattened word-by-word lines.
                            // Recover richer raw lyrics from DB when available.
                            val numericId = song.id.toLongOrNull()
                            val persisted = numericId?.let { lyricsDao.getLyrics(it) }
                            if (persisted != null && persisted.content.isNotBlank()) {
                                val recovered = LyricsUtils.parseLyrics(persisted.content)
                                val recoveredHasWords = recovered.synced?.any { !it.words.isNullOrEmpty() } == true
                                if (recovered.isValid() && recoveredHasWords) {
                                    saveLocalLyricsJson(song, recovered)
                                    return recovered
                                }
                            }

                            if (looksLikeFlattenedWordByWordCache(parsed)) {
                                // Force a remote re-fetch instead of serving degraded cache.
                                return null
                            }
                        }
                        return parsed
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error reading JSON cache: ${e.message}", e)
        }
        return null
    }

    private fun formatTimestamp(timeMs: Int): String {
        val totalSeconds = timeMs / 1000
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        val hundredths = (timeMs % 1000) / 10
        return String.format("%02d:%02d.%02d", minutes, seconds, hundredths)
    }

    private fun toWordByWordLrc(lines: List<SyncedLine>): String {
        return lines.joinToString("\n") { line ->
            val linePrefix = "[${formatTimestamp(line.time)}]"
            val words = line.words
            if (words.isNullOrEmpty()) {
                linePrefix + line.line
            } else {
                val wordsPart = words.joinToString("") { word ->
                    "<${formatTimestamp(word.time)}>${word.word}"
                }
                linePrefix + wordsPart
            }
        }
    }

    private fun looksLikeFlattenedWordByWordCache(lyrics: Lyrics): Boolean {
        val synced = lyrics.synced ?: return false
        var suspiciousLines = 0

        for (line in synced) {
            val text = line.line
            if (text.isBlank() || text.any { it.isWhitespace() }) continue

            val hasLongLatinRun = Regex("[A-Za-z]{10,}").containsMatchIn(text)
            if (hasLongLatinRun) {
                suspiciousLines += 1
                if (suspiciousLines >= 2) return true
            }
        }

        return false
    }

    /**
     * Load embedded lyrics from audio file metadata
     */
    private suspend fun loadLyricsFromStorage(song: Song): Lyrics? = withContext(Dispatchers.IO) {
        // First check database for persisted lyrics (was user-imported or cached)
        val numericId = song.id.toLongOrNull()
        val persisted = numericId?.let { lyricsDao.getLyrics(it) }
        if (persisted != null && !persisted.content.isBlank()) {
            val parsedLyrics = LyricsUtils.parseLyrics(persisted.content)
            if (parsedLyrics.isValid()) {
                // If we found it in DB, we treat it as "embedded" or "locally cached" for this flow
                return@withContext parsedLyrics.copy(areFromRemote = false)
            }
        }
        
        // Streaming-only cloud songs have no local file to read embedded
        // lyrics from — skip straight to null for them.
        if (song.contentUriString.isEmpty() ||
            song.contentUriString.startsWith("youtube://") ||
            song.contentUriString.startsWith("soundcloud://")
        ) {
            return@withContext null
        }

        // Then try to read from file metadata
        return@withContext try {
            val uri = song.contentUriString.toUri()
            val tempFile = createTempFileFromUri(uri)
            if (tempFile == null) {
                LogUtils.w(this@LyricsRepositoryImpl, "Could not create temp file from URI: ${song.contentUriString}")
                return@withContext null
            }

            try {
                ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    val metadata = TagLib.getMetadata(fd.detachFd())
                    val propertyMap = metadata?.propertyMap
                    val lyricsField = propertyMap?.get("LYRICS")?.firstOrNull()
                        ?: propertyMap?.get("UNSYNCEDLYRICS")?.firstOrNull()

                    if (!lyricsField.isNullOrBlank()) {
                        val parsedLyrics = LyricsUtils.parseLyrics(lyricsField)
                        if (parsedLyrics.isValid()) {
                            Log.d(TAG, "===== FOUND EMBEDDED LYRICS =====")
                            parsedLyrics.copy(areFromRemote = false)
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                }
            } finally {
                tempFile.delete()
            }
        } catch (e: Exception) {
            LogUtils.e(this@LyricsRepositoryImpl, e, "Error reading lyrics from file metadata")
            null
        }
    }

    // ========== Original methods (kept for backward compatibility) ==========

    override suspend fun fetchFromRemote(song: Song): Result<Pair<Lyrics, String>> = withContext(Dispatchers.IO) {
        try {
            LogUtils.d(this@LyricsRepositoryImpl, "Fetching lyrics from multi-provider orchestrator for: ${song.title}")
            val orderCsv = userPreferencesRepository.lyricsProviderOrderFlow.first()
            val tier2Enabled = userPreferencesRepository.lyricsTier2EnabledFlow.first()
            val displaySettings = userPreferencesRepository.lyricsDisplaySettingsFlow.first()
            val query = LyricsTrackQuery.fromSong(song)

            val outcome = orchestrator.fetchBest(
                query = query,
                orderCsv = orderCsv,
                tier2Enabled = tier2Enabled,
                preferWordSync = displaySettings.preferWordSync
            )
            val best = outcome.best
            if (best != null && best.lyrics.isValid()) {
                persistCandidateToCaches(song, songCacheKey(song), best)
                synchronized(lyricsCache) {
                    lyricsCache[generateCacheKey(song.id)] = best.lyrics
                }
                return@withContext Result.success(Pair(best.lyrics, best.rawContent))
            }

            if (outcome.hadTransientError) {
                Result.failure(LyricsException(context.getString(R.string.lyrics_network_error)))
            } else {
                Result.failure(NoLyricsFoundException())
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            LogUtils.e(this@LyricsRepositoryImpl, e, "Error fetching lyrics from remote")
            when {
                e is HttpException && e.code() == 404 -> Result.failure(NoLyricsFoundException())
                e is SocketTimeoutException -> Result.failure(LyricsException(context.getString(R.string.lyrics_fetch_timeout), e))
                e is UnknownHostException -> Result.failure(LyricsException(context.getString(R.string.lyrics_network_error), e))
                e is IOException -> Result.failure(LyricsException(context.getString(R.string.lyrics_network_error), e))
                e is HttpException -> Result.failure(LyricsException(context.getString(R.string.lyrics_server_error, e.code()), e))
                else -> Result.failure(LyricsException(context.getString(R.string.failed_to_fetch_lyrics_from_remote), e))
            }
        }
    }

    override suspend fun searchRemote(song: Song): Result<Pair<String, List<LyricsSearchResult>>> = withContext(Dispatchers.IO) {
        try {
            val combinedQuery = "${song.title} ${song.displayArtist}".trim()
            val orderCsv = userPreferencesRepository.lyricsProviderOrderFlow.first()
            val tier2Enabled = userPreferencesRepository.lyricsTier2EnabledFlow.first()
            val displaySettings = userPreferencesRepository.lyricsDisplaySettingsFlow.first()
            val query = LyricsTrackQuery.fromSong(song)

            val outcome = orchestrator.searchAll(
                query = query,
                orderCsv = orderCsv,
                tier2Enabled = tier2Enabled,
                preferWordSync = displaySettings.preferWordSync
            )

            val results = outcome.allCandidates.map { candidateToSearchResult(it, song) }
            if (results.isNotEmpty()) {
                Result.success(Pair(combinedQuery, results))
            } else if (outcome.hadTransientError) {
                Result.failure(LyricsException(context.getString(R.string.lyrics_network_error)))
            } else {
                Result.failure(NoLyricsFoundException(combinedQuery))
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            LogUtils.e(this@LyricsRepositoryImpl, e, "Error searching remote for lyrics")
            Result.failure(LyricsException(context.getString(R.string.failed_to_search_for_lyrics), e))
        }
    }

    override suspend fun searchRemoteByQuery(title: String, artist: String?): Result<Pair<String, List<LyricsSearchResult>>> = withContext(Dispatchers.IO) {
        try {
            val cleanTitle = title.trim()
            val cleanArtist = artist?.trim()?.takeIf { it.isNotBlank() }.orEmpty()
            val queryText = listOfNotNull(
                cleanTitle.takeIf { it.isNotBlank() },
                cleanArtist.takeIf { it.isNotBlank() }
            ).joinToString(" ")

            val orderCsv = userPreferencesRepository.lyricsProviderOrderFlow.first()
            val tier2Enabled = userPreferencesRepository.lyricsTier2EnabledFlow.first()
            val displaySettings = userPreferencesRepository.lyricsDisplaySettingsFlow.first()

            val outcome = orchestrator.searchAll(
                query = LyricsTrackQuery(
                    songId = "manual",
                    title = cleanTitle,
                    artist = cleanArtist
                ),
                orderCsv = orderCsv,
                tier2Enabled = tier2Enabled,
                preferWordSync = displaySettings.preferWordSync
            )

            val results = outcome.allCandidates.map { candidateToSearchResult(it, null) }
            if (results.isNotEmpty()) {
                Result.success(Pair(queryText, results))
            } else if (outcome.hadTransientError) {
                Result.failure(LyricsException(context.getString(R.string.lyrics_network_error)))
            } else {
                Result.failure(NoLyricsFoundException(queryText))
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            LogUtils.e(this@LyricsRepositoryImpl, e, "Manual search failed")
            Result.failure(LyricsException(context.getString(R.string.failed_to_search_for_lyrics), e))
        }
    }

    private fun candidateToSearchResult(candidate: LyricsCandidate, fallbackSong: Song?): LyricsSearchResult {
        val displayTitle = candidate.matchedTitle ?: fallbackSong?.title.orEmpty()
        val displayArtist = candidate.matchedArtist ?: fallbackSong?.displayArtist.orEmpty()
        val displayAlbum = fallbackSong?.album.orEmpty()
        val durationSec = (candidate.matchedDurationSec ?: ((fallbackSong?.duration ?: 0L) / 1000L).toInt()).toDouble()
        val syntheticId = "${candidate.providerId}|$displayTitle|$displayArtist|$durationSec|${candidate.lyrics.syncLevel}|${candidate.rawContent.hashCode()}".hashCode()
        val record = LrcLibResponse(
            id = syntheticId,
            name = displayTitle,
            artistName = displayArtist,
            albumName = displayAlbum,
            duration = durationSec,
            plainLyrics = candidate.lyrics.plain?.joinToString("\n"),
            syncedLyrics = if (candidate.lyrics.syncLevel.rank >= SyncLevel.LINE.rank) candidate.rawContent else null,
            trackName = displayTitle,
            instrumental = candidate.lyrics.isInstrumental,
            hasWordSync = candidate.lyrics.syncLevel.rank >= SyncLevel.WORD.rank
        )
        val providerLabel = candidate.lyrics.attribution?.providerName
            ?: LyricsProviderIds.ALL.find { it.id == candidate.providerId }?.displayName
            ?: candidate.providerId
        return LyricsSearchResult(
            record = record,
            lyrics = candidate.lyrics,
            rawLyrics = candidate.rawContent,
            providerId = candidate.providerId,
            providerName = providerLabel,
            syncLevel = candidate.lyrics.syncLevel,
            rawFormat = candidate.rawFormat
        )
    }

    override suspend fun updateLyrics(songId: Long, lyricsContent: String): Unit = withContext(Dispatchers.IO) {
        LogUtils.d(this@LyricsRepositoryImpl, "Updating lyrics for songId: $songId")

        val parsedLyrics = LyricsUtils.parseLyrics(lyricsContent)
        if (!parsedLyrics.isValid()) {
            LogUtils.w(this@LyricsRepositoryImpl, "Attempted to save empty lyrics for songId: $songId")
            return@withContext
        }

        lyricsDao.insert(
             com.saine.pixeltune.data.database.LyricsEntity(
                 songId = songId,
                 content = lyricsContent,
                 isSynced = parsedLyrics.syncLevel.rank >= SyncLevel.LINE.rank,
                 source = "manual"
             )
        )

        val cacheKey = generateCacheKey(songId.toString())
        synchronized(lyricsCache) {
            lyricsCache[cacheKey] = parsedLyrics
        }
        LogUtils.d(this@LyricsRepositoryImpl, "Updated and cached lyrics for songId: $songId")
    }

    override suspend fun resetLyrics(songId: Long): Unit = withContext(Dispatchers.IO) {
        LogUtils.d(this, "Resetting lyrics for songId: $songId")
        val cacheKey = generateCacheKey(songId.toString())
        synchronized(lyricsCache) {
            lyricsCache.remove(cacheKey)
        }
        runCatching { lyricsDao.deleteLyrics(songId) }
            .onFailure { Log.w(TAG, "Error removing lyrics from DB for ID: $songId", it) }

        diskCacheV2.remove("local:$songId")

        // Also remove legacy JSON cache
        runCatching {
            val file = File(context.filesDir, "lyrics/${songId}.json")
            if (file.exists()) file.delete()
        }
    }

    override suspend fun resetAllLyrics(): Unit = withContext(Dispatchers.IO) {
        LogUtils.d(this, "Resetting all lyrics")
        synchronized(lyricsCache) {
            lyricsCache.clear()
        }
        lyricsDao.deleteAll()
        diskCacheV2.clear()

        // Also clear legacy JSON cache directory
        runCatching {
            val lyricsDir = File(context.filesDir, "lyrics")
            if (lyricsDir.exists()) {
                lyricsDir.listFiles()?.forEach { it.delete() }
            }
        }
    }

    override suspend fun scanAndAssignLocalLrcFiles(
        songs: List<Song>,
        onProgress: suspend (current: Int, total: Int) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        LogUtils.d(this@LyricsRepositoryImpl, "Starting bulk scan for local lyrics files (.ttml/.elrc/.lrc/.krc) for ${songs.size} songs")
        val updatedCount = AtomicInteger(0)
        val processedCount = AtomicInteger(0)
        val total = songs.size
        val extensions = listOf("ttml", "elrc", "lrc", "krc")

        val songsToScan = songs.filter {
            it.lyrics.isNullOrBlank() &&
                it.path.isNotBlank() &&
                !it.contentUriString.startsWith("youtube://") &&
                !it.contentUriString.startsWith("soundcloud://")
        }
        val skippedCount = total - songsToScan.size
        processedCount.addAndGet(skippedCount)
        onProgress(processedCount.get(), total)

        if (songsToScan.isEmpty()) {
            return@withContext 0
        }

        val semaphore = Semaphore(8)

        coroutineScope {
            songsToScan.map { song ->
                async {
                    semaphore.withPermit {
                        try {
                            val songFile = File(song.path)
                            val directory = songFile.parentFile

                            if (directory != null && directory.exists()) {
                                var foundFile: File? = null
                                for (ext in extensions) {
                                    val exactMatch = File(directory, "${songFile.nameWithoutExtension}.$ext")
                                    if (exactMatch.exists() && exactMatch.canRead()) {
                                        foundFile = exactMatch
                                        break
                                    }
                                }
                                if (foundFile == null) {
                                    val cleanArtist = song.displayArtist.replace(Regex("[^a-zA-Z0-9]"), "_")
                                    val cleanTitle = song.title.replace(Regex("[^a-zA-Z0-9]"), "_")
                                    for (ext in extensions) {
                                        val altMatch = File(directory, "${cleanArtist}_${cleanTitle}.$ext")
                                        if (altMatch.exists() && altMatch.canRead()) {
                                            foundFile = altMatch
                                            break
                                        }
                                    }
                                }

                                if (foundFile != null) {
                                    val content = foundFile.readText()
                                    val parsed = parseLocalLyricsFile(content, foundFile.extension)
                                    val numericId = song.id.toLongOrNull()
                                    if (parsed != null && numericId != null) {
                                        lyricsDao.insert(
                                            com.saine.pixeltune.data.database.LyricsEntity(
                                                songId = numericId,
                                                content = content,
                                                isSynced = parsed.syncLevel.rank >= SyncLevel.LINE.rank,
                                                source = "local_file"
                                            )
                                        )
                                        updatedCount.incrementAndGet()
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Error scanning lyrics for ${song.title}: ${e.message}")
                        }

                        val current = processedCount.incrementAndGet()
                        if (current % 20 == 0 || current == total) {
                            onProgress(current, total)
                        }
                    }
                }
            }.awaitAll()
        }

        LogUtils.d(this@LyricsRepositoryImpl, "Bulk scan complete. Updated ${updatedCount.get()} songs.")
        return@withContext updatedCount.get()
    }

    override fun clearCache() {
        LogUtils.d(this, "Clearing lyrics in-memory cache")
        synchronized(lyricsCache) {
            lyricsCache.clear()
        }
    }

    private fun generateCacheKey(songId: String): String = songId

    private fun createTempFileFromUri(uri: Uri): File? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { inputStream ->
                val fileName = context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIndex >= 0) cursor.getString(nameIndex) else "temp_audio"
                    } else "temp_audio"
                } ?: "temp_audio"

                val tempFile = File.createTempFile("lyrics_", "_$fileName", context.cacheDir)
                FileOutputStream(tempFile).use { output ->
                    inputStream.copyTo(output)
                }
                tempFile
            }
        } catch (e: Exception) {
            LogUtils.e(this, e, "Error creating temp file from URI")
            null
        }
    }

    private fun cleanTitleSmart(title: String): String {
        var cleaned = title.replace(Regex("^[\\d\\s.\\-]+"), "")
        val splitRegex = Regex("[-()]")
        cleaned = cleaned.split(splitRegex).firstOrNull() ?: cleaned
        return cleaned.trim()
    }
}

data class LyricsSearchResult(
    val record: LrcLibResponse,
    val lyrics: Lyrics,
    val rawLyrics: String,
    val providerId: String = LyricsProviderIds.LRCLIB,
    val providerName: String = lyrics.attribution?.providerName ?: "LRCLIB",
    val syncLevel: SyncLevel = lyrics.syncLevel,
    val rawFormat: LyricsFormat = LyricsFormat.LRC
)

data class NoLyricsFoundException(val query: String? = null) : Exception()

class LyricsException(message: String, cause: Throwable? = null) : Exception(message, cause)
