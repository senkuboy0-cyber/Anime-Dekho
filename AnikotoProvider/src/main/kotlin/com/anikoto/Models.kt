package com.anikoto

import com.fasterxml.jackson.annotation.JsonProperty

// ---------------------------------------------------------------------------
// anikoto.cz ajax endpoints (JSON wrappers)
// ---------------------------------------------------------------------------

// /ajax/episode/list/{id}, /ajax/server/list, /ajax/home/widget/{name}
// The html fragment sits in "result", not "html" (verified against the live
// endpoints: {"status":200,"result":"<div class=\"ani items\">..."}).
data class AjaxHtml(
    val status: Int? = null,
    val result: String? = null,
)

// /ajax/server?get={linkId}
data class ServerResult(
    val status: Int? = null,
    val result: ServerUrl? = null,
)

data class ServerUrl(
    val url: String? = null,
)

// /ajax/anime/search (kept for reference; search uses /filter pages)
data class AjaxResult(
    val status: Int? = null,
    val result: AjaxResultHtml? = null,
)

data class AjaxResultHtml(
    val html: String? = null,
)

// ---------------------------------------------------------------------------
// api.ani.zip (by the MAL id the episode list carries)
// ---------------------------------------------------------------------------

data class AniZip(
    val episodeCount: Int? = null,
    val episodes: Map<String, AniZipEpisode>? = null,
    val images: List<AniZipImage>? = null,
    val mappings: AniZipMappings? = null,
)

data class AniZipEpisode(
    val title: Map<String, String?>? = null,
    val overview: String? = null,
    val summary: String? = null,
    val image: String? = null,
    val airDate: String? = null,
    val airdate: String? = null,
    val runtime: Int? = null,
)

data class AniZipImage(val coverType: String? = null, val url: String? = null)

data class AniZipMappings(
    @JsonProperty("themoviedb_id") val themoviedbId: Any? = null,
    @JsonProperty("thetvdb_id") val thetvdbId: Int? = null,
    @JsonProperty("imdb_id") val imdbId: String? = null,
    @JsonProperty("mal_id") val malId: Int? = null,
)

// ---------------------------------------------------------------------------
// TMDB
// ---------------------------------------------------------------------------

data class TmdbImages(
    val logos: List<TmdbImage>? = null,
    val backdrops: List<TmdbImage>? = null,
)

data class TmdbImage(
    @JsonProperty("file_path") val filePath: String? = null,
    @JsonProperty("iso_639_1") val iso6391: String? = null,
)

data class TmdbFind(
    @JsonProperty("tv_results") val tvResults: List<TmdbId>? = null,
    @JsonProperty("movie_results") val movieResults: List<TmdbId>? = null,
)

data class TmdbSearch(val results: List<TmdbId>? = null)

data class TmdbId(val id: Int? = null)

// ---------------------------------------------------------------------------
// Data passed from load() to loadLinks() for one episode (or the movie).
// ---------------------------------------------------------------------------

data class EpisodeData(
    val episodeId: String,
    val number: Int,
    val ids: String,
)
