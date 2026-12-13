package com.indstream.providers.bollyflix

import com.indstream.Config

import com.indstream.shared.CleanMissException
import com.indstream.Domains
import com.indstream.util.LinkNaming
import com.indstream.shared.RawStream
import com.indstream.catalog.ServerSpec
import com.indstream.catalog.TitleMatch
import com.indstream.util.GatewayKit
import com.indstream.util.fetchText
import com.indstream.util.htmlLooksLikeChallenge
import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup

object BollyflixResolver : ProviderResolver {
    override val id = "bollyflix"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "file index"
    override val missMessage = "no streams (soft miss, no breaker trip)"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val tmdbId = ctx.tmdbId
        val type = ctx.type
        val season = ctx.season
        val episode = ctx.episode
        val (title, year) = GatewayKit.titleYear(tmdbId, type)
        val (base, hits) = search(title, tmdbId, type)
        if (base.isBlank() || hits.isEmpty()) throw CleanMissException("no search hits")
        val seasonPosts = if (type != "movie" && season > 0) {
            hits.filter {
                TitleMatch.isRelevant(
                    title, it.second, year?.toIntOrNull(), TitleMatch.parseYear(it.second),
                ) && GatewayKit.seasonPackMatches(it.second, season)
            }.sortedByDescending { TitleMatch.titleDistance(title, it.second) }
                .map { it.first }
        } else emptyList()
        val posts = (seasonPosts + GatewayKit.rankedPosts(hits, title, year)).distinct().take(MAX_POSTS)
        if (posts.isEmpty()) throw CleanMissException("no title match")
        val collected = java.util.Collections.synchronizedList(mutableListOf<RawStream>())
        withTimeoutOrNull(RESOLVE_BUDGET_MS) {
            coroutineScope {
                posts.map { postUrl ->
                    async {
                        bollyflixTryPost(spec, postUrl, type, season, episode).orEmpty()
                            .let { if (it.isNotEmpty()) collected.addAll(it) }
                    }
                }.awaitAll()
            }
        }
        return synchronized(collected) { collected.toList() }.distinctBy { it.url }
    }

    /** The search answer is stable for a title, so a cached hit set skips the site round trip. */
    private suspend fun search(
        title: String,
        tmdbId: Int,
        type: String,
    ): Pair<String, List<Pair<String, String>>> {
        val key = "$FAMILY|$tmdbId|$type"
        val cachedBase = GatewayKit.cachedSearchBase(FAMILY).orEmpty()
        val cachedHits = if (cachedBase.isNotBlank()) GatewayKit.cachedSearchHits(key).orEmpty() else emptyList()
        if (cachedHits.isNotEmpty()) return cachedBase to cachedHits
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        val candidates = (listOfNotNull(Domains.base(FAMILY)) + FALLBACK_BASES).distinct()
        val probed = withTimeoutOrNull(SEARCH_BUDGET_MS) {
            coroutineScope {
                candidates.map { candidate ->
                    async {
                        candidate to fetchText(
                            "$candidate/search/${enc(title)}/page/1/",
                            candidate,
                            timeoutSec = 8,
                        )
                    }
                }.awaitAll()
            }
        }.orEmpty()
        var fallbackBase = ""
        for ((candidate, html) in probed) {
            if (html.isNullOrBlank() || htmlLooksLikeChallenge(html)) continue
            if (fallbackBase.isBlank()) fallbackBase = candidate
            val found = (GatewayKit.titleHits(html, candidate) + GatewayKit.posterHits(html, candidate))
                .distinctBy { it.first }
            if (found.isEmpty()) continue
            GatewayKit.rememberSearchBase(FAMILY, candidate)
            GatewayKit.rememberSearchHits(key, found)
            return candidate to found
        }
        return fallbackBase to emptyList()
    }

    internal suspend fun bollyflixTryPost(
        spec: ServerSpec,
        postUrl: String,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream>? {
        val post = fetchText(postUrl, postUrl) ?: return null
        if (htmlLooksLikeChallenge(post)) return null
        val blocks = qualityBlocks(post, postUrl)
            .filter { aboveFloor(it.first) }
        val selected = GatewayKit.episodeOrSeason(
            blocks,
            { "${it.first} ${it.second.joinToString(" ")}" },
            type,
            season,
            episode,
        ).sortedByDescending { GatewayKit.releaseHeightOf(it.first) }.take(MAX_BLOCKS)
        if (selected.isEmpty()) return null
        val collected = java.util.Collections.synchronizedList(mutableListOf<RawStream>())
        val gate = Semaphore(BLOCK_CONCURRENCY)
        withTimeoutOrNull(BLOCK_BUDGET_MS) {
            coroutineScope {
                selected.map { (label, urls) ->
                    async {
                        gate.withPermit {
                            val streams = blockStreams(spec, urls, label, postUrl, type, season, episode)
                            if (streams.isNotEmpty()) collected.addAll(streams)
                        }
                    }
                }.awaitAll()
            }
        }
        return synchronized(collected) { collected.toList() }
            .distinctBy { it.url }
            .take(GatewayKit.MAX_FILE_LINKS)
            .takeIf { it.isNotEmpty() }
    }

    /** Season-pack pages tag each file with its episode; keep only the requested one. */
    internal fun episodeTaggedFiles(
        files: List<Pair<String, String>>,
        type: String,
        season: Int,
        episode: Int,
    ): List<Pair<String, String>> {
        if (type == "movie" || season <= 0 || episode <= 0) return files
        val tagged = files.filter { EPISODE_TAG.containsMatchIn(it.second) }
        if (tagged.isEmpty()) return files
        return tagged.filter { GatewayKit.episodeMatches(it.second, season, episode) }
    }

    private val EPISODE_TAG = Regex("""(?i)(?:\b(?:episode|ep|e)\s*0?\d{1,2}\b|s\d{1,2}e\d{1,2})""")

    /** A known rendition below the floor is dropped after its network cost, so skip it before fetching. */
    private fun aboveFloor(label: String): Boolean {
        val height = GatewayKit.releaseHeightOf(label)
        return height == 0 || height >= Config.MIN_HEIGHT
    }

    private suspend fun blockStreams(
        spec: ServerSpec,
        urls: List<String>,
        label: String,
        postUrl: String,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream> {
        val files = episodeTaggedFiles(expandEntries(urls, postUrl), type, season, episode)
        if (files.isEmpty()) return emptyList()
        val language = GatewayKit.releaseLanguageOf(label)
            .ifBlank { LinkNaming.languageLabel(label, includeCodes = false) }
        val size = GatewayKit.normalizeSizeToken(label)
        return GatewayKit.hostStreams(spec, files, label, postUrl, language, size)
            .filter { it.qualityHint <= 0 || it.qualityHint >= Config.MIN_HEIGHT }
    }

    /** One rendition per heading: every download button of that heading resolves together. */
    internal fun qualityBlocks(html: String, base: String): List<Pair<String, List<String>>> {
        val doc = Jsoup.parse(html.replace("&amp;", "&"), base)
        val out = mutableListOf<Pair<String, List<String>>>()
        var label = ""
        val current = LinkedHashSet<String>()
        fun flush() {
            if (current.isEmpty()) return
            out += label to current.toList()
            current.clear()
        }
        for (element in doc.select("h1, h2, h3, h4, h5, h6, a[href]")) {
            if (element.tagName().startsWith("h")) {
                flush()
                label = element.text().trim()
                continue
            }
            val href = element.attr("abs:href").trim()
            if (!href.startsWith("http") || GatewayKit.isArchiveUrl(href)) continue
            if (!BOLLY_GATEWAY_RE.containsMatchIn(href) && !GatewayKit.DIRECT_FILE_HOST_RE.containsMatchIn(href)) continue
            current += href
        }
        flush()
        return out
    }

    /** A rendition reaches a file host through a few gateway hops. */
    private suspend fun expandEntries(entries: List<String>, postUrl: String): List<Pair<String, String>> {
        val files = LinkedHashMap<String, String>()
        var frontier = entries.distinct().take(GatewayKit.MAX_FILE_LINKS).map { it to "" }
        repeat(MAX_HOPS) {
            val (terminal, gateways) = frontier.partition { isFileEntry(it.first) }
            terminal.forEach { files.putIfAbsent(it.first, it.second) }
            if (gateways.isEmpty()) return files.map { it.key to it.value }
            val pages = coroutineScope {
                gateways.map { (url, tag) ->
                    async { Triple(url, tag, fetchText(url, postUrl, timeoutSec = 8)) }
                }.awaitAll()
            }
            val next = mutableListOf<Pair<String, String>>()
            for ((url, tag, page) in pages) {
                if (page.isNullOrBlank()) continue
                for ((found, foundTag) in harvestBollyLinks(page, url)) {
                    val merged = tag.ifBlank { foundTag }
                    if (isFileEntry(found)) files.putIfAbsent(found, merged) else next += found to merged
                }
            }
            frontier = next.distinctBy { it.first }
        }
        return files.map { it.key to it.value }
    }

    private fun isFileEntry(url: String): Boolean =
        GatewayKit.DIRECT_FILE_HOST_RE.containsMatchIn(url) || url.contains("gdflix", ignoreCase = true)

    internal fun harvestBollyLinks(html: String, base: String): List<Pair<String, String>> {
        val text = html.replace("&amp;", "&")
        val doc = Jsoup.parse(text, base)
        val out = LinkedHashMap<String, String>()
        doc.select("a[href]").forEach { a ->
            val href = a.attr("abs:href").trim().replace("&amp;", "&")
            if (!href.startsWith("http")) return@forEach
            if (!GatewayKit.DIRECT_FILE_HOST_RE.containsMatchIn(href) && !BOLLY_GATEWAY_RE.containsMatchIn(href)) return@forEach
            out.putIfAbsent(href, a.text().trim())
        }
        Regex("""https?://[^\s"'<>\\]+""").findAll(text).forEach { m ->
            val href = m.value.trimEnd('"', '\'', ',', ';').replace("&amp;", "&")
            if (!href.startsWith("http")) return@forEach
            if (!GatewayKit.DIRECT_FILE_HOST_RE.containsMatchIn(href) && !BOLLY_GATEWAY_RE.containsMatchIn(href)) return@forEach
            out.putIfAbsent(href, "")
        }
        return out.map { it.key to it.value }
    }

    private const val FAMILY = "bollyflix"

    /** Wall-clock budget per post: whatever the renditions resolved by then is returned. */
    private const val BLOCK_BUDGET_MS = 25_000L
    private const val RESOLVE_BUDGET_MS = 40_000L
    private const val SEARCH_BUDGET_MS = 14_000L
    private const val MAX_HOPS = 3
    private const val MAX_POSTS = 3
    private const val MAX_BLOCKS = 4
    private const val BLOCK_CONCURRENCY = 4

    private val FALLBACK_BASES = listOf("https://new1.bollyflix.tours", "https://bollyflix.deal")

    private val BOLLY_GATEWAY_RE =
        Regex("""(?i)(fastdlserver|gdflix|hubcloud|hubdrive|hubcdn|gdshine|pixeldrain|workers\.dev|fxlinks)""")
}
