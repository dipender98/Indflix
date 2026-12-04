package com.indstream.providers.hindmoviez

import com.indstream.util.Base64Kit
import com.indstream.shared.CleanMissException
import com.indstream.Domains
import com.indstream.util.LinkNaming
import com.indstream.shared.RawStream
import com.indstream.catalog.ServerSpec
import com.indstream.util.GatewayKit
import com.indstream.util.firstSuccessParallel
import com.indstream.util.fetchText
import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup

object HindMoviezResolver : ProviderResolver {
    override val id = "hindmoviez"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "link index files"
    override val missMessage = "link index returned no streams (soft miss, no breaker trip)"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val tmdbId = ctx.tmdbId
        val type = ctx.type
        val season = ctx.season
        val episode = ctx.episode
        val (title, year) = GatewayKit.titleYear(tmdbId, type)
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        val bases = (listOfNotNull(Domains.base("hindmoviez")) +
            listOf("https://hindmovie.one")).distinct()
        val searchKey = "hindmoviez|$tmdbId|$type"
        var base = GatewayKit.cachedSearchBase("hindmoviez").orEmpty()
        var hits = if (base.isNotBlank()) GatewayKit.cachedSearchHits(searchKey).orEmpty() else emptyList()
        if (hits.isEmpty()) {
            val probed = withTimeoutOrNull(14_000L) {
                coroutineScope {
                    bases.map { candidate -> async {
                        candidate to fetchText("$candidate/?s=${enc(title)}", candidate, timeoutSec = 8)
                    } }.awaitAll()
                }
            }
            val found = probed?.firstOrNull { (candidate, html) ->
                html.let { it != null && GatewayKit.titleHits(it, candidate).isNotEmpty() }
            }
            if (found != null) {
                base = found.first
                hits = GatewayKit.titleHits(found.second.orEmpty(), base)
            } else {
                val fallback = probed?.firstOrNull { it.second != null }
                    ?: throw CleanMissException("no search answer")
                base = fallback.first
                hits = GatewayKit.titleHits(fallback.second.orEmpty(), base)
            }
            GatewayKit.rememberSearchBase("hindmoviez", base)
            GatewayKit.rememberSearchHits(searchKey, hits)
        }
        val posts = GatewayKit.rankedHits(hits, title, year)
        if (posts.isEmpty()) throw CleanMissException("no match")
        val result = withTimeoutOrNull(20_000L) {
            firstSuccessParallel(posts, limit = 3) { postUrl ->
                linkIndexTryPost(spec, base, postUrl, type, season, episode)
            }
        }
        if (result != null) return result.distinctBy { it.url }
        throw CleanMissException("no file links")
    }

    internal suspend fun linkIndexTryPost(
        spec: ServerSpec,
        base: String,
        postUrl: String,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream>? {
        val post = fetchText(postUrl, base) ?: return null
        val links = GatewayKit.episodeOrSeason(
            GatewayKit.headingAnchorHits(post, postUrl, LINK_HOST_RE),
            { "${it.second} ${it.first}" }, type, season, episode,
        ).take(4)
        val out = mutableListOf<RawStream>()
        for ((href, label) in links) {
            val linkPage = fetchText(href, postUrl) ?: continue
            val name = GatewayKit.HTML_TITLE.find(linkPage)?.groupValues?.get(1)?.trim().orEmpty()
            val doc = Jsoup.parse(linkPage, href)
            val boldb = doc.select("a[href]")
                .firstOrNull { it.attr("href").contains("boldb.site/?id=") }
                ?.attr("href")
            val hshare = doc.select("a[href]")
                .firstOrNull { it.attr("href").contains("hshare.lol/?id=") }
                ?.attr("abs:href")
            val hosts = if (boldb != null) {
                val rawId = java.net.URLDecoder.decode(boldb.substringAfter("id=", ""), "UTF-8")
                val token = Base64Kit.encode(rawId.toByteArray(Charsets.UTF_8))
                    .trimEnd('=').replace('+', '-').replace('/', '_')
                val filePage = fetchText("https://boldb.site/dl/$token", "https://boldb.site/")
                filePage?.let { GatewayKit.fileHostLinks(it, "https://boldb.site/") }.orEmpty()
            } else if (hshare != null) {
                val mirror = fetchText(hshare, href) ?: continue
                GatewayKit.fileHostLinks(mirror, hshare)
            } else {
                GatewayKit.fileHostLinks(linkPage, href)
            }
            if (hosts.isEmpty()) continue
            val language = LinkNaming.languageLabel(label).ifBlank { GatewayKit.releaseLanguageOf(name) }
            val size = GatewayKit.normalizeSizeToken(label).ifBlank { GatewayKit.normalizeSizeToken(name) }
            val ref = if (boldb != null) "https://boldb.site/" else hshare ?: href
            out += GatewayKit.hostStreams(spec, hosts, label.ifBlank { name }, ref, language, size)
        }
        return GatewayKit.pruneDeadStreams(out).takeIf { it.isNotEmpty() }
    }

    private val LINK_HOST_RE = Regex("""links\.joshapp\.blog|mvlink\.blog""", RegexOption.IGNORE_CASE)
}
