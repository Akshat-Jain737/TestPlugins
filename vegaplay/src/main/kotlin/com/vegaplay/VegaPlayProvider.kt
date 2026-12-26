package com.vegaplay

import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class VegaPlayProvider : MainAPI() {
    override var mainUrl = "https://vegaplay.im"
    override var name = "VegaPlay"
    override val hasMainPage = true
    override var lang = "hi"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.AsianDrama)

    // Rows hold the API query fragment, not a full URL. VegaMovies has to
    // re-host its mainPage entries at request time because they bake mainUrl in
    // when the provider is constructed; keeping the host out of them entirely
    // avoids needing that workaround at all.
    override val mainPage = mainPageOf(
        LATEST_ROW to "Home",
        "tag=netflix" to "Netflix",
        "tag=prime-video" to "Amazon Prime",
        "tag=jiohotstar" to "JioHotstar",
        "tag=zee5" to "ZEE5",
        "tag=sonyliv" to "SonyLIV",
        "type=movie" to "Movies",
        "type=series" to "Web Series",
        "industry=hollywood" to "Hollywood",
        "industry=bollywood" to "Bollywood",
        "tag=south" to "South",
        "industry=korean" to "Korean",
    )

    // TMDB puts a width in the path and the site asks for one far larger than
    // the cell showing it -- w500 posters in a grid, w1280 backdrops.
    private val tmdbWidthRegex = Regex("""(image\.tmdb\.org/t/p/)(w\d+|original)(/)""")

    private fun String.tmdbWidth(width: String): String =
        tmdbWidthRegex.replace(this) { "${it.groupValues[1]}$width${it.groupValues[3]}" }

    // The home grid is ~94 KB and the tail of it is the inline player/watchlist
    // bundle, which the card scrape never reads. Detail pages must NOT go
    // through this: their payload lives in a <script>.
    private val inlineStyleRegex =
        Regex("<style[^>]*>.*?</style>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val inlineScriptRegex =
        Regex("<script[^>]*>.*?</script>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

    private fun stripInlineAssets(html: String): String =
        inlineScriptRegex.replace(inlineStyleRegex.replace(html, ""), "")

    private fun apiUrl(filter: String, page: Int) =
        "$mainUrl/api/search.php?$filter&per_page=$PER_PAGE&page=$page"

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val cacheKey = "${request.data}|$page"
        val now = System.currentTimeMillis()
        homeCache[cacheKey]?.let { (cachedAt, cached) ->
            if (now - cachedAt < HOME_CACHE_TTL_MS) {
                return newHomePageResponse(request, cached.items, cached.hasNext)
            }
        }

        val row = if (request.data == LATEST_ROW) latestRow(page) else apiRow(request.data, page)
        if (row.items.isNotEmpty()) {
            // A TTL alone never frees anything, it only makes an entry unreadable.
            homeCache.entries.removeAll { it.value.first < now - HOME_CACHE_TTL_MS }
            homeCache[cacheKey] = now to row
        }
        return newHomePageResponse(request, row.items, row.hasNext)
    }

    private suspend fun apiRow(filter: String, page: Int): Row {
        val response = tryParseJson<ApiResponse>(
            app.get(apiUrl(filter, page), headers = jsonHeaders, timeout = 15L).text
        ) ?: return Row(emptyList(), false)
        return Row(
            response.items.orEmpty().mapNotNull { it.toSearchResponse() },
            page < (response.pages ?: 1)
        )
    }

    // /api/search.php needs at least one filter -- with none it answers
    // found:0 -- so the one row that is deliberately unfiltered comes from the
    // HTML instead, which is server-rendered and paginates the same way.
    private suspend fun latestRow(page: Int): Row {
        val url = if (page <= 1) "$mainUrl/" else "$mainUrl/?page=$page"
        val html = stripInlineAssets(app.get(url, timeout = 15L).text)
        val items = Jsoup.parse(html, mainUrl)
            .select("article.poster-card")
            .mapNotNull { it.toSearchResponse() }
        // The grid has no page count, so trust a full page to mean there is more.
        return Row(items, items.size >= PER_PAGE)
    }

    private fun ApiItem.toSearchResponse(): SearchResponse? {
        val cardTitle = title?.takeIf { it.isNotBlank() } ?: return null
        val href = watch?.takeIf { it.isNotBlank() } ?: return null
        val art = (poster_sm ?: poster)?.tmdbWidth("w342")
        val releaseYear = year?.take(4)?.toIntOrNull()
        val badge = searchQualityOf(quality, cardTitle)
        // The API says which it is, so each row gets its right type instead of
        // everything being labelled a movie.
        return if (media_type == "series") {
            newTvSeriesSearchResponse(cardTitle, fixUrl(href), TvType.TvSeries) {
                this.posterUrl = art
                this.year = releaseYear
                this.quality = badge
            }
        } else {
            newMovieSearchResponse(cardTitle, fixUrl(href), TvType.Movie) {
                this.posterUrl = art
                this.year = releaseYear
                this.quality = badge
            }
        }
    }

    // The card carries everything the API row does, as data- attributes on the
    // <article> plus text in the <a>, so the home row needs no second request.
    private fun Element.toSearchResponse(): SearchResponse? {
        val link = selectFirst("a.poster-link") ?: return null
        val href = link.attr("href").takeIf { it.isNotBlank() } ?: return null
        val cardTitle = link.selectFirst(".poster-name")?.text()?.takeIf { it.isNotBlank() }
            ?: attr("data-title").takeIf { it.isNotBlank() }
            ?: return null
        val art = link.selectFirst("img")
            ?.attr("src")
            ?.takeIf { it.startsWith("http") }
            ?.tmdbWidth("w342")
        val releaseYear = attr("data-year").toIntOrNull()
        val badge = searchQualityOf(attr("data-quality"), cardTitle)
        return if (href.contains("/series/")) {
            newTvSeriesSearchResponse(cardTitle, fixUrl(href), TvType.TvSeries) {
                this.posterUrl = art
                this.year = releaseYear
                this.quality = badge
            }
        } else {
            newMovieSearchResponse(cardTitle, fixUrl(href), TvType.Movie) {
                this.posterUrl = art
                this.year = releaseYear
                this.quality = badge
            }
        }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        // The site's own /?q= filters in the browser, so hitting it here would
        // return the unfiltered home grid. Only the API actually searches.
        // Encode the query: a space or an & would otherwise break the URL --
        // which is the bug in VegaMovies' own search.
        val encoded = URLEncoder.encode(query, "UTF-8")
        val response = tryParseJson<ApiResponse>(
            app.get(apiUrl("q=$encoded", page), headers = jsonHeaders, timeout = 15L).text
        ) ?: return null
        return newSearchResponseList(
            response.items.orEmpty().mapNotNull { it.toSearchResponse() },
            page < (response.pages ?: 1)
        )
    }

    override suspend fun load(url: String): LoadResponse? {
        val pageUrl = fixUrl(url)
        val html = app.get(pageUrl, timeout = 20L).text
        val play = extractJsObject(html, "__PA_PLAY__")?.let { tryParseJson<PaPlay>(it) }
        val item = play?.item

        // A series page lands on one episode but ships the whole show beside
        // it, so this single fetch covers every season.
        val series = extractJsObject(html, "__PA_SERIES__")?.let { tryParseJson<PaSeries>(it) }
        if (series != null && !series.seasons.isNullOrEmpty()) {
            return seriesResponse(pageUrl, series, item)
        }

        val title = item?.title
            ?: play?.movie?.title
            ?: Jsoup.parse(html).selectFirst("title")?.text()?.substringBefore(" — ")?.trim()
            ?: return null

        // data is the page URL, not a master: the masters are signed and
        // short-lived, so loadLinks re-resolves at play time.
        return newMovieLoadResponse(title, pageUrl, TvType.Movie, pageUrl) {
            val movie = play?.movie
            this.posterUrl = (item?.poster ?: movie?.poster_url)?.tmdbWidth("w500")
            this.backgroundPosterUrl = (item?.cover ?: movie?.cover_url)?.tmdbWidth("w1280")
            this.plot = item?.overview ?: movie?.overview
            this.tags = item?.categories
            this.score = Score.from10(item?.vote_average)
            this.year = (item?.release_date ?: movie?.release_date)?.take(4)?.toIntOrNull()
            this.duration = item?.runtime_minutes ?: movie?.runtime_minutes
            this.contentRating = item?.age_rating
            (item?.imdb_id ?: movie?.imdb_id)?.let { addImdbId(it) }
            item?.cast?.toActors()?.let { addActors(it) }
        }
    }

    private suspend fun seriesResponse(
        pageUrl: String,
        series: PaSeries,
        item: PaItem?,
    ): LoadResponse? {
        // Without the show key there is no episode URL to build, so there is
        // nothing playable to return -- better an honest failure than a list of
        // episodes that all resolve to nothing.
        val key = series.key ?: series.slug ?: series.imdb_id ?: return null
        val root = series.root?.takeIf { it.isNotBlank() } ?: "/series"

        val episodes = series.seasons.orEmpty().flatMap { (seasonKey, season) ->
            // Typed explicitly: an early return out of flatMap gives the
            // inferencer nothing to work from otherwise.
            val seasonNumber = season.number
                ?: seasonKey.toIntOrNull()
                ?: return@flatMap emptyList<Episode>()
            season.episodes.orEmpty().mapNotNull { (episodeKey, episode) ->
                val episodeNumber = episode.number
                    ?: episodeKey.toIntOrNull()
                    ?: return@mapNotNull null
                // has == 0 means the episode is listed but has no stream behind
                // it; it would only resolve to an empty source list.
                if (episode.has == 0) return@mapNotNull null
                newEpisode("$mainUrl$root/$key/s-%02d/ep-%02d".format(seasonNumber, episodeNumber)) {
                    this.name = episode.title
                    this.season = seasonNumber
                    this.episode = episodeNumber
                    this.posterUrl = episode.still?.tmdbWidth("w300")
                    this.description = episode.overview
                    this.runTime = episode.runtime
                }
            }
        }.sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))

        val title = series.title ?: item?.show_title ?: item?.title.orEmpty()
        return newTvSeriesLoadResponse(title, pageUrl, TvType.TvSeries, episodes) {
            this.posterUrl = (series.poster ?: item?.poster)?.tmdbWidth("w500")
            this.backgroundPosterUrl = (series.backdrop ?: item?.cover)?.tmdbWidth("w1280")
            this.plot = series.overview ?: item?.overview
            this.tags = item?.categories
            this.score = Score.from10(item?.vote_average)
            this.contentRating = item?.age_rating
            (series.imdb_id ?: item?.imdb_id)?.let { addImdbId(it) }
            item?.cast?.toActors()?.let { addActors(it) }
        }
    }

    private fun List<PaCast>.toActors(): List<Pair<Actor, String>>? =
        mapNotNull { cast ->
            val actorName = cast.name?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Actor(actorName, cast.profile) to cast.character.orEmpty()
        }.takeIf { it.isNotEmpty() }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl = fixUrl(data)
        val stream = resolvePlayStream(pageUrl) ?: return false

        // The signed path is valid on every mirror the payload publishes, so a
        // dead primary host is recoverable without re-solving the puzzle. Stop
        // after the first mirror: past that a failure is the network, not the
        // host, and each attempt is costing the user a visible wait.
        val candidates = listOfNotNull(stream.master, stream.onMirror(0))
        var master = stream.master
        var playlist: String? = null
        for (candidate in candidates) {
            playlist = withTimeoutOrNull(2500L) {
                try {
                    app.get(candidate, referer = pageUrl, timeout = 15L).text
                        .takeIf { it.contains("#EXTM3U") }
                } catch (e: Exception) {
                    null
                }
            }
            if (playlist != null) {
                master = candidate
                break
            }
            Log.d(TAG, "master not served by ${candidate.substringBefore("/range/")}")
        }

        val best = playlist?.let { bestVariantQuality(it) }
        val languages = playlist?.let { audioLanguages(it) }.orEmpty()

        // Reading the master only buys the row's label. Never let it hold the
        // link back: on a miss the player still gets the same adaptive stream,
        // just unlabelled.
        val label = buildString {
            append("VegaPlay ")
            append(best?.let { "${it}p" } ?: "[HLS]")
            append(" Auto")
            if (languages.isNotEmpty()) append(" · ${languages.joinToString("/")}")
        }

        // One link for the whole master, not one per variant. Every
        // #EXT-X-STREAM-INF here carries AUDIO="audio" and video-only CODECS --
        // the audio renditions are a separate group -- so a per-quality link
        // would play silent. Handed the master, the player lists both the
        // qualities and the named audio tracks in its own Track menu, which is
        // the only place a real audio switch can happen. The manifest's
        // subtitle rendition arrives the same way, so subtitleCallback is
        // deliberately unused.
        callback(
            newExtractorLink(
                this.name,
                label,
                master,
                ExtractorLinkType.M3U8
            ) {
                // The CDN 302s to google.com with no referer or a foreign one.
                // It is folded into the playback headers, so the renditions and
                // segments inherit it.
                this.referer = pageUrl
                this.quality = qualityOrUnknown(best)
            }
        )
        return true
    }

    private data class Row(
        val items: List<SearchResponse>,
        val hasNext: Boolean,
    )

    companion object {
        private const val LATEST_ROW = "latest"
        private const val PER_PAGE = 30

        // The site sends Cache-Control: no-store, so OkHttp can never reuse a
        // response. Rows are cached here instead.
        private const val HOME_CACHE_TTL_MS = 10 * 60 * 1000L
        private val homeCache = ConcurrentHashMap<String, Pair<Long, Row>>()

        private val jsonHeaders = mapOf("Accept" to "application/json")

        private val resolutionRegex = Regex("(\\d{3,4})[pP]")

        // The site reports a resolution ("1080p"), which is not one of the
        // words CloudStream's own getQualityFromString looks for. A cam release
        // is still tagged with the resolution it was encoded at, though, and
        // the site marks those in the title ("Avengers: Doomsday *V2Cam"), so
        // the title is the more honest signal and is checked first.
        private fun searchQualityOf(quality: String?, title: String): SearchQuality? {
            val lowerTitle = title.lowercase()
            when {
                lowerTitle.contains("hdcam") -> return SearchQuality.HdCam
                lowerTitle.contains("cam") -> return SearchQuality.Cam
                lowerTitle.contains("telesync") || lowerTitle.contains("hdts") ->
                    return SearchQuality.Telesync
                lowerTitle.contains("predvd") || lowerTitle.contains("dvdscr") ->
                    return SearchQuality.DVD
            }
            val height = quality
                ?.let { resolutionRegex.find(it)?.groupValues?.get(1)?.toIntOrNull() }
                ?: return null
            return when {
                height >= 2160 -> SearchQuality.FourK
                height >= 720 -> SearchQuality.HD
                else -> SearchQuality.SD
            }
        }
    }
}
