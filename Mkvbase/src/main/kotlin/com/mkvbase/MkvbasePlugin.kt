package com.mkvbase

import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addScore
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.*
import java.net.URLDecoder
import java.net.URLEncoder
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import org.json.JSONArray
import org.json.JSONObject

@CloudstreamPlugin
class Mkvbase : Plugin() {
    override fun load(context: Context) {
        MkvbaseSettings.init(context)
        registerMainAPI(MkvbaseProvider())
        openSettings = { ctx -> MkvbaseSettings.openSettings(ctx) }
    }
}

internal data class PayloadLink(val title: String, val url: String)

internal data class LinkPayload(
    val coreTitle: String,
    val displayTitle: String,
    val year: Int? = null,
    val isSeries: Boolean = false,
    val season: Int? = null,
    val episode: Int? = null,
    val originalLanguage: String? = null,
    val links: List<PayloadLink> = emptyList(),
) {
    fun toJson(): String = JSONObject().apply {
        put("c", coreTitle)
        put("d", displayTitle)
        put("y", year ?: JSONObject.NULL)
        put("s", isSeries)
        put("se", season ?: JSONObject.NULL)
        put("ep", episode ?: JSONObject.NULL)
        put("ol", originalLanguage ?: JSONObject.NULL)
        val arr = JSONArray()
        links.forEach { arr.put(JSONObject().put("t", it.title).put("u", it.url)) }
        put("links", arr)
    }.toString()

    companion object {
        fun fromJson(data: String): LinkPayload? {
            val o = runCatching { JSONObject(data) }.getOrNull() ?: return null
            val arr = o.optJSONArray("links") ?: return null
            val links = (0 until arr.length()).mapNotNull { i ->
                val l = arr.optJSONObject(i) ?: return@mapNotNull null
                val u = l.optString("u").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                PayloadLink(l.optString("t"), u)
            }
            if (links.isEmpty()) return null
            return LinkPayload(
                coreTitle = o.optString("c"),
                displayTitle = o.optString("d"),
                year = o.optInt("y", -1).takeIf { it > 0 },
                isSeries = o.optBoolean("s", false),
                season = o.optInt("se", -1).takeIf { it > 0 },
                episode = o.optInt("ep", -1).takeIf { it > 0 },
                originalLanguage = o.optString("ol").takeIf { it.isNotBlank() },
                links = links,
            )
        }
    }
}

internal data class ReleaseParts(
    val core: String,
    val display: String,
    val year: Int?,
    val season: Int?,
    val episode: Int?,
    val isSeriesHint: Boolean,
)

internal data class VaultGroup(
    val core: String,
    val display: String,
    val year: Int?,
    val isSeries: Boolean,
    val links: List<VaultLink>,
)

class MkvbaseProvider : MainAPI() {

    companion object {
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36"
        const val TAG = "Vault"
        const val SEED = "https://mkvbase.site"
        const val LIVE_FILL_MS = 30_000L
        const val SEARCH_MAX_RESULTS = 10
        const val GROUP_LINK_CAP = 40
        private val RELEASE_MARKER = Regex(
            """(?i)\b(2160p|1440p|1080p|720p|480p|360p|4k|web[\s.\-]?dl|webrip|bluray|bdrip|brrip|hdrip|hdtv|dvdrip|hdts|hdcam|amzn|dsnp|hmax|x264|x265|hevc|avc|aac|ddp\d|eac3|dts|atmos|hdr10\+?|esub|msub|hsub)\b|\bS\d{1,2}[\s.\-_]?E\d{1,3}\b|\bSeason\s*\d+""",
        )
    }

    override var mainUrl = SEED
    override var name = "Mkvbase"
    override var lang = "hi"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val client = VaultClient(SEED)
    private val commonHeaders = mapOf("User-Agent" to UA, "Accept-Language" to "en-US,en;q=0.9")

    override val mainPage
        get() = mainPageOf(
            Pair("$SEED/?recent=1", "Latest Releases"),
            Pair("$SEED/?trending=1", "Trending Titles"),
        )

