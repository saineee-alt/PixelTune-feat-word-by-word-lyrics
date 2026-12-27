package com.saine.pixeltune.data.network.lyrics

import com.google.gson.annotations.SerializedName

/**
 * LRCLIB v1 lyrics API response, updated to capture `hasWordSync`, `instrumental`, and
 * the open YAML `lyricsfile` payload (see https://lrclib.net/docs).
 */
data class LrcLibResponse(
    @SerializedName("id") val id: Int,
    @SerializedName("name") val name: String,
    @SerializedName("artistName") val artistName: String,
    @SerializedName("albumName") val albumName: String,
    @SerializedName("duration") val duration: Double,
    @SerializedName("plainLyrics") val plainLyrics: String?,
    @SerializedName("syncedLyrics") val syncedLyrics: String?,
    @SerializedName("trackName") val trackName: String? = null,
    @SerializedName("instrumental") val instrumental: Boolean = false,
    @SerializedName("hasWordSync") val hasWordSync: Boolean = false,
    @SerializedName("lyricsfile") val lyricsfile: String? = null
)

/**
 * Lightweight summary returned by LRCLIB beta `GET /api/v2/search`.
 */
data class LrcLibSearchSummary(
    @SerializedName("id") val id: Int,
    @SerializedName("trackName") val trackName: String,
    @SerializedName("artistName") val artistName: String,
    @SerializedName("albumName") val albumName: String,
    @SerializedName("duration") val duration: Double,
    @SerializedName("instrumental") val instrumental: Boolean = false,
    @SerializedName("hasWordSync") val hasWordSync: Boolean = false,
    @SerializedName("hasPlainLyrics") val hasPlainLyrics: Boolean = false,
    @SerializedName("hasSyncedLyrics") val hasSyncedLyrics: Boolean = false,
    @SerializedName("hasLyricsfile") val hasLyricsfile: Boolean = false
)