package com.vegalease

import com.lagradost.cloudstream3.*

class RogMoviesProvider : VegaMoviesProvider() {
    override var mainUrl = "https://rogmovies.beauty"
    override var name = "RogMovies"
    override val hasMainPage = true
    override var lang = "hi"
    override val hasDownloadSupport = true
    override val vglistKey = "rogmovies"

    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries
    )

    // "%s" takes a page suffix, not a number: the site 301s /page/1/ to the
    // bare path, and the /category/ prefix costs another redirect.
    override val mainPage = mainPageOf(
        "$mainUrl/%s" to "Home",
        "$mainUrl/web-series/netflix/%s" to "Netflix",
        "$mainUrl/web-series/disney-plus-hotstar/%s" to "Disney Plus Hotstar",
        "$mainUrl/web-series/amazon-prime-video/%s" to "Amazon Prime"
    )
}
