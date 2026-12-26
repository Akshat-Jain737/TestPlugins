package com.vegalease

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.net.URI
import com.lagradost.api.Log
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

fun getBaseUrl(url: String): String {
    try {
        return URI(url).let {
            "${it.scheme}://${it.host}"
        }
    } catch (e: Exception) {
        return url
    }
}

fun getIndexQuality(str: String?): Int {
    if (str.isNullOrBlank()) return Qualities.Unknown.value

    Regex("""(\d{3,4})[pP]""").find(str)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
        return it
    }

    val lowerStr = str.lowercase()
    return when {
        lowerStr.contains("8k") -> 4320
        lowerStr.contains("4k") -> 2160
        lowerStr.contains("2k") -> 1440
        else -> Qualities.Unknown.value
    }
}

private const val DYNAMIC_URLS_JSON =
    "https://raw.githubusercontent.com/SaurabhKaperwan/Utils/refs/heads/main/urls.json"

private var dynamicUrlsCache: Map<String, String>? = null

suspend fun getLatestBaseUrl(baseUrl: String, source: String): String {
    val urls = dynamicUrlsCache ?: run {
        val fetched = try {
            app.get(DYNAMIC_URLS_JSON, timeout = 10L).parsedSafe<Map<String, String>>().orEmpty()
        } catch (e: Exception) {
            emptyMap()
        }
        if (fetched.isNotEmpty()) dynamicUrlsCache = fetched
        fetched
    }
    return urls[source]?.takeIf { it.isNotBlank() } ?: baseUrl
}

// Both live sites link to vglist.pics as their index, and it carries a button
// per site whose destination sits in plain JS on the page -- one request, one
// regex, no WebView. Note vglist.nl is a different, stale chain (three landing
// pages deep, no RogMovies link at all); .pics is the live one.
//
// The URL it hands back is usually a forwarder rather than the site itself
// (vegamovies -> vegamovies.free -> vegamovies.latino), so follow it and keep
// wherever it actually lands.
private const val VGLIST = "https://vglist.pics/?re="

// The page redirects with a meta refresh and repeats the target in a
// "Click here if not redirected" link, so try both before falling back to
// scanning for any non-boilerplate URL.
private val vglistMetaRefreshRegex =
    Regex("""http-equiv=["']refresh["'][^>]*url=([^"'>\s]+)""", RegexOption.IGNORE_CASE)
private val vglistManualLinkRegex =
    Regex("""href=["']([^"']+)["'][^>]*class=["'][^"']*manual-link""", RegexOption.IGNORE_CASE)
private val bareUrlRegex =
    Regex("""https?://[a-z0-9.-]+\.[a-z]{2,}[^"'\s<>]*""", RegexOption.IGNORE_CASE)
private val vglistNoiseRegex =
    Regex("""google|gstatic|cloudflare|jsdelivr|w3\.org|schema\.org|jquery|fontawesome""",
        RegexOption.IGNORE_CASE)
private val fullSiteRedirectRegex =
    Regex("""t\.href\s*=\s*["']([^"']*\?re=[^"']+)["']""", RegexOption.IGNORE_CASE)

private val resolvedDomains = ConcurrentHashMap<String, String>()
private val readmeDomains = ConcurrentHashMap<String, String>()

private const val README_RAW_URL =
    "https://raw.githubusercontent.com/Akshat-Jain737/TestPlugins/master/README.md"

// Checks README.md on GitHub so manual phone edits or scheduled updates take
// effect immediately without needing a plugin rebuild.
suspend fun resolveFromReadme(key: String): String? {
    readmeDomains[key]?.let { return it }
    return try {
        val text = app.get(README_RAW_URL, timeout = 10L).text
        val regex = Regex("""\*\*$key:\*\*\s*(https?://[^\s<>]+)""", RegexOption.IGNORE_CASE)
        regex.find(text)?.groupValues?.get(1)?.trimEnd('/')
            ?.takeIf { it.startsWith("http") }
            ?.also {
                readmeDomains[key] = it
                Log.d("Vega", "README resolved $key -> $it")
            }
    } catch (e: Exception) {
        Log.d("Vega", "README lookup failed for $key: ${e.message}")
        null
    }
}

