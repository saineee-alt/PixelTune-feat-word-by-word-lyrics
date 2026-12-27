package com.saine.pixeltune.data.network.lyrics

import retrofit2.Response
import retrofit2.http.GET
import retrofit2.http.Path
import retrofit2.http.Query

/**
 * Retrofit interface for LRCLIB (https://lrclib.net/docs).
 */
interface LrcLibApiService {

    @GET("api/get")
    suspend fun getLyrics(
        @Query("track_name") trackName: String,
        @Query("artist_name") artistName: String,
        @Query("album_name") albumName: String,
        @Query("duration") duration: Int
    ): LrcLibResponse?

    @GET("api/get/{id}")
    suspend fun getLyricsById(
        @Path("id") id: Int
    ): LrcLibResponse?

    @GET("api/search")
    suspend fun searchLyrics(
        @Query("q") query: String? = null,
        @Query("track_name") trackName: String? = null,
        @Query("artist_name") artistName: String? = null,
        @Query("album_name") albumName: String? = null
    ): Array<LrcLibResponse>?

    @GET("api/v2/search")
    suspend fun searchLyricsV2(
        @Query("q") query: String? = null,
        @Query("track_name") trackName: String? = null,
        @Query("artist_name") artistName: String? = null,
        @Query("album_name") albumName: String? = null
    ): Response<Array<LrcLibSearchSummary>>
}