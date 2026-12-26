package com.vegaplay

// Jackson 2.13 (pinned repo-wide) throws MissingKotlinParameterException for a
// constructor parameter that is non-null OR undefaulted when the key is absent
// or null, and these payloads vary field-by-field between movies, episodes and
// cam releases. Every property here is therefore nullable *and* defaulted.
// Names mirror the JSON snake_case exactly -- the module uses no @JsonProperty.

// ---- /api/search.php -------------------------------------------------------

data class ApiResponse(
    val ok: Boolean? = null,
    val items: List<ApiItem>? = null,
    val found: Int? = null,
    val page: Int? = null,
    val per_page: Int? = null,
    val pages: Int? = null,
)

data class ApiItem(
    val id: Int? = null,
    val title: String? = null,
    val imdb_id: String? = null,
    val tmdb_id: Int? = null,
    // A string in the JSON ("2026"). Jackson would coerce a number into String
    // if the site ever changes it, so this is the safe direction.
    val year: String? = null,
    val overview: String? = null,
    val runtime_minutes: Int? = null,
    val poster: String? = null,
    val poster_sm: String? = null,
    val backdrop: String? = null,
    val media_type: String? = null,
    // Relative detail-page path: /watch/tt... or /series/tt...
    val watch: String? = null,
    val quality: String? = null,
    val age_rating: String? = null,
    val langs: List<String>? = null,
    val genre_names: List<String>? = null,
)

// ---- window.__PA_PLAY__ -----------------------------------------------------

data class PaPlay(
    val ok: Boolean? = null,
    val movie: PaMovie? = null,
    val item: PaItem? = null,
    val streams: List<PaStream>? = null,
    val watch_url: String? = null,
    val embed_url: String? = null,
)

data class PaMovie(
    val title: String? = null,
    val overview: String? = null,
    val release_date: String? = null,
    val runtime_minutes: Int? = null,
    val poster_url: String? = null,
    val cover_url: String? = null,
    val imdb_id: String? = null,
    val tmdb_id: Int? = null,
)

data class PaItem(
    val id: Int? = null,
    val tmdb_id: Int? = null,
    val imdb_id: String? = null,
    val key: String? = null,
    val title: String? = null,
    val episode_title: String? = null,
    val show_title: String? = null,
    val original_title: String? = null,
    val overview: String? = null,
    val tags: List<String>? = null,
    val categories: List<String>? = null,
    val duration_sec: Int? = null,
    val runtime_minutes: Int? = null,
    val release_date: String? = null,
    val vote_average: Double? = null,
    val poster: String? = null,
    val cover: String? = null,
    val age_rating: String? = null,
    val tagline: String? = null,
    val trailer_key: String? = null,
    val cast: List<PaCast>? = null,
    val languages: List<PaLanguage>? = null,
    val qualities: List<PaQuality>? = null,
    val season: Int? = null,
    val episode: Int? = null,
    // Modelled by its exact JSON name: renaming it to isSeries would make
    // Jackson's bean naming mangle it.
    val is_series: Boolean? = null,
)

data class PaCast(
    val name: String? = null,
    val character: String? = null,
    val profile: String? = null,
)

data class PaLanguage(
    val code: String? = null,
    val name: String? = null,
)

data class PaQuality(
    val slug: String? = null,
    val label: String? = null,
    val height: Int? = null,
)

data class PaStream(
    val id: Int? = null,
    val label: String? = null,
    val languages: List<PaLanguage>? = null,
    val qualities: List<PaQuality>? = null,
    val has_imax: Boolean? = null,
)

// ---- window.__PA_SERIES__ ---------------------------------------------------

data class PaSeries(
    val key: String? = null,
    val slug: String? = null,
    val imdb_id: String? = null,
    val title: String? = null,
    val overview: String? = null,
    val poster: String? = null,
    val backdrop: String? = null,
    // "/series" on this site; read it rather than assuming.
    val root: String? = null,
    val seasons: Map<String, PaSeason>? = null,
)

data class PaSeason(
    val number: Int? = null,
    val name: String? = null,
    val label: String? = null,
    val overview: String? = null,
    val year: String? = null,
    val poster: String? = null,
    val completed: Boolean? = null,
    val episodes: Map<String, PaEpisode>? = null,
)

data class PaEpisode(
    val number: Int? = null,
    val title: String? = null,
    val overview: String? = null,
    val still: String? = null,
    val runtime: Int? = null,
    // 1 when a stream exists for this episode, 0 when it is only listed.
    val has: Int? = null,
    val languages: List<PaLanguage>? = null,
    val qualities: List<PaQuality>? = null,
)
