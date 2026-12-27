package com.saine.pixeltune.data.lyrics.cache

import com.saine.pixeltune.data.model.LyricsFormat
import com.saine.pixeltune.data.model.SyncLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LyricsDiskCacheV2Test {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun putAndGet_supportsStringCloudKeysAndRespectsNegativeTtl() {
        var fakeNow = 1_000_000L
        val cache = LyricsDiskCacheV2(
            cacheDir = tempFolder.newFolder("lyrics_v2"),
            maxEntries = 3,
            notFoundTtlMs = 5_000L,
            positiveTtlMs = 20_000L,
            clockEpochMs = { fakeNow }
        )

        val key = "youtube://dQw4w9WgXcQ"
        cache.put(
            CachedLyricsEntry(
                songKey = key,
                providerId = "unison",
                rawFormat = LyricsFormat.TTML,
                rawContent = "<tt/>",
                syncLevel = SyncLevel.SYLLABLE,
                fetchedAtEpochMs = fakeNow
            )
        )

        val hit = cache.get(key)
        assertNotNull(hit)
        assertEquals("unison", hit!!.providerId)

        // Negative cache entry expires after notFoundTtlMs.
        val missingKey = "soundcloud://12345"
        cache.put(
            CachedLyricsEntry(
                songKey = missingKey,
                providerId = "none",
                rawFormat = LyricsFormat.PLAIN,
                rawContent = "",
                syncLevel = SyncLevel.PLAIN,
                isNotFound = true,
                fetchedAtEpochMs = fakeNow
            )
        )
        assertNotNull(cache.get(missingKey))
        fakeNow += 6_000L
        assertNull(cache.get(missingKey))
        assertNotNull(cache.get(key))
    }

    @Test
    fun put_evictsOldestEntriesBeyondMaxEntries() {
        var fakeNow = 10_000L
        val cache = LyricsDiskCacheV2(
            cacheDir = tempFolder.newFolder("lyrics_evict"),
            maxEntries = 2,
            clockEpochMs = { fakeNow }
        )
        repeat(3) { idx ->
            fakeNow += 100L
            cache.put(
                CachedLyricsEntry(
                    songKey = "k$idx",
                    providerId = "lrclib",
                    rawFormat = LyricsFormat.LRC,
                    rawContent = "[00:01.00]$idx",
                    syncLevel = SyncLevel.LINE,
                    fetchedAtEpochMs = fakeNow
                )
            )
        }
        assertNull(cache.get("k0"))
        assertNotNull(cache.get("k1"))
        assertNotNull(cache.get("k2"))
    }
}
