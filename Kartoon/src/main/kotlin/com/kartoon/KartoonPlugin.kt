package com.kartoon

import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addScore
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.*
import java.net.URLEncoder
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@CloudstreamPlugin
class Kartoon : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(KartoonProvider())
    }
}

internal data class DlLink(val gatewayUrl: String, val chip: String, val heading: String)

internal data class PayloadLink(
    val url: String,
    val kind: String = "",
    val heading: String = "",
    val idx: Int = 0,
    val isGateway: Boolean = true,
    val season: Int? = null,
    val episode: Int? = null,
)

internal data class LinkPayload(val pageUrl: String, val links: List<PayloadLink>, val imdbId: String? = null) {
    fun toJson(): String {
        val arr = JSONArray()
        links.forEach {
            arr.put(
                JSONObject().put("u", it.url).put("k", it.kind).put("h", it.heading)
                    .put("i", it.idx).put("g", it.isGateway)
                    .put("s", it.season ?: JSONObject.NULL).put("e", it.episode ?: JSONObject.NULL),
            )
        }
        return JSONObject().put("page", pageUrl).put("links", arr)
            .put("imdb", imdbId ?: JSONObject.NULL).toString()
    }

    companion object {
        fun fromJson(data: String): LinkPayload? {
            val o = runCatching { JSONObject(data) }.getOrNull() ?: return null
            val arr = o.optJSONArray("links") ?: return null
            val links = (0 until arr.length()).mapNotNull { i ->
                val l = arr.optJSONObject(i) ?: return@mapNotNull null
                val u = l.optString("u").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                PayloadLink(
                    url = u,
                    kind = l.optString("k"),
                    heading = l.optString("h"),
                    idx = l.optInt("i", 0),
                    isGateway = l.optBoolean("g", true),
                    season = l.optInt("s", -1).takeIf { it > 0 },
                    episode = l.optInt("e", -1).takeIf { it > 0 },
                )
            }
            return LinkPayload(o.optString("page"), links, o.optString("imdb").takeIf { it.startsWith("tt") })
        }
    }
}

class KartoonProvider : MainAPI() {

    companion object {
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36"

        const val TAG = "Provider"

        const val SEED = "https://kartoon.to"
        const val SEED_WWW = "https://www.kartoon.to"

        val SEEDS = listOf(SEED, SEED_WWW)

        const val LANDING_PROBE = "/?re=vg&t=2"

        const val LIVE_FILL_MS = 30_000L

        const val SEARCH_MAX_RESULTS = 10

        const val SEARCH_TIMEOUT_SEC = 12L

        const val INDEX_PROBE = "film"

        const val HEAL_COOLDOWN_MS = 60_000L

        val GENXFM_REGEX = Regex(
            """https?://[a-z0-9.\-]*nexdrive\.[a-z]{2,10}/genxfm[^\s"'<>\\]+""",
            RegexOption.IGNORE_CASE,
        )

        val FILE_HOST_REGEX = Regex(
            """https?://[^\s"'<>]*?(?:fastdl\.[a-z]{2,10}|vcloud\.[a-z]{2,10}|hubcloud\.[a-z]{2,10}|filepress\.[a-z]{2,10}|gpdl\.[a-z]{2,10}|drive\.google\.com)[^\s"'<>\\]*""",
            RegexOption.IGNORE_CASE,
        )

        val DOWNLOAD_HEADING = Regex(
            """(?i)(\d{3,4}p\b|4K|WEB[\s-]?DL|WEBRip|Blu\s?Ray|BD-?Rip|HD-?Rip|DVDRip|x26[45]|HEVC|AVC\b|\d+(?:\.\d+)?\s?(?:GB|MB)(?:/|\b)|/ZiP|/ZIP|\bZIP\b|Batch|Season\s*\d|\bPack\b|Complete|DUAL\s*[- ]?AUDIO|HINDI|TAMIL|TELUGU|\bEP(?:\.|ISODE)?\s*\d|S\d{1,2}[\s._-]?E\d{1,3}|Download|Watch Online)""",
        )
    }

    override var mainUrl = SEED

    override var name = "Kartoon"
    override var lang = "hi"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val commonHeaders = mapOf("User-Agent" to UA, "Accept-Language" to "en-US,en;q=0.9")
    private var cfKiller: CloudflareKiller? = null

    private val lastHeal = java.util.concurrent.atomic.AtomicLong(0L)

    override val mainPage
        get() = mainPageOf(
            Pair("$mainUrl/", "Latest Releases"),
            Pair("$mainUrl/dual-audio-movies/", "Dual Audio Movies"),
            Pair("$mainUrl/hindi-dubbed-movies/", "Hindi Dubbed"),
            Pair("$mainUrl/cartoon-series/", "Cartoons"),
            Pair("$mainUrl/anime-series/", "Anime"),
            Pair("$mainUrl/web-series/", "Web Series"),
        )

    internal fun isChallenge(doc: Document): Boolean {
        val t = doc.title()
        return t.contains("just a moment", true) || t.contains("checking your browser", true)
    }

    internal fun isParked(doc: Document): Boolean {
        val head = doc.title().lowercase() + " " + doc.body().text().take(600).lowercase()
        return head.contains("coming soon") && head.contains("domain is") ||
            head.contains("this domain is for sale") || head.contains("parked free") ||
            head.contains("domain has been parked")
    }