// Returns null rather than throwing, so a caller that cannot resolve simply
// keeps the domain it already had.
suspend fun resolveSiteUrl(key: String): String? {
    resolvedDomains[key]?.let { return it }
    return try {
        val page = app.get("$VGLIST$key", timeout = 15L).text
        val target = vglistMetaRefreshRegex.find(page)?.groupValues?.get(1)
            ?: vglistManualLinkRegex.find(page)?.groupValues?.get(1)
            ?: bareUrlRegex.findAll(page)
                .map { it.value }
                .firstOrNull { !vglistNoiseRegex.containsMatchIn(it) }
            ?: return null

        val response = app.get(target, timeout = 20L)
        if (!response.isSuccessful) return null
        val fullSitePath = fullSiteRedirectRegex.find(response.text)?.groupValues?.get(1)
        val finalResponse = if (fullSitePath != null) {
            val nextUrl = if (fullSitePath.startsWith("http")) fullSitePath
            else "${getBaseUrl(response.url).trimEnd('/')}/${fullSitePath.trimStart('/')}"
            app.get(nextUrl, timeout = 20L).takeIf { it.isSuccessful } ?: response
        } else {
            response
        }
        getBaseUrl(finalResponse.url)
            .takeIf { it.startsWith("http") }
            ?.also {
                resolvedDomains[key] = it
                Log.d("Vega", "vglist resolved $key -> $it")
            }
    } catch (e: Exception) {
        Log.d("Vega", "vglist lookup failed for $key: ${e.message}")
        null
    }
}

const val PLAYDRIVE_MISSING = "playdrive-missing"

private const val RESOLVED_LINK_TTL_MS = 5 * 60 * 1000L
private val resolvedLinks = ConcurrentHashMap<String, Pair<Long, List<ExtractorLink>>>()
private val intermediateLinks = ConcurrentHashMap<String, Pair<Long, String>>()
private val prefetchScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

// A TTL alone never frees anything -- it only makes a stale entry unreadable.
// Sweep on write so a long browsing session does not accumulate every link it
// has ever looked at.
private fun pruneLinkCaches() {
    val cutoff = System.currentTimeMillis() - RESOLVED_LINK_TTL_MS
    resolvedLinks.entries.removeAll { it.value.first < cutoff }
    intermediateLinks.entries.removeAll { it.value.first < cutoff }
}

// Unbounded fan-out means a 12-quality page opens 12 resolution chains at
// once, each of which can hedge into a second request. Cap the top-level
// chains so the tail does not blow out on mobile and we stay clear of the
// hosts' rate limits. Only ever taken at the outermost level -- taking it
// again inside a held permit would deadlock.
val extractorGate = Semaphore(4)

private val vcloudHrefRegex = Regex("href=\"([^\"]*vcloud[^\"]*)\"", RegexOption.IGNORE_CASE)

// A movie page's download button points at an intermediate page whose only
// useful content is a single vcloud href. Walking that hop at load time cost
// one request per quality before the page could even open, so it happens at
// play time instead.
private suspend fun intermediateVCloudHref(url: String): String? {
    intermediateLinks[url]?.let { (foundAt, href) ->
        if (System.currentTimeMillis() - foundAt < RESOLVED_LINK_TTL_MS) return href
    }
    val html = try {
        app.get(url, timeout = 10L).text
    } catch (e: Exception) {
        Log.d("Vega", "intermediate fetch failed: ${e.message}")
        return null
    }
    val href = vcloudHrefRegex.find(html)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
    if (href != null) {
        pruneLinkCaches()
        intermediateLinks[url] = System.currentTimeMillis() to href
    }
    return href
}

suspend fun resolveIntermediateLink(
    url: String,
    label: String?,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
) {
    val vcloud = intermediateVCloudHref(url)
    if (vcloud != null) VCloud(label).getUrl(vcloud, "", subtitleCallback, callback)
    else loadExtractor(url, "", subtitleCallback, callback)
}

// Resolution is the slow part of pressing Play, so start it while the user is
// still looking at the movie page. Results land in resolvedLinks, which
// VCloud.getUrl replays with zero hops. The label has to be carried through:
// resolvedLinks is keyed on url alone, so a prefetch that dropped it would
// serve back links with a blank quality header.
fun prefetchIntermediateLinks(sources: List<Pair<String, String?>>) {
    sources.forEach { (url, label) ->
        prefetchScope.launch {
            try {
                val vcloud = intermediateVCloudHref(url) ?: return@launch
                val cached = resolvedLinks[vcloud]
                if (cached != null &&
                    System.currentTimeMillis() - cached.first < RESOLVED_LINK_TTL_MS
                ) return@launch
                VCloud(label).getUrl(vcloud, "", {}, {})
            } catch (e: Exception) {
                Log.d("Vega", "prefetch failed: ${e.message}")
            }
        }
    }
}

