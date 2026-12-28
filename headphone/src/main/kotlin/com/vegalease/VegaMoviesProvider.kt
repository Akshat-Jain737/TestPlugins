package com.vegalease

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbUrl
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.api.Log
import java.net.URI
import java.text.Normalizer
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

open class VegaMoviesProvider : MainAPI() {
    override var mainUrl = DomainDefaults.VEGAMOVIES
    override var name = "VegaMovies"
    override val hasMainPage = true
    override var lang = "hi"
    override val hasDownloadSupport = true
    private val headingTagRegex = Regex("h[1-6]")

    // Which vglist.pics button this provider corresponds to.
    protected open val vglistKey = "vegamovies"

    private val homeCache: ConcurrentHashMap<String, Pair<Long, List<SearchResponse>>>
        get() = providerHomeCaches.getOrPut(vglistKey) { ConcurrentHashMap() }

    // mainPage is a `val` built from mainUrl when the provider is constructed,
    // so a domain resolved later would never reach the home rows. The paths are
    // identical across domains, so swap just the host at request time.
    private fun String.onCurrentDomain(): String =
        replace(Regex("^https?://[^/]+"), mainUrl)

    // The hardcoded domain stays the fast path: nothing consults README.md or
    // vglist until a request actually fails, so a stale entry there cannot
    // break a setup that works. On a failure, check README.md first (for
    // phone/scheduled updates), then fall back to vglist.pics and retry once.
    protected suspend fun <T> withDomainRetry(block: suspend () -> T): T =
        try {
            block()
        } catch (e: Exception) {
            val fresh = resolveFromReadme(vglistKey)?.takeIf { it != mainUrl }
                ?: resolveSiteUrl(vglistKey)
                ?: throw e
            // Same domain back means the failure was not the domain's fault.
            if (fresh == mainUrl) throw e
            Log.d("Vega", "re-pointing $name: $mainUrl -> $fresh")
            mainUrl = fresh
            block()
        }

    // v3-cinemeta serves catalogue titles itself but 307s new releases on to
    // cinemeta-live -- a second handshake on exactly the titles this site is
    // full of (1.48s vs 0.19s for a fresh release). Neither host wins
    // outright: live was the slower of the two for an old title.
    private val cinemetaHosts = listOf(
        "https://v3-cinemeta.strem.io/meta",
        "https://cinemeta-live.strem.io/meta"
    )

    // Both image hosts put a width in the path, and both default to one far
    // larger than the view showing it: TMDB grid posters at w500 (avg 139 KB,
    // 21 to a row) and Cinemeta episode stills at w780 (avg 71 KB, one per
    // episode). Ask for a width that matches the cell. Anything else -- the
    // site's own wp-content uploads, say -- is left alone.
    private val tmdbWidthRegex = Regex("""(image\.tmdb\.org/t/p/)(w\d+|original)(/)""")
    private val metahubWidthRegex = Regex("""(episodes\.metahub\.space/\S*/)(w\d+)(\.jpg)""")

    private fun String.tmdbThumb(width: String = "w342"): String =
        tmdbWidthRegex.replace(this) { "${it.groupValues[1]}$width${it.groupValues[3]}" }

    private fun String.episodeThumb(width: String = "w300"): String =
        metahubWidthRegex.replace(this) { "${it.groupValues[1]}$width${it.groupValues[3]}" }

    // The page already prints what Cinemeta would otherwise be asked for, as
    // <strong>Label:</strong> value<br /> pairs -- "IMDb Rating:- 4.9/10",
    // "Movie Name: April X", "Release Year: 2026". Reading them here is what
    // lets a movie skip the Cinemeta round trip entirely. Cast, genres and the
    // backdrop are genuinely absent from the page (the only "Genre" on it is
    // the nav dropdown), so those are the ones given up.
    private val pageRatingRegex =
        Regex("""IMDb\s*Rating\s*:?-?\s*([\d.]+)""", RegexOption.IGNORE_CASE)
    private val pageYearRegex =
        Regex("""Release\s*Year\s*:\s*(?:</strong>)?\s*(\d{4})""", RegexOption.IGNORE_CASE)
    private val pageNameRegex =
        Regex("""(?:Movie|Series)\s*Name\s*:\s*(?:</strong>)?\s*([^<\r\n]{1,100})""", RegexOption.IGNORE_CASE)