    internal fun parseRelease(raw: String): ReleaseParts {
        val t = raw.trim()
            .replace(Regex("""(?i)\.(mkv|mp4|avi|mov|webm)$"""), "")
            .trim()
        val (season, episode) = LinkNaming.seasonEpisodeFrom(t)
        val paren = Regex("""^(.*?)\s*\((\d{4})\)\s*(.*)$""").find(t)
        val coreRaw: String
        val year: Int?
        if (paren != null) {
            coreRaw = paren.groupValues[1]
            year = paren.groupValues[2].toIntOrNull()
        } else {
            val yearMatch = Regex("""(?<![0-9])(?:19|20)\d{2}(?![0-9])""").find(t)
            val markerAt = RELEASE_MARKER.find(t)?.range?.first ?: Int.MAX_VALUE
            val yearAt = yearMatch?.range?.first ?: Int.MAX_VALUE
            val cut = minOf(markerAt, yearAt)
            coreRaw = if (cut == Int.MAX_VALUE) t else t.substring(0, cut)
            year = yearMatch?.value?.toIntOrNull()?.takeIf { yearAt <= markerAt }
        }
        val core = coreRaw.replace(Regex("""[._]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '-', '[', ']', '(', ')', ':')
        val display = if (year != null) "$core ($year)" else core
        val seriesHint = season != null || episode != null ||
            Regex("""(?i)\bS\d{1,2}(?![\d])\b|\bSeason\s*\d""").containsMatchIn(t)
        return ReleaseParts(core, display, year, season, episode, seriesHint)
    }

    internal fun groupLinks(links: List<VaultLink>): List<VaultGroup> {
        val groups = LinkedHashMap<String, MutableList<Pair<VaultLink, ReleaseParts>>>()
        for (link in links) {
            val parts = parseRelease(link.title)
            if (parts.core.isBlank()) continue
            val key = normalizeTitle(parts.core) + "|" + (parts.year ?: 0)
            groups.getOrPut(key) { ArrayList() }.add(link to parts)
        }
        return groups.values.map { members ->
            val first = members.first().second
            VaultGroup(
                core = first.core,
                display = first.display,
                year = first.year,
                isSeries = members.any { it.second.isSeriesHint },
                links = members.map { it.first },
            )
        }
    }

    private fun isPlayableGroup(group: VaultGroup): Boolean =
        group.links.any { link ->
            val q = LinkNaming.qualityInt(link.title)
            q == 0 || q >= 720
        }

    private fun payloadOf(group: VaultGroup): LinkPayload = LinkPayload(
        coreTitle = group.core,
        displayTitle = group.display,
        year = group.year,
        isSeries = group.isSeries,
        links = group.links.take(GROUP_LINK_CAP).map { PayloadLink(it.title, it.url) },
    )

    private fun payloadUrl(group: VaultGroup): String =
        "$SEED/?p=" + URLEncoder.encode(payloadOf(group).toJson(), "UTF-8")

    private fun groupSearchResponse(group: VaultGroup): SearchResponse {
        val url = payloadUrl(group)
        return if (group.isSeries) {
            newTvSeriesSearchResponse(group.display, url, TvType.TvSeries) {
                this.year = group.year
            }
        } else {
            newMovieSearchResponse(group.display, url, TvType.Movie) {
                this.year = group.year
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        if (page > 1) return newHomePageResponse(request.name, emptyList())
        val groups = if (request.data.contains("trending")) {
            trendingGroups()
        } else {
            groupLinks(client.recentLinks()).filter { isPlayableGroup(it) }
        }
        val items = groups.filter { isPlayableGroup(it) }.map { groupSearchResponse(it) }
        backfillPosters(items)
        return newHomePageResponse(request.name, items)
    }

    private suspend fun trendingGroups(): List<VaultGroup> {
        val titles = client.trending().take(6)
        if (titles.isEmpty()) return emptyList()
        val sem = Semaphore(3)
        return coroutineScope {
            titles.map { title ->
                async {
                    sem.acquire()
                    try {
                        val links = withTimeoutOrNull(12_000L) { client.searchLinks(title) }
                            ?: emptyList()
                        groupLinks(links)
                            .maxByOrNull { relevanceScore(title, it.core) }
                    } finally {
                        sem.release()
                    }
                }
            }.awaitAll().filterNotNull()
        }
    }

    override suspend fun search(query: String): List<SearchResponse>? = coroutineScope {
        if (query.isBlank()) return@coroutineScope emptyList()
        val tmdbItems = async { MetadataService.search(query, 8) }

        var links = client.searchLinks(query)
        if (links.isEmpty()) {
            val variant = queryVariants(query, max = 1).firstOrNull()
            if (variant != null) links = client.searchLinks(variant)
        }
        if (links.isEmpty()) {
            Log.w(TAG, "search: no hits")
            return@coroutineScope emptyList()
        }
        val tmdb = tmdbItems.await()
        val ranked = groupLinks(links)
            .filter { isPlayableGroup(it) }
            .sortedByDescending { combinedScore(query, it.core, it.year, tmdb) }
            .take(SEARCH_MAX_RESULTS)
        val results = ranked.map { groupSearchResponse(it) }
        backfillPosters(results, tmdb)
        results
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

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
                            val known = bestTmdbMatch(tmdb, r.name, searchYear(r))?.poster
                                ?: MetadataService.search(stripYearSuffix(r.name)).firstOrNull()?.poster
                            if (!known.isNullOrBlank()) r.posterUrl = known
                        }
                    } finally {
                        sem.release()
                    }
                }
            }.awaitAll()
        }
    }

    private fun stripYearSuffix(name: String): String =
        name.replace(Regex("""\s*\(\d{4}\)\s*$"""), "").trim()

    override suspend fun load(url: String): LoadResponse? {
        val payload = decodePayload(url)
            ?: throw ErrorLoadingException("Could not load this title")
        val meta = withTimeoutOrNull(6000L) {
            MetadataService.enrich(payload.coreTitle, payload.year?.toString(), null)
        }
        val enriched = payload.copy(originalLanguage = meta?.originalLanguage)
        val isSeries = enriched.isSeries ||
            enriched.links.any { parseRelease(it.title).isSeriesHint }

        return if (isSeries) {
            buildSeriesResponse(enriched, meta)
        } else {
            buildMovieResponse(enriched, meta)
        }
    }

    private fun decodePayload(url: String): LinkPayload? {
        val encoded = url.substringAfter("?p=", "")
        if (encoded.isNotBlank()) {
            val decoded = runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrNull()
            decoded?.let { LinkPayload.fromJson(it)?.let { p -> return p } }
        }
        return LinkPayload.fromJson(url)
    }

    private fun applyMetadata(resp: LoadResponse, meta: MetadataService.TmdbDetail?) {
        resp.plot = meta?.overview
        meta?.genres?.takeIf { it.isNotEmpty() }?.let { resp.tags = it }
        (meta?.rating)?.let { resp.addScore(it.toString(), 10) }
        meta?.imdbId?.let { if (it.startsWith("tt")) resp.addImdbId(it) }
    }

    private suspend fun buildMovieResponse(
        payload: LinkPayload,
        meta: MetadataService.TmdbDetail?,
    ): LoadResponse {
        val data = LinkPayload(
            coreTitle = payload.coreTitle,
            displayTitle = payload.displayTitle,
            year = payload.year,
            isSeries = false,
            originalLanguage = payload.originalLanguage,
            links = payload.links,
        ).toJson()
        return newMovieLoadResponse(payload.displayTitle, "$SEED/", TvType.Movie, data) {
            posterUrl = meta?.poster
            backgroundPosterUrl = meta?.backdrop
            this.year = payload.year ?: meta?.year?.toIntOrNull()
            applyMetadata(this, meta)
            this.actors = meta?.cast
        }
    }

    private suspend fun buildSeriesResponse(
        payload: LinkPayload,
        meta: MetadataService.TmdbDetail?,
    ): LoadResponse {
        val parsed = payload.links.map { it to parseRelease(it.title) }
        val bySeason = parsed.groupBy { it.second.season ?: 1 }
        val episodes = ArrayList<Episode>()

        for ((season, seasonLinks) in bySeason.entries.sortedBy { it.key }) {
            val explicit = seasonLinks.filter { it.second.episode != null }
                .groupBy { it.second.episode!! }
            val epMeta = if (explicit.isNotEmpty()) {
                withTimeoutOrNull(9000L) {
                    MetadataService.episodesForSeason(null, meta?.tmdbId, season)
                } ?: emptyMap()
            } else {
                emptyMap()
            }

            fun payloadFor(ls: List<PayloadLink>, ep: Int?): String = LinkPayload(
                coreTitle = payload.coreTitle,
                displayTitle = payload.displayTitle,
                year = payload.year,
                isSeries = true,
                season = season,
                episode = ep,
                originalLanguage = payload.originalLanguage,
                links = ls,
            ).toJson()

            if (explicit.isNotEmpty()) {
                for ((epNum, ls) in explicit.entries.sortedBy { it.key }) {
                    val m = epMeta[epNum]
                    episodes += newEpisode(payloadFor(ls.map { it.first }, epNum)) {
                        this.season = season
                        this.episode = epNum
                        this.name = m?.name ?: "Episode $epNum"
                        this.description = m?.overview
                        m?.runTime?.let { this.runTime = it * 60 }
                        m?.thumbnail?.let { this.posterUrl = it }
                        m?.aired?.let { this.addDate(it) }
                    }
                }
                val rest = seasonLinks.filter { it.second.episode == null }
                if (rest.isNotEmpty()) {
                    episodes += newEpisode(payloadFor(rest.map { it.first }, null)) {
                        this.season = season
                        this.name = "Season $season"
                    }
                }
            } else {
                episodes += newEpisode(payloadFor(seasonLinks.map { it.first }, null)) {
                    this.season = season
                    this.name = "Season $season"
                }
            }
        }

        return newTvSeriesLoadResponse(payload.displayTitle, "$SEED/", TvType.TvSeries, episodes) {
            posterUrl = meta?.poster
            backgroundPosterUrl = meta?.backdrop
            this.year = payload.year ?: meta?.year?.toIntOrNull()
            applyMetadata(this, meta)
            this.actors = meta?.cast
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val payload = LinkPayload.fromJson(data) ?: return false
        // Rule: never offer a stream whose height is known to be under 720p.
        val candidates = payload.links.filter { link ->
            val q = LinkNaming.qualityInt(link.title)
            q == 0 || q >= 720
        }
        if (candidates.isEmpty()) return false

        val emitted = java.util.concurrent.atomic.AtomicBoolean(false)
        val referer = "$SEED/"
        withTimeoutOrNull(LIVE_FILL_MS) {
            coroutineScope {
                val sem = Semaphore(8)
                candidates.map { pl ->
                    async {
                        sem.acquire()
                        try {
                            val resolved = runCatching {
                                FileHostResolver.resolve(pl.url, referer, commonHeaders)
                            }.getOrDefault(emptyList())
                            for (file in resolved) {
                                val quality = if (file.browserOnly) {
                                    0
                                } else {
                                    LinkNaming.qualityInt(pl.title)
                                }
                                if (quality in 1..719) continue
                                val raw = RawLink(
                                    url = file.url,
                                    kind = Servers.kindOf(file.url),
                                    heading = pl.title,
                                    browserOnly = file.browserOnly,
                                    season = payload.season,
                                    episode = payload.episode,
                                    originalLanguage = payload.originalLanguage,
                                )
                                emitted.set(true)
                                callback(
                                    ExtractorLink(
                                        source = Servers.labelFor(raw.kind),
                                        name = LinkNaming.displayName(raw),
                                        url = file.url,
                                        referer = referer,
                                        quality = quality,
                                        headers = commonHeaders + mapOf("Referer" to referer),
                                        extractorData = null,
                                        type = ExtractorLinkType.VIDEO,
                                        audioTracks = emptyList(),
                                    ),
                                )
                            }
                        } finally {
                            sem.release()
                        }
                    }
                }.awaitAll()
            }
        }
        return emitted.get()
    }
}