// vcloud responds anywhere from 0.5s to 30s for identical content, so a request
// that has gone quiet is usually bad luck rather than a slow server. Send a
// second one and keep whichever arrives first.
suspend fun hedgedGet(url: String, hedgeAfterMs: Long = 3000L): String = coroutineScope {
    val first = async { app.get(url, timeout = 25L).text }
    select {
        first.onAwait { it }
        onTimeout(hedgeAfterMs) {
            val second = async { app.get(url, timeout = 25L).text }
            try {
                select {
                    first.onAwait { it }
                    second.onAwait { it }
                }
            } finally {
                first.cancel()
                second.cancel()
            }
        }
    }
}

// playdrive hides the HLS master behind base64+XOR, but publishes the key in
// the page. Read the key rather than hardcoding it, so a key rotation does not
// break us — only a change of scheme would.
suspend fun resolvePlayDrive(embedUrl: String, callback: (ExtractorLink) -> Unit) {
    // Block body, so the return type is Unit whatever Log.d hands back and
    // every `return bail(...)` below type-checks.
    fun bail(stage: String) {
        Log.d("Vega", "playdrive gave up: $stage")
    }

    if (embedUrl == PLAYDRIVE_MISSING) return bail("no Watch Online link on page")

    val html = try {
        hedgedGet(embedUrl)
    } catch (e: Exception) {
        return bail("fetch ${e.javaClass.simpleName}")
    }
    val key = sealKey(html) ?: return bail("no seal key (${html.length}B)")
    val sealed = Regex("\"video_url\"\\s*:\\s*\"(pa!~[^\"]+)\"").find(html)?.groupValues?.get(1)
        ?: return bail("no video_url")
    val master = unseal(sealed, key)?.takeIf { it.startsWith("http") }
        ?: return bail("unseal failed")

    // Audio is a separate rendition group in the master, so pointing the player
    // at an individual variant would give silent video. Keep the adaptive
    // master and label it with its best resolution instead. That label is the
    // only reason to fetch the master, so never let it hold the link back --
    // on a miss the player still gets the same adaptive stream, just unlabelled.
    val best = withTimeoutOrNull(1000L) {
        try {
            bestVariantQuality(app.get(master, referer = embedUrl, timeout = 15L).text)
        } catch (e: Exception) {
            null
        }
    }

    callback(
        newExtractorLink(
            "PlayDrive",
            "PlayDrive ${best?.let { "${it}p" } ?: "[HLS]"} Auto",
            master,
            ExtractorLinkType.M3U8
        ) {
            this.referer = embedUrl
            this.quality = best ?: Qualities.Unknown.value
        }
    )
}

private val streamInfRegex = Regex("#EXT-X-STREAM-INF:([^\\r\\n]*)")
private val stableVariantIdRegex = Regex("STABLE-VARIANT-ID=\"?(\\d{3,4})[pP]")
private val resolutionRegex = Regex("RESOLUTION=(\\d+)x(\\d+)")

// These masters are letterboxed: the 1080p rendition is advertised as
// 1918x884 and the 720p one as 1280x590, so the height is not the name the
// site (or the user) knows the rendition by. Trust STABLE-VARIANT-ID, which
// carries the real label, and fall back to the width.
private fun variantQuality(attributes: String): Int? {
    stableVariantIdRegex.find(attributes)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
    val resolution = resolutionRegex.find(attributes) ?: return null
    val width = resolution.groupValues[1].toIntOrNull() ?: return null
    val height = resolution.groupValues[2].toIntOrNull()
    return when {
        width >= 3600 -> 2160
        width >= 2400 -> 1440
        width >= 1800 -> 1080
        width >= 1200 -> 720
        width >= 800 -> 480
        width >= 600 -> 360
        else -> height
    }
}

fun bestVariantQuality(masterPlaylist: String): Int? =
    streamInfRegex.findAll(masterPlaylist)
        .mapNotNull { variantQuality(it.groupValues[1]) }
        .maxOrNull()

private fun sealKey(html: String): String? =
    Regex("__PA_SEAL_KEY__\\s*=\\s*\"([^\"]+)\"").find(html)?.groupValues?.get(1)