    internal fun isUsable(doc: Document): Boolean = !isChallenge(doc) && !isParked(doc)

    suspend fun fetchDoc(
        url: String,
        timeoutSeconds: Long = 12,
        headers: Map<String, String> = commonHeaders,
    ): Document? = fetchDocWithUrl(url, timeoutSeconds, headers)?.first

    internal suspend fun fetchDocWithUrl(
        url: String,
        timeoutSeconds: Long = 12,
        headers: Map<String, String> = commonHeaders,
    ): Pair<Document, String>? {
        try {
            val res = app.get(url, timeout = timeoutSeconds, headers = headers)
            if (isUsable(res.document)) return res.document to res.url
            if (!isChallenge(res.document)) return null
        } catch (e: Exception) {
        }
        return try {
            val killer = cfKiller ?: CloudflareKiller().also { cfKiller = it }
            val res = app.get(url, timeout = 20, headers = headers, interceptor = killer)
            if (isUsable(res.document)) res.document to res.url else { cfKiller = null; null }
        } catch (e: Exception) {
            null
        }
    }

    internal fun isLanding(doc: Document): Boolean =
        doc.selectFirst("#stx") != null || doc.body().html().contains("qikly.pro/host")

    internal fun isChallengeBody(text: String): Boolean {
        val head = text.take(2500).lowercase()
        return head.contains("just a moment") || head.contains("checking your browser") ||
            head.contains("cf-chl-") || head.contains("challenge-platform")
    }

    private suspend fun liveDoc(seed: String): Pair<Document, String>? {
        val first = fetchDocWithUrl(seed, 10) ?: return null
        if (!isLanding(first.first)) return first
        val origin = DomainResolver.originOf(first.second) ?: return null
        return fetchDocWithUrl(origin + LANDING_PROBE, 12)?.takeUnless { isLanding(it.first) }
    }

    internal suspend fun searchIndexJson(base: String, query: String): String? {
        val url = "$base/ts-search.php?q=${URLEncoder.encode(query.trim(), "UTF-8")}&page=1"
        val headers = commonHeaders + mapOf("Referer" to "$base/")
        val direct = runCatching {
            app.get(url, timeout = SEARCH_TIMEOUT_SEC, headers = headers).text
        }.getOrNull()
        if (direct != null && direct.trimStart().startsWith("{")) return direct
        if (direct != null && !isChallengeBody(direct)) {
            Log.w(TAG, "index: the main site answered non-JSON (${direct.take(60).replace("\n", " ")})")
            return null
        }
        val solved = runCatching {
            val killer = cfKiller ?: CloudflareKiller().also { cfKiller = it }
            app.get(url, timeout = SEARCH_TIMEOUT_SEC + 8, headers = headers, interceptor = killer).text
        }.getOrNull()
        return solved?.takeIf { it.trimStart().startsWith("{") }
    }

    private suspend fun wpSearchProbe(base: String): Boolean {
        val doc = fetchDoc("$base/?s=$INDEX_PROBE", timeoutSeconds = 10) ?: return false
        return parseListing(doc).isNotEmpty()
    }

    private suspend fun verifiedBase(candidate: String): Boolean =
        searchIndexJson(candidate, INDEX_PROBE) != null || wpSearchProbe(candidate)

    private suspend fun verifiedBase(family: String, seeds: List<String>): String? {
        for (seed in seeds) {
            val live = liveDoc(seed) ?: continue
            val origin = DomainResolver.originOf(live.second) ?: continue
            for (candidate in listOf(origin) + DomainResolver.candidates(live.first, family)) {
                if (verifiedBase(candidate)) return candidate
            }
        }
        if (seeds.any { it == mainUrl } && verifiedBase(mainUrl)) return mainUrl
        return null
    }

    suspend fun refreshDomains() {
        val healed = verifiedBase("kartoon", SEEDS)
        healed?.let {
            if (it != mainUrl) Log.i(TAG, "heal: main site host $it (was $mainUrl)")
            mainUrl = it
        }
        if (healed == null) Log.w(TAG, "heal: no host served the index")
        lastHeal.set(System.currentTimeMillis())
    }

    internal object DomainResolver {
        fun pick(doc: Document, family: String): String? = candidates(doc, family).firstOrNull()

        fun candidates(doc: Document, family: String): List<String> =
            doc.select("a[href]")
                .mapNotNull {
                    Regex("""https?://[a-z0-9.\-]*$family\.[a-z]{2,10}""", RegexOption.IGNORE_CASE)
                        .find(it.attr("abs:href"))?.value?.lowercase()
                }
                .filterNot { it.contains("apk") || it.endsWith(".cfd") }
                .groupingBy { it }.eachCount()
                .entries.sortedByDescending { it.value }
                .map { it.key }

        fun originOf(url: String): String? =
            Regex("""^https?://[^/]+""").find(url)?.value
    }