    // A third of a page is inline <style>/<script> the scrape never reads
    // (38 KB of 118 KB on a series page). Drop it before Jsoup builds a DOM.
    private val inlineStyleRegex =
        Regex("<style[^>]*>.*?</style>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val inlineScriptRegex =
        Regex("<script[^>]*>.*?</script>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

    private fun stripInlineAssets(html: String): String =
        inlineScriptRegex.replace(inlineStyleRegex.replace(html, ""), "")

    // Ask both hosts and keep the first usable answer. The first to respond
    // may have responded "nothing", so a null is not the result -- keep
    // waiting on the other one.
    private suspend fun fetchMeta(
        tvtype: String,
        imdbId: String,
        budgetMs: Long
    ): ResponseData? = coroutineScope {
        val attempts = cinemetaHosts.map { host ->
            async {
                try {
                    tryParseJson<ResponseData>(
                        app.get("$host/$tvtype/$imdbId.json", timeout = 10L).text
                    )?.takeIf { !it.meta.name.isNullOrBlank() }
                } catch (e: Exception) {
                    null
                }
            }
        }

        val winner = withTimeoutOrNull(budgetMs) {
            val pending = attempts.toMutableList()
            var found: ResponseData? = null
            while (pending.isNotEmpty() && found == null) {
                val done = select<Deferred<ResponseData?>> {
                    pending.forEach { attempt -> attempt.onAwait { attempt } }
                }
                pending.remove(done)
                found = done.await()
            }
            found
        }

        // coroutineScope waits for every child, so a loser left running would
        // hold load() open for its whole timeout no matter what we return.
        attempts.forEach { it.cancel() }
        winner
    }

    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.AsianDrama,
        TvType.Anime
    )

    // "%s" takes a page suffix, not a number: the site 301s /page/1/ to the
    // bare path, and the /category/ prefix costs another redirect on top.
    override val mainPage = mainPageOf(
        "$mainUrl/%s" to "Home",
        "$mainUrl/web-series/netflix/%s" to "Netflix",
        "$mainUrl/web-series/disney-plus-hotstar/%s" to "Disney Plus Hotstar",
        "$mainUrl/web-series/amazon-prime-video/%s" to "Amazon Prime"
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val requested = request.data.format(if (page <= 1) "" else "page/$page/")
        // Key the cache on the path, so rows cached before a domain change are
        // still reachable after it.
        val url = requested.substringAfter("://").substringAfter("/")
        val now = System.currentTimeMillis()

        homeCache[url]?.let { (cachedAt, cached) ->
            if (now - cachedAt < HOME_CACHE_TTL_MS) {
                return newHomePageResponse(request.name, cached)
            }
        }

        // onCurrentDomain() is re-evaluated inside the block, so a retry after a
        // re-point actually uses the new host.
        val html = withDomainRetry { app.get(requested.onCurrentDomain()).text }
        val document = Jsoup.parse(extractGrid(html) ?: html, mainUrl)
        val home = document.select("div.movies-grid > a").mapNotNull { it.toSearchResult() }
        if (home.isNotEmpty()) {
            homeCache.entries.removeAll { it.value.first < now - HOME_CACHE_TTL_MS }
            homeCache[url] = now to home
        }
        return newHomePageResponse(request.name, home)
    }

    private fun extractGrid(html: String): String? {
        val marker = html.indexOf("class=\"movies-grid\"")
        if (marker < 0) return null
        val start = html.lastIndexOf("<div", marker)
        if (start < 0) return null

        var depth = 0
        var index = start
        while (index < html.length) {
            val open = html.indexOf("<div", index)
            val close = html.indexOf("</div>", index)
            if (close < 0) return null
            if (open in 0 until close) {
                depth++
                index = open + 4
            } else {
                depth--
                index = close + 6
                if (depth == 0) return html.substring(start, index)
            }
        }
        return null
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val img = this.selectFirst("img")
        val title = (img?.attr("alt") ?: "").replace("Download ", "")
        if (title.contains("18+")) return null
        val href = this.attr("href")
        var posterUrl = img?.attr("src") ?: ""
        if (!posterUrl.contains("https:")) posterUrl = img?.attr("data-src") ?: ""
        posterUrl = posterUrl.tmdbThumb()

        return newMovieSearchResponse(title, URI(href).path, TvType.Movie) {
            this.posterUrl = posterUrl
        }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val json = withDomainRetry { app.get("$mainUrl/search.php?q=$query&page=$page").text }
        val response = tryParseJson<VegaSearchResponse>(json) ?: return null
        val results = response.hits.mapNotNull { hit ->
            val doc = hit.document
            val title = doc.post_title.replace("Download ", "")
            if (title.contains("18+")) return@mapNotNull null
            newMovieSearchResponse(title, doc.permalink, TvType.Movie) {
                this.posterUrl = doc.post_thumbnail.tmdbThumb()
            }
        }
        return newSearchResponseList(results)
    }

    override suspend fun load(url: String): LoadResponse? = coroutineScope {
        val pageHtml = withDomainRetry {
            stripInlineAssets(app.get(fixUrl(url), timeout = 15L).text)
        }
        // Resolved after any re-point, so the base URI matches what was fetched.
        val pageUrl = fixUrl(url)
        val document = Jsoup.parse(pageHtml, pageUrl)
        var title = document.select("title").text().replace("Download ", "")
        var posterUrl = document.select("p > img").attr("src")
        val imdbUrl = document.select("a[href*=\"imdb\"]").attr("href")
        val imdbId = imdbUrl.substringAfter("title/").substringBefore("/")

        val tvtype = if (
            document.selectFirst("h3:matches((?i)Series-SYNOPSIS/PLOT)") != null ||
            document.selectFirst("h3:matches((?i)Series Info)") != null ||
            document.selectFirst("h3:matches((?i)Series synopsis/PLOT)") != null
        ) {
            "series"
        } else {
            "movie"
        }

        // Cinemeta is a second, strictly sequential round trip -- it cannot even
        // start until this page has been fetched and parsed, because the IMDB id
        // lives in it. A movie page already prints name, year, rating and plot,
        // so only a series is worth paying for: its episode names, stills and
        // overviews exist nowhere else.
        val metaDeferred = async {
            if (tvtype == "series" && imdbId.isNotBlank()) {
                fetchMeta(tvtype, imdbId, 10_000L)
            } else {
                null
            }
        }

        var description = document
            .selectFirst("h3:has(span:matches((?i)SYNOPSIS/PLOT))")
            ?.nextElementSibling()
            ?.text()

        var cast: List<String> = emptyList()
        var genre: List<String> = emptyList()
        var imdbRating: String = pageRatingRegex.find(pageHtml)?.groupValues?.get(1).orEmpty()
        var year: String = pageYearRegex.find(pageHtml)?.groupValues?.get(1).orEmpty()
        var background: String = posterUrl

        // Prefer the page's own "Movie Name:" over the <title>, which carries the
        // whole "Download ... 480p [460MB] | 720p ..." string.
        pageNameRegex.find(pageHtml)?.groupValues?.get(1)?.trim()
            ?.takeIf { it.isNotBlank() }
            ?.let { title = it }

        suspend fun awaitMeta(): ResponseData? {
            val responseData = metaDeferred.await()
            if (responseData != null) {
                description = responseData.meta.description ?: description
                cast = responseData.meta.cast ?: emptyList()
                title = responseData.meta.name ?: title
                genre = responseData.meta.genre ?: emptyList()
                imdbRating = responseData.meta.imdbRating ?: ""
                year = responseData.meta.year ?: ""
                posterUrl = responseData.meta.poster ?: posterUrl
                background = responseData.meta.background ?: background
            }
            return responseData
        }

        if (tvtype == "series") {
            val hTags = document.select("main h3:matches((?i)(4K|[0-9]*0p)),main h5:matches((?i)(4K|[0-9]*0p))")
                .filter { element -> !element.text().contains("Zip", true) }

            val tvSeriesEpisodes = mutableListOf<Episode>()
            val episodesMap: MutableMap<Pair<Int, Int>, MutableList<String>> = mutableMapOf()

            // A series page carries one "Watch Online" link for the whole show;
            // the embed page behind it lists every episode, so fetch it
            // alongside the download-link scrape.
            val playDriveDeferred = async {
                document.selectFirst("a[href*=playdrive]")?.attr("href")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { playDriveEpisodes(it) }
                    .orEmpty()
            }

            val scraped = hTags.amap { tag ->
                val realSeasonRegex = Regex("""(?:Season |S)(\d+)""")
                val realSeason = realSeasonRegex.find(tag.toString())?.groupValues?.get(1)?.toIntOrNull() ?: 0

                val pTag = tag.nextElementSibling()
                val aTags: List<Element> = if (pTag != null && pTag.tagName() == "p") {
                    pTag.select("a")
                } else {
                    tag.select("a")
                }

                // NFKC folds mathematical bold glyphs like "𝗘𝗣𝗜𝗦𝗢𝗗𝗘 𝗟𝗜𝗡𝗞𝗦" to ASCII.
                fun Element.normText() = Normalizer.normalize(text(), Normalizer.Form.NFKC)
                val unilink = aTags.find {
                    it.text().contains("V-Cloud", ignoreCase = true) ||
                    it.text().contains("Episode", ignoreCase = true) ||
                    it.text().contains("Download", ignoreCase = true)
                    val label = it.normText()
                    label.contains("V-Cloud", ignoreCase = true) ||
                    label.contains("Episode", ignoreCase = true) ||
                    label.contains("Download", ignoreCase = true)
                } ?: aTags.find {
                    it.text().contains("G-Direct", ignoreCase = true)
                    it.normText().contains("G-Direct", ignoreCase = true)
                }

                val eurl = unilink?.attr("href")
                    ?: return@amap emptyList<Triple<Int, Int, String>>()

                extractorGate.withPermit {
                    val links = Jsoup.parse(stripInlineAssets(app.get(eurl, timeout = 10L).text), eurl)
                        .select("p > a")
                        .map { it.attr("href") }
                    links.filter { it.contains("vcloud", true) }
                        .ifEmpty { links.filter { it.contains("hubcloud", true) } }
                        .mapIndexed { index, hostLink -> Triple(realSeason, index + 1, hostLink) }
                }
            }.flatten()

            for ((season, episode, vcloudlink) in scraped) {
                episodesMap.getOrPut(Pair(season, episode)) { mutableListOf() }.add(vcloudlink)
            }

            // PlayDrive goes last so the mirror list keeps its usual order, and
            // an episode only PlayDrive has still shows up.
            val playDriveList = playDriveDeferred.await()
            for (pd in playDriveList) {
                episodesMap.getOrPut(Pair(pd.season, pd.episode)) { mutableListOf() }.add(pd.url)
            }

            val responseData = awaitMeta()

            for ((key, value) in episodesMap.entries.sortedWith(compareBy({ it.key.first }, { it.key.second }))) {
                val episodeInfo = responseData?.meta?.videos?.find { it.season == key.first && it.episode == key.second }
                val playDriveInfo = playDriveList.find { it.season == key.first && it.episode == key.second }
                val data = value.map { source ->
                    EpisodeLink(source)
                }
                tvSeriesEpisodes.add(
                    newEpisode(data) {
                        this.name = episodeInfo?.name ?: episodeInfo?.title ?: playDriveInfo?.title
                        this.season = key.first
                        this.episode = key.second
                        this.posterUrl =
                            (episodeInfo?.thumbnail ?: playDriveInfo?.thumbnail)?.episodeThumb()
                        this.description = episodeInfo?.overview ?: playDriveInfo?.overview
                    }
                )
            }

            return@coroutineScope newTvSeriesLoadResponse(title, url, TvType.TvSeries, tvSeriesEpisodes) {
                // Inlined cards instead of the real artwork: no request, and on a
                // series that also drops Cinemeta's 117 KB metahub backdrop.
                this.posterUrl = SERIES_POSTER
                this.plot = description
                this.tags = genre
                this.score = Score.from10(imdbRating)
                this.year = year.toIntOrNull() ?: year.substringBefore("–").toIntOrNull()
                this.backgroundPosterUrl = SERIES_BACKDROP
                addActors(cast)
                addImdbUrl(imdbUrl)
            }
        } else {
            // The quality sits in the heading above each button, not on the
            // button itself (its own text is just "Download Now").
            var heading: String? = null
            val labelledButtons = mutableListOf<Pair<Element, String?>>()
            document.select("h1,h2,h3,h4,h5,h6,a:has(button.dwd-button)").forEach { el ->
                if (el.tagName().matches(headingTagRegex)) heading = el.text()
                else labelledButtons.add(el to heading)
            }

            // Each button points at an intermediate page holding one vcloud
            // href. Fetching all of them here is what made opening a movie
            // cost a request per quality, so the href is carried as-is and
            // that hop happens in loadLinks -- warmed in the background for
            // the first couple of qualities, which is what Play usually wants.
            val data = labelledButtons.mapNotNull { (button, label) ->
                // Test the raw attribute: fixUrl("") resolves to mainUrl, which
                // would smuggle the home page in as a playable source.
                button.attr("href").takeIf { it.isNotBlank() }
                    ?.let { EpisodeLink(fixUrl(it), label) }
            } + EpisodeLink(
                document.selectFirst("a[href*=playdrive]")?.attr("href")
                    ?.takeIf { it.isNotBlank() } ?: PLAYDRIVE_MISSING
            )

            // Warm the one quality most people actually press. Two chains were
            // ~150 KB of background traffic competing with this page's own
            // render; one is half that, and 720p is the pick it was usually
            // spent on anyway. No 720p on this title -> fall back to the first
            // button so Play is still warm.
            val warmable = data.filterNot { it.source.contains("playdrive") }
            val target = warmable.firstOrNull { it.label?.contains("720p", true) == true }
                ?: warmable.firstOrNull()
            prefetchIntermediateLinks(listOfNotNull(target?.let { it.source to it.label }))

            awaitMeta()

            return@coroutineScope newMovieLoadResponse(title, url, TvType.Movie, data) {
                this.posterUrl = MOVIE_POSTER
                this.plot = description
                this.tags = genre
                this.score = Score.from10(imdbRating)
                this.year = year.toIntOrNull()
                this.backgroundPosterUrl = MOVIE_BACKDROP
                addActors(cast)
                addImdbUrl(imdbUrl)
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val sources = parseJson<ArrayList<EpisodeLink>>(data)
        sources.amap {
            val source = it.source
            extractorGate.withPermit {
                when {
                    source.contains("playdrive") -> resolvePlayDrive(source, callback)
                    // The series branch still yields vcloud/hubcloud URLs directly.
                    source.contains("vcloud") || source.contains("hubcloud") ->
                        VCloud(it.label).getUrl(source, "", subtitleCallback, callback)
                    else ->
                        resolveIntermediateLink(source, it.label, subtitleCallback, callback)
                }
            }
        }
        return true
    }

    data class Meta(
        val id: String?,
        val imdb_id: String?,
        val type: String?,
        val poster: String?,
        val background: String?,
        val moviedb_id: Int?,
        val name: String?,
        val description: String?,
        val genre: List<String>?,
        val genres: List<String>?,
        val releaseInfo: String?,
        val status: String?,
        val runtime: String?,
        val cast: List<String>?,
        val language: String?,
        val country: String?,
        val imdbRating: String?,
        val year: String?,
        val videos: List<EpisodeDetails>?,
    )

    data class EpisodeDetails(
        val id: String?,
        val name: String?,
        val title: String?,
        val season: Int,
        val episode: Int,
        val released: String?,
        val firstAired: String?,
        val overview: String?,
        val thumbnail: String?,
        val moviedb_id: Int?,
        val imdb_id: String?,
        val imdbSeason: Int?,
        val imdbEpisode: Int?,
    )

    data class ResponseData(
        val meta: Meta,
    )

    data class EpisodeLink(
        val source: String,
        val label: String? = null
    )

    data class VegaSearchResponse(
        val hits: List<VegaHit>
    )

    data class VegaHit(
        val document: VegaDocument
    )

    data class VegaDocument(
        val id: String,
        val imdb_id: String?,
        val post_title: String,
        val permalink: String,
        val post_thumbnail: String
    )

    companion object {
        // The sites send Cache-Control: no-store, so OkHttp can never reuse a
        // response. Rows are cached per provider (`vglistKey`) so VegaMovies
        // and RogMovies never overwrite or expire each other's rows.
        private const val HOME_CACHE_TTL_MS = 10 * 60 * 1000L
        private val providerHomeCaches =
            ConcurrentHashMap<String, ConcurrentHashMap<String, Pair<Long, List<SearchResponse>>>>()
    }
}