data class PlayDriveEpisode(
    val season: Int,
    val episode: Int,
    val url: String,
    val title: String? = null,
    val overview: String? = null,
    val thumbnail: String? = null,
)

private data class PaSeries(
    val seasons: Map<String, PaSeason>? = null,
)

private data class PaSeason(
    val number: Int? = null,
    val episodes: Map<String, PaEpisode>? = null,
)

private data class PaEpisode(
    val number: Int? = null,
    val title: String? = null,
    val overview: String? = null,
    val still: String? = null,
)

private val episodePathRegex = Regex("/s-?\\d+/ep-?\\d+/?$", RegexOption.IGNORE_CASE)

// A series embed page ships the whole show in window.__PA_SERIES__, so one
// fetch gives every episode of every season. Each episode has its own
// /s-01/ep-01 page that resolvePlayDrive can handle at play time, which keeps
// the signed master URL fresh instead of pinning one at load time.
suspend fun playDriveEpisodes(embedUrl: String): List<PlayDriveEpisode> {
    val html = try {
        app.get(embedUrl, timeout = 15L).text
    } catch (e: Exception) {
        Log.d("Vega", "playdrive series fetch failed: ${e.message}")
        return emptyList()
    }
    val series = extractJsObject(html, "__PA_SERIES__")
        ?.let { tryParseJson<PaSeries>(it) }
        ?: return emptyList()
    val base = embedUrl.trimEnd('/').replace(episodePathRegex, "")

    return series.seasons.orEmpty().flatMap { (seasonKey, season) ->
        val seasonNumber = season.number ?: seasonKey.toIntOrNull() ?: return@flatMap emptyList()
        season.episodes.orEmpty().mapNotNull { (episodeKey, episode) ->
            val episodeNumber = episode.number ?: episodeKey.toIntOrNull() ?: return@mapNotNull null
            PlayDriveEpisode(
                season = seasonNumber,
                episode = episodeNumber,
                url = "$base/s-%02d/ep-%02d".format(seasonNumber, episodeNumber),
                title = episode.title,
                overview = episode.overview,
                thumbnail = episode.still,
            )
        }
    }.sortedWith(compareBy({ it.season }, { it.episode }))
}

// The page assigns these as `window.X = {...};` inline, so take the balanced
// object rather than trying to regex a nested JSON blob out of it.
private fun extractJsObject(html: String, name: String): String? {
    val marker = Regex("window\\.$name\\s*=\\s*\\{").find(html) ?: return null
    var depth = 0
    var inString = false
    var escaped = false
    var index = marker.range.last
    while (index < html.length) {
        val c = html[index]
        when {
            escaped -> escaped = false
            inString && c == '\\' -> escaped = true
            c == '"' -> inString = !inString
            inString -> {}
            c == '{' -> depth++
            c == '}' -> {
                depth--
                if (depth == 0) return html.substring(marker.range.last, index + 1)
            }
        }
        index++
    }
    return null
}

private fun unseal(sealed: String, key: String): String? = try {
    val raw = android.util.Base64.decode(
        sealed.removePrefix("pa!~"),
        android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
    )
    String(ByteArray(raw.size) { (raw[it].toInt() xor key[it % key.length].code).toByte() })
} catch (e: Exception) {
    null
}

private fun mirrorPriority(text: String, link: String): Int = when {
    link.contains("pixeldra") -> 0
    text.contains("FSL Server") -> 1
    text.contains("FSLv2") -> 2
    text.contains("Mega Server") -> 3
    text.contains("Download File") -> 4
    text.contains("BuzzServer") -> 5
    text.contains("Gofile") -> 6
    else -> 7
}

open class VCloud(private val labelHint: String? = null) : ExtractorApi() {
    override val name: String = "V-Cloud"
    override val mainUrl: String = "https://vcloud.*"
    override val requiresReferer = false

    fun extractPxlUrl(html: String): String? {
        val regex = Regex("""var\s+pxl\s*=\s*["']([^"']+)["']""")
        return regex.find(html)?.groupValues?.get(1)
    }

