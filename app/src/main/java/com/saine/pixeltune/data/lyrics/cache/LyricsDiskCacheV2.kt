package com.saine.pixeltune.data.lyrics.cache

import com.saine.pixeltune.data.model.LyricsAttribution
import com.saine.pixeltune.data.model.LyricsFormat
import com.saine.pixeltune.data.model.SyncLevel
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

@Serializable
data class CachedLyricsEntry(
    val version: Int = CACHE_VERSION,
    val songKey: String,
    val providerId: String,
    val rawFormat: LyricsFormat,
    val rawContent: String,
    val syncLevel: SyncLevel,
    val isInstrumental: Boolean = false,
    val isNotFound: Boolean = false,
    val attribution: LyricsAttribution? = null,
    val fetchedAtEpochMs: Long
) {
    companion object {
        const val CACHE_VERSION = 2
    }
}

/**
 * String-keyed disk cache under `<filesDir>/lyrics_v2/` supporting both local numeric MediaStore
 * IDs and cloud streaming IDs (`youtube://...`, `soundcloud://...`) without touching the Room
 * `LyricsEntity` schema or breaking existing backup files.
 */
class LyricsDiskCacheV2(
    private val cacheDir: File,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val notFoundTtlMs: Long = DEFAULT_NOT_FOUND_TTL_MS,
    private val positiveTtlMs: Long = DEFAULT_POSITIVE_TTL_MS,
    private val clockEpochMs: () -> Long = { System.currentTimeMillis() }
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val lock = Any()

    companion object {
        const val DEFAULT_MAX_ENTRIES = 500
        const val DEFAULT_NOT_FOUND_TTL_MS = 24L * 60L * 60L * 1000L // 24 hours
        const val DEFAULT_POSITIVE_TTL_MS = 30L * 24L * 60L * 60L * 1000L // 30 days
    }

    fun get(songKey: String): CachedLyricsEntry? = synchronized(lock) {
        val file = fileFor(songKey)
        if (!file.exists()) return null
        val entry = runCatching {
            json.decodeFromString<CachedLyricsEntry>(file.readText(Charsets.UTF_8))
        }.getOrNull() ?: run {
            file.delete()
            return null
        }

        if (entry.version != CachedLyricsEntry.CACHE_VERSION) {
            file.delete()
            return null
        }

        val ageMs = (clockEpochMs() - entry.fetchedAtEpochMs).coerceAtLeast(0L)
        val ttlMs = if (entry.isNotFound) notFoundTtlMs else positiveTtlMs
        if (ageMs > ttlMs) {
            file.delete()
            return null
        }

        // Touch timestamp for LRU ordering.
        runCatching { file.setLastModified(clockEpochMs()) }
        entry
    }

    fun put(entry: CachedLyricsEntry): Unit = synchronized(lock) {
        if (!cacheDir.exists()) {
            cacheDir.mkdirs()
        }
        val target = fileFor(entry.songKey)
        val tmp = File(cacheDir, "${target.name}.tmp")
        val payload = json.encodeToString(entry)
        runCatching {
            tmp.writeText(payload, Charsets.UTF_8)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                target.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
            target.setLastModified(clockEpochMs())
        }.onFailure {
            tmp.delete()
        }
        evictIfNeededLocked()
    }

    fun remove(songKey: String): Unit = synchronized(lock) {
        val file = fileFor(songKey)
        if (file.exists()) file.delete()
    }

    fun clear(): Unit = synchronized(lock) {
        if (cacheDir.exists()) {
            cacheDir.listFiles()?.forEach { it.delete() }
        }
    }

    private fun evictIfNeededLocked() {
        val files = cacheDir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return
        if (files.size <= maxEntries) return
        val sorted = files.sortedBy { it.lastModified() }
        val toDelete = sorted.size - maxEntries
        for (i in 0 until toDelete) {
            sorted[i].delete()
        }
    }

    private fun fileFor(songKey: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(songKey.toByteArray(Charsets.UTF_8))
        val hex = buildString(digest.size * 2) {
            for (b in digest) {
                append(((b.toInt() ushr 4) and 0xF).toString(16))
                append((b.toInt() and 0xF).toString(16))
            }
        }
        return File(cacheDir, "$hex.json")
    }
}
