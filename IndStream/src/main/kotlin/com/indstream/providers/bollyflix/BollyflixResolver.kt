package com.indstream.providers.bollyflix

import com.indstream.Config

import com.indstream.shared.CleanMissException
import com.indstream.Domains
import com.indstream.util.LinkNaming
import com.indstream.shared.RawStream
import com.indstream.catalog.ServerSpec
import com.indstream.catalog.TitleMatch
import com.indstream.util.GatewayKit
import com.indstream.util.catching
import com.indstream.util.fetchText
import com.indstream.util.firstSuccessParallel
import com.indstream.util.htmlLooksLikeChallenge
import com.indstream.util.okHeaders
import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext
import com.lagradost.cloudstream3.app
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
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        val candidates = (listOfNotNull(Domains.base("bollyflix")) +
            listOf("https://new1.bollyflix.tours", "https://bollyflix.deal")).distinct()
        var base = ""
        var hits = emptyList<Pair<String, String>>()
        for (candidate in candidates) {
            val html = withTimeoutOrNull(12_000L) {
                catching {
                    app.get(
                        "$candidate/search/${enc(title)}/page/1/",
                        timeout = 12,
                        headers = okHeaders(candidate),
                    ).text
                }.getOrNull()
            }
            if (html.isNullOrBlank() || htmlLooksLikeChallenge(html)) continue
            val found = (GatewayKit.titleHits(html, candidate) + GatewayKit.posterHits(html, candidate))
                .distinctBy { it.first }
            if (found.isNotEmpty()) { base = candidate; hits = found; break }
            if (base.isBlank()) base = candidate
        }
        if (base.isBlank() || hits.isEmpty()) throw CleanMissException("no search hits")
        val seasonPosts = if (type != "movie" && season > 0) {
            hits.filter { GatewayKit.seasonPackMatches(it.second, season) }
                .sortedBy { TitleMatch.titleDistance(title, it.second) }
                .map { it.first }
        } else emptyList()
        val posts = (seasonPosts + GatewayKit.rankedPosts(hits, title, year)).distinct().take(6)
        if (posts.isEmpty()) throw CleanMissException("no title match")
        val result = firstSuccessParallel(posts, limit = posts.size.coerceAtMost(4)) { postUrl ->
            bollyflixTryPost(spec, postUrl, type, season, episode)
        }
        return result.orEmpty().distinctBy { it.url }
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
        val links = (GatewayKit.headingAnchorHits(post, postUrl, BOLLY_GATEWAY_RE) + GatewayKit.fileHostLinks(post, postUrl))
            .distinctBy { it.first }
        val selected = GatewayKit.episodeOrSeason(links, { "${it.second} ${it.first}" }, type, season, episode).take(8)
        val out = mutableListOf<RawStream>()
        for ((href, label) in selected) {
            var pending = listOf(href to label)
            val expanded = LinkedHashMap<String, String>()
            repeat(3) {
                val next = mutableListOf<Pair<String, String>>()
                for ((url, tag) in pending) {
                    if (GatewayKit.DIRECT_FILE_HOST_RE.containsMatchIn(url) ||
                        url.contains("gdflix", ignoreCase = true)
                    ) {
                        expanded.putIfAbsent(url, tag)
                        continue
                    }
                    if (!BOLLY_GATEWAY_RE.containsMatchIn(url)) continue
                    val page = fetchText(url, postUrl, timeoutSec = 10) ?: continue
                    for ((found, foundTag) in harvestBollyLinks(page, url)) {
                        if (GatewayKit.DIRECT_FILE_HOST_RE.containsMatchIn(found)) expanded.putIfAbsent(found, tag.ifBlank { foundTag })
                        else if (BOLLY_GATEWAY_RE.containsMatchIn(found)) next += found to tag
                    }
                }
                pending = next.distinctBy { it.first }
                if (pending.isEmpty()) return@repeat
            }
            if (expanded.isEmpty()) continue
            val language = GatewayKit.releaseLanguageOf(label)
                .ifBlank { LinkNaming.languageLabel(label, includeCodes = false) }
            val size = GatewayKit.normalizeSizeToken(label)
            out += GatewayKit.hostStreams(spec, expanded.map { it.key to it.value }, label, postUrl, language, size)
                .filter { it.qualityHint <= 0 || it.qualityHint >= Config.MIN_HEIGHT }
            if (out.size >= GatewayKit.MAX_FILE_LINKS) break
        }
        return out.takeIf { it.isNotEmpty() }?.distinctBy { it.url }
    }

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

    private val BOLLY_GATEWAY_RE =
        Regex("""(?i)(fastdlserver|linksmod|gdflix|hubcloud|hubdrive|gdshine|pixeldrain)""")
}