    fun extractDoubleAtob(html: String): String? {
        val regex = Regex("""var\s+url\s*=\s*atob\s*\(\s*atob\s*\(\s*['"]([^'"]+)['"]\s*\)\s*\)""")
        return regex.find(html)?.groupValues?.get(1)?.let { base64Decode(base64Decode(it)) }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        resolvedLinks[url]?.let { (resolvedAt, links) ->
            if (System.currentTimeMillis() - resolvedAt < RESOLVED_LINK_TTL_MS) {
                links.forEach(callback)
                return
            }
        }

        val collected = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val emit: (ExtractorLink) -> Unit = { collected.add(it); callback(it) }

        var baseUrl = getBaseUrl(url)

        val latestBaseUrl = if(url.contains("hubcloud")) {
            getLatestBaseUrl(baseUrl, "hubcloud")
        } else {
            getLatestBaseUrl(baseUrl, "vcloud")
        }

        var newUrl = url

        if(baseUrl != latestBaseUrl) {
            newUrl = url.replace(baseUrl, latestBaseUrl)
            baseUrl = latestBaseUrl
        }

        val doc = Jsoup.parse(hedgedGet(newUrl), baseUrl)

        var link = if(newUrl.contains("/video/")) {
            doc.selectFirst("div.vd > center > a") ?. attr("href") ?: ""
        }
        else {
            val scriptTag = doc.selectFirst("script:containsData(url)")?.toString() ?: ""

            if(newUrl.contains("vcloud")) {
                extractDoubleAtob(scriptTag) ?: ""
            } else {
                Regex("var url = '([^']*)'").find(scriptTag) ?. groupValues ?. get(1) ?: ""
            }
        }

        if(!link.startsWith("https://")) link = baseUrl + link

        val document = Jsoup.parse(hedgedGet(link), baseUrl)
        val rawHeader = document.select("div.card-header").text()
        val size = document.select("i#size").text()
        // The vcloud page often has no usable quality; the movie page heading does.
        val header = rawHeader.ifBlank { labelHint.orEmpty() }
        val quality = getIndexQuality(rawHeader)
            .takeIf { it != Qualities.Unknown.value }
            ?: getIndexQuality(labelHint)

        suspend fun myCallback( link: String, server: String = "") {
            emit(
                newExtractorLink(
                    "${name}${server}",
                    "${name}${server} ${header}[${size}]",
                    link,
                    ExtractorLinkType.VIDEO
                ) {
                    this.quality = quality
                }
            )
        }

        // Pixeldrain first, then FSL. Both are already resolved by this point --
        // Pixeldrain's URL is synthesised from the inline `var pxl` and FSL is a
        // plain href -- so neither costs a request, and emitting them in that
        // order puts the two fastest mirrors at the head of the player's list.
        // The page's own order is arbitrary and `amap` made it worse by racing.
        val ordered = document.select("h2 a.btn")
            .sortedBy { mirrorPriority(it.text(), it.attr("href")) }

        val costly = mutableListOf<Element>()
        for (button in ordered) {
            val link = button.attr("href")
            val text = button.text()
            when {
                link.contains("pixeldra") -> {
                    val pixelLink = extractPxlUrl(document.toString())
                    if (pixelLink != null) {
                        val baseUrlLink = getBaseUrl(pixelLink)
                        val finalURL = if (pixelLink.contains("download", true)) pixelLink
                        else "$baseUrlLink/api/file/${pixelLink.substringAfterLast("/")}?download"
                        myCallback(finalURL, "[Pixeldrain]")
                    }
                }
                text.contains("FSL Server") -> myCallback(link, "[FSL Server]")
                text.contains("FSLv2") -> myCallback(link, "[FSLv2 Server]")
                text.contains("Mega Server") -> myCallback(link, "[Mega Server]")
                text.contains("Download File") -> myCallback(link)
                // These two are the only mirrors that still need network, so
                // they go last and run in parallel once the free ones are listed.
                text.contains("BuzzServer") || text.contains("Gofile") -> costly.add(button)
                else -> Log.d("Error", "No Server matched")
            }
        }

        costly.amap { button ->
            val link = button.attr("href")
            if (button.text().contains("BuzzServer")) {
                val dlink = app.get("$link/download", referer = link, allowRedirects = false)
                    .headers["hx-redirect"].orEmpty()
                if (dlink.isNotEmpty()) myCallback(getBaseUrl(link) + dlink, "[BuzzServer]")
            } else {
                loadExtractor(link, "", subtitleCallback, emit)
            }
        }

        if (collected.isNotEmpty()) {
            pruneLinkCaches()
            resolvedLinks[url] = System.currentTimeMillis() to collected.toList()
        }
    }
}