    override suspend fun search(query: String): List<SearchResponse>? = coroutineScope {
        if (query.isBlank()) return@coroutineScope emptyList()
        val site = async { siteSearchFuzzy(candidateBases(), query) }
        val tmdb = async { MetadataService.search(query, 8) }

        var hits = site.await()
        val tmdbItems = tmdb.await()
        if (hits.isEmpty() && System.currentTimeMillis() - lastHeal.get() > HEAL_COOLDOWN_MS) {
            refreshDomains()
            hits = siteSearchFuzzy(candidateBases(), query)
        }
        if (hits.isEmpty()) {
            Log.w(TAG, "search: no hits for '$query' (host=$mainUrl)")
            return@coroutineScope emptyList()
        }
        Log.i(TAG, "search: '$query' -> ${hits.size} hits")

        val extra = withTimeoutOrNull(6000L) { expansionHits(tmdbItems, hits) }.orEmpty()
        if (extra.isNotEmpty()) hits = (hits + extra).distinctBy { it.url }

        val ranked = rankSearchResults(query, hits, tmdbItems).dedupeByName().take(SEARCH_MAX_RESULTS)
        backfillPosters(ranked, tmdbItems)
        ranked
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    private fun candidateBases(): List<String> = (listOf(mainUrl) + SEEDS).distinct()

    internal suspend fun siteSearchFuzzy(bases: List<String>, query: String): List<SearchResponse> {
        for (base in bases) {
            val hits = siteSearchFuzzy(base, query)
            if (hits.isNotEmpty()) return hits
        }
        return emptyList()
    }

    internal suspend fun siteSearchFuzzy(baseUrl: String, query: String): List<SearchResponse> {
        val queries = buildList {
            add(query)
            addAll(queryVariants(query, max = 1))
        }.distinct()
        if (queries.size == 1) return siteSearch(baseUrl, query)
        return coroutineScope {
            queries.map { q -> async { siteSearch(baseUrl, q) } }
                .awaitAll().flatten().distinctBy { it.url }
        }
    }

    internal suspend fun siteSearch(baseUrl: String, query: String): List<SearchResponse> {
        val json = searchIndexJson(baseUrl, query)
        if (json != null) return parseSearchHits(json, baseUrl)
        return wpSearch(baseUrl, query)
    }

    internal suspend fun wpSearch(baseUrl: String, query: String): List<SearchResponse> {
        val url = "$baseUrl/?s=${URLEncoder.encode(query.trim(), "UTF-8")}"
        val doc = fetchDoc(url, timeoutSeconds = SEARCH_TIMEOUT_SEC) ?: return emptyList()
        val items = parseListing(doc)
        if (items.isEmpty()) return emptyList()
        val kept = items.filter { relevanceScore(query, it.name) >= 0.4 }
        return kept.ifEmpty {
            items.filter { relevanceScore(query, it.name) > 0.0 }.sortedByDescending { relevanceScore(query, it.name) }.take(5)
        }
    }

    private suspend fun expansionHits(
        tmdb: List<MetadataService.TmdbItem>,
        existing: List<SearchResponse>,
    ): List<SearchResponse> {
        if (tmdb.isEmpty()) return emptyList()
        val uncovered = tmdb.take(4).filter { item ->
            existing.none { bestTmdbMatch(listOf(item), it.name, yearOf(it)) != null }
        }
        if (uncovered.isEmpty()) return emptyList()
        val probes = uncovered.mapNotNull { item ->
            probeTokens(item.name).take(3).joinToString(" ").trim().ifBlank { null }
        }.distinct().take(3)
        if (probes.isEmpty()) return emptyList()
        val sem = Semaphore(2)
        return coroutineScope {
            probes.map { probe ->
                async {
                    sem.acquire()
                    try {
                        withTimeoutOrNull(4500L) {
                            siteSearchFuzzy(candidateBases(), probe)
                        }.orEmpty()
                    } finally {
                        sem.release()
                    }
                }
            }.awaitAll().flatten()
        }
    }

    internal fun yearOf(r: SearchResponse): Int? = when (r) {
        is MovieSearchResponse -> r.year
        is TvSeriesSearchResponse -> r.year
        else -> null
    }

    internal fun rankSearchResults(
        query: String,
        results: List<SearchResponse>,
        tmdb: List<MetadataService.TmdbItem>,
    ): List<SearchResponse> {
        val scored = results.map { r -> r to combinedScore(query, r.name, yearOf(r), tmdb) }
        return scored.sortedWith(
            compareByDescending<Pair<SearchResponse, Double>> { it.second }
                .thenByDescending { yearOf(it.first) ?: 0 },
        ).map { it.first }
    }

    internal fun parseSearchHits(json: String, baseUrl: String): List<SearchResponse> {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val hits = root.optJSONArray("hits") ?: return emptyList()
        return (0 until hits.length()).mapNotNull { i ->
            val doc = hits.optJSONObject(i)?.optJSONObject("document") ?: return@mapNotNull null
            val permalink = doc.optString("permalink").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val rawTitle = doc.optString("post_title").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = cleanSearchTitle(rawTitle)
            if (title.isBlank()) return@mapNotNull null
            val absolute = if (permalink.startsWith("http")) permalink else baseUrl.trimEnd('/') + permalink
            val categories = doc.optJSONArray("category")?.let { c ->
                (0 until c.length()).mapNotNull { ci -> c.optString(ci).takeIf { it.isNotBlank() } }
            } ?: emptyList()
            val poster = doc.optString("post_thumbnail").takeIf { it.isNotBlank() }
            val year = Regex("""\((\d{4})""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
            if (isSeries(permalink, categories, rawTitle)) {
                newTvSeriesSearchResponse(title, absolute, TvType.TvSeries) {
                    posterUrl = poster; this.year = year
                }
            } else {
                newMovieSearchResponse(title, absolute, TvType.Movie) {
                    posterUrl = poster; this.year = year
                }
            }
        }
    }

    internal fun cleanSearchTitle(raw: String): String {
        var t = raw.trim().removePrefix("Download").trim()
        val until = Regex("""(.*?\(\d{4}[^)]*\))""").find(t)
        if (until != null) {
            return until.groupValues[1].trim().trimEnd(' ', '-', '|', ':', ',')
        }
        t = t.replace(
            Regex("""(?i)\)\s*(\d{3,4}p[\s\S]*|WEB[\s-]?DL.*|BluRay.*|HDTS.*|HDTV.*|4K.*|Dual Audio.*|Hindi.*|S\d{2}E\d{2,}.*)$"""),
            "",
        ).trim()
        return t.trim(' ', '-', '|', ':', ',').ifBlank { raw.trim().take(80) }
    }

    internal fun isSeries(permalink: String, categories: List<String>, rawTitle: String): Boolean {
        val hay = (permalink + " " + categories.joinToString(" ") + " " + rawTitle).lowercase()
        return Regex(
            """season|series|-series|drama|anime|cartoon|s\d{1,2}e\d{1,3}|web-?show|tv-show|\beps\b|complete""",
        ).containsMatchIn(hay) && !Regex("""full movie|-movie\b""").containsMatchIn(hay)
    }

    private suspend fun backfillPosters(
        results: List<SearchResponse>,
        tmdb: List<MetadataService.TmdbItem> = emptyList(),
    ) {
        val need = results.filter { it.posterUrl.isNullOrBlank() }.take(6)
        if (need.isEmpty()) return
        val sem = Semaphore(3)
        coroutineScope {
            need.map { r ->
                async {
                    sem.acquire()
                    try {
                        withTimeoutOrNull(2500L) {
                            val known = bestTmdbMatch(tmdb, r.name, yearOf(r))?.poster
                                ?: MetadataService.search(r.name).firstOrNull()?.poster
                            if (!known.isNullOrBlank()) r.posterUrl = known
                        }
                    } finally { sem.release() }
                }
            }.awaitAll()
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val target = pageUrl(mainUrl, request.data, page)
        var doc = fetchDoc(target, timeoutSeconds = 14)
        var items = doc?.let { parseListing(it) } ?: emptyList()
        if (items.isEmpty()) {
            refreshDomains()
            doc = fetchDoc(pageUrl(mainUrl, request.data, page), timeoutSeconds = 14)
            items = doc?.let { parseListing(it) } ?: emptyList()
        }
        backfillPosters(items)
        return newHomePageResponse(request.name, items)
    }

    private fun pageUrl(base: String, data: String, page: Int): String {
        val path = Regex("""^https?://[^/]+(/.*)?$""").find(data)?.groupValues?.get(1).orEmpty()
        val full = base.trimEnd('/') + path
        return if (page > 1) "${full.trimEnd('/')}/page/$page/" else full
    }

    private fun rebase(url: String, base: String): String {
        val path = Regex("""^https?://[^/]+(/.*)?$""").find(url)?.groupValues?.get(1) ?: return url
        return base.trimEnd('/') + path
    }

    internal fun parseListing(doc: Document): List<SearchResponse> {
        if (!isUsable(doc)) return emptyList()
        val cards = doc.select("div.poster-card").mapNotNull { card -> cardToSearch(card) }
        if (cards.isNotEmpty()) return cards.distinctBy { it.url }
        val downloads = doc.select("a[href*=\"/download-\"]").mapNotNull { a ->
            val card = a.parent() ?: return@mapNotNull null
            cardToSearch(card, a)
        }
        if (downloads.isNotEmpty()) return downloads.distinctBy { it.url }
        return genericListing(doc).distinctBy { it.url }
    }

    private fun cardToSearch(card: Element, link: Element? = null): SearchResponse? {
        val href = card.selectFirst("meta[itemprop=url]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: link?.attr("abs:href")
            ?: card.selectFirst("""a[href*="/download-"]""")?.attr("abs:href")
            ?: return null
        if (!GENXFM_REGEX.containsMatchIn(href) && !href.contains("/download-")) return null
        val img = card.selectFirst("img")
        val rawTitle = img?.attr("alt").orEmpty().ifBlank { card.selectFirst(".poster-title, h2, h3")?.text().orEmpty() }
            .ifBlank { return null }
        val poster = img?.let { i ->
            listOf(i.attr("abs:src"), i.attr("abs:data-src"), i.attr("abs:data-lazy-src")).firstOrNull { it.isNotBlank() }
        }
        val title = cleanSearchTitle(rawTitle)
        val year = Regex("""\((\d{4})""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
        val cats = card.select(".poster-quality, .badge").map { it.text() }
        return if (isSeries(href, cats, rawTitle)) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) { posterUrl = poster; this.year = year }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) { posterUrl = poster; this.year = year }
        }
    }

    internal fun genericListing(doc: Document): List<SearchResponse> {
        val out = ArrayList<SearchResponse>()
        for (a in doc.select("a[href]")) {
            if (out.size >= 60) break
            if (isChromeAnchor(a)) continue
            val href = a.attr("abs:href")
            if (!href.startsWith("http")) continue
            val path = Regex("""^https?://[^/]+(/.*)?$""").find(href)?.groupValues?.get(1).orEmpty()
            if (path.isBlank() || path == "/" || path.contains("/category/") || path.contains("/tag/") ||
                path.contains("/author/") || path.contains("/page/") || path.contains("wp-login")
            ) continue
            val img = a.selectFirst("img") ?: a.parent()?.selectFirst("img")
            val rawTitle = img?.attr("alt")?.trim().orEmpty()
                .ifBlank { a.text().trim() }
                .ifBlank { img?.attr("title")?.trim().orEmpty() }
            if (rawTitle.isBlank() || rawTitle.length < 2) continue
            val poster = img?.let { i ->
                listOf(i.attr("abs:src"), i.attr("abs:data-src"), i.attr("abs:data-lazy-src")).firstOrNull { it.isNotBlank() }
                    ?: i.attr("abs:data-srcset").substringBefore(',').substringBefore(' ').trim().takeIf { it.isNotBlank() }
            }
            if (!poster.isNullOrBlank() && poster.contains("logo", ignoreCase = true)) continue
            val title = cleanSearchTitle(rawTitle)
            if (title.isBlank()) continue
            val year = Regex("""\((\d{4})""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
            out += if (isSeries(href, emptyList(), rawTitle)) {
                newTvSeriesSearchResponse(title, href, TvType.TvSeries) { posterUrl = poster; this.year = year }
            } else {
                newMovieSearchResponse(title, href, TvType.Movie) { posterUrl = poster; this.year = year }
            }
        }
        return out
    }

    private fun isChromeAnchor(a: Element): Boolean =
        a.parents().any { p ->
            p.tagName() in setOf("header", "nav", "footer", "aside") ||
                p.hasClass("sidebar") || p.hasClass("widget") || p.hasClass("menu")
        }

    override suspend fun load(url: String): LoadResponse? {
        val doc = fetchDoc(url) ?: run {
            refreshDomains()
            fetchDoc(url) ?: fetchDoc(rebase(url, mainUrl))
                ?: throw ErrorLoadingException("Could not load $url")
        }
        val h1 = doc.selectFirst("h1, .entry-title, .post-title")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: throw ErrorLoadingException("No title on $url")

        val scraped = parseDetail(doc)
        if (scraped.groups.isEmpty()) throw ErrorLoadingException("No download links on $url")

        val title = cleanSearchTitle(h1.removePrefix("Download").trim())
        val year = Regex("""\((\d{4})""").find(h1)?.groupValues?.get(1)?.toIntOrNull()
        val sitePoster = sitePosterOf(doc)
        val body = doc.body().text()
        val scrapedImdb = scraped.imdbId
        val siteRating = Regex("""(?i)(?:IMDb Rating|IMDb)\s*:?\s*[-–]?\s*([\d.]+)""").find(body)
            ?.groupValues?.get(1)?.toDoubleOrNull()
        val sitePlot = sitePlotOf(body)
        val siteGenres = siteGenresOf(doc)

        val meta = withTimeoutOrNull(6000L) { MetadataService.enrich(title, year?.toString(), scrapedImdb) }
        val imdbId = scrapedImdb ?: meta?.imdbId

        val seasonsFor = scraped.groups.mapNotNull { it.season }.distinct()
        val isSeriesTitle = isSeries(url, siteGenres, h1)

        return if (isSeriesTitle || (seasonsFor.isNotEmpty() && scraped.groups.size > 1)) {
            buildSeriesResponse(url, title, year, sitePoster, meta, imdbId, siteRating, sitePlot, siteGenres, scraped)
        } else {
            buildMovieResponse(url, title, year, sitePoster, meta, imdbId, siteRating, sitePlot, siteGenres, scraped)
        }
    }

    internal fun sitePosterOf(doc: Document): String? =
        doc.selectFirst("meta[property=og:image]")?.attr("abs:content")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[name=twitter:image]")?.attr("abs:content")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst(".entry-content img, article img")?.let { img ->
                listOf(img.absUrl("src"), img.attr("abs:data-src"), img.attr("abs:data-lazy-src"))
                    .firstOrNull { it.isNotBlank() && !it.contains("logo", ignoreCase = true) }
            }

    internal fun sitePlotOf(body: String): String? =
        Regex("""(?i)SYNOPSIS|\bPLOT:|\bPlot\b|Storyline|\bStory:""").find(body)?.let { m ->
            val after = body.substring(m.range.last + 1)
            val cut = listOf("Screenshots", "Watch Online", "Download Links", "How to Download")
                .mapNotNull { after.indexOf(it, ignoreCase = true).takeIf { c -> c > 0 } }.minOrNull()
            (if (cut != null) after.substring(0, cut) else after)
                .replaceFirst(Regex("""(?i)^\s*[/\-]?\s*(?:plot|synopsis|storyline|story)\s*[:/]?\s*"""), "")
                .trim(':', '-', ' ', '\n', '/').take(1200).takeIf { it.isNotBlank() }
        }

    internal fun siteGenresOf(doc: Document): List<String> =
        doc.select("a[href*=\"/genre/\"], a[rel=category], .genres a, .cat-links a")
            .map { it.text().trim() }
            .filter { it.length in 2..40 && !Regex("""^\d{4}$""").matches(it) }
            .distinct()

    internal fun pickPoster(sitePoster: String?, metaPoster: String?): String? =
        sitePoster?.takeIf { it.isNotBlank() } ?: metaPoster

    internal data class Scraped(val imdbId: String?, val groups: List<Group>)
    internal data class Group(
        val heading: String,
        val season: Int?,
        val episode: Int?,
        val links: List<DlLink>,
        val pack: Boolean,
    )

    internal fun isDownloadAnchor(href: String, chipKind: String, headingActive: Boolean): Boolean {
        if (href.isBlank() || href.startsWith("#") || href.startsWith("mailto:") || href.startsWith("javascript:")) return false
        val low = href.lowercase()
        if (low.contains("imdb.com") || low.contains("telegram") || low.contains("whatsapp") || low.contains("t.me/")) return false
        if (GENXFM_REGEX.containsMatchIn(href) || FILE_HOST_REGEX.containsMatchIn(href)) return true
        if (chipKind.isNotBlank()) return true
        if (!headingActive) return false
        return low.endsWith(".mkv") || low.endsWith(".mp4") || low.endsWith(".avi") || low.endsWith(".zip") ||
            low.contains("/download") || low.contains("download")
    }

    internal fun parseDetail(doc: Document): Scraped {
        val imdbId = Regex("""imdb\.com/title/(tt\d+)""", RegexOption.IGNORE_CASE)
            .find(doc.body().html())?.groupValues?.get(1)
            ?: Regex("""\[imdb[^]]*](tt\d+)\[/imdb]""", RegexOption.IGNORE_CASE)
                .find(doc.body().html())?.groupValues?.get(1)
        val groups = ArrayList<Group>()
        var heading = ""
        var anchors = ArrayList<DlLink>()

        fun closeGroup() {
            if (anchors.isNotEmpty() && heading.isNotBlank()) {
                val (season, episode) = LinkNaming.seasonEpisodeFrom(heading)
                val pack = LinkNaming.isPack(heading) && episode == null
                groups += Group(heading, season, episode, anchors.toList(), pack)
            }
            anchors = ArrayList()
        }

        val root = doc.selectFirst("div.entry-content, article, main") ?: doc.body()
        for (el in root.getAllElements()) {
            when {
                el.tagName().matches(Regex("h[1-6]")) -> {
                    val t = el.text().trim()
                    if (t.isNotBlank() && t.length < 220) {
                        if (anchors.isNotEmpty()) closeGroup()
                        heading = if (DOWNLOAD_HEADING.containsMatchIn(t)) t else ""
                    }
                }
                el.tagName() == "a" -> {
                    val href = el.attr("abs:href")
                    val chipKind = LinkNaming.kindFromChip(el.text())
                    if (isDownloadAnchor(href, chipKind, heading.isNotBlank())) {
                        val linkUrl = if (GENXFM_REGEX.containsMatchIn(href)) href.trimEnd('/') + "/" else href
                        anchors += DlLink(linkUrl, chipKind, heading)
                    }
                }
            }
        }
        closeGroup()
        val merged = groups.groupBy { it.heading to (it.season ?: 1) to it.episode }
            .map { (_, gs) ->
                gs.first().copy(links = gs.flatMap { it.links }.distinctBy { it.gatewayUrl })
            }
            .filter { it.links.isNotEmpty() }
        return Scraped(imdbId, merged)
    }

    private suspend fun expandAll(scraped: Scraped, referer: String): List<Pair<Group, List<PayloadLink>>> =
        coroutineScope {
            val sem = Semaphore(12)
            scraped.groups.map { g ->
                async {
                    sem.acquire()
                    try {
                        val concrete = g.links.flatMap { dl ->
                            val chipKind = dl.chip
                            if (!GENXFM_REGEX.containsMatchIn(dl.gatewayUrl)) {
                                listOf(
                                    PayloadLink(
                                        dl.gatewayUrl,
                                        chipKind.ifBlank { Servers.kindOf(dl.gatewayUrl) },
                                        g.heading,
                                        0,
                                        false,
                                        g.season,
                                        g.episode,
                                    ),
                                )
                            } else {
                                val exp = NexdriveResolver.expand(dl.gatewayUrl, referer, commonHeaders)
                                when {
                                    exp.links.isEmpty() -> listOf(
                                        PayloadLink(
                                            dl.gatewayUrl,
                                            chipKind.ifBlank { Servers.GATE },
                                            g.heading,
                                            0,
                                            true,
                                            g.season,
                                            g.episode,
                                        ),
                                    )
                                    else -> exp.links.map { c ->
                                        PayloadLink(
                                            c.url,
                                            if (chipKind == Servers.ZIP) Servers.ZIP else c.kind,
                                            g.heading,
                                            c.idx,
                                            false,
                                            g.season,
                                            g.episode,
                                        )
                                    }
                                }
                            }
                        }.distinctBy { it.url }
                        g to concrete
                    } finally { sem.release() }
                }
            }.awaitAll()
        }

    private suspend fun buildMovieResponse(
        url: String, title: String, year: Int?, sitePoster: String?,
        meta: MetadataService.TmdbDetail?, imdbId: String?, siteRating: Double?,
        sitePlot: String?, siteGenres: List<String>, scraped: Scraped,
    ): LoadResponse {
        val groups = expandAll(scraped, url)
        val links = groups.flatMap { it.second }
        val payload = LinkPayload(url, links, imdbId).toJson()
        return newMovieLoadResponse(title, url, TvType.Movie, payload) {
            posterUrl = pickPoster(sitePoster, meta?.poster)
            backgroundPosterUrl = meta?.backdrop
            this.year = year ?: meta?.year?.toIntOrNull()
            applyMetadata(this, meta, siteRating, sitePlot, siteGenres)
            this.actors = meta?.cast
            imdbId?.let { addImdbId(it) }
        }
    }

    private fun applyMetadata(
        resp: LoadResponse, meta: MetadataService.TmdbDetail?, siteRating: Double?,
        sitePlot: String?, siteGenres: List<String>,
    ) {
        val pagePlot = sitePlot?.takeIf { it.length >= 40 }
        resp.plot = pagePlot ?: meta?.overview
        val genres = LinkedHashSet<String>()
        siteGenres.forEach { genres.add(it) }
        if (genres.isEmpty()) meta?.genres?.forEach { genres.add(it) }
        if (genres.isNotEmpty()) resp.tags = genres.toList()
        (siteRating ?: meta?.rating)?.let { resp.addScore(it.toString(), 10) }
    }

    private fun List<PayloadLink>.familyEpisodeCount(): Int =
        filter { it.kind != Servers.ZIP }
            .groupBy { it.kind }
            .maxOfOrNull { (_, same) -> same.maxOf { it.idx } + 1 }
            ?: 0

    private suspend fun buildSeriesResponse(
        url: String, title: String, year: Int?, sitePoster: String?,
        meta: MetadataService.TmdbDetail?, imdbId: String?, siteRating: Double?,
        sitePlot: String?, siteGenres: List<String>, scraped: Scraped,
    ): LoadResponse {
        val groups = expandAll(scraped, url)
            .map { (g, concrete) -> g to concrete.filter { it.kind != Servers.ZIP } }

        val bySeason = LinkedHashMap<Int, MutableList<Pair<Group, List<PayloadLink>>>>()
        for (ge in groups) {
            val s = ge.first.season ?: 1
            bySeason.getOrPut(s) { ArrayList() }.add(ge)
        }

        val episodes = ArrayList<Episode>()
        for ((season, seasonGroups) in bySeason) {
            val explicit = seasonGroups.filter { it.first.episode != null }
            val explicitByEp = explicit.groupBy { it.first.episode!! }
            val hasExplicit = explicitByEp.isNotEmpty()
            val maxEps = if (hasExplicit) explicitByEp.keys.max()
            else seasonGroups.filter { (g, _) -> !g.pack }
                .maxOfOrNull { (_, c) -> c.familyEpisodeCount() } ?: 0

            val epMeta = if (maxEps > 1) withTimeoutOrNull(9000L) {
                MetadataService.episodesForSeason(imdbId, meta?.tmdbId, season)
            } ?: emptyMap() else emptyMap()

            fun episode(metaEp: MetadataService.TmdbEpisode?, links: List<PayloadLink>, epNum: Int) {
                episodes += newEpisode(LinkPayload(url, links, imdbId).toJson()) {
                    this.season = season
                    this.episode = epNum
                    this.name = metaEp?.name ?: "Episode $epNum"
                    this.description = metaEp?.overview
                    metaEp?.runTime?.let { this.runTime = it * 60 }
                    metaEp?.thumbnail?.let { this.posterUrl = it }
                    metaEp?.aired?.let { this.addDate(it) }
                }
            }

            if (!hasExplicit && maxEps > 1) {
                for (i in 0 until maxEps) {
                    val links = seasonGroups.flatMap { (g, concrete) ->
                        if (g.pack) emptyList()
                        else concrete.filter { it.idx == i && it.kind != Servers.ZIP }
                            .map { it.copy(heading = g.heading) }
                    }
                    if (links.isEmpty()) continue
                    val epNum = i + 1
                    episode(epMeta[epNum], links.map { it.copy(season = season, episode = epNum) }, epNum)
                }
            } else {
                for (epNum in 1..maxEps) {
                    val rows = explicitByEp[epNum]
                    val links = rows?.flatMap { (g, concrete) ->
                        concrete.map { it.copy(heading = g.heading, season = season, episode = epNum) }
                    } ?: emptyList()
                    if (links.isEmpty()) continue
                    episode(epMeta[epNum], links, epNum)
                }
            }
            val seasonLevel = seasonGroups.filter { it.first.episode == null }
            seasonLevel.forEach { (g, concrete) ->
                if (concrete.isEmpty()) return@forEach
                val singleFileSeason = !hasExplicit && maxEps <= 1
                if (!g.pack && !singleFileSeason) return@forEach
                val payload = LinkPayload(
                    url,
                    concrete.map { it.copy(heading = g.heading, season = season) },
                    imdbId,
                ).toJson()
                episodes += newEpisode(payload) {
                    this.season = season
                    this.name = g.heading.ifBlank { "Season $season" }
                }
            }
        }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            posterUrl = pickPoster(sitePoster, meta?.poster)
            backgroundPosterUrl = meta?.backdrop
            this.year = year ?: meta?.year?.toIntOrNull()
            applyMetadata(this, meta, siteRating, sitePlot, siteGenres)
            this.actors = meta?.cast
            imdbId?.let { addImdbId(it) }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val payload = LinkPayload.fromJson(data) ?: return false
        if (payload.links.isEmpty()) return false
        val referer = payload.pageUrl.ifBlank { mainUrl }
        val emitted = java.util.concurrent.atomic.AtomicBoolean(false)

        val ordered = payload.links.sortedWith(
            compareBy(
                {
                    when (it.kind) {
                        Servers.VCLOUD -> 0
                        Servers.GDRIVE -> 1
                        Servers.ZIP -> 3
                        else -> 2
                    }
                },
                { -LinkNaming.qualityInt(it.heading) },
            ),
        )

        withTimeoutOrNull(LIVE_FILL_MS) {
            coroutineScope {
                val sem = Semaphore(12)
                ordered.map { pl ->
                    async {
                        sem.acquire()
                        val links = try {
                            runCatching { buildLinks(pl, referer) }.getOrElse {
                                delay(800)
                                runCatching { buildLinks(pl, referer) }.getOrDefault(emptyList())
                            }
                        } finally {
                            sem.release()
                        }
                        links.forEach {
                            if (it.quality in 1..719) return@forEach
                            emitted.set(true)
                            callback(it)
                        }
                    }
                }.awaitAll()
            }
        }
        return emitted.get()
    }

    private suspend fun buildLinks(pl: PayloadLink, referer: String): List<ExtractorLink> {
        val kind = pl.kind.ifBlank { Servers.kindOf(pl.url) }
        val concrete: String
        val concreteKind: String
        if (pl.isGateway || GENXFM_REGEX.containsMatchIn(pl.url)) {
            val exp = NexdriveResolver.expand(NexdriveGateway.normalize(pl.url), referer, commonHeaders)
            if (exp.links.isEmpty()) {
                return listOf(extractor(pl.url, Servers.GATE, pl, browserOnly = true))
            }
            if (pl.kind.isNotBlank() && pl.kind != Servers.GATE) {
                val pool = exp.links.filter { it.kind == pl.kind }
                if (pool.isEmpty()) return emptyList()
                val idx = pl.idx.coerceIn(0, pool.size - 1)
                concrete = pool[idx].url
                concreteKind = pool[idx].kind
            } else {
                val idx = pl.idx.coerceIn(0, exp.links.size - 1)
                concrete = exp.links[idx].url
                concreteKind = exp.links[idx].kind
            }
        } else {
            concrete = pl.url
            concreteKind = kind
        }

        return when (concreteKind) {
            Servers.GDRIVE -> {
                val direct = NexdriveResolver.resolveEmbed(concrete, referer, commonHeaders)
                listOf(extractor(direct ?: concrete, Servers.GDRIVE, pl, browserOnly = true))
            }
            Servers.VCLOUD -> {
                val fs = runCatching { VcloudResolver.resolve(concrete, referer, commonHeaders) }
                    .getOrDefault(emptyList())
                if (fs.isEmpty()) listOf(extractor(concrete, Servers.VCLOUD, pl, browserOnly = true))
                else fs.map { extractor(it.url, Servers.VCLOUD, pl, browserOnly = false, serverTag = it.tag) }
            }
            Servers.ZIP -> listOf(extractor(concrete, concreteKind, pl, browserOnly = true))
            else -> {
                val v = runCatching {
                    if (concrete.contains("vcloud")) VcloudResolver.resolve(concrete, referer, commonHeaders) else emptyList()
                }.getOrDefault(emptyList())
                if (v.isNotEmpty()) {
                    return v.map { extractor(it.url, Servers.VCLOUD, pl, browserOnly = false, serverTag = it.tag) }
                }
                val direct = runCatching {
                    if (concrete.contains("fastdl")) NexdriveResolver.resolveEmbed(concrete, referer, commonHeaders) else null
                }.getOrNull()
                listOf(extractor(direct ?: concrete, concreteKind, pl, browserOnly = true))
            }
        }
    }

    private fun extractor(
        url: String, kind: String, pl: PayloadLink, browserOnly: Boolean, serverTag: String = "",
    ): ExtractorLink {
        val raw = RawLink(url, kind, pl.heading, browserOnly, pl.season, pl.episode, serverTag)
        val fastdlReferer = if (kind == Servers.GDRIVE && !browserOnly) {
            Regex("""^https?://fastdl\.[^/]+""", RegexOption.IGNORE_CASE).find(url)?.value?.plus("/")
                ?: "https://fastdl.zip/"
        } else null
        val pageReferer = fastdlReferer ?: pl.pageReferer()
        return ExtractorLink(
            source = Servers.labelFor(kind),
            name = LinkNaming.displayName(raw),
            url = url,
            referer = pageReferer,
            quality = if (browserOnly) 0 else LinkNaming.qualityInt(pl.heading),
            headers = commonHeaders + mapOf("Referer" to pageReferer),
            extractorData = null,
            type = ExtractorLinkType.VIDEO,
            audioTracks = emptyList(),
        )
    }

    private fun PayloadLink.pageReferer(): String =
        Regex("""^https?://[^/]+""").find(url)?.value ?: "$mainUrl/"
}

internal object NexdriveGateway {
    fun normalize(url: String): String = url.trimEnd('/') + "/"
}
